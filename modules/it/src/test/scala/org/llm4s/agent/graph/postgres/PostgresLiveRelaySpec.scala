package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.{ EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.*
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * `PostgresLiveRelay` over a real server (RFC 0015, section 8, slice R3), for what only a server can show: frames cross
 * between two relays, long and sealed ones too; a run on one machine reaches a subscription on another; a connection the
 * server ends is replaced; and the queue facts the relay relies on hold on the version these tests run against.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]].
 */
@Docker
class PostgresLiveRelaySpec extends AnyFlatSpec with Matchers with EitherValues with Eventually {

  implicit override def patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  private val route  = RelayRoute.of(ThreadId("customer-42"))
  private val thread = ThreadId("customer-42")

  import PgRelays.open

  private def frame(n: Int, text: String = ""): RelayFrame =
    RelayFrame(route, ujson.Obj("n" -> n, "events" -> ujson.Arr(0), "text" -> text))

  private def closing[A](relays: LiveRelay*)(body: => A): A =
    Using.resource(new AutoCloseable { def close(): Unit = relays.foreach(_.close()) })(_ => body)

  private def heardBy(relay: LiveRelay): CopyOnWriteArrayList[RelayFrame] = {
    val seen = new CopyOnWriteArrayList[RelayFrame]()
    relay.subscribe(thread)(f => seen.add(f): Unit).value
    seen
  }

  "A PostgresLiveRelay" should "carry frames, long ones too, to another process's relay on the schema and to no other schema's" in {
    val (one, other)   = (PgCheckpointerDb.freshSchema(), PgCheckpointerDb.freshSchema())
    val (a, b, beside) = (open(one), open(one), open(other))
    closing(a, b, beside) {
      val (atB, atOther) = (heardBy(b), heardBy(beside))
      eventually((PgRelays.over(b).listening, PgRelays.over(beside).listening) shouldBe (true, true))
      val sent = Vector(frame(1), frame(2, "\u65e5\u672c\u8a9e \ud83d\ude00 " * 5000), frame(3))
      sent.foreach(a.publish)
      eventually(atB.asScala.toVector.map(_.envelope) shouldBe sent.map(_.envelope))
      atOther.size shouldBe 0
    }
  }

