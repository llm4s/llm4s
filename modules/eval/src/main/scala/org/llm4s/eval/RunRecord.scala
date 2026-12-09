package org.llm4s.eval

import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.{ ModelUsage, UsageSummary }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.concurrent.duration._
import scala.util.Try

/**
 * Run-record format 1, written and read (docs/design/llm4s-eval.md, "The run record"; RFC 0013, item 3).
 *
 * The layout, pinned byte for byte by `EvalRunGoldenSpec`:
 * {{{
 * {"llm4sEvalRun":1,
 * "header":{...},
 * "metrics":[
 * {...},
 * {...}
 * ],
 * "cases":[
 * {...}
 * ],
 * "cost":{...}}
 * }}}
 * with each `{...}` in [[CanonicalJson]] and a final newline. An `Option` that is empty is written as `null`, never
 * left out; the seed as a decimal string, since a JSON number loses a `Long` past 2^53; a cost as a decimal string,
 * since it is a `BigDecimal`; times as ISO-8601; latencies as whole milliseconds; a run outcome as `"Complete"` or
 * `{"partial": "<reason>"}`; a scorer's error as `{"error": "<message>"}` in place of its score.
 */
private[eval] object RunRecord {

  // ---- writing ----

  def write(run: EvalRun, path: Path): Result[Unit] = {
    val bytes = render(run).getBytes(StandardCharsets.UTF_8)
    Try(Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))).toEither
      .flatMap(_ => DatasetFile.replaceAtomically(path, bytes))
      .left
      .map(cannotWrite(path, _))
  }

  /** Why `path` cannot be written; an exception with no message is named by its class, never as `null`. */
  private[eval] def cannotWrite(path: Path, e: Throwable): LLMError =
    ProcessingError("eval-run-write", s"cannot write $path: ${LLMError.describeCause(e)}", Some(e))

  def render(run: EvalRun): String = {
    def list(name: String, items: Vector[ujson.Value]): String =
      if (items.isEmpty) s""""$name":[]"""
      else items.map(CanonicalJson.write).mkString(s""""$name":[\n""", ",\n", "\n]")
    "{\"llm4sEvalRun\":" + EvalRun.FormatVersion + ",\n" +
      "\"header\":" + CanonicalJson.write(header(run.header)) + ",\n" +
      list("metrics", run.metrics.sortBy(_.name).map(metric)) + ",\n" +
      list("cases", run.cases.sortBy(_.exampleId.value).map(caseResult)) + ",\n" +
      "\"cost\":" + CanonicalJson.write(cost(run.cost)) + "}\n"
  }

  private def opt[A](a: Option[A])(f: A => ujson.Value): ujson.Value = a.fold[ujson.Value](ujson.Null)(f)
  private def num(n: Long): ujson.Value                              = ujson.Num(n.toDouble)
  private def money(d: BigDecimal): ujson.Value =
    ujson.Str(if (d.signum == 0) "0" else d.bigDecimal.stripTrailingZeros.toPlainString)

  private def header(h: RunHeader): ujson.Value = ujson.Obj(
    "llm4sVersion" -> h.llm4sVersion,
    "dataset" -> ujson
      .Obj("name" -> h.dataset.name, "version" -> h.dataset.version.value, "cases" -> num(h.dataset.cases.toLong)),
    "target" -> ujson.Obj(
      "name"    -> h.target.name,
      "version" -> h.target.version,
      "model"   -> opt(h.target.model)(m => ujson.Str(m.asString)),
      "options" -> h.target.options
    ),
    "models"    -> ujson.Arr.from(h.models.map(_.asString).sorted.map(ujson.Str(_))),
    "scorers"   -> ujson.Arr.from(h.scorers.sortBy(_.name).map(scorerFingerprint)),
    "seed"      -> ujson.Str(h.seed.toString),
    "repeats"   -> num(h.repeats.toLong),
    "outcome"   -> outcome(h.outcome),
    "cacheHits" -> num(h.cacheHits.toLong),
    "labels"    -> ujson.Obj.from(h.labels.map { case (k, v) => k -> ujson.Str(v) })
  )

  private def outcome(o: RunOutcome): ujson.Value = o match {
    case RunOutcome.Complete        => ujson.Str("Complete")
    case RunOutcome.Partial(reason) => ujson.Obj("partial" -> reason)
  }

  private[eval] def scorerFingerprint(f: ScorerFingerprint): ujson.Value =
    ujson.Obj("name" -> f.name, "version" -> f.version, "judge" -> opt(f.judge)(judge))

  private def judge(j: JudgeRecord): ujson.Value =
    ujson.Obj("model" -> j.model.asString, "rubricHash" -> j.rubricHash, "options" -> j.options)

  private def metric(m: MetricSummary): ujson.Value = ujson.Obj(
    "name"             -> m.name,
    "n"                -> num(m.n.toLong),
    "errors"           -> num(m.errors.toLong),
    "missing"          -> num(m.missing.toLong),
    "mean"             -> opt(m.mean)(ujson.Num(_)),
    "meanInterval"     -> opt(m.meanInterval)(interval),
    "passRate"         -> opt(m.passRate)(ujson.Num(_)),
    "passRateInterval" -> opt(m.passRateInterval)(interval)
  )

  private def interval(i: Interval): ujson.Value =
    ujson.Obj("lower" -> ujson.Num(i.lower), "upper" -> ujson.Num(i.upper))

  private def caseResult(c: CaseResult): ujson.Value = ujson.Obj(
    "exampleId"  -> c.exampleId.value,
    "promptHash" -> opt(c.promptHash)(ujson.Str(_)),
    "outputs"    -> ujson.Arr.from(c.outputs),
    "cached"     -> ujson.Arr.from(c.cached.map(ujson.Bool(_))),
    "scores" -> ujson.Obj.from(c.scores.map { case (name, perRepeat) =>
      name -> ujson.Arr.from(perRepeat.map(_.fold(e => ujson.Obj("error" -> e), score)))
    }),
    "error" -> opt(c.error)(ujson.Str(_))
  )

  /** A score as the record writes it, for the output cache too. */
  private[eval] def score(s: Score): ujson.Value = ujson.Obj(
    "value"   -> ujson.Num(s.value),
    "passed"  -> opt(s.passed)(ujson.Bool(_)),
    "reason"  -> opt(s.reason)(ujson.Str(_)),
    "details" -> s.details,
    "judge"   -> opt(s.judge)(judge)
  )

  private def cost(c: RunCost): ujson.Value = ujson.Obj(
    "startedAt"      -> c.startedAt.toString,
    "finishedAt"     -> c.finishedAt.toString,
    "usage"          -> usage(c.usage),
    "calls"          -> num(c.calls),
    "embeddingCalls" -> num(c.embeddingCalls),
    "unpricedCalls"  -> num(c.unpricedCalls),
    "cases" -> ujson.Arr.from(c.cases.sortBy(_.exampleId.value).map { cc =>
      ujson.Obj(
        "exampleId"     -> cc.exampleId.value,
        "calls"         -> num(cc.calls),
        "usage"         -> usage(cc.usage),
        "unpricedCalls" -> num(cc.unpricedCalls),
        "latencyMillis" -> ujson.Arr.from(cc.latencies.map(l => num(l.toMillis)))
      )
    })
  )

  /** A usage summary as the record writes it, field by field; an agent's outcome (`AgentOutcome`) writes its own so. */
  private[eval] def usage(u: UsageSummary): ujson.Value = {
    val counts = ujson.Obj(
      "requestCount"        -> num(u.requestCount),
      "inputTokens"         -> num(u.inputTokens),
      "outputTokens"        -> num(u.outputTokens),
      "thinkingTokens"      -> num(u.thinkingTokens),
      "cachedTokens"        -> num(u.cachedTokens),
      "cacheCreationTokens" -> num(u.cacheCreationTokens),
      "totalCost"           -> money(u.totalCost)
    )
    counts("byModel") = ujson.Obj.from(u.byModel.map { case (model, m) => model.asString -> modelUsage(m) })
    counts
  }

  private def modelUsage(m: ModelUsage): ujson.Value = ujson.Obj(
    "requestCount"        -> num(m.requestCount),
    "inputTokens"         -> num(m.inputTokens),
    "outputTokens"        -> num(m.outputTokens),
    "thinkingTokens"      -> num(m.thinkingTokens),
    "cachedTokens"        -> num(m.cachedTokens),
    "cacheCreationTokens" -> num(m.cacheCreationTokens),
    "totalCost"           -> money(m.totalCost)
  )

  // ---- reading ----

  /** A decoding failure: where, and why. */
  final private case class Failure(at: String, reason: String)
  private type D[A] = Either[Failure, A]

  def read(path: Path): Result[EvalRun] =
    Try(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).toEither.left
      .map(e => ProcessingError("eval-run-read", s"cannot read $path: ${LLMError.describeCause(e)}", Some(e)))
      .flatMap(text => parse(text).left.map(e => ValidationError(s"$path ${e.field}", e.reason)))

  /** A parse failure, before the file name is added. */
  final case class ParseError(field: String, reason: String)

  def parse(text: String): Either[ParseError, EvalRun] =
    (for {
      json    <- Try(ujson.read(text)).toEither.left.map(e => Failure("file", s"not valid JSON: ${e.getMessage}"))
      root    <- obj(json, "file")
      version <- field(root, "llm4sEvalRun", "").flatMap(long(_, "llm4sEvalRun"))
      _ <-
        if (version == EvalRun.FormatVersion.toLong) Right(())
        else if (version > EvalRun.FormatVersion)
          Left(
            Failure(
              "llm4sEvalRun",
              s"format $version is newer than this llm4s-eval reads (${EvalRun.FormatVersion}); upgrade llm4s-eval"
            )
          )
        else Left(Failure("llm4sEvalRun", s"unknown format $version"))
      header  <- field(root, "header", "").flatMap(readHeader(_, "header"))
      metrics <- field(root, "metrics", "").flatMap(arrOf(_, "metrics")(readMetric))
      cases   <- field(root, "cases", "").flatMap(arrOf(_, "cases")(readCase))
      cost    <- field(root, "cost", "").flatMap(readCost(_, "cost"))
      _       <- consistent(header, cases, cost)
    } yield EvalRun(header, metrics, cases, cost)).left.map(f => ParseError(f.at, f.reason))

  /**
   * What the field types alone do not say: one entry per example id, one output, cache flag and score per repeat, and
   * scores only under the names of the header's scorers.
   */
  private def consistent(header: RunHeader, cases: Vector[CaseResult], cost: RunCost): D[Unit] = {
    val scorerNames = header.scorers.map(_.name).toSet
    val caseIds     = cases.map(_.exampleId.value).toSet
    val costIds     = cost.cases.map(_.exampleId.value).toSet
    // `cost.cases` lists exactly the cases: one entry each (checked as it is read), none for an unknown case
    val unknownCost =
      (costIds -- caseIds).toSeq.sorted.map(id => Failure("cost.cases", s"example id '$id' has no case"))
    val missingCost =
      (caseIds -- costIds).toSeq.sorted.map(id => Failure("cost.cases", s"example id '$id' has no entry"))
    val repeated = cases.groupBy(_.exampleId.value).collect { case (id, cs) if cs.size > 1 => id }.toSeq.sorted
    val problems = repeated.map(id => Failure("cases", s"example id '$id' is repeated")) ++
      cases.zipWithIndex.flatMap { case (c, i) =>
        val at = s"cases[$i]"
        val cached =
          if (c.cached.size == c.outputs.size) None
          else Some(Failure(s"$at.cached", s"has ${c.cached.size} entries for ${c.outputs.size} outputs"))
        val scores = c.scores.toSeq.sortBy(_._1).flatMap { case (name, perRepeat) =>
          if (!scorerNames.contains(name)) Some(Failure(s"$at.scores.$name", "no scorer in the header has this name"))
          else if (perRepeat.size != c.outputs.size)
            Some(Failure(s"$at.scores.$name", s"has ${perRepeat.size} entries for ${c.outputs.size} outputs"))
          else None
        }
        cached.toSeq ++ scores
      }
    (problems ++ unknownCost ++ missingCost).headOption.toLeft(())
  }

  private def sub(at: String, name: String): String = if (at.isEmpty) name else s"$at.$name"

  private def field(o: ujson.Obj, name: String, at: String): D[ujson.Value] =
    o.value.get(name).toRight(Failure(sub(at, name), "missing"))

  private def obj(v: ujson.Value, at: String): D[ujson.Obj] = v match {
    case o: ujson.Obj => Right(o)
    case _            => Left(Failure(at, "not an object"))
  }

  private def str(v: ujson.Value, at: String): D[String] = v.strOpt.toRight(Failure(at, "not a string"))

  private def double(v: ujson.Value, at: String): D[Double] = v.numOpt.toRight(Failure(at, "not a number"))

  private def long(v: ujson.Value, at: String): D[Long] =
    v.numOpt
      .filter(d => d.isWhole && math.abs(d) <= 9007199254740992.0)
      .map(_.toLong)
      .toRight(Failure(at, "not a whole number"))

  private def int(v: ujson.Value, at: String): D[Int] =
    long(v, at).filterOrElse(_.isValidInt, Failure(at, "out of range")).map(_.toInt)

  private def count(v: ujson.Value, at: String): D[Int] = int(v, at).filterOrElse(_ >= 0, Failure(at, "negative"))

  private def countLong(v: ujson.Value, at: String): D[Long] =
    long(v, at).filterOrElse(_ >= 0, Failure(at, "negative"))

  private def unique(ids: Vector[String], at: String): D[Unit] =
    ids.groupBy(identity).collect { case (id, all) if all.size > 1 => id }.toSeq.sorted.headOption match {
      case Some(id) => Left(Failure(at, s"example id '$id' is repeated"))
      case None     => Right(())
    }

  private def bool(v: ujson.Value, at: String): D[Boolean] = v.boolOpt.toRight(Failure(at, "not a boolean"))

  private def nullable[A](v: ujson.Value, at: String)(f: (ujson.Value, String) => D[A]): D[Option[A]] =
    if (v.isNull) Right(None) else f(v, at).map(Some(_))

  private def arrOf[A](v: ujson.Value, at: String)(f: (ujson.Value, String) => D[A]): D[Vector[A]] =
    v.arrOpt.toRight(Failure(at, "not an array")).flatMap { items =>
      items.zipWithIndex.foldLeft[D[Vector[A]]](Right(Vector.empty)) {
        case (Right(acc), (item, i)) => f(item, s"$at[$i]").map(acc :+ _)
        case (left, _)               => left
      }
    }

  private def mapOf[A](v: ujson.Value, at: String)(f: (ujson.Value, String) => D[A]): D[Map[String, A]] =
    obj(v, at).flatMap { o =>
      o.value.toSeq.foldLeft[D[Map[String, A]]](Right(Map.empty)) {
        case (Right(acc), (k, item)) => f(item, sub(at, k)).map(a => acc.updated(k, a))
        case (left, _)               => left
      }
    }

  /** Reads field `name` of `o` with `f`. */
  private def get[A](o: ujson.Obj, at: String, name: String)(f: (ujson.Value, String) => D[A]): D[A] =
    field(o, name, at).flatMap(f(_, sub(at, name)))

  private def readHeader(v: ujson.Value, at: String): D[RunHeader] =
    for {
      o       <- obj(v, at)
      version <- get(o, at, "llm4sVersion")(str)
      dataset <- get(o, at, "dataset")(readDataset)
      target  <- get(o, at, "target")(readTarget)
      models  <- get(o, at, "models")(arrOf(_, _)(str))
      scorers <- get(o, at, "scorers")(arrOf(_, _)(readScorerFingerprint))
      seed <- get(o, at, "seed")((s, p) =>
        str(s, p).flatMap(x => x.toLongOption.toRight(Failure(p, "not a whole number")))
      )
      repeats   <- get(o, at, "repeats")(count)
      outcome   <- get(o, at, "outcome")(readOutcome)
      cacheHits <- get(o, at, "cacheHits")(count)
      labels    <- get(o, at, "labels")(mapOf(_, _)(str))
    } yield RunHeader(
      version,
      dataset,
      target,
      models.map(ModelName(_)),
      scorers,
      seed,
      repeats,
      outcome,
      cacheHits,
      labels
    )

  private def readDataset(v: ujson.Value, at: String): D[DatasetRef] =
    for {
      o       <- obj(v, at)
      name    <- get(o, at, "name")(str)
      version <- get(o, at, "version")(str)
      cases   <- get(o, at, "cases")(count)
    } yield DatasetRef(name, DatasetVersion(version), cases)

  private def readTarget(v: ujson.Value, at: String): D[TargetFingerprint] =
    for {
      o       <- obj(v, at)
      name    <- get(o, at, "name")(str)
      version <- get(o, at, "version")(str)
      model   <- get(o, at, "model")(nullable(_, _)(str))
      options <- field(o, "options", at)
    } yield TargetFingerprint(name, version, model.map(ModelName(_)), options)

  private def readOutcome(v: ujson.Value, at: String): D[RunOutcome] = v match {
    case ujson.Str("Complete") => Right(RunOutcome.Complete)
    case o: ujson.Obj if o.value.keySet == Set("partial") =>
      str(o("partial"), sub(at, "partial")).map(RunOutcome.Partial(_))
    case _ => Left(Failure(at, "neither \"Complete\" nor {\"partial\": reason}"))
  }

  private def readScorerFingerprint(v: ujson.Value, at: String): D[ScorerFingerprint] =
    for {
      o       <- obj(v, at)
      name    <- get(o, at, "name")(str)
      version <- get(o, at, "version")(str)
      judge   <- get(o, at, "judge")(nullable(_, _)(readJudge))
    } yield ScorerFingerprint(name, version, judge)

  private def readJudge(v: ujson.Value, at: String): D[JudgeRecord] =
    for {
      o          <- obj(v, at)
      model      <- get(o, at, "model")(str)
      rubricHash <- get(o, at, "rubricHash")(str)
      options    <- field(o, "options", at)
    } yield JudgeRecord(ModelName(model), rubricHash, options)

  private def readMetric(v: ujson.Value, at: String): D[MetricSummary] =
    for {
      o        <- obj(v, at)
      name     <- get(o, at, "name")(str)
      n        <- get(o, at, "n")(count)
      errors   <- get(o, at, "errors")(count)
      missing  <- get(o, at, "missing")(count)
      mean     <- get(o, at, "mean")(nullable(_, _)(double))
      meanCI   <- get(o, at, "meanInterval")(nullable(_, _)(readInterval))
      passRate <- get(o, at, "passRate")(nullable(_, _)(double))
      passCI   <- get(o, at, "passRateInterval")(nullable(_, _)(readInterval))
      _ <-
        if (mean.isEmpty && meanCI.isDefined) Left(Failure(sub(at, "meanInterval"), "set, but there is no mean"))
        else if (passRate.isEmpty && passCI.isDefined)
          Left(Failure(sub(at, "passRateInterval"), "set, but there is no pass rate"))
        else Right(())
    } yield MetricSummary(name, n, errors, missing, mean, passRate, meanCI, passCI)

  private def readInterval(v: ujson.Value, at: String): D[Interval] =
    for {
      o     <- obj(v, at)
      lower <- get(o, at, "lower")(double)
      upper <- get(o, at, "upper")(double)
      i     <- Interval.of(lower, upper).left.map(e => Failure(at, e.message))
    } yield i

  private def readCase(v: ujson.Value, at: String): D[CaseResult] =
    for {
      o          <- obj(v, at)
      id         <- get(o, at, "exampleId")(str)
      promptHash <- get(o, at, "promptHash")(nullable(_, _)(str))
      outputs    <- get(o, at, "outputs")((a, p) => a.arrOpt.map(_.toVector).toRight(Failure(p, "not an array")))
      cached     <- get(o, at, "cached")(arrOf(_, _)(bool))
      scores     <- get(o, at, "scores")(mapOf(_, _)(arrOf(_, _)(readScoreEntry)))
      error      <- get(o, at, "error")(nullable(_, _)(str))
    } yield CaseResult(ExampleId(id), promptHash, outputs, cached, scores, error)

  /** A score as [[score]] writes it, or `None`: what the output cache reads back. */
  private[eval] def readScore(v: ujson.Value): Option[Score] =
    readScoreEntry(v, "score").toOption.flatMap(_.toOption)

  private def readScoreEntry(v: ujson.Value, at: String): D[Either[String, Score]] =
    obj(v, at).flatMap { o =>
      if (o.value.keySet == Set("error")) str(o("error"), sub(at, "error")).map(Left(_))
      else
        for {
          value   <- get(o, at, "value")(double)
          passed  <- get(o, at, "passed")(nullable(_, _)(bool))
          reason  <- get(o, at, "reason")(nullable(_, _)(str))
          details <- get(o, at, "details")(obj)
          judge   <- get(o, at, "judge")(nullable(_, _)(readJudge))
          score <- Score
            .of(value, passed, reason, details, judge)
            .left
            .map(e => Failure(sub(at, "value"), e.message))
        } yield Right(score)
    }

  private def readCost(v: ujson.Value, at: String): D[RunCost] =
    for {
      o              <- obj(v, at)
      startedAt      <- get(o, at, "startedAt")(instant)
      finishedAt     <- get(o, at, "finishedAt")(instant)
      usage          <- get(o, at, "usage")(readUsage)
      calls          <- get(o, at, "calls")(countLong)
      embeddingCalls <- get(o, at, "embeddingCalls")(countLong)
      unpricedCalls  <- get(o, at, "unpricedCalls")(countLong)
      cases          <- get(o, at, "cases")(arrOf(_, _)(readCaseCost))
      _              <- unique(cases.map(_.exampleId.value), sub(at, "cases"))
    } yield RunCost(startedAt, finishedAt, usage, calls, embeddingCalls, unpricedCalls, cases)

  private def readCaseCost(v: ujson.Value, at: String): D[CaseCost] =
    for {
      o             <- obj(v, at)
      id            <- get(o, at, "exampleId")(str)
      calls         <- get(o, at, "calls")(countLong)
      usage         <- get(o, at, "usage")(readUsage)
      unpricedCalls <- get(o, at, "unpricedCalls")(countLong)
      latencies     <- get(o, at, "latencyMillis")(arrOf(_, _)(countLong))
    } yield CaseCost(ExampleId(id), calls, usage, unpricedCalls, latencies.map(_.millis))

  private def instant(v: ujson.Value, at: String): D[Instant] =
    str(v, at).flatMap(s => Try(Instant.parse(s)).toOption.toRight(Failure(at, "not an ISO-8601 instant")))

  private def bigDecimal(v: ujson.Value, at: String): D[BigDecimal] =
    str(v, at).flatMap(s => Try(BigDecimal(s)).toOption.toRight(Failure(at, "not a decimal string")))

  final private case class Counts(
    requests: Long,
    input: Long,
    output: Long,
    thinking: Long,
    cached: Long,
    cacheCreation: Long,
    cost: BigDecimal
  )

  private def readCounts(o: ujson.Obj, at: String): D[Counts] =
    for {
      requests      <- get(o, at, "requestCount")(countLong)
      input         <- get(o, at, "inputTokens")(countLong)
      output        <- get(o, at, "outputTokens")(countLong)
      thinking      <- get(o, at, "thinkingTokens")(countLong)
      cached        <- get(o, at, "cachedTokens")(countLong)
      cacheCreation <- get(o, at, "cacheCreationTokens")(countLong)
      cost          <- get(o, at, "totalCost")(bigDecimal)
    } yield Counts(requests, input, output, thinking, cached, cacheCreation, cost)

  /** A usage summary [[usage]] wrote; `Left` says where and why it does not read. */
  private[eval] def readUsage(v: ujson.Value): Either[String, UsageSummary] =
    readUsage(v, "usage").left.map(f => s"${f.at}: ${f.reason}")

  private def readUsage(v: ujson.Value, at: String): D[UsageSummary] =
    for {
      o <- obj(v, at)
      c <- readCounts(o, at)
      byModel <- get(o, at, "byModel")(
        mapOf(_, _)((m, p) =>
          obj(m, p).flatMap(readCounts(_, p)).map { mc =>
            ModelUsage(mc.requests, mc.input, mc.output, mc.thinking, mc.cost, mc.cached, mc.cacheCreation)
          }
        )
      )
    } yield UsageSummary(
      requestCount = c.requests,
      inputTokens = c.input,
      outputTokens = c.output,
      thinkingTokens = c.thinking,
      totalCost = c.cost,
      byModel = byModel.map { case (k, m) => ModelName(k) -> m },
      cachedTokens = c.cached,
      cacheCreationTokens = c.cacheCreation
    )
}
