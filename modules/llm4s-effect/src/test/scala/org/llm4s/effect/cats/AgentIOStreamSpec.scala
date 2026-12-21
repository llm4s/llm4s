package org.llm4s.effect.cats

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.TestTimeLimit

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.agent.graph.{
  RunStartedDetails,
  Checkpointer,
  Commit,
  EventRecord,
  GraphError,
  GraphRuntime,
  InMemoryCheckpointer,
  RunEvent,
  RunStatus,
  StoredCheckpoint,
  StreamEvent,
  ThreadId
}
import org.llm4s.agent.{ Agent, AgentRun, AgentStatus }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.testkit.Fixtures
import org.llm4s.error.{ CancelledError, NetworkError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion, ToolCall, ToolCallId }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.Result
import org.scalatest.concurrent.Eventually
import org.scalatest.exceptions.TestFailedException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.concurrent.duration.*
import java.time.Instant

class AgentIOStreamSpec extends AnyFlatSpec with TestTimeLimit with Matchers with Eventually {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  private def completion(text: String): Completion =
    Completion(id = "id", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage(Some(text)))

  private def answering(text: String): LLMClient =
    new Fixtures.Scripted(_ => Right(completion(text)), () => Right(completion(text)))

  /** A store that refuses every commit carrying a `RunCompleted`: the run ends with no terminal event. */
  final private class NoTerminal extends Checkpointer {
    private val underlying = InMemoryCheckpointer()
    def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] =
      if (!commit.events.exists(_.event == RunEvent.RunCompleted)) underlying.commit(threadId, commit)
      else Left(ProcessingError("store", "store down"))
    def claim(threadId: ThreadId, request: org.llm4s.agent.graph.ClaimRequest) = underlying.claim(threadId, request)
    def renew(
      threadId: ThreadId,
      token: org.llm4s.agent.graph.FencingToken,
      ttl: scala.concurrent.duration.FiniteDuration
    ) =
      underlying.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: org.llm4s.agent.graph.FencingToken) = underlying.release(threadId, token)
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)       = underlying.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]           = underlying.latest(threadId)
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
    def prune(threadId: ThreadId, policy: org.llm4s.agent.graph.RetentionPolicy) = underlying.prune(threadId, policy)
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
    def claim(threadId: ThreadId, request: org.llm4s.agent.graph.ClaimRequest) = underlying.claim(threadId, request)
    def renew(
      threadId: ThreadId,
      token: org.llm4s.agent.graph.FencingToken,
      ttl: scala.concurrent.duration.FiniteDuration
    ) =
      underlying.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: org.llm4s.agent.graph.FencingToken) = underlying.release(threadId, token)
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)       = underlying.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]           = underlying.latest(threadId)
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
    def prune(threadId: ThreadId, policy: org.llm4s.agent.graph.RetentionPolicy) = underlying.prune(threadId, policy)
  }

  private def durableEvents(items: Vector[AgentStreamItem]): Vector[RunEvent] =
    items.collect { case AgentStreamItem.Event(StreamEvent.Durable(r)) => r.event }

  "AgentIO.stream" should "emit the run's events, then Done with its result" in {
    val agentIO = AgentIO[IO](Fixtures.agentOf(answering("hello"))())
    val items   = agentIO.stream(ThreadId("f1"), "hi").compile.toVector.unsafeRunSync()
    items.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("hello")
      case other                   => fail(s"last item was $other")
    }
    items.init.forall { case AgentStreamItem.Event(_) => true; case _ => false } shouldBe true
    durableEvents(items).head shouldBe RunEvent.RunStarted(RunStartedDetails(None, None))
    durableEvents(items).last shouldBe RunEvent.RunCompleted
  }

  it should "fail with the run's error" in {
    val client = new Fixtures.Scripted(
      _ => Left(NetworkError("down", None, "http://x")),
      () => Left(NetworkError("down", None, "http://x"))
    )
    val result = AgentIO[IO](Fixtures.agentOf(client)())
      .stream(ThreadId("f2"), "hi")
      .compile
      .toVector
      .attempt
      .unsafeRunSync()
    result match {
      case Left(e: LLMException) => Fixtures.causeOf(e.error) shouldBe a[NetworkError]
      case other                 => fail(s"expected an LLMException, got $other")
    }
  }

  it should "fail at once for a refused start" in {
    val result = AgentIO[IO](Fixtures.agentOf(answering("x"))())
      .stream(ThreadId("f3"), "  ")
      .compile
      .toVector
      .attempt
      .unsafeRunSync()
    result match {
      case Left(e: LLMException) => e.error shouldBe a[ValidationError]
      case other                 => fail(s"expected an LLMException, got $other")
    }
  }

  /** An agent whose model call parks until interrupted, and a latch opened once a turn is parked there. */
  private def parkingAgent(): (Agent, CountDownLatch) = {
    val parked = new CountDownLatch(1)
    val client = new Fixtures.Scripted(
      _ => Right(completion("x")),
      () => { parked.countDown(); Fixtures.parkUntilInterrupted(); Left(CancelledError("test")) }
    )
    (Fixtures.agentOf(client)(), parked)
  }

  /**
   * Starts a turn on `threadId` that holds it, runs `use` with it, then cancels the holder and waits for it to end
   * however `use` ends - as the ZIO spec does with `acquireReleaseWith` - so a failed assertion does not leave it
   * parked until the fixture's deadline.
   */
  private def withHolder[A](agent: Agent, threadId: ThreadId)(use: AgentRun => IO[A]): IO[A] =
    IO(agent.start(threadId, "hold").fold(e => fail(s"could not start the holder: $e"), identity))
      .bracket(use)(holder => IO.blocking { holder.cancel(); holder.await(): Unit })

  it should "fail at once, leaving the holder alone, when another run holds the thread" in {
    // a turn started directly on the agent holds the thread, parked in its model call until interrupted
    val (agent, parked) = parkingAgent()
    val threadId        = ThreadId("f3b")
    val agentIO         = AgentIO[IO](agent)
    val (streamed, recovered, holding) = withHolder(agent, threadId) { holder =>
      for {
        _         <- IO.blocking(parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true)
        streamed  <- agentIO.stream(threadId, "again").compile.toVector.attempt
        recovered <- agentIO.streamRecover(threadId).compile.toVector.attempt
        // read now: the assertion is evaluated after the release has cancelled the holder
        holding <- IO(holder.status)
      } yield (streamed, recovered, holding)
    }.unsafeRunSync()
    holding shouldBe RunStatus.Running
    Seq(streamed, recovered).foreach {
      case Left(e: LLMException) => e.error shouldBe a[GraphError.ThreadBusy]
      case other                 => fail(s"expected an LLMException, got $other")
    }
  }

  it should "cancel the holder, and wait for it to end, when an assertion with it fails" in {
    val (agent, parked) = parkingAgent()
    val held            = new AtomicReference[AgentRun](null)
    val result = withHolder(agent, ThreadId("f3c")) { holder =>
      IO.blocking {
        held.set(holder)
        parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        fail("an assertion failed")
      }
    }.attempt.unsafeRunSync()
    result.left.toOption.get shouldBe a[TestFailedException]
    // the release has run: the holder was cancelled and has ended, rather than parking until the deadline
    held.get.status should not be RunStatus.Running
  }

  it should "end, rather than hang, when the run ends without a terminal event" in {
    val agent = Fixtures.agentOf(answering("hello"))(_.withRuntime(GraphRuntime(NoTerminal())))
    val result = AgentIO[IO](agent)
      .stream(ThreadId("f4"), "hi")
      .compile
      .toVector
      .attempt
      .timeout(30.seconds)
      .unsafeRunSync()
    result match {
      case Left(e: LLMException) => e.error.message should include("store down")
      case other                 => fail(s"expected the run's error as an LLMException, got $other")
    }
  }

  it should "give a slow consumer a LiveGap for the deltas it missed, not cancel the run" in {
    // Far more live text than the stream's buffer and the subscription's queue hold together, sent
    // while the consumer is held on its first item until the run has committed RunCompleted - so by
    // construction most deltas are dropped, whatever the scheduling. The run's few durable events
    // must still all arrive: dropped live events never disconnect the subscription (#1387).
    val deltas = 3000
    val client = new Fixtures.Scripted(
      onChunk => {
        (0 until deltas).foreach(i => onChunk(Fixtures.chunk(i)))
        Right(completion("done"))
      },
      () => Right(completion("done"))
    )
    val store = SignalsCompletion()
    val held  = new AtomicInteger(0)
    val agent = Fixtures.agentOf(client)(_.withRuntime(GraphRuntime(store)).withStreaming())
    val items = AgentIO[IO](agent)
      .stream(ThreadId("f7"), "hi")
      .zipWithIndex
      // the consumer takes nothing more until the run has completed
      .evalTap { case (_, i) =>
        IO.blocking {
          if (i == 0 && store.completed.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS)) held.incrementAndGet(): Unit
        }
      }
      .map(_._1)
      .compile
      .toVector
      .timeout(60.seconds)
      .unsafeRunSync()
    held.get shouldBe 1
    val events = items.collect { case AgentStreamItem.Event(e) => e }
    val gaps   = events.collect { case StreamEvent.LiveGap(n) => n }.sum
    gaps should be > 0
    // every delta delivered or counted; ModelCallStarted is live too
    (events.count(_.isInstanceOf[StreamEvent.Live]) + gaps) should be >= deltas
    items.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("done")
      case other                   => fail(s"last item was $other")
    }
    durableEvents(items).last shouldBe RunEvent.RunCompleted
  }

  it should "cancel the run when the consumer stops early, releasing its subscription" in {
    val calls    = new AtomicInteger(0)
    val sent     = new CountDownLatch(1)
    val parked   = new CountDownLatch(1)
    val unparked = new CountDownLatch(1)
    // the first call floods the subscription with more live text than the buffer holds, then parks until
    // interrupted; the consumer stops after the first item
    val client = new Fixtures.Scripted(
      onChunk =>
        if (calls.getAndIncrement() == 0) {
          (0 until 3000).foreach(i => onChunk(Fixtures.chunk(i)))
          sent.countDown()
          parked.countDown()
          if (Fixtures.parkUntilInterrupted()) unparked.countDown()
          Left(org.llm4s.error.CancelledError("test"))
        } else Right(completion("recovered")),
      () => Right(completion("recovered"))
    )
    val runtime  = GraphRuntime.inMemory()
    val agent    = Fixtures.agentOf(client)(_.withRuntime(runtime).withStreaming())
    val threadId = ThreadId("f5")
    val first = AgentIO[IO](agent)
      .stream(threadId, "hi")
      .evalTap(_ => IO.blocking(sent.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS)))
      .take(1)
      .compile
      .toVector
      .timeout(60.seconds)
      .unsafeRunSync()
    first should have size 1
    parked.getCount shouldBe 0
    unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    // the run's subscription has ended
    eventually(runtime.liveSubscriptions(threadId) shouldBe 0)
    AgentIO[IO](agent).recover(threadId).unsafeRunSync().answer shouldBe Some("recovered")
  }

  it should "cancel the run when the stream is interrupted while the consumer waits for the next event" in {
    val calls    = new AtomicInteger(0)
    val parked   = new CountDownLatch(1)
    val unparked = new CountDownLatch(1)
    // the first call sends one delta, then parks mid-call until interrupted; later calls answer
    val client = new Fixtures.Scripted(
      onChunk =>
        if (calls.getAndIncrement() == 0) {
          onChunk(Fixtures.chunk(0))
          parked.countDown()
          if (Fixtures.parkUntilInterrupted()) unparked.countDown()
          Left(org.llm4s.error.CancelledError("test"))
        } else Right(completion("recovered")),
      () => Right(completion("recovered"))
    )
    val runtime  = GraphRuntime.inMemory()
    val agent    = Fixtures.agentOf(client)(_.withRuntime(runtime).withStreaming())
    val threadId = ThreadId("f8")
    val seen     = new AtomicInteger(0)
    val program = for {
      fiber <- AgentIO[IO](agent).stream(threadId, "hi").evalTap(_ => IO(seen.incrementAndGet())).compile.drain.start
      // the model is parked mid-call, so the consumer is blocked in the buffer's take
      _ <- IO.blocking(parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS))
      _ <- IO.blocking(Fixtures.awaitCondition(seen.get > 0))
      _ <- fiber.cancel
    } yield ()
    program.timeout(60.seconds).unsafeRunSync()
    unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true // the model call was interrupted
    eventually(runtime.liveSubscriptions(threadId) shouldBe 0)
    AgentIO[IO](agent).recover(threadId).unsafeRunSync().answer shouldBe Some("recovered")
  }

  "AgentIO.streamRecover" should "stream a recovered run to Done" in {
    val calls = new AtomicInteger(0)
    val client = new Fixtures.Scripted(
      _ => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back")),
      () => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back"))
    )
    val agentIO  = AgentIO[IO](Fixtures.agentOf(client)())
    val threadId = ThreadId("f6")
    agentIO.stream(threadId, "hi").compile.drain.attempt.unsafeRunSync().isLeft shouldBe true
    val items = agentIO.streamRecover(threadId).compile.toVector.unsafeRunSync()
    items.last match {
      case AgentStreamItem.Done(r) => r.answer shouldBe Some("back")
      case other                   => fail(s"last item was $other")
    }
    durableEvents(items).last shouldBe RunEvent.RunCompleted
  }

  "AgentIO.streamResume" should "stream a parked run to Done" in {
    val echoTool = ToolBuilder[String](
      "echo",
      "echoes",
      Schema.`object`[Map[String, Any]]("params").withRequiredField("v", Schema.string("value"))
    ).withHandler(_.getString("v")).build().fold(e => fail(s"could not build tool: $e"), identity)
    val tools = ToolRegistry.of(Seq(echoTool)).fold(e => fail(s"could not build registry: $e"), identity)
    val toolReply = Completion(
      id = "t0",
      created = Instant.EPOCH,
      model = ModelName("m"),
      message =
        AssistantMessage("", Seq(ToolCall(id = ToolCallId("call-0"), name = "echo", arguments = ujson.Obj("v" -> "x"))))
    )
    val calls = new AtomicInteger(0)
    val client = new Fixtures.Scripted(
      _ => Right(if (calls.getAndIncrement() == 0) toolReply else completion("shipped")),
      () => Right(if (calls.getAndIncrement() == 0) toolReply else completion("shipped"))
    )
    val agentIO = AgentIO[IO](
      Fixtures.agentOf(client)(
        _.withTools(tools).withMiddleware(new ApprovalMiddleware(r => Some(s"review ${r.call.id}")))
      )
    )
    val parked = agentIO.run("go").unsafeRunSync()
    val ids = parked.status match {
      case AgentStatus.Suspended(suspension) => suspension.approvals.map(_._1)
      case other                             => fail(s"expected Suspended, got $other")
    }
    ids should have size 1
    val items = agentIO.streamResume(parked.threadId, Map(parked.approve(ids.head))).compile.toVector.unsafeRunSync()
    items.last match {
      case AgentStreamItem.Done(r) => r.status shouldBe AgentStatus.Completed("shipped")
      case other                   => fail(s"last item was $other")
    }
    durableEvents(items).last shouldBe RunEvent.RunCompleted
  }
}
