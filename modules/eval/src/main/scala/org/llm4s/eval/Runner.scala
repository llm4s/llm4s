package org.llm4s.eval

import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.{ Dataset, Example, ExampleId }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import upickle.default.{ ReadWriter, Writer }

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import java.util.concurrent.{
  Callable,
  ConcurrentHashMap,
  ExecutionException,
  ExecutorService,
  Executors,
  Future,
  Semaphore,
  ThreadFactory,
  TimeUnit,
  TimeoutException
}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

/** `Eval.run`'s implementation (docs/design/llm4s-eval.md, "The runner"). */
private[eval] object Runner {

  private val NamePattern = "[a-z0-9_.-]+".r

  private val logger = LoggerFactory.getLogger("org.llm4s.eval.Eval")

  /** The llm4s version core's jar declares, or `unknown` (classes on a plain directory declare none). */
  private[eval] lazy val llm4sVersion: String =
    Option(classOf[LLMClient].getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("unknown")

  def run[I: Writer, R: Writer, O: ReadWriter](
    dataset: Dataset[I, R],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    options: EvalOptions,
    tracing: Tracing,
    caseTimestamp: () => Instant = () => Instant.now()
  ): Result[EvalRun] =
    for {
      _ <- checkOptions(options)
      _ <- checkScorers(scorers)
      _ <- checkIds(dataset)
      // Before any call: the header pins it, and a Writer that throws is a refusal, not a run lost after every call.
      version <- Try(DatasetVersion.of(dataset)).toEither.left
        .map(e => ValidationError("dataset", s"cannot compute the dataset's version: ${describe(e)}"))
      cache <- options.outputCache.fold[Result[Option[EvalCache]]](Right(None))(dir => EvalCache.open(dir).map(Some(_)))
      run   <- execute(dataset, version, target, scorers.toVector, options, tracing, cache, caseTimestamp)
    } yield run

  private def failed(e: Throwable): LLMError =
    ProcessingError("eval-run", s"the run failed: ${describe(e)}", Some(e))

  private def checkOptions(o: EvalOptions): Result[Unit] =
    if (o.concurrency < 1) Left(ValidationError("concurrency", s"must be at least 1, but was ${o.concurrency}"))
    else if (o.caseTimeout.length <= 0)
      Left(ValidationError("caseTimeout", s"must be positive, but was ${o.caseTimeout}"))
    else if (o.maxCalls.exists(_ < 0))
      Left(ValidationError("maxCalls", s"must not be negative, but was ${o.maxCalls.get}"))
    else if (o.maxCost.exists(_ < 0))
      Left(ValidationError("maxCost", s"must not be negative, but was ${o.maxCost.get}"))
    else if (o.repeats < 1 || o.repeats > EvalOptions.MaxRepeats)
      Left(ValidationError("repeats", s"must be from 1 to ${EvalOptions.MaxRepeats}, but was ${o.repeats}"))
    else Right(())

  private def checkScorers(scorers: Seq[Scorer[?, ?, ?]]): Result[Unit] = {
    val illegal  = scorers.map(_.name).filterNot(n => NamePattern.matches(n))
    val repeated = scorers.groupBy(_.name).collect { case (n, s) if s.size > 1 => n }.toSeq.sorted
    if (illegal.nonEmpty)
      Left(
        ValidationError(
          "scorers",
          s"a scorer name matches [a-z0-9_.-]+; rename with `named`: ${illegal.map(n => s"'$n'").mkString(", ")}"
        )
      )
    else if (repeated.nonEmpty)
      Left(ValidationError("scorers", s"two scorers share a name; rename one with `named`: ${repeated.mkString(", ")}"))
    else Right(())
  }

  private def checkIds(dataset: Dataset[?, ?]): Result[Unit] = {
    val repeated = dataset.examples.groupBy(_.id.value).collect { case (id, es) if es.size > 1 => id }.toSeq.sorted
    if (repeated.isEmpty) Right(())
    else Left(ValidationError("dataset", s"example ids must be unique; repeated: ${repeated.mkString(", ")}"))
  }

  /** The case's seed: the first 8 bytes of the sha-256 of the run seed and the case id. */
  private[eval] def caseSeed(runSeed: Long, id: ExampleId): Long =
    ByteBuffer
      .wrap(MessageDigest.getInstance("SHA-256").digest(s"$runSeed\u0000${id.value}".getBytes(StandardCharsets.UTF_8)))
      .getLong

  /**
   * The seed of one repeat of a case: repeat 0's is the case's seed ([[caseSeed]], as before repeats existed), and
   * repeat `r > 0`'s the first 8 bytes of the sha-256 of `"<run seed>\u0000<example id>\u0000<r>"`.
   */
  private[eval] def repeatSeed(runSeed: Long, id: ExampleId, repeat: Int): Long =
    if (repeat == 0) caseSeed(runSeed, id)
    else
      ByteBuffer
        .wrap(
          MessageDigest
            .getInstance("SHA-256")
            .digest(s"$runSeed\u0000${id.value}\u0000$repeat".getBytes(StandardCharsets.UTF_8))
        )
        .getLong

  private def describe(e: Throwable): String = s"${e.getClass.getSimpleName}: ${LLMError.describeCause(e)}"

  /** What a case's work has done so far; read once when it finishes or times out. */
  final private class CaseState[O] {
    val promptHash = new AtomicReference[Option[String]](None)
    val output     = new AtomicReference[Option[Either[String, TargetOutput[O]]]](None)
    val scores     = new ConcurrentHashMap[String, Either[String, Score]]()
    // The output cache's key for this case, when its output may be cached, and whether the output came from there.
    val outputKey = new AtomicReference[Option[ujson.Value]](None)
    val hit       = new java.util.concurrent.atomic.AtomicBoolean(false)
    // Set when the case times out: a worker that outlives its case scores nothing more for it.
    val cancelled = new java.util.concurrent.atomic.AtomicBoolean(false)
  }

  /** One repeat of a case: its output and scores, or why it has none. */
  final private case class Repeat[O](
    promptHash: Option[String],
    error: Option[String],
    output: Option[TargetOutput[O]],
    json: Option[ujson.Value],
    hit: Boolean,
    scores: Map[String, Either[String, Score]]
  )

  /** A case as the record lists it, and the outputs it keeps, one per repeat (none when a repeat had none). */
  final private case class Ran[O](result: CaseResult, outputs: Vector[TargetOutput[O]])

  private def daemons(prefix: String): ThreadFactory = {
    val count = new AtomicInteger
    (r: Runnable) => {
      val t = new Thread(r, s"$prefix-${count.incrementAndGet()}")
      t.setDaemon(true)
      t
    }
  }

  private def execute[I: Writer, R: Writer, O: ReadWriter](
    dataset: Dataset[I, R],
    version: DatasetVersion,
    target: Target[I, O],
    scorers: Vector[Scorer[I, R, O]],
    options: EvalOptions,
    tracing: Tracing,
    cache: Option[EvalCache],
    caseTimestamp: () => Instant
  ): Result[EvalRun] = {
    val startedAt  = Instant.now()
    val examples   = dataset.examples.toVector.sortBy(_.id.value)
    val caseMeters = examples.map(_ => new Meter)

    def totals: Meter.Snapshot =
      options.meter.fold(caseMeters.map(_.snapshot).foldLeft(Meter.Empty)(_ + _))(_.snapshot)

    def limitReached: Option[String] = {
      val t = totals
      options.maxCalls
        .filter(max => t.calls + t.embeddingCalls >= max)
        .map(max => s"maxCalls $max reached")
        .orElse(options.maxCost.flatMap { max =>
          if (t.unpricedCalls > 0) Some("cost unknown")
          else if (t.usage.totalCost >= max) Some(s"maxCost $max reached")
          else None
        })
    }

    val slots       = new Semaphore(options.concurrency)
    val supervisors = Executors.newFixedThreadPool(options.concurrency, daemons("llm4s-eval-case"))
    val workers     = Executors.newCachedThreadPool(daemons("llm4s-eval-work"))
    // The cases' events are sent here, not on a case's thread, so a slow tracing holds neither a slot nor a supervisor.
    // At most `concurrency` at once, so a fast run does not flood the backend; the rest wait in the pool's queue.
    val tracers = Executors.newFixedThreadPool(options.concurrency, daemons("llm4s-eval-trace"))

    // each case's result, and the sending of its event
    val submitted = Vector.newBuilder[Future[(Ran[O], Future[?])]]
    var stopped   = Option.empty[String]
    var next      = 0
    // Set by a case that ends with a fatal error (an output writer's, say): the run will be a `Left`, so no case starts
    // after it and pays for calls whose results are thrown away. Set before the case's slot is released; a fatal error
    // of the tracing is set when it lands, so the cases started before then still run: paid calls, results dropped.
    val fatal = new AtomicReference[Option[Throwable]](None)
    // Set by a case a limit stopped between two of its repeats: no case starts after it, and the run is partial.
    val stoppedInCase = new AtomicReference[Option[String]](None)
    val perRepeat     = scorers.filterNot(_.isInstanceOf[CaseScorer[?, ?, ?]])
    val caseScorers   = scorers.collect { case c: CaseScorer[?, ?, ?] => c.asInstanceOf[CaseScorer[I, R, O]] }
    // scalafix:off DisableSyntax.NoKeywordCatch
    def sendCase(result: CaseResult): Runnable = {
      // built now, so its timestamp is when the case finished, however long it waits to be sent
      val event = TraceEvent.CustomEvent("llm4s.eval.case", caseEvent(result, options.repeats), caseTimestamp())
      () =>
        try send(tracing, event)
        catch {
          case e: Throwable =>
            fatal.compareAndSet(None, Some(e))
            throw e
        }
    }
    // scalafix:on DisableSyntax.NoKeywordCatch
    def dispatch(): Vector[Ran[O]] = {
      while (stopped.isEmpty && stoppedInCase.get.isEmpty && fatal.get.isEmpty && next < examples.size) {
        slots.acquire()
        if (fatal.get.isDefined) slots.release()
        else
          limitReached match {
            case Some(reason) =>
              slots.release()
              stopped = Some(reason)
            case None =>
              val i = next
              val context = CaseContext(
                examples(i).id,
                repeat = 0,
                seed = caseSeed(options.seed, examples(i).id),
                meter = caseMeters(i),
                tracing = tracing
              )
              submitted += supervisors.submit(new Callable[(Ran[O], Future[?])] {
                // The slot is released even when a fatal error (which `Try` does not catch, and which a target's output
                // writer can throw) ends the case, or the next `acquire` would wait forever.
                // scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally, DisableSyntax.NoKeywordCatch
                def call(): (Ran[O], Future[?]) =
                  try {
                    val ran = runCase(
                      examples(i),
                      target,
                      perRepeat,
                      caseScorers,
                      context,
                      options,
                      workers,
                      cache,
                      () => limitReached,
                      reason => stoppedInCase.compareAndSet(None, Some(reason)): Unit
                    )
                    (ran, tracers.submit(sendCase(ran.result)))
                  } catch {
                    case e: Throwable =>
                      fatal.compareAndSet(None, Some(e))
                      throw e
                  } finally slots.release()
                // scalafix:on DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally, DisableSyntax.NoKeywordCatch
              })
              next += 1
          }
      }
      submitted.result().map { f =>
        val (ran, sent) = f.get()
        // every case's event is sent before the run's, and a fatal error of the tracing ends the run as a `Left`
        sent.get()
        ran
      }
    }
    // A `catch`, not `Try`: an interrupt of the calling thread (which neither `Try` nor `Exception.catching` keeps) must
    // still stop the pools and come back as a `Left`, with the thread's interrupt flag set again.
    // scalafix:off DisableSyntax.NoKeywordCatch
    val dispatched: Either[Throwable, Vector[Ran[O]]] =
      try Right(dispatch())
      catch { case e: Exception => Left(e) }
    // scalafix:on DisableSyntax.NoKeywordCatch
    supervisors.shutdownNow()
    workers.shutdownNow()
    tracers.shutdownNow()
    dispatched.left
      .map { e =>
        if (e.isInstanceOf[InterruptedException]) Thread.currentThread().interrupt()
        failed(e)
      }
      .flatMap { ran =>
        // a case a limit stopped between its repeats ends the run too, even when every case had started
        val reason = stopped.orElse(stoppedInCase.get)
        Try(
          record(dataset, version, target, scorers, options, examples, caseMeters, ran, reason, totals, startedAt)
        ).toEither.left
          .map(failed)
      }
      .map { run =>
        // the cases no worker ran have had no event yet; then the run's
        run.cases.drop(dispatched.fold(_ => 0, _.size)).foreach { c =>
          trace(tracing, "llm4s.eval.case", caseEvent(c, options.repeats))
        }
        trace(tracing, "llm4s.eval.run", runEvent(run))
        run
      }
  }

  /**
   * Sends `data` to `tracing` as a `CustomEvent`. A tracing that returns a `Left` or throws an exception never fails the
   * run, as with an agent run's tracing (`AgentTracing`): the failure is logged. A fatal error (`Try` does not catch
   * one) and an interrupt are not caught.
   */
  private def trace(tracing: Tracing, name: String, data: ujson.Value): Unit =
    send(tracing, TraceEvent.CustomEvent(name, data))

  /** Sends `event` as [[trace]] does. */
  private def send(tracing: Tracing, event: TraceEvent.CustomEvent): Unit =
    Try(tracing.traceEvent(event)).toEither
      .flatMap(_.left.map(e => new RuntimeException(e.message)))
      .left
      .foreach(e => logger.warn(s"llm4s-eval: tracing ${event.name} failed: ${describe(e)}"))

  private def nullable(d: Option[Double]): ujson.Value = d.fold[ujson.Value](ujson.Null)(ujson.Num(_))

  /**
   * A case's event: counts, per-metric scores and the case's error message as given, never the outputs (they may hold
   * what a trace must not carry). An error is sent as llm4s sends an agent run's: a target's error may quote content.
   */
  private def caseEvent(c: CaseResult, repeats: Int): ujson.Value =
    ujson.Obj(
      "exampleId" -> c.exampleId.value,
      "repeats"   -> repeats,
      "outputs"   -> c.outputs.size,
      "cached"    -> c.cached.count(identity),
      "error"     -> c.error.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "scores" -> ujson.Obj.from(c.scores.toSeq.sortBy(_._1).map { case (name, entries) =>
        val values = entries.collect { case Right(s) => s.value }
        val flags  = entries.collect { case Right(s) => s.passed }
        val passed =
          if (entries.nonEmpty && entries.forall(_.isRight) && flags.forall(_.isDefined))
            ujson.Bool(flags.forall(_.contains(true)))
          else ujson.Null
        name -> ujson.Obj(
          "errors" -> entries.count(_.isLeft),
          "mean"   -> nullable(if (values.isEmpty) None else Some(values.sum / values.size)),
          "passed" -> passed
        )
      })
    )

  /** The run's event: what the record's header, metrics and cost totals say, without the cases. */
  private def runEvent(run: EvalRun): ujson.Value =
    ujson.Obj(
      "dataset"        -> run.header.dataset.name,
      "datasetVersion" -> run.header.dataset.version.value,
      "cases"          -> run.cases.size,
      "repeats"        -> run.header.repeats,
      "outcome" -> (run.header.outcome match {
        case RunOutcome.Complete        => ujson.Str("Complete")
        case RunOutcome.Partial(reason) => ujson.Obj("partial" -> reason)
      }),
      "cacheHits"      -> run.header.cacheHits,
      "calls"          -> ujson.Num(run.cost.calls.toDouble),
      "embeddingCalls" -> ujson.Num(run.cost.embeddingCalls.toDouble),
      "totalCost"      -> RunRecord.money(run.cost.usage.totalCost),
      "metrics" -> ujson.Obj.from(run.metrics.map { m =>
        m.name -> ujson.Obj(
          "n"        -> m.n,
          "errors"   -> m.errors,
          "missing"  -> m.missing,
          "mean"     -> nullable(m.mean),
          "passRate" -> nullable(m.passRate)
        )
      })
    )

  private def record[I, R, O](
    dataset: Dataset[I, R],
    version: DatasetVersion,
    target: Target[I, O],
    scorers: Vector[Scorer[I, R, O]],
    options: EvalOptions,
    examples: Vector[Example[I, R]],
    caseMeters: Vector[Meter],
    ran: Vector[Ran[O]],
    stopped: Option[String],
    t: Meter.Snapshot,
    startedAt: Instant
  ): EvalRun = {

    val notRun = examples.drop(ran.size).map { e =>
      CaseResult(e.id, None, Vector.empty, Vector.empty, Map.empty, stopped.map(r => s"not run: $r"))
    }
    val cases   = ran.map(_.result) ++ notRun
    val outputs = ran.flatMap(_.outputs)

    EvalRun(
      header = RunHeader(
        llm4sVersion = llm4sVersion,
        dataset = DatasetRef(dataset.name, version, examples.size),
        target = target.fingerprint,
        models = outputs.flatMap(_.models).distinct.sorted,
        scorers = scorers.map(_.fingerprint).sortBy(_.name),
        seed = options.seed,
        repeats = options.repeats,
        outcome = stopped.fold[RunOutcome](RunOutcome.Complete)(RunOutcome.Partial(_)),
        cacheHits = cases.map(_.cached.count(identity)).sum,
        labels = options.labels
      ),
      metrics = scorers.map(_.name).sorted.map(summarise(_, cases, options.seed)),
      cases = cases,
      cost = RunCost(
        startedAt = startedAt,
        finishedAt = Instant.now(),
        usage = t.usage,
        calls = t.calls,
        embeddingCalls = t.embeddingCalls,
        unpricedCalls = t.unpricedCalls,
        cases = examples.indices.toVector.map { i =>
          val s = caseMeters(i).snapshot
          CaseCost(
            examples(i).id,
            s.calls,
            s.usage,
            s.unpricedCalls,
            ran.lift(i).fold(Vector.empty[scala.concurrent.duration.FiniteDuration])(_.outputs.map(_.latency))
          )
        }
      )
    )
  }

  /**
   * One case: its repeats in order, each on `workers` and interrupted if it outlasts the case timeout, then its case
   * scorers once over every repeat's output. A case keeps its outputs only when every repeat produced one: format 1 has
   * no place for a repeat without an output, so the first repeat that has none (it failed, timed out, or a limit was
   * reached before it) is the case's error, and no later repeat runs.
   */
  private def runCase[I: Writer, R: Writer, O: ReadWriter](
    example: Example[I, R],
    target: Target[I, O],
    scorers: Vector[Scorer[I, R, O]],
    caseScorers: Vector[CaseScorer[I, R, O]],
    context: CaseContext,
    options: EvalOptions,
    workers: ExecutorService,
    cache: Option[EvalCache],
    limitReached: () => Option[String],
    stop: String => Unit
  ): Ran[O] = {
    val repeats = options.repeats
    val done    = Vector.newBuilder[Repeat[O]]
    var failure = Option.empty[String]
    var first   = Option.empty[Repeat[O]]
    var r       = 0
    while (failure.isEmpty && r < repeats) {
      // between repeats: an interrupt of the run ends the case, and a limit reached stops it and the run
      if (Thread.currentThread().isInterrupted) throw new InterruptedException("the run was interrupted")
      val limit = if (r == 0) None else limitReached()
      limit match {
        case Some(reason) =>
          stop(reason)
          failure = Some(s"not run: $reason (stopped before repeat $r, counting from 0)")
        case None =>
          val one = runRepeat(
            example,
            target,
            scorers,
            context.withRepeat(r).withSeed(repeatSeed(options.seed, example.id, r)),
            options,
            workers,
            cache
          )
          if (first.isEmpty) first = Some(one)
          one.error match {
            case Some(e) => failure = Some(if (repeats == 1) e else s"repeat $r: $e")
            case None    => done += one
          }
      }
      r += 1
    }
    val kept       = done.result()
    val promptHash = first.flatMap(_.promptHash)
    failure match {
      case Some(error) =>
        Ran(CaseResult(example.id, promptHash, Vector.empty, Vector.empty, Map.empty, Some(error)), Vector.empty)
      case None =>
        val outputs = kept.flatMap(_.output)
        val byCase  = scoreCase(example, outputs.map(_.value), caseScorers, context, options, workers)
        val scores =
          scorers.map(s => s.name -> kept.map(_.scores(s.name))).toMap ++
            caseScorers.map(s => s.name -> Vector.fill(kept.size)(byCase(s.name))).toMap
        Ran(
          CaseResult(
            exampleId = example.id,
            promptHash = promptHash,
            outputs = kept.flatMap(_.json),
            cached = kept.map(_.hit),
            scores = scores,
            error = None
          ),
          outputs
        )
    }
  }

  /**
   * The case scorers of one case, once, over every repeat's output, with the context of repeat 0, on `workers`: all of
   * them together are bounded by the case timeout, as one repeat's scorers are.
   */
  private def scoreCase[I, R, O](
    example: Example[I, R],
    outputs: Vector[O],
    caseScorers: Vector[CaseScorer[I, R, O]],
    context: CaseContext,
    options: EvalOptions,
    workers: ExecutorService
  ): Map[String, Either[String, Score]] =
    if (caseScorers.isEmpty) Map.empty
    else {
      val scores    = new ConcurrentHashMap[String, Either[String, Score]]()
      val cancelled = new java.util.concurrent.atomic.AtomicBoolean(false)
      val work = workers.submit(new Runnable {
        def run(): Unit =
          caseScorers.iterator.takeWhile(_ => !cancelled.get).foreach { scorer =>
            val scored = Try(scorer.scoreCase(example, outputs, context)) match {
              case Success(result) => result.left.map(_.message)
              case Failure(e)      => Left(s"the scorer threw ${describe(e)}")
            }
            scores.put(scorer.name, scored)
          }
      })
      val ended = Try(work.get(options.caseTimeout.toNanos, TimeUnit.NANOSECONDS))
      // At the timeout the scores are copied before the work is interrupted, so a case scorer that returns once
      // interrupted cannot land its result between the interrupt and the read (as in `runRepeat`).
      val atTimeout = ended match {
        case Failure(_: TimeoutException) =>
          cancelled.set(true)
          val snapshot = Map.from(scores.asScala)
          work.cancel(true)
          Some(snapshot)
        case _ => None
      }
      val timedOut = atTimeout.isDefined
      val recorded = atTimeout.getOrElse(Map.from(scores.asScala))
      val crashed = ended match {
        case Failure(e: ExecutionException) => Some(s"the case failed: ${describe(Option(e.getCause).getOrElse(e))}")
        case _                              => None
      }
      val missing = if (timedOut) s"timed out after ${options.caseTimeout}" else crashed.getOrElse("not scored")
      caseScorers.map(s => s.name -> recorded.getOrElse(s.name, Left(missing))).toMap
    }

  /** One repeat of a case: its work runs on `workers`, and is interrupted if it outlasts the case timeout. */
  private def runRepeat[I: Writer, R: Writer, O: ReadWriter](
    example: Example[I, R],
    target: Target[I, O],
    scorers: Vector[Scorer[I, R, O]],
    context: CaseContext,
    options: EvalOptions,
    workers: ExecutorService,
    cache: Option[EvalCache]
  ): Repeat[O] = {
    val state = new CaseState[O]
    val work = workers.submit(new Runnable {
      def run(): Unit = {
        val promptHash = Try(target.promptHash(example.input)).toOption.flatten
        state.promptHash.set(promptHash)
        // A target whose prompt llm4s cannot see (no prompt hash) is cached only when the caller opts in.
        val outputKey = cache
          .filter(_ => promptHash.isDefined || options.cacheOpaqueTargets)
          .flatMap(_ => Try(outputCacheKey(target.cacheKey(example.input), context.repeat)).toOption)
        state.outputKey.set(outputKey)
        val fromCache = for {
          c   <- cache
          key <- outputKey
          out <- cachedOutput[O](c, key)
        } yield out
        fromCache.foreach(_ => state.hit.set(true))
        val output = fromCache.map(Right(_)).getOrElse {
          Try(target.run(example.input, context)) match {
            case Success(result) => result.left.map(_.message)
            case Failure(e)      => Left(s"the target threw ${describe(e)}")
          }
        }
        state.output.set(Some(output))
        output.foreach { out =>
          // what a cached score is keyed on besides the scorer: computed once, only if a scorer is cached
          lazy val caseKey: Option[Seq[(String, ujson.Value)]] =
            for {
              hashes <- Try(
                Hashing.sha256Hex(
                  ujson.Obj(
                    "input"     -> CanonicalJson.writeJs(example.input),
                    "reference" -> example.referenceOutput.fold[ujson.Value](ujson.Null)(CanonicalJson.writeJs(_))
                  )
                )
              ).toOption
              outputJson <- writeOutput(out.value).toOption
            } yield Seq(
              "exampleId" -> ujson.Str(example.id.value),
              "case"      -> ujson.Str(hashes),
              "output"    -> ujson.Str(Hashing.sha256Hex(outputJson))
            )
          scorers.iterator.takeWhile(_ => !state.cancelled.get).foreach { scorer =>
            def scoreNow(): Either[String, Score] = Try(scorer.score(example, out.value, context)) match {
              case Success(result) => result.left.map(_.message)
              case Failure(e)      => Left(s"the scorer threw ${describe(e)}")
            }
            val scoreKey = for {
              c     <- cache.filter(_ => scorer.cacheable)
              k     <- caseKey
              extra <- Try(scorer.cacheExtra(example, context)).toOption
            } yield (
              c,
              ujson.Obj.from(Seq("scorer" -> RunRecord.scorerFingerprint(scorer.fingerprint), "extra" -> extra) ++ k)
            )
            // the score, and where to cache it when it is fresh
            val (scored, toCache) = scoreKey match {
              case None => (scoreNow(), None)
              case Some((c, key)) =>
                c.get(EvalCache.Scores, key).flatMap(RunRecord.readScore) match {
                  case Some(cached) => (Right(cached), None)
                  case None =>
                    val fresh = scoreNow()
                    (fresh, fresh.toOption.map(s => (c, key, s)))
                }
            }
            // Recorded and checked under the state's lock, which the runner holds while it sets `cancelled` and copies
            // the scores: so a score a repeat caches is in that repeat's recorded scores, and a timed-out repeat never
            // caches a score it did not record. The key has no repeat, so a later repeat with the same output would
            // read such a score, and what it records would depend on timing; one paid score is lost, the honest cost.
            // The cache write (file I/O) is outside the lock.
            val recorded = state.synchronized {
              state.scores.put(scorer.name, scored)
              !state.cancelled.get
            }
            if (recorded) toCache.foreach { case (c, key, sc) => c.put(EvalCache.Scores, key, RunRecord.score(sc)) }
          }
        }
      }
    })
    val ended = Try(work.get(options.caseTimeout.toNanos, TimeUnit.NANOSECONDS))
    // At the timeout the output, scores and prompt hash are read before the work is interrupted, so a target or
    // scorer that returns once interrupted cannot land its result between the interrupt and the read: what a
    // timed-out repeat has is what it had by then (TimeoutOrderSpec).
    val atTimeout = ended match {
      case Failure(_: TimeoutException) =>
        val snapshot = state.synchronized {
          state.cancelled.set(true)
          (state.output.get, Map.from(state.scores.asScala), state.promptHash.get)
        }
        work.cancel(true)
        Some(snapshot)
      case _ => None
    }
    val timedOut = atTimeout.isDefined
    val timeout  = s"timed out after ${options.caseTimeout}"
    // A fatal error (one `Try` does not catch) ended the work early; say so rather than "timed out".
    val crashed = ended match {
      case Failure(e: ExecutionException) => Some(s"the case failed: ${describe(Option(e.getCause).getOrElse(e))}")
      case _                              => None
    }

    val (output, scored, promptHash) =
      atTimeout.getOrElse((state.output.get, Map.from(state.scores.asScala), state.promptHash.get))
    // An output upickle cannot write is the case's error, as a failed target is.
    val written = output.flatMap(_.toOption).map(o => writeOutput(o.value))
    val error = output match {
      case None           => crashed.orElse(Some(timeout))
      case Some(Left(e))  => Some(e)
      case Some(Right(_)) => written.flatMap(_.left.toOption).map(e => s"the output cannot be written: ${describe(e)}")
    }
    val kept = if (error.isEmpty) output.flatMap(_.toOption) else None
    val hit  = kept.isDefined && state.hit.get
    // a fresh output that the record keeps is stored for the next run; a failed or unwritable one never is
    for {
      c    <- cache
      key  <- state.outputKey.get
      out  <- kept if !hit
      json <- written.flatMap(_.toOption)
    } c.put(
      EvalCache.Outputs,
      key,
      ujson.Obj(
        "output" -> json,
        "models" -> ujson.Arr.from(out.models.toVector.map(_.asString).sorted.map(ujson.Str(_)))
      )
    )
    val scores =
      if (kept.isEmpty) Map.empty[String, Either[String, Score]]
      else
        scorers.map { s =>
          s.name -> scored.getOrElse(s.name, Left(if (timedOut) timeout else crashed.getOrElse("not scored")))
        }.toMap
    Repeat(
      promptHash = promptHash,
      error = error,
      output = kept,
      json = written.flatMap(_.toOption).filter(_ => kept.isDefined),
      hit = hit,
      scores = scores
    )
  }

  /** The output cache's key: the target's cache key and the repeat. */
  private def outputCacheKey(targetKey: String, repeat: Int): ujson.Value =
    ujson.Obj("target" -> targetKey, "repeat" -> repeat)

  /** A cached output read back with `Reader[O]`, and the models that gave it; `None` if it no longer reads. */
  private def cachedOutput[O: ReadWriter](cache: EvalCache, key: ujson.Value): Option[TargetOutput[O]] = {
    val startedAt = System.nanoTime()
    for {
      entry  <- cache.get(EvalCache.Outputs, key).flatMap(_.objOpt)
      json   <- entry.get("output")
      value  <- Try(upickle.default.read[O](json)).toOption
      models <- entry.get("models").flatMap(_.arrOpt).map(_.toVector.flatMap(_.strOpt))
    } yield TargetOutput(
      value,
      scala.concurrent.duration.FiniteDuration(math.max(0L, System.nanoTime() - startedAt), TimeUnit.NANOSECONDS),
      models.map(org.llm4s.types.ProviderModelTypes.ModelName(_)).toSet
    )
  }

  /**
   * The output as JSON, or why it cannot be written. A `StackOverflowError` (a writer recursing on a deep or cyclic
   * value) is fatal and escapes `Try`, but it is this case's failure, not the run's, so it is caught too. Other fatal
   * errors still end the run; the supervisor releases the case's slot either way.
   */
  private def writeOutput[O: ReadWriter](value: O): Either[Throwable, ujson.Value] =
    // scalafix:off DisableSyntax.NoKeywordCatch
    try Right(CanonicalJson.writeJs(value))
    catch {
      case e: StackOverflowError => Left(e)
      case NonFatal(e)           => Left(e)
    }
  // scalafix:on DisableSyntax.NoKeywordCatch

  /**
   * One metric over the cases (docs/design/llm4s-eval.md, "The run record"), with its intervals: a Wilson interval for
   * the pass rate, and for the mean a bootstrap over the cases in id order, seeded from the run's seed and the metric's
   * name as a case's seed is from its id.
   */
  private def summarise(name: String, cases: Vector[CaseResult], seed: Long): MetricSummary = {
    val withOutput = cases.filter(_.outputs.nonEmpty).sortBy(_.exampleId.value)
    val entries    = withOutput.map(_.scores.getOrElse(name, Vector.empty))
    val scored     = entries.filter(e => e.nonEmpty && e.forall(_.isRight))
    val perCase    = entries.map(_.collect { case Right(s) => s.value })
    val values     = perCase.flatten
    val flagged    = scored.map(_.collect { case Right(s) => s.passed }).filter(_.forall(_.isDefined))
    val passed     = flagged.count(_.forall(_.contains(true)))
    MetricSummary(
      name = name,
      n = scored.size,
      errors = entries.count(_.exists(_.isLeft)),
      missing = cases.size - withOutput.size,
      mean = if (values.isEmpty) None else Some(values.sum / values.size),
      passRate = if (flagged.isEmpty) None else Some(passed.toDouble / flagged.size),
      meanInterval = Interval.bootstrap(perCase, caseSeed(seed, ExampleId(name))),
      passRateInterval = Interval.wilson(passed, flagged.size)
    )
  }
}
