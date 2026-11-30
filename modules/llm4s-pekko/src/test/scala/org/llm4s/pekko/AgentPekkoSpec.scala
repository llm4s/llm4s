package org.llm4s.pekko

import org.llm4s.types.ProviderModelTypes.ModelName
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.Done
import org.apache.pekko.stream.scaladsl.{ Keep, Sink }
import org.apache.pekko.stream.testkit.scaladsl.TestSink
import org.llm4s.agent.{ AgentBuilder, AgentRun, AgentStatus }
import org.llm4s.agent.graph.{
  RunStartedDetails,
  Checkpointer,
  ClaimRequest,
  Commit,
  EventRecord,
  FencingToken,
  GraphError,
  GraphRuntime,
  InMemoryCheckpointer,
  RetentionPolicy,
  RunEvent,
  RunStatus,
  StoredCheckpoint,
  StreamEvent,
  ThreadId
}
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.error.{ CancelledError, NetworkError, ProcessingError, SimpleError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.exceptions.TestFailedException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.*

import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration.*
import scala.util.Using
import scala.util.Using.Releasable
import java.time.Instant

class AgentPekkoSpec extends AnyFlatSpec with TestTimeLimit with Matchers with BeforeAndAfterAll {

  implicit private val system: ActorSystem  = ActorSystem("agent-pekko-spec")
  implicit private val ec: ExecutionContext = ExecutionContext.global

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds): Unit
    super.afterAll()
  }

  private val Patience = 60.seconds

  private def completion(text: String): Completion =
    Completion(id = "id", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage(Some(text)))

  private def answering(text: String): LLMClient =
    new Fixtures.Scripted(_ => Right(completion(text)), () => Right(completion(text)))

  private def pekko(client: LLMClient)(configure: AgentBuilder => AgentBuilder = identity): AgentPekko =
    AgentPekko(Fixtures.agentOf(client)(configure))

  private def items(source: org.apache.pekko.stream.scaladsl.Source[AgentStreamItem, ?]): Vector[AgentStreamItem] =
    Await.result(source.runWith(Sink.seq), Patience).toVector

  private def failureOf(source: org.apache.pekko.stream.scaladsl.Source[AgentStreamItem, ?]): LLMException =
    Await.result(source.runWith(Sink.seq).failed, Patience) match {
      case e: LLMException => e
      case other           => fail(s"expected an LLMException, got $other")
    }

  private def durableEvents(all: Vector[AgentStreamItem]): Vector[RunEvent] =
    all.collect { case AgentStreamItem.Event(StreamEvent.Durable(r)) => r.event }

  /** A store that refuses every commit carrying a `RunCompleted`: the run ends with no terminal event. */
  final private class NoTerminal extends Checkpointer {
    private val underlying = InMemoryCheckpointer()
    def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] =
      if (!commit.events.exists(_.event == RunEvent.RunCompleted)) underlying.commit(threadId, commit)
      else Left(ProcessingError("store", "store down"))
    def claim(threadId: ThreadId, request: ClaimRequest)                    = underlying.claim(threadId, request)
    def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration) = underlying.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: FencingToken)                    = underlying.release(threadId, token)
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)    = underlying.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]        = underlying.latest(threadId)
    def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
      underlying.eventsAfter(threadId, afterSeq, limit)
    def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] =
      underlying.compactEvents(threadId, beforeSeq)
    def deleteThread(
      threadId: ThreadId,
      token: org.llm4s.agent.graph.FencingToken,
      fence: Option[(ThreadId, org.llm4s.agent.graph.FencingToken)]
    ): Result[Unit] =
      underlying.deleteThread(threadId, token, fence)
    def history(threadId: ThreadId, before: Option[String], limit: Int) = underlying.history(threadId, before, limit)
    def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = underlying.children(parent, after, limit)
    def threads(query: org.llm4s.agent.graph.ThreadQuery)               = underlying.threads(query)
    def incompleteThreads(
      tenantId: Option[org.llm4s.agent.graph.TenantId],
      after: Option[org.llm4s.agent.graph.ThreadCursor],
      limit: Int
    ) = underlying.incompleteThreads(tenantId, after, limit)
    def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
      underlying.latestOfRuns(threadId, runIds)
    def sweep(
      policy: org.llm4s.agent.graph.SweepPolicy,
      after: Option[org.llm4s.agent.graph.ThreadId],
      guard: org.llm4s.agent.graph.SweepGuard
    ) =
      underlying.sweep(policy, after, guard)
    def checkpoint(threadId: ThreadId, checkpointId: String) = underlying.checkpoint(threadId, checkpointId)
    def prune(threadId: ThreadId, policy: RetentionPolicy)   = underlying.prune(threadId, policy)
  }

  /** An in-memory store that opens `completed` once a commit carrying `RunCompleted` is stored. */
  final private class SignalsCompletion extends Checkpointer {
    private val underlying = InMemoryCheckpointer()
    val completed          = new CountDownLatch(1)
    def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] = {
      val stored = underlying.commit(threadId, commit)
      if (commit.events.exists(_.event == RunEvent.RunCompleted)) completed.countDown()
      stored
    }
    def claim(threadId: ThreadId, request: ClaimRequest)                    = underlying.claim(threadId, request)
    def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration) = underlying.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: FencingToken)                    = underlying.release(threadId, token)
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)    = underlying.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]        = underlying.latest(threadId)
    def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
      underlying.eventsAfter(threadId, afterSeq, limit)
    def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] =
      underlying.compactEvents(threadId, beforeSeq)
    def deleteThread(
      threadId: ThreadId,
      token: org.llm4s.agent.graph.FencingToken,
      fence: Option[(ThreadId, org.llm4s.agent.graph.FencingToken)]
    ): Result[Unit] =
      underlying.deleteThread(threadId, token, fence)
    def history(threadId: ThreadId, before: Option[String], limit: Int) = underlying.history(threadId, before, limit)
    def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = underlying.children(parent, after, limit)
    def threads(query: org.llm4s.agent.graph.ThreadQuery)               = underlying.threads(query)
    def incompleteThreads(
      tenantId: Option[org.llm4s.agent.graph.TenantId],
      after: Option[org.llm4s.agent.graph.ThreadCursor],
      limit: Int
    ) = underlying.incompleteThreads(tenantId, after, limit)
    def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
      underlying.latestOfRuns(threadId, runIds)
    def sweep(
      policy: org.llm4s.agent.graph.SweepPolicy,
      after: Option[org.llm4s.agent.graph.ThreadId],
      guard: org.llm4s.agent.graph.SweepGuard
    ) =
      underlying.sweep(policy, after, guard)
    def checkpoint(threadId: ThreadId, checkpointId: String) = underlying.checkpoint(threadId, checkpointId)
    def prune(threadId: ThreadId, policy: RetentionPolicy)   = underlying.prune(threadId, policy)
  }

  /**
   * An in-memory store whose claim release, the last thing a run does before its result is set, opens `releasing`
   * and then waits for `let`: it holds a run that has ended, with its subscription already over, on its thread.
   */
  final private class SlowRelease extends Checkpointer {
    private val underlying                                                      = InMemoryCheckpointer()
    val releasing                                                               = new CountDownLatch(1)
    val let                                                                     = new CountDownLatch(1)
    def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] = underlying.commit(threadId, commit)
    def claim(threadId: ThreadId, request: ClaimRequest)                        = underlying.claim(threadId, request)
    def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration)     = underlying.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: FencingToken) = {
      releasing.countDown()
      // the run's own thread, which the cancel interrupts: keep holding it
      Fixtures.awaitUninterruptibly(let): Unit
      underlying.release(threadId, token)
    }
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey) = underlying.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]     = underlying.latest(threadId)
    def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
      underlying.eventsAfter(threadId, afterSeq, limit)
    def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] =
      underlying.compactEvents(threadId, beforeSeq)
    def deleteThread(
      threadId: ThreadId,
      token: org.llm4s.agent.graph.FencingToken,
      fence: Option[(ThreadId, org.llm4s.agent.graph.FencingToken)]
    ): Result[Unit] =
      underlying.deleteThread(threadId, token, fence)
    def history(threadId: ThreadId, before: Option[String], limit: Int) = underlying.history(threadId, before, limit)
    def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = underlying.children(parent, after, limit)
    def threads(query: org.llm4s.agent.graph.ThreadQuery)               = underlying.threads(query)
    def incompleteThreads(
      tenantId: Option[org.llm4s.agent.graph.TenantId],
      after: Option[org.llm4s.agent.graph.ThreadCursor],
      limit: Int
    ) = underlying.incompleteThreads(tenantId, after, limit)
    def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
      underlying.latestOfRuns(threadId, runIds)
    def sweep(
      policy: org.llm4s.agent.graph.SweepPolicy,
      after: Option[org.llm4s.agent.graph.ThreadId],
      guard: org.llm4s.agent.graph.SweepGuard
    ) =
      underlying.sweep(policy, after, guard)
    def checkpoint(threadId: ThreadId, checkpointId: String) = underlying.checkpoint(threadId, checkpointId)
    def prune(threadId: ThreadId, policy: RetentionPolicy)   = underlying.prune(threadId, policy)
  }

  /** The first stream call sends one delta, then parks until interrupted (opening `unparked`); later calls answer. */
  final private class ParksFirstCall {
    val calls    = new AtomicInteger(0)
    val parked   = new CountDownLatch(1)
    val unparked = new CountDownLatch(1)
    val client = new Fixtures.Scripted(
      onChunk =>
        if (calls.getAndIncrement() == 0) {
          onChunk(Fixtures.chunk(0))
          parked.countDown()
          if (Fixtures.parkUntilInterrupted()) unparked.countDown()
          Left(CancelledError("test"))
        } else Right(completion("recovered")),
      () => Right(completion("recovered"))
    )
  }

  final case class EchoResult(value: String)
  object EchoResult { implicit val rw: ReadWriter[EchoResult] = macroRW }

  private val echoTool = ToolBuilder[EchoResult](
    "echo",
    "echoes",
    Schema.`object`[Map[String, Any]]("params").withRequiredField("v", Schema.string("value"))
  ).withHandler(ex => ex.getString("v").map(EchoResult(_))).build() match {
    case Right(t) => t
    case Left(e)  => fail(s"could not build tool: $e")
  }

  private def tools: ToolRegistry = ToolRegistry.of(Seq(echoTool)).toOption.get

  private def toolCall(i: Int): Completion = {
    val calls = Seq(ToolCall(id = ToolCallId(s"call-$i"), name = "echo", arguments = ujson.Obj("v" -> "x")))
    Completion(id = s"t$i", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage("", calls))
  }

  /** Records every request; answers with `reply(callIndex)`. */
  final private class Recording(reply: Int => Completion) extends LLMClient {
    val conversations = new CopyOnWriteArrayList[Conversation]()
    val calls         = new AtomicInteger(0)
    def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
      val i = calls.getAndIncrement()
      conversations.add(c)
      Right(reply(i))
    }
    def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] =
      complete(c, o)
    def contextWindow: Int     = 8192
    def reserveCompletion: Int = 512
  }

  // ---- stream ------------------------------------------------------------------------------------------------

  "AgentPekko.stream" should "emit the run's events, then Done with its result" in {
    val all = items(pekko(answering("hello"))().stream(ThreadId("p1"), "hi"))
    all.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("hello")
      case other                   => fail(s"last item was $other")
    }
    all.init.forall { case AgentStreamItem.Event(_) => true; case _ => false } shouldBe true
    durableEvents(all).head shouldBe RunEvent.RunStarted(RunStartedDetails(None, None))
    durableEvents(all).last shouldBe RunEvent.RunCompleted
  }

  it should "end with exactly one Done" in {
    val all = items(pekko(answering("hello"))().stream(ThreadId("p1b"), "hi"))
    all.count { case AgentStreamItem.Done(_) => true; case _ => false } shouldBe 1
  }

  it should "fail with the run's error" in {
    val client = new Fixtures.Scripted(
      _ => Left(NetworkError("down", None, "http://x")),
      () => Left(NetworkError("down", None, "http://x"))
    )
    Fixtures.causeOf(failureOf(pekko(client)().stream(ThreadId("p2"), "hi")).error) shouldBe a[NetworkError]
  }

  it should "fail at once for a refused start" in {
    failureOf(pekko(answering("x"))().stream(ThreadId("p3"), "  ")).error shouldBe a[ValidationError]
  }

  /** An agent whose model call parks until interrupted, and a latch opened once a turn is parked there. */
  private def parkingAgent(): (org.llm4s.agent.Agent, CountDownLatch) = {
    val parked = new CountDownLatch(1)
    val client = new Fixtures.Scripted(
      _ => Right(completion("x")),
      () => { parked.countDown(); Fixtures.parkUntilInterrupted(); Left(CancelledError("test")) }
    )
    (Fixtures.agentOf(client)(), parked)
  }

  /**
   * Runs `body` with `holder`, then cancels the holder however `body` ends - as the ZIO spec does with
   * `acquireReleaseWith` - so a failed assertion does not leave it parked until the fixture's deadline.
   */
  private def withHolder[A](holder: AgentRun)(body: AgentRun => A): A = {
    // cancels the holder and waits for it to end
    val release: Releasable[AgentRun] = run => { run.cancel(); run.await(): Unit }
    Using.resource(holder)(body)(using release)
  }

  it should "fail at once, leaving the holder alone, when another run holds the thread" in {
    // a turn started directly on the agent holds the thread, parked in its model call until interrupted
    val (agent, parked) = parkingAgent()
    val threadId        = ThreadId("p3b")
    val holder          = agent.start(threadId, "hold").fold(e => fail(s"could not start the holder: $e"), identity)
    val (streamed, recovered, holding) = withHolder(holder) { holder =>
      parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      val agentPekko = AgentPekko(agent)
      val streamed   = Await.result(agentPekko.stream(threadId, "again").runWith(Sink.seq).failed, Patience)
      val recovered  = Await.result(agentPekko.streamRecover(threadId).runWith(Sink.seq).failed, Patience)
      // read now: the assertion is evaluated after the holder has been cancelled
      (streamed, recovered, holder.status)
    }
    holding shouldBe RunStatus.Running
    Seq(streamed, recovered).foreach {
      case e: LLMException => e.error shouldBe a[GraphError.ThreadBusy]
      case other           => fail(s"expected an LLMException, got $other")
    }
  }

  it should "cancel the holder, and wait for it to end, when an assertion with it fails" in {
    val (agent, parked) = parkingAgent()
    val holder = agent.start(ThreadId("p3c"), "hold").fold(e => fail(s"could not start the holder: $e"), identity)
    parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    a[TestFailedException] should be thrownBy withHolder(holder)(_ => fail("an assertion failed"))
    // the release has run: the holder was cancelled and has ended, rather than parking until the deadline
    holder.status should not be RunStatus.Running
  }

  it should "end, rather than hang, when the run ends without a terminal event" in {
    val agent = pekko(answering("hello"))(_.withRuntime(GraphRuntime(new NoTerminal)))
    failureOf(agent.stream(ThreadId("p4"), "hi")).error.message should include("store down")
  }

  it should "give a slow consumer a LiveGap for the deltas it missed, not cancel the run" in {
    // Far more live text than the buffers hold, sent while the consumer is held on its first item until the run
    // has committed RunCompleted - so most deltas are dropped, whatever the scheduling. The run's durable events
    // must still all arrive: dropped live events never disconnect the subscription.
    val deltas = 3000
    val client = new Fixtures.Scripted(
      onChunk => {
        (0 until deltas).foreach(i => onChunk(Fixtures.chunk(i)))
        Right(completion("done"))
      },
      () => Right(completion("done"))
    )
    val store = new SignalsCompletion
    val agent = pekko(client)(_.withRuntime(GraphRuntime(store)).withStreaming())
    val probe = agent.stream(ThreadId("p5"), "hi").runWith(TestSink[AgentStreamItem]())
    probe.request(1)
    val first = probe.within(Patience)(probe.expectNext())
    store.completed.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    // `toStrict` drains until the stream completes. `receiveWithin(Patience, n)` returned only after `n` items or the
    // whole of `Patience`, and the stream ends long before 100000 items, so this test used to take a full minute.
    val rest = probe.toStrict(Patience)
    val all  = (first +: rest).toVector

    val events = all.collect { case AgentStreamItem.Event(e) => e }
    val gaps   = events.collect { case StreamEvent.LiveGap(n) => n }.sum
    gaps should be > 0
    // every delta delivered or counted; ModelCallStarted is live too
    (events.count(_.isInstanceOf[StreamEvent.Live]) + gaps) should be >= deltas
    all.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("done")
      case other                   => fail(s"last item was $other")
    }
    durableEvents(all).last shouldBe RunEvent.RunCompleted
  }

  it should "cancel the run when the consumer stops early, releasing its subscription" in {
    val calls    = new AtomicInteger(0)
    val sent     = new CountDownLatch(1)
    val unparked = new CountDownLatch(1)
    // the first call floods the subscription with more live text than the buffer holds, then parks until
    // interrupted; the consumer stops after the first item
    val client = new Fixtures.Scripted(
      onChunk =>
        if (calls.getAndIncrement() == 0) {
          (0 until 3000).foreach(i => onChunk(Fixtures.chunk(i)))
          sent.countDown()
          if (Fixtures.parkUntilInterrupted()) unparked.countDown()
          Left(CancelledError("test"))
        } else Right(completion("recovered")),
      () => Right(completion("recovered"))
    )
    val runtime  = GraphRuntime.inMemory()
    val agent    = pekko(client)(_.withRuntime(runtime).withStreaming())
    val threadId = ThreadId("p6")
    val (done, taken) = agent
      .stream(threadId, "hi")
      .map { item =>
        // the model call has started and flooded the subscription before the consumer stops
        sent.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS): Unit
        item
      }
      .take(1)
      .toMat(Sink.seq)(Keep.both)
      .run()
    Await.result(taken, Patience) should have size 1
    // the turn has ended and released its thread, so recover is not refused as busy
    Await.result(done, Patience) shouldBe Done
    unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    Fixtures.awaitCondition(runtime.liveSubscriptions(threadId) == 0) shouldBe true
    Await.result(agent.recover(threadId), Patience).answer shouldBe Some("recovered")
  }

  it should "cancel the run when the stream is cancelled while the consumer waits for the next event" in {
    val model         = new ParksFirstCall
    val runtime       = GraphRuntime.inMemory()
    val agent         = pekko(model.client)(_.withRuntime(runtime).withStreaming())
    val threadId      = ThreadId("p7")
    val (done, probe) = agent.stream(threadId, "hi").toMat(TestSink[AgentStreamItem]())(Keep.both).run()
    probe.request(1000)
    // the model is parked mid-call, so the consumer is waiting for the next event
    model.parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    probe.within(Patience)(probe.expectNext())
    probe.cancel()
    // the turn has ended and released its thread, so recover is not refused as busy (#1822)
    Await.result(done, Patience) shouldBe Done
    model.unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true // the model call was interrupted
    Fixtures.awaitCondition(runtime.liveSubscriptions(threadId) == 0) shouldBe true
    Await.result(agent.recover(threadId), Patience).answer shouldBe Some("recovered")
  }

  it should "keep its Future[Done] pending until the cancelled turn has released its thread" in {
    // The store holds the cancelled run in its claim release - after the run's subscription has ended, before the
    // thread is free - so the window in which a recover is refused as busy is held open, whatever the scheduling.
    val model         = new ParksFirstCall
    val store         = new SlowRelease
    val runtime       = GraphRuntime(store)
    val agent         = pekko(model.client)(_.withRuntime(runtime).withStreaming())
    val threadId      = ThreadId("p7b")
    val (done, probe) = agent.stream(threadId, "hi").toMat(TestSink[AgentStreamItem]())(Keep.both).run()
    probe.request(1000)
    model.parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    probe.within(Patience)(probe.expectNext())
    probe.cancel()
    store.releasing.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    // what the spec used to wait for before recovering (#1822): the run's subscription ends before its claim is released
    Fixtures.awaitCondition(runtime.liveSubscriptions(threadId) == 0) shouldBe true
    // the subscription is over, but the turn still holds the thread: the stream's Future[Done] is not complete
    done.isCompleted shouldBe false
    Await.result(agent.recover(threadId).failed, Patience) match {
      case e: LLMException => e.error shouldBe a[GraphError.ThreadBusy]
      case other           => fail(s"expected an LLMException, got $other")
    }
    store.let.countDown()
    Await.result(done, Patience) shouldBe Done
    Await.result(agent.recover(threadId), Patience).answer shouldBe Some("recovered")
  }

  it should "complete its Future[Done] by the time a completed turn's stream completes" in {
    val (done, all) =
      pekko(answering("hello"))().stream(ThreadId("p7c"), "hi").toMat(Sink.seq)(Keep.both).run()
    Await.result(all, Patience).last shouldBe a[AgentStreamItem.Done]
    done.isCompleted shouldBe true
  }

  it should "complete its Future[Done], not fail it, for a refused start" in {
    val (done, all) = pekko(answering("x"))().stream(ThreadId("p7d"), "  ").toMat(Sink.seq)(Keep.both).run()
    Await.result(all.failed, Patience) shouldBe a[LLMException]
    Await.result(done, Patience) shouldBe Done
  }

  it should "start the turn once per materialization, and only when materialized" in {
    val client = new Recording(_ => completion("hi"))
    val source = pekko(client)().stream(ThreadId("p8"), "hello")
    client.calls.get() shouldBe 0
    items(source).last shouldBe a[AgentStreamItem.Done]
    items(source).last shouldBe a[AgentStreamItem.Done]
    client.calls.get() shouldBe 2
  }

  it should "fail at once for a buffer below 1" in {
    val client = new Recording(_ => completion("hi"))
    failureOf(pekko(client)().stream(ThreadId("p9"), "hello", bufferSize = 0)).error shouldBe a[ValidationError]
    client.calls.get() shouldBe 0
  }

  "AgentPekko.streamRecover" should "stream a recovered run to Done" in {
    val calls = new AtomicInteger(0)
    val client = new Fixtures.Scripted(
      _ => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back")),
      () => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back"))
    )
    val agent    = pekko(client)()
    val threadId = ThreadId("p10")
    failureOf(agent.stream(threadId, "hi"))
    val all = items(agent.streamRecover(threadId))
    all.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("back")
      case other                   => fail(s"last item was $other")
    }
    durableEvents(all).last shouldBe RunEvent.RunCompleted
  }

  "AgentPekko.streamResume" should "stream a turn parked on an approval to Done once it is approved" in {
    val client = new Recording(i => if (i == 0) toolCall(0) else completion("shipped"))
    val agent =
      pekko(client)(_.withTools(tools).withMiddleware(new ApprovalMiddleware(r => Some(s"review ${r.call.id}"))))
    val parked = Await.result(agent.run("go"), Patience)
    val ids = parked.status match {
      case AgentStatus.Suspended(suspension) => suspension.approvals.map(_._1)
      case other                             => fail(s"expected Suspended, got $other")
    }
    ids should have size 1
    val all = items(agent.streamResume(parked.threadId, Map(parked.approve(ids.head))))
    all.last match {
      case AgentStreamItem.Done(r) => r.status shouldBe AgentStatus.Completed("shipped")
      case other                   => fail(s"last item was $other")
    }
  }

  // ---- Futures -----------------------------------------------------------------------------------------------

  "AgentPekko.run" should "return an AgentResult with Completed status when the agent finishes" in {
    Await.result(pekko(answering("4"))().run("What is 2+2?"), Patience).status shouldBe AgentStatus.Completed("4")
  }

  it should "include the query in the conversation" in {
    val result = Await.result(pekko(answering("answer"))().run("my query"), Patience)
    result.messages.map(_.content) should contain("my query")
  }

  it should "fail with an LLMException carrying the run's error when the LLM call fails" in {
    val client  = new Fixtures.Scripted(_ => Left(SimpleError("agent-fail")), () => Left(SimpleError("agent-fail")))
    val failure = Await.result(pekko(client)().run("q").failed, Patience)
    failure match {
      case e: LLMException => Fixtures.causeOf(e.error) shouldBe SimpleError("agent-fail")
      case other           => fail(s"expected an LLMException, got $other")
    }
  }

  it should "fail with a ValidationError for a blank query" in {
    Await.result(pekko(answering("x"))().run("  ").failed, Patience) match {
      case e: LLMException => e.error shouldBe a[ValidationError]
      case other           => fail(s"expected an LLMException, got $other")
    }
  }

  "AgentPekko.continueConversation" should "answer a follow-up on the same thread" in {
    val agent = pekko(answering("6"))()
    val s1    = Await.result(agent.run("What is 2+2?"), Patience)
    val s2    = Await.result(agent.continueConversation(s1, "And 3+3?"), Patience)
    s2.status shouldBe AgentStatus.Completed("6")
    s2.threadId shouldBe s1.threadId
    s2.messages.map(_.content) should contain("And 3+3?")
  }

  it should "fail with an LLMException when the continuation fails" in {
    val calls = new AtomicInteger(0)
    val client = new Fixtures.Scripted(
      _ => if (calls.getAndIncrement() == 0) Right(completion("4")) else Left(SimpleError("agent-fail")),
      () => if (calls.getAndIncrement() == 0) Right(completion("4")) else Left(SimpleError("agent-fail"))
    )
    val agent = pekko(client)()
    val s1    = Await.result(agent.run("First"), Patience)
    Await.result(agent.continueConversation(s1, "Follow-up").failed, Patience) shouldBe a[LLMException]
  }

  "AgentPekko.recover" should "complete a run that failed with a provider error" in {
    val calls = new AtomicInteger(0)
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
        calls.getAndIncrement() match {
          case 0 => Right(toolCall(0))
          case 1 => Left(SimpleError("provider down"))
          case _ => Right(completion("recovered"))
        }
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] =
        complete(c, o)
      def contextWindow: Int     = 8192
      def reserveCompletion: Int = 512
    }
    val (capture, thread) = Fixtures.threadCapture()
    val agent             = pekko(client)(_.withTools(tools).withMiddleware(capture))
    // a named thread, left for recover: a one-shot run forgets a failed turn's (#3415)
    val failed =
      Await.result(agent.stream(org.llm4s.agent.graph.ThreadId("failed"), "go").runWith(Sink.ignore).failed, Patience)
    Fixtures.causeOf(failed.asInstanceOf[LLMException].error) shouldBe SimpleError("provider down")
    Await.result(agent.recover(thread.get().get), Patience).status shouldBe AgentStatus.Completed("recovered")
  }

  "AgentPekko.abandon" should "close a run that failed with a provider error, leaving nothing to recover" in {
    val calls = new AtomicInteger(0)
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
        calls.getAndIncrement() match {
          case 0 => Right(toolCall(0))
          case _ => Left(SimpleError("provider down"))
        }
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] =
        complete(c, o)
      def contextWindow: Int     = 8192
      def reserveCompletion: Int = 512
    }
    val (capture, thread) = Fixtures.threadCapture()
    val agent             = pekko(client)(_.withTools(tools).withMiddleware(capture))
    Await.result(
      agent.stream(org.llm4s.agent.graph.ThreadId("abandoned"), "go").runWith(Sink.ignore).failed,
      Patience
    ) shouldBe a[LLMException]
    val threadId = thread.get().get
    Await.result(agent.abandon(threadId, "abandoned: the provider is down"), Patience) shouldBe (())
    // the run is closed, not continued: no model call was made, and neither recover nor abandon finds one to act on
    calls.get shouldBe 2
    // one after the other: two calls at once on one thread would find each other holding it
    Seq[() => Future[Any]](() => agent.recover(threadId), () => agent.abandon(threadId)).foreach { refused =>
      Fixtures.causeOf(Await.result(refused().failed, Patience).asInstanceOf[LLMException].error) shouldBe
        GraphError.NothingToRecover(threadId.value)
    }
    calls.get shouldBe 2
  }

  "AgentPekko.resume" should "complete a turn parked on an approval once it is approved" in {
    val client = new Recording(i => if (i == 0) toolCall(0) else completion("shipped"))
    val agent =
      pekko(client)(_.withTools(tools).withMiddleware(new ApprovalMiddleware(r => Some(s"review ${r.call.id}"))))
    val parked = Await.result(agent.run("go"), Patience)
    val ids = parked.status match {
      case AgentStatus.Suspended(suspension) => suspension.approvals.map(_._1)
      case other                             => fail(s"expected Suspended, got $other")
    }
    val done = Await.result(agent.resume(parked.threadId, Map(parked.approve(ids.head))), Patience)
    done.status shouldBe AgentStatus.Completed("shipped")
  }

  "LLMClientPekko.agent" should "apply the configuration to the agent" in {
    val client = new Recording(_ => completion("x"))
    val agent  = LLMClientPekko(client).agent("assistant")(_.withSystemPrompt("CONFIGURED")).toOption.get
    Await.result(agent.run("q"), Patience).status shouldBe AgentStatus.Completed("x")
    client.conversations.get(0).messages.collect { case m: SystemMessage => m.content }.head should include(
      "CONFIGURED"
    )
  }
}
