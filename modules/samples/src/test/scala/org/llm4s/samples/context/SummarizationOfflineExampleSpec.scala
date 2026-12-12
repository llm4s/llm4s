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
}
