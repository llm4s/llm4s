package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.error.ValidationError
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A webhook's name and a delivery's id (#2447, run-completion webhooks design, §Public API), and the webhook a
 * submission names (Decision 6): part of `sameAs`, so a keyed retry naming another webhook is a different submission.
 */
class WebhookNameSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  "WebhookName" should "take 1 to 64 characters of A-Z a-z 0-9 _ . : -" in {
    WebhookName.of("orders.closed:v1_a-b").value.value shouldBe "orders.closed:v1_a-b"
    WebhookName.of("a" * 64).value.value shouldBe "a" * 64
    WebhookName.of("Z9").isRight shouldBe true
    Vector("", "a" * 65, "has space", "slash/", "https://example.com", "é", "semi;colon").foreach { bad =>
      WebhookName.of(bad).left.value shouldBe a[ValidationError]
    }
  }

  "DeliveryId" should "be positive" in {
    DeliveryId.of(1).value.value shouldBe 1L
    DeliveryId.of(0).left.value shouldBe a[ValidationError]
    DeliveryId.of(-5).left.value shouldBe a[ValidationError]
    Vector(DeliveryId.of(3).value, DeliveryId.of(1).value).sorted.map(_.value) shouldBe Vector(1L, 3L)
  }

  "Submission" should "name no webhook by default, and set one with withWebhook" in {
    val hook = WebhookName.of("orders").value
    val base = Submission(ThreadId("t"), AgentId.of("a").value, QueuedInput.query("q"))
    base.webhook shouldBe None
    base.withWebhook(hook).webhook shouldBe Some(hook)
    base.withWebhook(hook).withWebhook(None).webhook shouldBe None
    Submission(ThreadId("t"), AgentId.of("a").value, QueuedInput.query("q"), webhook = Some(hook)).webhook shouldBe
      Some(hook)
    Submission
      .of(ThreadId("t"), AgentId.of("a").value, QueuedInput.query("q"), Some(TenantId("x")), webhook = Some(hook))
      .value
      .webhook shouldBe Some(hook)
    // the other setters keep it
    base.withWebhook(hook).withMaxAttempts(5).withPriority(2).webhook shouldBe Some(hook)
  }

  it should "count the webhook in sameAs" in {
    val hook  = WebhookName.of("orders").value
    val named = Submission(ThreadId("t"), AgentId.of("a").value, QueuedInput.query("q")).withWebhook(hook)
    named.sameAs(named.withMaxAttempts(7)) shouldBe true
    named.sameAs(named.withWebhook(WebhookName.of("billing").value)) shouldBe false
    named.sameAs(named.withWebhook(None)) shouldBe false
    named.withWebhook(None).sameAs(named) shouldBe false
  }
}
