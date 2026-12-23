package org.llm4s.deploy

import io.undertow.Undertow
import org.llm4s.agent.a2a.A2aOptions
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.xnio.Options

import java.net.{ InetSocketAddress, Socket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.time.Duration
import scala.concurrent.duration.*
import scala.util.Using

/**
 * Slice A4 of #2450: the A2A routes behind a real server on an ephemeral port, with the demo agent (a `pause` call, then
 * `Echo: <the message>`). The expected values come from the A2A 1.0 specification and the demo model's script.
 */
class A2aRoutesHttpSpec extends AnyFlatSpec with TestTimeLimit with Matchers with Eventually with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  private val WriteTimeout = 400.millis

  final private class Instance(fixture: ServiceFixture) {
    private val routes = A2aRoutes.of(fixture.agent, fixture.config).fold(e => fail(e.message), identity)
    private val app =
      new DeployApp(DeployServiceConfig("127.0.0.1", 0), () => LlmCheckOutcome.Ready("x"), Seq(routes))
    val server: Undertow = Undertow
      .builder()
      .addHttpListener(0, "127.0.0.1")
      // as DeployServiceMain sets it, and shorter than `slow`'s turns
      .setSocketOption(Options.WRITE_TIMEOUT, Integer.valueOf(WriteTimeout.toMillis.toInt))
      .setHandler(app.defaultHandler)
      .build()
    server.start()
    val port: Int = server.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
  }

  private val MaxBody   = 1024
  private val plain     = new ServiceFixture(toolDelay = 20.millis, maxBodyBytes = MaxBody)
  private val approving = new ServiceFixture(toolDelay = 20.millis, approval = true)
  private val slow      = new ServiceFixture(toolDelay = 1.second, aguiKeepAlive = 50.millis)
  // its turn outlasts `eventually`, so only a cancelled turn ends in time
  private val stuck    = new ServiceFixture(toolDelay = 30.seconds, aguiKeepAlive = 50.millis)
  private val fixtures = Seq(plain, approving, slow, stuck)

  private val plainAt     = new Instance(plain)
  private val approvingAt = new Instance(approving)
  private val slowAt      = new Instance(slow)
  private val stuckAt     = new Instance(stuck)

  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  override def afterAll(): Unit = {
    fixtures.foreach(_.stop())
    Seq(plainAt, approvingAt, slowAt, stuckAt).foreach(_.server.stop())
  }

  private val V1 = "A2A-Version" -> "1.0"

  private def post(at: Instance, body: String, path: String, headers: (String, String)*): HttpResponse[String] = {
    val builder =
      HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${at.port}$path")).timeout(Duration.ofSeconds(30))
    (("Content-Type" -> "application/json") +: headers).foreach((k, v) => builder.header(k, v))
    client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
  }

  private def rpc(method: String, params: ujson.Value): String =
    ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> 7, "method" -> method, "params" -> params))

  private def message(part: ujson.Obj, contextId: Option[String] = None, taskId: Option[String] = None): ujson.Obj = {
    val m = ujson.Obj("role" -> "ROLE_USER", "messageId" -> "m1", "parts" -> ujson.Arr(part))
    contextId.foreach(c => m("contextId") = c)
    taskId.foreach(t => m("taskId") = t)
    ujson.Obj("message" -> m)
  }

  private def text(value: String): ujson.Obj = ujson.Obj("text" -> value)

  /** The JSON of a `200` reply to `method`. */
  private def call(at: Instance, method: String, params: ujson.Value, headers: (String, String)*): ujson.Value = {
    val response = post(at, rpc(method, params), "/a2a", (V1 +: headers)*)
    withClue(response.body)(response.statusCode shouldBe 200)
    response.headers.firstValue("Content-Type").orElse("") should startWith("application/json")
    ujson.read(response.body)
  }

  private def send(at: Instance, params: ujson.Obj, headers: (String, String)*): ujson.Value =
    call(at, "SendMessage", params, headers*)("result")("task")

  private def state(task: ujson.Value): String  = task("status")("state").str
  private def answer(task: ujson.Value): String = task("artifacts")(0)("parts")(0)("text").str
  private def code(reply: ujson.Value): Int     = reply("error")("code").num.toInt

  "GET /.well-known/agent-card.json" should "serve a card that names the configured endpoint" in {
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${plainAt.port}/.well-known/agent-card.json"))
    val reply   = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    reply.statusCode shouldBe 200
    reply.headers.firstValue("Content-Type").orElse("") should startWith("application/json")
    ujson.read(reply.body)("supportedInterfaces") shouldBe ujson.Arr(
      ujson.Obj("url" -> plain.config.a2aUrl, "protocolBinding" -> "JSONRPC", "protocolVersion" -> "1.0")
    )
  }

  "POST /a2a" should "run a message and answer the finished task, which GetTask reads back" in {
    val task = send(plainAt, message(text("hello")))
    state(task) shouldBe "TASK_STATE_COMPLETED"
    answer(task) shouldBe "Echo: hello"
    val again = call(plainAt, "GetTask", ujson.Obj("id" -> task("id").str))("result")
    again("id") shouldBe task("id")
    answer(again) shouldBe "Echo: hello"
  }

  it should "stream the task, its answer and its final status as Server-Sent Events" in {
    val response = post(plainAt, rpc("SendStreamingMessage", message(text("hello"))), "/a2a", V1)
    response.statusCode shouldBe 200
    response.headers.firstValue("Content-Type").orElse("") should startWith("text/event-stream")
    val results = response.body.split("\n\n").toVector.filterNot(_.startsWith(":")).map { frame =>
      frame should startWith("data: ")
      ujson.read(frame.stripPrefix("data: "))("result")
    }
    state(results.head("task")) shouldBe "TASK_STATE_WORKING"
    results.init.last("artifactUpdate")("artifact")("parts")(0)("text").str shouldBe "Echo: hello"
    state(results.last("statusUpdate")) shouldBe "TASK_STATE_COMPLETED"
  }

  it should "answer an approval over two requests" in {
    val waiting = send(approvingAt, message(text("deploy")))
    state(waiting) shouldBe "TASK_STATE_INPUT_REQUIRED"
    val asked = waiting("status")("message")("parts").arr
      .collectFirst { case p if p.obj.contains("data") => p("data")("interrupts")(0) }
      .getOrElse(fail(s"no interrupt in $waiting"))
    asked("tool").str shouldBe ExampleAgent.PauseTool
    val approve =
      ujson.Obj("data" -> ujson.Obj("answers" -> ujson.Obj(asked("id").str -> ujson.Obj("decision" -> "approve"))))
    val done = send(approvingAt, message(approve, taskId = Some(waiting("id").str)))
    state(done) shouldBe "TASK_STATE_COMPLETED"
    answer(done) shouldBe "Echo: deploy"
  }

  it should "answer VersionNotSupported to a client of another version, read from the header or the parameter" in {
    val body = rpc("GetTask", ujson.Obj("id" -> "none"))
    def codeOf(path: String, headers: (String, String)*): Int = {
      val response = post(plainAt, body, path, headers*)
      withClue(response.body)(response.statusCode shouldBe 200)
      code(ujson.read(response.body))
    }
    codeOf("/a2a") shouldBe -32009
    codeOf("/a2a", "A2A-Version" -> "0.3") shouldBe -32009
    codeOf("/a2a?A2A-Version=0.3") shouldBe -32009
    // the version is taken, so the task is looked for
    codeOf("/a2a", "a2a-version" -> "1.0") shouldBe -32001
    codeOf("/a2a?A2A-Version=1.0") shouldBe -32001
  }

  it should "keep one tenant's task from another" in {
    val task = send(plainAt, message(text("hello")), "X-Tenant-Id" -> "acme")
    val id   = ujson.Obj("id" -> task("id").str)
    call(plainAt, "GetTask", id, "X-Tenant-Id" -> "acme")("result")("id") shouldBe task("id")
    code(call(plainAt, "GetTask", id, "X-Tenant-Id" -> "other")) shouldBe -32001
    code(call(plainAt, "GetTask", id)) shouldBe -32001
  }

  it should "answer 413 to a body over the limit, and 204 to a notification" in {
    val long = post(plainAt, rpc("SendMessage", message(text("x" * MaxBody))), "/a2a", V1)
    long.statusCode shouldBe 413
    ujson.read(long.body)("error").str shouldBe "PayloadTooLarge"
    val notification = post(plainAt, """{"jsonrpc":"2.0","method":"GetTask"}""", "/a2a", V1)
    notification.statusCode shouldBe 204
    notification.body shouldBe ""
  }

  it should "read a message longer than the adapter's default cap, up to maxBodyBytes" in {
    val long = "x" * (A2aOptions.DefaultMaxRequestChars + 1)
    answer(send(slowAt, message(text(long)))) shouldBe s"Echo: $long"
  }

  it should "answer turns longer than the server's write timeout, streamed or not, on one connection" in {
    // the client keeps its connection, so the later replies follow a write longer ago than the timeout
    (1 to 2).foreach(i => answer(send(slowAt, message(text(s"slow $i")))) shouldBe s"Echo: slow $i")
    val streamed = post(slowAt, rpc("SendStreamingMessage", message(text("slow"))), "/a2a", V1)
    streamed.body should include(": keep-alive")
    streamed.body should include("TASK_STATE_COMPLETED")
  }

  /** Starts a streamed turn in `context` and drops the connection once the reply has begun. */
  private def leave(at: Instance, context: String): Unit = {
    val body = rpc("SendStreamingMessage", message(text("left"), Some(context)))
    Using.resource(new Socket("127.0.0.1", at.port)) { socket =>
      val head = s"POST /a2a HTTP/1.1\r\nHost: localhost\r\nA2A-Version: 1.0\r\nContent-Length: ${body.length}\r\n\r\n"
      socket.getOutputStream.write((head + body).getBytes(StandardCharsets.UTF_8))
      socket.getOutputStream.flush()
      socket.getInputStream.read() should be > 0 // the reply has begun
      socket.setSoLinger(true, 0)                // gone, as a killed client is
    }
  }

  private def states(at: Instance, context: String): List[String] =
    call(at, "ListTasks", ujson.Obj("contextId" -> context))("result")("tasks").arr.map(state).toList

  it should "cancel the turn of a client that left its stream while a tool runs" in {
    leave(stuckAt, "c-stuck")
    eventually(states(stuckAt, "c-stuck") shouldBe List("TASK_STATE_CANCELED"))
  }

  it should "take the next message of a context whose client left its stream" in {
    val context = "c-left"
    leave(slowAt, context)
    eventually(states(slowAt, context) shouldBe List("TASK_STATE_CANCELED"))
    answer(send(slowAt, message(text("back"), Some(context)))) shouldBe "Echo: back"
  }
}
