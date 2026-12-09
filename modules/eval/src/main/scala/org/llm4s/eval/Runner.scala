package org.llm4s.eval

import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.{ Dataset, Example, ExampleId }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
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
  Semaphore,
  ThreadFactory,
  TimeUnit,
  TimeoutException
}
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

/** `Eval.run`'s implementation (docs/design/llm4s-eval.md, "The runner"). */
private[eval] object Runner {

  private val NamePattern = "[a-z0-9_.-]+".r

  /** The llm4s version core's jar declares, or `unknown` (classes on a plain directory declare none). */
  private[eval] lazy val llm4sVersion: String =
    Option(classOf[LLMClient].getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("unknown")

  def run[I: Writer, R: Writer, O: ReadWriter](
    dataset: Dataset[I, R],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    options: EvalOptions,
    tracing: Tracing
  ): Result[EvalRun] =
    for {
      _ <- checkOptions(options)
      _ <- checkScorers(scorers)
      _ <- checkIds(dataset)
      // Before any call: the header pins it, and a Writer that throws is a refusal, not a run lost after every call.
      version <- Try(DatasetVersion.of(dataset)).toEither.left
        .map(e => ValidationError("dataset", s"cannot compute the dataset's version: ${describe(e)}"))
      cache <- options.outputCache.fold[Result[Option[EvalCache]]](Right(None))(dir => EvalCache.open(dir).map(Some(_)))
      run   <- execute(dataset, version, target, scorers.toVector, options, tracing, cache)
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

  final private case class Ran[O](result: CaseResult, output: Option[TargetOutput[O]])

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
    cache: Option[EvalCache]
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

    val submitted = Vector.newBuilder[java.util.concurrent.Future[Ran[O]]]
    var stopped   = Option.empty[String]
    var next      = 0
    // Set by a case that ends with a fatal error (an output writer's, say): the run will be a `Left`, so no case starts
    // after it and pays for calls whose results are thrown away. Set before the case's slot is released.
    val fatal = new AtomicReference[Option[Throwable]](None)
    def dispatch(): Vector[Ran[O]] = {
      while (stopped.isEmpty && fatal.get.isEmpty && next < examples.size) {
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
              submitted += supervisors.submit(new Callable[Ran[O]] {
                // The slot is released even when a fatal error (which `Try` does not catch, and which a target's output
                // writer can throw) ends the case, or the next `acquire` would wait forever.
                // scalafix:off DisableSyntax.NoKeywordFinally, DisableSyntax.NoKeywordCatch
                def call(): Ran[O] =
                  try
                    runCase(examples(i), target, scorers, context, options, workers, cache)
                  catch {
                    case e: Throwable =>
                      fatal.compareAndSet(None, Some(e))
                      throw e
                  } finally
                    slots.release()
                // scalafix:on DisableSyntax.NoKeywordFinally, DisableSyntax.NoKeywordCatch
              })
              next += 1
          }
      }
      submitted.result().map(_.get())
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
    dispatched.left
      .map { e =>
        if (e.isInstanceOf[InterruptedException]) Thread.currentThread().interrupt()
        failed(e)
      }
      .flatMap { ran =>
        Try(
          record(dataset, version, target, scorers, options, examples, caseMeters, ran, stopped, totals, startedAt)
        ).toEither.left
          .map(failed)
      }
  }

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
    val outputs = ran.flatMap(_.output)

    EvalRun(
      header = RunHeader(
        llm4sVersion = llm4sVersion,
        dataset = DatasetRef(dataset.name, version, examples.size),
        target = target.fingerprint,
        models = outputs.flatMap(_.models).distinct.sorted,
        scorers = scorers.map(_.fingerprint).sortBy(_.name),
        seed = options.seed,
        repeats = 1,
        outcome = stopped.fold[RunOutcome](RunOutcome.Complete)(RunOutcome.Partial(_)),
        cacheHits = cases.count(_.cached.contains(true)),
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
            ran.lift(i).flatMap(_.output).map(_.latency).toVector
          )
        }
      )
    )
  }

  /** One case: its work runs on `workers`, and is interrupted if it outlasts the case timeout. */
  private def runCase[I: Writer, R: Writer, O: ReadWriter](
    example: Example[I, R],
    target: Target[I, O],
    scorers: Vector[Scorer[I, R, O]],
    context: CaseContext,
    options: EvalOptions,
    workers: ExecutorService,
    cache: Option[EvalCache]
  ): Ran[O] = {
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
            val scored = scoreKey match {
              case None => scoreNow()
              case Some((c, key)) =>
                c.get(EvalCache.Scores, key).flatMap(RunRecord.readScore) match {
                  case Some(cached) => Right(cached)
                  case None =>
                    val fresh = scoreNow()
                    fresh.foreach(s => c.put(EvalCache.Scores, key, RunRecord.score(s)))
                    fresh
                }
            }
            state.scores.put(scorer.name, scored)
          }
        }
      }
    })
    val ended = Try(work.get(options.caseTimeout.toNanos, TimeUnit.NANOSECONDS))
    val timedOut = ended match {
      case Failure(_: TimeoutException) =>
        state.cancelled.set(true)
        work.cancel(true)
        true
      case _ => false
    }
    val timeout = s"timed out after ${options.caseTimeout}"
    // A fatal error (one `Try` does not catch) ended the work early; say so rather than "timed out".
    val crashed = ended match {
      case Failure(e: ExecutionException) => Some(s"the case failed: ${describe(Option(e.getCause).getOrElse(e))}")
      case _                              => None
    }

    val output = state.output.get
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
      if (kept.isEmpty) Map.empty[String, Vector[Either[String, Score]]]
      else
        scorers.map { s =>
          val entry =
            Option(state.scores.get(s.name)).getOrElse(Left(if (timedOut) timeout else crashed.getOrElse("not scored")))
          s.name -> Vector(entry)
        }.toMap
    Ran(
      CaseResult(
        exampleId = example.id,
        promptHash = state.promptHash.get,
        outputs = written.flatMap(_.toOption).filter(_ => kept.isDefined).toVector,
        cached = kept.map(_ => hit).toVector,
        scores = scores,
        error = error
      ),
      kept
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
