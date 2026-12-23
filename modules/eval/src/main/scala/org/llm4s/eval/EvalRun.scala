package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.UsageSummary
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

import java.nio.file.Path
import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/**
 * The record of one run (docs/design/llm4s-eval.md, "The run record"; RFC 0013, item 3): what was run, the score of
 * every case, a summary per metric, and the cost. [[EvalRun.write]] stores it as one JSON file, run-record format 1.
 *
 * @param header  what the run used, and how it ended
 * @param metrics one per scorer, sorted by name
 * @param cases   one per dataset case, sorted by id; a case the run did not reach is listed with an error
 * @param cost    calls, tokens, cost and times: the parts that change from run to run
 */
@Experimental
final case class EvalRun private (
  header: RunHeader,
  metrics: Vector[MetricSummary],
  cases: Vector[CaseResult],
  cost: RunCost
) {
  def withHeader(header: RunHeader): EvalRun               = copy(header = header)
  def withMetrics(metrics: Vector[MetricSummary]): EvalRun = copy(metrics = metrics)
  def withCases(cases: Vector[CaseResult]): EvalRun        = copy(cases = cases)
  def withCost(cost: RunCost): EvalRun                     = copy(cost = cost)

  /** The summary of the metric named `name`. */
  def metric(name: String): Option[MetricSummary] = metrics.find(_.name == name)
}

object EvalRun {

  /** The version of the run-record format [[write]] writes and [[read]] reads. */
  val FormatVersion: Int = 1

  def apply(header: RunHeader, metrics: Vector[MetricSummary], cases: Vector[CaseResult], cost: RunCost): EvalRun =
    new EvalRun(header, metrics, cases, cost)

  /**
   * Reads a run record. A file of a newer format than [[FormatVersion]], or with no version, is refused, as is a field
   * missing or of the wrong type; the error names it.
   */
  def read(path: Path): Result[EvalRun] = RunRecord.read(path)

  /**
   * Writes `run` to `path`, replacing it and creating its directories, as run-record format 1: `"llm4sEvalRun": 1`
   * first, then `header`, `metrics` and `cases` (one per line, cases sorted by id) and `cost`, each in the canonical
   * JSON encoding (keys sorted, no whitespace inside a line, numbers at full precision), and a final newline. So a
   * diff of two records shows the metrics and cases that moved. The file is written beside `path` and moved onto it.
   */
  def write(run: EvalRun, path: Path): Result[Unit] = RunRecord.write(run, path)

  /** Each case's first output, when it is a JSON string: the baseline a pairwise judge compares with. */
  def baselineOutput(run: EvalRun): ExampleId => Option[String] = {
    val outputs = run.cases.flatMap(c => c.outputs.headOption.flatMap(_.strOpt).map(c.exampleId -> _)).toMap
    id => outputs.get(id)
  }
}

/** How a run ended. */
@Experimental
enum RunOutcome {

  /** Every case was started. */
  case Complete

  /** A limit stopped the run before every case was started; the cases not started are listed with an error. */
  case Partial(reason: String)
}

/**
 * What a run used, and how it ended.
 *
 * @param llm4sVersion the llm4s version the run used (`unknown` when the classpath does not say)
 * @param dataset      the dataset: name, content version and size
 * @param target       the target's fingerprint
 * @param models       every model a target output says answered, sorted
 * @param scorers      the scorers' fingerprints, sorted by name
 * @param seed         the run's seed
 * @param repeats      how many times each case ran
 * @param outcome      complete, or partial and why
 * @param cacheHits    outputs read from a cache rather than run
 * @param labels       the caller's labels
 */
@Experimental
final case class RunHeader private (
  llm4sVersion: String,
  dataset: DatasetRef,
  target: TargetFingerprint,
  models: Vector[ModelName],
  scorers: Vector[ScorerFingerprint],
  seed: Long,
  repeats: Int,
  outcome: RunOutcome,
  cacheHits: Int,
  labels: Map[String, String]
) {
  def withLlm4sVersion(llm4sVersion: String): RunHeader          = copy(llm4sVersion = llm4sVersion)
  def withDataset(dataset: DatasetRef): RunHeader                = copy(dataset = dataset)
  def withTarget(target: TargetFingerprint): RunHeader           = copy(target = target)
  def withModels(models: Vector[ModelName]): RunHeader           = copy(models = models)
  def withScorers(scorers: Vector[ScorerFingerprint]): RunHeader = copy(scorers = scorers)
  def withSeed(seed: Long): RunHeader                            = copy(seed = seed)
  def withRepeats(repeats: Int): RunHeader                       = copy(repeats = repeats)
  def withOutcome(outcome: RunOutcome): RunHeader                = copy(outcome = outcome)
  def withCacheHits(cacheHits: Int): RunHeader                   = copy(cacheHits = cacheHits)
  def withLabels(labels: Map[String, String]): RunHeader         = copy(labels = labels)
}

