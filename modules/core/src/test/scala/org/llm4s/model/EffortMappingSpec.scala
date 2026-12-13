package org.llm4s.model

import org.llm4s.llmconnect.model.{ CompletionOptions, ReasoningEffort, RequestAdjustment, RequestOption, Thinking }
import org.llm4s.llmconnect.model.ReasoningEffort._
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** The shared rules that map a requested reasoning level onto what a Claude-style client sends, and report the change. */
class EffortMappingSpec extends AnyFunSuite with Matchers {

  private val lowAndHigh: Set[ReasoningEffort] = Set(Low, High)

  test("nearest keeps a level the provider supports") {
    ReasoningEffort.values.foreach(level => EffortMapping.nearest(level, ReasoningEffort.values.toSet) shouldBe level)
    EffortMapping.nearest(High, lowAndHigh) shouldBe High
  }

  test("nearest picks the closest supported level below or above") {
    EffortMapping.nearest(Minimal, lowAndHigh) shouldBe Low
    EffortMapping.nearest(Max, lowAndHigh) shouldBe High
    EffortMapping.nearest(XHigh, lowAndHigh) shouldBe High
  }

  test("nearest takes the lower level on a tie") {
    EffortMapping.nearest(Medium, lowAndHigh) shouldBe Low
  }

  test("nearest returns the level unchanged when nothing is supported") {
    EffortMapping.nearest(Medium, Set.empty) shouldBe Medium
  }

  test("level reports an Adjusted when the value sent has another name") {
    EffortMapping.level("claude-x", Minimal, "low") shouldBe List(
      RequestAdjustment.Adjusted(RequestOption.Reasoning, "minimal", "low", "claude-x has no minimal level")
    )
  }

  test("level reports nothing when the value sent is the level's own name") {
    EffortMapping.level("claude-x", Low, "low") shouldBe Nil
  }

  test("overriddenByOff reports the reasoning that thinking = Off took precedence over") {
    val options = CompletionOptions().withThinking(Thinking.Off).withReasoning(High)

    EffortMapping.overriddenByOff(options, "thinking disabled") shouldBe List(
      RequestAdjustment.Adjusted(
        RequestOption.Reasoning,
        "high",
        "thinking disabled",
        "thinking = Off takes precedence"
      )
    )
  }

  test("overriddenByOff reports nothing unless thinking is Off and reasoning is set") {
    val adaptive = CompletionOptions().withThinking(Thinking.Adaptive).withReasoning(High)
    val noEffort = CompletionOptions().withThinking(Thinking.Off)
    val noThink  = CompletionOptions().withReasoning(High)

    EffortMapping.overriddenByOff(adaptive, "x") shouldBe Nil
    EffortMapping.overriddenByOff(noEffort, "x") shouldBe Nil
    EffortMapping.overriddenByOff(noThink, "x") shouldBe Nil
  }

  test("reasoningAndThinking is the reasoning drop followed by the thinking drop") {
    val options = CompletionOptions().withReasoning(High).withThinking(Thinking.Adaptive)

    val both = UnmappedOptions.reasoningAndThinking("claude-x", options)

    both should have size 2
    both shouldBe UnmappedOptions.reasoning("claude-x", options) ++ UnmappedOptions.thinking("claude-x", options)
    both.map(_.option) shouldBe List(RequestOption.Reasoning, RequestOption.Thinking)
  }
}
