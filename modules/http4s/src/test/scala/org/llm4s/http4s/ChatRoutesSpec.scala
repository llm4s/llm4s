package org.llm4s.http4s

import cats.effect.{ Deferred, IO }
import cats.effect.unsafe.implicits.global
import fs2.Stream
import org.http4s.{ MediaType, Method, Request, Response, ServerSentEvent, Status, Uri }
import org.http4s.implicits.*
import org.llm4s.agent.graph.{ RunConfig, ThreadId }
import org.llm4s.effect.cats.{ AgentIO, AgentStreamItem, LLMClientIO }
import org.llm4s.error.{
  AuthenticationError,
  CircuitOpenError,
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
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

import TestAgents.{ agentOver, Failing, Slow }

/** The routes in memory, against a scripted client: no server, no network, no API key. */
class ChatRoutesSpec extends AnyFlatSpec with Matchers {

  private def post(agent: AgentIO[IO], path: String, body: String): Response[IO] =
    post(new ChatRoutes(agent), path, body)

  private def post(routes: ChatRoutes, path: String, body: String): Response[IO] =
    routes.routes.orNotFound
      .run(Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(body))
      .unsafeRunSync()

  private def json(response: Response[IO]): ujson.Value = ujson.read(response.as[String].unsafeRunSync())

  private def events(response: Response[IO]): Vector[(String, ujson.Value)] =
    response.body
      .through(ServerSentEvent.decoder[IO])
      .collect { case ServerSentEvent(Some(data), Some(name), _, _, _) => name -> ujson.read(data) }
      .compile
      .toVector
      .unsafeRunSync()

  private def hello = ScriptedLLMClient.always(Reply.text("Hello, llm4s world")).withChunkSize(5)

  "POST /chat" should "answer the turn's result as JSON" in {
    val response = post(agentOver(hello), "/chat", """{"message": "hi"}""")
    response.status shouldBe Status.Ok
    response.contentType.map(_.mediaType) shouldBe Some(MediaType.application.json)
    val body = json(response)
    body("answer").str shouldBe "Hello, llm4s world"
    body("status").str shouldBe "Completed"
    body("threadId").str should not be empty
  }

  it should "send the request's message to the model" in {
    val client = ScriptedLLMClient.always(Reply.text("ok"))
    post(agentOver(client), "/chat", """{"message": "What is 2 + 2?"}""")
    client.lastCall.flatMap(_.lastUserText) shouldBe Some("What is 2 + 2?")
  }

  it should "answer 400 for a body that is not JSON, has no message or a blank one, without calling the model" in {
    val client = ScriptedLLMClient.always(Reply.text("never"))
    val agent  = agentOver(client)
    Seq("not json", """{"text": "hi"}""", """{"message": 42}""", """{"message": "  "}""", "[]").foreach { body =>
      val response = post(agent, "/chat", body)
      response.status shouldBe Status.BadRequest
      json(response)("error")("type").str shouldBe "ValidationError"
    }
    client.callCount shouldBe 0
  }

  it should "map the provider's error to a status" in {
    val cases: Seq[(LLMError, Status)] = Seq(
      RateLimitError(ProviderId("fake"), 7.seconds)      -> Status.TooManyRequests,
      TimeoutError("slow", 30.seconds, "complete")       -> Status.GatewayTimeout,
      AuthenticationError(ProviderId("fake"), "bad key") -> Status.BadGateway,
      ConfigurationError("no model")                     -> Status.InternalServerError,
      NetworkError("down", None, "http://x")             -> Status.ServiceUnavailable
    )
    cases.foreach { case (error, status) =>
      val response = post(agentOver(ScriptedLLMClient.always(Reply.failure(error))), "/chat", """{"message": "hi"}""")
      withClue(s"${error.getClass.getSimpleName}: ")(response.status shouldBe status)
      json(response)("error")("type").str shouldBe error.getClass.getSimpleName
    }
  }

  it should "send Retry-After with a rate limit" in {
    val limited  = ScriptedLLMClient.always(Reply.failure(RateLimitError(ProviderId("fake"), 7.seconds)))
    val response = post(agentOver(limited), "/chat", """{"message": "hi"}""")
    response.headers.get(org.typelevel.ci.CIString("Retry-After")).map(_.head.value) shouldBe Some("7")
  }

  it should "answer 503 with Retry-After when a circuit is open" in {
    val openClient = ScriptedLLMClient.always(Reply.failure(CircuitOpenError.open(ProviderId("fake"), 3.seconds)))
    val response   = post(agentOver(openClient), "/chat", """{"message": "hi"}""")
    response.status shouldBe Status.ServiceUnavailable
    response.headers.get(org.typelevel.ci.CIString("Retry-After")).map(_.head.value) shouldBe Some("3")
  }

  it should "answer 502 for an effect that fails with something other than an LLMError" in {
    val response = post(Failing, "/chat", """{"message": "hi"}""")
    response.status shouldBe Status.BadGateway
    json(response)("error")("type").str shouldBe "UnknownError"
  }

  "POST /chat/stream" should "send the answer's pieces in order, then done, as server-sent events" in {
    val response = post(agentOver(hello), "/chat/stream", """{"message": "hi"}""")
    response.status shouldBe Status.Ok
    response.contentType.map(_.mediaType) shouldBe Some(MediaType.`text/event-stream`)
    val received = events(response)
    received.map(_._1) shouldBe Vector("delta", "delta", "delta", "delta", "done")
    received.init.map(_._2("text").str) shouldBe Vector("Hello", ", llm", "4s wo", "rld")
    received.last._2("answer").str shouldBe "Hello, llm4s world"
  }

  it should "send a tool call as an event" in {
    val clock = ToolBuilder[String]("clock", "the time", Schema.`object`[Map[String, Any]]("none"))
      .withHandler(_ => Right("noon"))
      .build()
      .fold(e => fail(s"could not build the tool: $e"), identity)
    val client = ScriptedLLMClient.sequence(Reply.toolCall("clock", "{}", Some("call-1")), Reply.text("It is noon."))
    val agent = LLMClientIO[IO](client)
      .agent("chat")(_.withStreaming().withTools(ToolRegistry.of(Seq(clock)).toOption.get))
      .unsafeRunSync()
    val received = events(post(agent, "/chat/stream", """{"message": "time?"}"""))
    received.head shouldBe ("tool_call" -> ujson.Obj("id" -> "call-1", "tool" -> "clock"))
    received.last._2("answer").str shouldBe "It is noon."
  }

  it should "end with an error event carrying the status the error maps to" in {
    val limited  = ScriptedLLMClient.always(Reply.failure(RateLimitError(ProviderId("fake"), 7.seconds)))
    val received = events(post(agentOver(limited), "/chat/stream", """{"message": "hi"}"""))
    received.map(_._1) shouldBe Vector("error")
    val error = received.head._2
    error("status").num shouldBe 429
    error("retryAfterSeconds").num shouldBe 7
    error("error")("type").str shouldBe "RateLimitError"
  }

  it should "send an error event for an effect that fails with something other than an LLMError" in {
    val received = events(post(Failing, "/chat/stream", """{"message": "hi"}"""))
    received.map(_._1) shouldBe Vector("error")
    received.head._2("status").num shouldBe 502
  }

  it should "answer 400 for an invalid request before starting a stream" in {
    val client   = hello
    val response = post(agentOver(client), "/chat/stream", """{"message": ""}""")
    response.status shouldBe Status.BadRequest
    client.callCount shouldBe 0
  }

  it should "send a comment while the run is quiet" in {
    val slow = new ChatRoutes(Slow, heartbeat = 20.millis).routes.orNotFound
      .run(Request[IO](Method.POST, uri"/chat/stream").withEntity("""{"message": "hi"}"""))
      .unsafeRunSync()
    val text = slow.body.through(fs2.text.utf8.decode).compile.string.unsafeRunSync()
    text should include(": keep-alive")
    text should include("event: done")
  }

  "Another path" should "answer 404" in {
    post(agentOver(hello), "/nope", "{}").status shouldBe Status.NotFound
  }

  it should "answer 413 for a body over the limit, and 200 for one under it, without calling the model" in {
    val client = ScriptedLLMClient.always(Reply.text("ok"))
    val routes = new ChatRoutes(agentOver(client), maxBodyBytes = 64)
    val under  = """{"message": "hi"}"""
    post(routes, "/chat", under).status shouldBe Status.Ok
    val over     = """{"message": """" + ("x" * 64) + """"}"""
    val response = post(routes, "/chat", over)
    response.status shouldBe Status.PayloadTooLarge
    json(response)("error")("type").str shouldBe "PayloadTooLarge"
    json(response)("error")("message").str should include("64")
    post(routes, "/chat/stream", over).status shouldBe Status.PayloadTooLarge
  }

  it should "answer 413 for a body whose Content-Length alone is over the limit" in {
    val routes = new ChatRoutes(agentOver(hello), maxBodyBytes = 64)
    val request = Request[IO](Method.POST, uri"/chat")
      .withEntity("""{"message": "hi"}""")
      .putHeaders(org.http4s.headers.`Content-Length`(1000L))
    routes.routes.orNotFound.run(request).unsafeRunSync().status shouldBe Status.PayloadTooLarge
  }

  it should "answer 413 for an over-limit body that arrives without a Content-Length" in {
    val routes = new ChatRoutes(agentOver(hello), maxBodyBytes = 64)
    val bytes  = ("""{"message": """" + ("x" * 200) + """"}""").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val request = Request[IO](Method.POST, uri"/chat")
      .withBodyStream(fs2.Stream.emits(bytes).covary[IO])
    request.contentLength shouldBe None
    routes.routes.orNotFound.run(request).unsafeRunSync().status shouldBe Status.PayloadTooLarge
  }

  it should "keep an internal error's text from the caller but give it to onError" in {
    val seen = scala.collection.mutable.ListBuffer.empty[String]
    val client = ScriptedLLMClient.always(
      Reply.failure(ConfigurationError("Missing llm4s.credentials.openai.apiKey (OPENAI_API_KEY)"))
    )
    val routes   = new ChatRoutes(agentOver(client), onError = error => IO.delay(seen += error.message))
    val response = post(routes, "/chat", """{"message": "hi"}""")
    response.status shouldBe Status.InternalServerError
    val body = json(response)("error")("message").str
    body shouldBe "the server is misconfigured"
    (body should not).include("apiKey")
    seen.toList shouldBe List("Missing llm4s.credentials.openai.apiKey (OPENAI_API_KEY)")
  }

  it should "send a caller error's own text to the caller" in {
    val response = post(agentOver(hello), "/chat", "not json")
    response.status shouldBe Status.BadRequest
    json(response)("error")("message").str should include("message")
  }

  it should "keep a provider's own 400 text from the caller, and give it to onError" in {
    val seen         = scala.collection.mutable.ListBuffer.empty[String]
    val providerText = "Invalid schema for function 'lookup_salary': http://10.0.3.7/v1"
    val client = ScriptedLLMClient.always(
      Reply.failure(ValidationError("request", providerText).withHttpStatus(400))
    )
    val routes   = new ChatRoutes(agentOver(client), onError = error => IO.delay(seen += error.message))
    val response = post(routes, "/chat", """{"message": "hi"}""")
    response.status shouldBe Status.BadRequest
    val body = json(response)("error")("message").str
    body shouldBe "the model provider rejected the request"
    (body should not).include("10.0.3.7")
    seen.toList shouldBe List(s"Invalid request: $providerText")
    val streamed = events(post(routes, "/chat/stream", """{"message": "hi"}"""))
    streamed.map(_._1) shouldBe Vector("error")
    streamed.head._2("error")("message").str shouldBe "the model provider rejected the request"
  }

  it should "send the fixed sentence for a failed run's error event, and the error to onError" in {
    val seen = scala.collection.mutable.ListBuffer.empty[String]
    val client = ScriptedLLMClient.always(
      Reply.failure(ConfigurationError("Missing llm4s.credentials.openai.apiKey (OPENAI_API_KEY)"))
    )
    val routes   = new ChatRoutes(agentOver(client), onError = error => IO.delay(seen += error.message))
    val received = events(post(routes, "/chat/stream", """{"message": "hi"}"""))
    val error    = received.collectFirst { case ("error", data) => data }.get
    error("status").num shouldBe 500.0
    error("error")("message").str shouldBe "the server is misconfigured"
    seen.toList shouldBe List("Missing llm4s.credentials.openai.apiKey (OPENAI_API_KEY)")
  }

  it should "cancel the run when the client goes away mid-stream" in {
    val finalised = new java.util.concurrent.atomic.AtomicBoolean(false)
    // completed once the run is draining, so the test never races it with a sleep
    val started = Deferred.unsafe[IO, Unit]
    val agent = new TestAgents.Unsupported {
      // A run that has started and never ends on its own, as a provider call that is still waiting is. The finaliser
      // wraps the whole stream: on the second half alone, a cancel between `started` completing and that half being
      // pulled would find no finaliser and the test would hang instead of failing.
      override def stream(threadId: ThreadId, query: String, config: RunConfig): Stream[IO, AgentStreamItem] =
        (Stream.eval(started.complete(()).void).drain ++ Stream.never[IO]).onFinalize(IO.delay(finalised.set(true)))
    }
    val response = post(new ChatRoutes(agent), "/chat/stream", """{"message": "hi"}""")
    val draining = response.body.compile.drain.start.unsafeRunSync()
    withClue("the run never started: ")(started.get.unsafeRunTimed(5.seconds) shouldBe Some(()))
    draining.cancel.unsafeRunSync()
    finalised.get shouldBe true
  }
}
