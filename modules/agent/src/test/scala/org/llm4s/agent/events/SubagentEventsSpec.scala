package org.llm4s.agent.events

import org.llm4s.agent.AgentId
import org.llm4s.agent.delegation.{ ChildRef, DelegationKeys }
import org.llm4s.agent.graph.{ RunId, ThreadId }
import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SubagentEventsSpec extends AnyFlatSpec with Matchers {
  "BackgroundTaskStarted" should "pin its ids-only v1 payload and durable registration" in {
    val ref = ChildRef(
      ThreadId("p/~task/a/0123456789abcdef01234567"),
      RunId("r"),
      AgentId.unsafe("a"),
      Some(ToolCallId("c")),
      1
    )
    val event = BackgroundTaskStarted(ref)
    SubagentEvents.BackgroundTaskStarted.name shouldBe "agent.background_task_started"
    SubagentEvents.BackgroundTaskStarted.version shouldBe 1
    SubagentEvents.BackgroundTaskStarted.encode(event).render() shouldBe
      """{"child":{"threadId":"p/~task/a/0123456789abcdef01234567","runId":"r","agent":"a","toolCallId":"c","depth":1}}"""
    (SubagentEvents.durable should contain).allOf("agent.background_task_started", "agent.task_ended")
  }

  "the collection state key" should "pin absent and collected wire forms" in {
    DelegationKeys.collected.id.value shouldBe "delegation-background-collected"
    upickle.default.write[Option[IdempotencyKey]](None) shouldBe "null"
    upickle.default.write[Option[IdempotencyKey]](Some(IdempotencyKey("collector"))) shouldBe "\"collector\""
  }
}
