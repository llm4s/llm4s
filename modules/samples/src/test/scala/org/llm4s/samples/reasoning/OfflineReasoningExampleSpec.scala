package org.llm4s.samples.reasoning

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ ReasoningEffort, Thinking }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineReasoningExampleSpec extends AnyFlatSpec with Matchers {
  import OfflineReasoningExample.*

  private lazy val result = OfflineReasoningExample.run().fold(error => fail(error.formatted), identity)

  "OfflineReasoningExample" should "record the reasoning and thinking options passed on each call" in {
    result.calls.size shouldBe 4

    val expectedBudget = Thinking.budget(2048).fold(err => fail(err.formatted), identity)

    result.calls(0).receivedOptions.reasoning shouldBe Some(ReasoningEffort.High)
    result.calls(0).receivedOptions.thinking shouldBe None

    result.calls(1).receivedOptions.thinking shouldBe Some(expectedBudget)
    result.calls(1).receivedOptions.effectiveBudgetTokens shouldBe Some(2048)

    result.calls(2).receivedOptions.thinking shouldBe Some(Thinking.Adaptive)
    result.calls(2).receivedOptions.reasoning shouldBe Some(ReasoningEffort.Low)
    result.calls(2).receivedOptions.effectiveBudgetTokens shouldBe None

    result.calls(3).receivedOptions.reasoning shouldBe Some(ReasoningEffort.Medium)
  }

  it should "return the model's thinking text and thinking tokens on every call" in {
    result.calls.foreach { call =>
      call.completion.thinking shouldBe Some(ThinkingText)
      call.completion.content shouldBe AnswerText
      call.completion.usage.flatMap(_.thinkingTokens) shouldBe Some(ThinkingTokens)
    }
  }

  it should "join the streamed thinking deltas to the thinking text" in {
    result.thinkingDeltas.size should be > 1
    result.thinkingDeltas.mkString shouldBe ThinkingText
    result.contentDeltas.mkString shouldBe AnswerText
  }

  it should "reject a zero thinking budget with a Left ValidationError" in {
    result.invalidBudget should matchPattern { case Left(_: ValidationError) => }
  }
}
