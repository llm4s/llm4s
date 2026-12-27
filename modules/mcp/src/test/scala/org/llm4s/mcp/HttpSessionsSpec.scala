package org.llm4s.mcp

import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReferenceArray }
import scala.jdk.CollectionConverters._

/** When a session of the Streamable HTTP transport is ended on the server (#4285). */
class HttpSessionsSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private class Fixture {
    val asked                    = new ConcurrentLinkedQueue[String]()
    var onEnd: String => Boolean = _ => true
    val sessions = new HttpSessions(id => {
      asked.add(id): Unit
      onEnd(id)
    })
    def ended: Seq[String]      = asked.asScala.toSeq
    def open(id: String): Unit  = { sessions.open(Some(id)); sessions.endReplaced() }
    def current: Option[String] = sessions.using(_.map(_.id))
    def lose(): Unit            = sessions.using(_.foreach(sessions.lost))
  }

  "A session that another replaces" should "be ended, once, and the current one with the transport" in {
    val f = new Fixture
    f.current shouldBe None
    f.open("a")
    f.current shouldBe Some("a")
    f.ended shouldBe empty
    f.open("b")
    f.current shouldBe Some("b")
    f.ended shouldBe Seq("a")
    f.sessions.endReplaced()
    f.sessions.endAll()
    f.sessions.endAll()
    f.current shouldBe None
    f.ended shouldBe Seq("a", "b")
  }

  it should "be ended only once the last request on it is done" in {
    val f = new Fixture
    f.open("a")
    f.sessions.using { _ =>
      f.sessions.using { _ =>
        f.open("b")
        f.current shouldBe Some("b")
        f.ended shouldBe empty
      }
      f.ended shouldBe empty
    }
    f.ended shouldBe Seq("a")
  }

  it should "be ended also when the request on it throws, or when the server gives no session in its place" in {
    val f = new Fixture
    f.open("a")
    an[IllegalStateException] should be thrownBy f.sessions.using { _ =>
      f.sessions.open(None)
      f.sessions.endReplaced()
      throw new IllegalStateException("the request")
    }
    f.current shouldBe None
    f.ended shouldBe Seq("a")
  }

  // a call that was cancelled returns at once, whatever the server or the key provider takes for this
  it should "not be ended by an interrupted thread, but by the next request that is done" in {
    val f = new Fixture
    f.open("a")
    f.sessions.using { _ =>
      f.open("b")
      Thread.currentThread().interrupt()
    }
    val ended = f.ended
    Thread.interrupted() shouldBe true
    ended shouldBe empty
    f.current shouldBe Some("b")
    f.ended shouldBe Seq("a")
  }

  it should "be tried again when the server could not be asked" in {
    val f = new Fixture
    f.open("a")
    f.onEnd = _ => false
    f.open("b")
    f.onEnd = _ => true
    f.ended shouldBe Seq("a")
    f.current shouldBe Some("b")
    f.ended shouldBe Seq("a", "a")
    f.current shouldBe Some("b")
    f.ended shouldBe Seq("a", "a")
  }

  it should "not be ended when the server has said it lost it, before or after it was replaced" in {
    val f = new Fixture
    f.open("a")
    f.lose()
    f.open("b")
    f.sessions.using { b =>
      f.open("c")
      b.foreach(f.sessions.lost)
    }
    f.sessions.endAll()
    f.ended shouldBe Seq("c")
  }

  "A session whose id the server gives again" should "be the one it was, with the requests that run on it" in {
    val f = new Fixture
    f.open("a")
    f.sessions.using { _ =>
      f.open("a")
      f.open("b")
      f.ended shouldBe empty // one is still running on the first of the two
      f.open("a")
      f.ended shouldBe Seq("b")
    }
    f.current shouldBe Some("a")
    f.ended shouldBe Seq("b")
    f.sessions.endAll()
    f.ended shouldBe Seq("b", "a")
  }

  it should "be the current one also when it was just about to be ended" in {
    val f = new Fixture
    f.open("a")
    f.onEnd = _ => { f.sessions.open(Some("a")); false }
    f.open("b")
    f.onEnd = _ => true
    f.current shouldBe Some("a")
    f.ended shouldBe Seq("a", "b") // asked for once, in vain, and then the one it replaced
  }

  it should "no longer count as lost" in {
    val f = new Fixture
    f.open("a")
    f.lose()
    f.open("a")
    f.open("b")
    f.ended shouldBe Seq("a")
  }

  "Closing the transport" should "end every session at once, also one with a request on it and one said to be lost" in {
    val f = new Fixture
    f.open("a")
    f.sessions.using { _ =>
      f.open("b")
      f.lose() // by a 404 that may not have been the server's own
      f.sessions.endAll()
      f.ended.toSet shouldBe Set("a", "b")
    }
    f.ended should have size 2
  }

  // the caller of the close may close its HTTP client next, while the other thread has yet to send its DELETE
  it should "ask for a session itself that another thread is only about to ask for" in {
    val f = new Fixture
    f.open("a")
    f.onEnd = id => {
      if (id == "a" && f.ended == Seq("a")) f.sessions.endAll()
      true
    }
    f.open("b")
    f.ended shouldBe Seq("a", "a", "b")
  }

  it should "ask itself also when another close is only about to" in {
    val f = new Fixture
    f.open("a")
    f.onEnd = _ => { if (f.ended.size == 1) f.sessions.endAll(); true }
    f.sessions.endAll()
    f.ended shouldBe Seq("a", "a")
  }

  it should "be the last to ask" in {
    val f = new Fixture
    f.open("a")
    f.onEnd = _ => { if (f.ended.size == 1) f.sessions.endAll(); false }
    f.open("b")
    val asked = f.ended
    f.sessions.endReplaced()
    f.sessions.endReplaced()
    f.ended shouldBe asked
  }

  "Requests beside handshakes" should "never see their session ended, and leave none that was not" in {
    val opened  = 2000
    val running = new AtomicReferenceArray[AtomicInteger](Array.fill(opened + 1)(new AtomicInteger()))
    val early   = new AtomicInteger()
    val calls   = new AtomicInteger()
    val asked   = new ConcurrentLinkedQueue[String]()
    val sessions = new HttpSessions(id => {
      if (running.get(id.toInt).get > 0) early.incrementAndGet(): Unit
      asked.add(id)
    })
    sessions.open(Some("0"))
    @volatile var done = false
    val callers = (1 to 8).map { _ =>
      Thread.ofPlatform().daemon().start { () =>
        while (!done) sessions.using(_.foreach { session =>
          val here = running.get(session.id.toInt)
          here.incrementAndGet()
          Thread.`yield`()
          here.decrementAndGet()
          calls.incrementAndGet(): Unit
        })
      }
    }
    (1 to opened).foreach { i =>
      // so that handshakes and calls really run beside each other
      val before = calls.get
      while (calls.get == before && !Thread.currentThread().isInterrupted) Thread.onSpinWait()
      sessions.open(Some(i.toString))
      sessions.endReplaced()
    }
    done = true
    callers.foreach(_.join(10000))
    sessions.endAll()
    early.get shouldBe 0
    asked.asScala.toSeq.map(_.toInt).sorted shouldBe (0 to opened)
  }
}
