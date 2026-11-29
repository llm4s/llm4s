package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ Socket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import scala.concurrent.duration._

/**
 * When a client's session ends - its HTTP+SSE stream closes, or it DELETEs its Streamable HTTP session - the tool
 * calls still running on it are cancelled, as a `notifications/cancelled` for each would (#3330). A dropped request
 * connection is not a cancellation, as the MCP specification says, so a sessionless call runs on.
 */
class MCPServerDisconnectSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  // `wait` blocks until its key is released, and records whether it was interrupted instead
  final private class Gate {
    val entered     = new CountDownLatch(1)
    val release     = new CountDownLatch(1)
    val interrupted = new CountDownLatch(1)
  }
  private val gates             = new ConcurrentHashMap[String, Gate]()
  private def gate(key: String) = gates.computeIfAbsent(key, _ => new Gate)

  private val waitTool = ToolBuilder[String](
    "wait",
    "Waits for its key",
    Schema.`object`[Map[String, Any]]("Wait").withRequiredField("key", Schema.string("key"))
  ).withHandler { params =>
    params.getString("key").map { key =>
      val g = gate(key)
      g.entered.countDown()
      CancelledError.catchInterrupt(g.release.await(30, TimeUnit.SECONDS)).left.foreach(_ => g.interrupted.countDown())
      "released"
    }
  }.build()
    .fold(e => fail(e.formatted), identity)

  // a server whose HTTP+SSE keepalive, by which a closed stream is noticed, is short
  private val server = new MCPServer(MCPServerOptions(0, "/mcp", "Disconnect", "1.0"), Seq(waitTool)) {
    override private[mcp] def sseKeepAlive: FiniteDuration = 100.millis
  }
  private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

  override def beforeAll(): Unit = server.start().fold(e => throw e, _ => ())
  override def afterAll(): Unit = {
    gates.values().forEach(_.release.countDown())
    server.stop()
  }

  private def call(id: Int, key: String): ujson.Value =
    ujson.Obj(
      "jsonrpc" -> "2.0",
      "id"      -> id,
      "method"  -> "tools/call",
      "params"  -> ujson.Obj("name" -> "wait", "arguments" -> ujson.Obj("key" -> key))
    )

  private def send(builder: HttpRequest.Builder): HttpResponse[String] =
    http.send(builder.timeout(java.time.Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())

  private def post(path: String, body: ujson.Value, headers: (String, String)*): HttpResponse[String] = {
    val builder = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:${server.boundPort}$path"))
      .header("Content-Type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .POST(HttpRequest.BodyPublishers.ofString(body.render()))
    headers.foreach { case (k, v) => builder.header(k, v) }
    send(builder)
  }

  /** Opens a raw HTTP+SSE stream; the socket and the messages path its `endpoint` event names. */
  private def openStream(): (Socket, String) = {
    val socket = new Socket("127.0.0.1", server.boundPort)
    socket.setSoTimeout(10_000)
    socket.getOutputStream.write(
      s"GET /mcp/sse HTTP/1.1\r\nHost: 127.0.0.1:${server.boundPort}\r\nAccept: text/event-stream\r\n\r\n"
        .getBytes(StandardCharsets.US_ASCII)
    )
    socket.getOutputStream.flush()
    val lines = new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
    val path = Iterator.continually(lines.readLine()).takeWhile(_ != null).collectFirst {
      case line if line.startsWith("data: ") => line.stripPrefix("data: ").trim
    }
    socket -> path.getOrElse(fail("no endpoint event"))
  }

  "MCPServer" should "cancel a call still running on an HTTP+SSE stream once the stream closes" in {
    val (socket, path) = openStream()
    post(path, call(1, "sse-drop")).statusCode() shouldBe 202
    gate("sse-drop").entered.await(10, TimeUnit.SECONDS) shouldBe true
    socket.close()
    gate("sse-drop").interrupted.await(10, TimeUnit.SECONDS) shouldBe true
    val deadline = Deadline.now + 10.seconds
    while (server.registeredCalls > 0 && deadline.hasTimeLeft()) Thread.sleep(10)
    server.registeredCalls shouldBe 0
  }

  private def initialize(): String = {
    val reply = post(
      "/mcp",
      ujson.Obj(
        "jsonrpc" -> "2.0",
        "id"      -> 0,
        "method"  -> "initialize",
        "params"  -> ujson.Obj("protocolVersion" -> "2025-06-18", "capabilities" -> ujson.Obj())
      )
    )
    reply.statusCode() shouldBe 200
    reply.headers().firstValue("mcp-session-id").orElseThrow()
  }

  it should "cancel a call still running on a Streamable HTTP session the client terminates, and send no reply" in {
    val session                                       = initialize()
    @volatile var reply: Option[HttpResponse[String]] = None
    val caller = Thread.ofVirtual().start { () =>
      reply =
        Some(post("/mcp", call(2, "deleted"), "mcp-session-id" -> session, "MCP-Protocol-Version" -> "2025-06-18"))
    }
    gate("deleted").entered.await(10, TimeUnit.SECONDS) shouldBe true
    send(
      HttpRequest
        .newBuilder(URI.create(s"http://127.0.0.1:${server.boundPort}/mcp"))
        .header("mcp-session-id", session)
        .DELETE()
    ).statusCode() shouldBe 200
    gate("deleted").interrupted.await(10, TimeUnit.SECONDS) shouldBe true
    caller.join(10_000)
    reply.map(_.statusCode()) shouldBe Some(202)
    reply.map(_.body()) shouldBe Some("")
  }

  it should "not cancel a sessionless call whose request connection drops: disconnection is not cancellation" in {
    val socket = new Socket("127.0.0.1", server.boundPort)
    val body   = call(3, "sessionless").render().getBytes(StandardCharsets.UTF_8)
    socket.getOutputStream.write(
      (s"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:${server.boundPort}\r\nContent-Type: application/json\r\n" +
        s"Accept: application/json, text/event-stream\r\nMCP-Protocol-Version: 2025-06-18\r\n" +
        s"Content-Length: ${body.length}\r\n\r\n").getBytes(StandardCharsets.US_ASCII) ++ body
    )
    socket.getOutputStream.flush()
    gate("sessionless").entered.await(10, TimeUnit.SECONDS) shouldBe true
    socket.close()
    gate("sessionless").interrupted.await(500, TimeUnit.MILLISECONDS) shouldBe false
    gate("sessionless").release.countDown()
  }
}
