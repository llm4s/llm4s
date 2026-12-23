package org.llm4s.rag.evaluation

import org.llm4s.rag.evaluation.metrics.ContextPrecision
import org.llm4s.testutil.MockLLMClients
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The lenient reading of RAGAS judge replies (#3018): `JudgeValues.bool` and `JudgeValues.int`. */
class JudgeValuesSpec extends AnyFlatSpec with Matchers {

  // Two contexts, only the second relevant: average precision is (1/2) / 1 = 0.5.
  private val sample = EvalSample(
    question = "What is the capital of France?",
    answer = "Paris.",
    contexts = Seq("France is in Europe.", "Paris is the capital of France."),
    groundTruth = Some("The capital of France is Paris.")
  )

  private def precision(judgeReply: String): Double =
    ContextPrecision(new MockLLMClients.SimpleMock(judgeReply)).evaluate(sample).toOption.get.score

  "JudgeValues.bool" should "be true for a true boolean, the number 1 and the yes-like strings" in {
    val trueValues = Seq[ujson.Value](
      ujson.Bool(true),
      ujson.Num(1),
      ujson.Str("true"),
      ujson.Str("TRUE"),
      ujson.Str(" yes "),
      ujson.Str("Y"),
      ujson.Str("1"),
      ujson.Str("\ttrue\n")
    )
    trueValues.foreach(v => withClue(s"$v: ")(JudgeValues.bool(v) shouldBe true))
  }

  it should "be false for everything else" in {
    val falseValues = Seq[ujson.Value](
      ujson.Bool(false),
      ujson.Num(0),
      ujson.Num(2),
      ujson.Num(0.999),
      ujson.Num(-1),
      ujson.Str("no"),
      ujson.Str("false"),
      ujson.Str(""),
      ujson.Str("supported"),
      ujson.Str("yess"),
      ujson.Str("1.0"),
      ujson.Null,
      ujson.Arr(),
      ujson.Arr(ujson.Bool(true)),
      ujson.Obj()
    )
    falseValues.foreach(v => withClue(s"$v: ")(JudgeValues.bool(v) shouldBe false))
  }

  "JudgeValues.int" should "read a whole number, or a string that parses as an Int after trimming" in {
    val cases = Seq[(ujson.Value, Int)](
      ujson.Num(3)       -> 3,
      ujson.Num(-1)      -> -1,
      ujson.Num(2.0)     -> 2,
      ujson.Num(0)       -> 0,
      ujson.Str("3")     -> 3,
      ujson.Str(" 7 ")   -> 7,
      ujson.Str("-4")    -> -4,
      ujson.Str("\t0\n") -> 0
    )
    cases.foreach { case (v, n) => withClue(s"$v: ")(JudgeValues.int(v) shouldBe Some(n)) }
  }

  it should "be None for a fraction, text that is not an Int, and any other JSON value" in {
    val noneValues = Seq[ujson.Value](
      ujson.Num(1.5),
      ujson.Num(Double.NaN),
      ujson.Str("1.5"),
      ujson.Str("three"),
      ujson.Str(""),
      ujson.Str("3 4"),
      ujson.Null,
      ujson.Bool(true),
      ujson.Arr(ujson.Num(1)),
      ujson.Obj()
    )
    noneValues.foreach(v => withClue(s"$v: ")(JudgeValues.int(v) shouldBe None))
  }

  "ContextPrecision" should "score a judge reply with string values the same as one with typed values" in {
    // Out of order: a misread index falls back to the element's position, which would make context 0 relevant
    val typed   = precision("""[{"index": 1, "relevant": true}, {"index": 0, "relevant": false}]""")
    val strings = precision("""[{"index": " 1 ", "relevant": "yes"}, {"index": "0", "relevant": "no"}]""")

    typed shouldBe 0.5
    strings shouldBe typed
  }
}
