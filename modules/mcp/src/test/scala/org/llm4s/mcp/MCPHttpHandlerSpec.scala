package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.llm4s.error.CancelledError
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolFunction }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicLong, AtomicReference }
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.util.Success

/**
 * `MCPHttpHandler` without any HTTP server (#4353): who is let in, which tools each caller gets, whose a session is,
 * `instructions`, and `close()`. [[MCPServerReferenceClientSpec]] mounts one in an HTTP server, for the official client.
 */
class MCPHttpHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val handlerLog = LoggerFactory.getLogger(classOf[MCPHttpHandler[?]]).asInstanceOf[LBLogger]

  override def beforeAll(): Unit = handlerLog.setLevel(Level.OFF)
  override def afterAll(): Unit  = handlerLog.setLevel(null)

  private def tool(name: String)(run: => String): ToolFunction[String] =
    ToolBuilder[String](name, s"The $name tool", Schema.`object`[Map[String, Any]]("No parameters"))
      .withHandler(_ => Right(run))
      .build()
      .fold(e => fail(e.formatted), identity)

  /** A tool that runs until it is interrupted or released; `outcome` says which. */
  private class Waiting(name: String) {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val outcome = new AtomicReference[String]("not finished")
    val served: MCPServedTool = MCPServedTool(tool(name) {
      entered.countDown()
      val interrupted = CancelledError.catchInterrupt(release.await(30, TimeUnit.SECONDS)).isLeft
      outcome.set(if (interrupted) "interrupted" else "released")
      outcome.get
    })
  }

  /** Callers by token, which can be withdrawn, each with its own tools. */
  private class Tokens(callers: (String, String)*)(offered: String => Seq[MCPServedTool]) extends MCPAccess[String] {
    private val byToken = new ConcurrentHashMap[String, String]()
    callers.foreach { case (token, caller) => byToken.put(token, caller) }

    def withdraw(token: String): Unit = byToken.remove(token): Unit

    def authenticate(request: MCPHttpRequest): Option[String] =
      request.bearerToken.flatMap(token => Option(byToken.get(token)))
    def tools(caller: String): Seq[MCPServedTool]             = offered(caller)
    override def instructions(caller: String): Option[String] = Option.when(caller != "bob")(s"Hello $caller")
  }

  private val options = MCPHandlerOptions("Handler", "1.0")

  /** Alice and Bob: each has a tool named after them, and both have `shared`, which answers with the caller's name. */
  private def twoCallers(options: MCPHandlerOptions = options, extra: Seq[MCPServedTool] = Nil) = {
    val access = new Tokens("alice-token" -> "alice", "bob-token" -> "bob")(caller =>
      Seq(MCPServedTool(tool(s"$caller-only")("mine")), MCPServedTool(tool("shared")(s"called by $caller"))) ++ extra
    )
    access -> new MCPHttpHandler(options, access)
  }

  private def send(
    handler: MCPHttpHandler[?],
    token: String,
    body: ujson.Value,
    headers: (String, String)*
  ): MCPHttpResponse =
    handler.handle(
      MCPHttpRequest(
        "POST",
        "/mcp",
        Map("content-type" -> "application/json", "authorization" -> s"Bearer $token") ++ headers,
        body.render().getBytes(StandardCharsets.UTF_8)
      )
    )

  private def delete(handler: MCPHttpHandler[?], token: String, session: String): MCPHttpResponse =
    handler.handle(
      MCPHttpRequest(
        "DELETE",
        "/mcp",
        Map("Authorization" -> s"Bearer $token", "Mcp-Session-Id" -> session),
        Array.emptyByteArray
      )
    )

  private def text(response: MCPHttpResponse): String      = new String(response.body, StandardCharsets.UTF_8)
  private def json(response: MCPHttpResponse): ujson.Value = ujson.read(text(response))

  private def request(id: Int, method: String, params: ujson.Value = ujson.Obj()): ujson.Value =
    ujson.Obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params)
  private def call(id: Int, name: String): ujson.Value =
    request(id, "tools/call", ujson.Obj("name" -> name, "arguments" -> ujson.Obj()))
  private def cancel(id: Int): ujson.Value =
    ujson.Obj("jsonrpc" -> "2.0", "method" -> "notifications/cancelled", "params" -> ujson.Obj("requestId" -> id))

  private def open(handler: MCPHttpHandler[?], token: String): String = {
    val reply = send(handler, token, request(0, "initialize", ujson.Obj("protocolVersion" -> "2025-06-18")))
    reply.status shouldBe 200
    reply.headers("mcp-session-id")
  }

  /** Runs `send` on another thread; its reply, once it has one. */
  private def inBackground(send: => MCPHttpResponse): () => MCPHttpResponse = {
    val reply  = new AtomicReference[Option[MCPHttpResponse]](None)
    val thread = Thread.ofVirtual().start(() => reply.set(Some(send)))
    () => { thread.join(15_000); reply.get.getOrElse(fail("no reply")) }
  }

  "MCPHttpHandler" should "list each caller its own tools, and call another's an unknown tool" in {
    val (_, handler) = twoCallers()
    def listed(token: String) =
      json(send(handler, token, request(1, "tools/list")))("result")("tools").arr.map(_("name").str).toSeq
    listed("alice-token") shouldBe Seq("alice-only", "shared")
    listed("bob-token") shouldBe Seq("bob-only", "shared")

    val refused = json(send(handler, "bob-token", call(2, "alice-only")))("error")
    refused("code").num shouldBe MCPErrorCodes.INVALID_PARAMS
    // word for word what a tool that does not exist is answered, so Bob learns nothing from it
    refused("message").str shouldBe "Unknown tool: alice-only"
    json(send(handler, "bob-token", call(3, "nope")))("error")("message").str shouldBe "Unknown tool: nope"
  }

  it should "run a tool built for the caller" in {
    val (_, handler) = twoCallers()
    def answer(token: String) =
      json(send(handler, token, call(1, "shared")))("result")("content")(0)("text").str
    answer("alice-token") shouldBe "called by alice"
    answer("bob-token") shouldBe "called by bob"
  }

  it should "list a tool with its annotations and output schema" in {
    val schema = ujson.Obj("type" -> "object")
    val served = MCPServedTool(tool("read")("x"))
      .withAnnotations(MCPToolAnnotations(readOnlyHint = Some(true)))
      .withOutputSchema(schema)
    val (_, handler) = twoCallers(extra = Seq(served))
    val listed       = json(send(handler, "bob-token", request(1, "tools/list")))("result")("tools").arr
    listed.last("annotations") shouldBe ujson.Obj("readOnlyHint" -> true)
    listed.last("outputSchema") shouldBe schema
    listed.head.obj.keySet should contain noneOf ("annotations", "outputSchema")
  }

  it should "send a caller its instructions, and leave the field out when there are none" in {
    val (_, handler)               = twoCallers()
    def initialized(token: String) = json(send(handler, token, request(1, "initialize")))("result")
    initialized("alice-token")("instructions").str shouldBe "Hello alice"
    initialized("bob-token").obj.contains("instructions") shouldBe false
  }

  it should "answer 401 without a known token, whatever the request" in {
    val (_, handler) = twoCallers()
    val refused      = send(handler, "carol-token", request(1, "tools/list"))
    refused.status shouldBe 401
    refused.headers("WWW-Authenticate") shouldBe "Bearer"
    handler.handle(MCPHttpRequest("GET", "/mcp", Map.empty, Array.emptyByteArray)).status shouldBe 401
    handler.handle(MCPHttpRequest("DELETE", "/mcp", Map.empty, Array.emptyByteArray)).status shouldBe 401
  }

  it should "send the application's challenge with a 401" in {
    val challenge    = """Bearer resource_metadata="https://api.example/.well-known/oauth-protected-resource""""
    val (_, handler) = twoCallers(options.withChallenge(challenge))
    val refused      = send(handler, "carol-token", request(1, "tools/list"))
    refused.status shouldBe 401
    refused.headers("WWW-Authenticate") shouldBe challenge
  }

  it should "answer 401 to the next request after a token is withdrawn, in an open session too" in {
    val (access, handler) = twoCallers()
    val session           = open(handler, "alice-token")
    send(handler, "alice-token", request(1, "ping"), "mcp-session-id" -> session).status shouldBe 200
    access.withdraw("alice-token")
    send(handler, "alice-token", request(2, "ping"), "mcp-session-id" -> session).status shouldBe 401
  }

  it should "answer another caller's session as one that does not exist" in {
    val waiting      = new Waiting("wait")
    val (_, handler) = twoCallers(extra = Seq(waiting.served))
    val session      = open(handler, "alice-token")
    val running      = inBackground(send(handler, "alice-token", call(7, "wait"), "mcp-session-id" -> session))
    waiting.entered.await(10, TimeUnit.SECONDS) shouldBe true

    val called  = send(handler, "bob-token", request(8, "tools/list"), "mcp-session-id" -> session)
    val unknown = send(handler, "bob-token", request(8, "tools/list"), "mcp-session-id" -> "not-a-session")
    called.status shouldBe 404
    text(called) shouldBe text(unknown)
    send(handler, "bob-token", cancel(7), "mcp-session-id" -> session).status shouldBe 404
    val deleted = delete(handler, "bob-token", session)
    deleted.status shouldBe 404
    text(deleted) shouldBe text(delete(handler, "bob-token", "not-a-session"))

    // nothing Bob sent reached Alice's call or session
    waiting.release.countDown()
    running().status shouldBe 200
    waiting.outcome.get shouldBe "released"
    send(handler, "alice-token", request(9, "ping"), "mcp-session-id" -> session).status shouldBe 200
  }

  it should "let a caller cancel its own call, and end its own session" in {
    val first        = new Waiting("first")
    val second       = new Waiting("second")
    val (_, handler) = twoCallers(extra = Seq(first.served, second.served))
    val session      = open(handler, "alice-token")

    val cancelled = inBackground(send(handler, "alice-token", call(1, "first"), "mcp-session-id" -> session))
    first.entered.await(10, TimeUnit.SECONDS) shouldBe true
    send(handler, "alice-token", cancel(1), "mcp-session-id" -> session).status shouldBe 202
    cancelled().status shouldBe 202
    first.outcome.get shouldBe "interrupted"

    val ended = inBackground(send(handler, "alice-token", call(2, "second"), "mcp-session-id" -> session))
    second.entered.await(10, TimeUnit.SECONDS) shouldBe true
    delete(handler, "alice-token", session).status shouldBe 200
    ended().status shouldBe 202
    second.outcome.get shouldBe "interrupted"
    send(handler, "alice-token", request(3, "ping"), "mcp-session-id" -> session).status shouldBe 404
  }

  it should "take two equal callers for the same one" in {
    final case class User(id: Int)
    val handler = new MCPHttpHandler(
      options,
      new MCPAccess[User] {
        def authenticate(request: MCPHttpRequest): Option[User] = request.bearerToken.map(token => User(token.length))
        def tools(caller: User): Seq[MCPServedTool]             = Nil
      }
    )
    val session = open(handler, "one")
    send(handler, "two", request(1, "ping"), "mcp-session-id" -> session).status shouldBe 200
    send(handler, "three", request(1, "ping"), "mcp-session-id" -> session).status shouldBe 404
  }

  it should "evict a caller's own session at the limit, not another's" in {
    val clock  = new AtomicLong(0)
    val access = new Tokens("alice-token" -> "alice", "bob-token" -> "bob", "eve-token" -> "eve")(_ => Nil)
    val handler =
      new MCPHttpHandler(options.withMaxSessions(2), access, MCPHttpHandler.Hooks(nowMillis = () => clock.get))
    def alive(token: String, session: String) =
      send(handler, token, request(1, "ping"), "mcp-session-id" -> session).status == 200
    val alice = open(handler, "alice-token")
    clock.incrementAndGet()
    val bob = open(handler, "bob-token")
    clock.incrementAndGet()
    val bobAgain = open(handler, "bob-token")
    handler.sessionCount shouldBe 2
    alive("bob-token", bob) shouldBe false
    alive("alice-token", alice) shouldBe true
    clock.incrementAndGet()
    alive("bob-token", bobAgain) shouldBe true
    // a caller with no session of its own takes the place of the one unused for longest
    val eve = open(handler, "eve-token")
    alive("alice-token", alice) shouldBe false
    alive("bob-token", bobAgain) shouldBe true
    alive("eve-token", eve) shouldBe true
  }

  it should "evict a session of the caller that has the most, not of one that has few" in {
    val clock  = new AtomicLong(0)
    val access = new Tokens(Seq("alice", "bob", "carol", "dave").map(name => s"$name-token" -> name)*)(_ => Nil)
    val handler =
      new MCPHttpHandler(options.withMaxSessions(10), access, MCPHttpHandler.Hooks(nowMillis = () => clock.get))
    def opened(token: String) = { clock.incrementAndGet(); open(handler, token) }
    def alive(token: String, session: String) =
      send(handler, token, request(1, "ping"), "mcp-session-id" -> session).status == 200
    // Bob's and Carol's are the ones unused for longest
    val bob   = opened("bob-token")
    val carol = opened("carol-token")
    val alice = Seq.fill(8)(opened("alice-token"))

    val dave = opened("dave-token")
    val bob2 = opened("bob-token")
    handler.sessionCount shouldBe 10
    alice.map(alive("alice-token", _)) shouldBe Seq(false, false) ++ Seq.fill(6)(true)
    Seq(alive("bob-token", bob), alive("bob-token", bob2)) shouldBe Seq(true, true)
    alive("carol-token", carol) shouldBe true
    alive("dave-token", dave) shouldBe true
  }

  it should "expire a session that has gone unused" in {
    val clock  = new AtomicLong(0)
    val access = new Tokens("alice-token" -> "alice")(_ => Nil)
    val handler = new MCPHttpHandler(
      options.withSessionIdleTimeout(1.minute),
      access,
      MCPHttpHandler.Hooks(nowMillis = () => clock.get)
    )
    val session = open(handler, "alice-token")
    clock.addAndGet(61.seconds.toMillis)
    send(handler, "alice-token", request(1, "ping"), "mcp-session-id" -> session).status shouldBe 404
  }

  it should "cancel the calls still running when it is closed, with a session or without, and answer 503" in {
    val inSession    = new Waiting("in-session")
    val sessionless  = new Waiting("sessionless")
    val (_, handler) = twoCallers(extra = Seq(inSession.served, sessionless.served))
    val session      = open(handler, "alice-token")
    val one          = inBackground(send(handler, "alice-token", call(1, "in-session"), "mcp-session-id" -> session))
    val two          = inBackground(send(handler, "bob-token", call(1, "sessionless")))
    inSession.entered.await(10, TimeUnit.SECONDS) shouldBe true
    sessionless.entered.await(10, TimeUnit.SECONDS) shouldBe true

    handler.close()
    one().status shouldBe 503
    two().status shouldBe 503
    inSession.outcome.get shouldBe "interrupted"
    sessionless.outcome.get shouldBe "interrupted"
    handler.registeredCalls shouldBe 0
    handler.sessionCount shouldBe 0
    send(handler, "alice-token", request(2, "tools/list")).status shouldBe 503
  }

  it should "not run a call that registers after the handler was closed" in {
    val ran          = new AtomicBoolean(false)
    val late         = MCPServedTool(tool("late") { ran.set(true); "ran" })
    val (_, handler) = twoCallers(extra = Seq(late))
    // The body is read after the request found the handler open, and before its call is registered
    val reply = handler.serve(
      "alice",
      "POST",
      Map("Content-Type" -> "application/json").get,
      () => { handler.close(); Success(call(1, "late").render()) }
    )
    reply.status shouldBe 503
    ran.get shouldBe false
    handler.registeredCalls shouldBe 0
  }

  it should "never let a call without a session be cancelled by a client" in {
    val waiting      = new Waiting("wait")
    val (_, handler) = twoCallers(extra = Seq(waiting.served))
    val running      = inBackground(send(handler, "alice-token", call(5, "wait")))
    waiting.entered.await(10, TimeUnit.SECONDS) shouldBe true
    send(handler, "alice-token", cancel(5)).status shouldBe 202
    waiting.release.countDown()
    running().status shouldBe 200
    waiting.outcome.get shouldBe "released"
  }

  it should "check Origin unless told not to, and Host only when told to" in {
    def status(options: MCPHandlerOptions, header: (String, String)) =
      send(twoCallers(options)._2, "alice-token", request(1, "ping"), header).status

    status(options, "Origin" -> "https://evil.example") shouldBe 403
    status(options, "Origin" -> "http://localhost:3000") shouldBe 200
    status(options.withAllowedOrigins(Set("https://App.example")), "Origin" -> "https://app.example") shouldBe 200
    status(options.withAllowedOrigins(None), "Origin" -> "https://evil.example") shouldBe 200

    status(options, "Host" -> "api.example") shouldBe 200
    val checked = options.withAllowedHosts(Set("API.example"))
    status(checked, "Host" -> "api.example:8443") shouldBe 200
    status(checked, "Host" -> "localhost:8080") shouldBe 200
    status(checked, "Host" -> "evil.example") shouldBe 403
    // a port in the setting is left out, as it is in the request
    val withPort = options.withAllowedHosts(Set("API.example:8443"))
    status(withPort, "Host" -> "api.example:8443") shouldBe 200
    status(withPort, "Host" -> "api.example") shouldBe 200
    status(withPort, "Host" -> "evil.example:8443") shouldBe 403
    // an IPv6 address may be set with or without the brackets it has in a request
    Seq("2001:DB8::1", "[2001:db8::1]", "[2001:db8::1]:8443").foreach { setting =>
      withClue(s"$setting: ") {
        val ipv6 = options.withAllowedHosts(Set(setting))
        status(ipv6, "Host" -> "[2001:db8::1]:8443") shouldBe 200
        status(ipv6, "Host" -> "[2001:db8::1]") shouldBe 200
        status(ipv6, "Host" -> "[2001:db8::2]") shouldBe 403
        status(ipv6, "Host" -> "2001") shouldBe 403
      }
    }
    send(twoCallers(checked)._2, "alice-token", request(1, "ping")).status shouldBe 403 // no Host at all
  }

  it should "refuse another method, another content type, a body over the limit and one nested too deep" in {
    val (_, handler) = twoCallers()
    val authorized   = Map("Authorization" -> "Bearer alice-token")
    val other        = handler.handle(MCPHttpRequest("GET", "/mcp", authorized, Array.emptyByteArray))
    other.status shouldBe 405
    other.headers("Allow") shouldBe "POST, DELETE"
    def post(contentType: String, body: Array[Byte]) =
      handler.handle(MCPHttpRequest("POST", "/mcp", authorized + ("Content-Type" -> contentType), body))
    post("text/plain", "{}".getBytes(StandardCharsets.UTF_8)).status shouldBe 415
    post("application/json", new Array[Byte](MCPServer.MaxMessageBytes + 1)).status shouldBe 413
    val deep = post("application/json", ("[" * 600 + "]" * 600).getBytes(StandardCharsets.UTF_8))
    deep.status shouldBe 400
    json(deep)("error")("code").num shouldBe MCPErrorCodes.INVALID_REQUEST
    json(post("application/json", "{".getBytes(StandardCharsets.UTF_8)))("error")("code").num shouldBe
      MCPErrorCodes.PARSE_ERROR
  }

  /** A handler whose access throws `error` from its method `failing`, or from the tool `a` it offers. */
  private def failingIn(failing: String, error: Throwable) = {
    def orFail(what: String, value: String): String = if (what == failing) throw error else value
    new MCPHttpHandler(
      options,
      new MCPAccess[String] {
        def authenticate(request: MCPHttpRequest): Option[String] = Some(orFail("authenticate", "alice"))
        def tools(caller: String): Seq[MCPServedTool] =
          Seq(MCPServedTool(tool(orFail("tools", "a"))(orFail("tool", "x"))))
        override def instructions(caller: String): Option[String] = Some(orFail("instructions", "x"))
      }
    )
  }

  it should "answer 500 when the access throws, without its message" in {
    Seq(new IllegalStateException("db password is hunter2"), new NoClassDefFoundError("hunter2/Driver")).foreach {
      error =>
        val requests = Seq(
          "authenticate" -> request(1, "ping"),
          "tools"        -> request(1, "tools/list"),
          "tools"        -> call(1, "a"),
          "instructions" -> request(1, "initialize")
        )
        requests.foreach { case (failing, body) =>
          withClue(s"$error from $failing, for ${body("method").str}: ") {
            val handler = failingIn(failing, error)
            val reply   = send(handler, "t", body)
            reply.status shouldBe 500
            text(reply) shouldBe "Internal server error"
            handler.registeredCalls shouldBe 0
          }
        }
    }
  }

  it should "answer 500 when the access is interrupted, and keep the thread's interrupt flag" in {
    Seq(
      "authenticate" -> request(1, "ping"),
      "tools"        -> request(1, "tools/list"),
      "instructions" -> request(1, "initialize")
    ).foreach { case (failing, body) =>
      withClue(s"from $failing: ") {
        val reply = send(failingIn(failing, new InterruptedException("hunter2")), "t", body)
        // read, and cleared for the next test, before anything else
        val interrupted = Thread.interrupted()
        reply.status shouldBe 500
        text(reply) shouldBe "Internal server error"
        interrupted shouldBe true
      }
    }
  }

  it should "say that a call was interrupted, and keep the thread's interrupt flag" in {
    Seq("tools", "tool").foreach { failing =>
      withClue(s"from $failing: ") {
        val reply       = send(failingIn(failing, new InterruptedException("hunter2")), "t", call(1, "a"))
        val interrupted = Thread.interrupted()
        reply.status shouldBe 200
        json(reply)("error")("message").str shouldBe "Tool call interrupted"
        interrupted shouldBe true
      }
    }
  }

  it should "leave no call behind, whatever a tool throws" in {
    val missing = failingIn("tool", new NoClassDefFoundError("hunter2/Driver"))
    val reply   = send(missing, "t", call(1, "a"))
    reply.status shouldBe 500
    text(reply) shouldBe "Internal server error"
    missing.registeredCalls shouldBe 0

    // Not one the handler answers: the application's server decides
    val overflowing = failingIn("tool", new StackOverflowError())
    intercept[StackOverflowError](send(overflowing, "t", call(1, "a")))
    overflowing.registeredCalls shouldBe 0
    // so closing it later does not interrupt this thread, which has moved on
    overflowing.close()
    Thread.interrupted() shouldBe false
  }

  "MCPHttpRequest" should "find a header whatever its case, and read a bearer token" in {
    def of(headers: (String, String)*) = MCPHttpRequest("POST", "/mcp", headers.toMap, Array.emptyByteArray)
    of("X-Project" -> "7").header("x-project") shouldBe Some("7")
    of().header("x-project") shouldBe None
    of("authorization" -> "bearer abc").bearerToken shouldBe Some("abc")
    of("Authorization" -> "Basic abc").bearerToken shouldBe None
    of("Authorization" -> "Bearer ").bearerToken shouldBe None
    of().bearerToken shouldBe None
  }

  it should "not show header values or the body as text" in {
    val shown = MCPHttpRequest(
      "POST",
      "/mcp",
      Map("Authorization" -> "Bearer alice-token"),
      "secret body".getBytes(StandardCharsets.UTF_8)
    ).toString
    shown shouldBe "MCPHttpRequest(POST /mcp, headers = [Authorization], body = 11 bytes)"
  }

  "MCPServer" should "send its instructions over Streamable HTTP and over stdio" in {
    val server = new MCPServer(
      MCPServerOptions(0, "/mcp", "Told", "1.0", instructions = Some("Start with search.")),
      Seq(tool("search")("x"))
    )
    server.start().fold(e => throw e, _ => ())
    try {
      val reply = java.net.http.HttpClient
        .newHttpClient()
        .send(
          java.net.http.HttpRequest
            .newBuilder(java.net.URI.create(s"http://127.0.0.1:${server.boundPort}/mcp"))
            .header("Content-Type", "application/json")
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(request(1, "initialize").render()))
            .build(),
          java.net.http.HttpResponse.BodyHandlers.ofString()
        )
      ujson.read(reply.body())("result")("instructions").str shouldBe "Start with search."
    } finally server.stop()

    val out = new java.io.ByteArrayOutputStream()
    MCPStdioServer("told", "1.0", Seq(tool("search")("x")), instructions = Some("Start with search.")).serve(
      new java.io.ByteArrayInputStream((request(1, "initialize").render() + "\n").getBytes(StandardCharsets.UTF_8)),
      out
    )
    ujson.read(out.toString(StandardCharsets.UTF_8))("result")("instructions").str shouldBe "Start with search."
  }
}
