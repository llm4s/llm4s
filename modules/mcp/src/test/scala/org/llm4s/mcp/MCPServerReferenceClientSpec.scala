package org.llm4s.mcp

import com.sun.net.httpserver.HttpServer
import io.modelcontextprotocol.client.{ McpClient, McpSyncClient }
import io.modelcontextprotocol.client.transport.{ HttpClientSseClientTransport, HttpClientStreamableHttpTransport }
import io.modelcontextprotocol.spec.{ McpError, McpSchema }
import org.llm4s.llmconnect.model.{ AssistantMessage, UserMessage }
import org.llm4s.toolapi.{ Schema, ToolBuilder }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import scala.collection.immutable.ArraySeq
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * `MCPServer` driven by the official MCP Java SDK's client (#3200), over Streamable HTTP and the legacy HTTP+SSE
 * transport: the handshake, `ping`, `tools/list` with annotations, a tool call, resources and prompts (#4224), and
 * protocol errors. The SDK reads
 * our replies as the specification defines them, so a reply without `jsonrpc`, an id of the wrong type, or a
 * capability it cannot read fails here, as it would for any real client. An `MCPHttpHandler` mounted beside another
 * route of an application's own HTTP server passes the same conversation (#4353).
 */
class MCPServerReferenceClientSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val echo = ToolBuilder[ujson.Value](
    "echo",
    "Echoes its text",
    Schema.`object`[Map[String, Any]]("Echo parameters").withRequiredField("text", Schema.string("Text to echo"))
  ).withHandler(params => params.getString("text").map(text => ujson.Obj("echoed" -> text): ujson.Value))
    .build()
    .fold(e => fail(e.formatted), identity)

  private val resources = Seq(
    MCPServedResource(
      MCPResource("file:///README.md", "README").withMimeType("text/markdown").withSize(8L),
      () => Right(Seq(MCPResourceContents.Text("file:///README.md", "# LLM4S\n").withMimeType("text/markdown")))
    ),
    MCPServedResource(
      MCPResource("db://raw", "raw"),
      () => Right(Seq(MCPResourceContents.Blob("db://raw", ArraySeq[Byte](0, -1, 62))))
    )
  )

  private val prompts = Seq(
    MCPServedPrompt(
      MCPPrompt("review").withArguments(Seq(MCPPromptArgument("code").withRequired(true))),
      args => Right(MCPPromptResult(Seq(UserMessage(s"Review ${args("code")}"), AssistantMessage("Sure"))))
    )
  )

  private val server = new MCPServer(
    MCPServerOptions(0, "/mcp", "ReferenceClientServer", "1.2.3"),
    Seq(echo),
    Map("echo" -> MCPToolAnnotations(readOnlyHint = Some(true))),
    resources = resources,
    prompts = prompts
  )

  private val handler = new MCPHttpHandler(
    MCPHandlerOptions("ReferenceClientServer", "1.2.3"),
    new MCPAccess[String] {
      def authenticate(request: MCPHttpRequest): Option[String] = Some("anyone")
      def tools(caller: String): Seq[MCPServedTool] =
        Seq(MCPServedTool(echo).withAnnotations(MCPToolAnnotations(readOnlyHint = Some(true))))
      override def resources(caller: String): Seq[MCPServedResource] = MCPServerReferenceClientSpec.this.resources
      override def prompts(caller: String): Seq[MCPServedPrompt]     = MCPServerReferenceClientSpec.this.prompts
    }
  )

  /** The application: an HTTP server of its own, with `/health` and the handler at `/api/mcp`. */
  private val application = {
    val http    = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val threads = Executors.newVirtualThreadPerTaskExecutor()
    http.setExecutor(threads)
    http.createContext(
      "/health",
      exchange => {
        exchange.sendResponseHeaders(204, -1)
        exchange.close()
      }
    ): Unit
    http.createContext(
      "/api/mcp",
      exchange => {
        val headers =
          exchange.getRequestHeaders.asScala.map { case (name, values) => name -> values.asScala.mkString(",") }.toMap
        val response = handler.handle(
          MCPHttpRequest(
            exchange.getRequestMethod,
            exchange.getRequestURI.getPath,
            headers,
            exchange.getRequestBody.readAllBytes()
          )
        )
        response.headers.foreach { case (name, value) => exchange.getResponseHeaders.set(name, value) }
        exchange.sendResponseHeaders(response.status, if (response.body.isEmpty) -1 else response.body.length.toLong)
        if (response.body.nonEmpty) exchange.getResponseBody.write(response.body)
        exchange.close()
      }
    ): Unit
    http
  }

  override def beforeAll(): Unit = {
    server.start().fold(e => throw e, _ => ())
    application.start()
  }
  override def afterAll(): Unit = {
    server.stop()
    handler.close()
    application.stop(0)
  }

  private def base = s"http://127.0.0.1:${server.boundPort}"

  private def streamable(base: String = base, endpoint: String = "/mcp"): McpSyncClient =
    McpClient
      .sync(HttpClientStreamableHttpTransport.builder(base).endpoint(endpoint).build())
      .requestTimeout(Duration.ofSeconds(10))
      .build()

  private def legacySse(): McpSyncClient =
    McpClient
      .sync(HttpClientSseClientTransport.builder(base).sseEndpoint("/mcp/sse").build())
      .requestTimeout(Duration.ofSeconds(10))
      .build()

  private def conversation(client: McpSyncClient): Unit = {
    val init = client.initialize()
    init.serverInfo().name() shouldBe "ReferenceClientServer"
    init.serverInfo().version() shouldBe "1.2.3"
    Option(init.capabilities().tools()) should not be empty

    client.ping()

    val tools = client.listTools().tools().asScala
    tools.map(_.name()) shouldBe Seq("echo")
    tools.head.annotations().readOnlyHint() shouldBe true

    val call = client.callTool(
      McpSchema.CallToolRequest.builder("echo").arguments(Map[String, Object]("text" -> "hi").asJava).build()
    )
    call.isError() shouldBe false
    call.content().asScala.collect { case t: McpSchema.TextContent => t.text() }.mkString should include("hi")
    Option(call.structuredContent()).map(_.toString) shouldBe Some("{echoed=hi}")

    val unknown = Try(
      client.callTool(McpSchema.CallToolRequest.builder("nope").arguments(Map.empty[String, Object].asJava).build())
    )
    code(unknown) shouldBe Some(MCPErrorCodes.INVALID_PARAMS)

    init.capabilities().resources().listChanged() shouldBe false
    val listed = client.listResources().resources().asScala
    listed.map(_.uri()) shouldBe Seq("file:///README.md", "db://raw")
    listed.head.size() shouldBe 8L
    client.listResourceTemplates().resourceTemplates().asScala shouldBe empty
    def read(uri: String) =
      client.readResource(McpSchema.ReadResourceRequest.builder(uri).build()).contents().asScala.toSeq
    read("file:///README.md").collect { case t: McpSchema.TextResourceContents => t.text() } shouldBe Seq("# LLM4S\n")
    read("db://raw").collect { case b: McpSchema.BlobResourceContents => b.blob() } shouldBe Seq("AP8+")
    code(Try(read("file:///nope"))) shouldBe Some(-32002)

    init.capabilities().prompts().listChanged() shouldBe false
    val prompt = client.listPrompts().prompts().asScala.toSeq
    prompt.map(_.name()) shouldBe Seq("review")
    prompt.head.arguments().asScala.map(a => a.name() -> a.required()) shouldBe Seq("code" -> true)
    def get(arguments: Map[String, Object]) =
      client.getPrompt(McpSchema.GetPromptRequest.builder("review").arguments(arguments.asJava).build())
    get(Map("code" -> "f(x)")).messages().asScala.map(m => m.role() -> m.content()).collect {
      case (role, t: McpSchema.TextContent) => role -> t.text()
    } shouldBe Seq(McpSchema.Role.USER -> "Review f(x)", McpSchema.Role.ASSISTANT -> "Sure")
    code(Try(get(Map.empty))) shouldBe Some(MCPErrorCodes.INVALID_PARAMS)
  }

  /** The JSON-RPC code of the error a call failed with. */
  private def code(call: Try[Any]): Option[Int] =
    call.failed.toOption
      .flatMap(e => Option(McpError.findRootCause(e)).orElse(Some(e)))
      .collect { case e: McpError => e.getJsonRpcError.code() }

  "MCPServer" should "serve the official MCP Java SDK client over Streamable HTTP" in {
    Using.resource(streamable())(conversation)
  }

  it should "serve the official MCP Java SDK client over the legacy HTTP+SSE transport" in {
    Using.resource(legacySse())(conversation)
  }

  "MCPHttpHandler" should "serve the official MCP Java SDK client from another HTTP server's route" in {
    val port = application.getAddress.getPort
    Using.resource(streamable(s"http://127.0.0.1:$port", "/api/mcp"))(conversation)
    // the client ends its session as it closes, without waiting for the answer
    val deadline = scala.concurrent.duration.Deadline.now + scala.concurrent.duration.DurationInt(10).seconds
    while (handler.sessionCount > 0 && deadline.hasTimeLeft()) Thread.sleep(10)
    handler.sessionCount shouldBe 0
  }
}
