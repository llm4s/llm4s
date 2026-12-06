package org.llm4s.eval

import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** `Score`, `Scorer`'s `named` and `on`, and `Scorers.exactMatch` (docs/design/llm4s-eval.md, "Scorers"). */
class ScorerSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val context = CaseContext(ExampleId("a"))

  private def example(reference: Option[String]) = Example[String, String](ExampleId("a"), "q", reference)

  "Score.of" should "take a value in [0, 1], ends included" in {
    Score.of(0.0).value.value shouldBe 0.0
    Score.of(1.0).value.value shouldBe 1.0
    Score.of(0.25, passed = Some(true), reason = Some("ok")).value.reason shouldBe Some("ok")
  }

  it should "refuse a value below 0, above 1, or not a number, never clamping it" in {
    Score.of(-0.01).isLeft shouldBe true
    Score.of(1.0001).isLeft shouldBe true
    Score.of(Double.NaN).isLeft shouldBe true
    Score.of(Double.PositiveInfinity).isLeft shouldBe true
  }

  "Score.pass and Score.fail" should "score 1 and 0 with the pass flag set" in {
    Score.pass().value shouldBe 1.0
    Score.pass().passed shouldBe Some(true)
    Score.fail(Some("why")).value shouldBe 0.0
    Score.fail(Some("why")).passed shouldBe Some(false)
    Score.fail(Some("why")).reason shouldBe Some("why")
  }

  "Scorers.exactMatch" should "pass an output equal to the reference and fail any other" in {
    val scorer = Scorers.exactMatch[String]
    scorer.score(example(Some("Paris")), "Paris", context).value shouldBe Score.pass()
    val failed = scorer.score(example(Some("Paris")), "paris", context).value
    failed.value shouldBe 0.0
    failed.passed shouldBe Some(false)
    scorer.score(example(Some("Paris")), "Paris ", context).value.passed shouldBe Some(false)
  }

  it should "be an error, not a zero, for a case with no reference" in {
    Scorers.exactMatch[String].score(example(None), "Paris", context).isLeft shouldBe true
  }

  it should "be named exact_match, a deterministic scorer, version 1, with no judge" in {
    val scorer = Scorers.exactMatch[String]
    scorer.name shouldBe "exact_match"
    scorer.kind shouldBe ScorerKind.Deterministic
    scorer.fingerprint shouldBe ScorerFingerprint("exact_match", "1")
    scorer.fingerprint.judge shouldBe None
  }

  "Scorer.named" should "rename the scorer and its fingerprint" in {
    val renamed = Scorers.exactMatch[String].named("strict")
    renamed.name shouldBe "strict"
    renamed.fingerprint.name shouldBe "strict"
    renamed.fingerprint.version shouldBe "1"
    renamed.score(example(Some("x")), "x", context).value shouldBe Score.pass()
  }

  "Scorer.on" should "score the part of another output that the function picks, under the same name" in {
    final case class Answer(text: String, steps: Int)
    val scorer = Scorers.exactMatch[String].on[Answer](_.text)
    scorer.name shouldBe "exact_match"
    scorer.fingerprint shouldBe Scorers.exactMatch[String].fingerprint
    scorer.kind shouldBe ScorerKind.Deterministic
    scorer.score(example(Some("Paris")), Answer("Paris", 2), context).value shouldBe Score.pass()
    scorer.score(example(Some("Paris")), Answer("Rome", 2), context).value.passed shouldBe Some(false)
  }

  it should "keep `on` when renamed" in {
    final case class Answer(text: String)
    val scorer = Scorers.exactMatch[String].on[Answer](_.text).named("answer_exact")
    scorer.name shouldBe "answer_exact"
    scorer.fingerprint.name shouldBe "answer_exact"
    scorer.score(example(Some("a")), Answer("a"), context).value shouldBe Score.pass()
  }

  "A custom scorer" should "be written by implementing the trait's members" in {
    final class Length(val name: String) extends Scorer[String, String, String] {
      def kind: ScorerKind               = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1")
      def named(n: String): Length       = new Length(n)
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        Score.of(math.min(1.0, output.length / 10.0))
    }
    new Length("length").score(example(None), "abcde", context).value.value shouldBe 0.5
  }

  "JudgeRecord" should "carry the judge's model, rubric hash and options" in {
    val judge = JudgeRecord(ModelName("j"), "r1", ujson.Obj("temperature" -> 0))
    ScorerFingerprint("judge.x", "1", Some(judge)).judge shouldBe Some(judge)
    Score.pass().withJudge(judge).judge shouldBe Some(judge)
  }
}
