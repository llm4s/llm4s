package org.llm4s.samples.context

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SummarizationOfflineExampleSpec extends AnyFlatSpec with Matchers with EitherValues {
  "SummarizationOfflineExample" should "summarise only after six messages and preserve every turn" in {
    val turns = SummarizationOfflineExample.run().value
    turns.map(_.stored) shouldBe Vector(2, 4, 6, 8, 10)
    turns.take(3).foreach { turn =>
      turn.summaryCalls shouldBe 0
      turn.hasSummary shouldBe false
    }
    turns.drop(3).foreach { turn =>
      turn.summaryCalls should be > 0
      turn.hasSummary shouldBe true
      turn.sent should be < turn.stored - 1
    }
  }

  it should "return an error when the script runs out of replies" in {
    SummarizationOfflineExample.reply(5).value.content shouldBe "Visit Sintra."
    SummarizationOfflineExample.reply(6).left.value.message should include("No scripted reply for turn 6")
  }
}
