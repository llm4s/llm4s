package org.llm4s.agent.graph

import org.llm4s.agent.encryption.{
  EncryptingLiveRelay,
  EncryptionError,
  EncryptionKey,
  EncryptionKeySource,
  KeyId,
  StaticKeySource
}
import org.llm4s.agent.graph.GraphTestSupport.*
import org.llm4s.agent.metrics.{ AgentMetrics, RecordingMetrics }
import org.llm4s.config.RuntimeConfigLoader
import org.llm4s.error.ConfigurationError
import org.llm4s.metrics.Metric
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.llm4s.util.Hex
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }
import pureconfig.ConfigSource

import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ ConcurrentLinkedQueue, CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * Slice R1 of RFC 0015 (#3458): two runtimes over one store and one relay. A run on one sends its live events, and a
 * subscription on the other gets them, placed after the durable events committed before each was sent, with lost ones
 * counted, the run's terminal event last, and nothing of a run after its end. The expected values come from the RFC
 * (sections 3 to 6), not from the code; the rules for one frame at a time are in `RelayReceiverSpec`.
 */
class LiveRelaySpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with Eventually:
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  private val threads               = new AtomicInteger()
  private def newThread(): ThreadId = ThreadId(s"relay-${threads.incrementAndGet()}")

  /** A relay that records what is published through it, and drops or holds back the frames a test picks. */
  final private class Gated(inner: LiveRelay) extends LiveRelay:
    val published                            = new CopyOnWriteArrayList[RelayBody]()
    @volatile var drop: RelayBody => Boolean = _ => false
    @volatile var hold: RelayBody => Boolean = _ => false
    private val held                         = new ConcurrentLinkedQueue[RelayFrame]()
    // the frames given on to the relay, by route, and each subscription's count of them since it was made
    private val forwarded = new java.util.concurrent.ConcurrentHashMap[RelayRoute, AtomicInteger]()
    private val receivers = new CopyOnWriteArrayList[(RelayRoute, Int, AtomicInteger)]()
    private def sent(route: RelayRoute): AtomicInteger = forwarded.computeIfAbsent(route, _ => new AtomicInteger())
    private def forward(frame: RelayFrame): Unit =
      sent(frame.route).incrementAndGet()
      inner.publish(frame)

    /** Whether every subscription to `route` has had the frames given on to the relay since it was made. */
    def caughtUp(route: RelayRoute): Boolean =
      receivers.asScala.filter(_._1 == route).forall((_, from, got) => got.get >= sent(route).get - from)

    def settings: RelaySettings = inner.settings
    override def metrics        = inner.metrics
    def publish(frame: RelayFrame): Unit =
      val body = upickle.default.read[RelayBody](frame.envelope)
      published.add(body)
      if drop(body) then ()
      else if hold(body) then held.add(frame): Unit
      else forward(frame)
    def release(): Unit =
      hold = _ => false
      Iterator.continually(held.poll()).takeWhile(_ != null).foreach(forward)
    def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
      val route = RelayRoute.of(threadId)
      val got   = new AtomicInteger()
      receivers.add((route, sent(route).get, got))
      inner.subscribe(threadId) { frame =>
        onFrame(frame)
        got.incrementAndGet(): Unit
      }
    def close(): Unit             = inner.close()
    def bodies: Vector[RelayBody] = published.asScala.toVector
    def sentEvents: Int           = bodies.map(_.events.size).sum

    /** This relay for a runtime with `limits` of its own: what it cannot take, the relay still delivers. */
    def limitedTo(limits: RelaySettings): LiveRelay = new LiveRelay:
      def settings: RelaySettings          = limits
      override def metrics                 = Gated.this.metrics
      def publish(frame: RelayFrame): Unit = Gated.this.publish(frame)
      def subscribe(id: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
        Gated.this.subscribe(id)(onFrame)
      def close(): Unit = Gated.this.close()

  private val watch = WatchPolicy(pollInterval = 20.millis)

  /**
   * Two runtimes over `store` and `relay`. With a `Gated` relay, a commit that ends a run waits until every frame closed
   * before it has been sent and reached its subscribers, as over any network that is not slower than the store: the RFC
   * drops a run's last frame for a subscriber that had none of the run's before its terminal event, so which comes first
   * must not be left to the machine's load. The second runtime uses `second`, when given.
   */
  private def runtimes(
    relay: LiveRelay,
    store: Checkpointer = InMemoryCheckpointer(),
    gated: Option[Gated] = None,
    second: Option[LiveRelay] = None
  ) =
    val built = new java.util.concurrent.atomic.AtomicReference[Vector[GraphRuntime]](Vector.empty)
    val settled = gated
      .orElse(relay match
        case g: Gated => Some(g)
        case _        => None
      )
      .fold(store)(g => SettledStore(store, g, () => built.get.forall(_.relayIdle)))
    val pair = (
      GraphRuntime(settled, Clock.systemUTC(), ClaimPolicy.default, watch, relay),
      GraphRuntime(settled, Clock.systemUTC(), ClaimPolicy.default, watch, second.getOrElse(relay))
    )
    built.set(Vector(pair._1, pair._2))
    pair

  final private class SettledStore(store: Checkpointer, relay: Gated, sent: () => Boolean)
      extends ForwardingCheckpointer(store):
    override def commit(threadId: ThreadId, commit: Commit) =
      if commit.events.exists(e => RelayReceiver.terminal(e.event)) then
        val until = System.nanoTime() + 5.seconds.toNanos
        while !(sent() && relay.caughtUp(RelayRoute.of(threadId))) && System.nanoTime() < until do Thread.sleep(2)
      store.commit(threadId, commit)

  /** Steps, each sending `live` text events and then committing; `gate` holds the step it names until released. */
  private def chain(steps: Int, live: Int, gate: Option[(Int, CountDownLatch)] = None): CompiledGraph[Unit, Unit] =
    val b = GraphBuilder("relayed", "v1")
    val nodes = (0 until steps).map { i =>
      b.node[Unit](s"n$i") { (_, _, ctx) =>
        (1 to live).foreach { n =>
          gate.filter((at, _) => at == i && n == live).foreach((_, latch) => latch.await(10, TimeUnit.SECONDS))
          ctx.progress("text", 1, ujson.Str(s"$i.$n"))
        }
        ctx.emit("step", 1, ujson.Num(i))
        continue(Command.empty)
      }
    }
    nodes.zip(nodes.drop(1)).foreach((from, to) => b.edge(from, to))
    b.compile(nodes.head)(_ => Right(())).value

  final private class Seen extends (StreamEvent => Unit):
    private val events                  = new CopyOnWriteArrayList[StreamEvent]()
    def apply(event: StreamEvent): Unit = events.add(event): Unit
    def all: Vector[StreamEvent]        = events.asScala.toVector
    def texts: Vector[String] = all.collect {
      case StreamEvent.Live(e)    => e.payload.str
      case StreamEvent.LiveGap(n) => s"gap $n"
    }
    def ended: Boolean = all.exists {
      case StreamEvent.Durable(r) => r.event == RunEvent.RunCompleted
      case _                      => false
    }
    def endAt: Int = all.indexWhere {
      case StreamEvent.Durable(r) => r.event == RunEvent.RunCompleted
      case _                      => false
    }

  private def run(runtime: GraphRuntime, thread: ThreadId, graph: CompiledGraph[Unit, Unit]): Unit =
    await(runtime.start(thread, graph, (), RunConfig()).value) shouldBe a[RunResult.Completed[?]]

  private def fast = RelaySettings.default.withFlushEvery(5.millis)

  /**
   * Subscribes and waits until the subscription's replay is over, which is when its store watch starts. A replay that is
   * still reading when the run ends delivers the run's end itself, and then drops the frames that came meanwhile: the RFC
   * allows that, so a test that expects those frames must not leave it to the machine's load.
   */
  private def following(
    runtime: GraphRuntime,
    thread: ThreadId,
    afterSeq: Long = 0L,
    config: RunConfig = RunConfig()
  )(listener: StreamEvent => Unit): Subscription =
    val before       = runtime.storeWatches(thread)
    val subscription = runtime.subscribe(thread, afterSeq, config = config)(listener).value
    eventually(runtime.storeWatches(thread) shouldBe before + 1)
    subscription

  /** Lets go of whatever waits on `latch` when the test ends, whether it passed or not. */
  private def released(latch: CountDownLatch): AutoCloseable = () => latch.countDown()

  // ---- building one

  "A GraphRuntime with a relay" should "refuse a watch that is not enabled, naming both settings" in {
    val relay = new InMemoryLiveRelay()
    Seq(WatchPolicy.disabled, WatchPolicy(enabled = false, pollInterval = 1.second)).foreach { off =>
      val refused = the[IllegalArgumentException] thrownBy
        GraphRuntime(InMemoryCheckpointer(), Clock.systemUTC(), ClaimPolicy.default, off, relay)
      refused.getMessage should (include("WatchPolicy").and(include("LiveRelay")))
    }
    noException should be thrownBy
      GraphRuntime(InMemoryCheckpointer(), Clock.systemUTC(), ClaimPolicy.default, WatchPolicy.disabled, LiveRelay.none)
    // the 1.1 four-argument constructor relays nothing
    noException should be thrownBy
      new GraphRuntime(InMemoryCheckpointer(), Clock.systemUTC(), ClaimPolicy.default, WatchPolicy.disabled)
  }

  "RuntimeConfigLoader.runtime with a relay" should "be a ConfigurationError naming the key when the watch is off" in {
    val off     = ConfigSource.string("llm4s.agent.runtime.watch.enabled = false").withFallback(ConfigSource.default)
    val refused = RuntimeConfigLoader.runtime(off, InMemoryCheckpointer(), new InMemoryLiveRelay()).left.value
    refused shouldBe a[ConfigurationError]
    refused.message should include("llm4s.agent.runtime.watch.enabled")
    RuntimeConfigLoader.runtime(off, InMemoryCheckpointer(), LiveRelay.none).isRight shouldBe true
    RuntimeConfigLoader.runtime(ConfigSource.default, InMemoryCheckpointer(), new InMemoryLiveRelay()).isRight shouldBe
      true
  }

  // ---- the wire's types

  "The relay's types" should "round-trip through their codecs, and name a thread by a hash of it" in {
    val event = LiveEvent("t", "r", FencingToken(7), "task", "node", "text", 2, ujson.Obj("a" -> ujson.Arr(1, "x")))
    upickle.default.read[LiveEvent](upickle.default.write(event)) shouldBe event
    upickle.default.writeJs(event).apply("token") shouldBe ujson.Num(7)
    val body = RelayBody(
      ThreadId("t"),
      Some(TenantId("acme")),
      FencingToken(7),
      RelayOrigin.random(),
      3,
      java.time.Instant.parse("2026-12-22T01:02:03.456Z"),
      12,
      40,
      last = true,
      Vector(event)
    )
    upickle.default.read[RelayBody](upickle.default.write(body)) shouldBe body
    val frame = RelayFrame.of(body)
    upickle.default.read[RelayFrame](upickle.default.write(frame)) shouldBe frame
    frame.route.value shouldBe Hex.sha256("t").take(16)
    RelayRoute.parse(frame.route.value).value shouldBe frame.route
    RelayRoute.parse("ABCDEF0123456789").isLeft shouldBe true
    RelayRoute.parse("abc").isLeft shouldBe true
    val origin = RelayOrigin.random()
    origin.value should fullyMatch.regex("[0-9a-f]{32}")
    RelayOrigin.parse(origin.value).value shouldBe origin
    RelayOrigin.parse("not hex").isLeft shouldBe true
    RelayOrigin.random() should not be origin
  }

  "RelaySettings" should "default as the RFC says, and refuse a value out of range" in {
    val d = RelaySettings.default
    (d.maxFrameBytes, d.flushEvery, d.outboundFrames, d.holdFor, d.maxAge, d.maxEventBytes) shouldBe
      (4096, 50.millis, 1024, 2.seconds, 30.seconds, 256 * 1024)
    d.withHoldFor(Duration.Zero).holdFor shouldBe Duration.Zero
    RelaySettings.of(outboundFrames = 0).left.value.message should include("outboundFrames")
    RelaySettings.of(flushEvery = Duration.Zero, maxAge = Duration.Zero).left.value.message should
      (include("flushEvery").and(include("maxAge")))
    an[IllegalArgumentException] should be thrownBy d.withMaxFrameBytes(0)
    an[IllegalArgumentException] should be thrownBy RelaySettings(maxEventBytes = 0)
  }

  // ---- two runtimes

  "A subscription on another runtime" should "get a run's live events, each after the durable events before it" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, b) = runtimes(relay)
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 3, live = 2))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "0.2", "1.1", "1.2", "2.1", "2.2")
    // the lower bound: every durable event before a frame's place comes first
    val positions = seen.all.zipWithIndex
    relay.bodies.foreach { body =>
      body.events.foreach { e =>
        val at = positions.collectFirst { case (StreamEvent.Live(l), i) if l == e => i }.get
        positions.collect { case (StreamEvent.Durable(r), i) if r.seq <= body.afterSeq => i }.foreach(_ should be < at)
      }
    }
    // no frame holds events of two steps, which a commit lies between
    relay.bodies.foreach(_.events.map(_.payload.str.takeWhile(_ != '.')).distinct.size should be <= 1)
    // the terminal event comes after the run's last text
    seen.endAt should be > seen.all.lastIndexWhere(_.isInstanceOf[StreamEvent.Live])
    sub.cancel()
  }

  it should "be of the tenant the run is" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, b) = runtimes(relay)
    val thread = newThread()
    val tenant = RunConfig().withTenantId(TenantId("acme"))
    await(a.start(thread, chain(2, 1), (), tenant).value)
    val seen = Seen()
    val sub  = following(b, thread, config = tenant)(seen)
    await(a.start(thread, chain(2, 1), (), tenant).value)
    eventually(seen.all.count(_.isInstanceOf[StreamEvent.Live]) shouldBe 2)
    relay.bodies.flatMap(_.tenantId).distinct shouldBe Vector(TenantId("acme"))
    sub.cancel()
  }

  it should "be told of the events it joined too late for, as a gap of their count" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, b) = runtimes(relay)
    val thread = newThread()
    val gate   = new CountDownLatch(1)
    // the frames that come before the subscription reach this one, so none of them is still on the way to it
    val early  = new AtomicInteger()
    val first  = relay.subscribe(thread)(f => early.addAndGet(f.envelope("events").arr.size): Unit).value
    val handle = a.start(thread, chain(steps = 3, live = 2, gate = Some(1 -> gate)), (), RunConfig()).value
    eventually(early.get shouldBe 3)
    val seen = Seen()
    val sub  = following(b, thread)(seen)
    gate.countDown()
    await(handle)
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("gap 3", "1.2", "2.1", "2.2")
    sub.cancel()
    first.cancel()
  }

  it should "count exactly the events of a frame lost on the way" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, b) = runtimes(relay)
    relay.drop = _.relaySeq == 1
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 3, live = 2))
    eventually(seen.ended shouldBe true)
    val lost = relay.bodies.find(_.relaySeq == 1).get.events.size
    seen.texts.head shouldBe s"gap $lost"
    seen.texts.tail shouldBe Vector("0.1", "0.2", "1.1", "1.2", "2.1", "2.2").drop(lost)
    sub.cancel()
  }

  it should "hold the run's terminal event for its last frame, within holdFor" in {
    val relay  = Gated(new InMemoryLiveRelay(fast.withHoldFor(60.seconds)))
    val (a, b) = runtimes(relay)
    relay.hold = _.last
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    Thread.sleep(300)
    seen.ended shouldBe false
    relay.bodies.count(_.last) shouldBe 1
    val released = System.nanoTime()
    relay.release()
    eventually(seen.ended shouldBe true)
    // the last frame ended the hold, not `holdFor`
    (System.nanoTime() - released).nanos should be < 5.seconds
    seen.texts shouldBe Vector("0.1", "0.2", "1.1", "1.2")
    sub.cancel()
  }

  it should "deliver the terminal event once holdFor passes, and nothing of the run after it" in {
    val metrics = new RecordingMetrics
    val relay   = Gated(new InMemoryLiveRelay(fast.withHoldFor(100.millis), metrics))
    val (a, b)  = runtimes(relay)
    relay.hold = _.last
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    eventually(seen.ended shouldBe true)
    relay.release()
    Thread.sleep(300)
    seen.all.drop(seen.endAt).collect { case l: StreamEvent.Live => l } shouldBe empty
    relay.bodies.exists(_.last) shouldBe true
    metrics.count(AgentMetrics.RelayDropped, "hold_expired") shouldBe
      relay.bodies.filter(_.last).map(_.events.size).sum.toDouble
    sub.cancel()
  }

  it should "show nothing of a run whose frames come only after its end, counted" in {
    val metrics = new RecordingMetrics
    val relay   = Gated(new InMemoryLiveRelay(fast, metrics))
    val (a, b)  = runtimes(relay)
    relay.hold = _ => true
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    eventually(seen.ended shouldBe true)
    relay.release()
    eventually(metrics.count(AgentMetrics.RelayDropped, "hold_expired") shouldBe 4.0)
    seen.texts shouldBe empty
    sub.cancel()
  }

  it should "show nothing of a run that had ended when it was made at the end of the log" in {
    val metrics = new RecordingMetrics
    val relay   = Gated(new InMemoryLiveRelay(fast, metrics))
    val store   = InMemoryCheckpointer()
    val (a, b)  = runtimes(relay, store)
    relay.hold = _ => true
    val thread = newThread()
    run(a, thread, chain(steps = 1, live = 2))
    val seen = Seen()
    val last = store.eventsAfter(thread, 0L, 10000).value.last.seq
    val sub  = following(b, thread, afterSeq = last)(seen)
    Thread.sleep(100) // its replay finds nothing, and it reads the thread's last event
    relay.release()
    eventually(metrics.count(AgentMetrics.RelayDropped, "hold_expired") should be >= 2.0)
    seen.texts shouldBe empty
    sub.cancel()
  }

  it should "refuse a frame of a claim older than the thread's last, when made at the end of the log" in {
    val metrics = new RecordingMetrics
    val relay   = Gated(new InMemoryLiveRelay(fast, metrics))
    val store   = InMemoryCheckpointer()
    val (a, b)  = runtimes(relay, store)
    val thread  = newThread()
    run(a, thread, chain(steps = 1, live = 1))
    run(a, thread, chain(steps = 1, live = 1))
    val log         = store.eventsAfter(thread, 0L, 10000).value
    val (lost, now) = (log.head.token, log.last.token)
    lost.value should be < now.value
    val seen = Seen()
    val sub  = following(b, thread, afterSeq = log.last.seq)(seen)
    Thread.sleep(100) // its replay finds nothing, and it reads the thread's last event
    // a worker that lost the thread keeps sending
    val late = LiveEvent(thread.value, "lost", lost, "t", "n", "text", 1, ujson.Str("lost text"))
    relay.publish(
      RelayFrame.of(
        RelayBody(thread, None, lost, RelayOrigin.random(), 99, java.time.Instant.now(), 0, 0, false, Vector(late))
      )
    )
    eventually(metrics.count(AgentMetrics.RelayRejected, "superseded") shouldBe 1.0)
    seen.texts shouldBe empty
    sub.cancel()
  }

  it should "be told of an event too large to send, and of frames the relay failed to send, as gaps" in {
    val metrics = new RecordingMetrics
    // 3 bytes of text is small, 3000 is not
    val small  = Gated(new InMemoryLiveRelay(fast.withMaxEventBytes(400), metrics))
    val failed = new AtomicInteger()
    val relay = new LiveRelay:
      def settings: RelaySettings = small.settings
      override def metrics        = small.metrics
      def publish(frame: RelayFrame): Unit =
        // the first frame of the second step's
        if frame.envelope("events").arr.exists(_("payload").str.startsWith("1.")) && failed.getAndIncrement() == 0 then
          throw new IllegalStateException("relay down")
        small.publish(frame)
      def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
        small.subscribe(threadId)(onFrame)
      def close(): Unit = small.close()
    val (a, b) = runtimes(relay, gated = Some(small))
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    val b2     = GraphBuilder("relayed-large", "v1")
    val n0 = b2.node[Unit]("n0") { (_, _, ctx) =>
      ctx.progress("text", 1, ujson.Str("0.1"))
      ctx.progress("text", 1, ujson.Str("x" * 3000))
      ctx.progress("text", 1, ujson.Str("0.3"))
      continue(Command.empty)
    }
    val n1 = b2.node[Unit]("n1") { (_, _, ctx) =>
      ctx.progress("text", 1, ujson.Str("1.1"))
      continue(Command.empty)
    }
    val n2 = b2.node[Unit]("n2") { (_, _, ctx) =>
      ctx.progress("text", 1, ujson.Str("2.1"))
      continue(Command.empty)
    }
    b2.edge(n0, n1)
    b2.edge(n1, n2)
    run(a, thread, b2.compile(n0)(_ => Right(())).value)
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "gap 1", "0.3", "gap 1", "2.1")
    // recorded by the publisher's own thread, after the fact
    eventually {
      metrics.count(AgentMetrics.RelayDropped, "too_large") shouldBe 1.0
      metrics.count(AgentMetrics.RelayDropped, "send_failed") shouldBe 1.0
    }
    sub.cancel()
  }

  // ---- its own runtime, and slow parties

  "A subscription on the run's own runtime" should "get each live event once, not again from the relay" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, _) = runtimes(relay)
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(a, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    eventually(seen.ended shouldBe true)
    Thread.sleep(100)
    seen.texts shouldBe Vector("0.1", "0.2", "1.1", "1.2")
    relay.sentEvents shouldBe 4
    sub.cancel()
  }

  // Gated sees each frame as the runtime sent it, and the relay under it only what is sealed (slice R2)
  "A relay that encrypts" should "bring a run's live events to another runtime, and show its channel none of them" in {
    val channel = new InMemoryLiveRelay(fast)
    val relay   = Gated(EncryptingLiveRelay(channel, StaticKeySource(EncryptionKey.generate(KeyId("k")))))
    val (a, b)  = runtimes(relay)
    val thread  = newThread()
    val seen    = Seen()
    val wire    = new CopyOnWriteArrayList[RelayFrame]()
    val tap     = channel.subscribe(thread)(wire.add(_): Unit).value
    val sub     = following(b, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "0.2", "1.1", "1.2")
    wire.asScala should not be empty
    wire.asScala.foreach(f => f.envelope.obj.keySet shouldBe Set("llm4s:enc"))
    sub.cancel()
    tap.cancel()
  }

  it should "tell a subscriber of the events of frames it had no key for" in {
    val only  = EncryptionKey.generate(KeyId("k"))
    val asked = new AtomicInteger()
    // the second and third frames find none: a step's one event is a frame of its own
    val keys = new EncryptionKeySource:
      def current(tenantId: Option[TenantId]): Result[EncryptionKey] =
        if Set(2, 3)(asked.incrementAndGet()) then Left(EncryptionError.NoCurrentKey(tenantId)) else Right(only)
      def key(keyId: KeyId): Result[EncryptionKey] = Right(only)
    val (a, b) = runtimes(EncryptingLiveRelay(new InMemoryLiveRelay(fast.withHoldFor(60.seconds)), keys))
    val thread = newThread()
    val seen   = Seen()
    val first  = new CountDownLatch(1)
    val sub = following(b, thread) { event =>
      seen(event); if seen.texts.contains("0.1") then first.countDown()
    }
    // the run goes on once its first event has come: from then on its end waits for its last frame
    run(a, thread, chain(steps = 4, live = 1, gate = Some((1, first))))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "gap 2", "3.1")
    sub.cancel()
  }

  "A relay that is full or slow" should "cost live events, counted, and never the run" in {
    val metrics = new RecordingMetrics
    val inner   = new InMemoryLiveRelay(fast.withOutboundFrames(1), metrics)
    val (a, _)  = runtimes(inner)
    val thread  = newThread()
    val stuck   = new CountDownLatch(1)
    val blocker = inner.subscribe(thread)(_ => stuck.await(10, TimeUnit.SECONDS): Unit).value
    Using.resource(released(stuck)) { _ =>
      run(a, thread, chain(steps = 4, live = 2))
      eventually(metrics.count(AgentMetrics.RelayDropped, "outbound_full") should be > 0.0)
    }
    blocker.cancel()
  }

  it should "never hold up a run or its commits when a relay blocks in publish, against its contract" in {
    val recorded = new RecordingMetrics
    val stuck    = new CountDownLatch(1)
    val entered  = new CountDownLatch(1)
    val blocking = new LiveRelay:
      val settings         = fast.withOutboundFrames(1)
      override val metrics = recorded
      def publish(frame: RelayFrame): Unit =
        entered.countDown()
        stuck.await(30, TimeUnit.SECONDS): Unit
      def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] = Right(() => ())
      def close(): Unit                                                                         = ()
    val (a, _) = runtimes(blocking)
    val thread = newThread()
    Using.resource(released(stuck)) { _ =>
      val began = System.nanoTime()
      // a second run on the thread too: nothing waits for the first one's frames
      run(a, thread, chain(steps = 4, live = 2))
      entered.await(10, TimeUnit.SECONDS) shouldBe true
      run(a, thread, chain(steps = 4, live = 2))
      (System.nanoTime() - began).nanos should be < 10.seconds
      eventually(recorded.count(AgentMetrics.RelayDropped, "outbound_full") should be > 0.0)
      // the frames waiting behind the stuck one are seen while it is stuck
      eventually(recorded.gauge(AgentMetrics.RelayOutbound, "runtime") shouldBe Some(1.0))
    }
  }

  it should "never hold up a run, or another thread's, when its metrics collector blocks" in {
    val stuck   = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val blocking = new RecordingMetrics:
      override def set(metric: Metric.Gauge, labelValues: Seq[String], value: Double): Unit =
        entered.countDown()
        stuck.await(30, TimeUnit.SECONDS): Unit
        super.set(metric, labelValues, value)
    // frames are closed by the commits alone: a minute outlasts this test's waits (three of at most 10 s), so no flush
    // asks to send once the runs are over, and only the stuck recorder, going round again, can record them
    val (a, _) = runtimes(new InMemoryLiveRelay(RelaySettings.default.withFlushEvery(1.minute), blocking))
    Using.resource(released(stuck)) { _ =>
      val began = System.nanoTime()
      run(a, newThread(), chain(steps = 2, live = 2))
      entered.await(10, TimeUnit.SECONDS) shouldBe true
      // admitted, committed and ended while the collector is still stuck
      run(a, newThread(), chain(steps = 2, live = 2))
      (System.nanoTime() - began).nanos should be < 10.seconds
      // every frame sent: only the stuck recorder, going round again, can record them now
      eventually(a.relayIdle shouldBe true)
    }
    // once it returns, what was noted while it was stuck is recorded: 4 live events from each run, and the outbox, empty
    eventually {
      blocking.count(AgentMetrics.RelayPublished) shouldBe 8.0
      blocking.gauge(AgentMetrics.RelayOutbound, "runtime") shouldBe Some(0.0)
    }
  }

  it should "lose a slow listener none of its text, however far behind maxAge leaves it" in {
    val relay  = Gated(new InMemoryLiveRelay(fast.withMaxAge(1.second)))
    val (a, b) = runtimes(relay)
    val thread = newThread()
    val seen   = Seen()
    val sub = following(b, thread) { event =>
      if event.isInstanceOf[StreamEvent.Durable] then Thread.sleep(200)
      seen(event)
    }
    run(a, thread, chain(steps = 4, live = 1))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "1.1", "2.1", "3.1")
    sub.cancel()
  }

  it should "tell a slow listener how many events it had no room for, before the end of their run" in {
    val relay = Gated(new InMemoryLiveRelay(fast))
    // The subscriber's own limit: a relay limited so would lose frames itself when it falls behind the run. And were the
    // end to wait for the last frame, which is dropped, it would not come within this test.
    val limits = fast.withOutboundFrames(4).withHoldFor(60.seconds)
    val (a, b) = runtimes(relay, second = Some(relay.limitedTo(limits)))
    val thread = newThread()
    val seen   = Seen()
    val over   = new CountDownLatch(1)
    // takes nothing until the run is over: four frames find room, the rest and the last of them do not
    val sub = following(b, thread) { event =>
      over.await(10, TimeUnit.SECONDS): Unit
      seen(event)
    }
    run(a, thread, chain(steps = 10, live = 1))
    // the run's last frame is sent once it has ended: one that came after the listener made room would tell of the gap
    eventually((a.relayIdle && relay.caughtUp(RelayRoute.of(thread))) shouldBe true)
    over.countDown()
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "1.1", "2.1", "3.1", "gap 6")
    seen.all.indexOf(StreamEvent.LiveGap(6)) should be < seen.endAt
    sub.cancel()
  }

  it should "leave nothing registered with the relay once its subscriptions have ended" in {
    val registered = new AtomicInteger()
    val inner      = new InMemoryLiveRelay(fast)
    val counting = new LiveRelay:
      def settings: RelaySettings          = inner.settings
      def publish(frame: RelayFrame): Unit = inner.publish(frame)
      def close(): Unit                    = inner.close()
      def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
        inner.subscribe(threadId)(onFrame).map { subscription =>
          registered.incrementAndGet()
          () => { subscription.cancel(); registered.decrementAndGet(): Unit }
        }
    val (a, b) = runtimes(counting)
    val thread = newThread()
    run(a, thread, chain(steps = 1, live = 1))
    val cancelled = b.subscribe(thread)(_ => ()).value
    // ended by itself: its listener throws at the first event it is given
    val failing = b.subscribe(thread)(_ => throw new IllegalStateException("listener")).value
    val deleted = b.subscribe(thread)(_ => ()).value
    registered.get should be >= 2

    cancelled.cancel()
    b.deleteThread(thread).value
    eventually(registered.get shouldBe 0)
    failing.cancel()
    deleted.cancel()
  }

  it should "remember no thread once its run has let it go" in {
    val (a, _) = runtimes(Gated(new InMemoryLiveRelay(fast)))
    (1 to 3).foreach(_ => run(a, newThread(), chain(steps = 1, live = 1)))
    eventually(a.relayThreads shouldBe 0)
  }

  it should "keep a slow listener from holding up another subscription to the thread" in {
    val relay  = Gated(new InMemoryLiveRelay(fast))
    val (a, b) = runtimes(relay)
    val thread = newThread()
    val paused = new CountDownLatch(1)
    val slow   = following(b, thread)(_ => paused.await(10, TimeUnit.SECONDS): Unit)
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 2, live = 2))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe Vector("0.1", "0.2", "1.1", "1.2")
    paused.countDown()
    slow.cancel()
    sub.cancel()
  }

  it should "cost a subscription only its relayed events when the relay refuses it" in {
    val refusing = new LiveRelay:
      val settings                         = fast
      def publish(frame: RelayFrame): Unit = ()
      def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
        Left(org.llm4s.error.ProcessingError("relay", "down"))
      def close(): Unit = ()
    val (a, b) = runtimes(refusing)
    val thread = newThread()
    val seen   = Seen()
    val sub    = following(b, thread)(seen)
    run(a, thread, chain(steps = 1, live = 2))
    eventually(seen.ended shouldBe true)
    seen.texts shouldBe empty
    sub.cancel()
  }
