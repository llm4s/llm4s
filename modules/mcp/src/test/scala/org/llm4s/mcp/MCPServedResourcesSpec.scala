package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger as LBLogger }
import org.llm4s.error.{ CancelledError, SimpleError }
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  ContentPart,
  Message,
  SystemMessage,
  ToolCall,
  ToolCallId,
  UserMessage
}
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterAll, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ CompletableFuture, CountDownLatch, Semaphore, TimeUnit }
import scala.collection.immutable.ArraySeq
import scala.concurrent.duration.*

/**
 * Resources and prompts served by [[MCPServer]], [[MCPStdioServer]] and [[MCPHttpHandler]] (#4224). The expected wire
 * values come from the MCP specification, revision 2025-06-18 (server/resources and server/prompts).
 */
class MCPServedResourcesSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with OptionValues
    with BeforeAndAfterAll {

  private val quiet = Seq(classOf[MCPHttpHandler[?]], classOf[MCPServer])
    .map(c => LoggerFactory.getLogger(c).asInstanceOf[LBLogger])
  override def beforeAll(): Unit = quiet.foreach(_.setLevel(Level.OFF))
  override def afterAll(): Unit  = quiet.foreach(_.setLevel(null))

  // ---- what is served

  private val readme = MCPResource("file:///README.md", "README")
    .withTitle("The readme")
    .withDescription("What this is")
    .withMimeType("text/markdown")
    .withSize(1024L)
  private val bytes    = ArraySeq[Byte](0, -1, 127, -128, 62, 63)
  private val pngBytes = IArray[Byte](-119, 80, 78, 71)
  private val reads    = new AtomicInteger()

  private val entered     = new Semaphore(0)
  private val interrupted = new Semaphore(0)

  private def untilInterrupted[A](a: A): Result[A] = {
    entered.release()
    CancelledError.catchInterrupt(new CountDownLatch(1).await(60, TimeUnit.SECONDS)) match {
      case Left(_)  => interrupted.release(); Left(SimpleError("interrupted"))
      case Right(_) => Right(a)
    }
  }

  private val resources = Seq(
    MCPServedResource(
      readme,
      () =>
        Right(
          Seq(MCPResourceContents.Text(readme.uri, s"read ${reads.incrementAndGet()}").withMimeType("text/markdown"))
        )
    ),
    MCPServedResource(MCPResource("db://raw", "raw"), () => Right(Seq(MCPResourceContents.Blob("db://raw", bytes)))),
    MCPServedResource(
      MCPResource("db://two", "two"),
      () => Right(Seq(MCPResourceContents.Text("db://two/a", "a"), MCPResourceContents.Text("db://two/b", "")))
    ),
    MCPServedResource(MCPResource("db://broken", "broken"), () => Left(SimpleError("the disk is gone"))),
    MCPServedResource(MCPResource("db://throws", "throws"), () => throw new IllegalStateException("secret-path")),
    MCPServedResource(MCPResource("db://unlinked", "unlinked"), () => throw new NoClassDefFoundError("secret/Driver")),
    MCPServedResource(
      MCPResource("db://lazy", "lazy"),
      () => Right(LazyList.from(1).map(_ => throw new IllegalStateException("secret-row")).take(1))
    ),
    MCPServedResource(MCPResource("db://slow", "slow"), () => untilInterrupted(Nil))
  )

  private val review = MCPPrompt("review")
    .withTitle("Review")
    .withDescription("Reviews code")
    .withArguments(
      Seq(
        MCPPromptArgument("code").withTitle("Code").withDescription("What to review").withRequired(true),
        MCPPromptArgument("tone")
      )
    )

  private def fixed(name: String, messages: Message*) =
    MCPServedPrompt(MCPPrompt(name), _ => Right(MCPPromptResult(messages)))

  private val picture = ContentPart.image(MediaSource.Inline(pngBytes), MediaType.Png).value
  private val linked =
    ContentPart.image(MediaSource.Url(java.net.URI.create("https://example.com/a.png")), MediaType.Png).value

  private val document = ContentPart.document(MediaSource.Inline(pngBytes), MediaType.Pdf).value

  private val prompts = Seq(
    MCPServedPrompt(
      review,
      args =>
        Right(
          MCPPromptResult(
            Seq(
              UserMessage(s"Review ${args("code")}, ${args.getOrElse("tone", "kindly")}"),
              AssistantMessage("Which language?")
            )
          ).withDescription("A review")
        )
    ),
    fixed("pictures", UserMessage(Vector(ContentPart.Text("Look:"), picture))),
    fixed("system", UserMessage("hi"), SystemMessage("be nice")),
    fixed("calls", AssistantMessage(Some("x"), Seq(ToolCall(ToolCallId("1"), "t", ujson.Obj())))),
    MCPServedPrompt(MCPPrompt("throws"), args => Right(MCPPromptResult(Seq(UserMessage(args("secret-name")))))),
    fixed("linked", UserMessage(Vector(linked))),
    fixed("empty", UserMessage(Vector.empty[ContentPart]), AssistantMessage("a")),
    fixed("document", UserMessage(Vector(ContentPart.Text("x"), document))),
    MCPServedPrompt(MCPPrompt("broken"), _ => Left(SimpleError("no template"))),
    MCPServedPrompt(MCPPrompt("slow"), _ => untilInterrupted(MCPPromptResult(Nil)))
  )

  private val slow =
    Seq("resources/read" -> ujson.Obj("uri" -> "db://slow"), "prompts/get" -> ujson.Obj("name" -> "slow"))

  // ---- the wire, over a handler

  /** Everyone is a caller by the name they give; `nobody` is offered nothing. */
  private val access = new MCPAccess[String] {
    def authenticate(request: MCPHttpRequest): Option[String] = request.header("X-Caller")
    def tools(caller: String): Seq[MCPServedTool]             = Nil
    override def resources(caller: String): Seq[MCPServedResource] =
      if (caller == "nobody") Nil else resourcesOf(caller)
    override def prompts(caller: String): Seq[MCPServedPrompt] =
      if (caller == "nobody") Nil
      else MCPServedResourcesSpec.this.prompts :+ fixed(s"$caller's", UserMessage(s"for $caller"))
  }
  private def resourcesOf(caller: String) =
    resources :+ MCPServedResource(
      MCPResource(s"mine://$caller", "mine"),
      () => Right(Seq(MCPResourceContents.Text(s"mine://$caller", caller)))
    )
  private val handler = new MCPHttpHandler(MCPHandlerOptions("served", "1.0"), access)

  private def request(id: Int, method: String, params: ujson.Value): String =
    ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))

  private def ask(method: String, params: ujson.Value = ujson.Obj(), caller: String = "ann"): ujson.Value = {
    val reply = handler.handle(
      MCPHttpRequest(
        "POST",
        "/mcp",
        Map("Content-Type" -> "application/json", "X-Caller" -> caller),
        request(1, method, params).getBytes(StandardCharsets.UTF_8)
      )
    )
    reply.status shouldBe 200
    ujson.read(new String(reply.body, StandardCharsets.UTF_8))
  }

  private def initialize(caller: String) =
    ask("initialize", ujson.Obj("protocolVersion" -> "2025-06-18"), caller)("result")("capabilities")

  "initialize" should "advertise resources and prompts only to a caller that has some" in {
    initialize("ann") shouldBe ujson.Obj(
      "tools"     -> ujson.Obj("listChanged" -> false),
      "resources" -> ujson.Obj("listChanged" -> false),
      "prompts"   -> ujson.Obj("listChanged" -> false)
    )
    initialize("nobody") shouldBe ujson.Obj("tools" -> ujson.Obj("listChanged" -> false))
  }

  "A server without resources or prompts" should "answer their methods as it does any it does not know" in {
    val unknown = ujson.Obj("code" -> -32601, "message" -> "Method not found")
    val params  = ujson.Obj("uri" -> readme.uri, "name" -> "review")
    val methods =
      Seq("no/such", "resources/list", "resources/templates/list", "resources/read", "prompts/list", "prompts/get")
    for (m <- methods) withClue(m)(ask(m, params, "nobody")("error") shouldBe unknown)
  }

  "resources/list" should "list each resource with the fields it has, and no others" in {
    val listed = ask("resources/list")("result")("resources").arr
    listed.head shouldBe ujson.Obj(
      "uri"         -> "file:///README.md",
      "name"        -> "README",
      "title"       -> "The readme",
      "description" -> "What this is",
      "mimeType"    -> "text/markdown",
      "size"        -> 1024
    )
    listed(1) shouldBe ujson.Obj("uri" -> "db://raw", "name" -> "raw")
  }

  "resources/templates/list" should "be empty, not an error, on a server with resources" in {
    ask("resources/templates/list")("result") shouldBe ujson.Obj("resourceTemplates" -> ujson.Arr())
  }

  "resources/read" should "send text as text and bytes as base64" in {
    ask("resources/read", ujson.Obj("uri" -> "db://raw"))("result") shouldBe
      ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> "db://raw", "blob" -> "AP9/gD4/")))
    ask("resources/read", ujson.Obj("uri" -> "db://two"))("result")("contents") shouldBe
      ujson.Arr(ujson.Obj("uri" -> "db://two/a", "text" -> "a"), ujson.Obj("uri" -> "db://two/b", "text" -> ""))
  }

  it should "read the resource again for each request" in {
    def text() = ask("resources/read", ujson.Obj("uri" -> readme.uri))("result")("contents")(0)("text").str
    text() should not be text()
  }

  it should "answer an unknown URI with -32002 and the URI, another caller's included" in {
    ask("resources/read", ujson.Obj("uri" -> "file:///nope"))("error") shouldBe
      ujson.Obj("code" -> -32002, "message" -> "Resource not found", "data" -> ujson.Obj("uri" -> "file:///nope"))
    ask("resources/read", ujson.Obj("uri" -> "mine://ann"))("result")("contents")(0)("text").str shouldBe "ann"
    ask("resources/read", ujson.Obj("uri" -> "mine://ann"), "bob")("error")("code").num shouldBe -32002
  }

  it should "refuse a missing uri, or one that is not a string, with -32602" in {
    ask("resources/read")("error")("code").num shouldBe -32602
    ask("resources/read", ujson.Obj("uri" -> 7))("error")("code").num shouldBe -32602
  }

  it should "answer a failed read with -32603 and its message" in {
    val error = ask("resources/read", ujson.Obj("uri" -> "db://broken"))("error")
    error("code").num shouldBe -32603
    error("message").str should include("the disk is gone")
  }

  it should "answer code that throws with -32603, as a prompt does, without the exception's text" in {
    val failing =
      Seq("db://throws", "db://unlinked", "db://lazy").map(uri => "resources/read" -> ujson.Obj("uri" -> uri)) :+
        ("prompts/get" -> ujson.Obj("name" -> "throws"))
    for ((method, params) <- failing) withClue(params) {
      ask(method, params)("error") shouldBe ujson.Obj("code" -> -32603, "message" -> s"$method failed")
    }
  }

  it should "read the last of two resources with one URI, as the last of two tools with one name is called" in {
    def one(text: String) =
      MCPServedResource(MCPResource("a://b", text), () => Right(Seq(MCPResourceContents.Text("a://b", text))))
    val request  = JsonRpcRequest("2.0", "1", "resources/read", Some(ujson.Obj("uri" -> "a://b")))
    val requests = new ResourceRequests(LoggerFactory.getLogger(getClass), identity)
    requests.read(request, Seq(one("first"), one("last"))).result.value("contents")(0)("text").str shouldBe "last"
  }

  "prompts/list" should "list each prompt and its arguments with the fields they have" in {
    val listed = ask("prompts/list")("result")("prompts").arr
    listed.head shouldBe ujson.Obj(
      "name"        -> "review",
      "title"       -> "Review",
      "description" -> "Reviews code",
      "arguments" -> ujson.Arr(
        ujson.Obj("name" -> "code", "required" -> true, "title" -> "Code", "description" -> "What to review"),
        ujson.Obj("name" -> "tone", "required" -> false)
      )
    )
    listed(1) shouldBe ujson.Obj("name" -> "pictures")
  }

  private def get(name: String, arguments: ujson.Value = ujson.Obj()) =
    ask("prompts/get", ujson.Obj("name" -> name, "arguments" -> arguments))

  private def said(role: String, text: String) =
    ujson.Obj("role" -> role, "content" -> ujson.Obj("type" -> "text", "text" -> text))

  "prompts/get" should "fill the prompt in with the client's arguments" in {
    get("review", ujson.Obj("code" -> "f(x)", "tone" -> "sternly"))("result") shouldBe ujson.Obj(
      "messages"    -> ujson.Arr(said("user", "Review f(x), sternly"), said("assistant", "Which language?")),
      "description" -> "A review"
    )
    get("review", ujson.Obj("code" -> "f(x)"))("result")("messages")(0) shouldBe said("user", "Review f(x), kindly")
  }

  it should "send each block of a user message as a message of its own" in {
    get("pictures")("result")("messages") shouldBe ujson.Arr(
      said("user", "Look:"),
      ujson.Obj(
        "role"    -> "user",
        "content" -> ujson.Obj("type" -> "image", "data" -> "iVBORw==", "mimeType" -> "image/png")
      )
    )
  }

  it should "not know another caller's prompt" in {
    val mine = ujson.Obj("name" -> "ann's")
    ask("prompts/get", mine)("result")("messages") shouldBe ujson.Arr(said("user", "for ann"))
    ask("prompts/get", mine, "bob")("error")("code").num shouldBe -32602
    ask("prompts/list", caller = "bob")("result")("prompts").arr.map(_("name").str) should not contain "ann's"
  }

  it should "take arguments left out, or null, as none" in {
    ask("prompts/get", ujson.Obj("name" -> "pictures"))("result")("messages").arr should have size 2
    get("pictures", ujson.Null)("result")("messages").arr should have size 2
  }

  it should "refuse an unknown prompt, a missing required argument and one that is not a string with -32602" in {
    for {
      (reply, named) <- Seq(
        get("nope")                                          -> "nope",
        ask("prompts/get")                                   -> "",
        get("review", ujson.Obj("tone" -> "x"))              -> "code",
        get("review", ujson.Obj("code" -> "x", "tone" -> 7)) -> "tone",
        get("review", ujson.Arr("code"))                     -> "object"
      )
    } {
      reply("error")("code").num shouldBe -32602
      reply("error")("message").str should include(named)
    }
  }

  it should "answer a prompt that fails, or that MCP cannot carry, with -32603 saying why" in {
    for (
      (name, why) <- Seq(
        "broken"   -> "no template",
        "system"   -> "Message 2",
        "calls"    -> "tool calls",
        "linked"   -> "media",
        "document" -> "document",
        "empty"    -> "no content"
      )
    ) {
      val error = get(name)("error")
      withClue(name)(error("code").num shouldBe -32603)
      error("message").str should include(why)
    }
  }

  // ---- llm4s's own client, over the server's two HTTP transports

  private def overHttp(test: MCPClientImpl => Unit): Unit = {
    val server = new MCPServer(
      MCPServerOptions(0, "/mcp", "served", "1.0"),
      Nil,
      resources = resources,
      prompts = prompts
    )
    server.start().fold(e => throw e, _ => ())
    val base = s"http://127.0.0.1:${server.boundPort}/mcp"
    // scalafix:off
    try
      for (transport <- Seq(StreamableHTTPTransport(base, "http"), SSETransport(s"$base/sse", "sse"))) {
        val client = new MCPClientImpl(MCPServerConfig("served", transport, 10.seconds))
        try withClue(transport)(test(client))
        finally client.close()
      }
    finally server.stop()
    // scalafix:on
  }

  "MCPServer" should "give llm4s's client back what it serves, over both HTTP transports" in overHttp { client =>
    client.initialize().value
    client.listResources().value shouldBe resources.map(_.resource)
    client.listResourceTemplates().value shouldBe Nil
    client.readResource("db://raw").value shouldBe Seq(MCPResourceContents.Blob("db://raw", bytes))
    client.readResource("file:///nope").left.value.message should include("-32002")
    client.listPrompts().value shouldBe prompts.map(_.prompt)
    client.getPrompt("review", Map("code" -> "f(x)")).value.messages shouldBe
      Seq(UserMessage(Vector(ContentPart.Text("Review f(x), kindly"))), AssistantMessage("Which language?"))
    client.getPrompt("pictures", Map.empty).value.messages shouldBe
      Seq(UserMessage(Vector(ContentPart.Text("Look:"))), UserMessage(Vector(picture)))
    client.getPrompt("review", Map.empty).left.value.message should include("code")
  }

  it should "serve a registry's tools with resources and prompts beside them" in {
    val server = MCPServer.fromRegistry(
      MCPServerOptions(0, "/mcp", "served", "1.0"),
      ToolRegistry.of(Nil).value,
      resources = resources,
      prompts = prompts
    )
    server.start().fold(e => throw e, _ => ())
    val client = new MCPClientImpl(
      MCPServerConfig("r", StreamableHTTPTransport(s"http://127.0.0.1:${server.boundPort}/mcp", "r"), 10.seconds)
    )
    client.listResources().map(_.size) shouldBe Right(resources.size)
    client.listPrompts().map(_.size) shouldBe Right(prompts.size)
    client.close()
    server.stop()
  }

  // ---- cancelling

  "A notifications/cancelled" should "interrupt a read and a prompt over HTTP, with no reply to either" in {
    def send(session: Option[String], body: String) = handler.handle(
      MCPHttpRequest(
        "POST",
        "/mcp",
        Map("Content-Type" -> "application/json", "X-Caller" -> "ann") ++ session.map("mcp-session-id" -> _),
        body.getBytes(StandardCharsets.UTF_8)
      )
    )
    val session = send(None, request(0, "initialize", ujson.Obj())).headers("mcp-session-id")
    for ((method, params) <- slow) withClue(method) {
      val reply = CompletableFuture.supplyAsync(() => send(Some(session), request(5, method, params)))
      entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      send(Some(session), """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":5}}""")
      interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      val cancelled = reply.get(15, TimeUnit.SECONDS)
      cancelled.status shouldBe 202
      cancelled.body shouldBe empty
    }
    handler.registeredCalls shouldBe 0
  }

  it should "interrupt a read and a prompt over the legacy HTTP+SSE transport" in {
    val server = new MCPServer(MCPServerOptions(0, "/mcp", "s", "1.0"), Nil, resources = resources, prompts = prompts)
    server.start().fold(e => throw e, _ => ())
    val stream = SseTestStream.open(server.boundPort, "/mcp/sse", timeout = 20.seconds)
    val events = new java.io.BufferedReader(new java.io.InputStreamReader(stream.body, StandardCharsets.UTF_8))
    def data(): String =
      CompletableFuture
        .supplyAsync(() =>
          Iterator.continually(events.readLine()).find(_.startsWith("data: ")).fold("")(_.stripPrefix("data: "))
        )
        .get(20, TimeUnit.SECONDS)
    val endpoint = java.net.URI.create(s"http://127.0.0.1:${server.boundPort}${data()}")
    val http     = java.net.http.HttpClient.newHttpClient()
    def send(body: String): Unit =
      http.sendAsync(
        java.net.http.HttpRequest
          .newBuilder(endpoint)
          .header("Content-Type", "application/json")
          .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
          .build(),
        java.net.http.HttpResponse.BodyHandlers.discarding()
      ): Unit

    for ((method, params) <- slow) withClue(method) {
      send(request(5, method, params))
      entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":5}}""")
      interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      // the next reply on the stream is the ping's: the cancelled request has none
      send(request(6, "ping", ujson.Obj()))
      ujson.read(data())("id").num shouldBe 6
    }
    stream.close()
    http.close()
    server.stop()
  }

  it should "interrupt a read and a prompt over stdio, while the server goes on reading its input" in {
    val inbound  = java.nio.channels.Pipe.open()
    val outbound = java.nio.channels.Pipe.open()
    val toServer = java.nio.channels.Channels.newOutputStream(inbound.sink())
    val out      = java.nio.channels.Channels.newOutputStream(outbound.sink())
    val replies = new java.io.BufferedReader(
      new java.io.InputStreamReader(java.nio.channels.Channels.newInputStream(outbound.source()), "UTF-8")
    )
    val serving = Thread.ofVirtual().start { () =>
      MCPStdioServer
        .fromRegistry("served", "1.0", ToolRegistry.of(Nil).value, resources = resources, prompts = prompts)
        .serve(java.nio.channels.Channels.newInputStream(inbound.source()), out)
      out.close()
    }
    def send(line: String): Unit = { toServer.write((line + "\n").getBytes("UTF-8")); toServer.flush() }
    def reply() = ujson.read(CompletableFuture.supplyAsync(() => replies.readLine()).get(20, TimeUnit.SECONDS))

    for ((method, params) <- slow) withClue(method) {
      send(request(5, method, params))
      entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":5}}""")
      interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      send(request(6, "resources/read", ujson.Obj("uri" -> "db://two")))
      val next = reply()
      next("id").num shouldBe 6
      next("result")("contents").arr should have size 2
    }
    toServer.close()
    serving.join(30000)
  }
}