object RunHeader {
  def apply(
    llm4sVersion: String,
    dataset: DatasetRef,
    target: TargetFingerprint,
    models: Vector[ModelName],
    scorers: Vector[ScorerFingerprint],
    seed: Long,
    repeats: Int,
    outcome: RunOutcome,
    cacheHits: Int,
    labels: Map[String, String]
  ): RunHeader =
    new RunHeader(llm4sVersion, dataset, target, models, scorers, seed, repeats, outcome, cacheHits, labels)
}

/**
 * The dataset a run read.
 *
 * @param name    its name
 * @param version the version of its content
 * @param cases   how many cases it holds
 */
@Experimental
final case class DatasetRef private (name: String, version: DatasetVersion, cases: Int) {
  def withName(name: String): DatasetRef               = copy(name = name)
  def withVersion(version: DatasetVersion): DatasetRef = copy(version = version)
  def withCases(cases: Int): DatasetRef                = copy(cases = cases)
}

object DatasetRef {
  def apply(name: String, version: DatasetVersion, cases: Int): DatasetRef = new DatasetRef(name, version, cases)
}

/**
 * One case of a run. Outputs, cache flags and scores hold one entry per repeat.
 *
 * @param exampleId  the case
 * @param promptHash the sha-256 of the prompt the case rendered to, for a target that has one
 * @param outputs    the target's output per repeat, as JSON; empty when the target failed or the case was not run
 * @param cached     per repeat, whether the output was read from a cache
 * @param scores     per scorer name, per repeat: the score, or the scorer's error message
 * @param error      why the case has no output: the target's error, a timeout, or that a limit stopped the run first
 */
@Experimental
final case class CaseResult private (
  exampleId: ExampleId,
  promptHash: Option[String],
  outputs: Vector[ujson.Value],
  cached: Vector[Boolean],
  scores: Map[String, Vector[Either[String, Score]]],
  error: Option[String]
) {
  def withExampleId(exampleId: ExampleId): CaseResult                            = copy(exampleId = exampleId)
  def withPromptHash(promptHash: String): CaseResult                             = copy(promptHash = Some(promptHash))
  def withPromptHash(promptHash: Option[String]): CaseResult                     = copy(promptHash = promptHash)
  def withOutputs(outputs: Vector[ujson.Value]): CaseResult                      = copy(outputs = outputs)
  def withCached(cached: Vector[Boolean]): CaseResult                            = copy(cached = cached)
  def withScores(scores: Map[String, Vector[Either[String, Score]]]): CaseResult = copy(scores = scores)
  def withError(error: String): CaseResult                                       = copy(error = Some(error))
  def withError(error: Option[String]): CaseResult                               = copy(error = error)
}

object CaseResult {
  def apply(
    exampleId: ExampleId,
    promptHash: Option[String],
    outputs: Vector[ujson.Value],
    cached: Vector[Boolean],
    scores: Map[String, Vector[Either[String, Score]]],
    error: Option[String]
  ): CaseResult = new CaseResult(exampleId, promptHash, outputs, cached, scores, error)
}

/**
 * One metric over the run.
 *
 * @param name             the scorer's name
 * @param n                cases scored: every repeat has a score
 * @param errors           cases where the scorer returned an error for some repeat
 * @param missing          cases with no output to score: the target failed, timed out, or a limit stopped the run first
 * @param mean             the mean of every score, over all repeats; `None` when there is none
 * @param passRate         the share of scored cases that passed, a case passing only if every repeat did; `None` when no
 *                         score has a pass flag
 * @param meanInterval     the mean's 95% percentile bootstrap, 1,000 resamples of the cases drawn from the run's seed and
 *                         the metric's name; `None` when there is no mean
 * @param passRateInterval the pass rate's 95% Wilson interval; `None` when there is no pass rate
 */
