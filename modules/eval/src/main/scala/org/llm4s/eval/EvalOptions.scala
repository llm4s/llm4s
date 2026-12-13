package org.llm4s.eval

import org.llm4s.annotation.Experimental

import java.nio.file.Path
import scala.concurrent.duration._

/**
 * How [[Eval.run]] runs (docs/design/llm4s-eval.md, "The runner").
 *
 * @param concurrency at most this many cases at once
 * @param caseTimeout the time one case's target and scorers together may take; the case is then interrupted and
 *                    recorded with an error
 * @param maxCalls    no new case starts once this many calls (chat and embedding, failed ones included) are recorded;
 *                    cases in flight finish, so a run can overshoot by up to `concurrency` cases' calls
 * @param maxCost     no new case starts once this cost in USD is reached, or once an unpriced call is recorded (its cost
 *                    is unknown, so the limit cannot be checked: use `maxCalls` for a model with no price)
 * @param seed        the run's seed; each case's seed is drawn from it and the case's id
 * @param outputCache a directory that keeps each output, under the target's cache key, and the scores of llm4s's judge
 *                    and embedding scorers, under the scorer's fingerprint, the case, and the output: a later run reads
 *                    them instead of calling the model again. Created if missing; a run refuses one it cannot create
 * @param cacheOpaqueTargets also cache the outputs of targets whose prompt llm4s cannot see (`Target.fn`, an agent, a
 *                    RAG pipeline: any whose `promptHash` is `None`), keyed only on name, version and input; set it
 *                    only if you bump the target's `version` whenever what it runs changes. The key holds no seed,
 *                    so a target that reads `CaseContext.seed` replays its first run's output under any other seed
 * @param meter       the run meter the limits and the run's totals read; `None` reads the sum of the case meters, which
 *                    misses calls a target or scorer does not record there
 * @param labels      written to the record and read from nowhere, e.g. a git sha
 */
@Experimental
final case class EvalOptions private (
  concurrency: Int,
  caseTimeout: FiniteDuration,
  maxCalls: Option[Long],
  maxCost: Option[BigDecimal],
  seed: Long,
  outputCache: Option[Path],
  cacheOpaqueTargets: Boolean,
  meter: Option[Meter],
  labels: Map[String, String]
) {
  def withConcurrency(concurrency: Int): EvalOptions            = copy(concurrency = concurrency)
  def withCaseTimeout(caseTimeout: FiniteDuration): EvalOptions = copy(caseTimeout = caseTimeout)
  def withMaxCalls(maxCalls: Long): EvalOptions                 = copy(maxCalls = Some(maxCalls))
  def withMaxCalls(maxCalls: Option[Long]): EvalOptions         = copy(maxCalls = maxCalls)
  def withMaxCost(maxCost: BigDecimal): EvalOptions             = copy(maxCost = Some(maxCost))
  def withMaxCost(maxCost: Option[BigDecimal]): EvalOptions     = copy(maxCost = maxCost)
  def withSeed(seed: Long): EvalOptions                         = copy(seed = seed)
  def withOutputCache(outputCache: Path): EvalOptions           = copy(outputCache = Some(outputCache))
  def withOutputCache(outputCache: Option[Path]): EvalOptions   = copy(outputCache = outputCache)
  def withCacheOpaqueTargets(cache: Boolean): EvalOptions       = copy(cacheOpaqueTargets = cache)
  def withMeter(meter: Meter): EvalOptions                      = copy(meter = Some(meter))
  def withMeter(meter: Option[Meter]): EvalOptions              = copy(meter = meter)
  def withLabels(labels: Map[String, String]): EvalOptions      = copy(labels = labels)
}

object EvalOptions {
  def apply(
    concurrency: Int = 4,
    caseTimeout: FiniteDuration = 2.minutes,
    maxCalls: Option[Long] = None,
    maxCost: Option[BigDecimal] = None,
    seed: Long = 0L,
    outputCache: Option[Path] = None,
    cacheOpaqueTargets: Boolean = false,
    meter: Option[Meter] = None,
    labels: Map[String, String] = Map.empty
  ): EvalOptions =
    new EvalOptions(concurrency, caseTimeout, maxCalls, maxCost, seed, outputCache, cacheOpaqueTargets, meter, labels)
}
