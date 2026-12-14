package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.llm4s.toolapi._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ Socket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import scala.util.Try

/** `stop` called on an interrupted thread still stops the server, and leaves the interrupt for its caller. */
class MCPServerStopSpec extends AnyFlatSpec with Matchers {

  private def serverWithWaitTool(entered: CountDownLatch, release: CountDownLatch): MCPServer = {
    val waitTool = ToolBuilder[String]("wait", "Waits until released", Schema.`object`[Map[String, Any]]("Wait"))
      .withHandler { _ =>
        entered.countDown()
        CancelledError.catchInterrupt(release.await(30, TimeUnit.SECONDS)): Unit
        Right("released")
      }
      .build()
      .fold(e => fail(e.formatted), identity)
    val server = new MCPServer(MCPServerOptions(0, "/mcp", "Stop", "1.0"), Seq(waitTool))
    server.start().fold(e => throw e, _ => ())
    server
  }

  /** Calls the tool on a thread of its own: the call holds one of the server's threads until it is released. */
  private def callInBackground(port: Int): Thread = {
    val body = ujson.Obj(
      "jsonrpc" -> "2.0",
      "id"      -> 1,
      "method"  -> "tools/call",
      "params"  -> ujson.Obj("name" -> "wait", "arguments" -> ujson.Obj())
    )
    val request = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port/mcp"))
      .header("Content-Type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .timeout(java.time.Duration.ofSeconds(30))
      .POST(HttpRequest.BodyPublishers.ofString(body.render()))
      .build()
    val caller = new Thread(() =>
      Try(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())): Unit
    )
    caller.setDaemon(true)
    caller.start()
    caller
  }

  /** Runs `stop` with the interrupt flag set; whether it returned, and whether the flag was still set after. */
  private def stopInterrupted(server: MCPServer): (Either[InterruptedException, Unit], Boolean) = {
    Thread.currentThread().interrupt()
    val stopped = CancelledError.catchInterrupt(server.stop())
    (stopped, Thread.interrupted())
  }

  "MCPServer.stop" should "stop the server on an interrupted thread while a call is running, and keep the interrupt" in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val server  = serverWithWaitTool(entered, release)
    callInBackground(server.boundPort)
    val running = entered.await(10, TimeUnit.SECONDS)

    val (stopped, interrupted) = stopInterrupted(server)
    val port                   = server.boundPort
    release.countDown()
    server.stop()

    running shouldBe true
    stopped shouldBe Right(())
    interrupted shouldBe true
    port shouldBe -1
  }

  it should "stop the server on an interrupted thread while an HTTP+SSE stream is open, and keep the interrupt" in {
    val server = serverWithWaitTool(new CountDownLatch(1), new CountDownLatch(0))
    val socket = new Socket("127.0.0.1", server.boundPort)
    socket.setSoTimeout(10_000)
    socket.getOutputStream.write(
      s"GET /mcp/sse HTTP/1.1\r\nHost: 127.0.0.1:${server.boundPort}\r\nAccept: text/event-stream\r\n\r\n"
        .getBytes(StandardCharsets.US_ASCII)
    )
    socket.getOutputStream.flush()
    val lines  = new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
    val opened = Iterator.continually(lines.readLine()).takeWhile(_ != null).exists(_.startsWith("data: "))

    val (stopped, interrupted) = stopInterrupted(server)
    val port                   = server.boundPort
    Try(socket.close()): Unit
    server.stop()

    opened shouldBe true
    stopped shouldBe Right(())
    interrupted shouldBe true
    port shouldBe -1
  }
}
