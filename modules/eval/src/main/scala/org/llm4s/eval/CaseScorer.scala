package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.Example
import org.llm4s.types.Result

/**
 * A scorer of a whole case across its repeats, rather than of one output (docs/design/llm4s-eval.md, "Choices made in
 * slice (g)"): `SelfConsistency` compares a case's repeats with each other.
 *
 * It is a [[Scorer]], so it goes in `Eval.run`'s scorer list with the others. [[Eval.run]] calls [[scoreCase]] once per
 * case, after every repeat produced an output, with the outputs in repeat order and the context of repeat 0, and writes
 * the one score (or error) into every repeat's slot of the metric: so the metric's mean over repeats is its mean over
 * cases, and a case passes when its score passes. A case one of whose repeats produced no output keeps no output (see
 * `EvalOptions.repeats`), so it is not scored. The output caches keep no case score.
 *
 * Scored alone, one output is one repeat: [[score]] is [[scoreCase]] on that output.
 *
 * @tparam I the case's input
 * @tparam R the case's reference output
 * @tparam O the output scored
 */
@Experimental
trait CaseScorer[I, R, -O] extends Scorer[I, R, O] { self =>

  /** Scores `example` across `outputs`, its repeats' outputs in repeat order. */
  def scoreCase(example: Example[I, R], outputs: Vector[O], context: CaseContext): Result[Score]

  /** [[scoreCase]] on this one output. */
  final def score(example: Example[I, R], output: O, context: CaseContext): Result[Score] =
    scoreCase(example, Vector(output), context)

  /** The same scorer under another name; its fingerprint's name changes too, so it is a new metric. */
  def named(n: String): CaseScorer[I, R, O]

  /** The same scorer, name and fingerprint, on the part of each output that `f` picks; still a case scorer. */
  override def on[O2](f: O2 => O): CaseScorer[I, R, O2] = new CaseScorer[I, R, O2] {
    def name: String                   = self.name
    def kind: ScorerKind               = self.kind
    def fingerprint: ScorerFingerprint = self.fingerprint
    def scoreCase(example: Example[I, R], outputs: Vector[O2], context: CaseContext): Result[Score] =
      self.scoreCase(example, outputs.map(f), context)
    def named(n: String): CaseScorer[I, R, O2] = self.named(n).on(f)
  }
}
