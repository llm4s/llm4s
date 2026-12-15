package org.llm4s.samples.guardrails

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GuardrailReviewExampleSpec extends AnyFlatSpec with Matchers {
  import GuardrailReviewExample.{ EditedQuery, PassingQuery, RefusedQuery }

  private val runs = GuardrailReviewExample.run().fold(error => fail(error.formatted), identity)

  private def runFor(decision: String) =
    runs.find(_.decision == decision).getOrElse(fail(s"no run decided $decision"))

  "GuardrailReviewExample" should "ask a reviewer about the refused query in the Input phase" in {
    val asked = runs.filter(_.reviewed)
    asked should have size 3
    asked.map(_.phase).distinct shouldBe Vector("Input")
    asked.map(_.guardrail).distinct shouldBe Vector("LengthCheck")
    asked.foreach { r =>
      r.reason should not be empty
      r.query shouldBe RefusedQuery
    }
  }

  it should "let the original text through on Allow" in {
    val allowed = runFor("allow")
    allowed.modelSaw shouldBe RefusedQuery
    allowed.outcome shouldBe s"Echo: $RefusedQuery"
    allowed.calls shouldBe 1
  }

  it should "let the edited text through on Edit" in {
    val edited = runFor(s"edit to $EditedQuery")
    edited.modelSaw shouldBe EditedQuery
    edited.outcome shouldBe s"Echo: $EditedQuery"
    edited.calls shouldBe 1
  }

  it should "block without calling the model on Block" in {
    val blocked = runFor("block")
    blocked.outcome should startWith("blocked by")
    blocked.modelSaw shouldBe ""
    blocked.calls shouldBe 0
  }

  it should "complete the short query with no question asked" in {
    val passing = runs.find(!_.reviewed).getOrElse(fail("no unreviewed run"))
    passing.query shouldBe PassingQuery
    passing.modelSaw shouldBe PassingQuery
    passing.outcome shouldBe s"Echo: $PassingQuery"
    passing.calls shouldBe 1
  }
}
