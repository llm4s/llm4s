package org.llm4s.mcp

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.agent.Agent
import org.llm4s.it.Tier
import org.llm4s.it.tags.McpReference
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.{ InetSocketAddress, Socket, URI }
import scala.concurrent.duration._
import scala.util.{ Try, Using }
import java.time.Instant

/**
 * The MCP client against a server llm4s did not write: the official MCP reference server
 * ("everything", `@modelcontextprotocol/server-everything`, built on the TypeScript MCP SDK),
 * reached over Streamable HTTP at `MCP_SERVER_URL`.
 *
 * Every other MCP suite talks to llm4s's own [[MCPServer]] or to a scripted stub, so a
 * misreading of the protocol shared by both ends of llm4s would pass them all. This one checks
 * the handshake, tool discovery with the server's own JSON schemas, invocation, the server's
 * error results, notifications, and an [[Agent]] calling a discovered tool, against a
 * third-party implementation.
 *
 * It is the only `@McpReference` suite (`sbt testMcpReference`). The CI `mcp-reference-integration`
 * job, which runs on pushes to main and on manual dispatch rather than on every PR because starting
 * the server needs Docker Hub and npm, runs the server in a container. The server (2026.8.31) and its
 * whole dependency tree are pinned by `modules/it/mcp-reference-server/package-lock.json` and
 * installed with install scripts disabled; the image is pinned by digest in the workflow. From
 * the repository root:
 * {{{
 * docker run -d -p 3001:3001 -v "$PWD/modules/it/mcp-reference-server:/src:ro" \
 *   node:22-alpine@sha256:<digest from .github/workflows/ci.yml> sh /src/run.sh
 * export MCP_SERVER_URL=http://localhost:3001/mcp
 * sbt "it/testOnly org.llm4s.mcp.MCPReferenceServerSpec"
 * }}}
 * (`MCP_SERVER_SRC=modules/it/mcp-reference-server sh modules/it/mcp-reference-server/run.sh`
 * works without Docker.) Without `MCP_SERVER_URL`, or with nothing listening there, each test is
 * cancelled - or fails, under `LLM4S_IT_STRICT=true`.
 */
@McpReference
class MCPReferenceServerSpec extends AnyFlatSpec with Matchers {

  private val serverUrl: Option[String] = sys.env.get("MCP_SERVER_URL").map(_.trim).filter(_.nonEmpty)

  /** The server's URL, once something is listening on its port; cancels (or, strict, fails) otherwise. */
  private def requireServer(): String = {
    Tier.require(serverUrl.isDefined, "MCP_SERVER_URL is not set")
    val url = serverUrl.getOrElse("")
    Tier.require(listening(url), s"No MCP server is listening at MCP_SERVER_URL ($url)")
    url
  }

  private def listening(url: String): Boolean =
    Try {
      val uri  = URI.create(url)
      val port = if (uri.getPort > 0) uri.getPort else if (uri.getScheme == "https") 443 else 80
      Using.resource(new Socket()) { socket =>
        socket.connect(new InetSocketAddress(uri.getHost, port), 2000)
        true
      }
    }.getOrElse(false)

