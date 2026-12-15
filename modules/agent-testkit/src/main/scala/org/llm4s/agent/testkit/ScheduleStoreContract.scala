package org.llm4s.agent.testkit

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, ZoneId }
import java.util.concurrent.{ CountDownLatch, CyclicBarrier, Executors, TimeUnit }
import scala.annotation.unused
import scala.concurrent.duration.*
import scala.util.Try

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
 * reopen, its webhook name with it; a `keepFor` or `lateAfter` that is not whole microseconds refused, and a next
 * fire time that is not a whole microsecond or is outside 1677-09-21T00:12:43.145225Z to 2262-04-11T23:47:16.854775Z, the times a store keeps,
 * refused; a second create of an id refused `Exists`, before `TooMany`; `TooMany` counted atomically, of creates
 * raced from as many stores over the storage; an update only from the revision it read, keeping the stored next fire
 * time unless it names one, so that an edit read before a claim goes through and never rewinds it; tenant scoping,
 * `None` apart from every tenant; listing by id in byte order, after an id, by thread; `due` by the store's clock
 * whatever the caller's clock says, both lists in a total order; a claim won by exactly one of the claims raced at
 * once from as many stores, answering the schedule with its current input, none for a paused, deleted, rescheduled,
 * retargeted or already claimed schedule, a reschedule onto a claimed fire time refused, inputs copied, never
 * shared, and a refusal of a fire time other than the one read; the first settle winning, raced too; unsettled
 * firings listed once `redriveAfter` has passed; fresh threads listed for deletion at their deadline, never for a
 * firing that made none, and at the latest time a store keeps when its `keepFor` reaches past it; and reclaim never
 * removing an unsettled firing or one whose thread is still to be deleted.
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

  /**
   * The most pages of `limit` rows one `due` call reads in this store, if it bounds its read (the SQL stores, #3725); a
   * store that reads past every unreadable due row, as the SPI asks of one that can, answers `None`.
   */
  protected def dueReadBound: Option[Int] = None

  /**
   * Makes the stored row of `schedule` one the store cannot read back - in SQL, an unknown zone id or an input that is
   * not JSON written straight into its row - so the case on [[ScheduleStore.due]]'s `unreadable` can run. The default
   * cancels that case: a store that cannot hold such a row has nothing to report there.
   */
  protected def corruptSchedule(@unused stores: Stores, @unused schedule: Schedule): Unit =
    cancel("this store cannot hold a schedule row it cannot read")

  /** Whether the store's times are exactly the injected clock's; `false` for a store's own clock. */
  protected def exactExpiry: Boolean = true

  /** How long a case waits for a background step before it fails rather than hangs. */
  protected def contractWait: FiniteDuration = 10.seconds

  private val start       = Instant.parse("2026-11-22T12:00:00Z")
  private val everyMinute = CronExpression.parse("* * * * *").toOption.get

  /**
   * The latest time a schedule store keeps: the last whole microsecond that epoch nanoseconds in a `Long` hold. A next
   * fire time after it is refused, and a fresh thread's deletion deadline past it is kept as it.
   */
  private val LatestTime = Instant.parse("2262-04-11T23:47:16.854775Z")

  /** The earliest time a schedule store keeps: the first whole microsecond epoch nanoseconds in a `Long` hold. */
  private val EarliestTime = Instant.parse("1677-09-21T00:12:43.145225Z")
  private val wide         = 10000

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
    def claimed(s: Schedule, thread: ThreadId = newThread(), missed: Int = 0): Option[ClaimedFiring] =
      val at = s.nextFireAt.value
      store.claim(s, at, at.plusSeconds(60), thread, missed).value

    /** The firing of [[claimed]]. */
    def claim(s: Schedule, thread: ThreadId = newThread(), missed: Int = 0): Option[Firing] =
      claimed(s, thread, missed).map(_.firing)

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

  it should "keep a schedule's webhook name, or its absence, through a create, an update, a claim and a reopen" in {
    val c       = Case()
    val orders  = WebhookName.of("orders:v1").value
    val billing = WebhookName.of("billing").value
    val hooked  = c.created(c.schedule().withWebhook(orders), in = Duration.Zero)
    val plain   = c.created()
    hooked.webhook shouldBe Some(orders)
    plain.webhook shouldBe None
    c.read(hooked).webhook shouldBe Some(orders)
    c.claimed(hooked).value.schedule.webhook shouldBe Some(orders)
    val renamed = c.store.update(c.read(hooked).withWebhook(billing), None).value
    renamed.webhook shouldBe Some(billing)
    c.reopened()
    c.read(hooked).webhook shouldBe Some(billing)
    c.read(plain).webhook shouldBe None
    val cleared = c.store.update(c.read(hooked).withWebhook(None), None).value
    cleared.webhook shouldBe None
    c.read(hooked).webhook shouldBe None
  }

  it should "refuse a keepFor or lateAfter not in whole microseconds, in a create or an update, storing nothing" in {
    val c    = Case()
    val sub  = c.schedule(target = ScheduleTarget.FreshThread(Some(1.second + 1.nano)))
    val late = c.schedule().withMissed(MissedFirings.Skip(500.nanos))
    c.store.create(sub, c.now.plusSeconds(60), 100).refused shouldBe a[ValidationError]
    c.store.create(late, c.now.plusSeconds(60), 100).refused shouldBe a[ValidationError]
    c.store.schedule(c.tenant, sub.id).refused shouldBe ScheduleError.NotFound(sub.id)
    c.store.schedule(c.tenant, late.id).refused shouldBe ScheduleError.NotFound(late.id)
    val stored = c.created()
    c.store.update(stored.withTarget(ScheduleTarget.FreshThread(Some(999.nanos))), None).refused shouldBe
      a[ValidationError]
    c.store.update(stored.withMissed(MissedFirings.Skip(1.minute + 1.nano)), None).refused shouldBe a[ValidationError]
    c.read(stored) shouldBe stored
    // whole microseconds are kept exactly
    val exact = c.created(
      c.schedule(target = ScheduleTarget.FreshThread(Some(1.second + 1.micro))).withMissed(MissedFirings.Skip(7.micros))
    )
    c.read(exact).target shouldBe ScheduleTarget.FreshThread(Some(1.second + 1.micro))
    c.read(exact).missed shouldBe MissedFirings.Skip(7.micros)
  }

  it should "refuse a next fire time after the latest time a store keeps, in a create, an update or a claim" in {
    val c    = Case()
    val past = LatestTime.plusNanos(1000)
    val s    = c.schedule()
    c.store.create(s, past, 100).refused shouldBe a[ValidationError]
    c.store.schedule(c.tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
    val stored = c.created(in = Duration.Zero)
    c.store.update(stored, Some(past)).refused shouldBe a[ValidationError]
    c.read(stored) shouldBe stored
    val at = stored.nextFireAt.value
    c.store.claim(stored, at, past, c.newThread(), 0).refused shouldBe a[ValidationError]
    c.read(stored) shouldBe stored
    c.firingsOf(stored) shouldBe empty
    // the latest time itself is kept
    c.store.update(stored, Some(LatestTime)).value.nextFireAt shouldBe Some(LatestTime)
  }

  it should "refuse a next fire time before the earliest a store keeps or not a whole microsecond, in each call" in {
    val c = Case()
    // a store keeps whole microseconds from the earliest time epoch nanoseconds in a `Long` hold
    val tooEarly = EarliestTime.minusNanos(1000)
    val inMicros = Instant.parse("2030-01-01T00:00:00Z")
    val subMicro = inMicros.plusNanos(501)
    val s        = c.schedule()
    Vector(tooEarly, subMicro).foreach { bad =>
      withClue(bad)(c.store.create(s, bad, 100).refused shouldBe a[ValidationError])
    }
    c.store.schedule(c.tenant, s.id).refused shouldBe ScheduleError.NotFound(s.id)
    val stored = c.created(in = Duration.Zero)
    val at     = stored.nextFireAt.value
    Vector(tooEarly, subMicro).foreach { bad =>
      withClue(bad) {
        c.store.update(stored, Some(bad)).refused shouldBe a[ValidationError]
        c.store.claim(stored, at, bad, c.newThread(), 0).refused shouldBe a[ValidationError]
      }
    }
    c.read(stored) shouldBe stored
    c.firingsOf(stored) shouldBe empty
    // the earliest time and whole microseconds are kept exactly. The schedule at the earliest time is deleted again: due
    // since 1677, it would be the oldest due row of a store the cases share, ahead of every later case's due rows
    val earliest = c.store.create(c.schedule(), EarliestTime, 100).value
    earliest.nextFireAt shouldBe Some(EarliestTime)
    c.store.delete(c.tenant, earliest.id).isRight shouldBe true
    val exact = inMicros.plusNanos(1000)
    c.store.update(stored, Some(exact)).value.nextFireAt shouldBe Some(exact)
    c.read(stored).nextFireAt shouldBe Some(exact)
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
    val changed = c.store.update(first.withInput(QueuedInput.query("changed")), Some(next)).value
    changed.revision shouldBe 2L
    changed.input shouldBe QueuedInput.query("changed")
    changed.nextFireAt shouldBe Some(next)
    changed.createdAt shouldBe first.createdAt
    if exactExpiry then changed.updatedAt shouldBe Some(start.plusSeconds(60))
    else changed.updatedAt.value.isBefore(first.updatedAt.value) shouldBe false
    c.read(first) shouldBe changed
    // a write from the revision before is refused, naming the stored one, and changes nothing
    c.store.update(first.withInput(QueuedInput.query("stale")), None).refused shouldBe
      ScheduleError.Conflict(first.id, 2L)
    c.read(first) shouldBe changed
    // no next fire time named: the stored one is kept, whatever the schedule passed says
    val third = c.store.update(changed.withPaused(true), None).value
    third.revision shouldBe 3L
    third.paused shouldBe true
    third.nextFireAt shouldBe Some(next)
    c.store.update(c.schedule(), Some(next)).refused shouldBe a[ScheduleError.NotFound]
  }

  it should "let an edit read before a claim go through, keeping the next fire time the claim moved on to" in {
    val c    = Case()
    val read = c.created(in = Duration.Zero)
    val at   = read.nextFireAt.value
    val won  = c.claimed(read).value
    // a claim leaves the revision and updatedAt as they were: the scheduler never makes a person's edit conflict
    won.schedule.revision shouldBe read.revision
    won.schedule.updatedAt shouldBe read.updatedAt
    // an edit of the input from the read made before the claim names no next fire time: it keeps the claimed-past one,
    // never putting the schedule back on a fire time already claimed
    val changed = c.store.update(read.withInput(QueuedInput.query("changed")), None).value
    changed.revision shouldBe read.revision + 1
    changed.input shouldBe QueuedInput.query("changed")
    changed.nextFireAt shouldBe Some(at.plusSeconds(60))
    c.read(read) shouldBe changed
    // a second edit from the same read is another person's: it conflicts
    c.store.update(read.withInput(QueuedInput.query("other")), None).refused shouldBe
      ScheduleError.Conflict(read.id, changed.revision)
    c.claim(changed).value.fireAt shouldBe at.plusSeconds(60)
  }

  it should "move the next fire time to the one an update names, as an edit of the cron expression or zone does" in {
    val c       = Case()
    val read    = c.created(in = Duration.Zero)
    val at      = read.nextFireAt.value
    val resched = at.plusSeconds(3600)
    val updated = c.store.update(read.withZone(ZoneId.of("Europe/London")), Some(resched)).value
    updated.nextFireAt shouldBe Some(resched)
    // the read's fire time is no longer the next: a claim of it from the read finds nothing
    c.claim(read) shouldBe None
    c.claim(updated).value.fireAt shouldBe resched
  }

  it should "refuse a reschedule onto a fire time a claim has taken since the read, as a Conflict" in {
    val c    = Case()
    val read = c.created(in = Duration.Zero)
    val at   = read.nextFireAt.value
    // a cron or zone edit computes its next fire time `at` from the read; a claim of `at` commits first
    c.claim(read).value
    c.store.update(read.withZone(ZoneId.of("Europe/London")), Some(at)).refused shouldBe
      ScheduleError.Conflict(read.id, read.revision)
    c.store.update(read.withZone(ZoneId.of("Europe/London")), Some(at.minusSeconds(60))).refused shouldBe
      a[ScheduleError.Conflict]
    c.read(read).nextFireAt shouldBe Some(at.plusSeconds(60))
    c.read(read).zone shouldBe read.zone
    // recomputed past the claimed fire time, it goes through and the schedule fires there
    val moved = c.store.update(read.withZone(ZoneId.of("Europe/London")), Some(at.plusSeconds(120))).value
    moved.nextFireAt shouldBe Some(at.plusSeconds(120))
    c.claim(moved).value.fireAt shouldBe at.plusSeconds(120)
  }

  it should "keep its own copy of a schedule's input, whatever a caller does to one it passed or was answered" in {
    val c       = Case()
    val payload = ujson.Obj("n" -> 1)
    val created = c.created(c.schedule(input = QueuedInput.Start(payload)))
    val want    = QueuedInput.Start(ujson.Obj("n" -> 1))
    payload("n") = 2
    c.read(created).input shouldBe want
    // mutating what any read answered changes nothing stored either
    def mutate(s: Schedule): Unit = s.input match
      case QueuedInput.Start(value) => value("n") = 3
      case other                    => fail(s"expected a start input, got $other")
    mutate(created)
    mutate(c.read(created))
    c.read(created).input shouldBe want
    val updated = c.store.update(c.read(created).withPaused(false), None).value
    mutate(updated)
    c.read(created).input shouldBe want
  }

  it should "refuse an update read from a schedule since deleted and created again under the same id" in {
    val c      = Case()
    val read   = c.created()
    val other  = AgentId.of(s"a-${unique()}").value
    val hourly = CronExpression.parse("0 * * * *").value
    val thread = c.newThread()
    c.store.delete(c.tenant, read.id).value
    val again = c.created(
      Schedule(
        read.id,
        other,
        hourly,
        QueuedInput.query("new"),
        target = ScheduleTarget.Thread(thread),
        tenantId = c.tenant
      )
    )
    again.revision should be > read.revision
    c.store.update(read.withInput(QueuedInput.query("stale")), None).refused shouldBe
      ScheduleError.Conflict(read.id, again.revision)
    c.read(read) shouldBe again
    // read again, the new one updates as any other
    c.store.update(again.withInput(QueuedInput.query("edited")), None).value.revision shouldBe again.revision + 1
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
      c.store.update(c.read(s).withTenantId(tenant), Some(c.now)).refused shouldBe ScheduleError.NotFound(s.id)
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
    c.store.update(paused.withPaused(true), None).value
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

  it should "answer a due row it cannot read in unreadable, not in schedules nor against limit, and still answer" in {
    val c = Case()
    // the oldest due row of the whole store, so a limit that counted it would answer no readable schedule
    val broken   = c.created(in = -3650.days)
    val readable = Vector(c.created(in = 1.minute), c.created(in = 2.minutes))
    corruptSchedule(c.stores, broken)
    c.advance(3.minutes)
    val due = c.store.due(30.seconds, wide).value
    c.mine(due.schedules)(_.tenantId).map(_.id) shouldBe readable.map(_.id)
    val unreadable = c.mine(due.unreadable)(_.tenantId)
    unreadable.map(_.id) shouldBe Vector(broken.id)
    unreadable.head.problem should not be empty
    // the unreadable row is the oldest due one, and still a readable schedule comes back within a limit of 1
    val one = c.store.due(30.seconds, 1).value
    one.schedules.size shouldBe 1
    one.unreadable.map(_.id) should contain(broken.id)
  }

  it should "report the unreadable rows, and read past them or hold back what is behind them as the store bounds its read" in {
    val c     = Case()
    val limit = 2
    val pages = dueReadBound.getOrElse(10)
    // Far older than any other case's rows (the Postgres suite shares one schema), so these and `ok` come first in the
    // due order: more unreadable rows than a bounded store reads, then one readable schedule behind them.
    val broken = Vector.tabulate(pages * limit + 5)(i => c.created(in = -7300.days + i.millis))
    val ok     = c.created(in = -7299.days)
    val all    = ok +: broken
    val outcome = Try {
      broken.foreach(corruptSchedule(c.stores, _))
      c.advance(1.minute)
      def readable(): Vector[ScheduleId] =
        c.mine(c.store.due(30.seconds, limit).value.schedules)(_.tenantId).map(_.id)

      val due = c.store.due(30.seconds, limit).value
      due.unreadable.size shouldBe limit // however many are unreadable, a call reports `limit` of them
      due.unreadable.foreach(_.problem should not be empty)
      dueReadBound match {
        case None =>
          // a store that reads past every unreadable row: they never keep a readable schedule from firing
          readable() shouldBe Vector(ok.id)
        case Some(bound) =>
          // the bound ends the read inside the unreadable rows: `ok` is held back, on this call and on every later one
          readable() shouldBe empty
          readable() shouldBe empty
          // and fires again once fewer unreadable rows than a call reads are ahead of it
          val excess = broken.size - (bound * limit - 1)
          broken.take(excess).foreach(s => c.store.delete(s.tenantId, s.id).value)
          readable() shouldBe Vector(ok.id)
      }
    }
    // the Postgres suite shares one schema: leave none of these rows behind for a later case's `due`, pass or fail
    all.foreach(s => c.store.delete(s.tenantId, s.id))
    outcome.get
  }

  it should "list unsettled firings claimed at one time by tenant, schedule id and fire time" in {
    val c      = Case()
    val prefix = s"s-${unique()}"
    def make(suffix: String): Schedule =
      c.created(c.schedule(id = ScheduleId.of(s"$prefix$suffix").value), in = Duration.Zero)
    val b = make("b")
    val a = make("a")
    // claimed in the order b, a, then a's next fire time: all at one instant of an injected clock
    val fb  = c.claim(b).value
    val fa1 = c.claim(a).value
    val fa2 = c.claim(c.read(a)).value
    c.advance(31.seconds)
    val unsettled = c.mine(c.store.due(30.seconds, wide).value.unsettled)(_.tenantId)
    if exactExpiry then unsettled shouldBe Vector(fa1, fa2, fb)
    else unsettled.toSet shouldBe Set(fa1, fa2, fb)
  }

  // ---- claim ----

  it should "claim a fire time, recording the firing and moving the schedule to its next fire time, never its revision" in {
    val c      = Case()
    val s      = c.created(in = Duration.Zero)
    val thread = c.newThread()
    val at     = s.nextFireAt.value
    val won    = c.store.claim(s, at, at.plusSeconds(60), thread, 3).value.value
    val firing = won.firing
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
    won.schedule shouldBe moved
    moved.nextFireAt shouldBe Some(at.plusSeconds(60))
    moved.revision shouldBe s.revision
    moved.updatedAt shouldBe s.updatedAt
    c.firingsOf(s) shouldBe Vector(firing)
    // the schedule as it was read is no longer at that fire time
    c.store.claim(s, at, at.plusSeconds(60), c.newThread(), 0).value shouldBe None
    // read again, its old fire time is no longer the next one: a claim of it is refused
    c.store.claim(moved, at, at.plusSeconds(120), c.newThread(), 0).refused shouldBe a[ValidationError]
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

  it should "give a fresh thread kept past the latest time a store keeps that latest time as its deletion deadline" in {
    val c       = Case()
    val longest = (290 * 365).days
    val s       = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(longest))), in = Duration.Zero)
    c.read(s).target shouldBe ScheduleTarget.FreshThread(Some(longest))
    val f = c.claim(s).value
    f.deleteThreadAt shouldBe Some(LatestTime)
    c.firingsOf(s) shouldBe Vector(f)
    c.store.settle(f, FiringOutcome.Abandoned).value.deleteThreadAt shouldBe Some(LatestTime)
    c.reopened()
    c.firingsOf(s).map(_.deleteThreadAt) shouldBe Vector(Some(LatestTime))
  }

  it should "let exactly one of many claims of a fire time raced from as many stores win" in {
    val c       = Case()
    val s       = c.created(in = Duration.Zero)
    val threads = Vector.fill(8)(c.newThread())
    val answers = withSiblings(c, threads.size) { stores =>
      val at = s.nextFireAt.value
      raced(stores)((store, i) => store.schedules.claim(s, at, at.plusSeconds(60), threads(i), 0))
    }
    val won = answers.map(_.value).flatten.map(_.firing)
    won.size shouldBe 1
    c.firingsOf(s) shouldBe won
    c.read(s).nextFireAt shouldBe Some(s.nextFireAt.value.plusSeconds(60))
  }

  it should "not claim a schedule that is paused or was deleted since it was read" in {
    val c = Case()
    // paused, read after the pause
    val p      = c.created(in = Duration.Zero)
    val paused = c.store.update(p.withPaused(true), None).value
    c.claim(paused) shouldBe None
    c.claim(p) shouldBe None
    val resumed = c.store.update(paused.withPaused(false), None).value
    c.claim(resumed) shouldBe defined
    // deleted after the read
    val d = c.created(in = Duration.Zero)
    c.store.delete(c.tenant, d.id).value
    c.claim(d) shouldBe None
    c.firingsOf(d) shouldBe empty
  }

  it should "claim a schedule edited since it was read, answering it with the edit's input" in {
    val c      = Case()
    val e      = c.created(in = Duration.Zero)
    val edited = c.store.update(e.withInput(QueuedInput.query("edited")), None).value
    // the read is at an older revision but the same next fire time: the claim goes through, and the firing runs with
    // the input as it is now, not as it was read
    val won = c.claimed(e).value
    won.schedule.input shouldBe QueuedInput.query("edited")
    won.schedule.revision shouldBe edited.revision
    won.schedule shouldBe c.read(e)
    won.firing.fireAt shouldBe e.nextFireAt.value
  }

  it should "not claim a schedule whose target was edited since it was read, the thread chosen under the old one" in {
    val c     = Case()
    val bound = c.newThread()
    val read  = c.created(c.schedule(target = ScheduleTarget.Thread(bound)), in = Duration.Zero)
    // edited to a fresh thread with a keepFor, its next fire time kept: a claim with the bound thread would give that
    // long-lived thread a deletion deadline
    val edited =
      c.store.update(read.withTarget(ScheduleTarget.FreshThread(Some(1.hour))), None).value
    c.claim(read, thread = bound) shouldBe None
    c.firingsOf(read) shouldBe empty
    val fresh  = c.newThread()
    val firing = c.claim(edited, thread = fresh).value
    firing.threadId shouldBe fresh
    firing.deleteThreadAt shouldBe Some(firing.claimedAt.plusSeconds(3600))
  }

  it should "not claim from a read whose cron expression or zone was edited since, the next fire time kept" in {
    val c    = Case()
    val read = c.created(c.schedule(), in = Duration.Zero)
    val at   = read.nextFireAt.value
    // an edit of the cadence that computes the same imminent fire time: a claim from the read would move the schedule
    // on by the old cadence
    val hourly = CronExpression.parse("0 * * * *").value
    val cron   = c.store.update(read.withCron(hourly), None).value
    c.claim(read) shouldBe None
    c.firingsOf(read) shouldBe empty
    c.read(read).nextFireAt shouldBe Some(at)
    val zoned = c.store.update(cron.withZone(ZoneId.of("Asia/Kolkata")), None).value
    c.claim(cron) shouldBe None
    val won = c.claimed(zoned).value
    won.firing.fireAt shouldBe at
    won.schedule.cron shouldBe hourly
  }

  it should "refuse a claim of a fire time other than the schedule's next one as read, changing nothing" in {
    val c  = Case()
    val s  = c.created(in = Duration.Zero)
    val at = s.nextFireAt.value
    for wrong <- Vector(at.plusSeconds(60), at.minusSeconds(60)) do
      c.store.claim(s, wrong, wrong.plusSeconds(60), c.newThread(), 0).refused shouldBe a[ValidationError]
    c.read(s) shouldBe s
    c.firingsOf(s) shouldBe empty
    c.claim(s).value.fireAt shouldBe at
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

  it should "never list a fresh thread for deletion when its firing was skipped or refused, but list an abandoned one" in {
    val c     = Case()
    val s     = c.created(c.schedule(target = ScheduleTarget.FreshThread(Some(1.hour))), in = Duration.Zero)
    val miss  = c.claim(s).value
    val refus = c.claim(c.read(s)).value
    val aband = c.claim(c.read(s)).value
    // neither a skipped nor a refused firing made a thread; an abandoned one's claimant may have submitted before dying
    c.store.settle(miss, FiringOutcome.SkippedMissed).value.deleteThreadAt shouldBe None
    c.store.settle(refus, FiringOutcome.Refused("no")).value.deleteThreadAt shouldBe None
    val abandoned = c.store.settle(aband, FiringOutcome.Abandoned).value
    abandoned.deleteThreadAt shouldBe aband.deleteThreadAt
    c.advance(2.hours)
    c.mine(c.store.threadsToDelete(wide).value)(_.tenantId) shouldBe Vector(abandoned)
    c.reopened()
    c.firingsOf(s).map(f => f.fireAt -> f.deleteThreadAt) shouldBe
      Vector(aband.fireAt -> aband.deleteThreadAt, refus.fireAt -> None, miss.fireAt -> None)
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
