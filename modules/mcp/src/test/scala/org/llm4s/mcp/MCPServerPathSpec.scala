package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers
import org.llm4s.toolapi.{ SafeParameterExtractor, Schema, ToolBuilder }
import org.slf4j.LoggerFactory

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ HttpURLConnection, InetAddress, ServerSocket, URI }
import scala.util.Using

/**
 * Covers which paths `MCPServer` serves (#4460): the base itself, `{base}/sse` and `{base}/messages`, and nothing else
 * under the base; a `MCPServerOptions.path` without a leading `/` is refused before anything is bound, and a trailing
 * `/` is dropped.
 */
class MCPServerPathSpec extends AnyFunSpec with Matchers with BeforeAndAfterAll {

  private var server: MCPServer = _
  private var port: Int         = _

  override def beforeAll(): Unit = {
    silenceLogs()
    server = new MCPServer(MCPServerOptions(0, "/mcp", "PathServer", "1.0"), Seq(buildPingTool()))
    server.start().fold(e => throw e, _ => ())
    port = server.boundPort
  }

  override def afterAll(): Unit =
    if (server != null) server.stop()

  // ── The three endpoints, and nothing else under the base ──────────────────

  describe("the paths a base path serves") {
    it("should answer 404 for a POST under the base that is not an endpoint") {
      val c = mkConn("/mcp/other", "POST")
      c.setDoOutput(true)
      c.setRequestProperty("Content-Type", "application/json")
      c.getOutputStream.write(rpc("o-1", "tools/list").getBytes("UTF-8"))
      c.getResponseCode shouldBe 404
    }

    it("should answer 404 for a GET of an SSE path nested under the base") {
      mkConn("/mcp/x/y/sse", "GET").getResponseCode shouldBe 404
    }

    it("should still serve the base itself, with or without a trailing slash") {
      initialize("/mcp") shouldBe 200
      initialize("/mcp/") shouldBe 200
    }

    it("should still serve the SSE endpoint") {
      val c = mkConn("/mcp/sse", "GET")
      c.setRequestProperty("Accept", "text/event-stream")
      c.getResponseCode shouldBe 200
      c.getHeaderField("Content-Type") should include("text/event-stream")
    }

    it("should still serve the messages endpoint") {
      val c = mkConn("/mcp/messages", "POST")
      c.setDoOutput(true)
      c.setRequestProperty("Content-Type", "application/json")
      c.getOutputStream.write("{}".getBytes("UTF-8"))
      c.getResponseCode shouldBe 400
      readBody(c) should include("sessionId")
    }
  }

  // ── A path without a leading slash ───────────────────────────────────────

  describe("a path without a leading slash") {
    it("should be refused, naming the path, and leave the port free") {
      val fixedPort = freePort()
      val refused   = new MCPServer(MCPServerOptions(fixedPort, "mcp", "NoSlash", "1.0"), Seq(buildPingTool()))

      val result = refused.start()
      result.isLeft shouldBe true
      result.left.toOption.map(_.getClass) shouldBe Some(classOf[IllegalArgumentException])
      result.left.toOption.map(_.getMessage).getOrElse("") should include("'mcp'")
      refused.boundPort shouldBe -1

      // The port the refused server never bound: a server with the corrected path starts on it.
      val corrected = new MCPServer(MCPServerOptions(fixedPort, "/mcp", "Corrected", "1.0"), Seq(buildPingTool()))
      try corrected.start().map(_ => corrected.boundPort) shouldBe Right(fixedPort)
      finally corrected.stop()
    }
  }

  // ── The normalised base the SSE endpoint names ───────────────────────────

  describe("the endpoint event's path") {
    it("should be /messages for a server at the root") {
      withServer("/") { s =>
        val event = readFirstSSEEvent(s.boundPort, "/sse")
        event should include("event: endpoint")
        endpointOf(event) should startWith("/messages?sessionId=")
      }
    }

    it("should drop a trailing slash from the base") {
      withServer("/mcp/") { s =>
        val event = readFirstSSEEvent(s.boundPort, "/mcp/sse")
        endpointOf(event) should startWith("/mcp/messages?sessionId=")
      }
    }
  }

