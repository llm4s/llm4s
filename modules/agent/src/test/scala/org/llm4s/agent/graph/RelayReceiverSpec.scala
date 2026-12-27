package org.llm4s.agent.graph

import org.llm4s.agent.AgentId
import org.llm4s.agent.delegation.ChildRef
import org.llm4s.agent.events.TaskStarted
import org.llm4s.agent.metrics.{ AgentMetrics, RecordingMetrics, RelayMetrics }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, ZoneOffset }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.concurrent.duration.*

/**
 * What one subscription takes of the frames a relay brings (RFC 0015, sections 5 to 7), checked frame by frame. The
 * expected values come from the RFC: a frame's events are given once the durable events before `afterSeq` are, lost
 * events are a `LiveGap` of their count, and a frame is refused when it is sent twice, too old, another tenant's, of a
 * claim that lost the thread, or of a run that has ended.
 */
class RelayReceiverSpec extends AnyFlatSpec with Matchers:

  private val Thread = ThreadId("relayed")
  private val Mine   = RelayOrigin.random()
  private val Theirs = RelayOrigin.random()

  final private class MovableClock(start: Instant) extends Clock:
    val now                                              = new AtomicReference(start)
    def getZone                                          = ZoneOffset.UTC
    override def withZone(zone: java.time.ZoneId): Clock = this
    def instant(): Instant                               = now.get

  private class Fixture(
    tenant: Option[Option[String]] = None,
    settings: RelaySettings = RelaySettings.default,
    nested: Boolean = false
  ):
    val clock    = MovableClock(Instant.parse("2026-12-22T00:00:00Z"))
    val recorded = new RecordingMetrics
    val wakes    = new AtomicInteger()
    val receiver =
      new RelayReceiver(
        Thread,
        tenant,
        Mine,
        settings,
        new RelayMetrics(recorded),
        clock,
        nested,
        () => wakes.incrementAndGet(): Unit
      )

    def event(token: Long, text: String): LiveEvent =
      LiveEvent(Thread.value, "r", FencingToken(token), "t", "n", "agent.text_delta", 1, ujson.Obj("text" -> text))

    def body(
      token: Long,
      relaySeq: Long,
      afterSeq: Long,
      firstIndex: Long,
      texts: Seq[String],
      last: Boolean = false,
      tenantId: Option[TenantId] = None,
      origin: RelayOrigin = Theirs
    ): RelayBody =
      RelayBody(
        Thread,
        tenantId,
        FencingToken(token),
        origin,
        relaySeq,
        clock.instant(),
        afterSeq,
        firstIndex,
        last,
        texts.map(event(token, _)).toVector
      )

    def offer(body: RelayBody): Unit = receiver.offer(RelayFrame.of(body))

    def record(seq: Long, token: Long, event: RunEvent = RunEvent.TaskCompleted): EventRecord =
      EventRecord(Thread.value, seq, "r", FencingToken(token), None, None, None, clock.instant(), event)

    def delivered(seq: Long, token: Long, event: RunEvent = RunEvent.TaskCompleted): Unit =
      receiver.delivered(record(seq, token, event))

    def texts(events: Vector[StreamEvent]): Vector[String] = events.map {
      case StreamEvent.Live(e)      => e.payload("text").str
      case StreamEvent.LiveGap(n)   => s"gap $n"
      case StreamEvent.Nested(_, e) => s"nested $e"
      case other                    => other.toString
    }

    def rejected(reason: String): Double = recorded.count(AgentMetrics.RelayRejected, reason)
    def dropped(reason: String): Double  = recorded.count(AgentMetrics.RelayDropped, reason)

  "A relay's receiver" should "give a frame's events once the durable event it was begun after is delivered" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 1, afterSeq = 3, firstIndex = 0, Seq("a", "b")))
    f.receiver.arrived shouldBe true
    f.receiver.next(2) shouldBe empty
    f.receiver.arrived shouldBe false
    f.texts(f.receiver.next(3)) shouldBe Vector("a", "b")
    f.receiver.next(3) shouldBe empty
    f.recorded.count(AgentMetrics.RelayReceived) shouldBe 2.0
  }

  it should "keep a late frame's events, in order, behind the durable events that passed it" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.offer(f.body(5, 2, 1, 1, Seq("b")))
    f.texts(f.receiver.next(9)) shouldBe Vector("a", "b")
  }

  it should "tell of the events lost before a frame as a gap of their count, capped at Int.MaxValue" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, firstIndex = 3, Seq("d")))
    f.offer(f.body(5, 2, 1, firstIndex = 4, Seq("e")))
    f.offer(f.body(5, 4, 1, firstIndex = 7, Seq("h")))
    f.texts(f.receiver.next(1)) shouldBe Vector("gap 3", "d", "e", "gap 2", "h")
    f.offer(f.body(5, 5, 1, firstIndex = Long.MaxValue - 1, Seq("z")))
    f.texts(f.receiver.next(1)) shouldBe Vector(s"gap ${Int.MaxValue}", "z")
  }

  it should "show an event once when a frame begins before the last one ended" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a", "b")))
    f.offer(f.body(5, 2, 1, 1, Seq("b", "c")))
    f.texts(f.receiver.next(1)) shouldBe Vector("a", "b", "c")
  }

  it should "refuse a frame sent again, or one older than the last of its claim" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 2, 1, 0, Seq("a")))
    f.offer(f.body(5, 2, 1, 0, Seq("a")))
    f.offer(f.body(5, 1, 1, 0, Seq("x")))
    f.texts(f.receiver.next(1)) shouldBe Vector("a")
    f.rejected("replay") shouldBe 2.0
  }

  it should "refuse a frame of a claim below the highest delivered, which only a durable event raises" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.delivered(2, 6)
    f.offer(f.body(5, 1, 1, 0, Seq("lost run")))
    // a forged claim far above the thread's does not silence the thread's own
    f.offer(f.body(1000, 1, 0, 0, Seq("forged")))
    f.offer(f.body(6, 1, 2, 0, Seq("current")))
    f.texts(f.receiver.next(2)) shouldBe Vector("forged", "current")
    f.rejected("superseded") shouldBe 1.0
    // a waiting frame is judged again when its place comes
    f.offer(f.body(6, 2, 3, 1, Seq("late")))
    f.receiver.next(2) shouldBe empty
    f.delivered(3, 7)
    f.receiver.next(3) shouldBe empty
    f.rejected("superseded") shouldBe 2.0
  }

  it should "drop every frame of a run whose terminal event was delivered, counting its events, with no gap" in {
    val f = Fixture()
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.texts(f.receiver.next(1)) shouldBe Vector("a")
    f.delivered(2, 5, RunEvent.RunCompleted)
    f.offer(f.body(5, 2, 1, 4, Seq("late", "later"), last = true))
    f.receiver.next(2) shouldBe empty
    f.dropped("hold_expired") shouldBe 2.0
  }

  it should "hold a run's terminal event for its last frame only once a frame of the run was taken" in {
    val f   = Fixture()
    val end = f.record(3, 5, RunEvent.RunCompleted)
    f.delivered(1, 5)
    f.receiver.awaits(end) shouldBe false
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.receiver.next(1)
    f.receiver.awaits(end) shouldBe true
    f.receiver.awaits(f.record(3, 5)) shouldBe false
    f.offer(f.body(5, 2, 1, 1, Seq.empty, last = true))
    f.receiver.next(2) shouldBe empty
    f.receiver.awaits(end) shouldBe false
    // an accepted frame whose place has not come counts too
    f.offer(f.body(6, 1, 9, 0, Seq("b")))
    f.receiver.next(2)
    f.receiver.awaits(f.record(4, 6, RunEvent.RunSuspended(Vector.empty))) shouldBe true
  }

  it should "not hold a run's terminal event for a last frame it had no room for" in {
    val f   = Fixture(settings = RelaySettings.default.withOutboundFrames(1))
    val end = f.record(3, 5, RunEvent.RunCompleted)
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.offer(f.body(5, 2, 1, 1, Seq("b")))
    f.texts(f.receiver.next(1)) shouldBe Vector("a")
    f.receiver.awaits(end) shouldBe true // one was lost, but the last may still come
    f.offer(f.body(5, 3, 1, 2, Seq("c")))
    val before = f.wakes.get
    f.offer(f.body(5, 4, 1, 3, Seq.empty, last = true))
    f.wakes.get shouldBe before + 1 // whoever holds the terminal event is to look again
    f.texts(f.receiver.next(1)) shouldBe Vector("gap 1", "c")
    f.receiver.awaits(end) shouldBe false
  }

  it should "refuse a frame sent more than maxAge from its clock, either way" in {
    val f = Fixture(settings = RelaySettings.default.withMaxAge(30.seconds))
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("old")).withSentAt(f.clock.instant().minusSeconds(31)))
    f.offer(f.body(5, 2, 1, 0, Seq("ahead")).withSentAt(f.clock.instant().plusSeconds(31)))
    f.offer(f.body(5, 3, 1, 0, Seq("fine")).withSentAt(f.clock.instant().minusSeconds(29)))
    f.texts(f.receiver.next(1)) shouldBe Vector("fine")
    f.rejected("stale") shouldBe 2.0
  }

  it should "let go of a frame whose place never comes once it is older than maxAge" in {
    val f = Fixture(settings = RelaySettings.default.withMaxAge(30.seconds))
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1000, 0, Seq("never")))
    f.receiver.next(1) shouldBe empty
    f.clock.now.set(f.clock.instant().plusSeconds(31))
    f.receiver.next(1) shouldBe empty
    f.receiver.next(1000) shouldBe empty
    f.rejected("stale") shouldBe 1.0
  }

  it should "not let the time its listener takes age a frame" in new Fixture {
    delivered(1, 1)
    offer(body(1, 1, afterSeq = 2, firstIndex = 0, Seq("late")))
    receiver.calling()
    clock.now.updateAndGet(_.plusSeconds(60)) // the listener takes a minute over an event
    receiver.returned()
    receiver.next(1) shouldBe empty
    clock.now.updateAndGet(_.plusSeconds(29))
    receiver.next(1) shouldBe empty
    rejected("stale") shouldBe 0.0

    clock.now.updateAndGet(_.plusSeconds(2))
    receiver.next(1) shouldBe empty
    rejected("stale") shouldBe 1.0
  }

  it should "let go of forged frames that fill its queue, however often its listener is called" in
    new Fixture(settings = RelaySettings.default.withOutboundFrames(2)) {
      delivered(1, 1)
      Seq(1L, 2L).foreach(n => offer(body(1, n, afterSeq = 1000, firstIndex = 0, Seq("forged"))))
      receiver.next(1) shouldBe empty
      offer(body(1, 3, afterSeq = 1, firstIndex = 0, Seq("no room")))
      dropped("inbox_full") shouldBe 1.0

      clock.now.updateAndGet(_.plusSeconds(31)) // nothing to do for longer than maxAge, then one more event
      receiver.calling()
      receiver.returned()
      delivered(2, 1)
      receiver.next(2) shouldBe empty
      rejected("stale") shouldBe 2.0
      offer(body(1, 4, afterSeq = 2, firstIndex = 0, Seq("real")))
      texts(receiver.next(2)) shouldBe Vector("real")
    }

  it should "keep a frame when the clock is set back while it waits" in new Fixture {
    delivered(1, 1)
    receiver.calling()
    receiver.returned()
    clock.now.updateAndGet(_.minusSeconds(60))
    offer(body(1, 1, afterSeq = 2, firstIndex = 0, Seq("kept")))
    receiver.next(1) shouldBe empty
    delivered(2, 1)
    texts(receiver.next(2)) shouldBe Vector("kept")
  }

  it should "refuse another tenant's frame, and take any for a subscription with no tenant scope" in {
    val scoped = Fixture(tenant = Some(Some("acme")))
    scoped.delivered(1, 5)
    scoped.offer(scoped.body(5, 1, 1, 0, Seq("other"), tenantId = Some(TenantId("globex"))))
    scoped.offer(scoped.body(5, 2, 1, 0, Seq("none")))
    scoped.offer(scoped.body(5, 3, 1, 0, Seq("mine"), tenantId = Some(TenantId("acme"))))
    scoped.texts(scoped.receiver.next(1)) shouldBe Vector("mine")
    scoped.rejected("tenant") shouldBe 2.0
    val untenanted = Fixture(tenant = Some(None))
    untenanted.delivered(1, 5)
    untenanted.offer(untenanted.body(5, 1, 1, 0, Seq("x"), tenantId = Some(TenantId("acme"))))
    untenanted.receiver.next(1) shouldBe empty
    val any = Fixture()
    any.delivered(1, 5)
    any.offer(any.body(5, 1, 1, 0, Seq("x"), tenantId = Some(TenantId("acme"))))
    any.texts(any.receiver.next(1)) shouldBe Vector("x")
  }

  it should "refuse a frame it cannot read, of another thread, or whose events are of another claim or thread" in {
    val f = Fixture()
    f.delivered(1, 5)
    val good = f.body(5, 1, 1, 0, Seq("a"))
    f.receiver.offer(RelayFrame(RelayRoute.of(Thread), ujson.Str("sealed")))
    f.receiver.offer(RelayFrame(RelayRoute.of(Thread), ujson.Obj("threadId" -> Thread.value)))
    f.offer(good.withThreadId(ThreadId("other")))
    f.offer(good.withEvents(Vector(f.event(4, "a"))))
    f.offer(good.withEvents(Vector(f.event(5, "a").withThreadId("other"))))
    f.offer(good.withFirstIndex(-1))
    // nested deeper than anything a run sends: refused, never a stack overflow
    val deep = (1 to 20000).foldLeft[ujson.Value](ujson.Num(1))((inner, _) => ujson.Arr(inner))
    // built by hand: writing it would overflow the test's own stack
    val envelope = upickle.default.writeJs(good)
    envelope("events")(0)("payload") = deep
    f.receiver.offer(RelayFrame(RelayRoute.of(Thread), envelope))
    f.receiver.next(1) shouldBe empty
    f.rejected("seal") shouldBe 7.0
    f.offer(good)
    f.texts(f.receiver.next(1)) shouldBe Vector("a")
  }

  it should "drop its own runtime's frames at once, and count what it has no room for" in {
    val f = Fixture(settings = RelaySettings.default.withOutboundFrames(2))
    f.offer(f.body(5, 1, 0, 0, Seq("own"), origin = Mine))
    f.receiver.arrived shouldBe false
    f.offer(f.body(5, 1, 0, 0, Seq("a")))
    f.offer(f.body(5, 2, 0, 1, Seq("b")))
    f.offer(f.body(5, 3, 0, 2, Seq("c", "d")))
    f.dropped("inbox_full") shouldBe 2.0
    f.delivered(1, 5)
    f.texts(f.receiver.next(1)) shouldBe Vector("a", "b")
    f.offer(f.body(5, 4, 0, 4, Seq("e")))
    f.texts(f.receiver.next(1)) shouldBe Vector("gap 2", "e")
  }

  it should "tell of the events it had no room for before the end of their run, when no later frame did" in {
    val f = Fixture(settings = RelaySettings.default.withOutboundFrames(2))
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.offer(f.body(5, 2, 1, 1, Seq("b")))
    f.offer(f.body(5, 3, 1, 2, Seq("c", "d")))
    f.offer(f.body(5, 4, 1, 4, Seq("e"), last = true))
    f.texts(f.receiver.next(1)) shouldBe Vector("a", "b")
    f.receiver.lostBefore(f.record(2, 5)) shouldBe None // not the end
    f.receiver.lostBefore(f.record(3, 5, RunEvent.RunCompleted)) shouldBe Some(StreamEvent.LiveGap(3))
    f.delivered(3, 5, RunEvent.RunCompleted)
    f.receiver.lostBefore(f.record(3, 5, RunEvent.RunCompleted)) shouldBe None
  }

  it should "not tell of them again at the end when a later frame has" in {
    val f = Fixture(settings = RelaySettings.default.withOutboundFrames(1))
    f.delivered(1, 5)
    f.offer(f.body(5, 1, 1, 0, Seq("a")))
    f.offer(f.body(5, 2, 1, 1, Seq("b", "c")))
    f.texts(f.receiver.next(1)) shouldBe Vector("a")
    f.offer(f.body(5, 3, 1, 3, Seq("d"), last = true))
    f.texts(f.receiver.next(1)) shouldBe Vector("gap 2", "d")
    f.receiver.lostBefore(f.record(2, 5, RunEvent.RunCompleted)) shouldBe None
  }

  it should "not tell of a frame it would have refused, nor lose count for forged claims" in {
    val f = Fixture(tenant = Some(Some("acme")), settings = RelaySettings.default.withOutboundFrames(1))
    def acme(token: Long, relaySeq: Long, firstIndex: Long) =
      f.body(token, relaySeq, 1, firstIndex, Seq("x"), tenantId = Some(TenantId("acme")))
    val end = f.record(2, 5, RunEvent.RunCompleted)
    f.delivered(1, 5)
    f.offer(acme(5, 1, 0))
    f.offer(acme(5, 2, 1000).withTenantId(TenantId("other")))
    f.offer(acme(5, 2, 1000).withTenantId(None))
    f.offer(acme(5, 2, 1000).withSentAt(f.clock.instant().minusSeconds(31)))
    f.offer(acme(5, 2, 1000).withThreadId(ThreadId("another")))
    f.offer(acme(4, 2, 1000))
    f.offer(acme(6, 2, 1000))
    f.receiver.offer(RelayFrame(RelayRoute.of(Thread), ujson.Str("sealed")))
    f.offer(acme(5, 2, 1000).withEvents(Vector(f.event(6, "of another claim"))))
    f.offer(acme(5, 2, 1000).withEvents(Vector(f.event(5, "of another thread").withThreadId("another"))))
    val unreadable = RelayFrame.of(acme(5, 2, 1000))
    unreadable.envelope("events") = ujson.Arr(1, 2, 3)
    f.receiver.offer(unreadable)
    f.texts(f.receiver.next(1)) shouldBe Vector("x")
    f.receiver.lostBefore(end) shouldBe None

    f.offer(acme(5, 2, 1)) // takes the one place
    f.offer(acme(5, 3, 2))
    // far above the thread's claim, and below it
    ((100L to 300L) ++ (-200L to 4L)).foreach(token => f.offer(acme(token, 1, 1000)))
    f.texts(f.receiver.next(1)) shouldBe Vector("x")
    f.receiver.lostBefore(end) shouldBe Some(StreamEvent.LiveGap(1))
  }

  it should "refuse a frame with a null where a value belongs, whether it has room for it or not" in {
    val nulls = Vector("events" -> ujson.Null, "events" -> ujson.Arr(ujson.Null)) ++
      Vector("sentAt", "threadId", "token", "origin").map(_ -> ujson.Null)
    val inEvent = Vector("threadId", "runId", "token", "taskId", "nodeId", "name")
    def frames(f: Fixture) =
      nulls.map { (name, value) =>
        val frame = RelayFrame.of(f.body(5, 2, 1, 1000, Seq("x")))
        frame.envelope(name) = value
        frame
      } ++ inEvent.map { name =>
        val frame = RelayFrame.of(f.body(5, 2, 1, 1000, Seq("x")))
        frame.envelope("events")(0)(name) = ujson.Null
        frame
      } :+ RelayFrame(RelayRoute.of(Thread), ujson.Null)

    val roomy = Fixture()
    roomy.delivered(1, 5)
    frames(roomy).foreach(roomy.receiver.offer)
    roomy.receiver.next(1) shouldBe empty
    roomy.rejected("seal") shouldBe nulls.size + inEvent.size + 1.0

    val full = Fixture(settings = RelaySettings.default.withOutboundFrames(1))
    full.delivered(1, 5)
    full.offer(full.body(5, 1, 1, 0, Seq("a")))
    frames(full).foreach(full.receiver.offer)
    full.texts(full.receiver.next(1)) shouldBe Vector("a")
    full.receiver.lostBefore(full.record(2, 5, RunEvent.RunCompleted)) shouldBe None
  }

  it should "show a nested subscriber a child's start that names no child, and tell of none" in {
    Seq(ujson.Null, ujson.Obj("child" -> ujson.Null), ujson.Str("no child")).foreach { payload =>
      val f = Fixture(nested = true)
      f.delivered(1, 5)
      val started = f.event(5, "").withName("agent.task_started").withPayload(payload)
      f.offer(f.body(5, 1, 1, 0, Seq.empty).withEvents(Vector(started)))
      f.receiver.next(1) shouldBe Vector(StreamEvent.Live(started))
    }
  }

  it should "tell a nested subscriber that a relayed child's live events are not sent to it" in {
    val child = ChildRef(ThreadId("relayed/~task/c/1"), RunId("c"), AgentId.unsafe("c"), None, 1)
    def started(f: Fixture) =
      f.event(5, "")
        .withName("agent.task_started")
        .withPayload(upickle.default.writeJs(TaskStarted(child)))
    Seq(true -> 2, false -> 1).foreach { (nested, shown) =>
      val f = Fixture(nested = nested)
      f.delivered(1, 5)
      f.offer(f.body(5, 1, 1, 0, Seq.empty).withEvents(Vector(started(f))))
      val events = f.receiver.next(1)
      events should have size shown
      if nested then events.last shouldBe StreamEvent.Nested(child, StreamEvent.LiveGap(0))
    }
  }

  it should "know where it stands only once a durable event is delivered" in {
    val f = Fixture()
    f.receiver.placed shouldBe false
    f.delivered(4, 5, RunEvent.RunCompleted)
    f.receiver.placed shouldBe true
    f.offer(f.body(5, 1, 0, 0, Seq("after its end"), last = true))
    f.receiver.next(4) shouldBe empty
    f.dropped("hold_expired") shouldBe 1.0
  }