@Experimental
final case class MetricSummary private (
  name: String,
  n: Int,
  errors: Int,
  missing: Int,
  mean: Option[Double],
  passRate: Option[Double],
  meanInterval: Option[Interval],
  passRateInterval: Option[Interval]
) {
  def withName(name: String): MetricSummary                           = copy(name = name)
  def withN(n: Int): MetricSummary                                    = copy(n = n)
  def withErrors(errors: Int): MetricSummary                          = copy(errors = errors)
  def withMissing(missing: Int): MetricSummary                        = copy(missing = missing)
  def withMean(mean: Option[Double]): MetricSummary                   = copy(mean = mean)
  def withMeanInterval(meanInterval: Option[Interval]): MetricSummary = copy(meanInterval = meanInterval)
  def withPassRate(passRate: Option[Double]): MetricSummary           = copy(passRate = passRate)
  def withPassRateInterval(passRateInterval: Option[Interval]): MetricSummary =
    copy(passRateInterval = passRateInterval)
}

object MetricSummary {

  /** A summary; the intervals default to none, so a summary built by hand may leave them out. */
  def apply(
    name: String,
    n: Int,
    errors: Int,
    missing: Int,
    mean: Option[Double],
    passRate: Option[Double],
    meanInterval: Option[Interval] = None,
    passRateInterval: Option[Interval] = None
  ): MetricSummary = new MetricSummary(name, n, errors, missing, mean, passRate, meanInterval, passRateInterval)
}

/**
 * What a run cost. The totals come from the run meter when one is set, otherwise from the sum of the case meters.
 *
 * @param startedAt      when the run started
 * @param finishedAt     when it finished
 * @param usage          tokens and cost of the chat calls
 * @param calls          chat calls, failed ones included
 * @param embeddingCalls embedding calls
 * @param unpricedCalls  chat calls of unknown cost
 * @param cases          per case, from its case meter
 */
@Experimental
final case class RunCost private (
  startedAt: Instant,
  finishedAt: Instant,
  usage: UsageSummary,
  calls: Long,
  embeddingCalls: Long,
  unpricedCalls: Long,
  cases: Vector[CaseCost]
) {
  def withStartedAt(startedAt: Instant): RunCost        = copy(startedAt = startedAt)
  def withFinishedAt(finishedAt: Instant): RunCost      = copy(finishedAt = finishedAt)
  def withUsage(usage: UsageSummary): RunCost           = copy(usage = usage)
  def withCalls(calls: Long): RunCost                   = copy(calls = calls)
  def withEmbeddingCalls(embeddingCalls: Long): RunCost = copy(embeddingCalls = embeddingCalls)
  def withUnpricedCalls(unpricedCalls: Long): RunCost   = copy(unpricedCalls = unpricedCalls)
  def withCases(cases: Vector[CaseCost]): RunCost       = copy(cases = cases)
}

object RunCost {
  def apply(
    startedAt: Instant,
    finishedAt: Instant,
    usage: UsageSummary,
    calls: Long,
    embeddingCalls: Long,
    unpricedCalls: Long,
    cases: Vector[CaseCost]
  ): RunCost = new RunCost(startedAt, finishedAt, usage, calls, embeddingCalls, unpricedCalls, cases)
}

/**
 * One case's cost, from its case meter.
 *
 * @param exampleId     the case
 * @param calls         chat calls recorded for it
 * @param usage         their tokens and cost
 * @param unpricedCalls those of unknown cost
 * @param latencies     the target's latency per repeat that produced an output
 */
@Experimental
final case class CaseCost private (
  exampleId: ExampleId,
  calls: Long,
  usage: UsageSummary,
  unpricedCalls: Long,
  latencies: Vector[FiniteDuration]
) {
  def withExampleId(exampleId: ExampleId): CaseCost              = copy(exampleId = exampleId)
  def withCalls(calls: Long): CaseCost                           = copy(calls = calls)
  def withUsage(usage: UsageSummary): CaseCost                   = copy(usage = usage)
  def withUnpricedCalls(unpricedCalls: Long): CaseCost           = copy(unpricedCalls = unpricedCalls)
  def withLatencies(latencies: Vector[FiniteDuration]): CaseCost = copy(latencies = latencies)
}

object CaseCost {
  def apply(
    exampleId: ExampleId,
    calls: Long,
    usage: UsageSummary,
    unpricedCalls: Long,
    latencies: Vector[FiniteDuration]
  ): CaseCost = new CaseCost(exampleId, calls, usage, unpricedCalls, latencies)
}
