package org.llm4s.agent.testkit

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, ZoneId }
import java.util.concurrent.{ CountDownLatch, CyclicBarrier, Executors, TimeUnit }
import scala.annotation.unused
import scala.concurrent.duration.*

/**
 * The contract every [[org.llm4s.agent.service.ScheduleStore]] must meet (#2446, slice C2 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`), as a ScalaTest suite. Mix it into a spec and
 * implement [[newStores]]:
 *
 * {{{
 * class InMemoryScheduleStoreContractSpec extends AnyFlatSpec with ScheduleStoreContract:
 *   protected def newStores(clock: java.time.Clock): ScheduleStoreContract.Stores =
 *     ScheduleStoreContract.Stores(InMemoryCheckpointer(clock).scheduleStore)
 * }}}
 *
 * The cases are the ones the `ScheduleStore` Scaladoc states: a schedule created, read back, and kept through a
 * reopen; a second create of an id refused `Exists`, before `TooMany`; `TooMany` counted atomically, of creates
 * raced from as many stores over the storage; an update only from the revision it read, a claim moving the revision
 * on so that an update never rewinds the next fire time; tenant scoping, `None` apart from every tenant; listing by
 * id in byte order, after an id, by thread; `due` by the store's clock whatever the caller's clock
 * says; a claim won by exactly one of the claims raced at once from as many stores, and none for a paused, edited,
 * deleted or already claimed schedule; the first settle winning, raced too; unsettled firings listed once
 * `redriveAfter` has passed; fresh threads listed for deletion at their deadline; and reclaim never removing an
 * unsettled firing or one whose thread is still to be deleted.
 *
 * Times are judged by the store's clock. By default the store must use the `clock` it is given, and the suite moves a
 * [[ManualClock]]; a store that judges time by a database server's clock overrides [[advanceStoreClock]] and sets
 * [[exactExpiry]] to `false`, as for `RunQueueContract`. A durable store overrides [[reopen]] and [[sibling]].
 *
 * Cases may share one database: each uses a tenant of its own, and reads the store-wide calls (`due`,
 * `threadsToDelete`, `reclaim`) only for its own tenant.
 */
