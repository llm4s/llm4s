package org.llm4s.agent.service

import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.{ Agent, AgentId, CompletionFixture, SpecTools }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.agent.metrics.{ AgentMetrics, RecordingMetrics }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterEach, EitherValues, LoneElement, OptionValues }
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.time.{ Clock, Instant, ZoneId, ZoneOffset }
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * [[RunScheduler]] over the in-memory stores and a clock the test moves (#2446, slice C4 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`). Each tick is driven by hand ([[RunScheduler.tick]]),
 * so every fire time, outage and re-drive is placed exactly.
 */
class RunSchedulerSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement
    with Eventually
    with BeforeAndAfterEach {
  import AgentMetrics.*

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  /** A Monday, 30 seconds past noon, UTC. */
  private val start   = Instant.parse("2026-12-07T12:00:30Z")
  private val agentId = AgentId.of("assistant").value
  private val tenant  = Some(TenantId("acme"))

  private val started = new ConcurrentLinkedQueue[() => Unit]()

  override def afterEach(): Unit = {
    started.asScala.foreach(stop => stop())
    started.clear()
  }

  /** A clock the test moves. */
  final private class MovingClock extends Clock {
    @volatile private var current: Instant     = start
    def instant(): Instant                     = current
    def getZone: ZoneId                        = ZoneOffset.UTC
    override def withZone(zone: ZoneId): Clock = this
    def advance(by: FiniteDuration): Unit      = current = current.plusNanos(by.toNanos)
    def set(to: Instant): Unit                 = current = to
  }

  private def at(text: String): Instant = Instant.parse(s"2026-12-07T${text}Z")

  private def id(value: String): ScheduleId      = ScheduleId.of(value).value
  private def cron(text: String): CronExpression = CronExpression.parse(text).value

  final private class Fixture(
    settings: SchedulerSettings = SchedulerSettings.default,
    queueSettings: RunQueueSettings = RunQueueSettings.default,
    wrapStore: ScheduleStore => ScheduleStore = identity,
    wrapQueue: RunQueue => RunQueue = identity
  ) {
    val clock                               = new MovingClock
    val store                               = InMemoryCheckpointer(clock)
    val schedules: ScheduleStore            = wrapStore(store.scheduleStore)
    val queue: RunQueue                     = wrapQueue(store.runQueue)
    val submitter                           = new RunSubmitter(queue, store, queueSettings)
    val metrics                             = new RecordingMetrics
    val scheduler                           = new RunScheduler(schedules, submitter, settings, metrics)
    def tick(): Unit                        = scheduler.tick().value
    def firings(of: String): Vector[Firing] = scheduler.firings(tenant, id(of)).value

    def schedule(
      name: String,
      expression: String,
      target: ScheduleTarget = ScheduleTarget.FreshThread(Some(7.days)),
      input: QueuedInput = QueuedInput.query("report"),
      busy: BusyThreadPolicy = BusyThreadPolicy.Reject,
      missed: MissedFirings = MissedFirings.FireOnce
    ): Schedule =
      Schedule(id(name), agentId, cron(expression), input, target, tenant, busy = busy, missed = missed)

    def create(s: Schedule): Schedule = scheduler.create(s).value

    /** The open entries on `firing`'s thread. */
    def entriesOn(firing: Firing): Vector[QueueEntry] = queue.openEntries(tenant, firing.threadId).value

    def entryOf(firing: Firing): QueueEntry = firing.outcome.value match {
      case FiringOutcome.Submitted(entryId) => queue.entry(tenant, entryId).value
      case other                            => fail(s"expected the firing submitted, got $other")
    }

    /** A claimant that claims the schedule's next fire time and then dies, as a scheduler's tick would claim it. */
    def claimAndDie(name: String): Firing = {
      val s     = scheduler.schedule(tenant, id(name)).value
      val fire  = s.nextFireAt.value
      val next  = s.cron.next(fire, s.zone)
      val on    = ThreadId(s"dead-claimant-${name}")
      val taken = schedules.claim(s, fire, next, on, 0).value.value
      taken.firing
    }

    /** What the dead claimant would have submitted for `firing` before it died. */
    def submitAsClaimant(firing: Firing, input: QueuedInput = QueuedInput.query("report")): EntryId =
      store.runQueue
        .submit(
          Submission(
            firing.threadId,
            firing.agentId,
            input,
            firing.tenantId,
            BusyThreadPolicy.Reject,
            Some(RunScheduler.submissionKey(firing))
          )
        )
        .value
        .entryId
  }

  // ---- firing on time ----

  "RunScheduler" should "fire a schedule at its fire time, once, with its input, as its tenant, under its key" in {
    val f       = Fixture()
    val created = f.create(f.schedule("report", "*/5 * * * *"))
    created.nextFireAt.value shouldBe at("12:05:00")
    f.clock.set(at("12:04:59"))
    f.tick()
    f.firings("report") shouldBe empty
    f.clock.set(at("12:05:00"))
    f.tick()
    f.tick()
    val firings = f.firings("report")
    firings should have size 1
    val firing = firings.head
    firing.fireAt shouldBe at("12:05:00")
    firing.missed shouldBe 0
    val entry = f.entryOf(firing)
    entry.input shouldBe QueuedInput.query("report")
    entry.tenantId shouldBe tenant
    entry.agentId shouldBe agentId
    entry.threadId shouldBe firing.threadId
    entry.trace shouldBe None
    entry.submissionKey.value.value shouldBe s"llm4s:schedule:report:${at("12:05:00").getEpochSecond}"
    f.scheduler.schedule(tenant, id("report")).value.nextFireAt.value shouldBe at("12:10:00")
    f.metrics.count(ScheduleFirings, "assistant", "submitted") shouldBe 1.0
    f.metrics.durations(ScheduleLateness, "assistant") shouldBe Vector(Duration.Zero)
    f.metrics.count(ScheduleTicks, "done") shouldBe 3.0
  }

  it should "give each fresh-thread firing a thread of its own, and a thread-bound schedule's firings its thread" in {
    val f = Fixture()
    f.create(f.schedule("fresh", "* * * * *"))
    f.create(f.schedule("bound", "* * * * *", target = ScheduleTarget.Thread(ThreadId("bound-thread"))))
    f.clock.set(at("12:01:00"))
    f.tick()
    f.clock.set(at("12:02:00"))
    f.tick()
    f.firings("fresh").map(_.threadId).distinct should have size 2
    f.firings("bound").map(_.threadId).distinct shouldBe Vector(ThreadId("bound-thread"))
  }

  // ---- missed firings (decision 3) ----

  it should "fire once after an outage under FireOnce, counting the fire times it passed over" in {
    val f = Fixture()
    f.create(f.schedule("hourly", "0 * * * *"))
    f.clock.set(at("17:30:00"))
    f.tick()
    val firing = f.firings("hourly").loneElement
    firing.fireAt shouldBe at("13:00:00")
    firing.missed shouldBe 4 // 14:00, 15:00, 16:00 and 17:00
    f.entriesOn(firing) should have size 1
    f.scheduler.schedule(tenant, id("hourly")).value.nextFireAt.value shouldBe at("18:00:00")
    f.metrics.count(ScheduleMissed, "assistant") shouldBe 4.0
    f.metrics.durations(ScheduleLateness, "assistant") shouldBe Vector(4.hours + 30.minutes)
  }

  it should "skip a fire time later than Skip's lateAfter, and fire one within it" in {
    val f = Fixture()
    f.create(f.schedule("hourly", "0 * * * *", missed = MissedFirings.Skip(10.minutes)))
    f.clock.set(at("17:30:00"))
    f.tick()
    val skipped = f.firings("hourly").loneElement
    skipped.outcome shouldBe Some(FiringOutcome.SkippedMissed)
    skipped.missed shouldBe 4
    f.entriesOn(skipped) shouldBe empty
    f.scheduler.schedule(tenant, id("hourly")).value.nextFireAt.value shouldBe at("18:00:00")
    f.clock.set(at("18:10:00")) // exactly lateAfter late: still on time enough
    f.tick()
    f.firings("hourly").head.outcome.value shouldBe a[FiringOutcome.Submitted]
    f.metrics.count(ScheduleFirings, "assistant", "skipped_missed") shouldBe 1.0
    f.metrics.count(ScheduleFirings, "assistant", "submitted") shouldBe 1.0
  }

  it should "count at most 1000 passed-over fire times, and move to the first fire time after now" in {
    val f = Fixture()
    f.create(f.schedule("minutely", "* * * * *"))
    f.clock.set(Instant.parse("2026-12-09T12:00:30Z")) // 2879 minutes after the first fire time
    f.tick()
    val firing = f.firings("minutely").loneElement
    firing.fireAt shouldBe at("12:01:00")
    firing.missed shouldBe RunScheduler.MaxMissed
    f.scheduler.schedule(tenant, id("minutely")).value.nextFireAt.value shouldBe
      Instant.parse("2026-12-09T12:01:00Z")
  }

  it should "skip, not submit, a too-late firing it re-drives for a claimant that died before skipping it" in {
    val f = Fixture()
    f.create(f.schedule("late", "0 13 * * *", missed = MissedFirings.Skip(10.minutes)))
    f.clock.set(at("13:30:00"))
    val firing = f.claimAndDie("late")
    f.clock.advance(31.seconds)
    f.tick()
    f.firings("late").loneElement.outcome shouldBe Some(FiringOutcome.SkippedMissed)
    f.entriesOn(firing) shouldBe empty
  }

  // ---- a busy thread (decision 4) ----

  it should "settle a busy thread's firing SkippedBusy under Reject, and queue it under Enqueue and Interrupt" in {
    val f = Fixture()
    BusyThreadPolicy.values.foreach { policy =>
      val on = ThreadId(s"busy-$policy")
      f.store.runQueue
        .submit(Submission(on, agentId, QueuedInput.query("running"), tenant, BusyThreadPolicy.Enqueue))
        .value
      f.create(f.schedule(s"busy-$policy", "* * * * *", target = ScheduleTarget.Thread(on), busy = policy))
    }
    f.clock.set(at("12:01:00"))
    f.tick()
    val rejected = f.firings("busy-Reject").loneElement
    rejected.outcome shouldBe Some(FiringOutcome.SkippedBusy)
    f.entriesOn(rejected) should have size 1
    val enqueued = f.firings("busy-Enqueue").loneElement
    f.entryOf(enqueued).policy shouldBe BusyThreadPolicy.Enqueue
    f.entriesOn(enqueued) should have size 2
    val interrupting = f.firings("busy-Interrupt").loneElement
    f.entryOf(interrupting).policy shouldBe BusyThreadPolicy.Interrupt
    f.metrics.count(ScheduleFirings, "assistant", "skipped_busy") shouldBe 1.0
    f.metrics.count(ScheduleFirings, "assistant", "submitted") shouldBe 2.0
  }

  it should "submit to a thread suspended for an approval, whose start the runtime then refuses" in {
    val f     = Fixture()
    val echo  = SpecTools.tool("echo")((args, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(args.text))))
    val calls = new AtomicInteger(0)
    val client = new LLMClient {
      override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
        if (calls.incrementAndGet() == 1) Right(SpecTools.calling(SpecTools.call("c1", "echo")))
        else Right(CompletionFixture.simple("done"))
      override def streamComplete(c: Conversation, o: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(c, o)
      override def contextWindow: Int     = 8192
      override def reserveCompletion: Int = 1024
    }
    val agent = Agent
      .builder("assistant", client)
      .withRuntime(new GraphRuntime(f.store))
      .withToolSet(SpecTools.set(echo))
      .withMiddleware(new ApprovalMiddleware(_ => Some("reviewed")))
      .build()
      .value
    val worker = AgentWorker(
      f.store.runQueue,
      f.store,
      Seq(QueuedAgent(agent)),
      WorkerSettings(pollInterval = 20.millis, sweepEvery = None, drainGrace = 2.seconds)
    ).value
    started.add(() => worker.shutdown(): Unit)
    worker.start()
    val on = ThreadId("approvals")
    val asked = f.store.runQueue
      .submit(Submission(on, agentId, QueuedInput.query("asks"), tenant, BusyThreadPolicy.Enqueue))
      .value
      .entryId
    f.store.runQueue.awaitClosed(tenant, asked, 10.seconds).value.outcome.value shouldBe
      a[EntryOutcome.Done]
    f.store.latest(on).value.value.checkpoint.status shouldBe CheckpointStatus.Suspended
    f.create(f.schedule("approvals", "* * * * *", target = ScheduleTarget.Thread(on)))
    f.clock.set(at("12:01:00"))
    f.tick()
    // not busy: the queue accepts the firing under Reject
    val firing = f.firings("approvals").loneElement
    val entry  = f.entryOf(firing)
    // and the runtime's refusal of a start on a suspended thread is the entry's outcome
    f.store.runQueue
      .awaitClosed(tenant, entry.id, 10.seconds)
      .value
      .outcome
      .value
      .asInstanceOf[EntryOutcome.Failed]
      .reason shouldBe a[FailureReason.RunFailed]
    f.store.latest(on).value.value.checkpoint.status shouldBe CheckpointStatus.Suspended
  }

  it should "settle Refused when the queue refuses the firing for any other reason" in {
    val f  = Fixture(queueSettings = RunQueueSettings(maxOpenPerThread = 1))
    val on = ThreadId("full")
    f.store.runQueue
      .submit(Submission(on, agentId, QueuedInput.query("first"), tenant, BusyThreadPolicy.Enqueue))
      .value
    f.create(
      f.schedule("full", "* * * * *", target = ScheduleTarget.Thread(on), busy = BusyThreadPolicy.Enqueue)
    )
    f.clock.set(at("12:01:00"))
    f.tick()
    f.firings("full").loneElement.outcome.value match {
      case FiringOutcome.Refused(message) => message should include("1 open queue entries")
      case other                          => fail(s"expected Refused, got $other")
    }
    f.metrics.count(ScheduleFirings, "assistant", "refused") shouldBe 1.0
  }

  it should "leave a firing unsettled when its submit fails for a retryable reason, and submit it on the re-drive" in {
    // the claimant's submit and the first re-drive's both fail
    val failures = new AtomicInteger(2)
    val f = Fixture(wrapQueue =
      q =>
        new ForwardingRunQueue(q) {
          override def submit(s: Submission): Result[Ticket] =
            if (failures.getAndDecrement() > 0) Left(GraphError.StoreUnavailable("test", "submit", "connection reset"))
            else super.submit(s)
        }
    )
    f.create(f.schedule("blip", "* * * * *"))
    f.clock.set(at("12:01:00"))
    f.tick()
    val unsettled = f.firings("blip").loneElement
    unsettled.outcome shouldBe None
    f.clock.set(at("12:01:31"))
    f.tick()
    // a re-drive that settled nothing is not counted
    f.firings("blip").loneElement.outcome shouldBe None
    f.metrics.count(ScheduleRedrives, "assistant") shouldBe 0.0
    f.clock.set(at("12:01:45"))
    f.tick()
    val firing = f.firings("blip").find(_.fireAt == at("12:01:00")).value
    f.entriesOn(firing) should have size 1
    f.metrics.count(ScheduleRedrives, "assistant") shouldBe 1.0
  }

  // ---- re-drive (decision 2) ----

  it should "re-drive a firing whose claimant died before submitting it: one entry" in {
    val f     = Fixture()
    val sched = f.create(f.schedule("redrive", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("redrive")
    f.tick()
    // younger than redriveAfter: still the dead claimant's
    f.firings("redrive").loneElement.outcome shouldBe None
    f.clock.advance(31.seconds)
    f.tick()
    val settled = f.firings("redrive").loneElement
    settled.threadId shouldBe firing.threadId
    f.entriesOn(settled).loneElement.id shouldBe f.entryOf(settled).id
    f.metrics.count(ScheduleRedrives, "assistant") shouldBe 1.0
  }

  it should "re-drive a firing whose claimant died after submitting it: the same one entry" in {
    val f     = Fixture()
    val sched = f.create(f.schedule("redrive", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("redrive")
    val first  = f.submitAsClaimant(firing)
    f.clock.advance(31.seconds)
    f.tick()
    val settled = f.firings("redrive").loneElement
    settled.outcome shouldBe Some(FiringOutcome.Submitted(first))
    f.entriesOn(settled).map(_.id) shouldBe Vector(first)
  }

  it should "settle a re-driven firing of an edited schedule Submitted with the entry its key names" in {
    val f     = Fixture()
    val sched = f.create(f.schedule("edited", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("edited")
    val first  = f.submitAsClaimant(firing)
    val now    = f.scheduler.schedule(tenant, id("edited")).value
    f.scheduler.update(now.withInput(QueuedInput.query("edited report"))).value
    f.clock.advance(31.seconds)
    f.tick()
    val settled = f.firings("edited").loneElement
    settled.outcome shouldBe Some(FiringOutcome.Submitted(first))
    f.entriesOn(settled).map(_.id) shouldBe Vector(first)
  }

  it should "abandon an unsettled firing once it is half the ticket lifetime old, submitting nothing" in {
    val f     = Fixture(queueSettings = RunQueueSettings(ticketLifetime = 1.hour))
    val sched = f.create(f.schedule("late", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("late")
    f.clock.advance(30.minutes)
    f.tick()
    val abandoned = f.firings("late").loneElement
    abandoned.outcome shouldBe Some(FiringOutcome.Abandoned)
    f.entriesOn(firing) shouldBe empty
    f.metrics.count(ScheduleFirings, "assistant", "abandoned") shouldBe 1.0
    f.metrics.count(ScheduleRedrives, "assistant") shouldBe 0.0
  }

  it should "re-drive a firing just younger than half the ticket lifetime" in {
    val f     = Fixture(queueSettings = RunQueueSettings(ticketLifetime = 1.hour))
    val sched = f.create(f.schedule("late", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    f.claimAndDie("late")
    f.clock.advance(30.minutes - 1.second)
    f.tick()
    f.firings("late").loneElement.outcome.value shouldBe a[FiringOutcome.Submitted]
  }

  it should "abandon an unsettled firing whose schedule was deleted: its input is gone" in {
    val f     = Fixture()
    val sched = f.create(f.schedule("gone", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("gone")
    f.scheduler.delete(tenant, id("gone")).value
    f.clock.advance(31.seconds)
    f.tick()
    f.firings("gone").loneElement.outcome shouldBe Some(FiringOutcome.Abandoned)
    f.entriesOn(firing) shouldBe empty
  }

  it should "abandon an unsettled firing whose schedule was deleted and created again under its id" in {
    val f     = Fixture()
    val sched = f.create(f.schedule("again", "0 13 * * *"))
    f.clock.set(sched.nextFireAt.value)
    val firing = f.claimAndDie("again")
    f.scheduler.delete(tenant, id("again")).value
    f.clock.advance(1.second)
    val recreated = f.create(f.schedule("again", "0 13 * * *", input = QueuedInput.query("another report")))
    recreated.createdAt.value.isAfter(firing.claimedAt) shouldBe true
    f.clock.advance(31.seconds)
    f.tick()
    f.firings("again").loneElement.outcome shouldBe Some(FiringOutcome.Abandoned)
    f.entriesOn(firing) shouldBe empty
    f.metrics.count(ScheduleFirings, "assistant", "abandoned") shouldBe 1.0
    f.metrics.count(ScheduleRedrives, "assistant") shouldBe 0.0
    // the re-drive wrote nothing to the new schedule
    f.scheduler.schedule(tenant, id("again")).value shouldBe recreated
  }

  // ---- edits (decisions 1 and 2) ----

  it should "run a firing with an input edited between the tick's read and its claim" in {
    val edited = QueuedInput.query("edited between due and claim")
    val f = Fixture(wrapStore =
      s =>
        new ForwardingScheduleStore(s) {
          override def claim(
            schedule: Schedule,
            fireAt: Instant,
            nextFireAt: Instant,
            threadId: ThreadId,
            missed: Int
          ): Result[Option[ClaimedFiring]] = {
            val current = super.schedule(schedule.tenantId, schedule.id).value
            super.update(current.withInput(edited), None).value
            super.claim(schedule, fireAt, nextFireAt, threadId, missed)
          }
        }
    )
    f.create(f.schedule("raced", "* * * * *"))
    f.clock.set(at("12:01:00"))
    f.tick()
    f.entryOf(f.firings("raced").loneElement).input shouldBe edited
  }

  it should "save an edit form opened before several firings, keeping the next fire time" in {
    val f    = Fixture()
    val form = f.create(f.schedule("minutely", "* * * * *"))
    (1 to 3).foreach { n =>
      f.clock.set(at(f"12:0$n%d:00"))
      f.tick()
    }
    f.firings("minutely") should have size 3
    val saved = f.scheduler.update(form.withInput(QueuedInput.query("new report"))).value
    saved.revision shouldBe form.revision + 1
    saved.nextFireAt.value shouldBe at("12:04:00")
    f.clock.set(at("12:04:00"))
    f.tick()
    f.entryOf(f.firings("minutely").head).input shouldBe QueuedInput.query("new report")
  }

  it should "pass the store no next fire time for an edit that keeps the cadence, and the first after now for one that changes it" in {
    val passed = new ConcurrentLinkedQueue[Option[Instant]]()
    val f = Fixture(wrapStore =
      s =>
        new ForwardingScheduleStore(s) {
          override def update(schedule: Schedule, next: Option[Instant]): Result[Schedule] = {
            passed.add(next)
            super.update(schedule, next)
          }
        }
    )
    val created = f.create(f.schedule("edited", "*/5 * * * *"))
    // the 12:05 fire time is due and not yet fired: an input edit must not move it on
    f.clock.set(at("12:05:10"))
    val edited = f.scheduler.update(created.withInput(QueuedInput.query("edited report"))).value
    passed.asScala.toVector shouldBe Vector(None)
    edited.nextFireAt.value shouldBe at("12:05:00")
    f.tick()
    val firing = f.firings("edited").loneElement
    firing.fireAt shouldBe at("12:05:00")
    f.entryOf(firing).input shouldBe QueuedInput.query("edited report")
    // a cron change: the first fire time strictly after the store's now, which is itself a fire time
    f.clock.set(at("12:10:00"))
    val current = f.scheduler.schedule(tenant, id("edited")).value
    f.scheduler.update(current.withCron(cron("*/10 * * * *"))).value.nextFireAt.value shouldBe at("12:20:00")
    passed.asScala.toVector shouldBe Vector(None, Some(at("12:20:00")))
  }

  it should "move the next fire time when the expression or zone changes, never to or before the store's now" in {
    val f       = Fixture()
    val created = f.create(f.schedule("moved", "0 13 * * *"))
    f.clock.set(at("12:05:00"))
    val everyFive = f.scheduler.update(created.withCron(cron("*/5 * * * *"))).value
    everyFive.nextFireAt.value shouldBe at("12:10:00")
    val inParis = f.scheduler.update(everyFive.withCron(cron("0 14 * * *")).withZone(ZoneId.of("Europe/Paris"))).value
    inParis.nextFireAt.value shouldBe at("13:00:00")
    val renamed = f.scheduler.update(inParis.withInput(QueuedInput.query("other"))).value
    renamed.nextFireAt shouldBe inParis.nextFireAt
  }

  it should "refuse a reschedule computed from a read older than another edit: a Conflict" in {
    val f       = Fixture()
    val created = f.create(f.schedule("raced", "0 13 * * *"))
    f.scheduler.update(created.withInput(QueuedInput.query("first edit"))).value
    f.scheduler.update(created.withCron(cron("0 14 * * *"))).left.value shouldBe a[ScheduleError.Conflict]
  }

  // ---- pause and resume ----

  it should "owe nothing for the time a schedule was paused" in {
    val f = Fixture()
    f.create(f.schedule("paused", "* * * * *"))
    f.scheduler.pause(tenant, id("paused")).value.paused shouldBe true
    f.scheduler.pause(tenant, id("paused")).value.paused shouldBe true
    f.clock.set(at("12:10:30"))
    f.tick()
    f.firings("paused") shouldBe empty
    val resumed = f.scheduler.resume(tenant, id("paused")).value
    resumed.paused shouldBe false
    resumed.nextFireAt.value shouldBe at("12:11:00")
    f.tick()
    f.firings("paused") shouldBe empty
    f.clock.set(at("12:11:00"))
    f.tick()
    val firing = f.firings("paused").loneElement
    firing.fireAt shouldBe at("12:11:00")
    firing.missed shouldBe 0
    f.scheduler.resume(tenant, id("paused")).value.nextFireAt.value shouldBe at("12:12:00")
  }

  // ---- limits and validation ----

  it should "refuse an expression with two fire times closer than minInterval" in {
    val f = Fixture(settings = SchedulerSettings(minInterval = 5.minutes))
    f.scheduler.create(f.schedule("minutely", "* * * * *")).left.value shouldBe a[ValidationError]
    f.scheduler.create(f.schedule("pair", "0,2 * * * *")).left.value.message should include("closer than")
    val ok = f.create(f.schedule("five", "*/5 * * * *"))
    f.scheduler.update(ok.withCron(cron("*/2 * * * *"))).left.value shouldBe a[ValidationError]
    f.scheduler.update(ok.withInput(QueuedInput.query("still every five"))).value.revision shouldBe 2
  }

  it should "refuse more schedules than maxSchedulesPerTenant" in {
    val f = Fixture(settings = SchedulerSettings(maxSchedulesPerTenant = 2))
    f.create(f.schedule("a", "* * * * *"))
    f.create(f.schedule("b", "* * * * *"))
    f.scheduler.create(f.schedule("c", "* * * * *")).left.value shouldBe ScheduleError.TooMany(2)
  }

  it should "refuse an input that is not a start, a reserved thread and an input over the queue's limit" in {
    val f = Fixture(queueSettings = RunQueueSettings(maxInputBytes = 200))
    f.scheduler.create(f.schedule("resume", "* * * * *", input = QueuedInput.Resume(Map.empty))).left.value shouldBe
      a[ValidationError]
    f.scheduler.create(f.schedule("recover", "* * * * *", input = QueuedInput.Recover)).left.value shouldBe
      a[ValidationError]
    val reserved = ScheduleTarget.Thread(ThreadId("llm4s-worker-health"))
    f.scheduler.create(f.schedule("reserved", "* * * * *", target = reserved)).left.value shouldBe a[ValidationError]
    f.scheduler.create(f.schedule("big", "* * * * *", input = QueuedInput.query("x" * 500))).left.value shouldBe
      a[ValidationError]
    val ok = f.create(f.schedule("ok", "* * * * *"))
    f.scheduler.update(ok.withInput(QueuedInput.Recover)).left.value shouldBe a[ValidationError]
    f.scheduler.schedules(tenant).value.map(_.id) shouldBe Vector(id("ok"))
  }

  it should "refuse a keepFor or lateAfter that is negative or not a whole number of microseconds" in {
    val f = Fixture()
    def refused(target: ScheduleTarget, missed: MissedFirings) =
      f.scheduler.create(f.schedule("d", "* * * * *", target = target, missed = missed)).left.value
    val fresh = ScheduleTarget.FreshThread(Some(1.day))
    refused(ScheduleTarget.FreshThread(Some(500.nanos)), MissedFirings.FireOnce).message should include("keepFor")
    refused(ScheduleTarget.FreshThread(Some(1500.nanos)), MissedFirings.FireOnce) shouldBe a[ValidationError]
    refused(ScheduleTarget.FreshThread(Some(-1.second)), MissedFirings.FireOnce) shouldBe a[ValidationError]
    refused(fresh, MissedFirings.Skip(999.nanos)).message should include("lateAfter")
    refused(fresh, MissedFirings.Skip(-1.minute)) shouldBe a[ValidationError]
    f.create(f.schedule("ok", "* * * * *", target = ScheduleTarget.FreshThread(Some(1.micro))))
    f.create(f.schedule("zero", "* * * * *", missed = MissedFirings.Skip(Duration.Zero)))
    f.create(f.schedule("forever", "* * * * *", target = ScheduleTarget.FreshThread(None)))
  }

  it should "pass the store's management calls through, scoped to the caller's tenant" in {
    val f = Fixture()
    f.create(f.schedule("mine", "* * * * *"))
    f.scheduler.schedule(None, id("mine")).left.value shouldBe ScheduleError.NotFound(id("mine"))
    f.scheduler.schedules(tenant, after = Some(id("a")), limit = 10).value.map(_.id) shouldBe Vector(id("mine"))
    f.scheduler.create(f.schedule("mine", "* * * * *")).left.value shouldBe ScheduleError.Exists(id("mine"))
    f.scheduler.delete(tenant, id("mine")).value
    f.scheduler.delete(tenant, id("mine")).left.value shouldBe ScheduleError.NotFound(id("mine"))
  }

  // ---- a row the store cannot read ----

  it should "skip and count a schedule the store cannot read, and fire the others" in {
    val unreadable = UnreadableSchedule(tenant, id("broken"), "unknown zone id 'Mars/Olympus'")
    val f = Fixture(wrapStore =
      s =>
        new ForwardingScheduleStore(s) {
          override def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] =
            super.due(redriveAfter, limit).map(d => DueSchedules(d.now, d.schedules, d.unsettled, Vector(unreadable)))
        }
    )
    f.create(f.schedule("fine", "* * * * *"))
    f.clock.set(at("12:01:00"))
    f.scheduler.tick().value
    f.firings("fine").loneElement.outcome.value shouldBe a[FiringOutcome.Submitted]
    f.metrics.count(ScheduleUnreadable) shouldBe 1.0
    f.metrics.count(ScheduleTicks, "done") shouldBe 1.0
  }

  it should "count a tick whose read of the due schedules failed" in {
    val f = Fixture(wrapStore =
      s =>
        new ForwardingScheduleStore(s) {
          override def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] =
            Left(GraphError.StoreUnavailable("test", "due", "down"))
        }
    )
    f.scheduler.tick().left.value shouldBe a[GraphError.StoreUnavailable]
    f.metrics.count(ScheduleTicks, "failed") shouldBe 1.0
  }

  // ---- reclaiming firings ----

  it should "reclaim settled firings older than firingLifetime that have no thread to delete" in {
    val f = Fixture(settings = SchedulerSettings(firingLifetime = 1.hour))
    f.create(f.schedule("bound", "0 13 * * *", target = ScheduleTarget.Thread(ThreadId("kept"))))
    f.create(f.schedule("fresh", "0 13 * * *"))
    f.clock.set(at("13:00:00"))
    f.tick()
    f.clock.set(at("14:00:01"))
    f.tick()
    f.firings("bound") shouldBe empty
    // a fresh thread still to be deleted keeps its firing
    f.firings("fresh") should have size 1
  }

  // ---- the loop ----

  it should "tick on its own once started, and stop on shutdown" in {
    val f = Fixture(settings = SchedulerSettings(tickInterval = 20.millis))
    f.create(f.schedule("looped", "* * * * *"))
    f.clock.set(at("12:01:00"))
    f.scheduler.start()
    started.add(() => f.scheduler.shutdown())
    eventually(f.firings("looped").loneElement.outcome.value shouldBe a[FiringOutcome.Submitted])
    f.scheduler.shutdown()
    val loop = f.scheduler.loopThread.value
    loop.join(10000)
    loop.isAlive shouldBe false
    val ticks = f.metrics.count(ScheduleTicks, "done")
    f.tick() // by hand, after the loop has ended: the only tick counted from here
    f.metrics.count(ScheduleTicks, "done") shouldBe ticks + 1
  }

  it should "end its loop when the loop's thread is interrupted" in {
    val f = Fixture(settings = SchedulerSettings(tickInterval = 1.hour))
    f.scheduler.start()
    started.add(() => f.scheduler.shutdown())
    val loop = f.scheduler.loopThread.value
    eventually(f.metrics.count(ScheduleTicks, "done") shouldBe 1.0)
    loop.interrupt()
    loop.join(10000)
    loop.isAlive shouldBe false
  }

  // ---- the submission key prefix ----

  "RunSubmitter.submit" should "refuse a submission key beginning llm4s:, which scheduled firings use" in {
    val f   = Fixture()
    val key = SubmissionKey.of("llm4s:schedule:x:1").value
    val refused =
      f.submitter.submit(ThreadId("t"), agentId, QueuedInput.query("q"), tenant, submissionKey = Some(key)).left.value
    refused shouldBe a[ValidationError]
    refused.message should include("llm4s:")
    f.queue.openEntries(tenant, ThreadId("t")).value shouldBe empty
    val own = SubmissionKey.of("llm4s-mine").value
    f.submitter.submit(ThreadId("t"), agentId, QueuedInput.query("q"), tenant, submissionKey = Some(own)).value
  }

  "SchedulerSettings" should "have the design's defaults and refuse values that cannot work" in {
    val d = SchedulerSettings.default
    d.tickInterval shouldBe 15.seconds
    d.redriveAfter shouldBe 30.seconds
    d.firingLifetime shouldBe 7.days
    d.maxSchedulesPerTenant shouldBe 100
    d.minInterval shouldBe 1.minute
    SchedulerSettings.of(tickInterval = Duration.Zero).left.value shouldBe a[ValidationError]
    SchedulerSettings.of(batchSize = 0).left.value shouldBe a[ValidationError]
    SchedulerSettings.of(redriveAfter = -1.second).left.value shouldBe a[ValidationError]
    SchedulerSettings.of(firingLifetime = Duration.Zero).left.value shouldBe a[ValidationError]
    SchedulerSettings.of(maxSchedulesPerTenant = 0).left.value shouldBe a[ValidationError]
    SchedulerSettings.of(minInterval = Duration.Zero).left.value shouldBe a[ValidationError]
    an[IllegalArgumentException] should be thrownBy SchedulerSettings(batchSize = 0)
    d.withBatchSize(5).batchSize shouldBe 5
    d.withTickInterval(1.second).withRedriveAfter(2.seconds).withFiringLifetime(1.day).redriveAfter shouldBe 2.seconds
    d.withMaxSchedulesPerTenant(3).withMinInterval(2.minutes).minInterval shouldBe 2.minutes
  }
}
