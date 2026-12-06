package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.Example
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

/**
 * Scores one case's output (docs/design/llm4s-eval.md, "Scorers"; the SPI of RFC 0013).
 *
 * The contract an implementation keeps:
 *  - `name` matches `[a-z0-9_.-]+` and is unique in a run; it keys the scores in the record and the thresholds that
 *    refer to them. `Eval.run` refuses an illegal or repeated name before any call.
 *  - A score's value is in [0, 1] ([[Score.of]] refuses anything else).
 *  - A failure is a `Left`: an error, counted under the metric's `errors` and left out of its mean, never a zero.
 *  - The fingerprint changes when what is scored changes, since a changed fingerprint makes the metric incomparable
 *    with its baseline.
 *
 * @tparam I the case's input
 * @tparam R the case's reference output
 * @tparam O the output scored
 */
@Experimental
trait Scorer[I, R, -O] { self =>

  /** The metric's name in the record. */
  def name: String

  /** What kind of check this is. */
  def kind: ScorerKind

  /** What the record pins about this scorer. */
  def fingerprint: ScorerFingerprint

  /** Scores `output` for `example`. */
  def score(example: Example[I, R], output: O, context: CaseContext): Result[Score]

  /** The same scorer under another name; its fingerprint's name changes too, so it is a new metric. */
  def named(n: String): Scorer[I, R, O]

  /** The same scorer, name and fingerprint, on the part of another output that `f` picks. */
  def on[O2](f: O2 => O): Scorer[I, R, O2] = new Scorer[I, R, O2] {
    def name: String                   = self.name
    def kind: ScorerKind               = self.kind
    def fingerprint: ScorerFingerprint = self.fingerprint
    def score(example: Example[I, R], output: O2, context: CaseContext): Result[Score] =
      self.score(example, f(output), context)
    def named(n: String): Scorer[I, R, O2] = self.named(n).on(f)
    // Not cached: the key holds the whole output's hash but not `f`, so a view changed to another part of the same
    // output would hit the score of the old part.
  }

  /**
   * Whether [[Eval.run]] may keep this scorer's scores in the output cache (`EvalOptions.outputCache`): true for
   * llm4s's judge and embedding scorers, whose fingerprint pins all they depend on beyond the case and the output. A
   * scorer of your own is never cached, since its key may need what llm4s cannot see, and neither is an [[on]] view,
   * since its key cannot see the function.
   */
  private[eval] def cacheable: Boolean = false

  /** What a cached score depends on beyond fingerprint, case and output: for `pairwise`, baseline and order. */
  private[eval] def cacheExtra(example: Example[I, R], context: CaseContext): ujson.Value = ujson.Null
}

/** The kinds of scorer. */
@Experimental
enum ScorerKind {

  /** A check computed from the output and the case alone. */
  case Deterministic

  /** An LLM judge. */
  case Judge

  /** An embedding similarity. */
  case Embedding

  /** A check of an agent's trajectory. */
  case Trajectory
}

/**
 * One scorer's verdict on one output.
 *
 * @param value   in [0, 1]
 * @param passed  for a pass/fail check, whether the output passed
 * @param reason  why, for a person reading the record
 * @param details anything else the scorer reports
 * @param judge   the judge that gave the score, for a judge scorer
 */
@Experimental
final case class Score private (
  value: Double,
  passed: Option[Boolean],
  reason: Option[String],
  details: ujson.Obj,
  judge: Option[JudgeRecord]
) {
  def withPassed(passed: Boolean): Score           = copy(passed = Some(passed))
  def withPassed(passed: Option[Boolean]): Score   = copy(passed = passed)
  def withReason(reason: String): Score            = copy(reason = Some(reason))
  def withReason(reason: Option[String]): Score    = copy(reason = reason)
  def withDetails(details: ujson.Obj): Score       = copy(details = details)
  def withJudge(judge: JudgeRecord): Score         = copy(judge = Some(judge))
  def withJudge(judge: Option[JudgeRecord]): Score = copy(judge = judge)
}

object Score {

  /** A score of `value`, refused unless it is in [0, 1], never clamped. */
  def of(
    value: Double,
    passed: Option[Boolean] = None,
    reason: Option[String] = None,
    details: ujson.Obj = ujson.Obj(),
    judge: Option[JudgeRecord] = None
  ): Result[Score] =
    if (value >= 0.0 && value <= 1.0) Right(new Score(value, passed, reason, details, judge))
    else Left(ValidationError("score", s"a score is in [0, 1], but was $value"))

  /** A pass: value 1. */
  def pass(reason: Option[String] = None): Score = new Score(1.0, Some(true), reason, ujson.Obj(), None)

  /** A fail: value 0. */
  def fail(reason: Option[String] = None): Score = new Score(0.0, Some(false), reason, ujson.Obj(), None)
}

/**
 * What a run record pins about a scorer.
 *
 * @param name    the scorer's name
 * @param version the scorer's version, which changes when what it scores changes
 * @param judge   for a judge scorer, the judge
 */
@Experimental
final case class ScorerFingerprint private (name: String, version: String, judge: Option[JudgeRecord]) {
  def withName(name: String): ScorerFingerprint                = copy(name = name)
  def withVersion(version: String): ScorerFingerprint          = copy(version = version)
  def withJudge(judge: JudgeRecord): ScorerFingerprint         = copy(judge = Some(judge))
  def withJudge(judge: Option[JudgeRecord]): ScorerFingerprint = copy(judge = judge)
}

object ScorerFingerprint {
  def apply(name: String, version: String, judge: Option[JudgeRecord] = None): ScorerFingerprint =
    new ScorerFingerprint(name, version, judge)
}

/**
 * An LLM judge, as a record pins it.
 *
 * @param model      the judge's model
 * @param rubricHash the sha-256 of its rubric
 * @param options    the options it was called with
 */
@Experimental
final case class JudgeRecord private (model: ModelName, rubricHash: String, options: ujson.Value) {
  def withModel(model: ModelName): JudgeRecord        = copy(model = model)
  def withRubricHash(rubricHash: String): JudgeRecord = copy(rubricHash = rubricHash)
  def withOptions(options: ujson.Value): JudgeRecord  = copy(options = options)
}

object JudgeRecord {
  def apply(model: ModelName, rubricHash: String, options: ujson.Value = ujson.Obj()): JudgeRecord =
    new JudgeRecord(model, rubricHash, options)
}