trait ScheduleStoreContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:
  import ScheduleStoreContract.Stores

  /** A schedule store for one case, judging time by `clock`. */
  protected def newStores(clock: Clock): Stores

  /** Closes `stores` and opens their storage again, as a restarted process would. The default hands them back. */
  protected def reopen(stores: Stores, @unused clock: ManualClock): Stores = stores

  /** Other stores over the same storage, as another process would open; the default hands `stores` back. */
  protected def sibling(stores: Stores, @unused clock: ManualClock): Stores = stores

  /** Closes stores a case opened besides its own ([[sibling]]). The default closes [[Stores.resource]]. */
  protected def closeExtra(stores: Stores): Unit = stores.resource.foreach(_.close())

  /** Makes the store's time move forward by `by`; the default moves `clock`. */
  protected def advanceStoreClock(@unused stores: Stores, clock: ManualClock, by: FiniteDuration): Unit =
    clock.advance(by)

  /** Whether the store's times are exactly the injected clock's; `false` for a store's own clock. */
  protected def exactExpiry: Boolean = true

  /** How long a case waits for a background step before it fails rather than hangs. */
  protected def contractWait: FiniteDuration = 10.seconds

  private val start       = Instant.parse("2026-11-22T12:00:00Z")
  private val everyMinute = CronExpression.parse("* * * * *").toOption.get
  private val wide        = 10000

  private def unique(): String = java.util.UUID.randomUUID().toString.replace("-", "").take(20)

  final private class Case:
    val clock: ManualClock                = ManualClock(start)
    @volatile private var current         = newStores(clock)
    val tenant: Option[TenantId]          = Some(TenantId(s"t-${unique()}"))
    val agent: AgentId                    = AgentId.of(s"a-${unique()}").toOption.get
    def stores: Stores                    = current
    def store: ScheduleStore              = current.schedules
    def reopened(): Unit                  = current = reopen(current, clock)
    def another(): Stores                 = sibling(current, clock)
    def advance(by: FiniteDuration): Unit = advanceStoreClock(current, clock, by)
    def now: Instant                      = store.now.value

    def newId(): ScheduleId = ScheduleId.of(s"s-${unique()}").value

    def schedule(
      id: ScheduleId = newId(),
      target: ScheduleTarget = ScheduleTarget.FreshThread(Some(7.days)),
      tenant: Option[TenantId] = tenant,
      input: QueuedInput = QueuedInput.query("good morning")
    ): Schedule =
      Schedule(id, agent, everyMinute, input, target = target, tenantId = tenant)

    /** Creates `s`, due `in` from the store's now. */
    def created(s: Schedule = schedule(), in: FiniteDuration = 1.minute, max: Int = 100): Schedule =
      store.create(s, now.plusNanos(in.toNanos), max).value

    def read(s: Schedule): Schedule = store.schedule(s.tenantId, s.id).value

    /** Claims `s`'s next fire time as it was read, moving it on a minute. */
    def claim(s: Schedule, thread: ThreadId = newThread(), missed: Int = 0): Option[Firing] =
      val at = s.nextFireAt.value
      store.claim(s, at, at.plusSeconds(60), thread, missed).value

    def newThread(): ThreadId = ThreadId(s"schedule-contract-${unique()}")

    def firingsOf(s: Schedule): Vector[Firing] = store.firings(s.tenantId, s.id, wide).value

    def mine[A](all: Vector[A])(tenantOf: A => Option[TenantId]): Vector[A] = all.filter(a => tenantOf(a) == tenant)

  extension [A](result: Result[A])
    private def refused: org.llm4s.error.LLMError = result match
      case Left(error)  => error
      case Right(value) => fail(s"expected a refusal, but the call succeeded with $value")

  /** Runs `call` on each of `stores` at once, from as many threads, answering each result in `stores`' order. */
  private def raced[A](stores: Vector[Stores])(call: (Stores, Int) => Result[A]): Vector[Result[A]] =
    val barrier  = new CyclicBarrier(stores.size)
    val pool     = Executors.newFixedThreadPool(stores.size)
    val answers  = new java.util.concurrent.ConcurrentHashMap[Int, Result[A]]()
    val finished = new CountDownLatch(stores.size)
    stores.zipWithIndex.foreach { (s, i) =>
      pool.execute { () =>
        scala.util.Try(barrier.await(contractWait.toSeconds, TimeUnit.SECONDS))
        scala.util.Try(call(s, i)).foreach(answers.put(i, _))
        finished.countDown()
      }
    }
    val allDone = finished.await(contractWait.toSeconds, TimeUnit.SECONDS)
    pool.shutdownNow()
    allDone shouldBe true
    stores.indices.toVector.map(i => Option(answers.get(i)).getOrElse(fail(s"racer $i threw")))

  private def withSiblings[A](c: Case, n: Int)(body: Vector[Stores] => A): A =
    val stores = Vector.fill(n)(c.another())
    val result = body(stores)
    stores.filterNot(s => s.schedules eq c.store).foreach(closeExtra)
    result

  behavior.of("A ScheduleStore")

  // ---- create ----

  it should "create a schedule at revision 1, read it back as stored, and keep it through a reopen" in {
    val c      = Case()
    val thread = c.newThread()
    val zone   = ZoneId.of("Europe/London")
    val wanted = c
      .schedule(target = ScheduleTarget.Thread(thread), input = QueuedInput.query("report"))
      .withZone(zone)
      .withBusy(BusyThreadPolicy.Enqueue)
      .withMissed(MissedFirings.Skip(10.minutes))
    val next    = c.now.plusSeconds(90)
    val created = c.store.create(wanted, next, 100).value
    created.id shouldBe wanted.id
    created.tenantId shouldBe c.tenant
    created.agentId shouldBe c.agent
    created.cron shouldBe everyMinute
    created.zone shouldBe zone
    created.target shouldBe ScheduleTarget.Thread(thread)
    created.input shouldBe QueuedInput.query("report")
    created.busy shouldBe BusyThreadPolicy.Enqueue
    created.missed shouldBe MissedFirings.Skip(10.minutes)
    created.paused shouldBe false
    created.revision shouldBe 1L
    created.nextFireAt shouldBe Some(next)
    created.createdAt shouldBe defined
    created.updatedAt shouldBe created.createdAt
    if exactExpiry then created.createdAt shouldBe Some(start)
    c.read(created) shouldBe created
    c.reopened()
    c.read(created) shouldBe created
  }

  it should "keep a fresh-thread target's keepFor, or its absence" in {
    val c    = Case()
    val kept = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(3.hours))))
    val none = c.created(c.schedule(target = ScheduleTarget.FreshThread(None)))
    c.read(kept).target shouldBe ScheduleTarget.FreshThread(Some(3.hours))
    c.read(none).target shouldBe ScheduleTarget.FreshThread(None)
  }

  it should "refuse a second create of an id in the tenant with Exists, leaving the first as it was" in {
    val c     = Case()
    val first = c.created()
    val again = c.schedule(id = first.id, input = QueuedInput.query("something else"))
    c.store.create(again, c.now.plusSeconds(600), 100).refused shouldBe ScheduleError.Exists(first.id)
    // the id is taken whatever the count: Exists before TooMany, so a deployment script's create stays repeatable
    c.store.create(again, c.now.plusSeconds(600), 1).refused shouldBe ScheduleError.Exists(first.id)
    c.read(first) shouldBe first
  }

  it should "refuse a create past maxPerTenant with TooMany, counting only the tenant's schedules" in {
    val c     = Case()
    val first = c.created(max = 2)
    c.created(max = 2)
    c.store.create(c.schedule(), c.now.plusSeconds(60), 2).refused shouldBe ScheduleError.TooMany(2)
    // another tenant, and no tenant, count apart
    val other = Some(TenantId(s"t-${unique()}"))
    c.store.create(c.schedule(tenant = other), c.now.plusSeconds(60), 2) shouldBe a[Right[?, ?]]
    c.store.create(c.schedule(tenant = None), c.now.plusSeconds(60), 2) shouldBe a[Right[?, ?]]
    c.store.delete(c.tenant, first.id).value
    c.store.create(c.schedule(), c.now.plusSeconds(60), 2) shouldBe a[Right[?, ?]]
  }

  it should "count a tenant's schedules atomically: of creates raced from many stores, only maxPerTenant succeed" in {
    val c   = Case()
    val max = 3
    val answers = withSiblings(c, 8) { stores =>
      val next = c.now.plusSeconds(60)
      raced(stores)((s, _) => s.schedules.create(c.schedule(), next, max))
    }
    answers.count(_.isRight) shouldBe max
    answers.collect { case Left(e) => e }.foreach(_ shouldBe ScheduleError.TooMany(max))
    c.store.schedules(c.tenant, None, None, wide).value.size shouldBe max
  }

  // ---- update and delete ----

  it should "update a schedule only from the revision it was read at" in {
    val c     = Case()
    val first = c.created()
    c.advance(1.minute)
    val next    = c.now.plusSeconds(3600)
    val changed = c.store.update(first.withInput(QueuedInput.query("changed")), next).value
    changed.revision shouldBe 2L
    changed.input shouldBe QueuedInput.query("changed")
    changed.nextFireAt shouldBe Some(next)
    changed.createdAt shouldBe first.createdAt
    if exactExpiry then changed.updatedAt shouldBe Some(start.plusSeconds(60))
    else changed.updatedAt.value.isBefore(first.updatedAt.value) shouldBe false
    c.read(first) shouldBe changed
    // a write from the revision before is refused, naming the stored one, and changes nothing
    c.store.update(first.withInput(QueuedInput.query("stale")), next).refused shouldBe
      ScheduleError.Conflict(first.id, 2L)
    c.read(first) shouldBe changed
    val third = c.store.update(changed.withPaused(true), next).value
    third.revision shouldBe 3L
    third.paused shouldBe true
    c.store.update(c.schedule(), next).refused shouldBe a[ScheduleError.NotFound]
  }

  it should "refuse an update from a read a claim has since moved past, never rewinding the next fire time" in {
    val c    = Case()
    val read = c.created(in = Duration.Zero)
    val at   = read.nextFireAt.value
    c.claim(read).value
    // a caller that changes only the input, keeping the next fire time it read, must not put the schedule back on a
    // fire time already claimed: no claim of it could succeed while its firing is held, and once the firing is
    // reclaimed it would run a second time
    val refused = c.store.update(read.withInput(QueuedInput.query("changed")), at).refused
    refused shouldBe ScheduleError.Conflict(read.id, c.read(read).revision)
    c.read(read).nextFireAt shouldBe Some(at.plusSeconds(60))
    c.read(read).input shouldBe read.input
    // read again, the update goes through
    val changed = c.store.update(c.read(read).withInput(QueuedInput.query("changed")), at.plusSeconds(60)).value
    changed.input shouldBe QueuedInput.query("changed")
    c.claim(changed).value.fireAt shouldBe at.plusSeconds(60)
  }

  it should "delete a schedule, keeping its firings, and refuse a delete of one that is not there" in {
    val c      = Case()
    val s      = c.created(in = Duration.Zero)
    val firing = c.claim(s).value
    c.store.delete(c.tenant, s.id).value
    c.store.schedule(c.tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
    c.store.delete(c.tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
    c.firingsOf(s) shouldBe Vector(firing)
    c.mine(c.store.due(30.seconds, wide).value.schedules)(_.tenantId).map(_.id) should not contain s.id
    // the firing it made can still be settled
    c.store.settle(firing, FiringOutcome.SkippedBusy).value.outcome shouldBe Some(FiringOutcome.SkippedBusy)
  }

  // ---- tenants and listing ----

  it should "answer every management call for the caller's tenant only, no tenant apart from every tenant" in {
    val c     = Case()
    val s     = c.created(in = Duration.Zero)
    val other = Some(TenantId(s"t-${unique()}"))
    c.claim(s).value
    val ours = c.read(s)
    for tenant <- Vector(other, None) do
      c.store.schedule(tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
      c.store.update(c.read(s).withTenantId(tenant), c.now).refused shouldBe ScheduleError.NotFound(s.id)
      c.store.delete(tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
      c.store.schedules(tenant, None, None, wide).value.map(_.id) should not contain s.id
      c.store.firings(tenant, s.id, wide).value shouldBe empty
    // the same id in another tenant is another schedule
    val theirs = c.created(c.schedule(id = s.id, tenant = other, input = QueuedInput.query("theirs")))
    c.store.schedule(other, s.id).value shouldBe theirs
    c.read(s) shouldBe ours
  }

  it should "list a tenant's schedules by id, after an id, and by the thread they are bound to" in {
    val c      = Case()
    val prefix = s"s-${unique()}"
    val thread = c.newThread()
    def make(suffix: String, target: ScheduleTarget = ScheduleTarget.FreshThread(None)): Schedule =
      c.created(c.schedule(id = ScheduleId.of(s"$prefix$suffix").value, target = target))
    // created out of order; ids differing in case and punctuation, ordered by their bytes (ASCII: - . 0 B _ a),
    // which is neither case-insensitive nor punctuation-blind as a locale's collation would be
    val lower   = make("a")
    val upper   = make("B", ScheduleTarget.Thread(thread))
    val under   = make("_c")
    val dot     = make(".d")
    val digit   = make("0e")
    val hyphen  = make("-f")
    val inOrder = Vector(hyphen, dot, digit, upper, under, lower)
    c.store.schedules(c.tenant, None, None, wide).value shouldBe inOrder
    c.store.schedules(c.tenant, None, None, 2).value shouldBe Vector(hyphen, dot)
    c.store.schedules(c.tenant, None, Some(dot.id), wide).value shouldBe Vector(digit, upper, under, lower)
    c.store.schedules(c.tenant, None, Some(upper.id), 2).value shouldBe Vector(under, lower)
    c.store.schedules(c.tenant, Some(thread), None, wide).value shouldBe Vector(upper)
    c.store.schedules(c.tenant, Some(c.newThread()), None, wide).value shouldBe empty
  }

  // ---- due ----

  it should "answer what is due by the store's clock, whatever the caller's clock says" in {
    val c = Case()
    // a caller whose host clock runs an hour fast computes "now" an hour ahead; one an hour slow, an hour behind
    val fastHost = ManualClock(c.now.plusSeconds(3600))
    val slowHost = ManualClock(c.now.minusSeconds(3600))
    val ahead    = c.store.create(c.schedule(), fastHost.instant(), 100).value
    val behind   = c.store.create(c.schedule(), slowHost.instant(), 100).value
    val asked    = c.now
    val due      = c.store.due(30.seconds, wide).value
    due.now.isBefore(asked) shouldBe false
    if exactExpiry then due.now shouldBe start
    c.mine(due.schedules)(_.tenantId).map(_.id) shouldBe Vector(behind.id)
    c.advance(1.hour)
    c.mine(c.store.due(30.seconds, wide).value.schedules)(_.tenantId).map(_.id) shouldBe Vector(behind.id, ahead.id)
  }

  it should "list due schedules oldest first, at most limit, and never a paused one" in {
    val c      = Case()
    val later  = c.created(in = 2.minutes)
    val sooner = c.created(in = 1.minute)
    val paused = c.created(in = 1.minute)
    c.store.update(paused.withPaused(true), paused.nextFireAt.value).value
    c.mine(c.store.due(30.seconds, wide).value.schedules)(_.tenantId) shouldBe empty
    c.advance(2.minutes)
    val due = c.mine(c.store.due(30.seconds, wide).value.schedules)(_.tenantId)
    due.map(_.id) shouldBe Vector(sooner.id, later.id)
    due.head shouldBe c.read(sooner)
    // two due schedules and, once both are claimed and left, two unsettled firings: limit bounds each list
    c.store.due(30.seconds, 1).value.schedules.size shouldBe 1
    c.claim(c.read(sooner)).value
    c.claim(c.read(later)).value
    c.advance(31.seconds)
    c.mine(c.store.due(30.seconds, wide).value.unsettled)(_.tenantId).size shouldBe 2
    c.store.due(30.seconds, 1).value.unsettled.size shouldBe 1
  }

  // ---- claim ----

  it should "claim a fire time, recording the firing and moving the schedule to its next fire time and revision" in {
    val c      = Case()
    val s      = c.created(in = Duration.Zero)
    val thread = c.newThread()
    val at     = s.nextFireAt.value
    val firing = c.store.claim(s, at, at.plusSeconds(60), thread, 3).value.value
    firing.scheduleId shouldBe s.id
    firing.tenantId shouldBe c.tenant
    firing.agentId shouldBe c.agent
    firing.fireAt shouldBe at
    firing.threadId shouldBe thread
    firing.missed shouldBe 3
    firing.outcome shouldBe None
    firing.settledAt shouldBe None
    if exactExpiry then firing.claimedAt shouldBe start
    val moved = c.read(s)
    moved.nextFireAt shouldBe Some(at.plusSeconds(60))
    moved.revision shouldBe s.revision + 1
    moved.updatedAt shouldBe s.updatedAt
    c.firingsOf(s) shouldBe Vector(firing)
    // the schedule as it was read is no longer at that fire time
    c.store.claim(s, at, at.plusSeconds(60), c.newThread(), 0).value shouldBe None
    // read again, its old fire time is still taken: the firing's key guards it too
    c.store.claim(moved, at, at.plusSeconds(120), c.newThread(), 0).value shouldBe None
    c.claim(moved).value.fireAt shouldBe at.plusSeconds(60)
    c.reopened()
    c.firingsOf(s).map(_.fireAt) shouldBe Vector(at.plusSeconds(60), at)
  }

  it should "give a fresh thread with a keepFor its deletion deadline, and no other firing one" in {
    val c     = Case()
    val fresh = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(2.hours))), in = Duration.Zero)
    val kept  = c.created(c.schedule(target = ScheduleTarget.FreshThread(None)), in = Duration.Zero)
    val bound = c.created(c.schedule(target = ScheduleTarget.Thread(c.newThread())), in = Duration.Zero)
    val f     = c.claim(fresh).value
    f.deleteThreadAt shouldBe Some(f.claimedAt.plusSeconds(7200))
    c.claim(kept).value.deleteThreadAt shouldBe None
    c.claim(bound).value.deleteThreadAt shouldBe None
  }

  it should "let exactly one of many claims of a fire time raced from as many stores win" in {
    val c       = Case()
    val s       = c.created(in = Duration.Zero)
    val threads = Vector.fill(8)(c.newThread())
    val answers = withSiblings(c, threads.size) { stores =>
      val at = s.nextFireAt.value
      raced(stores)((store, i) => store.schedules.claim(s, at, at.plusSeconds(60), threads(i), 0))
    }
    val won = answers.map(_.value).flatten
    won.size shouldBe 1
    c.firingsOf(s) shouldBe won
    c.read(s).nextFireAt shouldBe Some(s.nextFireAt.value.plusSeconds(60))
  }

  it should "not claim a schedule that is paused, or was edited or deleted since it was read" in {
    val c = Case()
    // paused, read after the pause
    val p      = c.created(in = Duration.Zero)
    val paused = c.store.update(p.withPaused(true), p.nextFireAt.value).value
    c.claim(paused) shouldBe None
    c.claim(p) shouldBe None
    val resumed = c.store.update(paused.withPaused(false), p.nextFireAt.value).value
    c.claim(resumed) shouldBe defined
    // edited after the read, its next fire time unchanged: the read is stale
    val e = c.created(in = Duration.Zero)
    c.store.update(e.withInput(QueuedInput.query("edited")), e.nextFireAt.value).value
    c.claim(e) shouldBe None
    c.claim(c.read(e)) shouldBe defined
    // deleted after the read
    val d = c.created(in = Duration.Zero)
    c.store.delete(c.tenant, d.id).value
    c.claim(d) shouldBe None
    c.firingsOf(d) shouldBe empty
  }

  // ---- settle ----

  it should "settle a firing once: the first outcome is kept and answered to every later settle" in {
    val c      = Case()
    val s      = c.created(in = Duration.Zero)
    val firing = c.claim(s).value
    c.advance(5.seconds)
    val entry   = EntryId.of(42L).value
    val settled = c.store.settle(firing, FiringOutcome.Submitted(entry)).value
    settled.outcome shouldBe Some(FiringOutcome.Submitted(entry))
    settled.settledAt shouldBe defined
    if exactExpiry then settled.settledAt shouldBe Some(start.plusSeconds(5))
    c.advance(5.seconds)
    c.store.settle(firing, FiringOutcome.Refused("too late")).value shouldBe settled
    c.store.settle(settled, FiringOutcome.Abandoned).value shouldBe settled
    c.reopened()
    c.firingsOf(s) shouldBe Vector(settled)
  }

  it should "keep exactly one outcome of many settles raced from as many stores" in {
    val c      = Case()
    val s      = c.created(in = Duration.Zero)
    val firing = c.claim(s).value
    val answers = withSiblings(c, 8) { stores =>
      raced(stores)((store, i) => store.schedules.settle(firing, FiringOutcome.Submitted(EntryId.of(i + 1L).value)))
    }
    val outcomes = answers.map(_.value.outcome).distinct
    outcomes.size shouldBe 1
    c.firingsOf(s).map(_.outcome) shouldBe outcomes
  }

  it should "list a firing's records newest fire time first, at most limit" in {
    val c  = Case()
    val s  = c.created(in = Duration.Zero)
    val f1 = c.claim(s).value
    val f2 = c.claim(c.read(s)).value
    val f3 = c.claim(c.read(s)).value
    c.firingsOf(s) shouldBe Vector(f3, f2, f1)
    c.store.firings(c.tenant, s.id, 2).value shouldBe Vector(f3, f2)
    c.store.firings(c.tenant, c.newId(), wide).value shouldBe empty
  }

  // ---- re-drive ----

  it should "list an unsettled firing once redriveAfter has passed by the store's clock, and never a settled one" in {
    val c       = Case()
    val s       = c.created(in = Duration.Zero)
    val left    = c.claim(s).value
    val settled = c.claim(c.read(s)).value
    val redrive = 30.seconds
    def stale() = c.mine(c.store.due(redrive, wide).value.unsettled)(_.tenantId)
    c.store.settle(settled, FiringOutcome.SkippedMissed).value
    stale() shouldBe empty
    c.advance(redrive - 1.second)
    stale() shouldBe empty
    // "more than redriveAfter ago": exactly redriveAfter is not yet stale
    c.advance(1.second)
    if exactExpiry then stale() shouldBe empty
    c.advance(1.second)
    stale() shouldBe Vector(left)
    c.store.settle(left, FiringOutcome.Submitted(EntryId.of(7L).value)).value
    stale() shouldBe empty
  }

  // ---- fresh threads and reclaim ----

  it should "list a settled fresh-thread firing for deletion at its deadline, until its thread is deleted" in {
    val c        = Case()
    val s        = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(1.hour))), in = Duration.Zero)
    val firing   = c.claim(s).value
    val unsettle = c.claim(c.read(s)).value
    def listed() = c.mine(c.store.threadsToDelete(wide).value)(_.tenantId)
    val settled  = c.store.settle(firing, FiringOutcome.Submitted(EntryId.of(3L).value)).value
    c.advance(59.minutes)
    listed() shouldBe empty
    c.advance(2.minutes)
    // the unsettled one's entry may not exist yet: only settled firings are listed
    listed() shouldBe Vector(settled)
    c.store.threadDeleted(settled).value
    listed() shouldBe empty
    c.firingsOf(s).map(f => f.fireAt -> f.deleteThreadAt) shouldBe
      Vector(unsettle.fireAt -> unsettle.deleteThreadAt, firing.fireAt -> None)
  }

  it should "reclaim settled firings past their lifetime, never an unsettled one or one with a thread to delete" in {
    val c        = Case()
    val lifetime = 7.days
    val bound    = c.created(c.schedule(target = ScheduleTarget.Thread(c.newThread())), in = Duration.Zero)
    val fresh    = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(1.hour))), in = Duration.Zero)
    val open     = c.created(c.schedule(target = ScheduleTarget.Thread(c.newThread())), in = Duration.Zero)
    val done     = c.claim(bound).value
    val keep     = c.claim(fresh).value
    val left     = c.claim(open).value
    c.store.settle(done, FiringOutcome.SkippedBusy).value
    val kept = c.store.settle(keep, FiringOutcome.Submitted(EntryId.of(9L).value)).value
    c.advance(lifetime - 1.second)
    c.store.reclaim(lifetime, wide).value
    c.firingsOf(bound) should have size 1
    // settled `lifetime` or more ago: exactly `lifetime` is old enough
    c.advance(1.second)
    c.store.reclaim(lifetime, 0).value shouldBe 0
    c.firingsOf(bound) should have size 1
    if !exactExpiry then c.advance(1.minute)
    c.store.reclaim(lifetime, wide).value should be >= 1
    c.firingsOf(bound) shouldBe empty
    c.firingsOf(fresh) shouldBe Vector(kept)
    c.firingsOf(open) shouldBe Vector(left)
    c.store.threadDeleted(kept).value
    c.store.reclaim(lifetime, wide).value should be >= 1
    c.firingsOf(fresh) shouldBe empty
    c.advance(30.days)
    c.store.reclaim(lifetime, wide).value
    c.firingsOf(open) shouldBe Vector(left)
  }

  it should "answer NotFound for a settle of a firing the store no longer holds" in {
    val c      = Case()
    val s      = c.created(c.schedule(target = ScheduleTarget.Thread(c.newThread())), in = Duration.Zero)
    val firing = c.claim(s).value
    c.store.settle(firing, FiringOutcome.SkippedBusy).value
    c.advance(8.days)
    c.store.reclaim(7.days, wide).value should be >= 1
    c.store.settle(firing, FiringOutcome.Abandoned).refused shouldBe ScheduleError.NotFound(s.id)
  }

object ScheduleStoreContract:

  /** A schedule store, and what to close when a case is done with it, if anything. */
  final case class Stores(schedules: ScheduleStore, resource: Option[AutoCloseable] = None)
