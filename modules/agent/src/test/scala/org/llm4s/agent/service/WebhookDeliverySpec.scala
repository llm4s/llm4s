package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.trace.TraceContext
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * [[WebhookDelivery]] is growth-safe (#3894): `apply` with defaults for the state it starts in, and a `with*` setter per
 * field. Each setter is checked against `apply` with only that field changed, so a setter that writes another field,
 * or leaves its own unchanged, fails.
 */
class WebhookDeliverySpec extends AnyFlatSpec with Matchers with EitherValues {

  private val closed  = Instant.parse("2026-12-06T10:00:00Z")
  private val later   = Instant.parse("2026-12-06T10:05:00Z")
  private val settled = Instant.parse("2026-12-06T10:09:00Z")
  private val trace   = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
  private val orders  = WebhookName.of("orders").value
  private val agent   = AgentId.of("assistant").value

  private def delivery(
    id: DeliveryId = DeliveryId.of(1).value,
    entryId: EntryId = EntryId.of(10).value,
    threadId: ThreadId = ThreadId("t1"),
    agentId: AgentId = agent,
    tenantId: Option[TenantId] = None,
    webhook: WebhookName = orders,
    payload: ujson.Value = ujson.Obj("type" -> "run.completed"),
    trace: Option[TraceContext] = None,
    closedAt: Instant = closed,
    state: DeliveryState = DeliveryState.Pending,
    attempts: Int = 0,
    nextAttemptAt: Option[Instant] = None,
    lastFailure: Option[String] = None,
    settledAt: Option[Instant] = None
  ): WebhookDelivery = WebhookDelivery(
    id,
    entryId,
    threadId,
    agentId,
    tenantId,
    webhook,
    payload,
    trace,
    closedAt,
    state,
    attempts,
    nextAttemptAt,
    lastFailure,
    settledAt
  )

  private val base = delivery()

  "WebhookDelivery.apply" should "start a delivery pending, unattempted, unscheduled, unfailed and unsettled" in {
    val fresh = WebhookDelivery(
      DeliveryId.of(1).value,
      EntryId.of(10).value,
      ThreadId("t1"),
      agent,
      None,
      orders,
      ujson.Obj("type" -> "run.completed"),
      None,
      closed
    )
    fresh.state shouldBe DeliveryState.Pending
    fresh.attempts shouldBe 0
    (fresh.nextAttemptAt, fresh.lastFailure, fresh.settledAt) shouldBe ((None, None, None))
    fresh shouldBe base
  }

  "Each setter" should "change its own field and nothing else" in {
    val other = WebhookName.of("billing").value
    base.withId(DeliveryId.of(2).value) shouldBe delivery(id = DeliveryId.of(2).value)
    base.withEntryId(EntryId.of(11).value) shouldBe delivery(entryId = EntryId.of(11).value)
    base.withThreadId(ThreadId("t2")) shouldBe delivery(threadId = ThreadId("t2"))
    base.withAgentId(AgentId.of("other").value) shouldBe delivery(agentId = AgentId.of("other").value)
    base.withTenantId(TenantId("acme")) shouldBe delivery(tenantId = Some(TenantId("acme")))
    base.withWebhook(other) shouldBe delivery(webhook = other)
    base.withPayload(ujson.Obj("type" -> "run.failed")) shouldBe delivery(payload = ujson.Obj("type" -> "run.failed"))
    base.withTrace(trace) shouldBe delivery(trace = Some(trace))
    base.withClosedAt(later) shouldBe delivery(closedAt = later)
    base.withState(DeliveryState.Delivered) shouldBe delivery(state = DeliveryState.Delivered)
    base.withState(DeliveryState.Dead("gone")) shouldBe delivery(state = DeliveryState.Dead("gone"))
    base.withAttempts(3) shouldBe delivery(attempts = 3)
    base.withNextAttemptAt(later) shouldBe delivery(nextAttemptAt = Some(later))
    base.withLastFailure("HTTP 503") shouldBe delivery(lastFailure = Some("HTTP 503"))
    base.withSettledAt(later) shouldBe delivery(settledAt = Some(later))
  }

  "A value setter" should "equal its Option overload with Some, and the Option overload clear the field with None" in {
    base.withTenantId(TenantId("acme")) shouldBe base.withTenantId(Some(TenantId("acme")))
    base.withTrace(trace) shouldBe base.withTrace(Some(trace))
    base.withNextAttemptAt(later) shouldBe base.withNextAttemptAt(Some(later))
    base.withLastFailure("HTTP 503") shouldBe base.withLastFailure(Some("HTTP 503"))
    base.withSettledAt(later) shouldBe base.withSettledAt(Some(later))

    val full = delivery(
      tenantId = Some(TenantId("acme")),
      trace = Some(trace),
      nextAttemptAt = Some(later),
      lastFailure = Some("HTTP 503"),
      settledAt = Some(settled)
    )
    full.withTenantId(None) shouldBe delivery(
      trace = Some(trace),
      nextAttemptAt = Some(later),
      lastFailure = Some("HTTP 503"),
      settledAt = Some(settled)
    )
    full.withTrace(None).trace shouldBe None
    full.withNextAttemptAt(None).nextAttemptAt shouldBe None
    full.withLastFailure(None).lastFailure shouldBe None
    full.withSettledAt(None).settledAt shouldBe None
    // Distinct instants, so clearing one of the two can be told apart from clearing the other.
    full.withNextAttemptAt(None).settledAt shouldBe Some(settled)
    full.withSettledAt(None).nextAttemptAt shouldBe Some(later)
    full.withTenantId(None).withTrace(None).withNextAttemptAt(None).withLastFailure(None).withSettledAt(None) shouldBe
      base
  }

  "The constructor and copy" should "stay private" in {
    assertDoesNotCompile(
      "new WebhookDelivery(DeliveryId.of(1).value, EntryId.of(1).value, ThreadId(\"t\"), agent, None, orders, " +
        "ujson.Obj(), None, closed, DeliveryState.Pending, 0, None, None, None)"
    )
    assertDoesNotCompile("base.copy(attempts = 1)")
  }
}
