package org.llm4s.agent.agui

import org.llm4s.agent.*
import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiRunSpec.{ deploy, Seen, StreamingClient }
import org.llm4s.agent.graph.*
import org.llm4s.agent.service.*
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.{ BeforeAndAfterEach, EitherValues }

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ ConcurrentLinkedQueue, CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Slice R4 of RFC 0015 (#3458): `AguiRun.follow` over runtimes with a `LiveRelay` between them. A worker on one instance
 * executes a queued run, and a client that follows it on another gets its text, reasoning and tool calls as they are
 * sent, with what was lost told, and the closing snapshot and terminal event as without a relay. The expected values
 * come from the design (decision 6) and the RFC.
 */
class AguiRelayedFollowSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with Eventually
    with BeforeAndAfterEach {

  implicit override def patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(10, Millis))

  private val workers = new ConcurrentLinkedQueue[AgentWorker]()

  override def afterEach(): Unit = {
    workers.asScala.foreach(_.shutdown())
    workers.clear()
  }

  // no test here is about a lease that runs out: on a starved machine a short one would, and the run be done again
  private val queueSettings = RunQueueSettings(lease = LeasePolicy(ttl = 30.seconds, renewEvery = 200.millis))

  /** A relay within the process that counts its subscriptions, and loses what `loses` says. */
  final private class Watched(holdFor: FiniteDuration) extends LiveRelay {
    private val inner                          = new InMemoryLiveRelay(RelaySettings.default.withHoldFor(holdFor))
    val subscribed                             = new AtomicInteger()
    val open                                   = new AtomicInteger()
    @volatile var loses: RelayFrame => Boolean = _ => false
    def settings: RelaySettings                = inner.settings
    def publish(frame: RelayFrame): Unit       = if (!loses(frame)) inner.publish(frame)
    def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
      inner.subscribe(threadId)(onFrame).map { subscription =>
        subscribed.incrementAndGet()
        open.incrementAndGet()
        () => {
          subscription.cancel()
          open.decrementAndGet(): Unit
        }
      }
    def close(): Unit = inner.close()

    /** What reaches the thread's subscribers from now on, as text; not counted as one of them. */
    def delivered(threadId: ThreadId): CopyOnWriteArrayList[String] = {
      val seen = new CopyOnWriteArrayList[String]()
      inner.subscribe(threadId)(frame => seen.add(frame.envelope.render()): Unit).value
      seen
    }
  }

  /** Waits until `shown`, or 10 seconds, after which the test finds what is missing. */
  private def until(shown: => Boolean): Unit = {
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while (!shown && System.nanoTime() < deadline) Thread.sleep(5)
  }

  /**
   * Streams each scripted reply as `StreamingClient` does, the second half of its text once `follower` has been shown the
   * first. A run that nothing holds back can end before its first live event reaches the follower, which then gets the
   * closing alone, as the guide says: a test of the text must not depend on that not happening.
   */
  final private class Held(replies: Completion*) extends LLMClient {
    private val script           = ScriptedLLMClient.of(replies*)
    @volatile var follower: Seen = new Seen
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      script.complete(conversation, options)
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      script.complete(conversation, options).map { completion =>
        val text   = completion.message.text.getOrElse("")
        val (a, b) = text.splitAt(text.length / 2)
        if (text.nonEmpty) {
          onChunk(StreamedChunk("c", Some(a)))
          until(streamed(follower.all).endsWith(a))
          onChunk(StreamedChunk("c", Some(b)))
        }
        completion.message.toolCalls.foreach(tc => onChunk(StreamedChunk("c", None, toolCallDelta = Some(tc))))
        completion
      }
    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
  }

  /**
   * Streams `reply` in two halves; its call number `at` sends the second once `rest` is released. Then comes
   * `tail`, if there is one, in that call once `end` is released.
   */
  final private class Halting(reply: String, at: Int = 1, tail: String = "") extends LLMClient {
    private val calls = new AtomicInteger()
    val halfway       = new CountDownLatch(1)
    val rest          = new CountDownLatch(1)
    val end           = new CountDownLatch(1)

    /** What the calls it does not halt wait for between the halves (see [[Held]]). */
    @volatile var shown: () => Boolean = () => true
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(CompletionFixture.simple(reply + tail))
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = {
      val (a, b) = reply.splitAt(reply.length / 2)
      onChunk(StreamedChunk("c", Some(a)))
      val halts = calls.incrementAndGet() == at
      if (halts) {
        halfway.countDown()
        rest.await(10, TimeUnit.SECONDS)
      } else until(shown())
      onChunk(StreamedChunk("c", Some(b)))
      if (tail.nonEmpty) {
        if (halts) end.await(10, TimeUnit.SECONDS)
        onChunk(StreamedChunk("c", Some(tail)))
      }
      complete(conversation, options)
    }
    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
  }

  /**
   * A worker and a follower, each an agent over a runtime of its own, sharing a store and a relay; or `together` over one
   * runtime, as in a process that has both.
   */
  final private class Instances(
    client: LLMClient,
    build: AgentBuilder => AgentBuilder = identity,
    holdFor: FiniteDuration = RelaySettings.default.holdFor,
    drainGrace: FiniteDuration = 2.seconds,
    together: Boolean = false
  ) {
    val store = new InMemoryCheckpointer()
    val relay = new Watched(holdFor)

    /** How many of the first reads of each checkpoint by its id fail, for the follower. */
    @volatile var flakyStates = 0
    private val reads         = new java.util.concurrent.ConcurrentHashMap[AnyRef, Int]()
    private val flaky: Checkpointer = java.lang.reflect.Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Checkpointer]),
        (_, method, args) =>
          if (flakyStates > 0 && method.getName == "checkpoint" && reads.merge(args(1), 1, _ + _) <= flakyStates)
            Left(ProcessingError("store", "the store is away"))
          else method.invoke(store, Option(args).getOrElse(Array.empty[AnyRef])*)
      )
      .asInstanceOf[Checkpointer]
    private def newRuntime(over: Checkpointer) =
      new GraphRuntime(over, watch = WatchPolicy(pollInterval = 20.millis), relay = relay)
    private lazy val shared = newRuntime(store)
    private def agent(over: Checkpointer = store): Agent = {
      val runtime = if (together) shared else newRuntime(over)
      built(build(Agent.builder("assistant", client).withRuntime(runtime)).withStreaming())
    }
    def newWorker(): AgentWorker = {
      val made = AgentWorker(
        store.runQueue,
        store,
        Seq(QueuedAgent(agent())),
        WorkerSettings(pollInterval = 20.millis, sweepEvery = None, drainGrace = drainGrace),
        queueSettings
      ).value
      workers.add(made)
      made
    }
    val worker: AgentWorker = newWorker()
    val follower: Agent     = agent(flaky)

    /** How many of the follower's own next reads of an entry fail; not those of the thread that waits for its close. */
    val failingReads = new AtomicInteger()

    /** How many of that thread's next waits fail. */
    val failingWaits                                = new AtomicInteger()
    @volatile var waitError: LLMError               = ProcessingError("queue", "the store is away")
    private def fails(left: AtomicInteger): Boolean = left.getAndUpdate(n => math.max(0, n - 1)) > 0
    private val queue: RunQueue = java.lang.reflect.Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[RunQueue]),
        (_, method, args) =>
          val own = !Thread.currentThread.getName.startsWith("llm4s-agui-follow-")
          if (method.getName == "entry" && own && fails(failingReads)) {
            // as a store that times out does: what the subscription brings meanwhile waits
            Thread.sleep(300)
            Left(ProcessingError("queue", "the store is away"))
          } else if (method.getName == "awaitClosed" && !own && fails(failingWaits))
            Left(waitError)
          else method.invoke(store.runQueue, Option(args).getOrElse(Array.empty[AnyRef])*)
      )
      .asInstanceOf[RunQueue]
    val submitter: RunSubmitter = new RunSubmitter(queue, store, queueSettings)

    def submit(
      thread: String,
      query: String,
      busy: BusyThreadPolicy = BusyThreadPolicy.Reject,
      tenant: Option[TenantId] = None
    ): EntryId =
      submitter.submit(ThreadId(thread), follower.id, QueuedInput.query(query), tenant, policy = busy).value.entryId

    /** Follows `entry` on a thread of its own, once its subscription to the relay is made. */
    def following(
      entry: EntryId,
      emit: AguiEvent => Unit,
      options: AguiOptions = AguiOptions.default,
      scope: AguiScope = AguiScope.Unscoped
    ): Thread = {
      val before = relay.subscribed.get
      val thread = Thread.ofPlatform().daemon(true).start { () =>
        AguiRun.follow(follower, submitter, entry, scope, options, pageSize = 2, pageWait = 200.millis)(
          emit
        ): Unit
      }
      eventually(relay.subscribed.get should be > before)
      thread
    }
  }

  private def ended(thread: Thread): Unit = {
    thread.join(15000)
    thread.isAlive shouldBe false
  }

  private def checked(events: Vector[AguiEvent]): Vector[AguiEvent] = {
    withClue(events.map(_.eventType)) {
      events.flatMap(e => AguiSchema.errors(e.toJson)) shouldBe empty
      AguiOrdering.violations(events, Set.empty) shouldBe empty
    }
    events
  }

  private def streamed(events: Vector[AguiEvent]): String =
    events.map(_.toJson).filter(_("type").str == "TEXT_MESSAGE_CONTENT").map(_("delta").str).mkString

  private def gaps(events: Vector[AguiEvent]): Vector[ujson.Value] =
    events.map(_.toJson).filter(e => e("type").str == "CUSTOM" && e("name").str == "llm4s.live_gap").map(_("value"))

  private def streamedCustoms(events: Vector[AguiEvent], name: String): Vector[ujson.Value] =
    events.collect { case Custom(`name`, value) => value }

  private def answer(events: Vector[AguiEvent]): String =
    events.collect { case MessagesSnapshot(ms) => ms }.last.last("content").str

  "Following a queued run over a relay" should "bring its text while the worker's run goes on, then the closing" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-text", "deploy")
    val seen      = new Seen
    val follow    = instances.following(entry, seen.emit)
    instances.worker.start()

    eventually(streamed(seen.all) shouldBe "Deployed to")
    instances.submitter.entry(None, entry).value.isOpen shouldBe true
    seen.all.exists(_.isInstanceOf[MessagesSnapshot]) shouldBe false

    client.rest.countDown()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe "Deployed to production"
    gaps(events) shouldBe empty
    answer(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
    // the subscription's own thread leaves the relay as it ends, just after the cancel that ended it returned
    eventually(instances.relay.open.get shouldBe 0)
  }

  it should "bring its tool calls too" in {
    val script    = new Held(calling(call("c1", "deploy", "a")), CompletionFixture.simple("Done"))
    val instances = new Instances(script, _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]()))))
    val entry     = instances.submit("r-tool", "deploy a")
    val seen      = new Seen
    script.follower = seen
    val follow = instances.following(entry, seen.emit)
    instances.worker.start()
    ended(follow)
    val events = checked(seen.all)
    (events.map(_.eventType) should contain).allOf("TOOL_CALL_START", "TOOL_CALL_END", "TOOL_CALL_RESULT")
    streamed(events) shouldBe "Done"
    events.last shouldBe a[RunFinished]
  }

  it should "bring a tenant's run to that tenant, and refuse another's client" in {
    val client    = new Held(CompletionFixture.simple("Deployed to production"))
    val instances = new Instances(client)
    val entry     = instances.submit("r-tenant", "deploy", tenant = Some(TenantId("a")))
    val seen      = new Seen
    client.follower = seen
    val follow = instances.following(entry, seen.emit, scope = AguiScope.Tenant(TenantId("a"), Principal("p")))
    val others = new Seen
    AguiRun
      .follow(instances.follower, instances.submitter, entry, AguiScope.Tenant(TenantId("b"), Principal("p")))(
        others.emit
      )
      .isLeft shouldBe true
    others.all shouldBe empty
    instances.worker.start()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
  }

  it should "say how much it missed when it joins late, and close with the whole answer" in {
    val client    = new Halting("Deployed to production", tail = " today")
    val instances = new Instances(client)
    val delivered = instances.relay.delivered(ThreadId("r-late"))
    val entry     = instances.submit("r-late", "deploy")
    instances.worker.start()
    // the first half has been delivered, and the follower was not there to get it
    eventually(delivered.asScala.exists(_.contains("Deployed to")) shouldBe true)
    val seen   = new Seen
    val follow = instances.following(entry, seen.emit)
    client.rest.countDown()
    // a later event is what shows a gap: the run ends only once one is here. With none, the end comes at once
    eventually(streamed(seen.all) shouldBe " production")
    client.end.countDown()
    ended(follow)
    val events = checked(seen.all)
    gaps(events).map(_("dropped").num).sum should be > 0.0
    streamed(events) shouldBe " production today"
    answer(events) shouldBe "Deployed to production today"
    events.last shouldBe a[RunFinished]
  }

  it should "end as without a relay when the relay loses everything" in {
    val client    = new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("Deployed")))
    val instances = new Instances(client)
    instances.relay.loses = _ => true
    val entry  = instances.submit("r-lost", "deploy")
    val seen   = new Seen
    val follow = instances.following(entry, seen.emit)
    instances.worker.start()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe ""
    answer(events) shouldBe "Deployed"
    events.last shouldBe a[RunFinished]
  }

  it should "show nothing of the thread's other runs" in {
    val client = new Held(CompletionFixture.simple("the first answer"), CompletionFixture.simple("the second answer"))
    val instances = new Instances(client)
    val first     = instances.submit("r-two", "one")
    val seen      = new Seen
    client.follower = seen
    val follow = instances.following(first, seen.emit)
    instances.worker.start()
    ended(follow)
    // the second run waits for a worker until its follower is there
    instances.worker.shutdown()
    val seenNext = new Seen
    client.follower = seenNext
    val second = instances.submit("r-two", "two")
    val next   = instances.following(second, seenNext.emit)
    instances.newWorker().start()
    ended(next)
    streamed(checked(seen.all)) shouldBe "the first answer"
    val events = checked(seenNext.all)
    // the first run's text is in the snapshot, as history, and nowhere before it
    (events.takeWhile(!_.isInstanceOf[MessagesSnapshot]).mkString should not).include("first answer")
    streamed(events) shouldBe "the second answer"
    answer(events) shouldBe "the second answer"
  }

  it should "show nothing of the run before it that is still going on" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    instances.submit("r-queue", "one")
    val second = instances.submit("r-queue", "two", BusyThreadPolicy.Enqueue)
    instances.worker.start()
    client.halfway.await(10, TimeUnit.SECONDS) shouldBe true
    val seen = new Seen
    client.shown = () => streamed(seen.all) == "Deployed to"
    val follow = instances.following(second, seen.emit)
    // the first run sends the rest of its text now, to a subscription that is there, and ends; then the second runs
    client.rest.countDown()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe "Deployed to production"
    gaps(events) shouldBe empty
    events.count {
      case Custom("agent.model_call_completed", _) => true
      case _                                       => false
    } shouldBe 1
    events.last shouldBe a[RunFinished]
  }

  it should "still bring its text when the thread's earlier events were compacted away" in {
    val client    = new Halting("Deployed to production", at = 2, tail = " today")
    val instances = new Instances(client)
    val thread    = ThreadId("r-compacted")
    val first     = instances.submit(thread.value, "one")
    instances.worker.start()
    instances.submitter.await(None, first, 10.seconds).value.isOpen shouldBe false
    instances.store.compactEvents(thread, instances.store.eventsAfter(thread, 0L, 1000).value.last.seq).value
    instances.store.eventsAfter(thread, 0L, 1000).left.value shouldBe a[GraphError.ReplayUnavailable]

    val entry = instances.submit(thread.value, "two")
    client.halfway.await(10, TimeUnit.SECONDS) shouldBe true
    val seen   = new Seen
    val follow = instances.following(entry, seen.emit)
    // the first subscription finds the log cut off, and another begins at its floor
    eventually(instances.relay.subscribed.get should be >= 2)
    Thread.sleep(200)
    client.rest.countDown()
    // the first half too, if it had not been sent yet when the subscription was made
    eventually(streamed(seen.all) should endWith(" production"))
    client.end.countDown()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) should endWith(" production today")
    answer(events) shouldBe "Deployed to production today"
    events.last shouldBe a[RunFinished]
  }

  it should "end for an entry that closed before the thread's events were compacted away" in {
    val client    = new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("Deployed")))
    val instances = new Instances(client)
    val thread    = ThreadId("r-closed")
    val entry     = instances.submit(thread.value, "deploy")
    instances.worker.start()
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    instances.store.compactEvents(thread, instances.store.eventsAfter(thread, 0L, 1000).value.last.seq).value
    val seen = new Seen
    ended(instances.following(entry, seen.emit))
    val events = checked(seen.all)
    answer(events) shouldBe "Deployed"
    events.last shouldBe a[RunFinished]
    eventually(instances.relay.open.get shouldBe 0)
  }

  it should "send the last state, also to a client so slow that the entry closes behind it" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-slow", "deploy")
    val seen      = new Seen
    val closed    = new CountDownLatch(1)
    val view      = AguiStateView(c => Right(Some(ujson.Obj("checkpoint" -> c.id))))
    val follow = instances.following(
      entry,
      e => {
        seen.emit(e)
        // the rest of the text is being written: the commits after it, and the close, wait behind it
        if (e.toJson.obj.get("delta").contains(ujson.Str(" production"))) closed.await(20, TimeUnit.SECONDS): Unit
      },
      AguiOptions.default.withStateView(view)
    )
    instances.worker.start()
    eventually(streamed(seen.all) shouldBe "Deployed to")
    client.rest.countDown()
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    Thread.sleep(300)
    closed.countDown()
    ended(follow)
    val events = checked(seen.all)
    val states = events.filter(e => e.eventType == "STATE_SNAPSHOT" || e.eventType == "STATE_DELTA")
    states.last.toJson.render() should include(instances.store.latest(ThreadId("r-slow")).value.get.checkpoint.id)
  }

  it should "send the last state when reads of it fail" in
    // twice: only the closing's read of the checkpoint succeeds
    Seq(1, 2).foreach { failing =>
      withClue(s"$failing failing: ") {
        val client    = new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("Deployed")))
        val instances = new Instances(client)
        val thread    = ThreadId(s"r-flaky-$failing")
        val entry     = instances.submit(thread.value, "deploy")
        val seen      = new Seen
        val view      = AguiStateView(c => Right(Some(ujson.Obj("checkpoint" -> c.id))))
        instances.flakyStates = failing
        val follow = instances.following(entry, seen.emit, AguiOptions.default.withStateView(view))
        instances.worker.start()
        ended(follow)
        val events = seen.all
        val states = events.filter(e => e.eventType == "STATE_SNAPSHOT" || e.eventType == "STATE_DELTA")
        states.lastOption.map(_.toJson.render()).getOrElse("") should
          include(instances.store.latest(thread).value.get.checkpoint.id)
        events.last shouldBe a[RunFinished]
      }
    }

  it should "say that it lost detail when it could not read the entry, and go on" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-unread", "deploy")
    val seen      = new Seen
    val follow    = instances.following(entry, seen.emit)
    instances.failingReads.set(1)
    instances.worker.start()
    eventually(instances.relay.subscribed.get shouldBe 2)
    eventually(gaps(seen.all).exists(_("lagging").bool) shouldBe true)
    client.rest.countDown()
    ended(follow)
    val events = checked(seen.all)
    events.count {
      case Custom("agent.model_call_completed", _) => true
      case _                                       => false
    } shouldBe 1
    answer(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
  }

  it should "send each stored event once when it could not read the entry with others waiting behind" in {
    val steps = SpecTools.tool("steps") { (_, context) =>
      (0 until 20).foreach(i => context.run.emit("step", 1, ujson.Obj("i" -> i)))
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    val calls = new AtomicInteger()
    val waits = new CountDownLatch(1)
    val goOn  = new CountDownLatch(1)
    val script = ScriptedLLMClient.of(
      CompletionFixture.simple("the first answer"),
      calling(call("c1", "steps", "1")),
      CompletionFixture.simple("Done")
    )
    // the third call, the second run's last, waits until the follower is there
    val inner = new StreamingClient(script)
    val client = new LLMClient {
      override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        inner.complete(conversation, options)
      override def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = {
        if (calls.incrementAndGet() == 3) {
          waits.countDown()
          goOn.await(10, TimeUnit.SECONDS)
        }
        inner.streamComplete(conversation, options)(onChunk)
      }
      override def contextWindow: Int     = 128000
      override def reserveCompletion: Int = 4096
    }
    val instances = new Instances(client, _.withToolSet(SpecTools.set(steps)))
    val first     = instances.submit("r-once", "one")
    instances.worker.start()
    instances.submitter.await(None, first, 10.seconds).value.isOpen shouldBe false
    val entry = instances.submit("r-once", "two")
    waits.await(10, TimeUnit.SECONDS) shouldBe true

    val seen = new Seen
    // from when the follow has begun: the read that tells whose the thread's first event is
    val follow = instances.following(
      entry,
      e => {
        if (e.isInstanceOf[RunStarted]) instances.failingReads.set(1)
        seen.emit(e)
      }
    )
    eventually(streamedCustoms(seen.all, "step") should have size 20)
    Thread.sleep(200)
    goOn.countDown()
    ended(follow)
    val events = checked(seen.all)
    streamedCustoms(events, "step").map(_("payload")("i").num.toInt) shouldBe (0 until 20).toVector
    answer(events) shouldBe "Done"
    events.last shouldBe a[RunFinished]
  }

  it should "go on bringing text when a wait for the entry's close fails" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-wait", "deploy")
    val seen      = new Seen
    instances.failingWaits.set(1)
    val follow = instances.following(entry, seen.emit)
    eventually(instances.failingWaits.get shouldBe 0)
    Thread.sleep(100)
    instances.worker.start()
    eventually(streamed(seen.all) shouldBe "Deployed to")
    client.rest.countDown()
    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe "Deployed to production"
    gaps(events) shouldBe empty
    events.last shouldBe a[RunFinished]
  }

  it should "not wait again for an entry that is gone from the queue" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-gone-entry", "deploy")
    val seen      = new Seen
    instances.waitError = QueueError.TicketExpired(entry)
    instances.failingWaits.set(1)
    val follow = instances.following(entry, seen.emit)
    eventually(gaps(seen.all).map(_("lagging").bool) shouldBe Vector(true))
    client.rest.countDown()
    instances.worker.start()
    ended(follow)
    checked(seen.all).last shouldBe a[RunFinished]
  }

  it should "say so when it gives up on live detail" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-gave-up", "deploy")
    val seen      = new Seen
    instances.failingWaits.set(Int.MaxValue)
    val follow = instances.following(entry, seen.emit)
    // before a worker has the entry: nothing of it was shown, and nothing live will be
    eventually(gaps(seen.all).map(_("lagging").bool) shouldBe Vector(true))
    instances.failingWaits.set(0)
    client.rest.countDown()
    instances.worker.start()
    ended(follow)
    val events = checked(seen.all)
    answer(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
  }

  it should "say that a client fell behind, and go on from where it was" in {
    val burst = SpecTools.tool("burst") { (_, context) =>
      // more durable events than a subscription holds
      (0 until 1500).foreach(i => context.run.emit("burst", 1, ujson.Obj("i" -> i)))
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    val script =
      new StreamingClient(ScriptedLLMClient.of(calling(call("c1", "burst", "1")), CompletionFixture.simple("Done")))
    // with the worker in its own process: another's events are read from the store as there is room for them
    val instances = new Instances(script, _.withToolSet(SpecTools.set(burst)), together = true)
    val entry     = instances.submit("r-behind", "go")
    val seen      = new Seen
    val gate      = new CountDownLatch(1)
    val follow = instances.following(
      entry,
      e => {
        seen.emit(e)
        if (e.eventType == "TOOL_CALL_START") gate.await(20, TimeUnit.SECONDS): Unit
      }
    )
    instances.worker.start()
    instances.submitter.await(None, entry, 20.seconds).value.isOpen shouldBe false
    gate.countDown()
    ended(follow)
    val events = checked(seen.all)
    gaps(events).count(_("lagging").bool) shouldBe 1
    // every durable event all the same, once
    events.collect { case Custom("burst", v) => v("payload")("i").num.toInt } shouldBe (0 until 1500).toVector
    answer(events) shouldBe "Done"
    events.last shouldBe a[RunFinished]
  }

  it should "stop when its thread is interrupted, and leave the run going" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-interrupted", "deploy")
    val seen      = new Seen
    val follow    = instances.following(entry, seen.emit)
    instances.worker.start()
    eventually(streamed(seen.all) shouldBe "Deployed to")
    follow.interrupt()
    ended(follow)
    checked(seen.all).last shouldBe a[RunError]
    eventually(instances.relay.open.get shouldBe 0)
    instances.submitter.entry(None, entry).value.isOpen shouldBe true
    client.rest.countDown()
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
  }

  it should "end with the interrupt when the run waits for an approval" in {
    val script =
      new StreamingClient(ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple("Done")))
    val instances = new Instances(
      script,
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
    )
    val entry  = instances.submit("r-approval", "deploy a")
    val seen   = new Seen
    val follow = instances.following(entry, seen.emit)
    instances.worker.start()
    ended(follow)
    checked(seen.all).last.asInstanceOf[RunFinished].outcome shouldBe a[AguiOutcome.Interrupt]
  }

  it should "end at once for an entry cancelled before a worker took it" in {
    val instances = new Instances(new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("never"))))
    val entry     = instances.submit("r-cancelled", "deploy")
    val seen      = new Seen
    val follow    = instances.following(entry, seen.emit)
    val began     = System.nanoTime()
    instances.submitter.cancel(None, CancelTarget.Entry(entry), None).isRight shouldBe true
    ended(follow)
    (System.nanoTime() - began).nanos should be < 4.seconds
    // a cancelled entry is `outcome: cancelled` (AG-UI design, decision 6)
    seen.all.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
  }

  it should "put text that comes after a later commit in a second message, behind the state, and lose none" in {
    // with a state view every commit closes the message that is open, and a relayed event can come after a commit that
    // was made after it (RFC 0015, "What moved on main"): the rest of the text is held back until the run has committed
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client, holdFor = 20.seconds)
    val entry     = instances.submit("r-late", "deploy")
    val seen      = new Seen
    val view      = AguiStateView(c => Right(Some(ujson.Obj("checkpoint" -> c.id))))
    val follow    = instances.following(entry, seen.emit, AguiOptions.default.withStateView(view))
    instances.worker.start()
    eventually(streamed(seen.all) shouldBe "Deployed to")

    def states = seen.all.count(e => e.eventType == "STATE_SNAPSHOT" || e.eventType == "STATE_DELTA")
    val before = states
    val held   = new CopyOnWriteArrayList[RelayFrame]()
    instances.relay.loses = frame => held.add(frame)
    client.rest.countDown()
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    eventually(states should be > before)
    eventually(held.asScala.exists(_.envelope("last").bool) shouldBe true)
    streamed(seen.all) shouldBe "Deployed to"
    instances.relay.loses = _ => false
    held.asScala.foreach(instances.relay.publish)

    ended(follow)
    val events = checked(seen.all)
    streamed(events) shouldBe "Deployed to production"
    events.collect { case TextMessageStart(id) => id }.distinct should have size 2
    gaps(events) shouldBe empty
    answer(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
  }

  it should "say that the text of an attempt is void when another worker does the run again" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client, drainGrace = 50.millis)
    val entry     = instances.submit("r-again", "deploy")
    val seen      = new Seen
    val follow    = instances.following(entry, seen.emit)
    instances.worker.start()
    eventually(streamed(seen.all) shouldBe "Deployed to")
    client.shown = () => streamed(seen.all) == "Deployed toDeployed to"
    // stopped part-way, it gives the run back to the queue, and the next one goes on from the last checkpoint
    instances.worker.shutdown()
    instances.newWorker().start()
    ended(follow)

    val events = checked(seen.all)
    val texts  = events.collect { case TextMessageStart(id) => id }
    val voided = events.collect { case Custom(AguiMapper.AttemptDiscarded, v) => v("messageId").str }
    voided shouldBe texts.take(1)
    events.collect { case TextMessageContent(id, delta) if !voided.contains(id) => delta }.mkString shouldBe
      "Deployed to production"
    answer(events) shouldBe "Deployed to production"
    events.last shouldBe a[RunFinished]
  }

  it should "stop, leaving no subscription, when the client goes; the run goes on" in {
    val client    = new Halting("Deployed to production")
    val instances = new Instances(client)
    val entry     = instances.submit("r-gone", "deploy")
    val follow = instances.following(
      entry,
      e => if (e.eventType == "TEXT_MESSAGE_CONTENT") throw new java.io.IOException("broken pipe")
    )
    instances.worker.start()
    ended(follow)
    // the subscription's own thread leaves the relay as it ends, just after the cancel that ended it returned
    eventually(instances.relay.open.get shouldBe 0)
    instances.submitter.entry(None, entry).value.isOpen shouldBe true
    client.rest.countDown()
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
  }
}
