package org.llm4s.ziohttp

import org.llm4s.error.{
  AuthenticationError,
  ConfigurationError,
  LLMError,
  NetworkError,
  RateLimitError,
  TimeoutError,
  ValidationError
}
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.zio.{ AgentZ, LLMClientZ }
import zio.{ Chunk, Duration, Promise, Ref, Task, UIO, ZIO }
import zio.http.{ Body, Header, MediaType, Request, Response, Status }
import zio.stream.ZStream
import zio.test.*

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

import TestAgents.{ agentOver, Failing, Slow }

/**
 * The routes in memory (`Routes.runZIO`), against a scripted client: no server, no network, no API key.
 *
 * `zio-test` drives them, so each route is a `test` and each suite names the endpoint it covers.
 */
object ChatRoutesSpec extends ZIOSpecDefault {

  /** A response, with its body read while the request's scope was open. */
  final private case class Answer(response: Response, body: String) {
    def json: ujson.Value = ujson.read(body)
  }

  private def post(
    agent: AgentZ,
    path: String,
    body: String,
    heartbeat: Duration = ChatRoutes.DefaultHeartbeat,
    maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes,
    onError: LLMError => UIO[Unit] = (_: LLMError) => ZIO.unit
  ): Task[Answer] =
    ZIO.scoped {
      new ChatRoutes(agent, heartbeat, maxBodyBytes, onError).routes
        .runZIO(Request.post(path, Body.fromString(body)))
        .flatMap(response => response.body.asString.map(Answer(response, _)))
    }

  /** The named events of a server-sent event stream, comments left out. */
  private def events(text: String): Vector[(String, ujson.Value)] =
    text
      .split("\n\n")
      .toVector
      .map(_.linesIterator.toVector)
      .flatMap { lines =>
        for {
          name <- lines.collectFirst { case l if l.startsWith("event: ") => l.stripPrefix("event: ") }
          data <- lines.collectFirst { case l if l.startsWith("data: ") => l.stripPrefix("data: ") }
        } yield name -> ujson.read(data)
      }

  private def hello = ScriptedLLMClient.always(Reply.text("Hello, llm4s world")).withChunkSize(5)

