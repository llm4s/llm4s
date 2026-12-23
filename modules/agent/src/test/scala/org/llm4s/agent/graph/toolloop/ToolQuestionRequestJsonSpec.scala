package org.llm4s.agent.graph.toolloop

import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId }
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The stored form of a pending tool question (RFC 0016). The golden strings were written by the code before the answer
 * schema existed: a question without a schema must still be stored byte for byte as they are, and read back from them,
 * or checkpoints written by 1.1 and their question digests change.
 */
class ToolQuestionRequestJsonSpec extends AnyFlatSpec with Matchers {

  private val asked = ToolQuestionRequest(
    "m",
    ToolCall(ToolCallId("c"), "confirm", ujson.Obj("env" -> "prod")),
    ujson.Obj("prompt" -> "deploy?"),
    IdempotencyKey("k")
  )

  private val bare =
    """{"assistantMessageId":"m","call":{"id":"c","name":"confirm","arguments":{"env":"prod"}},"question":{"prompt":"deploy?"},"idempotencyKey":"k"}"""

  private val full =
    """{"assistantMessageId":"m","call":{"id":"c","name":"confirm","arguments":{"env":"prod"}},"question":{"prompt":"deploy?"},"idempotencyKey":"k","approved":true,"phase":"p"}"""

  "A question without an answer schema" should "be stored exactly as 1.1 stored it, and read back from that" in {
    upickle.default.write(asked) shouldBe bare
    upickle.default.read[ToolQuestionRequest](bare) shouldBe asked

    val approved = asked.withApproved(true).withPhase(Some(IdempotencyKey("p")))
    upickle.default.write(approved) shouldBe full
    upickle.default.read[ToolQuestionRequest](full) shouldBe approved
  }
}
