package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.Example
import org.llm4s.types.Result

/** The deterministic scorers (docs/design/llm4s-eval.md, "Scorers"). */
@Experimental
object Scorers {

  /**
   * Passes an output equal to the case's reference, character for character (no trimming, no case folding), and fails
   * any other. A case with no reference is an error, not a fail. Named `exact_match`.
   */
  def exactMatch[I]: Scorer[I, String, String] = new ExactMatch[I]("exact_match")

  final private class ExactMatch[I](val name: String) extends Scorer[I, String, String] {
    val kind: ScorerKind               = ScorerKind.Deterministic
    val fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1")

    def named(n: String): Scorer[I, String, String] = new ExactMatch[I](n)

    def score(example: Example[I, String], output: String, context: CaseContext): Result[Score] =
      example.referenceOutput match {
        case None                       => Left(ValidationError("referenceOutput", "the case has no reference output"))
        case Some(ref) if ref == output => Right(Score.pass())
        case Some(_)                    => Right(Score.fail(Some("does not match the reference")))
      }
  }
}