  def spec = suite("ChatRoutes")(
    suite("POST /chat")(
      test("answers the turn's result as JSON") {
        for {
          agent  <- agentOver(hello)
          answer <- post(agent, "/chat", """{"message": "hi"}""")
        } yield assertTrue(
          answer.response.status == Status.Ok,
          answer.response.header(Header.ContentType).map(_.mediaType) == Some(MediaType.application.json),
          answer.json("answer").str == "Hello, llm4s world",
          answer.json("status").str == "Completed",
          answer.json("threadId").str.nonEmpty
        )
      },
      test("sends the request's message to the model") {
        val client = ScriptedLLMClient.always(Reply.text("ok"))
        for {
          agent <- agentOver(client)
          _     <- post(agent, "/chat", """{"message": "What is 2 + 2?"}""")
        } yield assertTrue(client.lastCall.flatMap(_.lastUserText) == Some("What is 2 + 2?"))
      },
      test("answers 400 for a body that is not JSON, has no message or a blank one, without calling the model") {
        val client = ScriptedLLMClient.always(Reply.text("never"))
        for {
          agent <- agentOver(client)
          answers <- ZIO.foreach(
            Seq("not json", """{"text": "hi"}""", """{"message": 42}""", """{"message": "  "}""", "[]")
          ) { body =>
            post(agent, "/chat", body).map(answer => answer.response.status -> answer.json("error")("type").str)
          }
        } yield assertTrue(
          answers.forall(_ == (Status.BadRequest -> "ValidationError")),
          client.callCount == 0
        )
      },
      test("maps the provider's error to a status") {
        val cases: Seq[(LLMError, Status)] = Seq(
          RateLimitError(ProviderId("fake"), 7.seconds)      -> Status.TooManyRequests,
          TimeoutError("slow", 30.seconds, "complete")       -> Status.GatewayTimeout,
          AuthenticationError(ProviderId("fake"), "bad key") -> Status.BadGateway,
          ConfigurationError("no model")                     -> Status.InternalServerError,
          NetworkError("down", None, "http://x")             -> Status.ServiceUnavailable
        )
        ZIO
          .foreach(cases) { case (error, status) =>
            for {
              agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(error)))
              answer <- post(agent, "/chat", """{"message": "hi"}""")
            } yield assertTrue(
              answer.response.status == status,
              answer.json("error")("type").str == error.getClass.getSimpleName
            )
          }
          .map(_.reduce(_ && _))
      },
      test("sends Retry-After with a rate limit") {
        for {
          agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(RateLimitError(ProviderId("fake"), 7.seconds))))
          answer <- post(agent, "/chat", """{"message": "hi"}""")
        } yield assertTrue(
          answer.response.rawHeader("Retry-After") == Some("7"),
          answer.json("error")("type").str == "RateLimitError"
        )
      },
      test("answers 502 for an effect that dies instead of failing with an LLMError, without its text") {
        for {
          answer <- post(Failing, "/chat", """{"message": "hi"}""")
        } yield assertTrue(
          answer.response.status == Status.BadGateway,
          answer.json("error")("type").str == "UnknownError",
          answer.json("error")("message").str == "the model provider failed the request",
          !answer.body.contains("boom")
        )
      },
      test("answers 413 for a body over the limit, without calling the model") {
        val client = ScriptedLLMClient.always(Reply.text("never"))
        for {
          agent  <- agentOver(client)
          answer <- post(agent, "/chat", """{"message": "a message well over a small limit"}""", maxBodyBytes = 16)
        } yield assertTrue(
          answer.response.status == Status.RequestEntityTooLarge,
          answer.json("error")("type").str == "PayloadTooLarge",
          answer.json("error")("message").str == "the request body must be at most 16 bytes",
          client.callCount == 0
        )
      },
      test("answers 400 in a fixed sentence for the provider's rejection, never the provider's own words") {
        val refusal = ValidationError("request", "the provider said the temperature is out of range")
        for {
          agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(refusal)))
          answer <- post(agent, "/chat", """{"message": "hi"}""")
        } yield assertTrue(
          answer.response.status == Status.BadRequest,
          answer.json("error")("type").str == "ValidationError",
          answer.json("error")("message").str == "the model provider rejected the request",
          !answer.body.contains("temperature")
        )
      },
      test("hands the error to onError, which the operator reads, and not to the caller") {
        val error = RateLimitError(ProviderId("fake"), 7.seconds)
        for {
          seen   <- Ref.make(Vector.empty[String])
          agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(error)))
          answer <- post(agent, "/chat", """{"message": "hi"}""", onError = e => seen.update(_ :+ e.message))
          errors <- seen.get
        } yield assertTrue(
          errors == Vector(error.message),
          answer.json("error")("message").str == "the model provider is rate limiting this server; try again later"
        )
      },
      test("says nothing about a request it refused itself beyond what is wrong with it") {
        for {
          agent  <- agentOver(hello)
          answer <- post(agent, "/chat", """{"message": "  "}""")
        } yield assertTrue(
          answer.json("error")("message").str.contains("must not be blank"),
          answer.response.status == Status.BadRequest
        )
      }
    ),
    suite("POST /chat/stream")(
      test("sends the answer's pieces in order, then done, as server-sent events") {
        for {
          agent  <- agentOver(hello)
          answer <- post(agent, "/chat/stream", """{"message": "hi"}""")
          received = events(answer.body)
        } yield assertTrue(
          answer.response.status == Status.Ok,
          answer.response.header(Header.ContentType).map(_.mediaType) == Some(MediaType.text.`event-stream`),
          answer.response.rawHeader("Cache-Control") == Some("no-cache"),
          received.map(_._1) == Vector("delta", "delta", "delta", "delta", "done"),
          received.init.map(_._2("text").str) == Vector("Hello", ", llm", "4s wo", "rld"),
          received.init.map(_._2("attempt").num) == Vector(1, 1, 1, 1),
          received.last._2("answer").str == "Hello, llm4s world"
        )
      },
      test("sends a tool call as an event") {
        val clock = ToolBuilder[String]("clock", "the time", Schema.`object`[Map[String, Any]]("none"))
          .withHandler(_ => Right("noon"))
          .build()
        for {
          tool  <- ZIO.fromEither(clock)
          tools <- ZIO.fromEither(ToolRegistry.of(Seq(tool)))
          client = ScriptedLLMClient.sequence(Reply.toolCall("clock", "{}", Some("call-1")), Reply.text("It is noon."))
          agent  <- LLMClientZ(client).agent("chat")(_.withStreaming().withTools(tools))
          answer <- post(agent, "/chat/stream", """{"message": "time?"}""")
          received = events(answer.body)
        } yield assertTrue(
          received.head == ("tool_call" -> ujson.Obj("id" -> "call-1", "tool" -> "clock")),
          received.last._2("answer").str == "It is noon."
        )
      },
      test("ends with an error event carrying the status the error maps to") {
        for {
          agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(RateLimitError(ProviderId("fake"), 7.seconds))))
          answer <- post(agent, "/chat/stream", """{"message": "hi"}""")
          received = events(answer.body)
        } yield assertTrue(
          received.map(_._1) == Vector("error"),
          received.head._2("status").num == 429,
          received.head._2("retryAfterSeconds").num == 7,
          received.head._2("error")("type").str == "RateLimitError"
        )
      },
      test("sends an error event for a stream that dies instead of failing with an LLMError, without its text") {
        for {
          answer <- post(Failing, "/chat/stream", """{"message": "hi"}""")
          received = events(answer.body)
        } yield assertTrue(
          received.map(_._1) == Vector("error"),
          received.head._2("status").num == 502,
          received.head._2("error")("message").str == "the model provider failed the request"
        )
      },
      test("hands the stream's error to onError, and sends only the fixed sentence") {
        val error = RateLimitError(ProviderId("fake"), 7.seconds)
        for {
          seen   <- Ref.make(Vector.empty[String])
          agent  <- agentOver(ScriptedLLMClient.always(Reply.failure(error)))
          answer <- post(agent, "/chat/stream", """{"message": "hi"}""", onError = e => seen.update(_ :+ e.message))
          errors <- seen.get
          received = events(answer.body)
        } yield assertTrue(
          errors == Vector(error.message),
          received.head._2("error")("message").str == "the model provider is rate limiting this server; try again later"
        )
      },
      test("cancels the run when the client goes away") {
        for {
          started <- Promise.make[Nothing, Unit]
          stopped <- Promise.make[Nothing, Unit]
          finalized <- ZIO.scoped {
            for {
              response <- new ChatRoutes(TestAgents.draining(started, stopped)).routes
                .runZIO(Request.post("/chat/stream", Body.fromString("""{"message": "hi"}""")))
              fiber <- response.body.asStream.runDrain.fork
              _     <- started.await.timeout(Duration.fromScala(5.seconds))
              _     <- fiber.interrupt
              ended <- stopped.await.timeout(Duration.fromScala(5.seconds))
            } yield ended
          }
        } yield assertTrue(finalized.isDefined)
      } @@ TestAspect.withLiveClock,
      test("answers 400 for an invalid request before starting a stream") {
        val client = hello
        for {
          agent  <- agentOver(client)
          answer <- post(agent, "/chat/stream", """{"message": ""}""")
        } yield assertTrue(
          answer.response.status == Status.BadRequest,
          answer.json("error")("type").str == "ValidationError",
          client.callCount == 0
        )
      },
      test("sends a comment while the run is quiet") {
        for {
          answer <- post(Slow, "/chat/stream", """{"message": "hi"}""", Duration.fromScala(20.millis))
        } yield assertTrue(answer.body.contains(": keep-alive"), answer.body.contains("event: done"))
      } @@ TestAspect.withLiveClock
    ),
    suite("A request the routes do not serve")(
      test("answers 404") {
        for {
          agent  <- agentOver(hello)
          answer <- post(agent, "/nope", "{}")
        } yield assertTrue(answer.response.status == Status.NotFound)
      },
      test("answers 413 for a chunked body over the limit, which declares no length") {
        val client  = ScriptedLLMClient.always(Reply.text("never"))
        val bytes   = """{"message": "over a small limit"}""".getBytes(StandardCharsets.UTF_8)
        val chunked = Body.fromStreamChunked(ZStream.fromChunk(Chunk.fromArray(bytes)))
        for {
          agent    <- agentOver(client)
          response <- ZIO.scoped(new ChatRoutes(agent, maxBodyBytes = 16).routes.runZIO(Request.post("/chat", chunked)))
        } yield assertTrue(response.status == Status.RequestEntityTooLarge, client.callCount == 0)
      },
      test("answers 400 when its body cannot be read") {
        val broken = Body.fromStreamChunked(ZStream.fail(new java.io.IOException("reset")))
        for {
          agent    <- agentOver(hello)
          response <- ZIO.scoped(new ChatRoutes(agent).routes.runZIO(Request.post("/chat", broken)))
        } yield assertTrue(response.status == Status.BadRequest)
      }
    )
  )
}
