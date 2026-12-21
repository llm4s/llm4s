package org.llm4s.zio

import org.llm4s.types.ProviderModelTypes.ModelName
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
import org.llm4s.agent.AgentStatus
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.testkit.Fixtures
import org.llm4s.error.{ CancelledError, NetworkError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion, ToolCall, ToolCallId }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.Result
import zio.{ Chunk, ZIO, durationInt }
import zio.test.*

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import java.time.Instant

object AgentZStreamSpec extends ZIOSpecDefault {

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

  private def durableEvents(items: Chunk[AgentStreamItem]): Vector[RunEvent] =
    items.toVector.collect { case AgentStreamItem.Event(StreamEvent.Durable(r)) => r.event }

  val spec = suite("AgentZ.stream")(
    test("emits the run's events, then Done with its result") {
      AgentZ(Fixtures.agentOf(answering("hello"))()).stream(ThreadId("z1"), "hi").runCollect.map { items =>
        val doneOk = items.last match {
          case AgentStreamItem.Done(r) => r.answer == Some("hello")
          case _                       => false
        }
        val eventsOk = items.init.forall { case AgentStreamItem.Event(_) => true; case _ => false }
        val durable  = durableEvents(items)
        assertTrue(
          doneOk,
          eventsOk,
          durable.head == RunEvent.RunStarted(RunStartedDetails(None, None)),
          durable.last == RunEvent.RunCompleted
        )
      }
    },
    test("fails with the run's error") {
      val client = new Fixtures.Scripted(
        _ => Left(NetworkError("down", None, "http://x")),
        () => Left(NetworkError("down", None, "http://x"))
      )
      AgentZ(Fixtures.agentOf(client)())
        .stream(ThreadId("z2"), "hi")
        .runCollect
        .flip
        .map(e => assertTrue(Fixtures.causeOf(e).isInstanceOf[NetworkError]))
    },
    test("fails at once for a refused start") {
      AgentZ(Fixtures.agentOf(answering("x"))())
        .stream(ThreadId("z3"), "  ")
        .runCollect
        .flip
        .map(e => assertTrue(e.isInstanceOf[ValidationError]))
    },
    test("fails at once, leaving the holder alone, when another run holds the thread") {
      // a turn started directly on the agent holds the thread, parked in its model call until interrupted
      val parked = new CountDownLatch(1)
      val client = new Fixtures.Scripted(
        _ => Right(completion("x")),
        () => { parked.countDown(); Fixtures.parkUntilInterrupted(); Left(CancelledError("test")) }
      )
      val agent    = Fixtures.agentOf(client)()
      val threadId = ThreadId("z3b")
      val agentZ   = AgentZ(agent)
      ZIO.acquireReleaseWith(
        ZIO.fromEither(agent.start(threadId, "hold")).orDieWith(e => new RuntimeException(e.message))
      )(holder => ZIO.succeedBlocking { holder.cancel(); holder.await(): Unit }) { holder =>
        for {
          _         <- ZIO.succeedBlocking(parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS))
          streamed  <- agentZ.stream(threadId, "again").runCollect.flip
          recovered <- agentZ.streamRecover(threadId).runCollect.flip
          // read now: the assertion is evaluated after the release has cancelled the holder
          holding <- ZIO.succeed(holder.status)
        } yield assertTrue(
          streamed.isInstanceOf[GraphError.ThreadBusy],
          recovered.isInstanceOf[GraphError.ThreadBusy],
          holding == RunStatus.Running
        )
      }
    },
    test("ends, rather than hangs, when the run ends without a terminal event") {
      val agent = Fixtures.agentOf(answering("hello"))(_.withRuntime(GraphRuntime(NoTerminal())))
      AgentZ(agent)
        .stream(ThreadId("z4"), "hi")
        .runCollect
        .flip
        .timeoutFail(new RuntimeException("stream hung"))(30.seconds)
        .map(e => assertTrue(e.toString.contains("store down")))
    },
    test("a slow consumer gets a LiveGap for the deltas it missed, and the run completes") {
      // Far more live text than the stream's buffer and the subscription's queue hold together, sent
      // while the consumer is held on its first item until the run has committed RunCompleted - so
      // by construction most deltas are dropped, whatever the scheduling. The run's few durable
      // events must still all arrive: dropped live events never disconnect the subscription (#1387).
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
      AgentZ(agent)
        .stream(ThreadId("z7"), "hi")
        .zipWithIndex
        // the consumer takes nothing more until the run has completed
        .tap { case (_, i) =>
          ZIO.attemptBlocking {
            if (i == 0 && store.completed.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS))
              held.incrementAndGet(): Unit
          }.orDie
        }
        .map(_._1)
        .runCollect
        .timeoutFail(new RuntimeException("hung"))(60.seconds)
        .map { items =>
          val events = items.toVector.collect { case AgentStreamItem.Event(e) => e }
          val gaps   = events.collect { case StreamEvent.LiveGap(n) => n }.sum
          val lives  = events.count(_.isInstanceOf[StreamEvent.Live])
          val doneOk = items.last match {
            case AgentStreamItem.Done(r) => r.answer == Some("done")
            case _                       => false
          }
          assertTrue(
            held.get == 1,
            gaps > 0,
            lives + gaps >= deltas, // every delta delivered or counted; ModelCallStarted is live too
            doneOk,
            durableEvents(items).last == RunEvent.RunCompleted
          )
        }
    },
    test("stopping early cancels the run, releasing its subscription") {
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
      val agent    = Fixtures.agentOf(client)(_.withRuntime(runtime).withStreaming())
      val threadId = ThreadId("z5")
      for {
        first <- AgentZ(agent)
          .stream(threadId, "hi")
          .tap(_ => ZIO.attemptBlocking(sent.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS)).orDie)
          .take(1)
          .runCollect
          .timeoutFail(new RuntimeException("hung"))(60.seconds)
        wasUnparked <- ZIO.attemptBlocking(unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS))
        released    <- ZIO.attemptBlocking(Fixtures.awaitCondition(runtime.liveSubscriptions(threadId) == 0))
        recovered   <- AgentZ(agent).recover(threadId)
      } yield assertTrue(first.size == 1, wasUnparked, released, recovered.answer == Some("recovered"))
    },
    test("interrupting the stream while the consumer waits for the next event cancels the run") {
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
            Left(CancelledError("test"))
          } else Right(completion("recovered")),
        () => Right(completion("recovered"))
      )
      val runtime  = GraphRuntime.inMemory()
      val agent    = Fixtures.agentOf(client)(_.withRuntime(runtime).withStreaming())
      val threadId = ThreadId("z8")
      val seen     = new AtomicInteger(0)
      for {
        fiber <- AgentZ(agent).stream(threadId, "hi").tap(_ => ZIO.succeed(seen.incrementAndGet())).runDrain.fork
        // the model is parked mid-call, so the consumer is blocked in the buffer's take
        _           <- ZIO.attemptBlocking(parked.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS))
        _           <- ZIO.attemptBlocking(Fixtures.awaitCondition(seen.get > 0))
        _           <- fiber.interrupt.timeoutFail(new RuntimeException("interrupt hung"))(60.seconds)
        wasUnparked <- ZIO.attemptBlocking(unparked.await(Fixtures.PromptSeconds, TimeUnit.SECONDS))
        released    <- ZIO.attemptBlocking(Fixtures.awaitCondition(runtime.liveSubscriptions(threadId) == 0))
        recovered   <- AgentZ(agent).recover(threadId)
      } yield assertTrue(wasUnparked, released, recovered.answer == Some("recovered"))
    },
    test("streamRecover streams a recovered run to Done") {
      val calls = new AtomicInteger(0)
      val client = new Fixtures.Scripted(
        _ => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back")),
        () => if (calls.getAndIncrement() == 0) Left(NetworkError("down", None, "x")) else Right(completion("back"))
      )
      val agentZ   = AgentZ(Fixtures.agentOf(client)())
      val threadId = ThreadId("z6")
      for {
        failed <- agentZ.stream(threadId, "hi").runDrain.either
        items  <- agentZ.streamRecover(threadId).runCollect
      } yield {
        val doneOk = items.last match {
          case AgentStreamItem.Done(r) => r.answer == Some("back")
          case _                       => false
        }
        assertTrue(failed.isLeft, doneOk, durableEvents(items).last == RunEvent.RunCompleted)
      }
    },
    test("streamResume streams a parked run to Done") {
      val echoTool = ToolBuilder[String](
        "echo",
        "echoes",
        Schema.`object`[Map[String, Any]]("params").withRequiredField("v", Schema.string("value"))
      ).withHandler(_.getString("v")).build().fold(e => throw new IllegalStateException(e.toString), identity)
      val tools = ToolRegistry.of(Seq(echoTool)).fold(e => throw new IllegalStateException(e.toString), identity)
      val toolReply = Completion(
        id = "t0",
        created = Instant.EPOCH,
        model = ModelName("m"),
        message = AssistantMessage(
          "",
          Seq(ToolCall(id = ToolCallId("call-0"), name = "echo", arguments = ujson.Obj("v" -> "x")))
        )
      )
      val calls = new AtomicInteger(0)
      val client = new Fixtures.Scripted(
        _ => Right(if (calls.getAndIncrement() == 0) toolReply else completion("shipped")),
        () => Right(if (calls.getAndIncrement() == 0) toolReply else completion("shipped"))
      )
      val agentZ = AgentZ(
        Fixtures.agentOf(client)(
          _.withTools(tools).withMiddleware(new ApprovalMiddleware(r => Some(s"review ${r.call.id}")))
        )
      )
      for {
        parked <- agentZ.run("go")
        ids = parked.status match {
          case AgentStatus.Suspended(suspension) => suspension.approvals.map(_._1)
          case _                                 => Vector.empty
        }
        items <- agentZ.streamResume(parked.threadId, Map(parked.approve(ids.head))).runCollect
      } yield {
        val doneOk = items.last match {
          case AgentStreamItem.Done(r) => r.status == AgentStatus.Completed("shipped")
          case _                       => false
        }
        assertTrue(ids.size == 1, doneOk, durableEvents(items).last == RunEvent.RunCompleted)
      }
    }
  ) @@ TestAspect.timeout(120.seconds)
}
