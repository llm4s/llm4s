package org.llm4s.agent.testkit

import org.llm4s.agent.graph.*
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The contract every [[org.llm4s.agent.graph.LiveRelay LiveRelay]] must meet (RFC 0015, section 1), as a ScalaTest
 * suite. Mix it into a spec and implement [[newRelay]]:
 *
 * {{{
 * class InMemoryLiveRelayContractSpec extends AnyFlatSpec with LiveRelayContract:
 *   protected def newRelay(settings: RelaySettings): LiveRelay = new InMemoryLiveRelay(settings)
 * }}}
 *
 * The cases are the ones `LiveRelay`'s Scaladoc states: a frame reaches every live subscription of its route once, and
 * none of another route; one publisher's frames arrive in the order it published them; `onFrame` is not called once
 * `cancel` has returned, which waits for a call that is running; `publish` returns at once and never throws, also while a
 * subscriber blocks and once the relay is closed; and a subscriber that throws costs no other subscriber its frames. A
 * relay delivers on a thread of its own, so the cases wait for what they expect, up to [[patience]].
 */
trait LiveRelayContract extends AnyFlatSpecLike with Matchers with EitherValues with Eventually:

  /** A relay for one case, with `settings`; closed when the case ends. */
  protected def newRelay(settings: RelaySettings): LiveRelay

  /** How long a frame may take to arrive. */
  protected def patience: FiniteDuration = 10.seconds

  implicit override def patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(patience.toSeconds, Seconds))

  private val threads = new AtomicInteger()

  private def thread(): ThreadId = ThreadId(s"contract-relay-${threads.incrementAndGet()}")

  /** One publisher: the frames it makes all name it, as a relay may order frames by who sent them. */
  final private class Publisher:
    private val origin = RelayOrigin.random()

    def frame(threadId: ThreadId, n: Long): RelayFrame =
      RelayFrame.of(
        RelayBody(
          threadId,
          None,
          FencingToken(1),
          origin,
          n,
          java.time.Instant.now(),
          0,
          n,
          false,
          Vector.empty
        )
      )

  private def nOf(frame: RelayFrame): Long = frame.envelope("relaySeq").num.toLong

  /** Runs a case with a relay of its own and one publisher. */
  private def withRelay(settings: RelaySettings = RelaySettings.default)(body: (LiveRelay, Publisher) => Unit): Unit =
    val relay = newRelay(settings)
    scala.util.Using.resource(new AutoCloseable { def close(): Unit = relay.close() })(_ => body(relay, Publisher()))

  /** Records what reaches it, in order. */
  final private class Received extends (RelayFrame => Unit):
    private val frames                 = new CopyOnWriteArrayList[RelayFrame]()
    def apply(frame: RelayFrame): Unit = frames.add(frame): Unit
    def ns: Vector[Long]               = frames.asScala.toVector.map(nOf)

  "A LiveRelay" should "give a frame to every live subscription of its route once, and to no other route's" in
    withRelay() { (relay, publisher) =>
      val (one, other)      = (thread(), thread())
      val (a, b, elsewhere) = (Received(), Received(), Received())
      val subs = Vector(relay.subscribe(one)(a), relay.subscribe(one)(b), relay.subscribe(other)(elsewhere))
      subs.foreach(_.isRight shouldBe true)
      relay.settings shouldBe relay.settings
      relay.publish(publisher.frame(one, 1))
      eventually {
        a.ns shouldBe Vector(1L)
        b.ns shouldBe Vector(1L)
      }
      Thread.sleep(100)
      (a.ns, b.ns, elsewhere.ns) shouldBe (Vector(1L), Vector(1L), Vector.empty)
      subs.foreach(_.value.cancel())
    }

  it should "keep one publisher's frames in the order it published them" in
    withRelay() { (relay, publisher) =>
      val one  = thread()
      val seen = Received()
      val sub  = relay.subscribe(one)(seen).value
      (1L to 200L).foreach(n => relay.publish(publisher.frame(one, n)))
      eventually(seen.ns.size shouldBe 200)
      seen.ns shouldBe (1L to 200L).toVector
      sub.cancel()
    }

  it should "call onFrame no more once cancel has returned" in
    withRelay() { (relay, publisher) =>
      val one       = thread()
      val cancelled = new AtomicBoolean(false)
      val late      = new AtomicInteger()
      val calls     = new AtomicInteger()
      val sub = relay
        .subscribe(one) { _ =>
          calls.incrementAndGet()
          if cancelled.get then late.incrementAndGet(): Unit
        }
        .value
      val sender = Thread.ofVirtual().start(() => (1L to 5000L).foreach(n => relay.publish(publisher.frame(one, n))))
      eventually(calls.get should be > 0)
      sub.cancel()
      cancelled.set(true)
      sender.join(java.time.Duration.ofSeconds(patience.toSeconds))
      Thread.sleep(200)
      late.get shouldBe 0
    }

  it should "wait, in cancel, for an onFrame that is running" in
    withRelay() { (relay, publisher) =>
      val one      = thread()
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val returned = new AtomicBoolean(false)
      val sub = relay
        .subscribe(one) { _ =>
          entered.countDown()
          release.await(patience.toSeconds, TimeUnit.SECONDS): Unit
        }
        .value
      scala.util.Using.resource(new AutoCloseable { def close(): Unit = release.countDown() }) { _ =>
        relay.publish(publisher.frame(one, 1))
        entered.await(patience.toSeconds, TimeUnit.SECONDS) shouldBe true
        val cancelling = Thread.ofVirtual().start { () =>
          sub.cancel(); returned.set(true)
        }
        cancelling.join(java.time.Duration.ofMillis(300)) shouldBe false
        returned.get shouldBe false
      }
      eventually(returned.get shouldBe true)
    }

  it should "return at once from publish, never throwing, while a subscriber blocks or the relay is closed" in
    withRelay(RelaySettings.default.withOutboundFrames(4)) { (relay, publisher) =>
      val one   = thread()
      val stuck = new CountDownLatch(1)
      val sub   = relay.subscribe(one)(_ => stuck.await(patience.toSeconds, TimeUnit.SECONDS): Unit).value
      val began = System.nanoTime()
      noException should be thrownBy (1L to 100L).foreach(n => relay.publish(publisher.frame(one, n)))
      (System.nanoTime() - began).nanos should be < 2.seconds
      stuck.countDown()
      sub.cancel()
      relay.close()
      noException should be thrownBy relay.publish(publisher.frame(one, 101))
    }

  it should "cost no other subscriber its frames when one throws" in
    withRelay() { (relay, publisher) =>
      val one     = thread()
      val seen    = Received()
      val failing = relay.subscribe(one)(_ => throw new IllegalStateException("subscriber")).value
      val sub     = relay.subscribe(one)(seen).value
      relay.publish(publisher.frame(one, 1))
      relay.publish(publisher.frame(one, 2))
      eventually(seen.ns shouldBe Vector(1L, 2L))
      failing.cancel()
      sub.cancel()
    }
