package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.{ EncryptingLiveRelay, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.AgentMetrics
import org.llm4s.error.ValidationError
import org.llm4s.metrics.{ Metric, MetricsCollector, Outcome }
import org.llm4s.security.Secret
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.EitherValues

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{ ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * What a relay over PostgreSQL does beyond the relay contract (RFC 0015, section 8, slice R3), over a fake server: it
 * drops and counts what it cannot send and never waits for it, leaves a crowded notification queue alone, comes back
 * after a lost connection, and notices that nothing it sends arrives.
 */
class PostgresLiveRelaySpec extends AnyFlatSpec with Matchers with EitherValues with Eventually {

  implicit override def patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(5, Millis))

  private val thread = ThreadId("customer-42")
  private val route  = RelayRoute.of(thread)

  /** Frame `n`, which holds `events` events and `text`. */
  private def frame(n: Int, events: Int = 1, text: String = ""): RelayFrame =
    RelayFrame(
      route,
      ujson.Obj("n" -> n, "events" -> ujson.Arr.from(Vector.fill(events)(ujson.Num(0))), "text" -> text)
    )

  private class Counted extends MetricsCollector {
    private val counts = new ConcurrentHashMap[(String, Seq[String]), Double]()
    override def observeRequest(p: String, m: String, o: Outcome, d: FiniteDuration): Unit = ()
    override def addTokens(p: String, m: String, i: Long, o: Long): Unit                   = ()
    override def recordCost(p: String, m: String, c: Double): Unit                         = ()
    override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit =
      counts.merge(metric.name -> labels, amount, (a, b) => a + b): Unit
    private val gauges = new ConcurrentHashMap[(String, Seq[String]), Double]()
    override def set(metric: Metric.Gauge, labels: Seq[String], value: Double): Unit =
      gauges.put(metric.name -> labels, value): Unit

    /** How many frames wait in the relay, as last recorded. */
    def waiting: Option[Double] = Option(gauges.get(AgentMetrics.RelayOutbound.name -> Seq("transport")))
    def of(metric: Metric.Counter, labels: String*): Double = counts.getOrDefault(metric.name -> labels, 0.0)
    def dropped(reason: String): Double                     = of(AgentMetrics.RelayDropped, reason)
  }

  /** Relays over one server, whose clock moves only when it is told to. */
  final private class Fixture(val metrics: Counted = new Counted) extends AutoCloseable {
    val server         = new FakePostgres
    private val clock  = new AtomicLong(0)
    private val relays = new CopyOnWriteArrayList[PostgresLiveRelay]()

    def pass(time: FiniteDuration): Unit = clock.addAndGet(time.toNanos): Unit

    def relay(
      settings: RelaySettings = RelaySettings.default,
      callTimeout: FiniteDuration = 5.seconds
    ): PostgresLiveRelay = {
      val made = new PostgresLiveRelay(
        "chan",
        _ => server.connect(),
        callTimeout,
        settings,
        PostgresRelaySettings.default,
        metrics,
        () => clock.get
      )
      relays.add(made)
      made
    }

    /** What `relay` gives a subscriber, from when it listens. */
    def heardBy(relay: PostgresLiveRelay): () => Vector[Int] = {
      val seen = new CopyOnWriteArrayList[RelayFrame]()
      relay.subscribe(thread)(f => seen.add(f): Unit).value
      eventually(relay.listening shouldBe true)
      () => seen.asScala.toVector.map(_.envelope("n").num.toInt)
    }

    def close(): Unit = relays.forEach(_.close())
  }

  private def over(body: Fixture => Unit): Unit = over(new Fixture)(body)

  private def over(fixture: Fixture)(body: Fixture => Unit): Unit = Using.resource(fixture)(body)

  "A relay" should "bring a frame to every relay on the channel, its own included" in over { f =>
    val (a, b)     = (f.relay(), f.relay())
    val (atA, atB) = (f.heardBy(a), f.heardBy(b))
    a.publish(frame(1))
    eventually((atA(), atB()) shouldBe (Vector(1), Vector(1)))
    b.publish(frame(2))
    eventually((atA(), atB()) shouldBe (Vector(1, 2), Vector(1, 2)))
  }

  it should "open no connection before it is used, and two once it is" in over { f =>
    val relay = f.relay()
    f.server.attempts.get shouldBe 0
    relay.publish(frame(1))
    eventually(f.server.open shouldBe 2)
    eventually(f.server.payloads.size shouldBe 1)
    f.server.attempts.get shouldBe 2
  }

  it should "send a long frame in parts, in order, each short enough for a notification" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    relay.publish(frame(1, text = "x" * 50000))
    relay.publish(frame(2))
    eventually(heard() shouldBe Vector(1, 2))
    val parts = f.server.payloads.asScala.toVector.map(RelayPart.parse(_).get)
    parts.init.map(_.index) shouldBe (1 to 8)
    parts.init.map(_.group).distinct should have size 1
  }

  /** `relay`, sending a first frame that waits, with what is published in `body` behind it until this returns. */
  private def behind(f: Fixture, relay: PostgresLiveRelay)(body: => Unit): Unit = {
    val gate = new CountDownLatch(1)
    f.server.hold = Some(gate)
    relay.publish(frame(1))
    eventually(relay.pids._2.isDefined shouldBe true)
    // taken from the queue, so that nothing of `body` goes with it
    Thread.sleep(50)
    body
    f.server.hold = None
    gate.countDown()
  }

  "Frames that wait while another is sent" should "go together in one transaction, in order" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    behind(f, relay)((2 to 50).foreach(n => relay.publish(frame(n))))
    eventually(heard() shouldBe (1 to 50).toVector)
    f.server.transactions.asScala.toVector shouldBe Vector(1, 49)
  }

  it should "go in as many transactions as keep each short" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    // the 100th takes 8 notifications, and is not divided between two transactions
    behind(f, relay)((2 to 700).foreach(n => relay.publish(frame(n, text = if n == 100 then "x" * 50000 else ""))))
    eventually(heard() shouldBe (1 to 700).toVector)
    val sizes = f.server.transactions.asScala.toVector
    sizes.sum shouldBe 707
    sizes.max should be <= RelaySender.MaxParts
    sizes.size shouldBe 4
  }

  it should "each be counted when their transaction fails, and the next go out" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    behind(f, relay) {
      (2 to 4).foreach(n => relay.publish(frame(n, events = 3)))
      f.server.refusing = true
    }
    // the one that waited fails too
    eventually(f.metrics.dropped("send_failed") shouldBe 10.0)
    f.server.refusing = false
    f.pass(1.second)
    relay.publish(frame(5))
    eventually(heard() shouldBe Vector(5))
  }

  "A relay with no room" should "drop the frame, count its events, and not wait" in over { f =>
    val gate = new CountDownLatch(1)
    f.server.hold = Some(gate)
    val relay = f.relay(RelaySettings.default.withOutboundFrames(2))
    val heard = f.heardBy(relay)
    relay.publish(frame(1))
    // the first is being sent, and waits in no queue
    eventually(relay.pids._2.isDefined shouldBe true)
    Thread.sleep(50)
    val began = System.nanoTime()
    (2 to 5).foreach(n => relay.publish(frame(n, events = 3)))
    (System.nanoTime() - began).nanos should be < 1.second
    // counted by a thread of the relay's own, so perhaps not yet when `publish` returns
    eventually(f.metrics.dropped("outbound_full") shouldBe 6.0)
    gate.countDown()
    eventually(heard() shouldBe Vector(1, 2, 3))
  }

  "A relay whose NOTIFY hangs" should "show how many frames wait behind it, and none once they are sent" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    behind(f, relay) {
      (2 to 6).foreach(n => relay.publish(frame(n)))
      eventually(f.metrics.waiting shouldBe Some(5.0))
    }
    eventually(heard() shouldBe (1 to 6).toVector)
    eventually(f.metrics.waiting shouldBe Some(0.0))
  }

  it should "show none once it is closed" in over { f =>
    val relay = f.relay(callTimeout = 1.minute)
    f.server.hold = Some(new CountDownLatch(1))
    relay.publish(frame(1))
    eventually(relay.pids._2.isDefined shouldBe true)
    // taken from the queue, so that the others wait behind it
    Thread.sleep(50)
    (2 to 4).foreach(n => relay.publish(frame(n)))
    eventually(f.metrics.waiting shouldBe Some(3.0))
    relay.close()
    eventually(f.metrics.waiting shouldBe Some(0.0))
  }

  it should "not make whoever publishes wait for a slow metrics collector" in {
    val stuck = new CountDownLatch(1)
    val slow = new Counted {
      override def set(metric: Metric.Gauge, labels: Seq[String], value: Double): Unit = {
        stuck.await(20, TimeUnit.SECONDS)
        super.set(metric, labels, value)
      }
      override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit = {
        stuck.await(20, TimeUnit.SECONDS)
        super.increment(metric, labels, amount)
      }
    }
    over(new Fixture(slow)) { f =>
      val relay = f.relay()
      val heard = f.heardBy(relay)
      val began = System.nanoTime()
      (1 to 5).foreach(n => relay.publish(frame(n)))
      (System.nanoTime() - began).nanos should be < 5.seconds
      eventually(heard() shouldBe (1 to 5).toVector)
      // one that is refused for lack of room is counted, and that is not waited for either
      val full  = f.relay(RelaySettings.default.withOutboundFrames(1))
      val again = System.nanoTime()
      behind(f, full)((6 to 8).foreach(n => full.publish(frame(n))))
      (System.nanoTime() - again).nanos should be < 5.seconds
      stuck.countDown()
      eventually(slow.waiting shouldBe Some(0.0))
      eventually(slow.dropped("outbound_full") shouldBe 2.0)
    }
  }

  "A relay given a frame that ends its sending thread" should "send the ones after it, over another connection" in over {
    f =>
      val relay = f.relay()
      val heard = f.heardBy(relay)
      relay.publish(frame(1))
      eventually(heard() shouldBe Vector(1))
      val first = relay.pids._2.get
      // too deep to write: a StackOverflowError, which no `Try` catches. A runtime never sends one (RelayPublisher)
      val deep = (1 to 200000).foldLeft[ujson.Value](ujson.Num(0))((v, _) => ujson.Arr(v))
      relay.publish(RelayFrame(route, ujson.Obj("n" -> 2, "events" -> ujson.Arr(0), "text" -> deep)))
      eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
      // the next to be offered starts the sending again
      eventually {
        relay.publish(frame(3))
        heard().lastOption shouldBe Some(3)
      }
      relay.pids._2.get should not be first
      eventually(f.server.open shouldBe 2)
      f.metrics.dropped("send_failed") shouldBe 1.0
  }

  it should "show that none wait once it was the last" in over { f =>
    val relay = f.relay()
    val deep  = (1 to 200000).foldLeft[ujson.Value](ujson.Num(0))((v, _) => ujson.Arr(v))
    behind(f, relay) {
      relay.publish(RelayFrame(route, ujson.Obj("n" -> 2, "events" -> ujson.Arr(0), "text" -> deep)))
      eventually(f.metrics.waiting shouldBe Some(1.0))
    }
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    eventually(f.metrics.waiting shouldBe Some(0.0))
  }

  "A relay whose metrics collector cannot be linked" should "go on sending" in {
    // a jar built against another version of the interface, say: no `Try` catches it
    val broken = new Counted {
      override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit =
        throw new NoSuchMethodError("increment")
    }
    over(new Fixture(broken)) { f =>
      val relay = f.relay()
      val heard = f.heardBy(relay)
      f.server.refusing = true
      relay.publish(frame(1))
      eventually(f.server.attempts.get should be >= 2)
      Thread.sleep(100)
      f.server.refusing = false
      f.pass(1.second)
      eventually {
        relay.publish(frame(2))
        heard().lastOption shouldBe Some(2)
      }
    }
  }

  "A relay given such a frame" should "send what waited behind it, with nothing more offered" in over { f =>
    val relay = f.relay(RelaySettings.default.withOutboundFrames(2))
    val heard = f.heardBy(relay)
    val deep  = (1 to 200000).foldLeft[ujson.Value](ujson.Num(0))((v, _) => ujson.Arr(v))
    // the queue is full when the thread ends
    behind(f, relay) {
      relay.publish(RelayFrame(route, ujson.Obj("n" -> 2, "events" -> ujson.Arr(0), "text" -> deep)))
      relay.publish(frame(3))
    }
    eventually(heard() shouldBe Vector(1, 3))
  }

  it should "count every frame it drops, however they come between two recordings" in over { f =>
    // its `NOTIFY` is held for as long as the frames take
    val relay = f.relay(RelaySettings.default.withOutboundFrames(1), callTimeout = 1.minute)
    val many  = 50000
    behind(f, relay) {
      relay.publish(frame(2))
      (1 to many).foreach(_ => relay.publish(frame(3)))
      eventually(f.metrics.dropped("outbound_full") shouldBe many.toDouble)
    }
  }

  "A relay that cannot connect" should "drop and count, trying again only after its backoff" in over { f =>
    val relay = f.relay()
    f.heardBy(relay)
    val before = f.server.attempts.get
    f.server.down = true
    (1 to 20).foreach(n => relay.publish(frame(n, events = 2)))
    eventually(f.metrics.dropped("send_failed") shouldBe 40.0)
    // the clock stands still, so the one attempt is the last
    f.server.attempts.get - before shouldBe 1
    f.pass(100.millis)
    relay.publish(frame(21))
    eventually(f.metrics.dropped("send_failed") shouldBe 41.0)
    f.server.attempts.get - before shouldBe 2
    // twice as long now
    f.pass(100.millis)
    relay.publish(frame(22))
    eventually(f.metrics.dropped("send_failed") shouldBe 42.0)
    f.server.attempts.get - before shouldBe 2
  }

  it should "send again once it can" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    f.server.down = true
    relay.publish(frame(1))
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    f.server.down = false
    f.pass(100.millis)
    relay.publish(frame(2))
    eventually(heard() shouldBe Vector(2))
  }

  "A relay whose server takes connections and no NOTIFY" should "wait longer before each next one" in over { f =>
    val relay = f.relay()
    f.heardBy(relay)
    val before   = f.server.attempts.get
    def attempts = f.server.attempts.get - before
    var sent     = 0
    def send(): Unit = {
      sent += 1
      relay.publish(frame(sent))
      eventually(f.metrics.dropped("send_failed") shouldBe sent.toDouble)
    }
    f.server.refusing = true
    send()
    attempts shouldBe 1
    f.pass(100.millis)
    send()
    attempts shouldBe 2
    // 200 ms this time
    f.pass(100.millis)
    send()
    attempts shouldBe 2
    f.pass(100.millis)
    send()
    attempts shouldBe 3
    // and once one has gone out, 100 ms again
    f.server.refusing = false
    f.pass(400.millis)
    relay.publish(frame(sent + 1))
    eventually(f.server.payloads.size shouldBe 1)
    attempts shouldBe 4
    f.server.refusing = true
    send()
    f.pass(100.millis)
    send()
    attempts shouldBe 5
  }

  "A relay whose sending connection is lost" should "lose the frame it was sending and go on over another" in over {
    f =>
      val relay = f.relay()
      val heard = f.heardBy(relay)
      relay.publish(frame(1))
      eventually(heard() shouldBe Vector(1))
      val first = relay.pids._2.get
      f.server.kill(first)
      relay.publish(frame(2))
      eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
      f.pass(100.millis)
      relay.publish(frame(3))
      eventually(heard() shouldBe Vector(1, 3))
      relay.pids._2.get should not be first
  }

  "A relay whose NOTIFY never returns" should "give it up after the call timeout, and send the next" in over { f =>
    val relay = f.relay(callTimeout = 200.millis)
    val heard = f.heardBy(relay)
    f.server.hold = Some(new CountDownLatch(1))
    relay.publish(frame(1))
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    f.server.hold = None
    f.pass(1.second)
    relay.publish(frame(2))
    eventually(heard() shouldBe Vector(2))
  }

  "A relay whose listening connection is lost" should "listen again over another" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    val first = relay.pids._1.get
    f.server.kill(first)
    eventually(relay.pids._1.exists(_ != first) shouldBe true)
    relay.publish(frame(1))
    eventually(heard() shouldBe Vector(1))
  }

  "A relay over a crowded notification queue" should "send nothing until it has emptied, asking once a second" in over {
    f =>
      val relay = f.relay()
      val heard = f.heardBy(relay)
      f.server.usage = 0.26
      (1 to 10).foreach(n => relay.publish(frame(n, events = 2)))
      eventually(f.metrics.dropped("queue_guard") shouldBe 20.0)
      f.server.payloads.size shouldBe 0
      f.server.usageReads.get shouldBe 1
      f.server.usage = 0.25
      f.pass(999.millis)
      relay.publish(frame(11))
      eventually(f.metrics.dropped("queue_guard") shouldBe 21.0)
      f.server.usageReads.get shouldBe 1
      f.pass(1.milli)
      relay.publish(frame(12))
      eventually(heard() shouldBe Vector(12))
      f.server.usageReads.get shouldBe 2
  }

  "A relay that hears none of its own frames" should "count it after silenceWarn, and once a minute while it lasts" in
    over { f =>
      f.server.pooled = true
      val relay = f.relay()
      f.heardBy(relay)
      def silent = f.metrics.of(AgentMetrics.RelaySilent)
      def sent(n: Int): Unit = {
        relay.publish(frame(n))
        eventually(f.server.payloads.size shouldBe n)
      }
      sent(1)
      f.pass(59.seconds)
      sent(2)
      silent shouldBe 0.0
      f.pass(1.second)
      sent(3)
      silent shouldBe 1.0
      f.pass(59.seconds)
      sent(4)
      silent shouldBe 1.0
      f.pass(1.second)
      sent(5)
      silent shouldBe 2.0
    }

  "A relay that hears its own frames" should "not be called silent, however long it had nothing to send" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    (1 to 5).foreach { n =>
      relay.publish(frame(n))
      eventually(heard() should have size n)
      f.pass(10.minutes)
    }
    f.metrics.of(AgentMetrics.RelaySilent) shouldBe 0.0
  }

  it should "not be called silent for what it could not send" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    f.server.refusing = true
    relay.publish(frame(1))
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    f.server.refusing = false
    f.pass(10.minutes)
    relay.publish(frame(2))
    eventually(heard() shouldBe Vector(2))
    f.metrics.of(AgentMetrics.RelaySilent) shouldBe 0.0
  }

  "A relay that hears nothing" should "not start counting again when it fails before it sends" in over { f =>
    f.server.pooled = true
    val relay = f.relay()
    f.heardBy(relay)
    relay.publish(frame(1))
    eventually(f.server.payloads.size shouldBe 1)
    f.pass(30.seconds)
    f.server.usageFails = true
    relay.publish(frame(2))
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    f.server.usageFails = false
    f.pass(30.seconds)
    relay.publish(frame(3))
    eventually(f.metrics.of(AgentMetrics.RelaySilent) shouldBe 1.0)
  }

  it should "not start counting again for a later frame that could not be sent" in over { f =>
    f.server.pooled = true
    val relay = f.relay()
    f.heardBy(relay)
    relay.publish(frame(1))
    eventually(f.server.payloads.size shouldBe 1)
    f.pass(30.seconds)
    f.server.refusing = true
    relay.publish(frame(2))
    eventually(f.metrics.dropped("send_failed") shouldBe 1.0)
    f.server.refusing = false
    f.pass(30.seconds)
    relay.publish(frame(3))
    eventually(f.metrics.of(AgentMetrics.RelaySilent) shouldBe 1.0)
  }

  "A relay that hears its own frames" should "also be told apart from one that hears only others" in over { f =>
    val relay = f.relay()
    f.heardBy(relay)
    f.server.pooled = true
    relay.publish(frame(1))
    eventually(f.server.payloads.size shouldBe 1)
    f.server.pooled = false
    f.server.notify("chan", RelayPart.of(frame(99)).head.payload)
    f.server.pooled = true
    f.pass(1.minute)
    relay.publish(frame(2))
    eventually(f.metrics.of(AgentMetrics.RelaySilent) shouldBe 1.0)
  }

  "What is not a relay's frame" should "be passed over, and one that is no JSON counted" in over { f =>
    val relay = f.relay()
    val heard = f.heardBy(relay)
    val group = "0123456789abcdef"
    Seq("", "hello", s"2:${route.value}:$group:1:1:{}", s"1:${route.value}:$group:2:1:{}")
      .foreach(f.server.notify("chan", _))
    f.server.notify("chan", s"1:${route.value}:$group:1:1:{not json")
    f.server.notify("chan", RelayPart.of(frame(7)).head.payload)
    eventually(heard() shouldBe Vector(7))
    f.metrics.of(AgentMetrics.RelayRejected, "seal") shouldBe 1.0
  }

  "close" should "close both connections, drop what waits, and send and subscribe no more" in over { f =>
    // longer than this test waits, so that it is `close` that ends the NOTIFY, and not the call timeout
    val relay = f.relay(callTimeout = 1.minute)
    f.heardBy(relay)
    f.server.hold = Some(new CountDownLatch(1))
    (1 to 3).foreach(n => relay.publish(frame(n)))
    eventually(f.server.open shouldBe 2)
    relay.close()
    eventually(f.server.open shouldBe 0)
    relay.publish(frame(4))
    relay.subscribe(thread)(_ => ()).isLeft shouldBe true
    Thread.sleep(100)
    f.server.payloads.size shouldBe 0
    f.server.open shouldBe 0
  }

  "open" should "refuse a URL that is not PostgreSQL's, without repeating it" in {
    val refused =
      PostgresLiveRelay.open("jdbc:mysql://h/db?password=hunter2", "u", Secret("p"), RelayProtection.Plaintext)
    refused.left.value shouldBe a[ValidationError]
    (refused.left.value.message should not).include("hunter2")
  }

  it should "refuse a URL that holds a login, or that the driver cannot read, without a word of it in a log" in {
    val logged = new CopyOnWriteArrayList[String]()
    val driver = java.util.logging.Logger.getLogger("org.postgresql")
    val handler = new java.util.logging.Handler {
      def publish(record: java.util.logging.LogRecord): Unit =
        logged.add(new java.util.logging.SimpleFormatter().formatMessage(record)): Unit
      def flush(): Unit = ()
      def close(): Unit = ()
    }
    driver.addHandler(handler)
    Using.resource(new AutoCloseable { def close(): Unit = driver.removeHandler(handler) }) { _ =>
      Seq(
        "//localhost/db?password=hunter2",
        "//localhost/db?user=u&Password=hunter2",
        "//localhost/db?user=u:hunter2",
        "//localhost?user=u&password=hunter2",
        "//localhost/db?sslmode=require?password=hunter2",
        "//host:notaport/db?password=hunter2",
        "//u:hunter2@localhost/db",
        "//u:hunter2@localhost?ssl=true",
        "//u:hunter/2@localhost/db",
        "//u:1/hunter2@localhost/db",
        "//u:hunter?2@localhost/db",
        "//u:hunter2%40localhost/db",
        "u:hunter2@localhost",
        "//localhost/db;password=hunter2"
      ).foreach { url =>
        val opened = PostgresLiveRelay.open(s"jdbc:postgresql:$url", "u", Secret("p"), RelayProtection.Plaintext)
        withClue(url) {
          opened.left.value shouldBe a[ValidationError]
          (opened.left.value.message should not).include("hunter")
        }
      }
      logged.asScala.filter(_.contains("hunter")) shouldBe empty
    }
  }

  it should "take the URLs the driver does" in
    Seq(
      "//localhost:1/db",
      "//localhost:1/",
      "//docs_db:1,h2.example.com:1/db?targetServerType=primary",
      "//[::1]:1/db",
      "db",
      "//localhost:1/a@b",
      "//password-db.internal:1/passwords?ApplicationName=password-reset&requireAuth=password",
      "//localhost:1/db?sslmode=verify-full&sslrootcert=/etc/ca.pem&sslkey=/k&sslpassword=k"
    ).foreach { url =>
      val opened = PostgresLiveRelay.open(s"jdbc:postgresql:$url", "u", Secret("p"), RelayProtection.Plaintext)
      withClue(s"$url: ")(opened.isRight shouldBe true)
      opened.foreach(_.close())
    }

  it should "seal the frames unless it was told they may be read" in {
    val keys = StaticKeySource(EncryptionKey.generate(KeyId("default")))
    def opened(protection: RelayProtection) =
      PostgresLiveRelay.open("jdbc:postgresql://localhost:1/none", "u", Secret("p"), protection).value
    val sealing = opened(RelayProtection.Sealed(keys))
    val plain   = opened(RelayProtection.Plaintext)
    Using.resource(new AutoCloseable { def close(): Unit = Seq(sealing, plain).foreach(_.close()) }) { _ =>
      sealing shouldBe a[EncryptingLiveRelay]
      plain shouldBe a[PostgresLiveRelay]
    }
  }

  "The channel" should "be the schema's own, in PostgreSQL's 63 characters" in {
    PostgresLiveRelay.channelFor("llm4s") shouldBe "llm4s_live_llm4s"
    val long = PostgresLiveRelay.channelFor("a" * 63)
    long.length should be <= 63
    long should not be PostgresLiveRelay.channelFor("b" * 63)
  }
}
