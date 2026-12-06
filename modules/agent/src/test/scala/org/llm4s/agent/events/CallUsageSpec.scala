package org.llm4s.agent.events

import org.llm4s.llmconnect.model.TokenUsage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The total is never the sum of the other two, so a field recomputed rather than copied shows. */
class CallUsageSpec extends AnyFlatSpec with Matchers:

  "CallUsage.fromTokenUsage" should "copy each count, with and without thinking tokens" in {
    CallUsage.fromTokenUsage(TokenUsage(10, 20, 31, None)) shouldBe CallUsage(10, 20, 31, None)
    CallUsage.fromTokenUsage(TokenUsage(10, 20, 31, Some(7))) shouldBe CallUsage(10, 20, 31, Some(7))
  }

  "CallUsage.toTokenUsage" should "copy each count, with and without thinking tokens" in {
    val withThinking = CallUsage(1, 2, 4, Some(5)).toTokenUsage
    withThinking.promptTokens shouldBe 1
    withThinking.completionTokens shouldBe 2
    withThinking.totalTokens shouldBe 4
    withThinking.thinkingTokens shouldBe Some(5)

    CallUsage(1, 2, 4, None).toTokenUsage.thinkingTokens shouldBe None
  }

  "CallUsage" should "give back the TokenUsage it was made from" in {
    val plain    = TokenUsage(10, 20, 31, None)
    val thinking = TokenUsage(11, 22, 34, Some(8))

    CallUsage.fromTokenUsage(plain).toTokenUsage shouldBe plain
    CallUsage.fromTokenUsage(thinking).toTokenUsage shouldBe thinking
  }
