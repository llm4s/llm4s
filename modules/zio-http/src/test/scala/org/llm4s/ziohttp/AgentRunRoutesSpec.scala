package org.llm4s.ziohttp

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.{ AguiInput, AguiOptions, AguiScope }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result
import zio.{ Duration, Task, ZIO }
import zio.http.{ Body, Request, Response, Status }
import zio.test.*

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.locks.LockSupport
import scala.concurrent.duration.*

/**
 * `POST /agent/run` in memory (`Routes.runZIO`), against a scripted client: no server, no network, no API key.
 *
 * The bodies are AG-UI `RunAgentInput`s, written with `ujson` so a field name is spelled once.
 */
object AgentRunRoutesSpec extends ZIOSpecDefault {

  /** A response, with its body read while the request's scope was open. */
  final private case class Answer(response: Response, body: String) {

    /** The `data:` payload of each SSE frame, comments left out. */
    def frames: Vector[ujson.Value] =
      body
        .split("\n\n")
        .toVector
        .flatMap(frame =>
          frame.linesIterator.collectFirst {
            case line if line.startsWith("data: ") =>
              ujson.read(line.stripPrefix("data: "))
          }
        )

    /** Each frame's AG-UI `type`, in order. */
    def types: Vector[String] = frames.flatMap(_.objOpt).flatMap(_.get("type")).flatMap(_.strOpt)
  }

  /**
   * A client whose streaming call does not return until its thread is interrupted: the run a client can walk away
   * from. `started` counts down when the model call begins, `cancelled` when the call is interrupted.
   */
  final private class StallingClient(started: CountDownLatch, cancelled: CountDownLatch) extends LLMClient {

