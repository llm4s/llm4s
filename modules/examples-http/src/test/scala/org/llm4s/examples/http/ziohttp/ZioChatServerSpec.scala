package org.llm4s.examples.http.ziohttp

import org.llm4s.error.CancelledError
import org.llm4s.examples.http.ServerSettings
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{ Duration, Scope, ZIO }

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ Socket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.locks.LockSupport
import scala.concurrent.duration.*

import ZioRuntime.unsafeRun

/** The app as a user runs it: a ZIO HTTP server on an ephemeral port, called over real sockets. */
class ZioChatServerSpec extends AnyFlatSpec with Matchers {

  /** A server over `client` on an ephemeral port, for as long as the scope is open; its port. */
  private def serving(client: LLMClient, heartbeat: FiniteDuration = 15.seconds): ZIO[Scope, Throwable, Int] =
    ZioChatServer.agent(client).mapError(e => new IllegalStateException(e.message)).flatMap { agent =>
      ZioChatServer.start(agent, "127.0.0.1", 0, Duration.fromScala(heartbeat))
    }

  /**
   * POSTs `{"message": message}` to `path` with the JDK's HTTP client, and reads the whole response body: an
   * independent client, so the test checks the wire format rather than ZIO HTTP agreeing with itself.
   */
  private def post(port: Int, path: String, body: String): ZIO[Any, Throwable, (Int, String)] =
    ZIO.attemptBlockingInterrupt {
      val http = HttpClient.newHttpClient()
      val request = HttpRequest
        .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
        .timeout(java.time.Duration.ofSeconds(30))
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build()
      val response = http.send(request, HttpResponse.BodyHandlers.ofString())
      response.statusCode() -> response.body()
    }

  /** [[post]] with a chat request body. */
  private def chat(port: Int, path: String, message: String): ZIO[Any, Throwable, (Int, String)] =
    post(port, path, ujson.Obj("message" -> message).render())

  "The ZIO HTTP app" should "answer POST /chat with the final answer as JSON" in {
    val (status, body) = unsafeRun(serving(ServerSettings.fakeClient).flatMap(chat(_, "/chat", "hello")))
    status shouldBe 200
    val json = ujson.read(body)
    json("answer").str shouldBe "You said: hello"
    json("status").str shouldBe "Completed"
  }

  it should "stream POST /chat/stream as server-sent events that add up to the answer, then end with done" in {
    val (status, body) = unsafeRun(serving(ServerSettings.fakeClient).flatMap(chat(_, "/chat/stream", "hello")))
    status shouldBe 200
    val received = body
      .split("\n\n")
      .toVector
      .map { block =>
        val lines = block.linesIterator.toVector
        lines.find(_.startsWith("event: ")).map(_.stripPrefix("event: ")).getOrElse("") ->
          ujson.read(lines.find(_.startsWith("data: ")).map(_.stripPrefix("data: ")).getOrElse("null"))
      }
    received.last._1 shouldBe "done"
    received.last._2("answer").str shouldBe "You said: hello"
    val deltas = received.init
    deltas.map(_._1).toSet shouldBe Set("delta")
    deltas.size should be > 1
    deltas.map(_._2("text").str).mkString shouldBe "You said: hello"
  }

  it should "cancel the run, interrupting the provider call, when the client disconnects mid-stream" in {
    val provider = new ParksAfterFirstChunk
    val sawDelta = unsafeRun(serving(provider, heartbeat = 50.millis).flatMap { port =>
      ZIO.attemptBlocking {
        val socket = new Socket("127.0.0.1", port)
        socket.setSoTimeout(30000)
        val body = """{"message": "hello"}"""
        val request =
          s"POST /chat/stream HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" +
            s"Content-Length: ${body.length}\r\n\r\n$body"
        socket.getOutputStream.write(request.getBytes(StandardCharsets.UTF_8))
        socket.getOutputStream.flush()
        val in    = new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
        val lines = Iterator.continually(in.readLine()).takeWhile(_ != null)
        // The first piece of the answer has arrived, and the provider call is parked waiting for the next.
        val seen = lines.exists(_.contains("\"text\":\"partial\""))
        socket.close()
        seen
      } <* ZIO.attemptBlocking(provider.interrupted.await(30, TimeUnit.SECONDS))
    })
    sawDelta shouldBe true
    withClue("the provider call was never interrupted: ")(provider.interrupted.getCount shouldBe 0L)
  }

