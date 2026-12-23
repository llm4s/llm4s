package org.llm4s.agent.service

import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.{ Agent, AgentId, CompletionFixture, SpecTools }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.agent.graph.*
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterEach, EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, ZoneId, ZoneOffset }
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * [[RunScheduler]]'s fresh-thread deletion and schedule webhooks (#2446, slice C5 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`), over the in-memory stores and a clock the test moves.
 * Expected values are the design's: decision 4 ("`keepFor` after the claim, once the firing's entry has closed, the
 * scheduler deletes the thread ... deleting or editing the schedule orphans nothing") and decision 7 ("copied onto each
 * firing's `Submission`, validated when the schedule is created or updated, as a submission's is").
 */
class RunSchedulerLifetimeSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement
    with BeforeAndAfterEach {

  /** A Monday, 30 seconds past noon, UTC. */
  private val start   = Instant.parse("2026-12-07T12:00:30Z")
  private val agentId = AgentId.of("assistant").value
  private val acme    = TenantId("acme")
  private val globex  = TenantId("globex")
  private val tenant  = Some(acme)
  private val orders  = WebhookName.of("orders").value
  private val billing = WebhookName.of("billing").value

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val Url        = "https://hooks.example.com/T0SECRETPATH/orders?token=QUERYSECRET"
  private val endpoint   = WebhookEndpoint.of(Url, Secret(SecretText)).value

  private val started = new ConcurrentLinkedQueue[() => Unit]()

  override def afterEach(): Unit = {
    started.asScala.foreach(stop => stop())
    started.clear()
  }

  final private class MovingClock extends Clock {
    @volatile private var current: Instant     = start
    def instant(): Instant                     = current
    def getZone: ZoneId                        = ZoneOffset.UTC
    override def withZone(zone: ZoneId): Clock = this
    def advance(by: FiniteDuration): Unit      = current = current.plusNanos(by.toNanos)
    def set(to: Instant): Unit                 = current = to
  }

  /** A resolver that knows `orders` for `acme` only, and records every question it is asked. */
  final private class PerTenant extends WebhookEndpoints {
    val asked = new ConcurrentLinkedQueue[(Option[TenantId], WebhookName)]()
    def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] = {
      asked.add(tenantId -> name)
      Right(Option.when(tenantId.contains(acme) && name == orders)(RunSchedulerLifetimeSpec.this.endpoint))
    }
  }

  private def at(text: String): Instant          = Instant.parse(s"2026-12-07T${text}Z")
  private def id(value: String): ScheduleId      = ScheduleId.of(value).value
  private def cron(text: String): CronExpression = CronExpression.parse(text).value

  final private class Fixture(
    webhooks: Option[WebhookEndpoints] = None,
    wrapQueue: RunQueue => RunQueue = identity,
    wrapStore: ScheduleStore => ScheduleStore = identity
  ) {
    val clock                    = new MovingClock
    val store                    = InMemoryCheckpointer(clock)
    val runtime                  = new GraphRuntime(store, clock)
    val queue: RunQueue          = wrapQueue(store.runQueue)
    val schedules: ScheduleStore = wrapStore(store.scheduleStore)
    val submitter                = new RunSubmitter(queue, store, RunQueueSettings.default, webhooks = webhooks)
    val scheduler                = new RunScheduler(schedules, submitter, runtime)
    def tick(): Unit             = scheduler.tick().value

    def firings(of: String, t: Option[TenantId] = tenant): Vector[Firing] = scheduler.firings(t, id(of)).value

    def schedule(
      name: String,
      expression: String = "0 * * * *",
      keepFor: Option[FiniteDuration] = Some(2.hours),
      webhook: Option[WebhookName] = None,
      t: Option[TenantId] = tenant
    ): Schedule =
      Schedule(
        id(name),
        agentId,
        cron(expression),
        QueuedInput.query("report"),
        ScheduleTarget.FreshThread(keepFor),
        t
      ).withWebhook(webhook)

    def create(s: Schedule): Schedule = scheduler.create(s).value

    def entryOf(firing: Firing): QueueEntry = firing.outcome.value match {
      case FiringOutcome.Submitted(entryId) => store.runQueue.entry(firing.tenantId, entryId).value
      case other                            => fail(s"expected the firing submitted, got $other")
    }

    /** Starts a worker that runs every queued entry with a model that answers "done" at once. */
    def startWorker(suspending: Boolean = false): Unit = {
      val calls = new AtomicInteger(0)
      val client = new LLMClient {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
          if (suspending && calls.incrementAndGet() == 1) Right(SpecTools.calling(SpecTools.call("c1", "echo")))
          else Right(CompletionFixture.simple("done"))
        override def streamComplete(c: Conversation, o: CompletionOptions)(
          onChunk: StreamedChunk => Unit
        ): Result[Completion] = complete(c, o)
        override def contextWindow: Int     = 8192
        override def reserveCompletion: Int = 1024
      }
      val echo = SpecTools.tool("echo")((args, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(args.text))))
      val base = Agent.builder("assistant", client).withRuntime(runtime)
      // every tool call waits for a person's approval: the run suspends and its entry closes
      val agent =
        (if (suspending)
           base.withToolSet(SpecTools.set(echo)).withMiddleware(new ApprovalMiddleware(_ => Some("reviewed")))
         else base).build().value
      val worker = AgentWorker(
        store.runQueue,
        store,
        Seq(QueuedAgent(agent)),
        WorkerSettings(pollInterval = 20.millis, sweepEvery = None, drainGrace = 2.seconds)
      ).value
      started.add(() => worker.shutdown(): Unit)
      worker.start()
    }

    def closed(entry: QueueEntry): QueueEntry = {
      val done = store.runQueue.awaitClosed(entry.tenantId, entry.id, 10.seconds).value
      done.isOpen shouldBe false
      done
    }

    def threadExists(thread: ThreadId): Boolean = store.latest(thread).value.isDefined
    def toDelete: Vector[Firing]                = schedules.threadsToDelete(100).value
  }

  // ---- fresh-thread deletion (decision 4) ----

  "RunScheduler" should "delete a fresh thread keepFor after its firing's claim, once the firing's entry has closed" in {
    val f = Fixture()
    f.startWorker()
    f.create(f.schedule("hourly"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("hourly").loneElement
    firing.deleteThreadAt shouldBe Some(at("13:00:00").plusSeconds(2 * 3600))
    f.closed(f.entryOf(firing))
    f.threadExists(firing.threadId) shouldBe true

    // not yet: a tick just before the deadline deletes nothing
    f.clock.set(at("14:59:59"))
    f.tick()
    f.threadExists(firing.threadId) shouldBe true
    f.toDelete shouldBe empty

    f.clock.set(at("15:00:00"))
    f.tick()
    f.threadExists(firing.threadId) shouldBe false
    // recorded deleted: never listed again, and the settled firing itself is kept until reclaimed
    // the firings of 14:00 and 15:00, which the later ticks claimed, are not yet due
    f.toDelete.map(_.fireAt) should not contain firing.fireAt
    f.firings("hourly").find(_.fireAt == firing.fireAt).value.deleteThreadAt shouldBe None
  }

  it should "wait for the firing's open entry past the deadline, never cancelling it, and delete once it closes" in {
    val f = Fixture()
    f.create(f.schedule("waits"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("waits").loneElement
    val entry  = f.entryOf(firing)

    // no worker: the entry stays queued past the deadline
    f.clock.set(at("15:30:00"))
    f.tick()
    f.tick()
    val still = f.store.runQueue.entry(tenant, entry.id).value
    still.isOpen shouldBe true
    still.outcome shouldBe None
    f.toDelete.map(_.fireAt) shouldBe Vector(firing.fireAt)

    f.startWorker()
    f.closed(entry).outcome.value shouldBe a[EntryOutcome.Done]
    f.threadExists(firing.threadId) shouldBe true
    f.tick()
    f.threadExists(firing.threadId) shouldBe false
    f.toDelete shouldBe empty
  }

  it should "wait for any other open entry on the fresh thread too" in {
    val f = Fixture()
    f.startWorker()
    f.create(f.schedule("continued"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("continued").loneElement
    f.closed(f.entryOf(firing))
    started.asScala.foreach(stop => stop())
    started.clear()
    // a caller continues the scheduled thread; its entry is queued and nobody takes it yet
    val follow = f.submitter
      .submit(firing.threadId, agentId, QueuedInput.query("and then?"), tenant, BusyThreadPolicy.Enqueue)
      .value
    f.clock.set(at("15:00:00"))
    f.tick()
    f.store.runQueue.entry(tenant, follow.entryId).value.isOpen shouldBe true
    f.threadExists(firing.threadId) shouldBe true
    f.toDelete should have size 1
  }

  it should "delete a fresh thread whose run suspended for an approval, once keepFor has passed: no entry is open" in {
    val f = Fixture()
    f.startWorker(suspending = true)
    f.create(f.schedule("asks"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("asks").loneElement
    f.closed(f.entryOf(firing))
    f.store.latest(firing.threadId).value.value.checkpoint.status shouldBe CheckpointStatus.Suspended
    f.store.runQueue.openEntries(tenant, firing.threadId).value shouldBe empty
    f.clock.set(at("15:00:00"))
    f.tick()
    // still waiting for an answer, and deleted all the same: keepFor counts from the claim
    f.threadExists(firing.threadId) shouldBe false
  }

  it should "delete a fresh thread whose schedule was deleted after the claim" in {
    val f = Fixture()
    f.startWorker()
    f.create(f.schedule("gone"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("gone").loneElement
    f.closed(f.entryOf(firing))
    f.scheduler.delete(tenant, id("gone")).value
    f.clock.set(at("15:00:00"))
    f.tick()
    f.threadExists(firing.threadId) shouldBe false
    f.toDelete shouldBe empty
  }

  it should "record an abandoned firing's thread deleted when its claimant never made one" in {
    val f = Fixture()
    f.create(f.schedule("never"))
    f.clock.set(at("13:00:00"))
    val s      = f.scheduler.schedule(tenant, id("never")).value
    val firing = f.schedules.claim(s, s.nextFireAt.value, at("14:00:00"), ThreadId("schedule-never-x"), 0).value.value
    f.schedules.settle(firing.firing, FiringOutcome.Abandoned).value
    f.clock.set(at("15:00:00"))
    f.tick()
    f.toDelete.filter(_.scheduleId == id("never")) shouldBe empty
  }

  it should "keep a fresh thread whose keepFor is None, and a thread-bound schedule's thread" in {
    val f = Fixture()
    f.startWorker()
    f.create(f.schedule("forever", keepFor = None))
    f.create(
      Schedule(
        id("bound"),
        agentId,
        cron("0 * * * *"),
        QueuedInput.query("report"),
        ScheduleTarget.Thread(ThreadId("bound-thread")),
        tenant
      )
    )
    f.clock.set(at("13:00:00"))
    f.tick()
    val forever = f.firings("forever").loneElement
    val bound   = f.firings("bound").loneElement
    f.closed(f.entryOf(forever))
    f.closed(f.entryOf(bound))
    f.clock.set(at("13:00:00").plusSeconds(400L * 24 * 3600))
    // ticks far later fire again, but delete neither earlier thread
    f.tick()
    f.threadExists(forever.threadId) shouldBe true
    f.threadExists(ThreadId("bound-thread")) shouldBe true
  }

  it should "leave a thread whose open entries cannot be read for the next tick, and delete it then" in {
    val failing = new AtomicInteger(0)
    val f = Fixture(wrapQueue =
      q =>
        new ForwardingRunQueue(q) {
          override def openEntries(t: Option[TenantId], thread: ThreadId): Result[Vector[QueueEntry]] =
            if (failing.getAndDecrement() > 0) Left(ProcessingError("open-entries", "the store blinked"))
            else super.openEntries(t, thread)
        }
    )
    f.startWorker()
    f.create(f.schedule("blink"))
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("blink").loneElement
    f.closed(f.entryOf(firing))
    failing.set(1)
    f.clock.set(at("15:00:00"))
    f.tick()
    f.threadExists(firing.threadId) shouldBe true
    f.toDelete should have size 1
    f.tick()
    f.threadExists(firing.threadId) shouldBe false
    f.toDelete shouldBe empty
  }

  "SchedulerSettings" should "default deleteTimeout to 30 seconds and refuse one that is not positive" in {
    SchedulerSettings.default.deleteTimeout shouldBe 30.seconds
    SchedulerSettings.default.withDeleteTimeout(5.seconds).deleteTimeout shouldBe 5.seconds
    SchedulerSettings.of(deleteTimeout = Duration.Zero).left.value shouldBe a[ValidationError]
    an[IllegalArgumentException] should be thrownBy SchedulerSettings(deleteTimeout = -1.second)
  }

  // ---- webhooks (decision 7) ----

  private def refusedOnWebhook[A](result: Result[A]): ValidationError =
    result.left.value match {
      case v: ValidationError => v.field shouldBe "webhook"; v
      case other              => fail(s"expected a ValidationError on webhook, got $other")
    }

  "A scheduled firing" should "name the schedule's webhook, and its delivery be written when the entry closes" in {
    val f = Fixture(webhooks = Some(new PerTenant))
    f.startWorker()
    f.create(f.schedule("hooked", webhook = Some(orders))).webhook shouldBe Some(orders)
    f.clock.set(at("13:00:00"))
    f.tick()
    val firing = f.firings("hooked").loneElement
    val entry  = f.entryOf(firing)
    entry.webhook shouldBe Some(orders)
    f.closed(entry)
    val delivery = f.store.webhookOutbox.delivery(tenant, entry.id).value.value
    delivery.webhook shouldBe orders
    entry.submissionKey.value.value shouldBe s"llm4s:schedule:hooked:${at("13:00:00").getEpochSecond}"
  }

  it should "submit a firing of a schedule naming no webhook with none" in {
    val f = Fixture(webhooks = Some(new PerTenant))
    f.create(f.schedule("quiet"))
    f.clock.set(at("13:00:00"))
    f.tick()
    f.entryOf(f.firings("quiet").loneElement).webhook shouldBe None
  }

  it should "refuse a create naming a webhook the resolver does not know for the schedule's tenant, storing nothing" in {
    val resolver = new PerTenant
    val f        = Fixture(webhooks = Some(resolver))
    refusedOnWebhook(f.scheduler.create(f.schedule("unknown", webhook = Some(billing))))
    refusedOnWebhook(f.scheduler.create(f.schedule("other-tenant", webhook = Some(orders), t = Some(globex))))
    refusedOnWebhook(f.scheduler.create(f.schedule("no-tenant", webhook = Some(orders), t = None)))
    resolver.asked.asScala.toVector shouldBe Vector(Some(acme) -> billing, Some(globex) -> orders, None -> orders)
    f.scheduler.schedules(tenant).value shouldBe empty
    f.scheduler.schedules(Some(globex)).value shouldBe empty
    f.scheduler.schedules(None).value shouldBe empty
  }

  it should "refuse a create naming any webhook when the submitter has no resolver" in {
    val f = Fixture(webhooks = None)
    refusedOnWebhook(f.scheduler.create(f.schedule("hooked", webhook = Some(orders))))
    f.scheduler.schedules(tenant).value shouldBe empty
  }

  it should "refuse an update to a webhook the tenant's resolver does not know, keeping the stored one" in {
    val f       = Fixture(webhooks = Some(new PerTenant))
    val created = f.create(f.schedule("edited", webhook = Some(orders)))
    refusedOnWebhook(f.scheduler.update(created.withWebhook(billing)))
    f.scheduler.schedule(tenant, id("edited")).value shouldBe created
    // clearing it needs no resolver's answer
    f.scheduler.update(created.withWebhook(None)).value.webhook shouldBe None
  }

  it should "answer the resolver's own failure at create, storing nothing" in {
    val failure = ProcessingError("webhooks", "the endpoints table is unreachable")
    val failing = new WebhookEndpoints {
      def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] = Left(failure)
    }
    val f = Fixture(webhooks = Some(failing))
    f.scheduler.create(f.schedule("hooked", webhook = Some(orders))).left.value shouldBe failure
    f.scheduler.schedules(tenant).value shouldBe empty
  }

  it should "name the webhook in a refusal, never the endpoint's URL or secret" in {
    val f       = Fixture(webhooks = Some(new PerTenant))
    val unknown = refusedOnWebhook(f.scheduler.create(f.schedule("x", webhook = Some(orders), t = Some(globex))))
    val text    = s"${unknown.message} ${unknown.context} $unknown"
    text should include("orders")
    Vector("T0SECRETPATH", "QUERYSECRET", "hooks.example.com", SecretText, SecretText.stripPrefix("whsec_"))
      .foreach(leak => (text should not).include(leak))
  }

  it should "fire with the webhook of the schedule as the claim answers it, when an edit landed after the tick's read" in {
    val edits = new AtomicInteger(0)
    val f = Fixture(
      webhooks = Some(WebhookEndpoints.of(Map(orders -> endpoint, billing -> endpoint))),
      wrapStore = inner =>
        new ForwardingScheduleStore(inner) {
          override def claim(
            schedule: Schedule,
            fireAt: Instant,
            nextFireAt: Instant,
            threadId: ThreadId,
            missed: Int
          ): Result[Option[ClaimedFiring]] = {
            if (edits.getAndIncrement() == 0) {
              val current = inner.schedule(schedule.tenantId, schedule.id).value
              inner.update(current.withWebhook(billing), None).value
            }
            super.claim(schedule, fireAt, nextFireAt, threadId, missed)
          }
        }
    )
    f.create(f.schedule("edited", webhook = Some(orders)))
    f.clock.set(at("13:00:00"))
    f.tick()
    f.entryOf(f.firings("edited").loneElement).webhook shouldBe Some(billing)
  }
}
