package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ CheckpointStatus, RunId, TenantId, ThreadId }
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * The webhook payload, version 1 (#2447, run-completion webhooks design, Decision 4): pinned byte for byte, since a
 * receiver parses it and the outbox stores it once for every attempt. Its `outcome` is the stored outcome
 * (`EntryOutcome.toJson`, pinned on its own by `EntryOutcomeWireSpec`), with each failure message and cancel note cut
 * to 2,000 characters.
 */
class WebhookPayloadSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with OptionValues {

  private def closed(
    outcome: EntryOutcome,
    tenant: Option[TenantId] = Some(TenantId("acme")),
    key: Option[SubmissionKey] = Some(SubmissionKey.of("req-77").value),
    runs: Vector[String] = Vector("0d0c-run")
  ): QueueEntry =
    QueueEntry
      .stored(
        EntryId.of(912).value,
        ThreadId("support-4411"),
        AgentId.of("assistant").value,
        tenant,
        QueuedInput.query("the question is never in the payload"),
        BusyThreadPolicy.Enqueue,
        key,
        3,
        None,
        Instant.parse("2026-11-22T10:15:02.000100Z"),
        runs.map(r => Attempt(RunId(r), Instant.parse("2026-11-22T10:15:03Z"), "worker-1")),
        admitted = true,
        leaseHolder = None,
        leaseExpiresAt = None,
        outcome = Some(outcome),
        closedAt = Some(Instant.parse("2026-11-22T10:15:30.123456Z")),
        closedAtSeq = Some(42L),
        position = None,
        stopRequest = None
      )
      .withWebhook(Some(WebhookName.of("orders").value))

  private val id = DeliveryId.of(8841).value

  "The webhook payload" should "be version 1 as the design's example has it" in {
    val payload = WebhookPayload.of(id, closed(EntryOutcome.Done(Some("c-19"), Some(CheckpointStatus.Completed))))
    ujson.write(payload) shouldBe
      """{"type":"llm4s.run.closed","version":1,"id":"8841","timestamp":"2026-11-22T10:15:30.123456Z",""" +
      """"data":{"entryId":912,"threadId":"support-4411","agentId":"assistant","tenantId":"acme",""" +
      """"submissionKey":"req-77","submittedAt":"2026-11-22T10:15:02.000100Z","runIds":["0d0c-run"],""" +
      """"outcome":{"state":"done","checkpointId":"c-19","status":"Completed"},"closedAtSeq":42}}"""
  }

  it should "leave out a tenant and a submission key the entry has none of, and list no runs for none" in {
    val payload = WebhookPayload.of(
      id,
      closed(EntryOutcome.Interrupted(Some(EntryId.of(913).value)), tenant = None, key = None, runs = Vector.empty)
    )
    ujson.write(payload("data")) shouldBe
      """{"entryId":912,"threadId":"support-4411","agentId":"assistant",""" +
      """"submittedAt":"2026-11-22T10:15:02.000100Z","runIds":[],""" +
      """"outcome":{"state":"interrupted","by":913},"closedAtSeq":42}"""
  }

  it should "list the entry's runs oldest first" in {
    val payload = WebhookPayload.of(id, closed(EntryOutcome.Done(None, None), runs = Vector("r1", "r2", "r3")))
    payload("data")("runIds").arr.map(_.str).toVector shouldBe Vector("r1", "r2", "r3")
  }

  it should "carry no input" in {
    val payload = ujson.write(WebhookPayload.of(id, closed(EntryOutcome.Done(None, None))))
    (payload should not).include("the question is never in the payload")
  }

  it should "cut each failure message and cancel note to 2,000 characters, never inside a character" in {
    val long   = "x" * 2500
    val failed = WebhookPayload.of(id, closed(EntryOutcome.Failed(FailureReason.RunFailed(long))))
    failed("data")("outcome") shouldBe ujson.Obj("state" -> "failed", "reason" -> "runFailed", "message" -> "x" * 2000)
    val unrunnable = WebhookPayload.of(id, closed(EntryOutcome.Failed(FailureReason.Unrunnable(long))))
    unrunnable("data")("outcome")("message").str shouldBe "x" * 2000
    val noted = WebhookPayload.of(id, closed(EntryOutcome.Cancelled(CancelReason.Requested(Some(long)))))
    noted("data")("outcome") shouldBe ujson.Obj("state" -> "cancelled", "reason" -> "requested", "note" -> "x" * 2000)
    val invalid = WebhookPayload.of(id, closed(EntryOutcome.Failed(FailureReason.OutputInvalid(Vector(long, "short")))))
    invalid("data")("outcome")("errors").arr.map(_.str).toVector shouldBe Vector("x" * 2000, "short")
    // a surrogate pair straddling the cut is dropped whole
    val emoji = "a" * 1999 + "😀" + "b"
    val cut   = WebhookPayload.of(id, closed(EntryOutcome.Failed(FailureReason.RunFailed(emoji))))
    cut("data")("outcome")("message").str shouldBe "a" * 1999
    // a short one is kept as it is
    val short = WebhookPayload.of(id, closed(EntryOutcome.Failed(FailureReason.RunFailed("boom"))))
    short("data")("outcome") shouldBe EntryOutcome.toJson(EntryOutcome.Failed(FailureReason.RunFailed("boom")))
  }
}
