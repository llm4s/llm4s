package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.llm4s.toolapi._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ BufferedReader, ByteArrayInputStream, InputStreamReader }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ CompletableFuture, CountDownLatch, Semaphore, TimeUnit }
import scala.concurrent.duration.*

/**
 * [[MCPStdioServer]] (#3403) over in-process pipes: newline-delimited JSON-RPC in, nothing but replies out,
 * `notifications/cancelled` interrupting a running call, and the end of the input ending the session and cancelling
 * the calls still running.
 */
class MCPStdioServerSpec extends AnyFlatSpec with Matchers {

  private val entered     = new Semaphore(0)
  private val interrupted = new Semaphore(0)

  private val noArgs = Schema.`object`[Map[String, Any]]("No parameters")

  private val tools: Seq[ToolFunction[_]] = ThrowingTools.all ++ Seq(
    ToolBuilder[String]("hello", "Says hello", noArgs)
      .withHandler(_ => Right("hello"))
      .build()
      .fold(e => fail(e.formatted), identity),
    ToolBuilder[String]("stall", "Blocks until interrupted", noArgs)
      .withHandler { _ =>
        entered.release()
        CancelledError.catchInterrupt(new CountDownLatch(1).await(60, TimeUnit.SECONDS)) match {
          case Left(_)  => interrupted.release(); Left(ToolHandlerError.failed("interrupted"))
          case Right(_) => Right("released")
        }
      }
      .build()
      .fold(e => fail(e.formatted), identity)
  )

  /** A server on pipes: write lines to it, read its replies, close its input; `done` when `serve` returns. */
  private class Session(drain: FiniteDuration = 5.seconds) {
    // nio pipes, not java.io's Piped streams, which fail a read once the thread that last wrote has ended
    private val inbound    = java.nio.channels.Pipe.open()
    private val outbound   = java.nio.channels.Pipe.open()
    private val toServer   = java.nio.channels.Channels.newOutputStream(inbound.sink())
    private val serverIn   = java.nio.channels.Channels.newInputStream(inbound.source())
    private val serverOut  = java.nio.channels.Channels.newOutputStream(outbound.sink())
    private val fromServer = java.nio.channels.Channels.newInputStream(outbound.source())
    private val replies    = new BufferedReader(new InputStreamReader(fromServer, StandardCharsets.UTF_8))
    val done               = new CountDownLatch(1)

    private val serving = Thread.ofVirtual().start { () =>
      MCPStdioServer("stdio-spec", "1.0.0", tools, drain = drain).serve(serverIn, serverOut)
      serverOut.close()
      done.countDown()
    }

    def send(line: String): Unit = { toServer.write((line + "\n").getBytes(StandardCharsets.UTF_8)); toServer.flush() }

    /** The next reply; fails when there is none in 20 seconds. */
    def reply(): ujson.Value =
      ujson.read(CompletableFuture.supplyAsync(() => replies.readLine()).get(20, TimeUnit.SECONDS))
    def closeInput(): Unit          = toServer.close()
    def remaining(): Option[String] = Option(replies.readLine())
    def join(): Unit                = serving.join(30000)
  }

  private def request(id: Int, method: String, params: ujson.Value = ujson.Obj()) =
    ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))

  "MCPStdioServer" should "answer initialize, tools/list and tools/call, one JSON-RPC message per line" in {
    val s = new Session()
    s.send(request(1, "initialize", ujson.Obj("protocolVersion" -> "2025-03-26", "capabilities" -> ujson.Obj())))
    val init = s.reply()
    init("id") shouldBe ujson.Num(1)
    init("result")("protocolVersion") shouldBe ujson.Str("2025-03-26")
    init("result")("serverInfo")("name") shouldBe ujson.Str("stdio-spec")

    s.send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
    s.send(request(2, "tools/list"))
    s.reply()("result")("tools").arr.map(_("name").str) should contain theSameElementsAs tools.map(_.name)

    s.send(request(3, "tools/call", ujson.Obj("name" -> "hello", "arguments" -> ujson.Obj())))
    val call = s.reply()
    call("id") shouldBe ujson.Num(3)
    call("result")("content")(0)("text") shouldBe ujson.Str("hello")

    s.send(request(4, "ping"))
    s.reply()("result") shouldBe ujson.Obj()

    s.closeInput()
    s.done.await(30, TimeUnit.SECONDS) shouldBe true
    s.remaining() shouldBe None
  }

  it should "answer a line that is not JSON with a parse error, and an unknown method with method-not-found" in {
    val s = new Session()
    s.send("not json")
    s.reply()("error")("code") shouldBe ujson.Num(MCPErrorCodes.PARSE_ERROR)
    s.send(request(5, "resources/list"))
    s.reply()("error")("code") shouldBe ujson.Num(MCPErrorCodes.METHOD_NOT_FOUND)
    // answered in order, before the ping: a method the server does not have runs on no thread of its own
    for (method <- Seq("resources/read", "prompts/get")) {
      s.send(request(6, method))
      s.send(request(7, "ping"))
      s.reply()("error")("message") shouldBe ujson.Str(s"Method not found: $method")
      s.reply()("id") shouldBe ujson.Num(7)
    }
    s.closeInput()
    s.join()
  }

  ThrowingTools.failing.foreach { tool =>
    it should s"answer a call of a tool that ${tool.description}, rather than leave the client waiting" in {
      val s = new Session()
      s.send(request(9, "tools/call", ujson.Obj("name" -> tool.name, "arguments" -> ujson.Obj())))
      val reply = s.reply()
      reply("id") shouldBe ujson.Num(9)
      // a JSON-RPC error, or a tool result flagged isError: either way the call is answered as failed
      val failed = reply.obj.contains("error") || reply("result")("isError") == ujson.True
      failed shouldBe true
      s.closeInput()
      s.join()
    }
  }

  it should "send the result of a tool that leaves its thread interrupted" in {
    val s = new Session()
    s.send(request(11, "tools/call", ujson.Obj("name" -> "interrupting", "arguments" -> ujson.Obj())))
    s.reply()("result")("content")(0)("text") shouldBe ujson.Str("done")
    s.closeInput()
    s.join()
  }

  it should "interrupt a running call on notifications/cancelled, and send no reply for it" in {
    val s = new Session()
    s.send(request(6, "tools/call", ujson.Obj("name" -> "stall", "arguments" -> ujson.Obj())))
    entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
    s.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":6,"reason":"gave up"}}""")
    interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
    // the next reply is ping's: the cancelled call has none
    s.send(request(7, "ping"))
    s.reply()("id") shouldBe ujson.Num(7)
    s.closeInput()
    s.join()
  }

  it should "cancel the calls still running when its input ends, and return" in {
    val s = new Session()
    s.send(request(8, "tools/call", ujson.Obj("name" -> "stall", "arguments" -> ujson.Obj())))
    entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
    s.closeInput()
    interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
    s.done.await(30, TimeUnit.SECONDS) shouldBe true
    s.remaining() shouldBe None
  }

  "MCPServer.LineReader" should "read lines, drop a trailing CR, and skip a line over the limit to its end" in {
    val in     = new ByteArrayInputStream("one\r\n0123456789abc\ntwo".getBytes(StandardCharsets.UTF_8))
    val reader = new MCPServer.LineReader(in, 10)
    reader.next() shouldBe MCPServer.Line.Text("one")
    reader.next() shouldBe MCPServer.Line.TooLong
    reader.next() shouldBe MCPServer.Line.Text("two")
    reader.next() shouldBe MCPServer.Line.End
  }
}