  it should "show nothing of a sealed frame to a session that listens on the channel" in {
    val schema = PgCheckpointerDb.freshSchema()
    val keys   = StaticKeySource(EncryptionKey.generate(KeyId("default")))
    val (a, b) = (open(schema, RelayProtection.Sealed(keys)), open(schema, RelayProtection.Sealed(keys)))
    val reader = PgCheckpointerDb.connect()
    closing(a, b) {
      Using.resource(reader) { _ =>
        Using.resource(reader.createStatement())(
          _.execute(s"""LISTEN "${PostgresLiveRelay.channelFor(schema)}""""): Unit
        )
        val body = RelayBody(
          thread,
          None,
          FencingToken(1),
          RelayOrigin.random(),
          1,
          java.time.Instant.now(),
          0,
          0,
          false,
          Vector.empty
        )
        val atB  = heardBy(b)
        val pg   = reader.unwrap(classOf[org.postgresql.PGConnection])
        val seen = new CopyOnWriteArrayList[String]()
        // sent until it arrives: `b` may not listen yet
        eventually {
          a.publish(RelayFrame.of(body))
          Option(pg.getNotifications(200)).toVector.flatten.foreach(n => seen.add(n.getParameter))
          atB.size should be > 0
          seen.size should be > 0
        }
        atB.get(0).envelope("threadId").str shouldBe "customer-42"
        seen.forEach(payload => (payload should not).include("customer-42"))
      }
    }
  }

  it should "come back after the server ends its connections" in {
    val relay = open(PgCheckpointerDb.freshSchema())
    closing(relay) {
      val seen = heardBy(relay)
      val pg   = PgRelays.over(relay)
      eventually(pg.listening shouldBe true)
      relay.publish(frame(1))
      eventually(seen.size shouldBe 1)
      val (Some(listening), Some(sending)) = pg.pids: @unchecked
      Seq(listening, sending).foreach(pid => PgCheckpointerDb.execute(s"SELECT pg_terminate_backend($pid)"))
      eventually(pg.pids._1.exists(_ != listening) shouldBe true)
      // the first may be the one that finds the sending connection gone
      eventually {
        relay.publish(frame(2))
        seen.asScala.exists(_.envelope("n").num == 2) shouldBe true
      }
      pg.pids._2.get should not be sending
    }
  }

  it should "end its connections as soon as it is closed, not when a wait on one is over" in {
    val relay = open(PgCheckpointerDb.freshSchema())
    closing(relay) {
      val seen = heardBy(relay)
      val pg   = PgRelays.over(relay)
      eventually(pg.listening shouldBe true)
      relay.publish(frame(1))
      eventually(seen.size shouldBe 1)
      val (Some(listening), Some(sending)) = pg.pids: @unchecked
      val began                            = System.nanoTime()
      relay.close()
      eventually {
        PgCheckpointerDb.scalar(
          s"SELECT count(*) FROM pg_stat_activity WHERE pid IN ($listening, $sending)"
        )(_.getInt(1)) shouldBe 0
      }
      // the listener waits for `callTimeout`, 2 seconds here, at a time
      (System.nanoTime() - began).nanos should be < 1.second
    }
  }

  /**
   * One node that sends three texts, and commits once they are `relayed`. The relay may lose what it sends as a run
   * ends: a subscription holds the run's end for its live events only once one of them has come, and the sender may
   * still be connecting.
   */
  private def graph(relayed: => Boolean): CompiledGraph[Unit, Unit] = {
    val b = GraphBuilder("relayed", "v1")
    val node = b.node[Unit]("n") { (_, _, ctx) =>
      (1 to 3).foreach(n => ctx.progress("text", 1, ujson.Str(s"text $n")))
      eventually(relayed shouldBe true)
      ctx.emit("step", 1, ujson.Num(1))
      NodeResult.Continue(Command.empty)
    }
    b.compile(node)(_ => Right(())).value
  }

  /** Two runtimes, each with a store and a relay of its own over one schema, as two machines have them. */
  private def twoMachines(postgres: PostgresRelaySettings, drops: RelayDrops = new RelayDrops)(
    body: (GraphRuntime, GraphRuntime, String) => Unit
  ): Unit = {
    PgCheckpointerDb.require()
    val schema = PgCheckpointerDb.freshSchema()
    val config = PostgresCheckpointerConfig(schema = schema, callTimeout = 2.seconds)
    val keys   = StaticKeySource(EncryptionKey.generate(KeyId("default")))
    val stores = Vector.fill(2)(PgCheckpointerDb.store(config))
    val relays = Vector.fill(2)(
      PostgresLiveRelay
        .open(
          PgCheckpointerDb.jdbcUrl,
          PgCheckpointerDb.user,
          Secret(PgCheckpointerDb.password),
          RelayProtection.Sealed(keys),
          config,
          postgres = postgres,
          metrics = drops
        )
        .value
    )
    closing(relays*) {
      Using.resource(new AutoCloseable {
        def close(): Unit = {
          stores.foreach(_.close())
          PgCheckpointerDb.dropSchema(schema)
        }
      }) { _ =>
        val watch = WatchPolicy(pollInterval = 50.millis)
        val Vector(a, b) =
          stores.zip(relays).map((store, relay) => GraphRuntime(store, watch = watch, relay = relay)): @unchecked
        body(a, b, PostgresLiveRelay.channelFor(schema))
      }
    }
  }

  /**
   * Runs [[graph]] on `on`, its texts being `relayed` by what the subscription on `at` has seen; what that was given up
   * to the end of the run.
   */
  private def seenAt(at: GraphRuntime, on: GraphRuntime, channel: String, before: => Unit = ())(
    relayed: Vector[StreamEvent] => Boolean
  ): Vector[StreamEvent] = {
    val seen = new CopyOnWriteArrayList[StreamEvent]()
    val sub  = at.subscribe(thread)(e => seen.add(e): Unit).value
    Using.resource(new AutoCloseable { def close(): Unit = sub.cancel() }) { _ =>
      // what is sent before it listens is lost
      eventually {
        PgCheckpointerDb.scalar(
          s"""SELECT count(*) FROM pg_stat_activity WHERE state = 'idle' AND query = 'LISTEN "$channel"'"""
        )(_.getInt(1)) shouldBe 1
      }
      before
      val running = on.start(thread, graph(relayed(seen.asScala.toVector)), ()).value
      running.await().value shouldBe a[RunResult.Completed[?]]
      eventually(seen.asScala.exists {
        case StreamEvent.Durable(r) => r.event == RunEvent.RunCompleted
        case _                      => false
      } shouldBe true)
    }
    seen.asScala.toVector
  }

  private def texts(seen: Vector[StreamEvent]): Vector[String] = seen.collect { case StreamEvent.Live(e) =>
    e.payload.str
  }

  "A run on one machine" should "show its live events to a subscription on another, and none that somebody forged" in
    twoMachines(PostgresRelaySettings.default) { (a, b, channel) =>
      val forged = RelayPart.of(RelayFrame(route, ujson.Obj("n" -> 1, "events" -> ujson.Arr("forged")))).head.payload
      val seen = seenAt(
        at = b,
        on = a,
        channel = channel,
        before = PgCheckpointerDb.withConnection { c =>
          Using.resource(c.prepareStatement(ChangeNotifier.NotifySql)) { st =>
            st.setString(1, channel)
            st.setString(2, forged)
            st.execute(): Unit
          }
        }
      )(texts(_).size == 3)
      texts(seen) shouldBe Vector("text 1", "text 2", "text 3")
    }

  it should "commit and complete while the queue guard drops every one of its frames" in {
    // any use of the queue is over it, so a listener that stays in a transaction, with something queued, trips it
    PgCheckpointerDb.require()
    val holder = PgCheckpointerDb.connect()
    Using.resource(holder) { _ =>
      holder.setAutoCommit(false)
      Using.resource(holder.createStatement())(_.execute("LISTEN held"): Unit)
      holder.commit()
      Using.resource(holder.createStatement())(_.execute("SELECT 1"): Unit)
      PgCheckpointerDb.execute(
        "SELECT count(pg_notify('held', i || repeat('x', 7000))) FROM generate_series(1, 2000) i"
      )
      PgCheckpointerDb.scalar(RelaySender.UsageSql)(_.getDouble(1)) should be > 0.0
      val drops = new RelayDrops
      twoMachines(PostgresRelaySettings(queueGuard = Double.MinPositiveValue), drops) { (a, b, channel) =>
        texts(seenAt(at = b, on = a, channel = channel)(_ => drops.any)) shouldBe Vector.empty
        // by the guard, and not by a relay that never sent
        drops.take() should startWith("queue_guard=")
      }
    }
  }

  "PostgreSQL" should "refuse a payload of 8000 bytes and take the longest part a relay sends" in {
    PgCheckpointerDb.require()
    an[java.sql.SQLException] should be thrownBy PgCheckpointerDb.execute(s"SELECT pg_notify('c', repeat('x', 8000))")
    val longest = RelayPart.of(frame(1, "x" * 20000)).map(_.payload.length).max
    noException should be thrownBy PgCheckpointerDb.execute(s"SELECT pg_notify('c', repeat('x', $longest))")
    PgCheckpointerDb.scalar(RelaySender.UsageSql)(_.getDouble(1)) should ((be >= 0.0).and(be < 1.0))
  }
}
