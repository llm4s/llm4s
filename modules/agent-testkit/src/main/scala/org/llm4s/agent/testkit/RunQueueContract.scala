package org.llm4s.agent.testkit

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.*
import org.llm4s.agent.service.*
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result
import org.scalatest.{ Assertion, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, Executors, TimeUnit }
import scala.annotation.unused
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The contract every [[org.llm4s.agent.service.RunQueue]] must meet (design 4.55), as a ScalaTest suite. Mix it into a
 * spec and implement [[newStores]] - a store's checkpointer and the queue that lives in the same database:
 *
 * {{{
 * class SqliteRunQueueContractSpec extends AnyFlatSpec with RunQueueContract:
 *   protected def newStores(clock: java.time.Clock): RunQueueContract.Stores =
 *     val store = SqliteCheckpointer.open(freshDatabaseFile(), clock).toOption.get
 *     RunQueueContract.Stores(store, store.runQueue)
 * }}}
 *
 * The cases are the ones the `RunQueue` Scaladoc states: submission - entries read back as submitted (the submitter's
 * trace context included, kept through a reopen and a retried key), ids in
 * submission order, the per-thread run order of rule 5 (an attempted entry first, then each tenant's entries together,
 * by its oldest, `Interrupt` entries first within a tenant, then the rest, each by id; a later `Interrupt` closing an
 * earlier one that has not started), `Reject` refused while the thread has an open entry or a live claim of the
 * submitter's tenant, another tenant's never refusing or counted in a position (#3085), and submission keys looked up
 * or inserted per tenant; cancel and interrupt (W3) -
 * an entry not started closed at once, a started one asked to stop durably, the request answered with its renewals
 * and takes, a cancel never replaced by an interrupt, per tenant, and each close reported only to the call that made it,
 * of two cancels or two `Interrupt` submissions raced at once (#2368); tenant scoping and the `TicketExpired` /
 * `TicketNotFound` answers; leases - only a thread's head taken, the oldest head first, one live lease per thread,
 * takeover once a lease expires by the store's clock with a greater token, renewal, release and every call under a
 * replaced lease refused; attempts - recorded with their run ids, a reused run id refused, `maxAttempts` bounding
 * them, and a thread deleted since submission closing its entry `Cancelled(ThreadDeleted)`; closes, their outcomes read
 * back, `awaitClosed` and reclamation by ticket lifetime; rule 4's evidence - `Checkpointer.prune` keeping the newest
 * checkpoint of an open entry's runs; one lease of many takes raced at once from as many queues over the storage; and,
 * for metrics (design 4.59), a take's `expiredLease` mark and each agent's `depth`; and the take order between threads
 * (#3370) - priority first, then an agent's tenants in turn, then id, a thread's own order kept, and `after` by id alone.
 *
 * Lease expiry and close times are judged by the store's clock. By default the store must use the `clock` it is given,
 * and the suite moves a [[ManualClock]]; a store that judges time by a database server's clock overrides
 * [[advanceStoreClock]] and sets [[exactExpiry]] to `false`, as for `CheckpointerContract`. A durable store overrides
 * [[reopen]] and [[sibling]].
 *
 * Cases may share one database: each uses thread ids and agent ids of its own, and takes only its own agents' entries;
 * such a store overrides [[deliveryIdsOf]], so a case reads only its own entries' webhook deliveries.
 */
trait RunQueueContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:
  import RunQueueContract.Stores

  /** A store's checkpointer and run queue for one case, judging time by `clock`. */
  protected def newStores(clock: Clock): Stores

  /** Closes `stores` and opens their storage again, as a restarted process would. The default hands them back. */
  protected def reopen(stores: Stores, @unused clock: ManualClock): Stores = stores

  /** Other stores over the same storage, as another process would open; the default hands `stores` back. */
  protected def sibling(stores: Stores, @unused clock: ManualClock): Stores = stores

  /** Closes stores a case opened besides its own ([[sibling]]). The default closes an `AutoCloseable` checkpointer. */
  protected def closeExtra(stores: Stores): Unit = stores.checkpointer match
    case closeable: AutoCloseable => closeable.close()
    case _                        => ()

  /** Makes the store's time move forward by `by`; the default moves `clock`. */
  protected def advanceStoreClock(@unused stores: Stores, clock: ManualClock, by: FiniteDuration): Unit =
    clock.advance(by)

  /**
   * Makes entry `entryId`'s stored input one this build cannot read, as a newer build's or a hand edit might
   * (#3091), answering whether the store can; the case that needs it is cancelled when it cannot. The default cannot.
   */
  protected def spoilInput(@unused stores: Stores, @unused entryId: EntryId): Boolean = false

  /**
   * The webhook outbox in the same database as `stores`' queue (#2447), whose deliveries the queue's closes write; the
   * cases that read deliveries are cancelled when the store keeps none, and the store must then refuse a submission
   * that names a webhook. The default keeps none.
   */
  protected def webhookOutbox(@unused stores: Stores): Option[WebhookOutbox] = None

  /**
   * The ids of every delivery the store holds for entry `entryId` (#2447), read without leasing any: what the cases
   * check "exactly one delivery" by. `None`, the default, has a case lease every due delivery of the outbox to count
   * them, which suits only a store each case has to itself; a store whose cases share a database overrides it, so no
   * case leases another case's deliveries.
   */
  protected def deliveryIdsOf(@unused stores: Stores, @unused entryId: EntryId): Option[Vector[DeliveryId]] = None

  /** Whether lease expiries and close times are exactly the injected clock's; `false` for a store's own clock. */
  protected def exactExpiry: Boolean = true

  /** How long a case waits for a background step before it fails rather than hangs. */
  protected def contractWait: FiniteDuration = 10.seconds

  private val start = Instant.parse("2026-10-21T12:00:00Z")
  private val ttl   = 30.seconds

  private def unique(): String = java.util.UUID.randomUUID().toString.replace("-", "").take(20)

  final private class Case:
    val clock: ManualClock                = ManualClock(start)
    @volatile private var current         = newStores(clock)
    val agent: AgentId                    = AgentId.of(s"a-${unique()}").toOption.get
    val other: AgentId                    = AgentId.of(s"b-${unique()}").toOption.get
    val thread: ThreadId                  = newThread()
    def newThread(): ThreadId             = ThreadId(s"queue-contract-${unique()}")
    def stores: Stores                    = current
    def queue: RunQueue                   = current.queue
    def checkpointer: Checkpointer        = current.checkpointer
    def reopened(): Unit                  = current = reopen(current, clock)
    def another(): Stores                 = sibling(current, clock)
    def advance(by: FiniteDuration): Unit = advanceStoreClock(current, clock, by)

    def submit(
      on: ThreadId = thread,
      input: QueuedInput = QueuedInput.query("hello"),
      policy: BusyThreadPolicy = BusyThreadPolicy.Enqueue,
      tenant: Option[TenantId] = None,
      key: Option[String] = None,
      maxAttempts: Int = 3,
      by: AgentId = agent,
      priority: Int = 0
    ): Result[Ticket] =
      queue.submit(
        Submission(on, by, input, tenant, policy, key.map(SubmissionKey.of(_).toOption.get), maxAttempts)
          .withPriority(priority)
      )

    def take(holder: String = "worker-1", agents: Set[AgentId] = Set(agent)): Option[LeasedEntry] =
      queue.take(TakeRequest(holder, agents, ttl)).value

    def entry(id: EntryId, tenant: Option[TenantId] = None): QueueEntry = queue.entry(tenant, id).value

    def ids(on: ThreadId = thread, tenant: Option[TenantId] = None): Vector[EntryId] =
      queue.openEntries(tenant, on).value.map(_.id)

    /** Commits checkpoint `id` on `on` as run `run`, under a fresh claim it then releases, with one event. */
    def commitAs(run: String, id: String, on: ThreadId = thread, status: CheckpointStatus = CheckpointStatus.Running) =
      tryCommit(run, id, on, status).value

    /** [[commitAs]], answering the commit's result; `retract` retracts the turn, as a blocked run's close does. */
    def tryCommit(
      run: String,
      id: String,
      on: ThreadId = thread,
      status: CheckpointStatus = CheckpointStatus.Running,
      retract: Boolean = false
    ): Result[Vector[EventRecord]] =
      val claim  = checkpointer.claim(on, ClaimRequest(RunId(run), None, ttl)).value
      val parent = checkpointer.latest(on).value.map(_.checkpoint.id)
      val checkpoint = Checkpoint(
        Checkpoint.CurrentFormat,
        id,
        parent,
        on.value,
        run,
        status,
        start,
        GraphSnapshot("g", "v1", "f", 0, Map.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false),
        None,
        Some(claim.token)
      )
      val event = EventDraft(run, Some(id), None, None, start, RunEvent.Custom("contract", 1, ujson.Obj()))
      val result =
        checkpointer.commit(on, Commit(claim.token, Some(checkpoint), events = Vector(event), retractTurn = retract))
      checkpointer.release(on, claim.token).value
      result

    /** Deletes `on` under a fresh claim. */
    def deleteThread(on: ThreadId = thread): Unit =
      val claim = checkpointer.claim(on, ClaimRequest(RunId(s"deleter-${unique()}"), None, ttl)).value
      checkpointer.deleteThread(on, claim.token, None).value

  extension [A](result: Result[A])
    private def refused: org.llm4s.error.LLMError = result match
      case Left(error)  => error
      case Right(value) => fail(s"expected a refusal, but the call succeeded with $value")

  private def same[A](actual: A, expected: A): Assertion =
    if actual == expected then succeed else fail(s"$actual was not equal to $expected")

  behavior.of("A RunQueue")

  // ---- submission ----

  it should "read an entry back as it was submitted, open, with no attempts" in {
    val c       = Case()
    val tenant  = Some(TenantId(s"t-${unique()}"))
    val history = Vector(org.llm4s.llmconnect.model.UserMessage("before"))
    val ticket  = c.submit(input = QueuedInput.query("hi", history), tenant = tenant, maxAttempts = 4).value
    ticket.threadId shouldBe c.thread
    ticket.position shouldBe Some(0)
    ticket.existing shouldBe false
    val entry = c.entry(ticket.entryId, tenant)
    entry.id shouldBe ticket.entryId
    entry.threadId shouldBe c.thread
    entry.agentId shouldBe c.agent
    entry.tenantId shouldBe tenant
    same(entry.input, QueuedInput.query("hi", history))
    entry.policy shouldBe BusyThreadPolicy.Enqueue
    entry.maxAttempts shouldBe 4
    entry.attempts shouldBe empty
    entry.isOpen shouldBe true
    entry.outcome shouldBe None
    entry.closedAt shouldBe None
    entry.leaseHolder shouldBe None
    entry.position shouldBe Some(0)
    if exactExpiry then entry.submittedAt shouldBe start
  }

  it should "keep resume answers and recover inputs as submitted" in {
    val c       = Case()
    val answers = Map(InterruptId("i-1") -> ujson.Obj("approved" -> true), InterruptId("i-2") -> ujson.Str("text"))
    val resume  = c.submit(input = QueuedInput.Resume(answers)).value
    val recover = c.submit(input = QueuedInput.Recover).value
    same(c.entry(resume.entryId).input, QueuedInput.Resume(answers))
    c.entry(recover.entryId).input shouldBe QueuedInput.Recover
  }

  // #3258: the admitted kind is the only one the worker takes an admission mark from, so a store keeps it apart
  it should "keep an admitted input as its own kind, apart from a start with the same JSON" in {
    val c        = Case()
    val value    = ujson.Obj("query" -> "hi", "admission" -> ujson.Obj("agents" -> ujson.Arr("assistant")))
    val admitted = c.submit(input = QueuedInput.Admitted(value)).value
    val started  = c.submit(input = QueuedInput.Start(value)).value
    same(c.entry(admitted.entryId).input, QueuedInput.Admitted(value))
    same(c.entry(started.entryId).input, QueuedInput.Start(value))
    c.reopened()
    c.entry(admitted.entryId).input shouldBe a[QueuedInput.Admitted]
  }

  it should "keep the submitter's trace context with the entry, the first submission's under a retried key" in {
    val c       = Case()
    val context = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", sampled = false)
    val key     = SubmissionKey.of(s"key-${unique()}").toOption.get
    val traced  = Submission(c.thread, c.agent, QueuedInput.query("hello"), policy = BusyThreadPolicy.Enqueue)
    val id      = c.queue.submit(traced.withSubmissionKey(key).withTraceContext(context)).value.entryId
    val plain   = c.submit().value.entryId
    c.entry(id).trace shouldBe Some(context)
    c.entry(plain).trace shouldBe None
    // a retry under the key carries its own request's context: the same submission, answered with the first's entry
    val retried = c.queue.submit(traced.withSubmissionKey(key).withTraceContext(TraceContext.random())).value
    retried shouldBe Ticket(id, c.thread, Some(0), existing = true)
    c.reopened()
    c.entry(id).trace shouldBe Some(context)
    c.take().value.entry.trace shouldBe Some(context)
    c.entry(id).attemptConfig(RunId("attempt-1")).traceContext shouldBe Some(context)
  }

  it should "keep what it stores apart from the input a caller passed" in {
    val c     = Case()
    val value = ujson.Obj("text" -> "kept")
    val id    = c.submit(input = QueuedInput.Start(value)).value.entryId
    value("text") = "changed"
    same(c.entry(id).input, QueuedInput.Start(ujson.Obj("text" -> "kept")))
  }

  it should "issue entry ids in submission order and run a thread's entries in that order" in {
    val c      = Case()
    val first  = c.submit().value
    val second = c.submit().value
    val third  = c.submit().value
    first.entryId.value should be < second.entryId.value
    second.entryId.value should be < third.entryId.value
    (first.position, second.position, third.position) shouldBe ((Some(0), Some(1), Some(2)))
    c.ids() shouldBe Vector(first.entryId, second.entryId, third.entryId)
    c.entry(third.entryId).position shouldBe Some(2)
  }

  it should "refuse a Reject submission to a thread with an open entry, naming no holder" in {
    val c     = Case()
    val first = c.submit(policy = BusyThreadPolicy.Reject).value
    c.submit(policy = BusyThreadPolicy.Reject).refused shouldBe
      GraphError.ThreadBusy(c.thread.value, None, GraphError.BusyHolder.Unnamed)
    c.ids() shouldBe Vector(first.entryId)
    // once the entry is closed, the thread takes a Reject submission again
    val leased = c.take().value
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    c.submit(policy = BusyThreadPolicy.Reject).value.position shouldBe Some(0)
  }

  it should "run an Interrupt entry ahead of the thread's queued entries, which keep their order" in {
    val c         = Case()
    val first     = c.submit().value
    val second    = c.submit().value
    val interrupt = c.submit(policy = BusyThreadPolicy.Interrupt).value
    interrupt.position shouldBe Some(0)
    c.ids() shouldBe Vector(interrupt.entryId, first.entryId, second.entryId)
    c.take().value.entry.id shouldBe interrupt.entryId
  }

  it should "close an earlier Interrupt entry that has not started when a later one is submitted" in {
    val c       = Case()
    val queued  = c.submit().value
    val earlier = c.submit(policy = BusyThreadPolicy.Interrupt).value
    val later   = c.submit(policy = BusyThreadPolicy.Interrupt).value
    val closed  = c.entry(earlier.entryId)
    closed.outcome shouldBe Some(EntryOutcome.Interrupted(Some(later.entryId)))
    closed.isOpen shouldBe false
    c.ids() shouldBe Vector(later.entryId, queued.entryId)
  }

  it should "keep an Interrupt entry that has started when a later one is submitted, running it first" in {
    val c       = Case()
    val earlier = c.submit(policy = BusyThreadPolicy.Interrupt).value
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val later = c.submit(policy = BusyThreadPolicy.Interrupt).value
    c.entry(earlier.entryId).isOpen shouldBe true
    c.ids() shouldBe Vector(earlier.entryId, later.entryId)
  }

  it should "run an entry that has recorded an attempt before an Interrupt entry submitted after it" in {
    val c       = Case()
    val running = c.submit().value
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val interrupt = c.submit(policy = BusyThreadPolicy.Interrupt).value
    c.ids() shouldBe Vector(running.entryId, interrupt.entryId)
    c.entry(interrupt.entryId).position shouldBe Some(1)
  }

  // ---- the busy-thread policy and cancel (W3) ----

  it should "refuse a Reject submission to a thread a live claim holds, until the claim is released or expires" in {
    val c     = Case()
    val busy  = GraphError.ThreadBusy(c.thread.value, None, GraphError.BusyHolder.Unnamed)
    val claim = c.checkpointer.claim(c.thread, ClaimRequest(RunId(s"direct-${unique()}"), None, ttl)).value
    c.submit(policy = BusyThreadPolicy.Reject).refused shouldBe busy
    c.ids() shouldBe empty
    c.checkpointer.release(c.thread, claim.token).value
    c.submit(policy = BusyThreadPolicy.Reject).value.position shouldBe Some(0)
    // a live claim does not refuse the other policies: they wait for it
    val other = c.newThread()
    c.checkpointer.claim(other, ClaimRequest(RunId(s"direct-${unique()}"), None, 5.seconds)).value
    c.submit(on = other, policy = BusyThreadPolicy.Reject).refused shouldBe
      GraphError.ThreadBusy(other.value, None, GraphError.BusyHolder.Unnamed)
    c.submit(on = other, policy = BusyThreadPolicy.Interrupt).value.position shouldBe Some(0)
    val expiring = c.newThread()
    c.checkpointer.claim(expiring, ClaimRequest(RunId(s"direct-${unique()}"), None, 5.seconds)).value
    c.submit(on = expiring, policy = BusyThreadPolicy.Reject).refused shouldBe a[GraphError.ThreadBusy]
    c.advance(6.seconds)
    c.submit(on = expiring, policy = BusyThreadPolicy.Reject).value.position shouldBe Some(0)
  }

  it should "never tell another tenant's direct run to a Reject submission: it is queued, naming nothing" in {
    val c      = Case()
    val mine   = Some(TenantId(s"m-${unique()}"))
    val theirs = Some(TenantId(s"o-${unique()}"))
    c.checkpointer.claim(c.thread, ClaimRequest(RunId(s"direct-${unique()}"), mine, ttl)).value
    // the claim's own tenant is refused; another tenant learns nothing of it, and its entry is queued
    c.submit(tenant = mine, policy = BusyThreadPolicy.Reject).refused shouldBe
      GraphError.ThreadBusy(c.thread.value, None, GraphError.BusyHolder.Unnamed)
    val queued = c.submit(tenant = theirs, policy = BusyThreadPolicy.Reject).value
    queued.position shouldBe Some(0)
    c.entry(queued.entryId, theirs).isOpen shouldBe true
  }

  it should "refuse a Reject submission for the submitter's own tenant's open entries only (#3085)" in {
    val c      = Case()
    val mine   = Some(TenantId(s"m-${unique()}"))
    val theirs = Some(TenantId(s"o-${unique()}"))
    val busy   = GraphError.ThreadBusy(c.thread.value, None, GraphError.BusyHolder.Unnamed)
    // another tenant's open entry on the id neither refuses the thread's tenant nor tells it the entry is there
    val foreign = c.submit(tenant = theirs, policy = BusyThreadPolicy.Reject).value
    val first   = c.submit(tenant = mine, policy = BusyThreadPolicy.Reject).value
    first.position shouldBe Some(0)
    // each tenant is refused by its own entry
    c.submit(tenant = mine, policy = BusyThreadPolicy.Reject).refused shouldBe busy
    c.submit(tenant = theirs, policy = BusyThreadPolicy.Reject).refused shouldBe busy
    c.submit(policy = BusyThreadPolicy.Reject).value.position shouldBe Some(0)
    c.ids(tenant = mine) shouldBe Vector(first.entryId)
    c.ids(tenant = theirs) shouldBe Vector(foreign.entryId)
  }

  it should "count only the entry's own tenant's entries in its position (#3085)" in {
    val c      = Case()
    val mine   = Some(TenantId(s"m-${unique()}"))
    val theirs = Some(TenantId(s"o-${unique()}"))
    c.submit(tenant = theirs).value
    c.submit(tenant = theirs).value
    val first  = c.submit(tenant = mine).value
    val second = c.submit(tenant = mine).value
    (first.position, second.position) shouldBe ((Some(0), Some(1)))
    c.entry(second.entryId, mine).position shouldBe Some(1)
    c.queue.openEntries(mine, c.thread).value.map(_.position) shouldBe Vector(Some(0), Some(1))
    // a retried key answers its position the same way
    val keyed = c.submit(tenant = mine, key = Some(s"k-${unique()}")).value
    keyed.position shouldBe Some(2)
  }

  it should "never run another tenant's later Interrupt entry ahead of a thread's earlier entries (#3085)" in {
    val c      = Case()
    val mine   = Some(TenantId(s"m-${unique()}"))
    val theirs = Some(TenantId(s"o-${unique()}"))
    val queued = c.submit(tenant = mine).value.entryId
    // an Interrupt goes ahead of its own tenant's entries only: it cannot take a thread its tenant came to second
    val foreign = c.submit(tenant = theirs, policy = BusyThreadPolicy.Interrupt).value
    foreign.position shouldBe Some(0)
    val own = c.submit(tenant = mine, policy = BusyThreadPolicy.Interrupt).value.entryId
    c.ids(tenant = mine) shouldBe Vector(own, queued)
    val leased = c.take().value
    leased.entry.id shouldBe own
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    val next = c.take().value
    next.entry.id shouldBe queued
    c.queue.close(next.lease, EntryOutcome.Done(None, None)).value
    c.take().value.entry.id shouldBe foreign.entryId
  }

  it should "take in bounded time from a thread with many tenants' entries and a leased head (#3085)" in {
    val c       = Case()
    val tenants = 600
    (1 to tenants).foreach(i => c.submit(tenant = Some(TenantId(s"t$i-${unique()}"))).value)
    c.take().value
    // every other entry waits behind the leased head: finding that out reads the thread's order once, not per entry
    val started = System.nanoTime()
    (1 to 3).foreach(_ => c.take("worker-2") shouldBe None)
    val elapsed = (System.nanoTime() - started).nanos
    withClue(s"three takes took $elapsed: ")(elapsed should be < contractWait)
  }

  it should "close a cancelled entry that has not started at once, so it is never taken, also one that is leased" in {
    val c         = Case()
    val reason    = CancelReason.Requested(Some("never mind"))
    val queued    = c.submit().value.entryId
    val cancelled = c.queue.cancel(None, CancelTarget.Entry(queued), reason).value
    cancelled.entries.map(_.outcome) shouldBe Vector(Some(EntryOutcome.Cancelled(reason)))
    cancelled.closed shouldBe Set(queued)
    c.take() shouldBe None
    c.ids() shouldBe empty
    // a closed entry is answered as it is, and not as closed by this call
    val again = c.queue.cancel(None, CancelTarget.Entry(queued), CancelReason.ThreadDeleted).value
    again.entries.map(_.outcome) shouldBe Vector(Some(EntryOutcome.Cancelled(reason)))
    again.closed shouldBe empty
    // leased, but no attempt recorded: its worker finds it closed
    val leased = c.newThread()
    val id     = c.submit(on = leased).value.entryId
    val lease  = c.take().value.lease
    c.queue.cancel(None, CancelTarget.Entry(id), reason).value.entries.head.isOpen shouldBe false
    c.queue.recordAttempt(lease, RunId(s"run-${unique()}")).refused shouldBe
      QueueError.EntryClosed(id, EntryOutcome.Cancelled(reason))
  }

  it should "ask a started entry to stop, durably, answering the request with the entry's renewals and takes" in {
    val c      = Case()
    val reason = CancelReason.Requested(Some("stop"))
    val id     = c.submit().value.entryId
    val leased = c.take().value
    leased.lease.stop shouldBe None
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val asked = c.queue.cancel(None, CancelTarget.Entry(id), reason).value
    asked.entries.map(e => (e.id, e.isOpen, e.stopRequest)) shouldBe Vector(
      (id, true, Some(StopRequest.Cancel(reason)))
    )
    // asked to stop, not closed: the worker's close is its own
    asked.closed shouldBe empty
    c.queue.renew(leased.lease, ttl).value.stop shouldBe Some(StopRequest.Cancel(reason))
    c.reopened()
    c.entry(id).stopRequest shouldBe Some(StopRequest.Cancel(reason))
    // a second cancel keeps the first's reason
    c.queue.cancel(None, CancelTarget.Entry(id), CancelReason.ThreadDeleted).value.entries.head.stopRequest shouldBe
      Some(StopRequest.Cancel(reason))
    // the worker that takes it over once its lease has expired is told at the take
    c.advance(31.seconds)
    val taken = c.take("worker-2").value
    taken.lease.stop shouldBe Some(StopRequest.Cancel(reason))
    taken.entry.stopRequest shouldBe Some(StopRequest.Cancel(reason))
    c.queue.close(taken.lease, EntryOutcome.Cancelled(reason)).value.outcome shouldBe
      Some(EntryOutcome.Cancelled(reason))
  }

  it should "cancel a thread's open entries for the caller's tenant only: the queued closed, the started asked" in {
    val c       = Case()
    val tenant  = Some(TenantId(s"t-${unique()}"))
    val other   = Some(TenantId(s"o-${unique()}"))
    val reason  = CancelReason.Requested(None)
    val running = c.submit(tenant = tenant).value.entryId
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val queued  = c.submit(tenant = tenant).value.entryId
    val foreign = c.submit(tenant = other).value.entryId
    c.queue.cancel(other, CancelTarget.Entry(running), reason).refused shouldBe QueueError.TicketExpired(running)
    c.queue.cancel(None, CancelTarget.Thread(c.thread), reason).value.entries shouldBe empty
    c.queue.cancel(tenant, CancelTarget.Thread(c.newThread()), reason).value.entries shouldBe empty
    val cancelled = c.queue.cancel(tenant, CancelTarget.Thread(c.thread), reason).value
    cancelled.entries.map(_.id) shouldBe Vector(running, queued)
    cancelled.closed shouldBe Set(queued)
    c.entry(queued, tenant).outcome shouldBe Some(EntryOutcome.Cancelled(reason))
    c.entry(running, tenant).stopRequest shouldBe Some(StopRequest.Cancel(reason))
    c.entry(running, tenant).isOpen shouldBe true
    c.entry(foreign, other).isOpen shouldBe true
    c.entry(foreign, other).stopRequest shouldBe None
  }

  it should "report an entry closed to exactly one of two cancels raced at once from two queues" in {
    val c       = Case()
    val reason  = CancelReason.Requested(Some("race"))
    val id      = c.submit().value.entryId
    val stores  = Vector.fill(2)(c.another())
    val answers = raced(stores)(s => s.queue.cancel(None, CancelTarget.Entry(id), reason))
    stores.filterNot(s => s.queue eq c.queue).foreach(closeExtra)
    answers.map(_.value.entries.map(_.outcome)) shouldBe Vector.fill(2)(Vector(Some(EntryOutcome.Cancelled(reason))))
    answers.map(_.value.closed.toVector).flatten shouldBe Vector(id)
  }

  it should "report each entry two racing Interrupt submissions close to exactly one of them" in {
    val c       = Case()
    val earlier = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    val stores  = Vector.fill(2)(c.another())
    val tickets = raced(stores)(s =>
      s.queue.submit(Submission(c.thread, c.agent, QueuedInput.query("now"), policy = BusyThreadPolicy.Interrupt))
    ).map(_.value)
    stores.filterNot(s => s.queue eq c.queue).foreach(closeExtra)
    // the earlier entry is closed by one of them, and the first of them by the second
    val closed = (earlier +: tickets.map(_.entryId)).filterNot(c.entry(_).isOpen)
    closed should have size 2
    val reported = tickets.flatMap(_.interrupted)
    reported.map(_.id).sortBy(_.value) shouldBe closed.sortBy(_.value)
    reported.foreach(e => e.outcome.value shouldBe a[EntryOutcome.Interrupted])
  }

  it should "refuse an attempt at a leased head an Interrupt entry displaced, ending its lease" in {
    val c         = Case()
    val queued    = c.submit().value.entryId
    val leased    = c.take().value
    val interrupt = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).refused shouldBe
      QueueError.LeaseLost(queued, leased.lease.token, None)
    c.entry(queued).attempts shouldBe empty
    c.entry(queued).leaseHolder shouldBe None
    c.take("worker-2").value.entry.id shouldBe interrupt
  }

  it should "let an Interrupt entry reach only its own tenant's entries of the thread" in {
    val c       = Case()
    val mine    = Some(TenantId(s"m-${unique()}"))
    val theirs  = Some(TenantId(s"o-${unique()}"))
    val running = c.submit(tenant = mine).value.entryId
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val queued = c.submit(tenant = mine, policy = BusyThreadPolicy.Interrupt).value.entryId
    c.submit(tenant = theirs, policy = BusyThreadPolicy.Interrupt).value
    c.entry(running, mine).stopRequest shouldBe Some(StopRequest.Interrupt(queued))
    c.entry(queued, mine).isOpen shouldBe true
  }

  it should "ask a started entry to stop for the latest Interrupt entry, never over a cancel" in {
    val c       = Case()
    val reason  = CancelReason.Requested(Some("stop"))
    val running = c.submit().value.entryId
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val waiting = c.submit().value.entryId
    val first   = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    c.entry(running).stopRequest shouldBe Some(StopRequest.Interrupt(first))
    c.queue.renew(leased.lease, ttl).value.stop shouldBe Some(StopRequest.Interrupt(first))
    // an entry that has not started is not asked: it has not run
    c.entry(waiting).stopRequest shouldBe None
    val secondTicket = c.submit(policy = BusyThreadPolicy.Interrupt).value
    val second       = secondTicket.entryId
    c.entry(first).outcome shouldBe Some(EntryOutcome.Interrupted(Some(second)))
    // the submit that closed it answers it, closed
    secondTicket.interrupted.map(e => (e.id, e.outcome)) shouldBe
      Vector(first -> Some(EntryOutcome.Interrupted(Some(second))))
    c.entry(running).stopRequest shouldBe Some(StopRequest.Interrupt(second))
    c.ids() shouldBe Vector(running, second, waiting)
    c.queue.cancel(None, CancelTarget.Entry(running), reason).value
    c.entry(running).stopRequest shouldBe Some(StopRequest.Cancel(reason))
    c.submit(policy = BusyThreadPolicy.Interrupt).value
    c.entry(running).stopRequest shouldBe Some(StopRequest.Cancel(reason))
  }

  // ---- submission keys ----

  it should "answer a retried submission under its key with the first one's ticket" in {
    val c      = Case()
    val key    = s"key-${unique()}"
    val first  = c.submit(key = Some(key)).value
    val second = c.submit(key = Some(key)).value
    second.entryId shouldBe first.entryId
    second.existing shouldBe true
    second.position shouldBe Some(0)
    c.ids() shouldBe Vector(first.entryId)
    c.entry(first.entryId).submissionKey.map(_.value) shouldBe Some(key)
  }

  it should "refuse a different submission under a key the tenant holds" in {
    val c     = Case()
    val key   = s"key-${unique()}"
    val first = c.submit(key = Some(key)).value
    c.submit(input = QueuedInput.query("other"), key = Some(key)).refused shouldBe
      QueueError.SubmissionKeyReused(SubmissionKey.of(key).toOption.get, first.entryId)
    c.submit(on = c.newThread(), key = Some(key)).refused shouldBe a[QueueError.SubmissionKeyReused]
  }

  it should "hold submission keys per tenant" in {
    val c    = Case()
    val key  = s"key-${unique()}"
    val a    = c.submit(key = Some(key), tenant = Some(TenantId(s"a-${unique()}"))).value
    val b    = c.submit(key = Some(key), tenant = Some(TenantId(s"b-${unique()}"))).value
    val none = c.submit(key = Some(key)).value
    Set(a.entryId, b.entryId, none.entryId) should have size 3
  }

  it should "answer a key's closed entry until it is reclaimed, then take the key for a new entry" in {
    val c      = Case()
    val key    = s"key-${unique()}"
    val first  = c.submit(key = Some(key)).value
    val leased = c.take().value
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    val again = c.submit(key = Some(key)).value
    again shouldBe Ticket(first.entryId, c.thread, None, existing = true)
    c.advance(2.hours)
    c.queue.reclaim(1.hour, 10000).value should be >= 1
    val fresh = c.submit(key = Some(key)).value
    fresh.existing shouldBe false
    fresh.entryId should not be first.entryId
  }

  // ---- tenants and tickets ----

  it should "answer an entry only to its own tenant, as if another tenant's were reclaimed" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    val id     = c.submit(tenant = tenant).value.entryId
    c.queue.entry(None, id).refused shouldBe QueueError.TicketExpired(id)
    c.queue.entry(Some(TenantId(s"x-${unique()}")), id).refused shouldBe QueueError.TicketExpired(id)
    c.queue.awaitClosed(None, id, 10.millis).refused shouldBe QueueError.TicketExpired(id)
    c.queue.openEntries(None, c.thread).value shouldBe empty
    c.queue.openEntries(tenant, c.thread).value.map(_.id) shouldBe Vector(id)
  }

  it should "answer TicketNotFound for an id it never issued" in {
    val c     = Case()
    val id    = c.submit().value.entryId
    val never = EntryId.of(id.value + 1000000000L).toOption.get
    c.queue.entry(None, never).refused shouldBe QueueError.TicketNotFound(never)
  }

  it should "keep its entries across a reopen" in {
    val c  = Case()
    val id = c.submit(key = Some(s"key-${unique()}")).value.entryId
    c.reopened()
    c.entry(id).isOpen shouldBe true
    c.take().value.entry.id shouldBe id
  }

  // ---- leases ----

  it should "take the oldest head of its agents' threads, and nothing once none is free" in {
    val c      = Case()
    val one    = c.submit().value
    val behind = c.submit().value
    val two    = c.submit(on = c.newThread()).value
    val first  = c.take().value
    first.entry.id shouldBe one.entryId
    first.lease.holder shouldBe "worker-1"
    first.entry.leaseHolder shouldBe Some("worker-1")
    // the first thread's next entry waits for the head: one run per thread
    c.take().value.entry.id shouldBe two.entryId
    c.take() shouldBe None
    c.entry(behind.entryId).leaseHolder shouldBe None
  }

  it should "take only entries of the requested agents, a thread's other agent's head holding it back" in {
    val c       = Case()
    val blocked = c.submit(by = c.other).value
    c.submit().value
    c.take() shouldBe None
    c.take(agents = Set(c.other)).value.entry.id shouldBe blocked.entryId
    c.take(agents = Set.empty) shouldBe None
  }

  it should "pass over the heads a take skips, a skipped head still holding its own thread back" in {
    val c       = Case()
    val skipped = c.submit().value
    c.submit().value
    val next    = c.submit(on = c.newThread()).value
    val passing = c.queue.take(TakeRequest("worker-1", Set(c.agent), ttl, Set(skipped.entryId))).value
    passing.value.entry.id shouldBe next.entryId
    c.queue.take(TakeRequest("worker-1", Set(c.agent), ttl, Set(skipped.entryId))).value shouldBe None
    c.take().value.entry.id shouldBe skipped.entryId
  }

  it should "lease for ttl by the store's clock, and let another holder take an expired lease over" in {
    val c     = Case()
    val id    = c.submit().value.entryId
    val first = c.take().value
    if exactExpiry then first.lease.expiresAt shouldBe start.plusSeconds(30)
    c.take() shouldBe None
    c.advance(31.seconds)
    val second = c.take("worker-2").value
    second.entry.id shouldBe id
    second.lease.token.value should be > first.lease.token.value
    second.lease.holder shouldBe "worker-2"
    val lost = QueueError.LeaseLost(id, first.lease.token, Some(second.lease.token))
    c.queue.renew(first.lease, ttl).refused shouldBe lost
    c.queue.recordAttempt(first.lease, RunId("late")).refused shouldBe lost
    c.queue.close(first.lease, EntryOutcome.Done(None, None)).refused shouldBe lost
    c.queue.release(first.lease).value
    c.entry(id).leaseHolder shouldBe Some("worker-2")
  }

  it should "end a displaced head's expired lease when an Interrupt entry ahead of it is taken" in {
    val c         = Case()
    val queued    = c.submit().value.entryId
    val displaced = c.take().value
    val interrupt = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    c.take() shouldBe None
    c.advance(31.seconds)
    val head = c.take("worker-2").value
    head.entry.id shouldBe interrupt
    val lost = QueueError.LeaseLost(queued, displaced.lease.token, None)
    c.queue.renew(displaced.lease, ttl).refused shouldBe lost
    c.queue.recordAttempt(displaced.lease, RunId(s"run-${unique()}")).refused shouldBe lost
    c.entry(queued).leaseHolder shouldBe None
    c.entry(queued).isOpen shouldBe true
  }

  it should "renew a lease, expired or not, while no other replaced it" in {
    val c = Case()
    c.submit().value
    val first = c.take().value
    c.advance(40.seconds)
    val renewed = c.queue.renew(first.lease, ttl).value
    renewed.token shouldBe first.lease.token
    renewed.expiresAt.isAfter(first.lease.expiresAt) shouldBe true
    if exactExpiry then renewed.expiresAt shouldBe start.plusSeconds(70)
    c.take() shouldBe None
  }

  it should "give a released entry back to be taken at once, still open" in {
    val c     = Case()
    val id    = c.submit().value.entryId
    val first = c.take().value
    c.queue.release(first.lease).value
    val entry = c.entry(id)
    entry.isOpen shouldBe true
    entry.leaseHolder shouldBe None
    val again = c.take("worker-2").value
    again.entry.id shouldBe id
    again.lease.token.value should be > first.lease.token.value
  }

  it should "grant one lease of many takes raced at once from as many queues over the storage" in {
    val c        = Case()
    val id       = c.submit().value.entryId
    val stores   = Vector.fill(8)(c.another())
    val barrier  = new CyclicBarrier(stores.size)
    val pool     = Executors.newFixedThreadPool(stores.size)
    val won      = new ConcurrentLinkedQueue[LeasedEntry]()
    val finished = new CountDownLatch(stores.size)
    stores.zipWithIndex.foreach { (s, i) =>
      pool.execute { () =>
        scala.util.Try(barrier.await(contractWait.toSeconds, TimeUnit.SECONDS))
        scala.util
          .Try(s.queue.take(TakeRequest(s"racer-$i", Set(c.agent), ttl)))
          .toOption
          .flatMap(_.toOption)
          .flatten
          .foreach(won.add)
        finished.countDown()
      }
    }
    val allDone = finished.await(contractWait.toSeconds, TimeUnit.SECONDS)
    pool.shutdownNow()
    stores.filterNot(s => s.queue eq c.queue).foreach(closeExtra)
    allDone shouldBe true
    won.asScala.toVector.map(_.entry.id) shouldBe Vector(id)
  }

  /** Runs `call` on each of `stores` at once, from as many threads, answering each result in `stores`' order. */
  private def raced[A](stores: Vector[Stores])(call: Stores => Result[A]): Vector[Result[A]] =
    val barrier  = new CyclicBarrier(stores.size)
    val pool     = Executors.newFixedThreadPool(stores.size)
    val answers  = new java.util.concurrent.ConcurrentHashMap[Int, Result[A]]()
    val finished = new CountDownLatch(stores.size)
    stores.zipWithIndex.foreach { (s, i) =>
      pool.execute { () =>
        scala.util.Try(barrier.await(contractWait.toSeconds, TimeUnit.SECONDS))
        scala.util.Try(call(s)).foreach(answers.put(i, _))
        finished.countDown()
      }
    }
    val allDone = finished.await(contractWait.toSeconds, TimeUnit.SECONDS)
    pool.shutdownNow()
    allDone shouldBe true
    stores.indices.toVector.map(i => Option(answers.get(i)).getOrElse(fail(s"racer $i threw")))

  // ---- attempts ----

  it should "record each attempt's run id, time and holder, refusing a run id the entry used" in {
    val c      = Case()
    val id     = c.submit().value.entryId
    val leased = c.take().value
    val run    = RunId(s"run-${unique()}")
    val entry = c.queue.recordAttempt(leased.lease, run).value match
      case AttemptStart.Recorded(e) => e
      case other                    => fail(s"expected the attempt recorded, got $other")
    entry.attempts.map(a => (a.runId, a.holder)) shouldBe Vector(run -> "worker-1")
    if exactExpiry then entry.attempts.head.startedAt shouldBe start
    entry.runIds shouldBe Set(run)
    c.queue.recordAttempt(leased.lease, run).refused shouldBe a[ValidationError]
    c.entry(id).attempts.map(_.runId) shouldBe Vector(run)
  }

  it should "record no attempt past maxAttempts, answering Exhausted with the entry open" in {
    val c  = Case()
    val id = c.submit(maxAttempts = 2).value.entryId
    val runs = (1 to 2).map { n =>
      val leased = c.take(s"worker-$n").value
      val run    = RunId(s"run-${unique()}")
      c.queue.recordAttempt(leased.lease, run).value shouldBe a[AttemptStart.Recorded]
      // given back charged, as a failed attempt is; a lapsed lease would be a crash, given back free (#3287)
      c.queue.release(leased.lease).value
      run
    }
    val last = c.take("worker-3").value
    c.queue.recordAttempt(last.lease, RunId("third")).value match
      case AttemptStart.Exhausted(e) => e.runIds shouldBe runs.toSet
      case other                     => fail(s"expected Exhausted, got $other")
    c.entry(id).attempts should have size 2
    c.entry(id).isOpen shouldBe true
    val failed = c.queue.close(last.lease, EntryOutcome.Failed(FailureReason.AttemptsExhausted(2))).value
    failed.outcome shouldBe Some(EntryOutcome.Failed(FailureReason.AttemptsExhausted(2)))
  }

  // #3260: the sweep's idle-thread removal checks for open entries atomically with its delete, so an entry enqueued
  // after the sweep's guard read the queue keeps the thread, and runs
  it should "keep an idle thread a sweep would remove when an entry is enqueued after its guard ran" in {
    val c    = Case()
    val idle = c.newThread()
    c.commitAs(s"done-${unique()}", s"c-${unique()}", idle, CheckpointStatus.Completed)
    c.advance(10.days)
    val enqueued = new java.util.concurrent.atomic.AtomicReference[Option[EntryId]](None)
    // the guard reads the queue, as the worker's does, and only then does the submission land
    val guard: SweepGuard = threads =>
      val read = c.queue.openRuns(threads)
      if threads.contains(idle) && enqueued.get.isEmpty then enqueued.set(Some(c.submit(on = idle).value.entryId))
      read
    @annotation.tailrec
    def sweepAll(after: Option[ThreadId]): Unit =
      val page = c.checkpointer.sweep(SweepPolicy(threadAge = Some(1.day), batchSize = 1000), after, guard).value
      if page.next.isDefined then sweepAll(page.next)
    sweepAll(None)
    val id = enqueued.get.getOrElse(fail("the guard was never asked about the idle thread"))
    c.checkpointer.latest(idle).value shouldBe defined
    val leased = c.queue.take(TakeRequest("worker", Set(c.agent), 30.seconds)).value.value
    leased.entry.id shouldBe id
    c.queue.recordAttempt(leased.lease, RunId(s"runs-${unique()}")).value shouldBe a[AttemptStart.Recorded]
  }

  // #3257: a failed attempt waits out its backoff, by the store's clock, and holds its thread back meanwhile
  it should "hold an entry given back for a retry, and its thread, until the delay has passed, the attempt charged" in {
    val c      = Case()
    val id     = c.submit(maxAttempts = 2).value.entryId
    val behind = c.submit().value.entryId
    val first  = c.take().value
    first.entry.id shouldBe id
    c.queue.recordAttempt(first.lease, RunId(s"failed-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.releaseRetry(first.lease, 20.seconds).value
    c.entry(id).retryAt.isDefined shouldBe true
    c.take() shouldBe None
    c.advance(10.seconds)
    c.take() shouldBe None
    c.advance(11.seconds)
    val again = c.take().value
    again.entry.id shouldBe id
    again.entry.attempts should have size 1
    again.entry.retryAt shouldBe None
    c.queue.recordAttempt(again.lease, RunId(s"second-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.close(again.lease, EntryOutcome.Done(None, None)).value
    c.take().value.entry.id shouldBe behind
  }

  it should "hand out an entry waiting out a retry's delay once a stop is asked of it (#3257)" in {
    val c     = Case()
    val id    = c.submit().value.entryId
    val first = c.take().value
    c.queue.recordAttempt(first.lease, RunId(s"failed-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.releaseRetry(first.lease, 10.minutes).value
    c.take() shouldBe None
    c.queue.cancel(None, CancelTarget.Entry(id), CancelReason.Requested(Some("stop"))).value
    val stopped = c.take().value
    stopped.entry.id shouldBe id
    stopped.lease.stop shouldBe Some(StopRequest.Cancel(CancelReason.Requested(Some("stop"))))
  }

  it should "list closed entries by state, oldest first, a page at a time, of the caller's tenant only (#3257)" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    def closedAs(outcome: EntryOutcome, on: ThreadId = c.newThread(), by: Option[TenantId] = tenant): EntryId =
      val id     = c.submit(on = on, tenant = by).value.entryId
      val leased = c.take().value
      leased.entry.id shouldBe id
      c.queue.close(leased.lease, outcome).value
      id
    val dead1 = closedAs(EntryOutcome.Failed(FailureReason.AttemptsExhausted(3)))
    closedAs(EntryOutcome.Done(None, None))
    val dead2 = closedAs(EntryOutcome.Failed(FailureReason.RunFailed("boom")))
    closedAs(EntryOutcome.Failed(FailureReason.Abandoned), by = None)
    val dead3 = closedAs(EntryOutcome.Failed(FailureReason.Unrunnable("no worker")))
    c.submit(on = c.newThread(), tenant = tenant).value
    c.queue.closedEntries(tenant, "failed", None, 10).value.map(_.id) shouldBe Vector(dead1, dead2, dead3)
    c.queue.closedEntries(tenant, "failed", None, 2).value.map(_.id) shouldBe Vector(dead1, dead2)
    c.queue.closedEntries(tenant, "failed", Some(dead2), 2).value.map(_.id) shouldBe Vector(dead3)
    c.queue.closedEntries(tenant, "done", None, 10).value should have size 1
    c.queue.closedEntries(tenant, "open", None, 10).left.value shouldBe a[ValidationError]
    c.queue.closedEntries(tenant, "failed", None, 0).left.value shouldBe a[ValidationError]
    c.reopened()
    c.queue.closedEntries(tenant, "failed", None, 10).value.map(_.outcome) shouldBe Vector(
      Some(EntryOutcome.Failed(FailureReason.AttemptsExhausted(3))),
      Some(EntryOutcome.Failed(FailureReason.RunFailed("boom"))),
      Some(EntryOutcome.Failed(FailureReason.Unrunnable("no worker")))
    )
  }

  it should "re-drive a dead letter as a new entry with its input, and refuse an open or a done one (#3257)" in {
    val c       = Case()
    val context = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", sampled = false)
    val input   = QueuedInput.query("try me again")
    val dead = c.queue
      .submit(Submission(c.thread, c.agent, input, policy = BusyThreadPolicy.Enqueue).withTraceContext(context))
      .value
      .entryId
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"dead-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.close(leased.lease, EntryOutcome.Failed(FailureReason.AttemptsExhausted(1))).value
    val open  = c.submit(on = c.newThread()).value.entryId
    val again = c.queue.requeue(None, dead, maxAttempts = 4).value
    again.entryId should not be dead
    val redriven = c.entry(again.entryId)
    redriven.isOpen shouldBe true
    redriven.threadId shouldBe c.thread
    redriven.agentId shouldBe c.agent
    same(redriven.input, input)
    redriven.trace shouldBe Some(context)
    redriven.maxAttempts shouldBe 4
    redriven.attempts shouldBe empty
    c.entry(dead).outcome shouldBe Some(EntryOutcome.Failed(FailureReason.AttemptsExhausted(1)))
    c.queue.requeue(None, open).left.value shouldBe a[ValidationError]
    val doneLease = c.take().value
    c.queue.close(doneLease.lease, EntryOutcome.Done(None, None)).value
    c.queue.requeue(None, doneLease.entry.id).left.value shouldBe a[ValidationError]
  }

  // #3241: a drain gives an attempt back, so a long run cut by every rolling deploy is never dead-lettered for it;
  // #3287: so does a crash - an attempt whose lease lapsed with it open - which is counted instead
  it should "not charge an attempt a drain or a crash gave back, and count the crash" in {
    val c  = Case()
    val id = c.submit(maxAttempts = 1).value.entryId
    // drained twice: each recorded attempt is given back with the lease
    (1 to 2).foreach { n =>
      val leased = c.take(s"worker-$n").value
      c.queue.recordAttempt(leased.lease, RunId(s"drained-$n-${unique()}")).value shouldBe a[AttemptStart.Recorded]
      c.queue.releaseDrained(leased.lease).value
    }
    // a lease that lapses with its attempt open (a crashed worker) is counted as a crash, and given back
    val crashed = c.take("worker-3").value
    crashed.entry.crashes shouldBe 0
    c.queue.recordAttempt(crashed.lease, RunId(s"crashed-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.advance(31.seconds)
    val after = c.take("worker-4").value
    after.expiredLease shouldBe true
    after.entry.crashes shouldBe 1
    c.queue.recordAttempt(after.lease, RunId(s"after-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    // an attempt given back plainly is charged: the budget is spent
    c.queue.release(after.lease).value
    val last = c.take("worker-5").value
    last.entry.crashes shouldBe 1
    c.queue.recordAttempt(last.lease, RunId(s"last-${unique()}")).value shouldBe a[AttemptStart.Exhausted]
    // every attempt stays in the history
    c.entry(id).attempts should have size 4
    c.entry(id).isOpen shouldBe true
    c.reopened()
    c.entry(id).crashes shouldBe 1
  }

  it should "count no crash for a lapsed lease that recorded no attempt, nor for one given back (#3287)" in {
    val c     = Case()
    val id    = c.submit(maxAttempts = 1).value.entryId
    val first = c.take("worker-1").value
    c.queue.releaseDrained(first.lease).value
    // a lease that lapses without an attempt: nothing to give back, no crash
    c.take("worker-2").value
    c.advance(31.seconds)
    val third = c.take("worker-3").value
    third.entry.crashes shouldBe 0
    c.queue.recordAttempt(third.lease, RunId(s"only-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    // given back for a retry: charged, and no crash when its lease is next taken
    c.queue.releaseRetry(third.lease, 1.second).value
    c.advance(2.seconds)
    val fourth = c.take("worker-4").value
    fourth.entry.crashes shouldBe 0
    c.queue.recordAttempt(fourth.lease, RunId(s"over-${unique()}")).value shouldBe a[AttemptStart.Exhausted]
    c.entry(id).attempts should have size 1
  }

  it should "close an entry Cancelled(ThreadDeleted) when its thread was deleted after the submission" in {
    val c = Case()
    c.commitAs("direct", "c1")
    val id = c.submit().value.entryId
    c.deleteThread()
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId("late")).value match
      case AttemptStart.ThreadDeleted(e) =>
        e.outcome shouldBe Some(EntryOutcome.Cancelled(CancelReason.ThreadDeleted))
        e.attempts shouldBe empty
      case other => fail(s"expected ThreadDeleted, got $other")
    c.entry(id).isOpen shouldBe false
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).refused shouldBe a[QueueError.EntryClosed]
  }

  it should "close an entry Cancelled(ThreadDeleted) when its thread, never committed to, was deleted after submission" in {
    val c = Case()
    c.submit().value
    // a thread with a claim and nothing else: its delete leaves no tombstone and numbers nothing
    c.deleteThread()
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.ThreadDeleted]
  }

  it should "refuse every commit of an attempt recorded before its thread was deleted, whatever thread holds the id" in {
    val c = Case()
    c.commitAs("direct", "c1")
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value shouldBe a[AttemptStart.Recorded]
    // the delete lands between the attempt's record and its admission
    c.deleteThread()
    def admit(as: String, id: String): Result[Vector[EventRecord]] =
      val claim  = c.checkpointer.claim(c.thread, ClaimRequest(RunId(as), None, ttl)).value
      val parent = c.checkpointer.latest(c.thread).value.map(_.checkpoint.id)
      val checkpoint = Checkpoint(
        Checkpoint.CurrentFormat,
        id,
        parent,
        c.thread.value,
        as,
        CheckpointStatus.Running,
        start,
        GraphSnapshot("g", "v1", "f", 0, Map.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false),
        None,
        Some(claim.token)
      )
      val result = c.checkpointer.commit(c.thread, Commit(claim.token, Some(checkpoint)))
      c.checkpointer.release(c.thread, claim.token).value
      result
    admit(run, "admitted").refused shouldBe a[GraphError.InvalidCommit]
    c.checkpointer.latest(c.thread).value shouldBe None
    // a direct run founds the new thread as ever, and the entry still closes at its next attempt
    admit("direct-again", "fresh").value
    // nor onto the new thread a direct run founded meanwhile
    admit(run, "late").refused shouldBe a[GraphError.InvalidCommit]
    c.checkpointer.latest(c.thread).value.map(_.checkpoint.id) shouldBe Some("fresh")
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.ThreadDeleted]
  }

  it should "keep refusing an attempt recorded before its thread's delete once another worker closed its entry" in {
    val c = Case()
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value shouldBe a[AttemptStart.Recorded]
    c.deleteThread()
    // the first worker's lease lapses; another takes the entry over, and its attempt closes it
    c.advance(ttl + 1.second)
    val again = c.take("worker-2").value
    c.queue.recordAttempt(again.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.ThreadDeleted]
    c.entry(again.entry.id).outcome shouldBe Some(EntryOutcome.Cancelled(CancelReason.ThreadDeleted))
    // the first worker, still holding a claim on the id, never writes the deleted entry's input
    c.tryCommit(run, "late").refused shouldBe a[GraphError.InvalidCommit]
    c.checkpointer.latest(c.thread).value shouldBe None
  }

  it should "refuse an attempt's run id that already names a run or another entry's attempt on the thread" in {
    val c = Case()
    c.commitAs("direct", "c1")
    c.submit().value
    val first = c.take().value
    c.queue.recordAttempt(first.lease, RunId("direct")).refused shouldBe a[ValidationError]
    val run = RunId(s"run-${unique()}")
    c.queue.recordAttempt(first.lease, run).value shouldBe a[AttemptStart.Recorded]
    c.queue.close(first.lease, EntryOutcome.Done(None, None)).value
    c.submit().value
    val second = c.take().value
    c.queue.recordAttempt(second.lease, run).refused shouldBe a[ValidationError]
    second.entry.attempts shouldBe empty
    // another thread's run ids are its own
    c.submit(on = c.newThread()).value
    val elsewhere = c.take().value
    c.queue.recordAttempt(elsewhere.lease, run).value shouldBe a[AttemptStart.Recorded]
  }

  it should "not take a delete before the submission for one after it" in {
    val c = Case()
    c.commitAs("direct", "c1")
    c.deleteThread()
    c.submit().value
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.Recorded]
  }

  // ---- closing ----

  it should "close an entry once, with its outcome and time, and then take the thread's next entry" in {
    val c      = Case()
    val first  = c.submit().value.entryId
    val second = c.submit().value.entryId
    val leased = c.take().value
    c.advance(5.seconds)
    val outcome = EntryOutcome.Done(Some("c9"), Some(CheckpointStatus.Suspended))
    val closed  = c.queue.close(leased.lease, outcome).value
    closed.outcome shouldBe Some(outcome)
    closed.isOpen shouldBe false
    closed.position shouldBe None
    closed.leaseHolder shouldBe None
    if exactExpiry then closed.closedAt shouldBe Some(start.plusSeconds(5)) else closed.closedAt shouldBe defined
    c.entry(first).outcome shouldBe Some(outcome)
    c.queue.close(leased.lease, outcome).refused shouldBe QueueError.EntryClosed(first, outcome)
    c.queue.renew(leased.lease, ttl).refused shouldBe QueueError.EntryClosed(first, outcome)
    // a worker that would give the entry back learns it is terminal, not requeued
    c.queue.release(leased.lease).refused shouldBe QueueError.EntryClosed(first, outcome)
    c.ids() shouldBe Vector(second)
    c.entry(second).position shouldBe Some(0)
    c.take().value.entry.id shouldBe second
  }

  it should "record the thread's last event number when an entry closes" in {
    val c = Case()
    c.commitAs("direct", "c1")
    c.commitAs("direct", "c2")
    val id     = c.submit().value.entryId
    val leased = c.take().value
    c.entry(id).closedAtSeq shouldBe None
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value.closedAtSeq shouldBe Some(2L)
    c.commitAs("direct", "c3")
    c.entry(id).closedAtSeq shouldBe Some(2L)
    val fresh  = c.submit(on = c.newThread()).value.entryId
    val second = c.take().value
    second.entry.id shouldBe fresh
    c.queue.close(second.lease, EntryOutcome.Done(None, None)).value.closedAtSeq shouldBe Some(0L)
  }

  it should "read every outcome back as it was closed with" in {
    val c = Case()
    val outcomes = Vector(
      EntryOutcome.Done(None, None),
      EntryOutcome.Done(Some("c1"), Some(CheckpointStatus.Completed)),
      EntryOutcome.Failed(FailureReason.AttemptsExhausted(3)),
      EntryOutcome.Failed(FailureReason.RunFailed("it failed")),
      EntryOutcome.Failed(FailureReason.Unrunnable("no worker")),
      EntryOutcome.Failed(FailureReason.Abandoned),
      EntryOutcome.Cancelled(CancelReason.ThreadDeleted),
      EntryOutcome.Cancelled(CancelReason.Requested(Some("stop"))),
      EntryOutcome.Cancelled(CancelReason.Requested(None)),
      EntryOutcome.Interrupted(None)
    )
    outcomes.foreach { outcome =>
      val id     = c.submit(on = c.newThread()).value.entryId
      val leased = c.take().value
      leased.entry.id shouldBe id
      c.queue.close(leased.lease, outcome).value
      c.reopened()
      c.entry(id).outcome shouldBe Some(outcome)
    }
  }

  it should "answer awaitClosed when the entry closes, or as it is after the timeout" in {
    val c      = Case()
    val id     = c.submit().value.entryId
    val leased = c.take().value
    c.queue.awaitClosed(None, id, 50.millis).value.isOpen shouldBe true
    val waiter = new java.util.concurrent.atomic.AtomicReference[Result[QueueEntry]]()
    val done   = new CountDownLatch(1)
    val thread = Thread.ofVirtual().start { () =>
      waiter.set(c.queue.awaitClosed(None, id, contractWait))
      done.countDown()
    }
    Thread.sleep(50)
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    done.await(contractWait.toSeconds, TimeUnit.SECONDS) shouldBe true
    waiter.get.value.outcome shouldBe Some(EntryOutcome.Done(None, None))
    thread.join()
  }

  it should "end an awaitClosed wait when its thread is interrupted" in {
    val c      = Case()
    val id     = c.submit().value.entryId
    val waiter = new java.util.concurrent.atomic.AtomicReference[Result[QueueEntry]]()
    val thread = Thread.ofVirtual().start(() => waiter.set(c.queue.awaitClosed(None, id, contractWait)))
    Thread.sleep(50)
    thread.interrupt()
    thread.join(contractWait.toMillis)
    thread.isAlive shouldBe false
    waiter.get.refused shouldBe a[CancelledError]
  }

  // ---- retention ----

  it should "reclaim closed entries once their ticket lifetime has passed, never an open one" in {
    val c      = Case()
    val closed = c.submit().value.entryId
    val open   = c.submit(on = c.newThread()).value.entryId
    val leased = c.take().value
    leased.entry.id shouldBe closed
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    c.advance(30.minutes)
    c.queue.reclaim(1.hour, 10000).value
    c.entry(closed).isOpen shouldBe false
    c.advance(31.minutes)
    c.queue.reclaim(1.hour, 10000).value should be >= 1
    c.queue.entry(None, closed).refused shouldBe QueueError.TicketExpired(closed)
    c.queue.awaitClosed(None, closed, 10.millis).refused shouldBe QueueError.TicketExpired(closed)
    c.entry(open).isOpen shouldBe true
    c.queue.reclaim(1.hour, 0).value shouldBe 0
  }

  // ---- rule 4's evidence ----

  it should "keep the newest checkpoint of an open entry's runs through prune, and let it go once closed" in {
    val c      = Case()
    val id     = c.submit().value.entryId
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value
    c.commitAs(run, "admitted")
    c.commitAs(run, "own-later")
    (1 to 3).foreach(n => c.commitAs("direct", s"direct-$n"))
    c.checkpointer.prune(c.thread, RetentionPolicy(maxCheckpoints = Some(1))).value
    c.checkpointer.latestOfRuns(c.thread, Set(RunId(run))).value.map(_.id) shouldBe Some("own-later")
    c.checkpointer.history(c.thread, None, 100).value.map(_.id) shouldBe Vector("direct-3", "own-later")
    c.queue.close(leased.lease, EntryOutcome.Done(Some("direct-3"), Some(CheckpointStatus.Running))).value
    c.checkpointer.prune(c.thread, RetentionPolicy(maxCheckpoints = Some(1))).value
    c.checkpointer.latestOfRuns(c.thread, Set(RunId(run))).value shouldBe None
    c.entry(id).outcome shouldBe defined
  }

  it should "classify an attempt by the run-id lookup, whatever ran on the thread since" in {
    val c = Case()
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    val entry = c.queue.recordAttempt(leased.lease, RunId(run)).value match
      case AttemptStart.Recorded(e) => e
      case other                    => fail(s"expected the attempt recorded, got $other")
    entry.admitted shouldBe false
    def plan() =
      AttemptPlan.of(
        entry,
        c.checkpointer.latestOfRuns(c.thread, entry.runIds).value,
        c.checkpointer.latest(c.thread).value.map(_.checkpoint)
      )
    plan() shouldBe AttemptPlan.Start
    c.commitAs(run, "admitted")
    plan() shouldBe AttemptPlan.Recover
    c.entry(entry.id).admitted shouldBe true
    c.commitAs("direct", "moved-on", status = CheckpointStatus.Completed)
    plan() shouldBe AttemptPlan.Close(EntryOutcome.Done(Some("moved-on"), Some(CheckpointStatus.Completed)))
  }

  it should "keep an entry admitted when a direct run's blocked turn retracts its run's checkpoints" in {
    val c = Case()
    c.commitAs("direct", "settled", status = CheckpointStatus.Completed)
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value shouldBe a[AttemptStart.Recorded]
    // the attempt admits the input and dies mid-run
    c.commitAs(run, "admitted")
    // a direct recovery's turn is blocked: its closing checkpoint retracts the turn, the attempt's checkpoint with it
    c.tryCommit("recovery", "blocked", status = CheckpointStatus.Failed, retract = true).value
    c.checkpointer.latestOfRuns(c.thread, Set(RunId(run))).value shouldBe None
    // the next attempt still knows the input was admitted, and closes the entry rather than run it again
    c.advance(ttl + 1.second)
    val again = c.take("worker-2").value
    val entry = c.queue.recordAttempt(again.lease, RunId(s"run-${unique()}")).value match
      case AttemptStart.Recorded(e) => e
      case other                    => fail(s"expected the attempt recorded, got $other")
    entry.admitted shouldBe true
    val plan = AttemptPlan.of(
      entry,
      c.checkpointer.latestOfRuns(c.thread, entry.runIds).value,
      c.checkpointer.latest(c.thread).value.map(_.checkpoint)
    )
    plan match
      case AttemptPlan.Close(EntryOutcome.Failed(FailureReason.RunFailed(message))) => message should include("blocked")
      case other => fail(s"expected the entry closed as the thread's run failed, got $other")
  }

  it should "not mark an entry admitted for a run it did not record, nor a closed one" in {
    val c     = Case()
    val first = c.submit().value.entryId
    val held  = c.take().value
    val run   = s"run-${unique()}"
    c.queue.recordAttempt(held.lease, RunId(run)).value
    c.queue.close(held.lease, EntryOutcome.Done(None, None)).value
    val second = c.submit().value.entryId
    c.commitAs("direct", "c1")
    c.commitAs(run, "late")
    c.entry(first).admitted shouldBe false
    c.entry(second).admitted shouldBe false
  }

  // ---- the store's sweep (design 4.53) ----

  /** Sweeps the whole store, a page at a time, with no guard. */
  private def sweepAll(c: Case, policy: SweepPolicy): Unit =
    @scala.annotation.tailrec
    def from(after: Option[ThreadId]): Unit =
      c.checkpointer.sweep(policy, after, SweepGuard.none).value.next match
        case None       => ()
        case Some(next) => from(Some(next))
    from(None)

  it should "keep the newest checkpoint of an open entry's runs through a sweep whose guard protects nothing" in {
    val c = Case()
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value
    c.commitAs(run, "admitted")
    (1 to 3).foreach(n => c.commitAs("direct", s"direct-$n"))
    sweepAll(c, SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), batchSize = SweepPolicy.MaxBatchSize))
    c.checkpointer.latestOfRuns(c.thread, Set(RunId(run))).value.map(_.id) shouldBe Some("admitted")
    c.checkpointer.history(c.thread, None, 100).value.map(_.id) shouldBe Vector("direct-3", "admitted")
  }

  it should "answer the attempts of every tenant's open entries by thread, for the sweep's guard" in {
    val c       = Case()
    val quiet   = c.newThread()
    val waiting = c.newThread()
    val closed  = c.newThread()
    c.submit().value
    c.submit(on = waiting, tenant = Some(TenantId("t2"))).value
    c.submit(on = closed).value
    val leased = c.take().value
    val run    = RunId(s"run-${unique()}")
    c.queue.recordAttempt(leased.lease, run).value shouldBe a[AttemptStart.Recorded]
    c.take().value.entry.threadId shouldBe waiting
    val other = c.take().value
    other.entry.threadId shouldBe closed
    c.queue.recordAttempt(other.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.close(other.lease, EntryOutcome.Done(None, None)).value
    c.queue.openRuns(Vector(c.thread, quiet, waiting, closed)).value shouldBe
      Map(c.thread -> Set(run), waiting -> Set.empty[RunId])
    c.queue.openRuns(Vector.empty).value shouldBe Map.empty
  }

  it should "say whether a take replaced an expired lease, never for a fresh or a given-back entry" in {
    val c = Case()
    c.submit().value
    val first = c.take().value
    first.expiredLease shouldBe false
    c.queue.release(first.lease).value
    val again = c.take().value
    again.expiredLease shouldBe false
    c.advance(31.seconds)
    val takeover = c.take("worker-2").value
    takeover.expiredLease shouldBe true
    takeover.entry.id shouldBe first.entry.id
  }

  it should "count each agent's waiting and leased open entries, and the oldest waiting one's age, by its clock" in {
    val c     = Case()
    val none  = AgentId.of(s"c-${unique()}").toOption.get
    val other = c.newThread()
    val third = c.newThread()
    c.submit().value
    c.submit().value
    c.advance(5.seconds)
    c.submit(on = other).value
    c.submit(on = third, by = c.other).value
    c.queue.depth(Set.empty).value shouldBe Map.empty
    val before = c.queue.depth(Set(c.agent, c.other, none)).value
    before.keySet shouldBe Set(c.agent, c.other)
    (before(c.agent).waiting, before(c.agent).leased) shouldBe (3L, 0L)
    (before(c.other).waiting, before(c.other).leased) shouldBe (1L, 0L)
    if exactExpiry then
      before(c.agent).oldestWaiting shouldBe Some(5.seconds)
      before(c.other).oldestWaiting shouldBe Some(Duration.Zero)
    // the oldest head leased: the thread's second entry, submitted with it, is now the oldest waiting
    c.advance(5.seconds)
    val leased = c.take().value
    val during = c.queue.depth(Set(c.agent)).value(c.agent)
    (during.waiting, during.leased) shouldBe (2L, 1L)
    if exactExpiry then during.oldestWaiting shouldBe Some(10.seconds)
    else during.oldestWaiting.value should be >= 10.seconds
    // an expired lease waits again; a closed entry is not counted
    c.advance(31.seconds)
    val lapsed = c.queue.depth(Set(c.agent)).value(c.agent)
    (lapsed.waiting, lapsed.leased) shouldBe (3L, 0L)
    val retaken = c.take().value
    retaken.entry.id shouldBe leased.entry.id
    c.queue.close(retaken.lease, EntryOutcome.Done(None, None)).value
    val after = c.queue.depth(Set(c.agent)).value(c.agent)
    (after.waiting, after.leased) shouldBe (2L, 0L)
  }

  it should "close a head whose stored entry does not decode, take the next, and answer it without its input (#3091)" in {
    val c      = Case()
    val bad    = c.submit().value.entryId
    val queued = c.submit().value.entryId
    val other  = c.newThread()
    c.submit(on = other).value
    if !spoilInput(c.stores, bad) then cancel("the store cannot store an entry it cannot read")
    // read back, with what cannot be read replaced: never a failed call
    c.entry(bad).input shouldBe a[QueuedInput.Unreadable]
    c.ids() shouldBe Vector(bad, queued)
    // the take closes it and goes on: the thread's next entry is now the oldest head
    c.take().value.entry.id shouldBe queued
    val failed = c.entry(bad)
    failed.outcome.value match
      case EntryOutcome.Failed(FailureReason.Unrunnable(message)) => message should include("cannot be read")
      case other                                                  => fail(s"closed $other")
    failed.input shouldBe a[QueuedInput.Unreadable]
    c.queue.cancel(None, CancelTarget.Entry(bad), CancelReason.Requested(None)).value.entries.map(_.id) shouldBe
      Vector(bad)
    c.queue.awaitClosed(None, bad, 1.second).value.isOpen shouldBe false
  }

  it should "withdraw the stop an Interrupt entry asked when it is cancelled before it starts (#3094)" in {
    val c       = Case()
    val running = c.submit().value.entryId
    val leased  = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value
    val interrupting = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    c.queue.renew(leased.lease, ttl).value.stop shouldBe Some(StopRequest.Interrupt(interrupting))
    c.queue.cancel(None, CancelTarget.Entry(interrupting), CancelReason.Requested(None)).value.closed shouldBe
      Set(interrupting)
    // nothing interrupts the running entry now: it runs on, and is not closed Interrupted
    c.queue.renew(leased.lease, ttl).value.stop shouldBe None
    c.entry(running).stopRequest shouldBe None
    // a cancel asked of the running entry is never withdrawn by another entry's close
    val second = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    val reason = CancelReason.Requested(Some("stop"))
    c.queue.cancel(None, CancelTarget.Entry(running), reason).value
    c.queue.cancel(None, CancelTarget.Entry(second), reason).value
    c.queue.renew(leased.lease, ttl).value.stop shouldBe Some(StopRequest.Cancel(reason))
  }

  it should "refuse a submission past its thread's open-entry bound, per tenant, or past its input bound (#3095)" in {
    val c      = Case()
    val tenant = Some(TenantId(s"t-${unique()}"))
    def bounded(by: Option[TenantId]) =
      c.queue.submit(
        Submission(c.thread, c.agent, QueuedInput.query("q"), by, BusyThreadPolicy.Enqueue).withMaxOpenPerThread(2)
      )
    bounded(None).value.position shouldBe Some(0)
    bounded(None).value.position shouldBe Some(1)
    bounded(None).left.value shouldBe QueueError.ThreadQueueFull(c.thread, 2)
    // another tenant's entries are its own (rule 9)
    bounded(tenant).value.position shouldBe Some(0)
    // a closed entry makes room
    val leased = c.take().value
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    bounded(None).value.position shouldBe Some(1)
    val large = Submission(c.newThread(), c.agent, QueuedInput.query("x" * 200)).withMaxInputBytes(100)
    // a store that stores the input otherwise - sealed - may count more bytes
    c.queue.submit(large).left.value match
      case QueueError.InputTooLarge(bytes, limit) =>
        bytes should be >= large.inputBytes
        limit shouldBe 100L
      case other => fail(s"refused with $other")
  }

  it should "take only heads past a request's after (#3096)" in {
    val c      = Case()
    val first  = c.submit().value.entryId
    val second = c.submit(on = c.newThread()).value.entryId
    c.queue.take(TakeRequest("w", Set(c.agent), ttl, after = Some(first))).value.value.entry.id shouldBe second
    c.queue.take(TakeRequest("w", Set(c.agent), ttl, after = Some(second))).value shouldBe None
    c.take().value.entry.id shouldBe first
  }

  // ---- take order (#3370) ----

  it should "read each entry's priority back, 0 when none was named, across a reopen, and re-drive it (#3370)" in {
    val c      = Case()
    val high   = c.submit(priority = 7).value.entryId
    val plain  = c.submit(on = c.newThread()).value.entryId
    val lowest = c.submit(on = c.newThread(), priority = Int.MinValue).value.entryId
    c.entry(high).priority shouldBe 7
    c.entry(plain).priority shouldBe 0
    c.entry(lowest).priority shouldBe Int.MinValue
    c.reopened()
    c.entry(high).priority shouldBe 7
    val leased = c.take().value
    leased.entry.id shouldBe high
    leased.entry.priority shouldBe 7
    c.queue.recordAttempt(leased.lease, RunId(s"prio-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    c.queue.close(leased.lease, EntryOutcome.Failed(FailureReason.AttemptsExhausted(1))).value
    c.entry(c.queue.requeue(None, high).value.entryId).priority shouldBe 7
  }

  it should "take the highest-priority head first, then by id within a priority (#3370)" in {
    val c      = Case()
    val plain  = c.submit(on = c.newThread()).value.entryId
    val high   = c.submit(on = c.newThread(), priority = 5).value.entryId
    val high2  = c.submit(on = c.newThread(), priority = 5).value.entryId
    val low    = c.submit(on = c.newThread(), priority = -1).value.entryId
    val middle = c.submit(on = c.newThread(), priority = 2).value.entryId
    Vector.fill(5)(c.take().value.entry.id) shouldBe Vector(high, high2, middle, plain, low)
    c.take() shouldBe None
  }

  it should "keep a thread's order whatever its entries' priorities: a higher one waits behind its head (#3370)" in {
    val c      = Case()
    val head   = c.submit().value.entryId
    val behind = c.submit(priority = 9).value.entryId
    val other  = c.submit(on = c.newThread(), priority = 1).value.entryId
    c.ids() shouldBe Vector(head, behind)
    // the thread's head competes with its own priority, 0, so the other thread's goes first
    c.take().value.entry.id shouldBe other
    val leased = c.take().value
    leased.entry.id shouldBe head
    c.take() shouldBe None
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    c.take().value.entry.id shouldBe behind
  }

  it should "take tenants' heads in turn, so one tenant's burst never holds another's back (#3370)" in {
    val c      = Case()
    val burst  = TenantId(s"burst-${unique()}")
    val quiet  = TenantId(s"quiet-${unique()}")
    val bursts = Vector.fill(4)(c.submit(on = c.newThread(), tenant = Some(burst)).value.entryId)
    val quiets = Vector.fill(2)(c.submit(on = c.newThread(), tenant = Some(quiet)).value.entryId)
    // no tenant is a tenant of its own
    val untenanted = c.submit(on = c.newThread()).value.entryId
    Vector.fill(7)(c.take().value.entry.id) shouldBe
      Vector(bursts(0), quiets(0), untenanted, bursts(1), quiets(1), bursts(2), bursts(3))
    c.take() shouldBe None
  }

  it should "count a tenant's turns per agent: a take of another agent's entry spends none (#3370)" in {
    val c      = Case()
    val busy   = TenantId(s"busy-${unique()}")
    val other  = TenantId(s"other-${unique()}")
    val first  = c.submit(on = c.newThread(), tenant = Some(busy)).value.entryId
    val second = c.submit(on = c.newThread(), tenant = Some(busy)).value.entryId
    val theirs = c.submit(on = c.newThread(), tenant = Some(other)).value.entryId
    val away   = c.submit(on = c.newThread(), tenant = Some(busy), by = c.other).value.entryId
    c.take(agents = Set(c.other)).value.entry.id shouldBe away
    // `busy` was served for the other agent only: for this one neither tenant has been, so the oldest head goes first
    Vector.fill(3)(c.take().value.entry.id) shouldBe Vector(first, theirs, second)
  }

  it should "put priority before tenants' turns (#3370)" in {
    val c       = Case()
    val urgent  = TenantId(s"urgent-${unique()}")
    val waiting = TenantId(s"waiting-${unique()}")
    val later   = c.submit(on = c.newThread(), tenant = Some(waiting)).value.entryId
    val one     = c.submit(on = c.newThread(), tenant = Some(urgent), priority = 1).value.entryId
    val two     = c.submit(on = c.newThread(), tenant = Some(urgent), priority = 1).value.entryId
    Vector.fill(3)(c.take().value.entry.id) shouldBe Vector(one, two, later)
  }

  it should "count a take whose lease was given back as its tenant's turn (#3370)" in {
    val c      = Case()
    val served = TenantId(s"served-${unique()}")
    val fresh  = TenantId(s"fresh-${unique()}")
    val first  = c.submit(on = c.newThread(), tenant = Some(served)).value.entryId
    val second = c.submit(on = c.newThread(), tenant = Some(served)).value.entryId
    val leased = c.take().value
    leased.entry.id shouldBe first
    // given back: the take still counts, so the other tenant's head, submitted later, goes first
    c.queue.release(leased.lease).value
    val theirs = c.submit(on = c.newThread(), tenant = Some(fresh)).value.entryId
    Vector.fill(3)(c.take().value.entry.id) shouldBe Vector(theirs, first, second)
  }

  it should "page through heads in id order alone when a take sets after (#3370)" in {
    val c      = Case()
    val first  = c.submit(on = c.newThread()).value.entryId
    val second = c.submit(on = c.newThread()).value.entryId
    val urgent = c.submit(on = c.newThread(), priority = 9).value.entryId
    c.queue.take(TakeRequest("w", Set(c.agent), ttl, after = Some(first))).value.value.entry.id shouldBe second
    c.take().value.entry.id shouldBe urgent
    c.take().value.entry.id shouldBe first
  }

  it should "close heads no worker took within an age, and nothing else, and show every agent's depth (#3093)" in {
    val c       = Case()
    val stray   = AgentId.of(s"s-${unique()}").toOption.get
    val untaken = c.submit(by = stray).value.entryId
    val behind  = c.submit(by = stray).value.entryId
    // a head leased for longer than the age, and one a live direct run's claim holds back
    val leasedOn = c.newThread()
    val leased   = c.submit(on = leasedOn).value.entryId
    c.queue.take(TakeRequest("w", Set(c.agent), 3.hours)).value.value.entry.id shouldBe leased
    val claimedOn = c.newThread()
    val claimed   = c.submit(on = claimedOn, by = stray).value.entryId
    c.checkpointer.claim(claimedOn, ClaimRequest(RunId(s"direct-${unique()}"), None, 3.hours)).value
    c.queue.allDepths().value(stray).waiting shouldBe 3L
    c.queue.depth(Set(c.agent)).value.keySet shouldBe Set(c.agent)
    c.advance(2.hours)
    val fresh = c.submit(on = c.newThread(), by = stray).value.entryId
    // store-wide: earlier cases' leftovers may close too
    val closed = c.queue.closeUntaken(1.hour, 10_000).value
    closed.map(_.id) should contain(untaken)
    closed.map(_.id) should not contain behind
    c.entry(untaken).outcome.value match
      case EntryOutcome.Failed(FailureReason.Unrunnable(message)) => message should include(stray.value)
      case other                                                  => fail(s"closed $other")
    Vector(behind, leased, claimed, fresh).map(c.entry(_).isOpen) shouldBe Vector(true, true, true, true)
    c.queue.closeUntaken(1.hour, 0).value shouldBe empty
  }

  it should "keep refusing a deleted entry's attempt once a sweep has reclaimed the thread's tombstone" in {
    val c = Case()
    c.commitAs("direct", "c1")
    c.submit().value
    val leased = c.take().value
    val run    = s"run-${unique()}"
    c.queue.recordAttempt(leased.lease, RunId(run)).value shouldBe a[AttemptStart.Recorded]
    c.deleteThread()
    c.advance(2.hours)
    sweepAll(c, SweepPolicy(tombstoneAge = Some(1.hour), batchSize = SweepPolicy.MaxBatchSize))
    // the tombstone is gone, but the fence lives in the queue
    c.tryCommit(run, "late").refused shouldBe a[GraphError.InvalidCommit]
    c.checkpointer.latest(c.thread).value shouldBe None
    val again = c.take("worker-2").value
    c.queue.recordAttempt(again.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.ThreadDeleted]
  }

  // ---- webhook deliveries (#2447, run-completion webhooks design, Decisions 2, 3 and 6) ----

  private val hook      = WebhookName.of("contract.hook").toOption.get
  private val otherHook = WebhookName.of("contract.other").toOption.get

  private def outboxOf(c: Case): WebhookOutbox =
    webhookOutbox(c.stores).getOrElse(cancel("the store keeps no webhook outbox"))

  /** Submits on `c`'s thread, naming `webhook`. */
  private def submitNaming(
    c: Case,
    webhook: Option[WebhookName],
    policy: BusyThreadPolicy = BusyThreadPolicy.Enqueue,
    key: Option[String] = None,
    tenant: Option[TenantId] = None
  ): Result[Ticket] =
    c.queue.submit(
      Submission(
        c.thread,
        c.agent,
        QueuedInput.query("hello"),
        tenant,
        policy,
        key.map(SubmissionKey.of(_).toOption.get)
      )
        .withWebhook(webhook)
    )

  /**
   * The ids of the deliveries `outbox` holds for `entry`, read by [[deliveryIdsOf]], or else as many as a take finds:
   * what "exactly one" is checked by.
   */
  private def deliveriesOf(c: Case, outbox: WebhookOutbox, entry: EntryId): Vector[DeliveryId] =
    deliveryIdsOf(c.stores, entry).getOrElse(
      outbox.take(s"contract-${unique()}", ttl, 10_000).value.map(_.delivery).filter(_.entryId == entry).map(_.id)
    )

  /** Checks that `entry`, closed with `outcome`, has exactly one delivery to `hook`, carrying that outcome. */
  private def deliveredOnce(c: Case, outbox: WebhookOutbox, entry: EntryId, outcome: EntryOutcome): Assertion =
    val closed = c.entry(entry)
    closed.outcome shouldBe Some(outcome)
    val read = outbox.delivery(None, entry).value.value
    read.webhook shouldBe hook
    read.closedAt shouldBe closed.closedAt.value
    read.payload("data")("outcome") shouldBe EntryOutcome.toJson(outcome)
    deliveriesOf(c, outbox, entry) shouldBe Vector(read.id)

  it should "keep the webhook a submission names with its entry" in {
    val c = Case()
    outboxOf(c)
    val named = submitNaming(c, Some(hook)).value
    val plain = c.submit().value
    c.entry(named.entryId).webhook shouldBe Some(hook)
    c.entry(plain.entryId).webhook shouldBe None
  }

  it should "write exactly one delivery when a leased entry naming a webhook is closed" in {
    val c      = Case()
    val outbox = outboxOf(c)
    val id     = submitNaming(c, Some(hook)).value.entryId
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    outbox.delivery(None, id).value shouldBe None
    val outcome = EntryOutcome.Done(Some("c-9"), Some(CheckpointStatus.Suspended))
    c.queue.close(leased.lease, outcome).value
    deliveredOnce(c, outbox, id, outcome)
  }

  it should "write exactly one delivery when a cancel closes an entry naming a webhook before it ran" in {
    val c       = Case()
    val outbox  = outboxOf(c)
    val id      = submitNaming(c, Some(hook)).value.entryId
    val reason  = CancelReason.Requested(Some("no longer needed"))
    val outcome = EntryOutcome.Cancelled(reason)
    c.queue.cancel(None, CancelTarget.Entry(id), reason).value.closed shouldBe Set(id)
    // a second cancel finds it closed, and writes nothing more
    c.queue.cancel(None, CancelTarget.Entry(id), reason).value.closed shouldBe empty
    deliveredOnce(c, outbox, id, outcome)
  }

  it should "write exactly one delivery when a later Interrupt submission closes one naming a webhook" in {
    val c       = Case()
    val outbox  = outboxOf(c)
    val earlier = submitNaming(c, Some(hook), BusyThreadPolicy.Interrupt).value.entryId
    val later   = c.submit(policy = BusyThreadPolicy.Interrupt).value
    later.interrupted.map(_.id) shouldBe Vector(earlier)
    deliveredOnce(c, outbox, earlier, EntryOutcome.Interrupted(Some(later.entryId)))
    // the later entry names none, and is open
    outbox.delivery(None, later.entryId).value shouldBe None
  }

  it should "write exactly one delivery when an attempt finds the thread of an entry naming a webhook deleted" in {
    val c      = Case()
    val outbox = outboxOf(c)
    val id     = submitNaming(c, Some(hook)).value.entryId
    c.deleteThread()
    val leased = c.take().value
    c.queue.recordAttempt(leased.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.ThreadDeleted]
    deliveredOnce(c, outbox, id, EntryOutcome.Cancelled(CancelReason.ThreadDeleted))
  }

  it should "write no delivery for an entry that names no webhook, however it closes" in {
    val c      = Case()
    val outbox = outboxOf(c)
    val closed = c.submit().value.entryId
    val leased = c.take().value
    c.queue.close(leased.lease, EntryOutcome.Done(None, None)).value
    val cancelled = c.submit().value.entryId
    c.queue.cancel(None, CancelTarget.Entry(cancelled), CancelReason.ThreadDeleted).value
    val earlier = c.submit(policy = BusyThreadPolicy.Interrupt).value.entryId
    c.submit(policy = BusyThreadPolicy.Interrupt).value.interrupted.map(_.id) shouldBe Vector(earlier)
    Vector(closed, cancelled, earlier).foreach { id =>
      c.entry(id).isOpen shouldBe false
      outbox.delivery(None, id).value shouldBe None
      deliveriesOf(c, outbox, id) shouldBe empty
    }
  }

  it should "refuse a retry under a held key that names another webhook, or none" in {
    val c = Case()
    outboxOf(c)
    val key   = s"k-${unique()}"
    val first = submitNaming(c, Some(hook), key = Some(key)).value
    val again = submitNaming(c, Some(hook), key = Some(key)).value
    again.existing shouldBe true
    again.entryId shouldBe first.entryId
    val reused = QueueError.SubmissionKeyReused(SubmissionKey.of(key).toOption.get, first.entryId)
    submitNaming(c, Some(otherHook), key = Some(key)).refused shouldBe reused
    submitNaming(c, None, key = Some(key)).refused shouldBe reused
    c.ids() shouldBe Vector(first.entryId)
  }

  it should "write exactly one delivery when closeUntaken closes an entry naming a webhook" in {
    val c      = Case()
    val outbox = outboxOf(c)
    // an agent no worker serves: its entry is never taken
    val stray = AgentId.of(s"s-${unique()}").toOption.get
    val id = c.queue
      .submit(
        Submission(c.thread, stray, QueuedInput.query("hello"), None, BusyThreadPolicy.Enqueue, None).withWebhook(hook)
      )
      .value
      .entryId
    c.advance(2.hours)
    // store-wide: earlier cases' leftovers may close too
    c.queue.closeUntaken(1.hour, 10_000).value.map(_.id) should contain(id)
    val outcome = c.entry(id).outcome.value
    outcome shouldBe a[EntryOutcome.Failed]
    deliveredOnce(c, outbox, id, outcome)
  }

  it should "write exactly one delivery when a take closes an entry naming a webhook whose input cannot be read" in {
    val c      = Case()
    val outbox = outboxOf(c)
    val id     = submitNaming(c, Some(hook)).value.entryId
    if !spoilInput(c.stores, id) then cancel("the store cannot store an entry it cannot read")
    c.take() shouldBe None
    val outcome = c.entry(id).outcome.value
    outcome match
      case EntryOutcome.Failed(FailureReason.Unrunnable(_)) => succeed
      case other                                            => fail(s"closed $other")
    deliveredOnce(c, outbox, id, outcome)
  }

  it should "carry a dead letter's webhook to the entry a requeue makes, which writes its own delivery" in {
    val c      = Case()
    val outbox = outboxOf(c)
    val id     = submitNaming(c, Some(hook)).value.entryId
    val first  = c.take().value
    c.queue.recordAttempt(first.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    val failed = EntryOutcome.Failed(FailureReason.RunFailed("boom"))
    c.queue.close(first.lease, failed).value
    deliveredOnce(c, outbox, id, failed)
    // the caller was told it failed; the re-drive's outcome reaches it too
    val again = c.queue.requeue(None, id).value.entryId
    c.entry(again).webhook shouldBe Some(hook)
    val second = c.take().value
    c.queue.recordAttempt(second.lease, RunId(s"run-${unique()}")).value shouldBe a[AttemptStart.Recorded]
    val done = EntryOutcome.Done(None, None)
    c.queue.close(second.lease, done).value
    deliveredOnce(c, outbox, again, done)
  }

  it should "refuse a submission naming a webhook when it keeps no webhook outbox" in {
    val c = Case()
    if webhookOutbox(c.stores).isDefined then cancel("the store keeps a webhook outbox")
    submitNaming(c, Some(hook)).refused shouldBe a[ValidationError]
    c.ids() shouldBe empty
  }

object RunQueueContract:

  /** A store's checkpointer and the run queue in the same database. */
  final case class Stores(checkpointer: Checkpointer, queue: RunQueue)