  private def withClient[A](f: MCPClientImpl => A): A = {
    val url    = requireServer()
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("reference", url, 30.seconds))
    Using.resource(new AutoCloseable { def close(): Unit = client.close() }) { _ =>
      client.initialize() shouldBe Right(())
      f(client)
    }
  }

  private def toolNamed(client: MCPClient, name: String): ToolFunction[_] =
    client
      .getTools()
      .fold(e => fail(s"getTools failed: ${e.formatted}"), identity)
      .find(_.name == name)
      .getOrElse(fail(s"the reference server did not advertise '$name'"))

  private def parameters(tool: ToolFunction[_]): ujson.Value =
    tool.toolDefinition(strict = false)("function")("parameters")

  private def failureText(result: Either[ToolCallError, ujson.Value]): String =
    result.fold(_.message, v => fail(s"expected a failed call, got $v"))

  "MCPClientImpl against the MCP reference server" should "complete the handshake over Streamable HTTP, without falling back to SSE" in
    withClient(client => client.transport.exists(_.isInstanceOf[StreamableHTTPTransportImpl]) shouldBe true)

  it should "discover echo and get-sum with the input schemas the server declares" in withClient { client =>
    val echo = parameters(toolNamed(client, "echo"))
    echo("properties")("message")("type").str shouldBe "string"
    echo("required").arr.map(_.str).toSet shouldBe Set("message")
    toolNamed(client, "echo").description shouldBe "Echoes back the input string"

    val sum = parameters(toolNamed(client, "get-sum"))
    sum("properties")("a")("type").str shouldBe "number"
    sum("properties")("b")("type").str shouldBe "number"
    sum("required").arr.map(_.str).toSet shouldBe Set("a", "b")
  }

  it should "invoke echo and return the server's text" in withClient { client =>
    toolNamed(client, "echo").execute(ujson.Obj("message" -> "hello")) shouldBe Right(ujson.Str("Echo: hello"))
  }

  it should "invoke get-sum and return the server-computed sum" in withClient { client =>
    toolNamed(client, "get-sum").execute(ujson.Obj("a" -> 2, "b" -> 3)) shouldBe
      Right(ujson.Str("The sum of 2 and 3 is 5."))
  }

  it should "return a tool's structuredContent as the JSON value it is" in withClient { client =>
    val result = toolNamed(client, "get-structured-content").execute(ujson.Obj("location" -> "Chicago"))
    val obj    = result.fold(e => fail(s"get-structured-content failed: ${e.message}"), identity)
    obj.objOpt.isDefined shouldBe true
    obj.obj.keySet should not be empty
  }

  it should "surface the server's validation error as a failed call when a required argument is missing" in
    withClient { client =>
      val message = failureText(toolNamed(client, "echo").execute(ujson.Obj()))
      message should include("Tool call failed")
      message should include("Invalid arguments for tool echo")
    }

  it should "surface the server's error when asked to call a tool it does not have" in withClient { client =>
    val transport = client.transport.getOrElse(fail("no transport after initialize"))
    val response = transport.sendRequest(
      JsonRpcRequest(
        jsonrpc = "2.0",
        id = "unknown-tool",
        method = "tools/call",
        params = Some(ujson.Obj("name" -> "no-such-tool", "arguments" -> ujson.Obj()))
      )
    )
    // The MCP SDK reports an unknown tool either as a JSON-RPC error or as an isError result.
    val reported = response match {
      case Left(error) => error.message
      case Right(r) =>
        r.error.map(_.message).getOrElse {
          r.result.flatMap(_.objOpt).flatMap(_.get("isError")).flatMap(_.boolOpt) shouldBe Some(true)
          r.result.map(_.render()).getOrElse("")
        }
    }
    reported should include("no-such-tool")
  }

  it should "have its notifications accepted, not refused as Not Acceptable" in withClient { client =>
    // The SDK answers 406 to a POST whose Accept header does not list both JSON and an event stream;
    // the initialized notification sent during initialize() would be refused silently (logged, ignored).
    val transport = client.transport.getOrElse(fail("no transport after initialize"))
    transport.sendNotification(JsonRpcNotification("2.0", "notifications/initialized")) shouldBe Right(())
  }

  it should "end a call to a long-running tool at the configured timeout, though the reply is an SSE stream" in {
    // The SDK answers tools/call with an SSE stream whose headers come at once; the HTTP request timeout
    // stops there, so the client must bound the stream itself (#1785). The operation would take 20 s.
    val url    = requireServer()
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("reference-timeout", url, 2.seconds))
    Using.resource(new AutoCloseable { def close(): Unit = client.close() }) { _ =>
      client.initialize() shouldBe Right(())
      val longRunning = toolNamed(client, "trigger-long-running-operation")
      val echo        = toolNamed(client, "echo")

      val start   = System.nanoTime()
      val result  = longRunning.execute(ujson.Obj("duration" -> 20, "steps" -> 2))
      val elapsed = (System.nanoTime() - start).nanos

      failureText(result) should include("timed out")
      elapsed should be >= 2.seconds
      elapsed should be < 6.seconds // ~2 s; the slack is for a slow runner, far below the tool's 20 s
      echo.execute(ujson.Obj("message" -> "still usable")) shouldBe Right(ujson.Str("Echo: still usable"))
    }
  }

  // ---- resources and prompts (#3082); the expected values are the server's own source, version 2026.8.31

  it should "list the server's resources and read one as the text it is" in withClient { client =>
    val resources = client.listResources().fold(e => fail(e.formatted), identity)
    resources.map(_.uri).filter(_.startsWith("demo://resource/static/document/")) should not be empty
    val first = resources.find(_.uri.startsWith("demo://resource/static/document/")).get
    client.readResource(first.uri).fold(e => fail(e.formatted), identity) match {
      case Seq(MCPResourceContents.Text(uri, _, text)) =>
        uri shouldBe first.uri
        text should not be empty
      case other => fail(s"expected one text, got $other")
    }
  }

  it should "list its templates, and read a text and a binary resource of them" in withClient { client =>
    client.listResourceTemplates().map(_.map(_.uriTemplate).toSet) shouldBe
      Right(Set("demo://resource/dynamic/text/{resourceId}", "demo://resource/dynamic/blob/{resourceId}"))

    client.readResource("demo://resource/dynamic/text/7") match {
      case Right(Seq(MCPResourceContents.Text(uri, mimeType, text))) =>
        (uri, mimeType) shouldBe ("demo://resource/dynamic/text/7" -> Some("text/plain"))
        text should startWith("Resource 7: This is a plaintext resource")
      case other => fail(s"expected one text, got $other")
    }
    client.readResource("demo://resource/dynamic/blob/7") match {
      case Right(Seq(MCPResourceContents.Blob(uri, _, bytes))) =>
        uri shouldBe "demo://resource/dynamic/blob/7"
        new String(bytes.toArray, "UTF-8") should startWith("Resource 7: This is a base64 blob")
      case other => fail(s"expected one blob, got $other")
    }
  }

  it should "return the server's error for a resource it does not have" in withClient { client =>
    client.readResource("demo://nowhere").fold(_.message, r => fail(s"expected an error, got $r")) should
      include("JSON-RPC Error -32602")
  }

  it should "list the server's prompts with their arguments, and fill one in" in withClient { client =>
    val prompts = client.listPrompts().fold(e => fail(e.formatted), identity)
    prompts.find(_.name == "args-prompt").map(_.arguments.map(a => a.name -> a.required)) shouldBe
      Some(Seq("city" -> true, "state" -> false))

    client.getPrompt("args-prompt", Map("city" -> "Delhi")).map(_.messages.map(m => m.role -> m.content)) shouldBe
      Right(Seq(MessageRole.User -> "What's weather in Delhi?"))
  }

  it should "give a prompt's embedded resource as its text, and refuse a missing argument" in withClient { client =>
    val filled = client.getPrompt("resource-prompt", Map("resourceType" -> "Text", "resourceId" -> "3"))
    val texts  = filled.fold(e => fail(e.formatted), _.messages.map(_.content))
    texts should have size 2
    texts(1) should startWith("[resource demo://resource/dynamic/text/3 text/plain]\nResource 3: ")

    client.getPrompt("args-prompt", Map.empty).fold(_.message, r => fail(s"expected an error, got $r")) should
      include("JSON-RPC Error -32602")
  }

  "MCPToolRegistry against the MCP reference server" should "execute a discovered tool and refuse an unknown one" in {
    val url = requireServer()
    Using.resource(
      new MCPToolRegistry(Seq(MCPServerConfig.streamableHTTP("reference-registry", url, 30.seconds)), Seq.empty)
    ) { registry =>
      (registry.getAllTools.map(_.name) should contain).allOf("echo", "get-sum")
      registry.execute(ToolCallRequest("echo", ujson.Obj("message" -> "via registry"))) shouldBe
        Right(ujson.Str("Echo: via registry"))
      registry.execute(ToolCallRequest("no-such-tool", ujson.Obj())) match {
        case Left(ToolCallError.UnknownFunction(name, available)) =>
          name shouldBe "no-such-tool"
          available should contain("echo")
        case other => fail(s"expected UnknownFunction, got $other")
      }
    }
  }

  it should "let the model read what the server's tool linked to, and nothing the server never gave (#4224)" in {
    val url    = requireServer()
    val config = MCPServerConfig.streamableHTTP("reference-links", url, 30.seconds)
    Using.resource(new MCPToolRegistry(Seq(config.withToolPrefix("ref_").withResourceTool), Seq.empty)) { registry =>
      def read(uri: String) = registry.execute(ToolCallRequest("ref_read_resource", ujson.Obj("uri" -> uri)))
      val links = registry
        .execute(ToolCallRequest("ref_get-resource-links", ujson.Obj("count" -> 2)))
        .fold(e => fail(e.message), _.str)
      val linked = """\[resource link .*? (demo://\S+)""".r.findAllMatchIn(links).map(_.group(1)).toSeq
      linked should have size 2
      linked.foreach(uri => withClue(uri)(read(uri).isRight shouldBe true))
      failureText(read("file:///etc/passwd")) should include("is not a resource that MCP server reference-links listed")
    }
  }

  /** Requests `toolName(args)` on the first call, then answers with plain text. */
  private class OneToolCallLLM(toolName: String, args: ujson.Value) extends LLMClient {
    private var calls = 0

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls += 1
      val toolCalls = if (calls == 1) Seq(ToolCall(ToolCallId("call-1"), toolName, args)) else Seq.empty
      val message =
        if (toolCalls.nonEmpty) AssistantMessage(text = None, toolCalls = toolCalls)
        else AssistantMessage("done")
      Right(
        Completion(
          id = s"scripted-$calls",
          created = Instant.EPOCH,
          model = ModelName("scripted-model"),
          message = message,
          usage = None
        )
      )
    }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024
  }

  private def runAgent(toolName: String, args: ujson.Value): Seq[ToolMessage] = {
    val url = requireServer()
    Using.resource(
      new MCPToolRegistry(Seq(MCPServerConfig.streamableHTTP("reference-agent", url, 30.seconds)), Seq.empty)
    ) { registry =>
      val state = (for {
        agent <- Agent.builder("mcp-reference", new OneToolCallLLM(toolName, args)).withTools(registry).build()
        done  <- agent.run("use the MCP tool")
      } yield done).fold(e => fail(s"agent run failed: ${e.formatted}"), identity)
      state.messages.collect { case m: ToolMessage => m }
    }
  }

  "An Agent with tools from the MCP reference server" should "feed the server's result back into the conversation" in {
    val toolMessages = runAgent("echo", ujson.Obj("message" -> "hello from the agent"))
    toolMessages should have size 1
    toolMessages.head.toolCallId shouldBe ToolCallId("call-1")
    toolMessages.head.content should include("Echo: hello from the agent")
  }

  it should "refuse arguments that break the schema the server declared, without a result" in {
    // The agent validates a call against the tool's schema - here the server's own JSON schema,
    // as discovered - so the missing `b` is reported back to the model rather than summed.
    val toolMessages = runAgent("get-sum", ujson.Obj("a" -> 2))
    toolMessages should have size 1
    toolMessages.head.toolCallId shouldBe ToolCallId("call-1")
    (toolMessages.head.content should not).include("The sum of")
    toolMessages.head.content should include("$.b: required property missing")
  }
}
