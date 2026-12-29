package org.llm4s.agent.encryption

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.core.read.ListAppender
import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.{ AgentMetrics, RecordingMetrics }
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.time.Instant
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.{ Success, Try }

/** Slice R2 of RFC 0015 (#3458): what a relay's channel sees of a run, and what someone who can write to it can do. */
class EncryptingLiveRelaySpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val thread = ThreadId("order-42")
  private val acme   = TenantId("acme")
  private val oldKey = EncryptionKey.generate(KeyId("2026-11"))
  private val newKey = EncryptionKey.generate(KeyId("2026-12"))

  /** A channel anyone can read and write: it gives each frame to the subscribers of its route, on the caller's thread. */
  final private class Channel(override val metrics: MetricsCollector = MetricsCollector.noop) extends LiveRelay {
    val sent           = mutable.Buffer.empty[RelayFrame]
    private var takers = Vector.empty[(RelayRoute, RelayFrame => Unit)]
    var closed         = false
    val settings       = RelaySettings.default.withOutboundFrames(7)
    def publish(frame: RelayFrame): Unit = {
      sent += frame
      takers.filter(_._1 == frame.route).foreach(_._2(frame))
    }
    def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] = {
      val taker = RelayRoute.of(threadId) -> onFrame
      takers :+= taker
      Right(() => takers = takers.filterNot(_ eq taker))
    }
    def close(): Unit = closed = true
  }

  private def body(text: String, on: ThreadId = thread, tenant: Option[TenantId] = Some(acme)): RelayBody =
    RelayBody(
      on,
      tenant,
      FencingToken(5),
      RelayOrigin.random(),
      relaySeq = 1,
      Instant.parse("2026-12-23T10:00:00Z"),
      afterSeq = 3,
      firstIndex = 0,
      last = false,
      Vector(LiveEvent(on.value, "run-7", FencingToken(5), "t", "n", "agent.text_delta", 1, ujson.Obj("text" -> text)))
    )

  private class Fixture(
    keys: EncryptionKeySource = StaticKeySource(newKey),
    sealing: EncryptionSettings = EncryptionSettings()
  ) {
    val recorded = new RecordingMetrics
    val channel  = new Channel(recorded)
    val relay    = EncryptingLiveRelay(channel, keys, sealing)
    val seen     = mutable.Buffer.empty[RelayFrame]
    relay.subscribe(thread)(seen += _: Unit).value

    def bodies: Vector[RelayBody]             = seen.toVector.map(f => upickle.default.read[RelayBody](f.envelope))
    def refused: Double                       = recorded.count(AgentMetrics.RelayRejected, "seal")
    def unsent: Double                        = recorded.count(AgentMetrics.RelayDropped, "seal_failed")
    def sealedFrame(b: RelayBody): RelayFrame = { relay.publish(RelayFrame.of(b)); channel.sent.last }
  }

  "An EncryptingLiveRelay" should "carry a frame that says nothing, and give its subscribers what was published" in {
    val f    = new Fixture
    val sent = body("the secret answer")
    val wire = f.sealedFrame(sent)
    f.bodies shouldBe Vector(sent)
    f.refused shouldBe 0.0

    wire.route shouldBe RelayRoute.of(thread)
    PayloadCipher.sealedUnder(wire.envelope).value.value shouldBe KeyId("2026-12")
    val text = upickle.default.write(wire)
    Seq("secret", "order-42", "acme", "run-7", sent.origin.value, "2026-12-23", "afterSeq", "text_delta").foreach {
      word => (text should not).include(word)
    }
  }

  it should "refuse a frame with any part of its ciphertext changed" in {
    val f    = new Fixture
    val wire = f.sealedFrame(body("a"))
    f.seen.clear()
    val text = wire.envelope(PayloadCipher.Marker).str
    val from = text.lastIndexOf('.') + 1
    // the nonce, the ciphertext from end to end - every field of the body is under it - and the tag
    val places = from until text.length - 1 by 5
    places.foreach { i =>
      val other = if (text(i) == 'A') 'B' else 'A'
      f.channel.publish(wire.withEnvelope(ujson.Obj(PayloadCipher.Marker -> text.updated(i, other))))
    }
    f.seen shouldBe empty
    f.refused shouldBe places.size.toDouble
  }

  it should "refuse a frame forged in plain, wholly or beside a real one's ciphertext" in {
    val f    = new Fixture
    val wire = f.sealedFrame(body("a"))
    f.seen.clear()
    f.channel.publish(RelayFrame.of(body("forged")))
    val fields = Seq("afterSeq", "firstIndex", "origin", "relaySeq", "sentAt", "last", "tenantId", "threadId", "events")
    val plain  = RelayFrame.of(body("a")).envelope
    fields.foreach { field =>
      f.channel.publish(
        wire.withEnvelope(ujson.Obj(PayloadCipher.Marker -> wire.envelope(PayloadCipher.Marker), field -> plain(field)))
      )
    }
    f.channel.publish(wire.withEnvelope(ujson.Null))
    f.seen shouldBe empty
    f.refused shouldBe (fields.size + 2).toDouble
  }

  it should "refuse another thread's frame, and what the store sealed for this one" in {
    val f     = new Fixture
    val other = f.sealedFrame(body("theirs", on = ThreadId("order-43")))
    f.seen shouldBe empty
    f.refused shouldBe 0.0
    f.channel.publish(other.withRoute(RelayRoute.of(thread)))

    val stored = PayloadCipher
      .ofThread(thread, StaticKeySource(newKey), EncryptionSettings())
      .seal(newKey, Vector("write", "c1", "t1", "update", "0", "k"), RelayFrame.of(body("replayed")).envelope)
      .value
    f.channel.publish(RelayFrame(RelayRoute.of(thread), stored))
    f.seen shouldBe empty
    f.refused shouldBe 2.0
  }

  it should "seal for the place `relay` of the body's thread, which every build of this version opens" in {
    val sent = body("a")
    val wire = new Fixture().sealedFrame(sent)
    val open = PayloadCipher
      .ofThread(thread, StaticKeySource(newKey), EncryptionSettings())
      .open(Vector("relay"), wire.envelope)
    upickle.default.read[RelayBody](open.value) shouldBe sent
  }

  it should "count a frame whose key it does not have, and go on with those it does" in {
    val f       = new Fixture
    val foreign = EncryptingLiveRelay(f.channel, StaticKeySource(oldKey))
    noException should be thrownBy foreign.publish(RelayFrame.of(body("unreadable")))
    f.seen shouldBe empty
    f.refused shouldBe 1.0
    f.relay.publish(RelayFrame.of(body("readable")))
    f.bodies.map(_.events.head.payload("text").str) shouldBe Vector("readable")
  }

  it should "open what a retired key sealed, and seal with the current one" in {
    val f      = new Fixture(StaticKeySource(newKey).withRetiredKey(oldKey))
    val before = EncryptingLiveRelay(f.channel, StaticKeySource(oldKey))
    before.publish(RelayFrame.of(body("sealed before the rotation")))
    f.relay.publish(RelayFrame.of(body("and after")))
    f.bodies.map(_.events.head.payload("text").str) shouldBe Vector("sealed before the rotation", "and after")
    f.channel.sent.map(w => PayloadCipher.sealedUnder(w.envelope).value.value.value) shouldBe Seq("2026-11", "2026-12")
  }

  it should "seal under the tenant's own key, and send nothing for a tenant that has none" in {
    val f = new Fixture(StaticKeySource.tenantsOnly.withTenantKey(acme, newKey))
    f.relay.publish(RelayFrame.of(body("theirs")))
    PayloadCipher.sealedUnder(f.channel.sent.head.envelope).value.value shouldBe KeyId("2026-12")

    val two = body("nobody's", tenant = None)
    noException should be thrownBy f.relay.publish(RelayFrame.of(two.withEvents(two.events ++ two.events)))
    f.relay.publish(RelayFrame.of(body("globex's", tenant = Some(TenantId("globex")))))
    f.channel.sent should have size 1
    f.unsent shouldBe 3.0 // events
  }

  it should "send nothing, and throw nothing, when the key source throws or the frame is no body" in {
    var failing = true
    val source = new EncryptionKeySource {
      private def answer: Result[EncryptionKey] =
        if (failing) throw new IllegalStateException("the KMS is down") else Right(newKey)
      def current(tenantId: Option[TenantId]): Result[EncryptionKey] = answer
      def key(keyId: KeyId): Result[EncryptionKey]                   = answer
    }
    val f = new Fixture(source)
    noException should be thrownBy f.relay.publish(RelayFrame.of(body("a")))
    f.channel.sent shouldBe empty
    f.unsent shouldBe 1.0

    failing = false
    noException should be thrownBy f.relay.publish(
      RelayFrame(RelayRoute.of(thread), ujson.Obj("threadId" -> ujson.Null))
    )
    f.channel.sent shouldBe empty
    f.unsent shouldBe 2.0

    val wire = f.sealedFrame(body("b"))
    f.seen.clear()
    failing = true
    noException should be thrownBy f.channel.publish(wire)
    f.seen shouldBe empty
    f.refused shouldBe 1.0
  }

  it should "drop the frame, and keep the interrupt, when the key source is interrupted while it waits" in {
    var waits = true
    val source = new EncryptionKeySource {
      private def answer: Result[EncryptionKey] = {
        if (waits) Thread.sleep(60000)
        Right(newKey)
      }
      def current(tenantId: Option[TenantId]): Result[EncryptionKey] = answer
      def key(keyId: KeyId): Result[EncryptionKey]                   = answer
    }
    val f = new Fixture(source)
    // interrupted before it waits, so that the test does not
    Thread.currentThread().interrupt()
    val sending = Try(f.relay.publish(RelayFrame.of(body("a"))))
    Thread.interrupted() shouldBe true
    sending shouldBe Success(())
    f.channel.sent shouldBe empty
    f.unsent shouldBe 1.0

    waits = false
    val wire = f.sealedFrame(body("b"))
    f.seen.clear()
    waits = true
    Thread.currentThread().interrupt()
    val receiving = Try(f.channel.publish(wire))
    Thread.interrupted() shouldBe true
    receiving shouldBe Success(())
    f.seen shouldBe empty
    f.refused shouldBe 1.0
  }

  it should "take a frame in plain only with plaintext reads on, and never send one" in {
    val f = new Fixture(sealing = EncryptionSettings(plaintextReads = true))
    f.channel.publish(RelayFrame.of(body("from a runtime not switched on yet")))
    f.bodies.map(_.events.head.payload("text").str) shouldBe Vector("from a runtime not switched on yet")
    PayloadCipher.envelope(f.sealedFrame(body("b")).envelope) should not be empty
  }

  it should "refuse a plain frame nested without end, never overflowing the relay's thread" in {
    val f        = new Fixture(sealing = EncryptionSettings(plaintextReads = true))
    val envelope = RelayFrame.of(body("a")).envelope
    envelope("events")(0)("payload") = (1 to 20000).foldLeft[ujson.Value](ujson.Num(1))((inner, _) => ujson.Arr(inner))
    noException should be thrownBy f.channel.publish(RelayFrame(RelayRoute.of(thread), envelope))
    f.seen shouldBe empty
    f.refused shouldBe 1.0
  }

  /** What the relay logs on this thread while `run` runs, at DEBUG and above. */
  private def logged(run: => Unit): Vector[(Level, String)] = {
    val logger   = LoggerFactory.getLogger(classOf[LiveRelay]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    val previous = logger.getLevel
    appender.start()
    logger.setLevel(Level.DEBUG)
    logger.addAppender(appender)
    try run
    finally {
      logger.detachAppender(appender)
      logger.setLevel(previous)
      appender.stop()
    }
    appender
      .synchronized(appender.list.asScala.toVector)
      .filter(_.getThreadName == Thread.currentThread.getName)
      .map(e => e.getLevel -> e.getFormattedMessage)
  }

  it should "warn of each kind of failure once an hour at most, and never with the text of an event" in {
    var now     = 0L
    val channel = new Channel()
    val keys    = StaticKeySource.tenantsOnly.withTenantKey(acme, newKey)
    val relay   = new EncryptingLiveRelay(channel, keys, EncryptionSettings(), () => now)
    relay.subscribe(thread)(_ => ()).value
    def unsent(): Unit  = relay.publish(RelayFrame.of(body("a secret", tenant = None)))
    def refused(): Unit = channel.publish(RelayFrame.of(body("a secret")))

    val lines = logged {
      unsent(); refused(); unsent(); refused()
      now += EncryptingLiveRelay.WarnAgainAfter.toNanos - 1
      unsent(); refused()
      now += 1
      unsent(); refused()
    }
    val (sending, receiving) = lines.partition(_._2.contains("not sent"))
    sending.map(_._1) shouldBe Vector(Level.WARN, Level.DEBUG, Level.DEBUG, Level.WARN)
    receiving.map(_._1) shouldBe Vector(Level.WARN, Level.DEBUG, Level.DEBUG, Level.WARN)
    lines.foreach(_._2 should not include "secret")
  }

  it should "be its inner relay in everything else" in {
    val f = new Fixture
    f.relay.settings shouldBe f.channel.settings
    f.relay.metrics shouldBe f.recorded
    f.relay.inner shouldBe f.channel
    val more = mutable.Buffer.empty[RelayFrame]
    val sub  = f.relay.subscribe(thread)(more += _: Unit).value
    sub.cancel()
    f.relay.publish(RelayFrame.of(body("a")))
    more shouldBe empty
    f.seen should have size 1
    f.relay.close()
    f.channel.closed shouldBe true
  }
}
