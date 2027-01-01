package org.llm4s.runner

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.net.http.{ HttpClient, WebSocket }
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ CompletableFuture, CompletionStage, ConcurrentLinkedQueue, LinkedBlockingQueue, TimeUnit }
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * #3413: the runner's WebSocket bounds each inbound message before it is buffered whole and parsed, on a real server,
 * and each connection's pending requests are bounded.
 */
class BoundedWebSocketSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val Bound = 4096L

  // what the endpoint's actor heard, and the texts it echoed
  private val events = new ConcurrentLinkedQueue[String]()

  private object Routes extends cask.MainRoutes {
    @cask.websocket("/ws")
    def ws(): cask.WebsocketResult =
      BoundedWebSocket(Bound) { channel =>
        cask.WsActor {
          case cask.Ws.Text(m)  => events.add(s"text:${m.length}"); channel.send(cask.Ws.Text(s"echo:${m.length}"))
          case cask.Ws.Error(_) => events.add("error"): Unit
          case cask.Ws.Ping(p)  => events.add(s"ping:${new String(p, UTF_8)}"): Unit
          case cask.Ws.ChannelClosed() => events.add("closed"): Unit
          case cask.Ws.Close(code, _)  => events.add(s"close:$code"): Unit
          case _                       => ()
        }
      }
    initialize()
  }

  private val port = {
    val s = new java.net.ServerSocket(0)
    val p = s.getLocalPort
    s.close()
    p
  }
  private val server =
    io.undertow.Undertow.builder.addHttpListener(port, "127.0.0.1").setHandler(Routes.defaultHandler).build

  override def beforeAll(): Unit = server.start()
  override def afterAll(): Unit  = server.stop()

  private val http = HttpClient.newHttpClient()

  /** A connection, the texts it receives, and whether the server closed it. */
  private def connect(): (WebSocket, LinkedBlockingQueue[String], CompletableFuture[Int]) = {
    val received = new LinkedBlockingQueue[String]()
    val closed   = new CompletableFuture[Int]()
    val listener = new WebSocket.Listener {
      override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
        received.put(data.toString)
        ws.request(1)
        null
      }
      override def onPong(ws: WebSocket, payload: ByteBuffer): CompletionStage[?] = {
        received.put(s"pong:${UTF_8.decode(payload)}")
        ws.request(1)
        null
      }
      override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] = {
        closed.complete(code)
        null
      }
      override def onError(ws: WebSocket, error: Throwable): Unit = closed.complete(-1): Unit
    }
    val ws =
      http.newWebSocketBuilder().buildAsync(URI.create(s"ws://127.0.0.1:$port/ws"), listener).get(10, TimeUnit.SECONDS)
    (ws, received, closed)
  }

  "The runner's WebSocket" should "deliver a message within its bound" in {
    val (ws, received, _) = connect()
    ws.sendText("x" * 1000, true).get(10, TimeUnit.SECONDS)
    Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some("echo:1000")
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS)
  }

  it should "refuse a message past its bound unread, closing the connection, and tell the actor (#3413)" in {
    events.clear()
    val (ws, received, closed) = connect()
    // in fragments each within the bound, as Undertow's own bound let through, and as one large frame
    Try {
      (1 to 4).foreach(_ => ws.sendText("y" * 2000, false).get(10, TimeUnit.SECONDS))
      ws.sendText("y", true).get(10, TimeUnit.SECONDS)
    }
    val deadline = System.nanoTime() + 10L * 1000 * 1000 * 1000
    while (!events.asScala.exists(_ == "closed") && System.nanoTime() < deadline) Thread.sleep(20)
    withClue(s"events ${events.asScala.toList}, received ${received.asScala.toList}, closed ${closed.isDone}: ") {
      events.asScala.toList.filter(_.startsWith("text")) shouldBe Nil
      events.asScala.toList should contain("closed")
      received.asScala.toList shouldBe Nil
      Try(closed.get(10, TimeUnit.SECONDS)).isSuccess shouldBe true
    }
  }

  it should "refuse one frame past its bound too (#3413)" in {
    events.clear()
    val (ws, received, closed) = connect()
    Try(ws.sendText("z" * 100000, true).get(10, TimeUnit.SECONDS))
    Try(closed.get(10, TimeUnit.SECONDS)).isSuccess shouldBe true
    received.asScala.toList shouldBe Nil
    events.asScala.toList.filter(_.startsWith("text")) shouldBe Nil
  }

  it should "deliver a message within its bound sent in fragments, whole" in {
    val (ws, received, _) = connect()
    (1 to 3).foreach(_ => ws.sendText("w" * 1000, false).get(10, TimeUnit.SECONDS))
    ws.sendText("w", true).get(10, TimeUnit.SECONDS)
    Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some("echo:3001")
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS)
  }

  it should "answer each ping with a pong of the same payload, and tell the actor (#4649)" in {
    events.clear()
    val (ws, received, closed) = connect()
    // empty, as Java-WebSocket's check of a lost connection sends it, and the longest a control frame carries
    val payloads = Seq("", "are you there?", "p" * 125)
    payloads.foreach { payload =>
      ws.sendPing(ByteBuffer.wrap(payload.getBytes(UTF_8))).get(10, TimeUnit.SECONDS)
      Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some(s"pong:$payload")
    }
    ws.sendText("still open", true).get(10, TimeUnit.SECONDS)
    Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some("echo:10")
    closed.isDone shouldBe false
    // only pings and texts: an earlier test's connection may still be reporting its error or its close
    events.asScala.toList.filter(e => e.startsWith("ping:") || e.startsWith("text:")) shouldBe payloads.map(p =>
      s"ping:$p"
    ) :+ "text:10"
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS)
  }

  it should "answer a ping that arrives between a message's fragments (#4649)" in {
    val (ws, received, _) = connect()
    ws.sendText("v" * 10, false).get(10, TimeUnit.SECONDS)
    ws.sendPing(ByteBuffer.wrap("mid".getBytes(UTF_8))).get(10, TimeUnit.SECONDS)
    Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some("pong:mid")
    ws.sendText("v" * 10, true).get(10, TimeUnit.SECONDS)
    Option(received.poll(10, TimeUnit.SECONDS)) shouldBe Some("echo:20")
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS)
  }

  "maxTextBytes" should "allow a write of the largest file, JSON-escaped, and its fields" in {
    BoundedWebSocket.maxTextBytes(1024L * 1024L) shouldBe 6L * 1024L * 1024L + BoundedWebSocket.ProtocolOverhead
    BoundedWebSocket.maxTextBytes(0L) shouldBe 6L + BoundedWebSocket.ProtocolOverhead
  }

  "PendingRequests" should "refuse a connection's request past its bound, and give the slot back on release (#3413)" in {
    val pending = new PendingRequests(perConnection = 2, total = 3)
    val (a, b)  = (new Object, new Object)
    pending.tryAcquire(a) shouldBe true
    pending.tryAcquire(a) shouldBe true
    pending.tryAcquire(a) shouldBe false // a's bound
    pending.pending(a) shouldBe 2
    pending.tryAcquire(b) shouldBe true
    pending.tryAcquire(b) shouldBe false // the runner's bound, though b has room
    pending.pending(b) shouldBe 1
    pending.pendingTotal shouldBe 3
    pending.release(a)
    pending.tryAcquire(b) shouldBe true
    pending.release(a)
    pending.release(b)
    pending.release(b)
    pending.pendingTotal shouldBe 0
    pending.forget(a)
    pending.pending(a) shouldBe 0
  }

  it should "hold no connection that closed with a request pending once that request ends (#3413)" in {
    val pending = new PendingRequests(perConnection = 4, total = 8)
    val gone    = new Object
    pending.tryAcquire(gone) shouldBe true
    pending.tryAcquire(gone) shouldBe true
    pending.forget(gone) // the connection closed with both in flight
    pending.owners shouldBe 1
    pending.release(gone)
    pending.release(gone)
    pending.owners shouldBe 0
    pending.pendingTotal shouldBe 0
    // and one refused at the runner's bound holds nothing either
    val full   = new PendingRequests(perConnection = 4, total = 1)
    val (a, b) = (new Object, new Object)
    full.tryAcquire(a) shouldBe true
    full.tryAcquire(b) shouldBe false
    full.owners shouldBe 1
    full.release(a)
    full.owners shouldBe 0
  }
}
