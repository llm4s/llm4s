package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.io.{ BufferedReader, InputStreamReader }
import java.net.URI
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/**
 * #4139: the three places [[MCPServer]] reads an inbound message (Streamable HTTP POST, SSE POST, stdio) refuse one
 * nested more than 512 levels deep, and still accept one nested exactly 512 levels deep.
 */
class MCPServerJsonDepthSpec extends AnyFunSpec with Matchers with BeforeAndAfterAll {

  private var server: MCPServer = _
  private var port: Int         = _
  private val http              = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

  override def beforeAll(): Unit = {
    LoggerFactory.getLogger(classOf[MCPServer]).asInstanceOf[LBLogger].setLevel(Level.OFF)
    server = new MCPServer(MCPServerOptions(0, "/mcp", "DepthServer", "1.0"), Seq.empty)
    server.start().fold(e => throw e, _ => ())
    port = server.boundPort
  }

  override def afterAll(): Unit = if (server != null) server.stop()

  /**
   * A `ping` whose `params.x` is `arrays` nested arrays around `1`. The request object is level 1 and `params` level 2,
   * so the message nests `arrays + 2` levels deep.
   */
  private def ping(arrays: Int): String =
    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{\"x\":" + "[" * arrays + "1" + "]" * arrays + "}}"

  private val at512  = ping(510)
  private val at513  = ping(511)
  private val at5000 = ping(5000)

  private def post(url: String, body: String): HttpResponse[String] =
    http.send(
      HttpRequest
        .newBuilder(URI.create(if (url.startsWith("http")) url else s"http://127.0.0.1:$port$url"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )

  /** The JSON body of a reply, from a plain JSON body or a `data:` line of an SSE body. */
  private def jsonOf(text: String): ujson.Value =
    ujson.read(text.linesIterator.find(_.startsWith("data:")).map(_.stripPrefix("data:").trim).getOrElse(text))

  describe("Streamable HTTP POST /mcp") {
    it("refuses a body nested 513 levels deep with 400 and Invalid Request") {
      val reply = post("/mcp", at513)
      reply.statusCode() shouldBe 400
      val json = jsonOf(reply.body())
      json("error")("code").num shouldBe MCPErrorCodes.INVALID_REQUEST
      json("error")("message").str should include("512")
    }

    it("refuses a body nested 5000 levels deep without failing the server") {
      post("/mcp", at5000).statusCode() shouldBe 400
    }

    it("still accepts a body nested 512 levels deep") {
      val reply = post("/mcp", at512)
      withClue(reply.body())(reply.statusCode() shouldBe 200)
      jsonOf(reply.body())("result") shouldBe ujson.Obj()
    }
  }

  describe("SSE POST /mcp/messages") {
    it("refuses a body nested 513 levels deep with 400, and still accepts one nested 512 levels deep") {
      withSSESession { messageUrl =>
        post(messageUrl, at513).statusCode() shouldBe 400
        post(messageUrl, at5000).statusCode() shouldBe 400
        post(messageUrl, at512).statusCode() shouldBe 202
      }
    }
  }

  describe("stdio") {
    it("refuses a line nested 513 levels deep with Invalid Request, and still accepts one nested 512 levels deep") {
      val s = new StdioSession()
      try {
        s.send(at513)
        val refused = s.reply()
        refused("error")("code").num shouldBe MCPErrorCodes.INVALID_REQUEST
        refused("error")("message").str should include("512")

        s.send(at512)
        s.reply()("result") shouldBe ujson.Obj()

        // malformed input keeps its parse error
        s.send("not json")
        s.reply()("error")("code").num shouldBe MCPErrorCodes.PARSE_ERROR
      } finally s.close()
    }
  }

  /** A stdio server on in-process pipes. */
  private class StdioSession {
    private val inbound    = java.nio.channels.Pipe.open()
    private val outbound   = java.nio.channels.Pipe.open()
    private val toServer   = java.nio.channels.Channels.newOutputStream(inbound.sink())
    private val serverIn   = java.nio.channels.Channels.newInputStream(inbound.source())
    private val serverOut  = java.nio.channels.Channels.newOutputStream(outbound.sink())
    private val fromServer = java.nio.channels.Channels.newInputStream(outbound.source())
    private val replies    = new BufferedReader(new InputStreamReader(fromServer, StandardCharsets.UTF_8))
    private val serving = Thread.ofVirtual().start { () =>
      MCPStdioServer("stdio-depth", "1.0.0", Seq.empty, drain = 5.seconds).serve(serverIn, serverOut)
      serverOut.close()
    }

    def send(line: String): Unit = { toServer.write((line + "\n").getBytes(StandardCharsets.UTF_8)); toServer.flush() }
    def reply(): ujson.Value     = ujson.read(replies.readLine())
    def close(): Unit = {
      toServer.close()
      serving.join(30000)
    }
  }

  private def withSSESession(body: String => Unit): Unit = {
    val endpoint   = new CountDownLatch(1)
    val messageUrl = new AtomicReference[String]("")
    val executor   = Executors.newSingleThreadExecutor()
    val stream     = SseTestStream.open(port, "/mcp/sse")
    executor.submit(new Runnable {
      override def run(): Unit =
        try {
          val reader   = new BufferedReader(new InputStreamReader(stream.body, "UTF-8"))
          var line     = reader.readLine()
          var finished = false
          while (line != null && !finished) {
            if (line.startsWith("data: ")) {
              messageUrl.set(s"http://127.0.0.1:$port" + line.stripPrefix("data: ").trim)
              endpoint.countDown()
              finished = true
            }
            line = reader.readLine()
          }
        } catch { case _: Exception => () }
    })
    try {
      endpoint.await(5, TimeUnit.SECONDS) shouldBe true
      body(messageUrl.get())
    } finally {
      stream.close()
      executor.shutdown()
      executor.awaitTermination(2, TimeUnit.SECONDS)
    }
  }
}
