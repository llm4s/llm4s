package org.llm4s.agent.testkit

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.*
import org.llm4s.agent.service.*
import org.llm4s.error.ValidationError
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant }
import java.util.concurrent.{ CountDownLatch, CyclicBarrier, Executors, TimeUnit }
import scala.annotation.unused
import scala.concurrent.duration.*

/**
 * The contract every [[org.llm4s.agent.service.WebhookOutbox]] must meet (#2447, run-completion webhooks design,
 * Decisions 2 and 7), as a ScalaTest suite. Mix it into a spec and implement [[newStores]] - a store's checkpointer, its
 * run queue and the outbox in the same database:
 *
 * {{{
 * class InMemoryWebhookOutboxContractSpec extends AnyFlatSpec with WebhookOutboxContract:
 *   protected def newStores(clock: java.time.Clock): WebhookOutboxContract.Stores =
 *     val store = InMemoryCheckpointer(clock)
 *     WebhookOutboxContract.Stores(store, store.runQueue, store.webhookOutbox)
 * }}}
 *
 * The cases: the delivery a close writes, read back with the entry's ids and its payload; a second close of the entry
 * refused, leaving that delivery as it was; a take leasing due deliveries with a fresh token, counting the attempt
 * first, at most `limit` of them; lease expiry by the store's clock and takeover with a greater token; a settle under a
 * lease that is no longer current refused ([[org.llm4s.agent.service.QueueError.DeliveryLeaseLost]]), and one under the
 * current lease accepted even once it expired; `Delivered`, `Retry` (due again `after` from the settle, by the store's
 * clock) and `Dead` (the give-up: never taken again); `redeliver` of a dead delivery under the same id; tenant scoping
 * of `delivery` and `redeliver`; `depth`; reclamation of settled deliveries by age, never a pending one; and two takes
 * raced at once, from as many outboxes over the storage ([[sibling]]), leasing disjoint deliveries.
 *
 * Lease expiry and attempt times are judged by the store's clock. By default the store must use the `clock` it is
 * given, and the suite moves a [[ManualClock]]; a store that judges time by a database server's clock overrides
 * [[advanceStoreClock]] and sets [[exactExpiry]] to `false`, as for `RunQueueContract`.
 *
 * Cases may share one database: each uses agent and thread ids of its own and looks only at its own deliveries; the
 * operator's store-wide calls (`take`, `depth`, `reclaim`) are asserted only about those. The `depth` case first moves
 * its clock past every lease and retry an earlier case can have left, so between its reads the counts move by its own
 * deliveries only.
 */
