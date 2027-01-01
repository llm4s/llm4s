package org.llm4s.mcp

import ch.qos.logback.classic.{ Logger => LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.error.SimpleError
import org.llm4s.llmconnect.model.{ AssistantMessage, ContentPart, UserMessage }
import org.llm4s.media.MediaType
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.collection.immutable.ArraySeq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The client's resources and prompts (#3082): `resources/list`, `resources/templates/list`, `resources/read`,
 * `prompts/list` and `prompts/get`, against a scripted transport. The expected values come from the MCP
 * specification, revision 2025-06-18 (server/resources and server/prompts), not from the code.
 */
class MCPResourcesAndPromptsSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** Answers `initialize` with `capabilities`, then each request with `reply`; keeps every request sent. */
  private class Scripted(capabilities: ujson.Obj, reply: JsonRpcRequest => Result[JsonRpcResponse])
      extends MCPTransportImpl {
    override val name: String = "scripted"
    val sent                  = new ConcurrentLinkedQueue[JsonRpcRequest]()
    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
      sent.add(request): Unit
      if (request.method == "initialize")
        answer(request, ujson.Obj("protocolVersion" -> "2025-06-18", "capabilities" -> capabilities))
      else reply(request)
    }
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = Right(())
    override def close(): Unit                                                     = ()
    def methods: Vector[String]                                                    = sent.asScala.toVector.map(_.method)
    def params(method: String): Vector[ujson.Value] =
      sent.asScala.toVector.filter(_.method == method).flatMap(_.params)
  }

  private def answer(request: JsonRpcRequest, result: ujson.Value): Result[JsonRpcResponse] =
    Right(JsonRpcResponse(id = request.id, result = Some(result)))

  /** A JSON-RPC error reply, as every transport reports one: a `Left` with the code, the message and the data. */
  private def refuse(code: Int, message: String, data: ujson.Value): Result[JsonRpcResponse] =
    Left(SimpleError(JsonRpcReplies.errorMessage(JsonRpcError(code, message, Some(data)))))

  private def clientOver(transport: MCPTransportImpl): MCPClientImpl = {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("scripted", "http://127.0.0.1:1/mcp", 5.seconds))
    client.transport = Some(transport)
    client
  }

  private val both = ujson.Obj("resources" -> ujson.Obj(), "prompts" -> ujson.Obj())

  private def b64(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)

  // ---- resources

  "listResources" should "read every page of resources/list, with each resource's fields" in {
    val transport = new Scripted(
      both,
      request =>
        request.params.flatMap(_.objOpt).flatMap(_.get("cursor")).map(_.str) match {
          case None =>
            answer(
              request,
              ujson.Obj(
                "resources" -> ujson.Arr(
                  ujson.Obj(
                    "uri"         -> "file:///project/README.md",
                    "name"        -> "README.md",
                    "title"       -> "Project readme",
                    "description" -> "What the project is",
                    "mimeType"    -> "text/markdown",
                    "size"        -> 1024
                  )
                ),
                "nextCursor" -> "page-2"
              )
            )
          case Some("page-2") =>
            answer(request, ujson.Obj("resources" -> ujson.Arr(ujson.Obj("uri" -> "db://rows/1", "name" -> "row 1"))))
          case Some(other) => fail(s"unexpected cursor $other")
        }
    )
    val resources = clientOver(transport).listResources().value

    resources shouldBe Seq(
      MCPResource("file:///project/README.md", "README.md")
        .withTitle("Project readme")
        .withDescription("What the project is")
        .withMimeType("text/markdown")
        .withSize(1024L),
      MCPResource("db://rows/1", "row 1")
    )
    transport.methods.filter(_ == "resources/list") should have size 2
  }

  it should "skip an entry without a uri or a name, and keep the rest" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "resources" -> ujson.Arr(
            ujson.Obj("name" -> "no uri"),
            ujson.Obj("uri"  -> "db://no-name"),
            ujson.Obj("uri"  -> "db://ok", "name" -> "ok")
          )
        )
      )
    )

    clientOver(transport).listResources().value.map(_.uri) shouldBe Seq("db://ok")
  }

  it should "be an error, not an empty list, when no entry can be read, as a listing of tools is" in {
    val unreadable = new Scripted(both, answer(_, ujson.Obj("resources" -> ujson.Arr(ujson.Obj("name" -> "no uri")))))
    clientOver(unreadable).listResources().left.value.message should include("resources/list")

    val nothing = new Scripted(both, answer(_, ujson.Obj("resources" -> ujson.Arr())))
    clientOver(nothing).listResources().value shouldBe Seq.empty
  }

  it should "stop at a cursor the server repeats, keeping what it listed" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj("resources" -> ujson.Arr(ujson.Obj("uri" -> "db://a", "name" -> "a")), "nextCursor" -> "same")
      )
    )

    clientOver(transport).listResources().value.map(_.uri) shouldBe Seq("db://a", "db://a")
    transport.methods.filter(_ == "resources/list") should have size 2
  }

  it should "refuse, without asking, a server that declared no resources capability" in {
    val transport = new Scripted(ujson.Obj("tools" -> ujson.Obj()), r => fail(s"no request expected: ${r.method}"))
    val client    = clientOver(transport)

    val error = client.listResources().left.value
    error.message should include("resources")
    client.readResource("db://a").left.value.message should include("resources")
    client.listResourceTemplates().left.value.message should include("resources")
    transport.methods shouldBe Vector("initialize")
  }

  "listResourceTemplates" should "read resources/templates/list's resourceTemplates" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "resourceTemplates" -> ujson.Arr(
            ujson.Obj(
              "uriTemplate" -> "file:///{path}",
              "name"        -> "Project files",
              "title"       -> "Files",
              "description" -> "Any file in the project",
              "mimeType"    -> "application/octet-stream"
            )
          )
        )
      )
    )

    clientOver(transport).listResourceTemplates().value shouldBe Seq(
      MCPResourceTemplate("file:///{path}", "Project files")
        .withTitle("Files")
        .withDescription("Any file in the project")
        .withMimeType("application/octet-stream")
    )
    transport.methods should contain("resources/templates/list")
  }

  "readResource" should "send the uri and read text and base64 blob contents" in {
    val png = Array[Byte](-119, 80, 78, 71)
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "contents" -> ujson.Arr(
            ujson.Obj("uri" -> "file:///a.md", "mimeType"  -> "text/markdown", "text" -> "# A"),
            ujson.Obj("uri" -> "file:///a.png", "mimeType" -> "image/png", "blob"     -> b64(png))
          )
        )
      )
    )

    clientOver(transport).readResource("file:///a.md").value shouldBe Seq(
      MCPResourceContents.Text("file:///a.md", "# A").withMimeType("text/markdown"),
      MCPResourceContents.Blob("file:///a.png", ArraySeq.unsafeWrapArray(png)).withMimeType("image/png")
    )
    transport.params("resources/read") shouldBe Vector(ujson.Obj("uri" -> "file:///a.md"))
  }

  it should "report the server's resource-not-found error, with its code and the uri" in {
    val transport = new Scripted(
      both,
      _ => refuse(-32002, "Resource not found", ujson.Obj("uri" -> "file:///gone"))
    )
    val message = clientOver(transport).readResource("file:///gone").left.value.message

    message should include("-32002")
    message should include("file:///gone")
  }

  it should "refuse a blob that is not base64" in {
    val transport = new Scripted(
      both,
      answer(_, ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> "file:///x", "blob" -> "not base64!"))))
    )

    clientOver(transport).readResource("file:///x").left.value.message should include("file:///x")
  }

  it should "read a blob in the URL-safe alphabet, or broken into lines, as some servers send it" in {
    val bytes   = Array.tabulate[Byte](120)(i => (i * 7 - 5).toByte)
    val urlSafe = Base64.getUrlEncoder.encodeToString(bytes)
    (urlSafe should include).regex("[-_]")
    Seq(urlSafe, Base64.getMimeEncoder.encodeToString(bytes)).foreach { blob =>
      val transport = new Scripted(
        both,
        answer(_, ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> "file:///x", "blob" -> blob))))
      )
      clientOver(transport).readResource("file:///x").value shouldBe
        Seq(MCPResourceContents.Blob("file:///x", ArraySeq.unsafeWrapArray(bytes)))
    }
  }

  it should "refuse a reply with an entry that has neither text nor blob, rather than leave it out" in {
    val entries   = ujson.Arr(ujson.Obj("uri" -> "file:///x", "text" -> "ok"), ujson.Obj("uri" -> "file:///y"))
    val transport = new Scripted(both, answer(_, ujson.Obj("contents" -> entries)))

    clientOver(transport).readResource("file:///x").left.value.message should include("file:///y has neither")
  }

  it should "leave out a size that is not a whole number of bytes it can say exactly" in {
    val sizes     = Seq[ujson.Value](ujson.Num(1e300), ujson.Num(-1), ujson.Num(1.5), ujson.Str("12"), ujson.Num(12))
    val listed    = ujson.Arr.from(sizes.map(n => ujson.Obj("uri" -> "db://a", "name" -> "a", "size" -> n)))
    val transport = new Scripted(both, answer(_, ujson.Obj("resources" -> listed)))

    clientOver(transport).listResources().value.map(_.size) shouldBe Seq(None, None, None, None, Some(12L))
  }

  it should "keep server text in an error short, and secrets out of it" in {
    val secret = "sk-live-0123456789abcdef0123456789abcdef"
    val long   = s"api_key=$secret " + "x" * 200000
    val read   = new Scripted(both, answer(_, ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> long)))))
    val odd    = ujson.Obj("role" -> long, "content" -> ujson.Obj("type" -> "text", "text" -> "hi"))
    val prompt = new Scripted(both, answer(_, ujson.Obj("messages" -> ujson.Arr(odd))))

    Seq(
      clientOver(read).readResource("file:///x").left.value.message,
      clientOver(prompt).getPrompt("p", Map.empty).left.value.message
    ).foreach { message =>
      message.length should be < 5000
      (message should not).include(secret)
    }
  }

  it should "count a null capability as none declared" in {
    val transport =
      new Scripted(ujson.Obj("resources" -> ujson.Null), r => fail(s"no request expected: ${r.method}"))

    clientOver(transport).listResources().left.value.message should include("does not offer resources")
  }

  /** Loses its session at the first request after the handshake; declares `after` when it comes back. */
  private class Restarted(after: ujson.Obj, reply: JsonRpcRequest => Result[JsonRpcResponse]) extends MCPTransportImpl {
    private val handshakes                                                         = new AtomicInteger()
    private val lost                                                               = new AtomicBoolean()
    val asked                                                                      = new ConcurrentLinkedQueue[String]()
    override val name: String                                                      = "restarted"
    override def close(): Unit                                                     = ()
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = Right(())
    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
      asked.add(request.method): Unit
      if (request.method == "initialize") {
        val capabilities = if (handshakes.incrementAndGet() == 1) both else after
        answer(request, ujson.Obj("protocolVersion" -> "2025-06-18", "capabilities" -> capabilities))
      } else if (lost.compareAndSet(false, true)) Left(MCPSessionLost.Restarted)
      else reply(request)
    }
  }

  "A call that loses its session" should "not be sent again to a server that came back without the capability" in {
    val calls = Seq[(String, String, MCPClient => Result[Any])](
      ("resources", "resources/list", _.listResources()),
      ("resources", "resources/read", _.readResource("file:///x")),
      ("prompts", "prompts/get", _.getPrompt("p", Map.empty))
    )
    calls.foreach { case (capability, method, call) =>
      withClue(method) {
        val transport = new Restarted(ujson.Obj("tools" -> ujson.Obj()), r => fail(s"sent again: ${r.method}"))
        call(clientOver(transport)).left.value.message should include(s"does not offer $capability")
        transport.asked.asScala.toVector shouldBe Vector("initialize", method, "initialize")
      }
    }
  }

  it should "be sent once more to a server that still has it" in {
    val contents  = ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> "file:///x", "text" -> "back")))
    val transport = new Restarted(both, answer(_, contents))

    clientOver(transport).readResource("file:///x").value.map(_.uri) shouldBe Seq("file:///x")
    transport.asked.asScala.toVector shouldBe Vector("initialize", "resources/read", "initialize", "resources/read")
  }

  "An error" should "keep a uri or a prompt name it was asked for short, and secrets out of it" in {
    val secret = "sk-live-0123456789abcdef0123456789abcdef"
    val long   = s"https://host/f?api_key=$secret&pad=" + "x" * 200000
    val empty  = new Scripted(both, answer(_, ujson.Obj()))
    val none   = new Scripted(both, r => Right(JsonRpcResponse(id = r.id)))

    Seq(empty, none).foreach { transport =>
      val client = clientOver(transport)
      Seq(client.readResource(long).left.value.message, client.getPrompt(long, Map.empty).left.value.message).foreach {
        message =>
          message.length should be < 5000
          (message should not).include(secret)
      }
    }
  }

  "A listing with many entries that cannot be read" should "write one line in the log, not one each" in {
    val logger   = LoggerFactory.getLogger(classOf[MCPClientImpl]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try {
      val entries   = ujson.Obj("uri" -> "db://ok", "name" -> "ok") +: Seq.fill(1000)(ujson.Num(0))
      val transport = new Scripted(both, answer(_, ujson.Obj("resources" -> ujson.Arr.from(entries))))
      clientOver(transport).listResources().value should have size 1

      val skipped = appender.list.asScala.map(_.getFormattedMessage).filter(_.contains("resources/list"))
      skipped should have size 1
      skipped.head should include("1000")
    } finally logger.detachAppender(appender): Unit
  }

  // ---- prompts

  "listPrompts" should "read prompts/list with each prompt's arguments, required false unless stated" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "prompts" -> ujson.Arr(
            ujson.Obj(
              "name"        -> "code_review",
              "title"       -> "Request Code Review",
              "description" -> "Asks the LLM to analyze code quality",
              "arguments" -> ujson.Arr(
                ujson.Obj("name" -> "code", "description" -> "The code to review", "required" -> true),
                ujson.Obj("name" -> "style", "title"      -> "Style guide")
              )
            ),
            ujson.Obj("name" -> "plain")
          )
        )
      )
    )

    clientOver(transport).listPrompts().value shouldBe Seq(
      MCPPrompt("code_review")
        .withTitle("Request Code Review")
        .withDescription("Asks the LLM to analyze code quality")
        .withArguments(
          Seq(
            MCPPromptArgument("code").withDescription("The code to review").withRequired(true),
            MCPPromptArgument("style").withTitle("Style guide")
          )
        ),
      MCPPrompt("plain")
    )
  }

  "getPrompt" should "send the name and arguments, and give user and assistant text as messages" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "description" -> "Code review prompt",
          "messages" -> ujson.Arr(
            ujson.Obj("role" -> "user", "content"      -> ujson.Obj("type" -> "text", "text" -> "Review this: x = 1")),
            ujson.Obj("role" -> "assistant", "content" -> ujson.Obj("type" -> "text", "text" -> "It assigns 1."))
          )
        )
      )
    )
    val result = clientOver(transport).getPrompt("code_review", Map("code" -> "x = 1")).value

    result.description shouldBe Some("Code review prompt")
    result.messages.map(_.getClass) shouldBe Seq(classOf[UserMessage], classOf[AssistantMessage])
    result.messages.map(_.content) shouldBe Seq("Review this: x = 1", "It assigns 1.")
    transport.params("prompts/get") shouldBe Vector(
      ujson.Obj("name" -> "code_review", "arguments" -> ujson.Obj("code" -> "x = 1"))
    )
  }

  it should "keep a user message's image and audio as content parts" in {
    val png = Array[Byte](-119, 80, 78, 71)
    val wav = Array[Byte](82, 73, 70, 70)
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "messages" -> ujson.Arr(
            ujson.Obj(
              "role"    -> "user",
              "content" -> ujson.Obj("type" -> "image", "data" -> b64(png), "mimeType" -> "image/png")
            ),
            ujson.Obj(
              "role"    -> "user",
              "content" -> ujson.Obj("type" -> "audio", "data" -> b64(wav), "mimeType" -> "audio/wav")
            )
          )
        )
      )
    )
    val messages = clientOver(transport).getPrompt("media", Map.empty).value.messages

    val parts = messages.collect { case u: UserMessage => u.parts }.flatten
    parts should have size 2
    parts(0) shouldBe a[ContentPart.Image]
    parts(0).asInstanceOf[ContentPart.Image].mediaType shouldBe MediaType.Png
    parts(1) shouldBe a[ContentPart.Audio]
  }

  it should "describe as text an image core cannot carry, and an assistant's image" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "messages" -> ujson.Arr(
            ujson.Obj(
              "role"    -> "user",
              "content" -> ujson.Obj("type" -> "image", "data" -> "AAAA", "mimeType" -> "image/x-unknown")
            ),
            ujson.Obj(
              "role"    -> "assistant",
              "content" -> ujson.Obj("type" -> "image", "data" -> "AAAA", "mimeType" -> "image/png")
            )
          )
        )
      )
    )
    val messages = clientOver(transport).getPrompt("media", Map.empty).value.messages

    messages.map(_.content) shouldBe Seq(
      "[image image/x-unknown (4 base64 characters)]",
      "[image image/png (4 base64 characters)]"
    )
  }

  it should "give an embedded resource as its text, introduced by its uri, as tool results do" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "messages" -> ujson.Arr(
            ujson.Obj(
              "role" -> "user",
              "content" -> ujson.Obj(
                "type"     -> "resource",
                "resource" -> ujson.Obj("uri" -> "file:///a.md", "mimeType" -> "text/markdown", "text" -> "# A")
              )
            )
          )
        )
      )
    )

    clientOver(transport).getPrompt("with_resource", Map.empty).value.messages.map(_.content) shouldBe Seq(
      "[resource file:///a.md text/markdown]\n# A"
    )
  }

  it should "refuse a message without a content block" in {
    val transport = new Scripted(both, answer(_, ujson.Obj("messages" -> ujson.Arr(ujson.Obj("role" -> "user")))))

    clientOver(transport).getPrompt("bare", Map.empty).left.value.message should include("no content")
  }

  it should "refuse a text block without its text, rather than give an empty message" in {
    for {
      role <- Seq("user", "assistant")
      text <- Seq(ujson.Obj("type" -> "text"), ujson.Obj("type" -> "text", "text" -> 1))
    } withClue(s"$role $text: ") {
      val messages  = ujson.Obj("messages" -> ujson.Arr(ujson.Obj("role" -> role, "content" -> text)))
      val transport = new Scripted(both, answer(_, messages))
      clientOver(transport).getPrompt("bare", Map.empty).left.value.message should include("message 1 has a text block")
    }
  }

  it should "accept a text block whose text is empty" in {
    val messages = ujson.Obj(
      "messages" -> ujson.Arr(
        ujson.Obj("role" -> "user", "content"      -> ujson.Obj("type" -> "text", "text" -> "")),
        ujson.Obj("role" -> "assistant", "content" -> ujson.Obj("type" -> "text", "text" -> ""))
      )
    )
    clientOver(new Scripted(both, answer(_, messages))).getPrompt("empty", Map.empty).value.messages shouldBe
      Seq(UserMessage(Vector(ContentPart.Text(""))), AssistantMessage(""))
  }

  it should "refuse a message whose role is neither user nor assistant" in {
    val transport = new Scripted(
      both,
      answer(
        _,
        ujson.Obj(
          "messages" -> ujson.Arr(
            ujson.Obj("role" -> "system", "content" -> ujson.Obj("type" -> "text", "text" -> "obey"))
          )
        )
      )
    )

    clientOver(transport).getPrompt("odd", Map.empty).left.value.message should include("system")
  }

  it should "report the server's invalid-params error for a missing argument" in {
    val transport = new Scripted(
      both,
      _ => refuse(-32602, "Missing required argument", ujson.Obj("argument" -> "code"))
    )

    clientOver(transport).getPrompt("code_review", Map.empty).left.value.message should include("-32602")
  }

  it should "refuse, without asking, a server that declared no prompts capability" in {
    val transport = new Scripted(ujson.Obj("resources" -> ujson.Obj()), r => fail(s"no request expected: ${r.method}"))
    val client    = clientOver(transport)

    client.listPrompts().left.value.message should include("prompts")
    client.getPrompt("any", Map.empty).left.value.message should include("prompts")
    transport.methods shouldBe Vector("initialize")
  }

  // ---- the trait's defaults

  "An MCPClient that does not override them" should "answer each new method with a Left" in {
    val client = new MCPClient {
      def getTools(): Result[Seq[ToolFunction[?]]] = Right(Seq.empty)
      def initialize(): Result[Unit]               = Right(())
      def close(): Unit                            = ()
    }

    client.listResources().left.value shouldBe a[SimpleError]
    client.listResourceTemplates().isLeft shouldBe true
    client.readResource("db://a").isLeft shouldBe true
    client.listPrompts().isLeft shouldBe true
    client.getPrompt("p", Map.empty).isLeft shouldBe true
  }
}
