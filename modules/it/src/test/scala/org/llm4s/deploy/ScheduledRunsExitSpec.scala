package org.llm4s.deploy

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ ClaimPolicy, GraphRuntime, TenantId, ThreadId }
import org.llm4s.agent.graph.postgres.{ PgCheckpointerDb, PostgresCheckpointer, PostgresCheckpointerConfig }
import org.llm4s.agent.service.*
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ Signaler, ThreadSignaler, TimeLimitedTests }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Minutes, Span }

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.{ Clock, Instant }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * The acceptance test of scheduled runs (#2446, slice C5 of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`):
 * three instances over one PostgreSQL schema, each with its own pool, run queue worker, webhook dispatcher and
 * `RunScheduler`, and each a host clock of its own - the runtimes' clocks are two hours behind, exact, and three hours
 * ahead - fire one every-minute schedule for five minutes of the database's time. The instance that wins the claim of
 * the second fire time dies between the claim and its submit: its scheduler never returns from the claim, and its
 * worker and dispatcher stop.
 *
 * What the design's C5 row asks: exactly one queue entry per fire time, each with one webhook delivery. The fire time
 * the dead claimant held is re-driven by another instance after `redriveAfter`.
 *
 * '''The database's clock runs six times fast.''' Every time the stores judge by - what is due, claim and settle
 * times, leases, re-drive ages - is the database's (design decision 6), so the stores read a clock that runs at six
 * times the server's from a table of the schema: five minutes of fire times take 50 seconds. The hosts' clocks only
 * decide how long each loop sleeps, and those sleeps are real time; leases and claims are set long in database time
 * so that renewals every real second keep them.
 *
 * Tier 2 (`@Docker`): the database is [[PgCheckpointerDb]]'s.
 */
@Docker
class ScheduledRunsExitSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with TimeLimitedTests {

  override def timeLimit: Span               = Span(5, Minutes)
  override val defaultTestSignaler: Signaler = ThreadSignaler

  private val Rate       = 6
  private val Origin     = Instant.parse("2026-12-07T12:00:30Z")
  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val agentId    = AgentId.of("assistant").toOption.get
  private val hook       = WebhookName.of("scheduled").toOption.get
  private val scheduleId = ScheduleId.of("every-minute").toOption.get

  private val schema = PgCheckpointerDb.freshSchema()
  private val clockSql =
    s"""(SELECT origin + (clock_timestamp() - started) * $Rate FROM "$schema".it_fast_clock)"""

  // ---- the receiver ----

  final class Receiver {
    val received          = new ConcurrentLinkedQueue[(String, String)]() // webhook-id, body
    private val server    = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 50)
    private val executors = Executors.newCachedThreadPool()
    server.setExecutor(executors)
    server.createContext(
      "/hook",
      (exchange: HttpExchange) => {
        val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        received.add(Option(exchange.getRequestHeaders.getFirst("webhook-id")).getOrElse("") -> body)
        Try(exchange.sendResponseHeaders(204, -1))
        Try(exchange.close()): Unit
      }
    )
    server.start()
    val url: String = s"http://127.0.0.1:${server.getAddress.getPort}/hook"
    def stop(): Unit = {
      server.stop(0)
      executors.shutdownNow(): Unit
    }
  }

  private val receiver = new Receiver

  // ---- the one death between claim and submit ----

  /** Which instance dies, and when: set once the schedule exists. */
  private val dyingAt   = new AtomicReference[Option[Instant]](None)
  private val claimedBy = new AtomicReference[Option[String]](None)
  private val bClaimed  = new CountDownLatch(1)
  private val released  = new CountDownLatch(1)

  /**
   * The schedule store of instance `label`: instance `b` claims the fire time `dyingAt` first - the others wait for its
   * claim, then find the fire time taken - and then never returns, as a process that died right after the claim's
   * commit. Every other call is the store's.
   */
  final class Dying(inner: ScheduleStore, label: String) extends ScheduleStore {
    def now: Result[Instant]                                            = inner.now
    def create(s: Schedule, next: Instant, max: Int): Result[Schedule]  = inner.create(s, next, max)
    def update(s: Schedule, next: Option[Instant]): Result[Schedule]    = inner.update(s, next)
    def delete(t: Option[TenantId], id: ScheduleId): Result[Unit]       = inner.delete(t, id)
    def schedule(t: Option[TenantId], id: ScheduleId): Result[Schedule] = inner.schedule(t, id)
    def schedules(t: Option[TenantId], th: Option[ThreadId], after: Option[ScheduleId], limit: Int) =
      inner.schedules(t, th, after, limit)
    def firings(t: Option[TenantId], id: ScheduleId, limit: Int)   = inner.firings(t, id, limit)
    def due(redriveAfter: FiniteDuration, limit: Int)              = inner.due(redriveAfter, limit)
    def settle(f: Firing, o: FiringOutcome): Result[Firing]        = inner.settle(f, o)
    def threadsToDelete(limit: Int): Result[Vector[Firing]]        = inner.threadsToDelete(limit)
    def threadDeleted(f: Firing): Result[Unit]                     = inner.threadDeleted(f)
    def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = inner.reclaim(lifetime, limit)
    def claim(s: Schedule, fireAt: Instant, next: Instant, th: ThreadId, missed: Int) =
      if (!dyingAt.get.contains(fireAt)) inner.claim(s, fireAt, next, th, missed)
      else if (label != "b") {
        bClaimed.await(2, TimeUnit.MINUTES)
        inner.claim(s, fireAt, next, th, missed)
      } else {
        val won = inner.claim(s, fireAt, next, th, missed)
        if (won.exists(_.isDefined)) {
          claimedBy.set(Some(label))
          bClaimed.countDown()
          // dead: the claim committed, and nothing after it happens
          released.await(5, TimeUnit.MINUTES)
          Left(org.llm4s.error.ProcessingError("claim", "the instance died"))
        } else won
      }
  }

  // ---- the instances ----

  final class Instance(val label: String, skew: java.time.Duration) {
    val store: PostgresCheckpointer =
      PgCheckpointerDb.store(PostgresCheckpointerConfig(schema), clockSql = clockSql, maxPoolSize = 6)
    private val hostClock = Clock.offset(Clock.systemUTC(), skew)
    private val endpoint  = WebhookEndpoint.of(receiver.url, Secret(SecretText), allowPrivateAddresses = true)
    private val endpoints = WebhookEndpoints.of(Map(hook -> endpoint.fold(e => fail(e.message), identity)))
    // database time: a lease or claim renewed every real second outlives six seconds of the fast clock many times over
    private val queueSettings = RunQueueSettings(lease = LeasePolicy(ttl = 2.minutes, renewEvery = 1.second))
    val runtime = new GraphRuntime(
      store,
      hostClock,
      ClaimPolicy.default.withTtl(2.minutes).withRenewEvery(1.second).withLabel(label)
    )
    private val config = AgentServiceConfig.default.copy(toolDelay = Duration.Zero)
    private val agent = ExampleAgent
      .client(config)
      .flatMap(client => ExampleAgent.build(agentId, client, runtime, config))
      .fold(e => fail(e.message), identity)
    val worker: AgentWorker = AgentWorker(
      store.runQueue,
      store,
      Seq(QueuedAgent(agent)),
      WorkerSettings(pollInterval = 100.millis, sweepEvery = None, drainGrace = 5.seconds),
      queueSettings
    ).fold(e => fail(e.message), identity)
    val submitter = new RunSubmitter(store.runQueue, store, queueSettings, webhooks = Some(endpoints))
    val scheduler = new RunScheduler(
      new Dying(store.scheduleStore, label),
      submitter,
      runtime,
      SchedulerSettings(tickInterval = 1.second)
    )
    val dispatcher = new WebhookDispatcher(
      store.webhookOutbox,
      endpoints,
      WebhookSettings(pollInterval = 200.millis, initialBackoff = 1.second, maxBackoff = 5.seconds)
    )

    def start(): Unit = {
      worker.start()
      dispatcher.start()
      scheduler.start()
    }

    /** What is left of an instance that died: its worker and dispatcher stop; its scheduler is stuck in the claim. */
    def die(): Unit = {
      Try(worker.shutdown())
      Try(dispatcher.shutdown()): Unit
    }

    def stop(): Unit = {
      Try(scheduler.shutdown())
      Try(worker.shutdown())
      Try(dispatcher.shutdown())
      Try(store.close()): Unit
    }
  }

  @volatile private var instances: Vector[Instance] = Vector.empty

  override def beforeAll(): Unit = if (PgCheckpointerDb.enabled) {
    PgCheckpointerDb.execute(s"""CREATE SCHEMA IF NOT EXISTS "$schema"""")
    PgCheckpointerDb.execute(
      s"""CREATE TABLE "$schema".it_fast_clock (origin timestamptz NOT NULL, started timestamptz NOT NULL)"""
    )
    PgCheckpointerDb.withConnection { c =>
      Using.resource(c.prepareStatement(s"""INSERT INTO "$schema".it_fast_clock VALUES (?, clock_timestamp())""")) {
        st =>
          st.setObject(1, java.time.OffsetDateTime.ofInstant(Origin, java.time.ZoneOffset.UTC))
          st.executeUpdate(): Unit
      }
    }
    instances = Vector(
      new Instance("a", java.time.Duration.ofHours(-2)),
      new Instance("b", java.time.Duration.ZERO),
      new Instance("c", java.time.Duration.ofHours(3))
    )
  }

  override def afterAll(): Unit = {
    released.countDown()
    instances.foreach(_.stop())
    if (PgCheckpointerDb.enabled) PgCheckpointerDb.dropSchema(schema)
    receiver.stop()
  }

  private def await[A](what: String, within: FiniteDuration = 90.seconds)(probe: => Option[A]): A = {
    val deadline = System.nanoTime() + within.toNanos
    var found    = probe
    while (found.isEmpty && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(100)
      found = probe
    }
    found.getOrElse(fail(s"timed out after $within waiting for $what"))
  }

  private def rows[A](sql: String)(read: java.sql.ResultSet => A): Vector[A] =
    PgCheckpointerDb.withConnection { c =>
      Using.resource(c.createStatement()) { st =>
        Using.resource(st.executeQuery(sql)) { rs =>
          val out = mutable.ArrayBuffer.empty[A]
          while (rs.next()) out += read(rs)
          out.toVector
        }
      }
    }

  "Three instances over one PostgreSQL with skewed host clocks" should
    "make exactly one entry per fire time of an every-minute schedule, each delivered once, though a claimant dies" in {
      PgCheckpointerDb.require()
      val a = instances.head
      // the fast clock starts now, at 12:00:30, whatever opening the stores took
      PgCheckpointerDb.execute(s"""UPDATE "$schema".it_fast_clock SET started = clock_timestamp()""")
      val every = CronExpression.parse("* * * * *").toOption.get
      val created = a.scheduler
        .create(Schedule(scheduleId, agentId, every, QueuedInput.query("tick"), webhook = Some(hook)))
        .fold(e => fail(e.message), identity)
      val first = created.nextFireAt.getOrElse(fail("no next fire time"))
      first shouldBe Instant.parse("2026-12-07T12:01:00Z")
      val fireTimes = (0 until 5).map(i => first.plusSeconds(60L * i)).toVector
      dyingAt.set(Some(fireTimes(1)))
      instances.foreach(_.start())

      // the second fire time: b claims it and dies
      bClaimed.await(3, TimeUnit.MINUTES) shouldBe true
      claimedBy.get shouldBe Some("b")
      instances(1).die()

      // five minutes of fire times, each settled
      val store = a.store.scheduleStore
      val settled = await("the five fire times settled", 3.minutes) {
        val firings = store.firings(None, scheduleId, 100).toOption.getOrElse(Vector.empty)
        val wanted  = firings.filter(f => fireTimes.contains(f.fireAt))
        Option.when(wanted.size == 5 && wanted.forall(_.outcome.isDefined))(wanted)
      }
      a.scheduler.pause(None, scheduleId).isRight shouldBe true

      // one firing per fire time, none passed over, each submitted
      settled.map(_.fireAt).sorted shouldBe fireTimes
      settled.foreach(f => f.missed shouldBe 0)
      val entries = settled.map { f =>
        f.outcome match {
          case Some(FiringOutcome.Submitted(entryId)) => f.fireAt -> entryId
          case other                                  => fail(s"fire time ${f.fireAt} settled $other")
        }
      }.toMap
      entries.values.toSet should have size 5

      // exactly one queue entry per fire time's key, in the database
      val perKey = rows(
        s"""SELECT submission_key, count(*) FROM "$schema".checkpoint_queue_entries
           |WHERE submission_key LIKE 'llm4s:schedule:${scheduleId.value}:%' GROUP BY submission_key""".stripMargin
      )(rs => rs.getString(1) -> rs.getLong(2)).toMap
      fireTimes.foreach(t => perKey.get(s"llm4s:schedule:${scheduleId.value}:${t.getEpochSecond}") shouldBe Some(1L))

      // each entry closes and is delivered, once: one delivery row each, its id seen by the receiver
      val deliveries = entries.values.toVector.map { id =>
        await(s"entry ${id.value} to close")(a.store.runQueue.entry(None, id).toOption.filterNot(_.isOpen))
        id -> await(s"the delivery of entry ${id.value}", 2.minutes)(
          a.store.webhookOutbox.delivery(None, id).toOption.flatten.filter(_.state == DeliveryState.Delivered)
        )
      }
      deliveries.foreach((_, d) => d.webhook shouldBe hook)
      val perEntry = rows(
        s"""SELECT entry_id, count(*) FROM "$schema".checkpoint_webhook_deliveries GROUP BY entry_id"""
      )(rs => rs.getLong(1) -> rs.getLong(2)).toMap
      entries.values.foreach(id => perEntry.get(id.value) shouldBe Some(1L))
      val seen = receiver.received.asScala.map(_._1).toSet
      deliveries.foreach((_, d) => seen should contain(d.id.value.toString))
      receiver.received.asScala.foreach { (id, body) =>
        withClue(body)(ujson.read(body)("data")("submissionKey").str should startWith("llm4s:schedule:"))
        deliveries.map(_._2.id.value.toString) should contain(id)
      }

      // the dead claimant's fire time: claimed by b, submitted by another instance's re-drive
      val redriven  = settled.find(_.fireAt == fireTimes(1)).getOrElse(fail("no firing of the second fire time"))
      val settledAt = redriven.settledAt.getOrElse(fail("the re-driven firing is not settled"))
      // settled only once redriveAfter (30 s of the database's time) had passed since b's claim
      java.time.Duration.between(redriven.claimedAt, settledAt).toSeconds should be >= 30L
    }
}