trait WebhookOutboxContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:
  import WebhookOutboxContract.Stores

  /** A store's checkpointer, run queue and webhook outbox for one case, judging time by `clock`. */
  protected def newStores(clock: Clock): Stores

  /** Other stores over the same storage, as another process would open; the default hands `stores` back. */
  protected def sibling(stores: Stores, @unused clock: ManualClock): Stores = stores

  /** Makes the store's time move forward by `by`; the default moves `clock`. */
  protected def advanceStoreClock(@unused stores: Stores, clock: ManualClock, by: FiniteDuration): Unit =
    clock.advance(by)

  /** Whether lease expiries and attempt times are exactly the injected clock's; `false` for a store's own clock. */
  protected def exactExpiry: Boolean = true

  /** How long a case waits for a background step before it fails rather than hangs. */
  protected def contractWait: FiniteDuration = 10.seconds

  private val start = Instant.parse("2026-11-22T10:15:00Z")
  private val ttl   = 30.seconds
  private val hook  = WebhookName.of("orders.closed").toOption.get

  private def unique(): String = java.util.UUID.randomUUID().toString.replace("-", "").take(20)

  final private class Case:
    val clock: ManualClock                = ManualClock(start)
    val stores: Stores                    = newStores(clock)
    val agent: AgentId                    = AgentId.of(s"w-${unique()}").toOption.get
    def queue: RunQueue                   = stores.queue
    def outbox: WebhookOutbox             = stores.outbox
    def now: Instant                      = clock.instant()
    def advance(by: FiniteDuration): Unit = advanceStoreClock(stores, clock, by)

    /** Submits, takes and closes an entry naming `webhook` on a thread of its own, and answers it closed. */
    def closed(
      tenant: Option[TenantId] = None,
      outcome: EntryOutcome = EntryOutcome.Done(Some("c-1"), Some(CheckpointStatus.Completed)),
      webhook: Option[WebhookName] = Some(hook),
      trace: Option[TraceContext] = None
    ): QueueEntry =
      val thread = ThreadId(s"outbox-contract-${unique()}")
      val key    = SubmissionKey.of(s"k-${unique()}").toOption.get
      queue
        .submit(
          Submission(thread, agent, QueuedInput.query("hello"), tenant, BusyThreadPolicy.Enqueue, Some(key))
            .withTraceContext(trace)
            .withWebhook(webhook)
        )
        .value
      val leased = queue.take(TakeRequest("worker", Set(agent), ttl)).value.value
      queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
      queue.close(leased.lease, outcome).value

    /** The delivery `entry`'s close wrote. */
    def deliveryOf(entry: QueueEntry): WebhookDelivery = outbox.delivery(entry.tenantId, entry.id).value.value

    /** The deliveries of `of` a take by `holder` leases now, of any it could lease. */
    def take(of: Set[DeliveryId], holder: String = "dispatcher-1"): Vector[LeasedDelivery] =
      outbox.take(holder, ttl, 10_000).value.filter(l => of.contains(l.delivery.id))

    def takeOne(entry: QueueEntry, holder: String = "dispatcher-1"): LeasedDelivery =
      val taken = take(Set(deliveryOf(entry).id), holder)
      taken should have size 1
      taken.head

  extension [A](result: Result[A])
    private def refused: org.llm4s.error.LLMError = result match
      case Left(error)  => error
      case Right(value) => fail(s"expected a refusal, but the call succeeded with $value")

  private def sameTime(actual: Instant, expected: Instant): Unit =
    if exactExpiry then actual shouldBe expected

  behavior.of("A WebhookOutbox")

  it should "hold one pending delivery for an entry naming a webhook once it closes, with the entry's ids" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    val trace  = TraceContext.random()
    val entry  = c.closed(tenant = tenant, trace = Some(trace))
    val d      = c.deliveryOf(entry)
    d.entryId shouldBe entry.id
    d.threadId shouldBe entry.threadId
    d.agentId shouldBe c.agent
    d.tenantId shouldBe tenant
    d.webhook shouldBe hook
    d.trace shouldBe Some(trace)
    d.closedAt shouldBe entry.closedAt.value
    d.state shouldBe DeliveryState.Pending
    d.attempts shouldBe 0
    d.lastFailure shouldBe None
    d.settledAt shouldBe None
    // due at once
    d.nextAttemptAt.value.isAfter(c.now) shouldBe false
  }

  it should "copy what the payload needs into the delivery when the entry closes" in {
    val c     = Case()
    val entry = c.closed(outcome = EntryOutcome.Failed(FailureReason.RunFailed("boom")))
    val d     = c.deliveryOf(entry)
    d.payload("type").str shouldBe "llm4s.run.closed"
    d.payload("version").num shouldBe 1
    d.payload("id").str shouldBe d.id.value.toString
    d.payload("timestamp").str shouldBe entry.closedAt.value.toString
    val data = d.payload("data")
    data("entryId").num shouldBe entry.id.value.toDouble
    data("threadId").str shouldBe entry.threadId.value
    data("agentId").str shouldBe c.agent.value
    data("submissionKey").str shouldBe entry.submissionKey.value.value
    data.obj.contains("tenantId") shouldBe false
    data("runIds").arr.map(_.str).toVector shouldBe entry.attempts.map(_.runId.value)
    data("outcome") shouldBe EntryOutcome.toJson(EntryOutcome.Failed(FailureReason.RunFailed("boom")))
    data("closedAtSeq").num shouldBe entry.closedAtSeq.value.toDouble
  }

  it should "keep a payload whose text is not ASCII, or holds an unpaired surrogate, as the close built it" in {
    val c = Case()
    Vector("na\u00efve \u2013 \u65e5\u672c\u8a9e \uD83D\uDE00", "cut short \uD83D").foreach { text =>
      // an unvalidated cancel note or error message: the close, and with it the queue, must not fail on it (#3917)
      val entry = c.closed(outcome = EntryOutcome.Failed(FailureReason.RunFailed(text)))
      val built = WebhookPayload.of(c.deliveryOf(entry).id, entry)
      built("data")("outcome") shouldBe EntryOutcome.toJson(EntryOutcome.Failed(FailureReason.RunFailed(text)))
      c.deliveryOf(entry).payload shouldBe built
      // the body a dispatcher signs and sends is rendered from the payload read back, whatever the store's escaping
      ujson.write(c.takeOne(entry).delivery.payload) shouldBe ujson.write(built)
    }
  }

  it should "keep an entry's one delivery as it was when a second close of the entry is refused" in {
    val c      = Case()
    val thread = ThreadId(s"outbox-contract-${unique()}")
    c.queue.submit(Submission(thread, c.agent, QueuedInput.query("hello")).withWebhook(hook)).value
    val lease = c.queue.take(TakeRequest("worker", Set(c.agent), ttl)).value.value.lease
    c.queue.recordAttempt(lease, RunId(s"run-${unique()}")).value
    val outcome   = EntryOutcome.Done(Some("c-1"), Some(CheckpointStatus.Completed))
    val entry     = c.queue.close(lease, outcome).value
    val delivered = c.outbox.settle(c.takeOne(entry).lease, DeliveryResult.Delivered).value
    c.advance(1.second)
    // refused by the queue, whatever the outcome, so no store is asked for a second delivery
    c.queue.close(lease, EntryOutcome.Failed(FailureReason.RunFailed("late"))).refused shouldBe
      QueueError.EntryClosed(entry.id, outcome)
    c.deliveryOf(entry) shouldBe delivered
    c.outbox.take("dispatcher-2", ttl, 10_000).value.filter(_.delivery.entryId == entry.id) shouldBe empty
  }

  it should "lease a due delivery to one holder with a fresh token, counting the attempt before anything is sent" in {
    val c      = Case()
    val entry  = c.closed()
    val leased = c.takeOne(entry)
    leased.delivery.id shouldBe c.deliveryOf(entry).id
    leased.lease.deliveryId shouldBe leased.delivery.id
    leased.delivery.attempts shouldBe 1
    c.deliveryOf(entry).attempts shouldBe 1
    sameTime(leased.takenAt, c.now)
    sameTime(leased.lease.expiresAt, leased.takenAt.plusSeconds(ttl.toSeconds))
    leased.lease.expiresAt.isAfter(leased.takenAt) shouldBe true
    // a live lease keeps it from every other take
    c.take(Set(leased.delivery.id), "dispatcher-2") shouldBe empty
  }

  it should "lease at most `limit` deliveries in one take, each once" in {
    val c       = Case()
    val entries = Vector.fill(3)(c.closed())
    val ids     = entries.map(c.deliveryOf(_).id).toSet
    val first   = c.outbox.take("dispatcher-1", ttl, 2).value
    first should have size 2
    first.map(_.delivery.id).distinct should have size 2
    val rest = c.take(ids)
    (first.map(_.delivery.id).filter(ids) ++ rest.map(_.delivery.id)).toSet shouldBe ids
    c.outbox.take("dispatcher-1", ttl, 0).refused shouldBe a[ValidationError]
  }

  it should "let another holder take a delivery over once its lease expires by the store's clock" in {
    val c      = Case()
    val entry  = c.closed()
    val first  = c.takeOne(entry)
    val lapsed = first.lease
    c.advance(ttl + 1.second)
    val second = c.takeOne(entry, "dispatcher-2")
    second.lease.token.value should be > lapsed.token.value
    second.delivery.attempts shouldBe 2
    second.delivery.id shouldBe first.delivery.id
    // the first holder's settle is refused, whatever it reports
    c.outbox.settle(lapsed, DeliveryResult.Delivered).refused shouldBe
      QueueError.DeliveryLeaseLost(lapsed.deliveryId, lapsed.token)
    c.deliveryOf(entry).state shouldBe DeliveryState.Pending
    c.outbox.settle(second.lease, DeliveryResult.Delivered).value.state shouldBe DeliveryState.Delivered
  }

  it should "accept a settle under the current lease after it expired, while no one took it over" in {
    val c      = Case()
    val entry  = c.closed()
    val leased = c.takeOne(entry)
    c.advance(ttl + 1.second)
    c.outbox.settle(leased.lease, DeliveryResult.Delivered).value.state shouldBe DeliveryState.Delivered
  }

  it should "settle a delivery Delivered once, by the store's clock, and never hand it out again" in {
    val c         = Case()
    val entry     = c.closed()
    val leased    = c.takeOne(entry)
    val delivered = c.outbox.settle(leased.lease, DeliveryResult.Delivered).value
    delivered.state shouldBe DeliveryState.Delivered
    delivered.id shouldBe leased.delivery.id
    delivered.nextAttemptAt shouldBe None
    sameTime(delivered.settledAt.value, c.now)
    c.deliveryOf(entry) shouldBe delivered
    c.outbox.settle(leased.lease, DeliveryResult.Delivered).refused shouldBe
      QueueError.DeliveryLeaseLost(leased.lease.deliveryId, leased.lease.token)
    c.advance(2.hours)
    c.take(Set(delivered.id)) shouldBe empty
  }

  it should "hold a retried delivery back until `after` has passed by the store's clock, keeping its failure" in {
    val c      = Case()
    val entry  = c.closed()
    val leased = c.takeOne(entry)
    // the attempt takes a while: `after` runs from the settle, not from the take
    c.advance(3.seconds)
    val settled = c.now
    val retried = c.outbox.settle(leased.lease, DeliveryResult.Retry(10.seconds, "status 503")).value
    retried.state shouldBe DeliveryState.Pending
    retried.lastFailure shouldBe Some("status 503")
    retried.settledAt shouldBe None
    sameTime(retried.nextAttemptAt.value, settled.plusSeconds(10))
    c.take(Set(retried.id)) shouldBe empty
    c.advance(9.seconds)
    c.take(Set(retried.id)) shouldBe empty
    c.advance(1.second)
    val again = c.takeOne(entry, "dispatcher-2")
    again.delivery.attempts shouldBe 2
    again.delivery.lastFailure shouldBe Some("status 503")
    again.lease.token.value should be > leased.lease.token.value
  }

  it should "give a delivery up when settled Dead: kept with its reason, never handed out again" in {
    val c      = Case()
    val entry  = c.closed()
    val leased = c.takeOne(entry)
    val dead   = c.outbox.settle(leased.lease, DeliveryResult.Dead("not delivered within 24 hours: status 503")).value
    dead.state shouldBe DeliveryState.Dead("not delivered within 24 hours: status 503")
    dead.lastFailure shouldBe Some("not delivered within 24 hours: status 503")
    dead.nextAttemptAt shouldBe None
    sameTime(dead.settledAt.value, c.now)
    c.deliveryOf(entry) shouldBe dead
    c.advance(3.hours)
    c.take(Set(dead.id)) shouldBe empty
  }

  it should "make a dead delivery pending again on redeliver, under the same id, and refuse any other" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    val entry  = c.closed(tenant = tenant)
    val leased = c.takeOne(entry)
    val id     = leased.delivery.id
    c.outbox.redeliver(tenant, id).refused shouldBe a[ValidationError]
    c.outbox.settle(leased.lease, DeliveryResult.Dead("status 410")).value
    c.advance(1.minute)
    val again = c.outbox.redeliver(tenant, id).value
    again.id shouldBe id
    again.state shouldBe DeliveryState.Pending
    again.settledAt shouldBe None
    again.nextAttemptAt.value.isAfter(c.now) shouldBe false
    again.payload shouldBe leased.delivery.payload
    val retaken = c.takeOne(entry)
    retaken.delivery.id shouldBe id
    retaken.delivery.attempts shouldBe 2
    c.outbox.settle(retaken.lease, DeliveryResult.Delivered).value
    c.outbox.redeliver(tenant, id).refused shouldBe a[ValidationError]
  }

  it should "answer delivery and redeliver for the caller's tenant only" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    val other  = Some(TenantId(s"u-${unique()}"))
    val mine   = c.closed(tenant = tenant)
    val plain  = c.closed()
    val leased = c.takeOne(mine)
    c.outbox.settle(leased.lease, DeliveryResult.Dead("status 404")).value
    val id = leased.delivery.id
    c.outbox.delivery(other, mine.id).value shouldBe None
    c.outbox.delivery(None, mine.id).value shouldBe None
    c.outbox.delivery(tenant, plain.id).value shouldBe None
    c.outbox.delivery(None, plain.id).value shouldBe defined
    c.outbox.redeliver(other, id).refused shouldBe QueueError.DeliveryNotFound(id)
    c.outbox.redeliver(None, id).refused shouldBe QueueError.DeliveryNotFound(id)
    c.deliveryOf(mine).state shouldBe DeliveryState.Dead("status 404")
    val unknown = DeliveryId.of(Long.MaxValue).value
    c.outbox.redeliver(tenant, unknown).refused shouldBe QueueError.DeliveryNotFound(unknown)
  }

  it should "count pending deliveries as waiting or leased, and the oldest waiting one's age since its close" in {
    val c = Case()
    // past every lease and retry an earlier case over the same database can have left (the longest case moves its
    // clock a few hours): none of theirs changes state between the reads below, which then count this case's own
    c.advance(7.days)
    val before = c.outbox.depth.value
    val first  = c.closed()
    c.advance(5.seconds)
    val second = c.closed()
    val after  = c.outbox.depth.value
    after.waiting - before.waiting shouldBe 2L
    after.leased shouldBe before.leased
    // the oldest waiting is `first`, closed five seconds ago, when nothing else waits
    if before.waiting == 0L && exactExpiry then after.oldestWaiting shouldBe Some(5.seconds)
    else after.oldestWaiting.value should be >= 0.seconds
    // a take leases every due delivery it reaches, store-wide: count all of them, ours among them
    val all  = c.outbox.take("dispatcher-1", ttl, 10_000).value
    val mine = all.filter(l => l.delivery.entryId == first.id || l.delivery.entryId == second.id)
    mine should have size 2
    val taken = c.outbox.depth.value
    after.waiting - taken.waiting shouldBe all.size.toLong
    taken.leased - after.leased shouldBe all.size.toLong
    val byEntry = mine.map(l => l.delivery.entryId -> l.lease).toMap
    c.outbox.settle(byEntry(second.id), DeliveryResult.Delivered).value
    c.outbox.settle(byEntry(first.id), DeliveryResult.Retry(1.minute, "status 503")).value
    // the delivered one is no longer pending; the retried one waits again, unleased
    val settled = c.outbox.depth.value
    taken.leased - settled.leased shouldBe 2L
    settled.waiting - taken.waiting shouldBe 1L
    c.deliveryOf(first).state shouldBe DeliveryState.Pending
    // a retried delivery's age still runs from its entry's close, not from when it is next due
    c.advance(1.minute)
    if before.waiting == 0L && exactExpiry then c.outbox.depth.value.oldestWaiting shouldBe Some(1.minute + 5.seconds)
  }

  it should "reclaim settled deliveries once their lifetime has passed, oldest first, never a pending one" in {
    val c         = Case()
    val delivered = c.closed()
    val dead      = c.closed()
    val pending   = c.closed()
    val one       = c.takeOne(delivered)
    c.outbox.settle(one.lease, DeliveryResult.Delivered).value
    c.advance(30.minutes)
    val two = c.takeOne(dead)
    c.outbox.settle(two.lease, DeliveryResult.Dead("status 400")).value
    c.advance(31.minutes)
    // the delivered one settled an hour and a minute ago, the dead one 31 minutes ago
    c.outbox.reclaim(1.hour, 0).value shouldBe 0
    c.outbox.reclaim(1.hour, 10_000).value should be >= 1
    c.outbox.delivery(None, delivered.id).value shouldBe None
    c.outbox.delivery(None, dead.id).value shouldBe defined
    c.advance(2.hours)
    c.outbox.reclaim(1.hour, 10_000).value should be >= 1
    c.outbox.delivery(None, dead.id).value shouldBe None
    // a pending delivery is never reclaimed, however old
    c.deliveryOf(pending).state shouldBe DeliveryState.Pending
  }

  it should "keep a delivery's id on every attempt, as its payload names it" in {
    val c     = Case()
    val entry = c.closed()
    val first = c.takeOne(entry)
    c.outbox.settle(first.lease, DeliveryResult.Retry(1.second, "timeout")).value
    c.advance(1.second)
    val second = c.takeOne(entry)
    second.delivery.id shouldBe first.delivery.id
    second.delivery.payload shouldBe first.delivery.payload
    second.delivery.payload("id").str shouldBe first.delivery.id.value.toString
  }

  it should "lease disjoint deliveries to two takes raced at once from two outboxes over the storage" in {
    val c        = Case()
    val entries  = Vector.fill(8)(c.closed())
    val ours     = entries.map(c.deliveryOf(_).id).toSet
    val other    = sibling(c.stores, c.clock)
    val outboxes = Vector(c.outbox, other.outbox)
    val barrier  = new CyclicBarrier(outboxes.size)
    val pool     = Executors.newFixedThreadPool(outboxes.size)
    val answers  = new java.util.concurrent.ConcurrentHashMap[Int, Result[Vector[LeasedDelivery]]]()
    val finished = new CountDownLatch(outboxes.size)
    outboxes.zipWithIndex.foreach { (outbox, i) =>
      pool.execute { () =>
        scala.util.Try(barrier.await(contractWait.toSeconds, TimeUnit.SECONDS))
        scala.util.Try(outbox.take(s"racer-$i", ttl, 10_000)).foreach(answers.put(i, _))
        finished.countDown()
      }
    }
    val allDone = finished.await(contractWait.toSeconds, TimeUnit.SECONDS)
    pool.shutdownNow()
    if !(other eq c.stores) then
      other.checkpointer match
        case closeable: AutoCloseable => closeable.close()
        case _                        => ()
    allDone shouldBe true
    val taken = outboxes.indices.toVector.map(i => Option(answers.get(i)).getOrElse(fail(s"racer $i threw")).value)
    val mine  = taken.map(_.map(_.delivery.id).filter(ours))
    // no delivery leased twice, and every one of ours, all due and unleased, leased by one of the two
    mine(0).toSet.intersect(mine(1).toSet) shouldBe empty
    (mine(0) ++ mine(1)).sorted shouldBe ours.toVector.sorted
    taken.flatten.filter(l => ours(l.delivery.id)).foreach(_.delivery.attempts shouldBe 1)
  }

object WebhookOutboxContract:

  /** A store's checkpointer, its run queue and its webhook outbox, in the same database. */
  final case class Stores(checkpointer: Checkpointer, queue: RunQueue, outbox: WebhookOutbox)
