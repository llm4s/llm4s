package org.llm4s.ziohttp

import org.llm4s.agent.Agent
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import zio.{ Task, ZIO }
import zio.http.{ Body, Request, Response, Status }
import zio.test.*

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
          frame.linesIterator.collectFirst { case line if line.startsWith("data: ") =>
            ujson.read(line.stripPrefix("data: "))
          }
        )

    /** Each frame's AG-UI `type`, in order. */
    def types: Vector[String] = frames.flatMap(_.objOpt).flatMap(_.get("type")).flatMap(_.strOpt)
  }

  /** A streaming agent over `client`, as `AgentRunRoutes` takes one. */
  private def agentOf(client: ScriptedLLMClient): Agent =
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
    maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes
  ): Task[Answer] =
    ZIO.scoped {
      new AgentRunRoutes(agent, maxBodyBytes = maxBodyBytes).routes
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
      test("refuses a body that is not AG-UI input with a 400, before any run") {
        val agent = agentOf(hello)
        for {
          answer <- post(agent, """{"threadId": 1}""")
        } yield assertTrue(
          answer.response.status == Status.BadRequest,
          !answer.body.contains("RUN_STARTED")
        )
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
    // Still to add: a client that disconnects mid-run cancels the run and leaves no thread behind. It needs an
    // `Agent` whose stream stalls after its first event, which the scripted client does not offer as it stands.
  )
}
