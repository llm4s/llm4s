package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ InMemoryCheckpointer, TenantId, ThreadId }
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.security.Secret
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/**
 * `RunSubmitter`'s submit-time validation of a webhook (#2447, run-completion webhooks design, Decision 6; slice H4): a
 * submitter built with a resolver refuses a submission naming a webhook the resolver does not know for the
 * submission's tenant, and one with no resolver refuses any submission naming a webhook, both with
 * `ValidationError("webhook", ...)` and before anything is queued. Expected values are the design's, not the code's.
 */
class RunSubmitterWebhookSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with OptionValues {

  private val agent   = AgentId.of("assistant").value
  private val acme    = TenantId("acme")
  private val globex  = TenantId("globex")
  private val orders  = WebhookName.of("orders").value
  private val billing = WebhookName.of("billing").value

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val Url        = "https://hooks.example.com/T0SECRETPATH/orders?token=QUERYSECRET"
  private val endpoint   = WebhookEndpoint.of(Url, Secret(SecretText)).value

  /** A resolver that knows `orders` for `acme` only, and records every question it is asked. */
  final private class PerTenant extends WebhookEndpoints:
    val asked = new ConcurrentLinkedQueue[(Option[TenantId], WebhookName)]()
    def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] =
      asked.add(tenantId -> name)
      Right(Option.when(tenantId.contains(acme) && name == orders)(RunSubmitterWebhookSpec.this.endpoint))

  /** A queue that counts submits reaching it. */
  final private class Counting(to: RunQueue) extends ForwardingRunQueue(to):
    val submits                        = new AtomicInteger(0)
    override def submit(s: Submission) = { submits.incrementAndGet(); super.submit(s) }

  private def fixture(webhooks: Option[WebhookEndpoints]) =
    val store = InMemoryCheckpointer()
    val queue = new Counting(store.runQueue)
    (store, queue, new RunSubmitter(queue, store, RunQueueSettings.default, webhooks = webhooks))

  private def refusedOnWebhook(result: Result[Ticket]): ValidationError =
    result.left.value match
      case v: ValidationError => v.field shouldBe "webhook"; v
      case other              => fail(s"expected a ValidationError on webhook, got $other")

  private def submit(s: RunSubmitter, thread: String, tenant: Option[TenantId], hook: Option[WebhookName]) =
    s.submit(ThreadId(thread), agent, QueuedInput.query("q"), tenant, webhook = hook)

  "A submitter with no resolver" should "refuse a submission naming a webhook, before anything is queued" in {
    val (store, queue, submitter) = fixture(None)
    refusedOnWebhook(submit(submitter, "t1", Some(acme), Some(orders)))
    queue.submits.get shouldBe 0
    store.runQueue.openEntries(Some(acme), ThreadId("t1")).value shouldBe empty
  }

  it should "queue a submission naming no webhook, as before" in {
    val (store, _, submitter) = fixture(None)
    val ticket                = submit(submitter, "t1", None, None).value
    store.runQueue.entry(None, ticket.entryId).value.webhook shouldBe None
  }

  "A submitter with a resolver" should "queue a submission naming a webhook the resolver knows for its tenant" in {
    val resolver              = new PerTenant
    val (store, _, submitter) = fixture(Some(resolver))
    val ticket                = submit(submitter, "t1", Some(acme), Some(orders)).value
    store.runQueue.entry(Some(acme), ticket.entryId).value.webhook shouldBe Some(orders)
    resolver.asked.asScala.toVector shouldBe Vector(Some(acme) -> orders)
  }

  it should "write the delivery when that entry closes, so the name it validated is the one delivered to" in {
    val (store, _, submitter) = fixture(Some(new PerTenant))
    val ticket                = submit(submitter, "t1", Some(acme), Some(orders)).value
    submitter.cancel(Some(acme), CancelTarget.Entry(ticket.entryId)).value
    store.webhookOutbox.delivery(Some(acme), ticket.entryId).value.value.webhook shouldBe orders
  }

  it should "refuse a name the resolver does not know, before anything is queued" in {
    val (_, queue, submitter) = fixture(Some(new PerTenant))
    refusedOnWebhook(submit(submitter, "t1", Some(acme), Some(billing)))
    queue.submits.get shouldBe 0
  }

  it should "ask with the submission's tenant, so a tenant cannot name another tenant's endpoint" in {
    val resolver              = new PerTenant
    val (_, queue, submitter) = fixture(Some(resolver))
    refusedOnWebhook(submit(submitter, "t1", Some(globex), Some(orders)))
    refusedOnWebhook(submit(submitter, "t2", None, Some(orders)))
    queue.submits.get shouldBe 0
    resolver.asked.asScala.toVector shouldBe Vector(Some(globex) -> orders, None -> orders)
  }

  it should "not ask the resolver for a submission naming no webhook" in {
    val resolver              = new PerTenant
    val (_, queue, submitter) = fixture(Some(resolver))
    submit(submitter, "t1", Some(globex), None).value
    resolver.asked shouldBe empty
    queue.submits.get shouldBe 1
  }

  it should "answer the resolver's own failure, before anything is queued" in {
    val failure = ConfigurationError("the endpoints table is unreachable")
    val failing = new WebhookEndpoints:
      def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] = Left(failure)
    val (_, queue, submitter) = fixture(Some(failing))
    submit(submitter, "t1", Some(acme), Some(orders)).left.value shouldBe failure
    queue.submits.get shouldBe 0
  }

  it should "validate a keyed retry's webhook too, so a retry cannot name an endpoint the first could not" in {
    val (_, queue, submitter) = fixture(Some(new PerTenant))
    val key                   = SubmissionKey.of("req-1").value
    val first = submitter
      .submit(
        ThreadId("t1"),
        agent,
        QueuedInput.query("q"),
        Some(acme),
        submissionKey = Some(key),
        webhook = Some(orders)
      )
      .value
    val again = submitter
      .submit(
        ThreadId("t1"),
        agent,
        QueuedInput.query("q"),
        Some(acme),
        submissionKey = Some(key),
        webhook = Some(orders)
      )
      .value
    again.entryId shouldBe first.entryId
    again.existing shouldBe true
    refusedOnWebhook(
      submitter.submit(
        ThreadId("t1"),
        agent,
        QueuedInput.query("q"),
        Some(acme),
        submissionKey = Some(key),
        webhook = Some(billing)
      )
    )
    queue.submits.get shouldBe 2
  }

  it should "still refuse a reserved submission key first, as before" in {
    val (_, queue, submitter) = fixture(Some(new PerTenant))
    val reserved              = SubmissionKey.of("llm4s:schedule:x").value
    val refused = submitter.submit(
      ThreadId("t1"),
      agent,
      QueuedInput.query("q"),
      Some(acme),
      submissionKey = Some(reserved),
      webhook = Some(billing)
    )
    refused.left.value match
      case v: ValidationError => v.field shouldBe "submissionKey"
      case other              => fail(s"expected the reserved key's refusal, got $other")
    queue.submits.get shouldBe 0
  }

  "A refusal" should "name the webhook, never the endpoint's URL or secret" in {
    val (_, _, submitter) = fixture(Some(new PerTenant))
    val unknown           = refusedOnWebhook(submit(submitter, "t1", Some(globex), Some(orders)))
    val noResolver        = refusedOnWebhook(submit(fixture(None)._3, "t1", Some(acme), Some(orders)))
    for e <- Vector(unknown, noResolver) do
      val text = s"${e.message} ${e.context} $e"
      text should include("orders")
      Vector("T0SECRETPATH", "QUERYSECRET", "hooks.example.com", SecretText, SecretText.stripPrefix("whsec_"))
        .foreach(leak => (text should not).include(leak))
  }
}
