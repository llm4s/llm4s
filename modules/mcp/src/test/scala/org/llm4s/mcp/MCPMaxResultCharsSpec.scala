package org.llm4s.mcp

import org.llm4s.error.SimpleError
import org.llm4s.toolapi.ToolCallRequest
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/**
 * [[MCPServerConfig.maxResultChars]]: how much of one result a server's tools, or `read_resource`, give a model. The
 * server is a scripted transport under the real client and registry.
 */
class MCPMaxResultCharsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private class Server extends MCPTransportImpl {
    override val name: String = "scripted"
    val called                = new AtomicReference[Result[ujson.Value]](Right(ujson.Obj()))
    val resource              = new AtomicReference("")
    val failedRead            = new AtomicReference[Option[String]](None)
    val uris                  = new AtomicReference(Seq("doc://a"))
    val outputSchema          = new AtomicReference[Option[ujson.Value]](None)

    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
      val answer: Result[ujson.Value] = request.method match {
        case "initialize" =>
          Right(
            ujson.Obj(
              "protocolVersion" -> "2025-06-18",
              "capabilities"    -> ujson.Obj("tools" -> ujson.Obj(), "resources" -> ujson.Obj()),
              "serverInfo"      -> ujson.Obj("name" -> "s", "version" -> "1")
            )
          )
        case "tools/list" =>
          val tool = ujson.Obj(
            "name"        -> "find",
            "description" -> "find",
            "inputSchema" -> ujson.Obj("type" -> "object", "properties" -> ujson.Obj())
          )
          outputSchema.get.foreach(tool("outputSchema") = _)
          Right(ujson.Obj("tools" -> ujson.Arr(tool)))
        case "tools/call"               => called.get
        case "resources/list"           => Right(ujson.Obj("resources" -> ujson.Arr.from(uris.get.map(listed))))
        case "resources/templates/list" => Right(ujson.Obj("resourceTemplates" -> ujson.Arr()))
        case "resources/read" if failedRead.get.isDefined => Left(SimpleError(failedRead.get.get))
        case "resources/read" =>
          val uri = request.params.get("uri").str
          Right(ujson.Obj("contents" -> ujson.Arr(ujson.Obj("uri" -> uri, "text" -> resource.get))))
        case other => Left(SimpleError(s"unexpected $other"))
      }
      answer.map(r => JsonRpcResponse(id = request.id, result = Some(r)))
    }
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = Right(())
    override def close(): Unit                                                     = ()

    def answers(text: String): Unit = called.set(Right(ujson.Obj("content" -> ujson.Arr(block(text)))))
  }

  private def listed(uri: String) = ujson.Obj("uri" -> uri, "name" -> uri)
  private def block(text: String) = ujson.Obj("type" -> "text", "text" -> text)

  private val docs = MCPServerConfig.stdio("docs", Seq("noop")).withToolPrefix("docs_").withResourceTool

  private def registry(server: Server, config: MCPServerConfig) =
    new MCPToolRegistry(Seq(config), Nil, 1.minute, initializeOnStartup = false) {
      override private[mcp] def clientWith(config: MCPServerConfig, pins: MCPClientImpl.ToolPins): MCPClient = {
        val client = new MCPClientImpl(config, pins)
        client.transport = Some(server)
        client
      }
    }

  private def call(server: Server, limit: Int) =
    registry(server, docs.withMaxResultChars(limit)).execute(ToolCallRequest("docs_find", ujson.Obj()))

  private def read(server: Server, config: MCPServerConfig, uri: String = "doc://a") =
    registry(server, config).execute(ToolCallRequest("docs_read_resource", ujson.Obj("uri" -> uri)))

  private def note(limit: Int, whole: Int) = s"[cut at $limit characters: the whole result has $whole]\n"

  "A tool's text" should "be given whole up to the limit, and over it be cut there with its whole length" in {
    val server = new Server
    server.answers("x" * 100)
    call(server, 100).value shouldBe ujson.Str("x" * 100)
    server.answers("x" * 101)
    call(server, 100).value shouldBe ujson.Str(note(100, 101) + "x" * 100)
  }

  it should "count every block of the result together" in {
    val server = new Server
    server.called.set(Right(ujson.Obj("content" -> ujson.Arr(block("a" * 60), block("b" * 60)))))
    call(server, 100).value shouldBe ujson.Str(note(100, 122) + "a" * 60 + "\n\n" + "b" * 38)
  }

  it should "never be cut inside a character" in {
    val server = new Server
    server.answers("x" * 99 + "\uD83D\uDE00" + "y")
    call(server, 100).value shouldBe ujson.Str(note(100, 102) + "x" * 99)
  }

  it should "leave only the note under a limit below 1" in {
    val server = new Server
    server.answers("xyz")
    for (limit <- Seq(0, -5)) withClue(limit)(call(server, limit).value shouldBe ujson.Str(note(0, 3)))
  }

  "A structured result" should "stay the value it is up to the limit, and over it be its JSON as text, cut" in {
    val server = new Server
    val value  = ujson.Obj("rows" -> ujson.Arr.from((1 to 50).map(ujson.Num(_))))
    server.called.set(Right(ujson.Obj("content" -> ujson.Arr(), "structuredContent" -> value)))
    val json = value.render()
    call(server, json.length).value shouldBe value
    call(server, json.length - 1).value shouldBe ujson.Str(note(json.length - 1, json.length) + json.dropRight(1))
  }

  it should "be checked against the tool's outputSchema whole, before it is cut" in {
    val server = new Server
    val rows   = ujson.Obj("type" -> "object", "required" -> ujson.Arr("rows"))
    server.outputSchema.set(Some(rows))
    val value = ujson.Obj("rows" -> "r" * 500)
    server.called.set(Right(ujson.Obj("content" -> ujson.Arr(), "structuredContent" -> value)))
    call(server, 100).value shouldBe ujson.Str(note(100, value.render().length) + value.render().take(100))
  }

  "An error" should "be cut too, whether the tool or the server gave it" in {
    val server = new Server
    server.called.set(Right(ujson.Obj("isError" -> true, "content" -> ujson.Arr(block("e" * 5000)))))
    val byTool = call(server, 100).left.value.toString
    byTool should include("e" * 50)
    byTool should include("[cut at 100 characters")
    (byTool should not).include("e" * 101)

    server.called.set(Left(SimpleError("f" * 5000)))
    val byServer = call(server, 100).left.value.toString
    byServer should include("[cut at 100 characters")
    (byServer should not).include("f" * 101)
  }

  "read_resource" should "cut what it reads the same way" in {
    val server = new Server
    server.resource.set("r" * 100)
    read(server, docs.withMaxResultChars(100)).value shouldBe ujson.Str("r" * 100)
    server.resource.set("r" * 5000)
    read(server, docs.withMaxResultChars(100)).value shouldBe ujson.Str(note(100, 5000) + "r" * 100)
  }

  it should "cut the error of a read that failed, and a refusal that names what the server lists" in {
    val server = new Server
    server.failedRead.set(Some("g" * 5000))
    val failed = read(server, docs.withMaxResultChars(100)).left.value.toString
    failed should include("[cut at 100 characters")
    (failed should not).include("g" * 101)

    server.uris.set((1 to 20).map(i => s"doc://$i/" + "u" * 1900))
    val refused = read(server, docs.withMaxResultChars(100), "doc://unknown").left.value.toString
    refused should include("[cut at 100 characters")
    refused should include("doc://unknown")
    refused.length should be < 400
  }

  it should "be bounded when nothing is set" in {
    val server = new Server
    server.resource.set("r" * 5000000)
    val limit = MCPServerConfig.DefaultMaxResultChars
    read(server, docs).value.str.length shouldBe limit + note(limit, 5000000).length
  }

  "What the application reads itself" should "not be cut" in {
    val server = new Server
    server.resource.set("r" * 5000)
    val r = registry(server, docs.withMaxResultChars(100))
    r.readResource("docs", "doc://a").value.collect { case t: MCPResourceContents.Text => t.text.length } shouldBe Seq(
      5000
    )
  }
}