  // ── Helpers ──────────────────────────────────────────────────────────────

  private def withServer(path: String)(body: MCPServer => Unit): Unit = {
    val s = new MCPServer(MCPServerOptions(0, path, s"PathServer$path", "1.0"), Seq(buildPingTool()))
    s.start().fold(e => throw e, _ => ())
    try body(s)
    finally s.stop()
  }

  private def freePort(): Int =
    Using.resource(new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")))(_.getLocalPort)

  private def mkConn(path: String, method: String): HttpURLConnection = {
    val c = URI.create(s"http://127.0.0.1:$port$path").toURL.openConnection().asInstanceOf[HttpURLConnection]
    c.setRequestMethod(method)
    c.setConnectTimeout(3000)
    c.setReadTimeout(3000)
    c
  }

  /** The status a Streamable HTTP `initialize` POST to `path` is answered with. */
  private def initialize(path: String): Int = {
    val c = URI.create(s"http://127.0.0.1:$port$path").toURL.openConnection().asInstanceOf[HttpURLConnection]
    c.setRequestMethod("POST")
    c.setDoOutput(true)
    c.setRequestProperty("Content-Type", "application/json")
    c.setConnectTimeout(3000)
    c.setReadTimeout(3000)
    c.getOutputStream.write(
      rpc(
        "i-1",
        "initialize",
        Some(
          ujson.Obj(
            "protocolVersion" -> "2025-06-18",
            "capabilities"    -> ujson.Obj(),
            "clientInfo"      -> ujson.Obj("name" -> "test", "version" -> "1.0")
          )
        )
      ).getBytes("UTF-8")
    )
    val code = c.getResponseCode
    c.disconnect()
    code
  }

  private def readBody(c: HttpURLConnection): String = {
    val s = if (c.getResponseCode < 400) c.getInputStream else c.getErrorStream
    if (s == null) "" else scala.io.Source.fromInputStream(s).mkString
  }

  private def rpc(id: String, method: String, params: Option[ujson.Value] = None): String = {
    val o = ujson.Obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method)
    params.foreach(p => o("params") = p)
    ujson.write(o)
  }

  private def readFirstSSEEvent(serverPort: Int, path: String): String = {
    val c =
      URI.create(s"http://127.0.0.1:$serverPort$path").toURL.openConnection().asInstanceOf[HttpURLConnection]
    c.setRequestMethod("GET")
    c.setConnectTimeout(3000)
    c.setReadTimeout(3000)
    c.setRequestProperty("Accept", "text/event-stream")
    try {
      val reader = new BufferedReader(new InputStreamReader(c.getInputStream, "UTF-8"))
      val sb     = new StringBuilder
      var line   = reader.readLine()
      while (line != null && line.nonEmpty) {
        if (sb.nonEmpty) sb.append("\n")
        sb.append(line)
        line = reader.readLine()
      }
      sb.toString()
    } finally c.disconnect()
  }

  private def endpointOf(event: String): String =
    event.linesIterator.find(_.startsWith("data: ")).map(_.stripPrefix("data: ").trim).getOrElse("")

  private def buildPingTool() = {
    val schema = Schema
      .`object`[Map[String, Any]]("Params")
      .withProperty(Schema.property("message", Schema.string("Msg")))
    ToolBuilder[String]("ping", "Echoes", schema)
      .withHandler((p: SafeParameterExtractor) => p.getString("message").map(m => s"Echo: $m"))
      .build()
      .fold(e => throw new RuntimeException(e.formatted), identity)
  }

  private def silenceLogs(): Unit = {
    val logger = LoggerFactory.getLogger("org.llm4s.mcp.MCPServer").asInstanceOf[LBLogger]
    logger.setLevel(Level.OFF)
  }
}