  it should "serve an AG-UI agent run on POST /agent/run, started first and finished last" in {
    val body = ujson
      .Obj(
        "threadId" -> "thread-1",
        "runId"    -> "run-1",
        "messages" -> ujson.Arr(ujson.Obj("id" -> "m1", "role" -> "user", "content" -> "hello")),
        "tools"    -> ujson.Arr(),
        "context"  -> ujson.Arr()
      )
      .render()
    val (status, response) = unsafeRun(serving(ServerSettings.fakeClient).flatMap(post(_, "/agent/run", body)))
    status shouldBe 200
    val types = response
      .split("\n\n")
      .toVector
      .flatMap(block =>
        block.linesIterator
          .collectFirst { case line if line.startsWith("data: ") => ujson.read(line.stripPrefix("data: ")) }
      )
      .flatMap(_.objOpt)
      .flatMap(_.get("type"))
      .flatMap(_.strOpt)
    types.headOption shouldBe Some("RUN_STARTED")
    types.lastOption shouldBe Some("RUN_FINISHED")
    response should include("You said: hello")
  }

  it should "accept a 200 KB message, which the server's own limit would refuse without request streaming" in {
    val message        = "a" * 200000
    val (status, body) = unsafeRun(serving(ServerSettings.fakeClient).flatMap(chat(_, "/chat", message)))
    status shouldBe 200
    ujson.read(body)("answer").str shouldBe s"You said: $message"
  }

  it should "answer 413 with the PayloadTooLarge JSON for a message over the module's one-megabyte limit" in {
    val message        = "a" * 1100000
    val (status, body) = unsafeRun(serving(ServerSettings.fakeClient).flatMap(chat(_, "/chat", message)))
    status shouldBe 413
    ujson.read(body)("error")("type").str shouldBe "PayloadTooLarge"
  }

  it should "take or close the rest of a body it refused by Content-Length, rather than leave the connection stuck" in {
    val (status, stillWriting) = unsafeRun(serving(ServerSettings.fakeClient).flatMap { port =>
      ZIO.attemptBlocking {
        val socket = new Socket("127.0.0.1", port)
        socket.setSoTimeout(20000)
        val out = socket.getOutputStream
        out.write(
          ("POST /chat HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" +
            "Content-Length: 5000000\r\n\r\n").getBytes(StandardCharsets.UTF_8)
        )
        out.flush()
        // The declared body is far over the limit, and the 413 is answered while it is still arriving. The server
        // must take the rest of it or close the connection: a client still writing ten seconds later is a leaked
        // socket, and a service that answers 413 this way would run out of them.
        val writer = new Thread(() =>
          try {
            val chunk = Array.fill[Byte](64 * 1024)('a'.toByte)
            var sent  = 0
            while (sent < 5000000) {
              out.write(chunk)
              out.flush()
              sent += chunk.length
            }
          } catch { case _: java.io.IOException => () }
        )
        writer.setDaemon(true)
        writer.start()
        val status =
          new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8)).readLine()
        writer.join(10000)
        val stillWriting = writer.isAlive
        socket.close()
        status -> stillWriting
      }
    })
    status should startWith("HTTP/1.1 413")
    withClue("the client was still writing the refused body ten seconds after the 413: ")(
      stillWriting shouldBe false
    )
  }

  /** Streams one chunk, then parks until its thread is interrupted - which only cancelling the run does. */
  final private class ParksAfterFirstChunk extends LLMClient {
    val interrupted = new CountDownLatch(1)

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Left(CancelledError("complete is not used: the app's agent streams"))

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = {
      onChunk(StreamedChunk(id = "c1", contentDelta = Some("partial")))
      val deadline = System.nanoTime() + 60.seconds.toNanos
      while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline)
        LockSupport.parkNanos(10.millis.toNanos)
      if (Thread.currentThread().isInterrupted) interrupted.countDown()
      Left(CancelledError("stream"))
    }

    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 256
  }
}
