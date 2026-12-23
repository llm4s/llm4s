package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.{ EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.AgentMetrics
import org.llm4s.metrics.{ Metric, MetricsCollector, Outcome }
import org.llm4s.security.Secret
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicLong }
import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * What a `PostgresLiveRelay` costs the store's commits (RFC 0015, section 8, "The commit lock"): the latency of
 * checkpoint commits, with their change notification, while `runs` runs stream through a sealed relay on the same server,
 * 20 frames a second each, as they do at the default `flushEvery`. A second relay listens, as another machine would.
 * `modules/it/POSTGRES-RELAY-BASELINE.md` says how to run it, and holds what it printed.
 */
private[postgres] object PostgresLiveRelayBaseline:
  private val FramesPerRun = 20
  private val Committers   = 8

  private def checked[A](result: Result[A]): A =
    result.fold(error => throw new IllegalStateException(error.message), identity)

  private def releasing[A](release: => Unit)(body: => A): A =
    Using.resource(new AutoCloseable { def close(): Unit = release })(_ => body)

  /** Why the relay dropped what it dropped. */
  final private class Drops extends MetricsCollector:
    private val counts = new ConcurrentHashMap[String, Double]()
    override def observeRequest(p: String, m: String, o: Outcome, d: FiniteDuration): Unit = ()
    override def addTokens(p: String, m: String, i: Long, o: Long): Unit                   = ()
    override def recordCost(p: String, m: String, c: Double): Unit                         = ()
    override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit =
      if metric.name == AgentMetrics.RelayDropped.name then counts.merge(labels.mkString, amount, (a, b) => a + b): Unit

    /** Since the last call, by reason. */
    def take(): String =
      val seen = counts.asScala.toVector.sorted.map((reason, n) => s"$reason=${n.toLong}")
      counts.clear()
      if seen.isEmpty then "none" else seen.mkString(",")

  /** Calls `body` `perSecond` times a second for `time`, at even distances; a late call is made at once. */
  private def paced(perSecond: Double, time: FiniteDuration)(body: Long => Unit): Unit =
    val start = System.nanoTime()
    val gap   = 1e9 / perSecond
    var n     = 0L
    while n * gap < time.toNanos do
      val wait = start + (n * gap).toLong - System.nanoTime()
      if wait > 0 then Thread.sleep(wait / 1000000L, (wait % 1000000L).toInt)
      body(n)
      n += 1

  final private case class Measured(commits: Vector[Long], published: Long, received: Long)

  /** Commits beside `runs` streaming runs for `time`. */
  private def measure(
    store: PostgresCheckpointer,
    relay: LiveRelay,
    received: AtomicLong,
    runs: Int,
    commitsPerSecond: Int,
    time: FiniteDuration
  ): Measured =
    val samples = new ConcurrentLinkedQueue[Long]()
    val failed  = new ConcurrentLinkedQueue[Throwable]()
    val ready   = new CountDownLatch(1)
    val sent    = new AtomicLong()
    val before  = received.get
    val over    = new AtomicBoolean(false)

    def thread(body: => Unit): Thread = Thread.ofPlatform().daemon(true).start { () =>
      ready.await()
      try body
      catch case e: Throwable => failed.add(e): Unit
    }

    val committers = (0 until Committers).map { i =>
      val id    = ThreadId(s"bench-commit-$i-${System.nanoTime()}")
      val token = checked(store.claim(id, ClaimRequest(RunId("bench"), None, 5.minutes))).token
      thread {
        // so that the committers do not all commit at the same instant
        Thread.sleep(i * 1000L / commitsPerSecond)
        paced(commitsPerSecond.toDouble / Committers, time) { n =>
          val event =
            EventDraft("bench", None, None, None, Instant.now(), RunEvent.Custom("step", 1, ujson.Str("c" * 4000)))
          val began = System.nanoTime()
          checked(store.commit(id, Commit(token, None, Vector.empty, Vector(event))))
          // the first few open the pool's connections
          if n >= 5 then samples.add(System.nanoTime() - began): Unit
        }
      }
    }
    val origin = RelayOrigin.random()
    val streaming = Option.when(runs > 0)(thread {
      paced(runs.toDouble * FramesPerRun, time + 1.second) { n =>
        if !over.get then
          val event = LiveEvent("bench", "run", FencingToken(1), "task", "node", "text", 1, ujson.Str("d" * 400))
          relay.publish(
            RelayFrame.of(
              RelayBody(Streamed, None, FencingToken(1), origin, n, Instant.now(), 0, n, false, Vector(event))
            )
          )
          sent.incrementAndGet(): Unit
      }
    })
    ready.countDown()
    committers.foreach(_.join())
    over.set(true)
    streaming.foreach(_.join())
    // what is on its way still counts
    Thread.sleep(500)
    if !failed.isEmpty then throw failed.peek()
    Measured(samples.asScala.toVector, sent.get, received.get - before)

  private val Streamed = ThreadId("bench-streamed")

  private def report(round: Int, runs: Int, m: Measured, dropped: String): Unit =
    val sorted             = m.commits.sorted
    def ms(p: Int): Double = sorted(((p.toLong * sorted.size + 99L) / 100L).toInt - 1) / 1e6
    println(
      f"round=$round runs=$runs%3d frames/s=${runs * FramesPerRun}%4d commits=${sorted.size}%d " +
        f"p50=${ms(50)}%.2f ms p95=${ms(95)}%.2f ms p99=${ms(99)}%.2f ms published=${m.published} received=${m.received} dropped: $dropped"
    )

  def main(args: Array[String]): Unit =
    require(PgCheckpointerDb.enabled, "Set POSTGRES_TEST_ENABLED=true and use a disposable PostgreSQL database")
    require(args.length == 3, "Expected rounds, seconds a measurement, commits a second")
    val (rounds, time, commits) = (args(0).toInt, args(1).toInt.seconds, args(2).toInt)
    val schema                  = PgCheckpointerDb.freshSchema()
    val config                  = PostgresCheckpointerConfig(schema = schema)
    val keys                    = StaticKeySource(EncryptionKey.generate(KeyId("bench")))
    val drops                   = new Drops
    def relay(): LiveRelay = checked(
      PostgresLiveRelay.open(
        PgCheckpointerDb.jdbcUrl,
        PgCheckpointerDb.user,
        Secret(PgCheckpointerDb.password),
        RelayProtection.Sealed(keys),
        config,
        metrics = drops
      )
    )
    println(PgCheckpointerDb.scalar("SELECT version()")(_.getString(1)))
    println(s"wal_sync_method=${PgCheckpointerDb.scalar("SHOW wal_sync_method")(_.getString(1))}")
    releasing(PgCheckpointerDb.dropSchema(schema)) {
      val store        = PgCheckpointerDb.store(config, maxPoolSize = Committers)
      val (one, other) = (relay(), relay())
      releasing { one.close(); other.close(); store.close() } {
        val received = new AtomicLong()
        checked(other.subscribe(Streamed)(_ => received.incrementAndGet(): Unit)): Unit
        Thread.sleep(1000)
        measure(store, one, received, 10, commits, 3.seconds): Unit
        drops.take(): Unit
        // each load once a round, so that a slow minute of the machine falls on all of them
        for
          round <- 1 to rounds
          runs  <- Vector(0, 10, 50, 200)
        do report(round, runs, measure(store, one, received, runs, commits, time), drops.take())
      }
    }