    val contextWindow: Int     = 4096
    val reserveCompletion: Int = 1024

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Left(ValidationError("stalled", "this client only streams"))

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = {
      started.countDown()
      // Park until the run is cancelled, which interrupts this thread: the flag is what says so, since `Try` does not
      // catch an `InterruptedException` and this repository lints try and catch out of its sources.
      val deadline = System.nanoTime() + StallingClient.WaitNanos
      while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline)
        LockSupport.parkNanos(10.millis.toNanos)
      val interrupted = Thread.currentThread().isInterrupted
      if (interrupted) cancelled.countDown()
      Left(ValidationError("stalled", if (interrupted) "the run was cancelled" else "the run was not cancelled"))
    }
  }

  private object StallingClient {

    /** Longer than any test waits: only an interrupt ends the call. */
    val WaitNanos: Long = 60.seconds.toNanos
  }

  /** A streaming agent over `client`, as `AgentRunRoutes` takes one. */
  private def agentOf(client: LLMClient): Agent =
    Agent.builder("agent", client).withStreaming().build() match {
      case Right(agent) => agent
      case Left(error)  => throw new IllegalStateException(error.message)
    }

  /** A `RunAgentInput` for `message` on a new thread. */
  private def input(message: String): String =
    ujson
      .Obj(
        "threadId" -> "thread-1",
        "runId"    -> "run-1",
        "messages" -> ujson.Arr(ujson.Obj("id" -> "m1", "role" -> "user", "content" -> message)),
        "tools"    -> ujson.Arr(),
        "context"  -> ujson.Arr()
      )
      .render()

  /** A `RunAgentInput` that answers interrupt `interruptId` of `threadId`. */
  private def resumeInput(threadId: String, interruptId: String): String =
    ujson
      .Obj(
        "threadId" -> threadId,
        "runId"    -> "run-2",
        "resume" -> ujson.Arr(
          ujson.Obj("interruptId" -> interruptId, "status" -> "resolved", "payload" -> ujson.Obj("approved" -> true))
        ),
        "messages" -> ujson.Arr(),
        "tools"    -> ujson.Arr(),
        "context"  -> ujson.Arr()
      )
      .render()

  private def post(
    agent: Agent,
    body: String,
    maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes,
    beforeRun: (Request, AguiInput) => ZIO[Any, Response, Unit] = AgentRunRoutes.NoCheck
  ): Task[Answer] =
    ZIO.scoped {
      new AgentRunRoutes(agent, _ => AguiScope.Unscoped, beforeRun, maxBodyBytes = maxBodyBytes).routes
        .runZIO(Request.post("/agent/run", Body.fromString(body)))
        .flatMap(response => response.body.asString.map(Answer(response, _)))
    }

  private def hello = ScriptedLLMClient.always(Reply.text("Hello, llm4s world")).withChunkSize(5)

  def spec = suite("AgentRunRoutes")(
    suite("POST /agent/run")(
      test("answers a run as AG-UI events, started first and finished last") {
        val agent = agentOf(hello)
        for {
          answer <- post(agent, input("Hi"))
        } yield assertTrue(
          answer.response.status == Status.Ok,
          answer.types.headOption.contains("RUN_STARTED"),
          answer.types.lastOption.contains("RUN_FINISHED"),
          answer.body.contains("Hello")
        )
      },
      test("refuses a resume for an interrupt that is not pending, as a RUN_ERROR event") {
        val agent = agentOf(hello)
        for {
          answer <- post(agent, resumeInput("thread-2", "interrupt-1"))
        } yield assertTrue(
          answer.response.status == Status.Ok,
          answer.types.lastOption.contains("RUN_ERROR"),
          answer.body.contains("llm4s:")
        )
      },
      test("answers the before-run hook's own refusal, with no run started") {
        val client = hello
        val agent  = agentOf(client)
        // A service refuses a thread the caller does not own with a status of its own choosing, not with a status the
        // provider error table would pick.
        val hook: (Request, AguiInput) => ZIO[Any, Response, Unit] =
          (_, _) => ZIO.succeed(Response.status(Status.Forbidden))
        for {
          answer <- post(agent, input("Hi"), beforeRun = hook)
        } yield assertTrue(
          answer.response.status == Status.Forbidden,
          answer.types.isEmpty,
          client.callCount == 0
        )
      },
      test("refuses a body that is not AG-UI input with a 400, before any run") {
        val agent = agentOf(hello)
        for {
          answer <- post(agent, """{"threadId": 1}""")
        } yield assertTrue(
          answer.response.status == Status.BadRequest,
          !answer.body.contains("RUN_STARTED")
        )
      },
      test("does not hold the response open when the client goes away") {
        val started   = new CountDownLatch(1)
        val cancelled = new CountDownLatch(1)
        val agent     = agentOf(new StallingClient(started, cancelled))
        for {
          outcome <- ZIO.scoped {
            for {
              response <- new AgentRunRoutes(agent, _ => AguiScope.Unscoped, AgentRunRoutes.NoCheck).routes
                .runZIO(Request.post("/agent/run", Body.fromString(input("Hi"))))
              fiber   <- response.body.asStream.runDrain.fork
              running <- ZIO.attemptBlocking(started.await(10, TimeUnit.SECONDS))
              stopped <- fiber.interrupt.timeout(Duration.fromScala(10.seconds))
              sawStop <- ZIO.attemptBlocking(cancelled.await(10, TimeUnit.SECONDS))
            } yield (running, stopped, sawStop)
          }
        } yield assertTrue(
          outcome._1,
          // The interrupt returns only once the response stream's scope has closed, which waits for the run: a run
          // left behind would keep this from completing.
          outcome._2.isDefined,
          // And the run's own model call was interrupted, not merely abandoned.
          outcome._3
        )
      } @@ TestAspect.withLiveClock,
      test("returns when a client that stopped reading goes away mid-reply") {
        // One event per chunk of a 5,000 character reply, so the reply fills the 256-event queue the response is fed
        // from. The client reads a few frames, then stops reading while staying connected, as a stalled one does; the
        // writer blocks in its put, and the interrupt that follows still has to return.
        val agent = agentOf(ScriptedLLMClient.always(Reply.text("x" * 5000)).withChunkSize(1))
        val frames = AgentRunEvents.stream(
          agent,
          AguiInput.parse(input("Hi")).toOption.get,
          AguiScope.Unscoped,
          AguiOptions.default,
          ChatRoutes.DefaultHeartbeat
        )
        for {
          fiber <- ZIO.scoped(frames.take(4).runDrain *> ZIO.never).fork
          _     <- ZIO.sleep(Duration.fromScala(2.seconds))
          gone  <- fiber.interrupt.timeout(Duration.fromScala(8.seconds))
        } yield assertTrue(gone.isDefined)
      } @@ TestAspect.withLiveClock,
      test("takes each request's scope, and gives the hook the request and the parsed input") {
        val scopes = new java.util.concurrent.ConcurrentLinkedQueue[Int]()
        val hooks  = new java.util.concurrent.ConcurrentLinkedQueue[Int]()
        val agent  = agentOf(hello)
        val routes = new AgentRunRoutes(
          agent,
          request => {
            scopes.add(System.identityHashCode(request))
            AguiScope.Unscoped
          },
          (request, _) => ZIO.succeed { hooks.add(System.identityHashCode(request)); Response.status(Status.Ok) }
        ).routes
        def run =
          ZIO.scoped(routes.runZIO(Request.post("/agent/run", Body.fromString(input("Hi")))).flatMap(_.body.asString))
        for {
          _ <- run
          _ <- run
        } yield assertTrue(scopes.size == 2, hooks.size == 2)
      },
      test("refuses a body over maxBodyBytes with a 413") {
        val agent = agentOf(hello)
        for {
          answer <- post(agent, input("Hi"), maxBodyBytes = 8L)
        } yield assertTrue(
          answer.response.status == Status.RequestEntityTooLarge,
          answer.body.contains("PayloadTooLarge")
        )
      }
    )
  )
}
