package org.llm4s.samples.streaming

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineEventStreamExampleSpec extends AnyFlatSpec with Matchers {

  private val result = OfflineEventStreamExample.run().fold(error => fail(error.formatted), identity)

  private val replayedNames = result.replayed.map(_.dropWhile(_ != ' ').trim)

  "OfflineEventStreamExample" should "hear the answer live as several text deltas" in {
    result.textDeltas.size should be > 1
    result.textDeltas.mkString shouldBe OfflineEventStreamExample.Answer
  }

  it should "hear the tool call start live" in {
    result.toolCalls shouldBe Vector("get_time")
  }

  it should "replay the durable model-call and tool events" in {
    replayedNames should contain("agent.model_call_completed")
    replayedNames should contain("agent.tool_executed")
  }

  it should "replay no live event" in {
    replayedNames should not contain "agent.text_delta"
    replayedNames should not contain "agent.tool_call_started"
  }
}
