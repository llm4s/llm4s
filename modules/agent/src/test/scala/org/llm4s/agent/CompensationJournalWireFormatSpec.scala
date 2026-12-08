package org.llm4s.agent

import org.llm4s.agent.AgentFixture._
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer, ThreadId, VersionedJson }
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome }
import org.llm4s.agent.graph.toolloop.{ CompensationRecord, CompensationStatus, CompensationUpdate }
import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicReference

/**
 * The compensation journal's stored JSON (#2454): a thread's checkpoints hold its `CompensationRecord`s under the
 * state key `compensations`, and a task's pending writes hold the `CompensationUpdate`s it made. Stored JSON never
 * changes by accident, so every form is written out here: a change to one of these types that changes a string
 * below needs a schema migration of the key, not an edit to this spec.
 */
class CompensationJournalWireFormatSpec extends AnyFlatSpec with Matchers {

  private val recorded = CompensationRecord(
    AgentId.unsafe("assistant"),
    "book",
    ToolCallId("c1"),
    IdempotencyKey("key-1"),
    ujson.Obj("text" -> "a"),
    ujson.Str("booked:a")
  )

  private val PendingJson =
    """{"agent":"assistant","tool":"book","toolCallId":"c1","idempotencyKey":"key-1","arguments":{"text":"a"},"result":"booked:a","status":"Pending"}"""
  private val CompensatedJson =
    """{"agent":"assistant","tool":"book","toolCallId":"c1","idempotencyKey":"key-1","arguments":{"text":"a"},"result":"booked:a","status":"Compensated"}"""
  private val FailedJson =
    """{"agent":"assistant","tool":"book","toolCallId":"c1","idempotencyKey":"key-1","arguments":{"text":"a"},"result":"booked:a","status":{"$type":"Failed","message":"backend down"}}"""

  private val records = Vector(
    PendingJson     -> recorded,
    CompensatedJson -> recorded.withStatus(CompensationStatus.Compensated),
    FailedJson      -> recorded.withStatus(CompensationStatus.Failed("backend down"))
  )

  "A CompensationRecord" should "be written as this JSON, in every status" in
    records.foreach((json, record) => upickle.default.write(record) shouldBe json)

  it should "be read from this JSON, in every status" in
    records.foreach((json, record) => upickle.default.read[CompensationRecord](json) shouldBe record)

  "A CompensationStatus" should "be written as its name, and a failure as an object holding its message" in {
    upickle.default.write[CompensationStatus](CompensationStatus.Pending) shouldBe "\"Pending\""
    upickle.default.write[CompensationStatus](CompensationStatus.Compensated) shouldBe "\"Compensated\""
    upickle.default.write[CompensationStatus](CompensationStatus.Failed("backend down")) shouldBe
      """{"$type":"Failed","message":"backend down"}"""
    upickle.default.read[CompensationStatus]("\"Pending\"") shouldBe CompensationStatus.Pending
    upickle.default.read[CompensationStatus]("\"Compensated\"") shouldBe CompensationStatus.Compensated
    upickle.default.read[CompensationStatus]("""{"$type":"Failed","message":"backend down"}""") shouldBe
      CompensationStatus.Failed("backend down")
  }

  "A CompensationUpdate" should "be written as this JSON, as a task's pending write holds it" in {
    val updates = Vector[(String, CompensationUpdate)](
      s"""{"$$type":"Recorded","record":$PendingJson}""" -> CompensationUpdate.Recorded(recorded),
      """{"$type":"Settled","key":"key-1","status":"Compensated"}""" ->
        CompensationUpdate.Settled(IdempotencyKey("key-1"), CompensationStatus.Compensated),
      """{"$type":"Settled","key":"key-1","status":{"$type":"Failed","message":"backend down"}}""" ->
        CompensationUpdate.Settled(IdempotencyKey("key-1"), CompensationStatus.Failed("backend down")),
      "\"Reset\"" -> CompensationUpdate.Reset
    )
    updates.foreach { (json, update) =>
      upickle.default.write(update) shouldBe json
      upickle.default.read[CompensationUpdate](json) shouldBe update
    }
  }

  "A thread's checkpoint" should "hold the journal under `compensations`, as an array of records at version 1" in {
    val key = new AtomicReference[IdempotencyKey]()
    val book = AgentTool(SpecTools.spec("book").withCompensation((_, _) => Right(()))) { (args, context) =>
      key.set(context.idempotencyKey)
      ToolOutcome.success(ToolContent.Json(ujson.Str(s"booked:${args.text}")))
    }
    val store = new InMemoryCheckpointer
    val agent = built(
      Agent
        .builder(
          "assistant",
          ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("booked"))
        )
        .withToolSet(SpecTools.set(book))
        .withRuntime(new GraphRuntime(store))
    )
    val thread = ThreadId("pinned")
    agent.run(thread, "book").value.answer shouldBe Some("booked")

    def stored: VersionedJson =
      agent.runtime.history(thread, None, 1).fold(e => fail(e.message), identity).head.snapshot.state("compensations")
    // the call's own key is derived from the run, so it is the one part not written out
    def journal(status: String) = ujson.read(
      s"""[{"agent":"assistant","tool":"book","toolCallId":"c1","idempotencyKey":"${key.get.asString}",""" +
        s""""arguments":{"text":"a"},"result":"booked:a","status":$status}]"""
    )
    stored shouldBe VersionedJson(1, journal("\"Pending\""))

    agent.compensate(thread).isRight shouldBe true
    stored shouldBe VersionedJson(1, journal("\"Compensated\""))
  }

  "A thread that never ran a compensable tool" should "hold no `compensations` entry" in {
    val agent  = plain(ScriptedLLMClient.of(CompletionFixture.simple("hi"), CompletionFixture.simple("again")))
    val thread = ThreadId("unset")
    agent.run(thread, "hello").value.answer shouldBe Some("hi")
    agent.run(thread, "and again").value.answer shouldBe Some("again")
    agent.compensate(thread) shouldBe Right(Vector.empty)
    agent.runtime.history(thread, None, 10).fold(e => fail(e.message), identity).foreach { checkpoint =>
      checkpoint.snapshot.state.keySet should not contain "compensations"
    }
  }
}
