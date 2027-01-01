package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.SimpleError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.testkit.LocalProviderTestServer
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.ProviderModelTypes.ApiKey
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * A client closed while a call runs on it leaves nothing open: no server process, no event stream, no session. The
 * registry closes clients like that, at shutdown and after a failed refresh. The servers are real, and the close comes
 * at a chosen point of the call, not after a sleep.
 */
class MCPClosedTransportSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  private val Handshake =
    """{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"s","version":"1"}}"""
  private val Tools =
    """{"tools":[{"name":"echo","description":"echoes","inputSchema":{"type":"object","properties":{}}}]}"""
  private val Called = """{"content":[{"type":"text","text":"pong"}]}"""

  private val list        = JsonRpcRequest("2.0", "1", "tools/list", None)
  private val initialized = JsonRpcNotification("2.0", "notifications/initialized", None)

  private def reply(id: String, result: String): String = s"""{"jsonrpc":"2.0","id":"$id","result":$result}"""

  // ---- the three servers

  private def withPidFile[A](body: Path => A): A = {
    val file = Files.createTempFile("llm4s-mcp-closed", ".pid")
    Using.resource(new AutoCloseable {
      def close(): Unit = {
        // whatever the test found, leave no server behind it
        lastServer(file).foreach(_.destroyForcibly())
        Files.deleteIfExists(file): Unit
      }
    })(_ => body(file))
  }

  private def pidIn(file: Path): String = Files.readString(file).trim

  /** The server that last wrote its id to `file`, while it runs: only ever a process this JVM started. */
  private def lastServer(file: Path): Option[ProcessHandle] =
    ProcessHandle.current().descendants().iterator().asScala.find(p => p.isAlive && p.pid.toString == pidIn(file))

  private def stdio(pidFile: Path): MCPServerConfig =
    MCPServerConfig.stdio(
      "stdio",
      StdioTestServers.command(
        s"--pidfile=$pidFile",
        StdioTestServers.reply("initialize", reply("$id", Handshake)),
        StdioTestServers.reply("tools/list", reply("$id", Tools)),
        StdioTestServers.reply("tools/call", reply("$id", Called))
      ),
      10.seconds
    )

  private def sseServer = sseServerWith(_ => ())

  /** Runs `beforeReply` with each request's method before it is answered. */
  private def sseServerWith(beforeReply: String => Unit) = new LegacySseServer(onPost =
    body =>
      202 -> body.obj.get("id").fold("") { id =>
        beforeReply(body("method").str)
        val result = body("method").str match {
          case "initialize" => Handshake
          case "tools/list" => Tools
          case _            => Called
        }
        LegacySseServer.message(reply(id.str, result))
      }
  )

  /** A Streamable HTTP server that opens a session on each `initialize` and ends one on `DELETE`. */
  private class SessionServer {
    val sessions = ConcurrentHashMap.newKeySet[String]()
    val opened   = new AtomicInteger()
    // the sessions it answers 404 for, as one that has restarted, and those it was asked to end
    val lost  = ConcurrentHashMap.newKeySet[String]()
    val ended = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    // run while the client waits for the reply to `initialize`, its session already open
    @volatile var beforeReply: () => Unit = () => ()
    // what `initialize` is answered with
    @volatile var handshake = Handshake
    // run before a `tools/call` is answered
    @volatile var beforeResult: () => Unit = () => ()
    // run before a notification is acknowledged, and before the end of a session is, once it has ended
    @volatile var beforeAck: () => Unit = () => ()
    @volatile var beforeEnd: () => Unit = () => ()
    // answers every other request with a 500, as a server that is not up yet
    @volatile var down = false
    def handle(exchange: HttpExchange): Unit = {
      val body  = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      val named = Option(exchange.getRequestHeaders.getFirst("mcp-session-id"))
      if (exchange.getRequestMethod == "DELETE") {
        named.foreach { id =>
          ended.add(id)
          lost.add(id)
          sessions.remove(id)
        }
        beforeEnd()
        empty(exchange, 200)
      } else {
        val message = ujson.read(body)
        message.obj.get("id").map(_.str) match {
          case _ if named.exists(lost.contains) => empty(exchange, 404)
          case Some(_) if down                  => empty(exchange, 500)
          case None =>
            beforeAck()
            empty(exchange, 202)
          case Some(id) =>
            val result = message("method").str match {
              case "initialize" =>
                val session = s"s${opened.incrementAndGet()}"
                sessions.add(session): Unit
                exchange.getResponseHeaders.set("mcp-session-id", session)
                beforeReply()
                handshake
              case "tools/list" => Tools
              case _ =>
                beforeResult()
                Called
            }
            LocalProviderTestServer.sendJsonResponse(exchange, 200, reply(id, result))
        }
      }
    }
    private def empty(exchange: HttpExchange, status: Int): Unit = {
      exchange.sendResponseHeaders(status, -1)
      exchange.close()
    }
  }

  private def withSessionServer(body: (SessionServer, String) => Unit): Unit = {
    val server = new SessionServer
    LocalProviderTestServer.withServer("/")(server.handle)(url => body(server, url))
  }

  // ---- the client

  /** `real`, on which the first `tools/call` finds its session lost, once `meanwhile` has run. */
  private class LosesSession(real: MCPTransportImpl, meanwhile: () => Unit) extends MCPTransportImpl {
    private val once          = new AtomicBoolean(false)
    override def name: String = "loses-session"
    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] =
      if (request.method == "tools/call" && once.compareAndSet(false, true)) {
        meanwhile()
        Left(MCPSessionLost.Expired)
      } else real.sendRequest(request)
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = real.sendNotification(notification)
    override def close(): Unit                                                     = real.close()
  }

  private def withClient[A](config: MCPServerConfig)(body: MCPClientImpl => A): A = {
    val client = new MCPClientImpl(config)
    Using.resource(new AutoCloseable { def close(): Unit = client.close() })(_ => body(client))
  }

  private def echo(client: MCPClientImpl): ToolFunction[?] =
    client.getTools().value.find(_.name == "echo").getOrElse(fail("no echo tool"))

  /** Calls the tool on a client that is closed at the moment the call finds its session lost. */
  private def callWhileClosing(client: MCPClientImpl): Unit = {
    val tool = echo(client)
    client.transport = client.transport.map(new LosesSession(_, () => client.close()))
    tool.execute(ujson.Obj()).isLeft shouldBe true
  }

  "A call that finds its session lost as its client is closed" should "start no server process, over stdio" in
    withPidFile { pidFile =>
      withClient(stdio(pidFile)) { client =>
        val tool  = echo(client)
        val first = pidIn(pidFile)
        client.transport = client.transport.map(new LosesSession(_, () => client.close()))
        tool.execute(ujson.Obj()).isLeft shouldBe true

        pidIn(pidFile) shouldBe first
        eventually(lastServer(pidFile) shouldBe None)
      }
    }

  it should "open no event stream, over HTTP+SSE" in Using.resource(sseServer) { server =>
    withClient(MCPServerConfig.sse("sse", server.url, 10.seconds)) { client =>
      callWhileClosing(client)
      server.streamsOpened shouldBe 1
    }
  }

  it should "leave no session on the server, over Streamable HTTP" in withSessionServer { (server, url) =>
    withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
      callWhileClosing(client)
      server.opened.get shouldBe 1
      server.sessions.asScala shouldBe empty
    }
  }

  "A handshake run again as its client is closed" should "start no server process" in withPidFile { pidFile =>
    withClient(stdio(pidFile)) { client =>
      val tool  = echo(client)
      val first = pidIn(pidFile)
      val real  = client.transport.getOrElse(fail("no transport"))
      client.transport = Some(new LosesSession(real, () => ()) {
        override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
          if (request.method == "initialize") client.close()
          super.sendRequest(request)
        }
      })
      tool.execute(ujson.Obj()).isLeft shouldBe true

      pidIn(pidFile) shouldBe first
      eventually(lastServer(pidFile) shouldBe None)
    }
  }

  "A call that finds its session lost on an open client" should "still run the handshake again and be retried" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool = echo(client)
        client.transport = client.transport.map(new LosesSession(_, () => ()))
        tool.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.opened.get shouldBe 2
      }
    }

  /**
   * A client whose handshake for a new session was interrupted once the server had opened one: `s2` is its session then,
   * with the handshake not over.
   */
  private def withUnfinishedHandshake(body: (SessionServer, MCPClientImpl, ToolFunction[?]) => Unit): Unit =
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool = echo(client)
        server.lost.add("s1")
        val refused = new AtomicBoolean(false)
        val caller  = Thread.ofPlatform().unstarted(() => refused.set(tool.execute(ujson.Obj()).isLeft))
        val once    = new AtomicBoolean(false)
        // acknowledged only once the caller has given up
        server.beforeAck = () => if (once.compareAndSet(false, true)) { caller.interrupt(); caller.join(5000) }
        caller.start()
        caller.join(8000)
        refused.get shouldBe true
        server.opened.get shouldBe 2
        server.ended.asScala shouldBe empty
        body(server, client, tool)
      }
    }

  "A session whose handshake was interrupted" should "be ended when another replaces it" in
    withUnfinishedHandshake { (server, client, _) =>
      echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      server.opened.get shouldBe 3
      eventually(server.ended.asScala.toSeq shouldBe Seq("s2"))
    }

  /**
   * Runs `meanwhile` while a `tools/call` is being answered on the session `s2`, then has it answered. It is sent on
   * the transport: the client would run the handshake again first (#4433).
   */
  private def duringCall(server: SessionServer, client: MCPClientImpl)(meanwhile: => Unit): Result[Boolean] = {
    val transport = client.transport.getOrElse(fail("no transport"))
    val request   = JsonRpcRequest("2.0", "during", "tools/call", Some(ujson.Obj("name" -> "echo")))
    val asked     = new CountDownLatch(1)
    val answer    = new CountDownLatch(1)
    val got       = new AtomicReference[Option[Boolean]](None)
    server.beforeResult = () => { asked.countDown(); answer.await(8, TimeUnit.SECONDS): Unit }
    val call = Thread.ofPlatform().start(() => got.set(Some(transport.sendRequest(request).isRight)))
    asked.await(5, TimeUnit.SECONDS) shouldBe true
    Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() })(_ => meanwhile)
    call.join(8000)
    got.get.toRight(SimpleError("the call is still running"))
  }

  it should "not be used for the next call, which runs the handshake again (#4433)" in
    withUnfinishedHandshake { (server, _, tool) =>
      tool.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      server.opened.get shouldBe 3
      eventually(server.ended.asScala.toSeq shouldBe Seq("s2"))
    }

  // a server stops the calls on a session that it is asked to end
  it should "not be ended while a call is still running on it, and be then" in
    withUnfinishedHandshake { (server, client, _) =>
      duringCall(server, client) {
        client.initialize() shouldBe Right(())
        server.opened.get shouldBe 3
        server.ended.asScala shouldBe empty
      } shouldBe Right(true)
      eventually(server.ended.asScala.toSeq shouldBe Seq("s2"))
    }

  it should "be ended with the client, though a call is still running on it" in
    withUnfinishedHandshake { (server, client, _) =>
      duringCall(server, client) {
        client.initialize() shouldBe Right(())
        client.close()
        server.ended.asScala.toSet shouldBe Set("s2", "s3")
      }.isRight shouldBe true
    }

  // the HTTP client is the application's, which closes it once the MCP client is closed
  it should "have been ended once the client is closed, though another thread was still fetching the key for that" in
    withSessionServer { (server, url) =>
      val http             = Llm4sHttpClient.create()
      val fetching         = new CountDownLatch(1)
      @volatile var slowly = Option.empty[Thread]
      val keys = new ApiKeyProvider {
        def current(): Result[ApiKey] = {
          if (slowly.contains(Thread.currentThread()) && server.opened.get == 2) {
            fetching.countDown(); Thread.sleep(1500)
          }
          Right(ApiKey("k"))
        }
      }
      val options = MCPHttpOptions().withApiKey(keys).withHttpClient(http)
      withClient(MCPServerConfig("http", StreamableHTTPTransport(url, "http", options), 10.seconds)) { client =>
        val transport = { client.initialize() shouldBe Right(()); client.transport.getOrElse(fail("no transport")) }
        // another handshake, whose thread is then to end the session it replaced
        val handshake = Thread.ofPlatform().unstarted { () =>
          transport.sendRequest(JsonRpcRequest("2.0", "again", "initialize", Some(ujson.Obj()))): Unit
        }
        slowly = Some(handshake)
        handshake.start()
        fetching.await(5, TimeUnit.SECONDS) shouldBe true
        client.close()
        server.ended.asScala.toSet shouldBe Set("s1", "s2")
        http.close()
        handshake.join(8000)
      }
    }

  private def greet(transport: StreamableHTTPTransportImpl): Unit =
    transport.sendRequest(JsonRpcRequest("2.0", "h", "initialize", Some(ujson.Obj()))).isRight shouldBe true

  private def withTwoSessions(
    body: (SessionServer, StreamableHTTPTransportImpl, AtomicReference[() => ApiKey]) => Unit
  ): Unit = withSessions(2)(body)

  /**
   * A transport with `count` sessions to end, `s1` and on: the key could not be read whenever a new one had replaced
   * another. `keys` is what its provider answers from now on.
   */
  private def withSessions(count: Int)(
    body: (SessionServer, StreamableHTTPTransportImpl, AtomicReference[() => ApiKey]) => Unit
  ): Unit = withSessionServer { (server, url) =>
    val keys      = new AtomicReference[() => ApiKey](() => ApiKey("k"))
    val provider  = new ApiKeyProvider { def current(): Result[ApiKey] = Right(keys.get.apply()) }
    val http      = MCPHttpOptions().withApiKey(provider)
    val transport = new StreamableHTTPTransportImpl(url, "two", 10.seconds, http)
    Using.resource(new AutoCloseable { def close(): Unit = transport.close() }) { _ =>
      greet(transport)
      (2 to count).foreach { _ =>
        // read once for the handshake itself, and then for the end of each session replaced so far
        val reads = new AtomicInteger()
        keys.set(() => if (reads.incrementAndGet() >= 2) throw new IllegalStateException("no key now") else ApiKey("k"))
        greet(transport)
      }
      keys.set(() => ApiKey("k"))
      server.opened.get shouldBe count
      server.ended.asScala shouldBe empty
      body(server, transport, keys)
    }
  }

  "A session whose end the key could not be read for" should "be ended after the next request" in
    withTwoSessions { (server, transport, _) =>
      transport.sendRequest(list).isRight shouldBe true
      eventually(server.ended.asScala.toSeq shouldBe Seq("s1"))
    }

  "Closing a transport that has several sessions to end" should "wait for them together, not for one after the other" in
    withSessions(8) { (server, transport, _) =>
      val answer = new CountDownLatch(1)
      server.beforeEnd = () => answer.await(20, TimeUnit.SECONDS): Unit
      Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
        val began = System.nanoTime()
        transport.close()
        // one after the other they would take eight seconds: far from the one it is, for a machine that is busy
        (System.nanoTime() - began).nanos should be < 6.seconds
        eventually(server.ended.asScala.toSet shouldBe (1 to 8).map(n => s"s$n").toSet)
      }
    }

  it should "need one interrupt to give up on their keys" in withTwoSessions { (_, transport, keys) =>
    val fetching = new CountDownLatch(1)
    keys.set { () =>
      fetching.countDown()
      Thread.sleep(60000)
      ApiKey("k")
    }
    val closer = Thread.ofPlatform().daemon().start(() => transport.close())
    fetching.await(5, TimeUnit.SECONDS) shouldBe true
    closer.interrupt()
    closer.join(8000)
    closer.isAlive shouldBe false
  }

  "A server that is slow to end sessions" should "hold up no handshake and no request" in
    withSessionServer { (server, url) =>
      val transport = new StreamableHTTPTransportImpl(url, "slow", 10.seconds)
      val answer    = new CountDownLatch(1)
      server.beforeEnd = () => answer.await(20, TimeUnit.SECONDS): Unit
      Using.resource(new AutoCloseable { def close(): Unit = { answer.countDown(); transport.close() } }) { _ =>
        val began = System.nanoTime()
        (1 to 13).foreach(_ => greet(transport))
        transport.sendRequest(list).isRight shouldBe true
        // a wait of a second for each would make it twelve
        (System.nanoTime() - began).nanos should be < 9.seconds
        eventually(server.ended.asScala should have size 12)
      }
    }

  // an end of a session the server no longer has would only be one more request to refuse
  "A session the server has said it lost" should "not be ended when another replaces it" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool = echo(client)
        server.lost.add("s1")
        tool.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.opened.get shouldBe 2
      }
      eventually(server.ended.asScala.toSeq shouldBe Seq("s2"))
    }

  it should "not be ended either when it said so to a notification" in withSessionServer { (server, url) =>
    val transport = new StreamableHTTPTransportImpl(url, "lost", 10.seconds)
    Using.resource(new AutoCloseable { def close(): Unit = transport.close() }) { _ =>
      greet(transport)
      server.lost.add("s1")
      transport.sendNotification(initialized).isLeft shouldBe true
      greet(transport)
    }
    server.ended.asScala.toSeq shouldBe Seq("s2")
  }

  // while the call is on its way another's recovery fails, and then the client is initialised again
  "A call that lost its session before the client was initialised again" should "use the new session, not open another" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool  = echo(client)
        val calls = new AtomicInteger()
        val real  = client.transport.getOrElse(fail("no transport"))
        client.transport = Some(new LosesSession(real, () => ()) {
          override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] =
            if (request.method != "tools/call") real.sendRequest(request)
            else
              calls.incrementAndGet() match {
                case 1 =>
                  server.down = true
                  tool.execute(ujson.Obj()).isLeft shouldBe true
                  server.down = false
                  client.initialize().isRight shouldBe true
                  Left(MCPSessionLost.Expired)
                case 2 => Left(MCPSessionLost.Expired)
                case _ => real.sendRequest(request)
              }
        })
        tool.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.opened.get shouldBe 2 // the first session and the second: a third would leave that one open
      }
    }

  // that recovery closes the transport over the version, which is no reason to tell the first call it was closed
  "A call that lost its session while another's recovery failed over the protocol version" should "be told of the version" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool  = echo(client)
        val calls = new AtomicInteger()
        val other = new AtomicReference[Option[String]](None)
        val real  = client.transport.getOrElse(fail("no transport"))
        client.transport = Some(new LosesSession(real, () => ()) {
          override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] =
            if (request.method != "tools/call") real.sendRequest(request)
            else {
              if (calls.incrementAndGet() == 1) {
                server.handshake = Handshake.replace("2024-11-05", "1999-01-01")
                other.set(tool.execute(ujson.Obj()).left.toOption.map(_.toString))
              }
              Left(MCPSessionLost.Expired)
            }
        })
        val first = tool.execute(ujson.Obj()).left.value.toString
        other.get.getOrElse(fail("the other call succeeded")) should include("Unsupported protocol version")
        first should include("Unsupported protocol version")
        calls.get shouldBe 2
      }
    }

  "A call that lost its session on a client since closed and used again" should "leave the new connection alone" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val tool = echo(client)
        client.transport = client.transport.map(new LosesSession(_, () => { client.close(); echo(client): Unit }))
        tool.execute(ujson.Obj()).left.value.toString should include("was closed during the call")

        echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.opened.get shouldBe 2 // the first connection's session and the second's: no handshake was run again
      }
    }

  /** Closes `client` on a thread of its own, and waits until it has let go of its transport; once and no more. */
  private def closingMeanwhile(client: MCPClientImpl): () => Unit = {
    val once = new AtomicBoolean(false)
    () =>
      if (once.compareAndSet(false, true)) {
        Thread.ofVirtual().start(() => client.close()): Unit
        eventually(client.transport shouldBe None): Unit
      }
  }

  "A client closed during its first handshake" should "leave no session on the server, over Streamable HTTP" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        server.beforeReply = closingMeanwhile(client)
        client.getTools().isLeft shouldBe true
        eventually(server.sessions.asScala shouldBe empty)
      }
    }

  it should "be told so by initialize, whose caller would otherwise go on to open another connection" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        server.beforeReply = closingMeanwhile(client)
        client.initialize().flatMap(_ => client.getTools()).isLeft shouldBe true
        server.opened.get shouldBe 1
        eventually(server.sessions.asScala shouldBe empty)
      }
    }

  /**
   * How long `client.close()` takes while its first handshake waits, `waiting` once it does, for a server's answer.
   * `closed` runs after it, before the handshake is interrupted.
   */
  private def closeWhileUnanswered(client: MCPClientImpl, waiting: CountDownLatch)(
    closed: => Unit
  ): FiniteDuration = {
    val handshake = Thread.ofVirtual().start(() => client.initialize(): Unit)
    waiting.await(10, TimeUnit.SECONDS) shouldBe true
    val began = System.nanoTime()
    client.close()
    val took = (System.nanoTime() - began).nanos
    closed
    handshake.interrupt()
    took
  }

  "Closing a client whose first handshake is not answered" should "not wait for it, over Streamable HTTP" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 30.seconds)) { client =>
        val (waiting, answer) = (new CountDownLatch(1), new CountDownLatch(1))
        server.beforeReply = () => { waiting.countDown(); answer.await(20, TimeUnit.SECONDS): Unit }
        Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
          closeWhileUnanswered(client, waiting)(()) should be < 5.seconds
        }
      }
    }

  it should "not wait for it, over HTTP+SSE, for a stream that never names its endpoint" in {
    val (waiting, done, left) = (new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1))
    LocalProviderTestServer.withServer("/") { exchange =>
      if (exchange.getRequestMethod == "GET") {
        exchange.getResponseHeaders.set("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        // comments and no endpoint, until the client has let go of the stream
        def said: Boolean = Try {
          exchange.getResponseBody.write(": hello\n\n".getBytes(StandardCharsets.UTF_8))
          exchange.getResponseBody.flush()
        }.isSuccess
        while (said && !done.await(100, TimeUnit.MILLISECONDS)) waiting.countDown()
        if (done.getCount > 0) left.countDown()
      } else exchange.sendResponseHeaders(405, -1)
      exchange.close()
    } { url =>
      Using.resource(new AutoCloseable { def close(): Unit = done.countDown() }) { _ =>
        withClient(MCPServerConfig.sse("sse", url, 30.seconds)) { client =>
          closeWhileUnanswered(client, waiting) {
            left.await(10, TimeUnit.SECONDS) shouldBe true: Unit
          } should be < 5.seconds
        }
      }
    }
  }

  it should "not wait for it, over HTTP+SSE, for a server that does not acknowledge `initialize`" in {
    val release = new CountDownLatch(1)
    Using.resource(new LegacySseServer(holdAck = body => Option.when(body("method").str == "initialize")(release))) {
      server =>
        Using.resource(new AutoCloseable { def close(): Unit = release.countDown() }) { _ =>
          withClient(MCPServerConfig.sse("sse", server.url, 30.seconds)) { client =>
            closeWhileUnanswered(client, server.ackHeld)(()) should be < 5.seconds
          }
        }
    }
  }

  it should "not wait for it, for a server that does not acknowledge that the handshake is over" in {
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 30.seconds)) { client =>
        val (waiting, answer) = (new CountDownLatch(1), new CountDownLatch(1))
        server.beforeAck = () => { waiting.countDown(); answer.await(20, TimeUnit.SECONDS): Unit }
        Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
          closeWhileUnanswered(client, waiting)(()) should be < 5.seconds
        }
      }
    }
    val release = new CountDownLatch(1)
    Using.resource(new LegacySseServer(holdAck = b => Option.when(b("method").str == initialized.method)(release))) {
      server =>
        Using.resource(new AutoCloseable { def close(): Unit = release.countDown() }) { _ =>
          withClient(MCPServerConfig.sse("sse", server.url, 30.seconds)) { client =>
            closeWhileUnanswered(client, server.ackHeld)(()) should be < 5.seconds
          }
        }
    }
  }

  "Closing a client whose server does not answer the end of its session" should "not wait long for it" in
    withSessionServer { (server, url) =>
      val answer = new CountDownLatch(1)
      server.beforeEnd = () => answer.await(20, TimeUnit.SECONDS): Unit
      Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
        withClient(MCPServerConfig.streamableHTTP("http", url, 30.seconds)) { client =>
          echo(client): Unit
          val began = System.nanoTime()
          client.close()
          (System.nanoTime() - began).nanos should be < 5.seconds
          server.sessions.asScala shouldBe empty
        }
      }
    }

  /** How long closing a client of `config` takes while a call it made is not answered; `asked` once it waits. */
  private def closeDuringCall(config: MCPServerConfig, asked: CountDownLatch): FiniteDuration =
    withClient(config) { client =>
      val tool = echo(client)
      val call = Thread.ofVirtual().start(() => tool.execute(ujson.Obj()): Unit)
      asked.await(10, TimeUnit.SECONDS) shouldBe true
      val began = System.nanoTime()
      client.close()
      val took = (System.nanoTime() - began).nanos
      call.interrupt()
      took
    }

  "Closing a client while a call on it is not answered" should "not wait long for it, over Streamable HTTP" in
    withSessionServer { (server, url) =>
      val (asked, answer) = (new CountDownLatch(1), new CountDownLatch(1))
      server.beforeResult = () => { asked.countDown(); answer.await(20, TimeUnit.SECONDS): Unit }
      Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
        closeDuringCall(MCPServerConfig.streamableHTTP("http", url, 30.seconds), asked) should be < 5.seconds
        server.sessions.asScala shouldBe empty
      }
    }

  it should "not wait long for it, over HTTP+SSE" in {
    val (asked, answer) = (new CountDownLatch(1), new CountDownLatch(1))
    Using.resource(sseServerWith { method =>
      if (method == "tools/call") { asked.countDown(); answer.await(20, TimeUnit.SECONDS): Unit }
    }) { server =>
      Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
        closeDuringCall(MCPServerConfig.sse("sse", server.url, 30.seconds), asked) should be < 5.seconds
        eventually(server.openStreams shouldBe 0)
      }
    }
  }

  /**
   * A client that already ends its session on another thread, begun by `first`, is closed here, and right after that the
   * HTTP client it was given, which the end of the session is still to be sent with. `closing` runs around the two.
   */
  private def closeBeside(first: MCPClientImpl => Unit, server: SessionServer, url: String)(
    closing: (() => Unit) => Unit
  ): Unit = {
    val http  = Llm4sHttpClient.create()
    val asked = new CountDownLatch(1)
    // held up while the session is being ended, for which the key is asked for again
    @volatile var ending = false
    val keys = new ApiKeyProvider {
      def current(): Result[ApiKey] = {
        if (ending || server.handshake != Handshake && server.opened.get > 0) { asked.countDown(); Thread.sleep(600) }
        Right(ApiKey("k"))
      }
    }
    val options = MCPHttpOptions().withApiKey(keys).withHttpClient(http)
    withClient(MCPServerConfig("http", StreamableHTTPTransport(url, "http", options), 10.seconds)) { client =>
      // with another version the handshake is what ends the session, once the server has opened it
      if (server.handshake == Handshake) {
        client.initialize().isRight shouldBe true
        ending = true
      }
      val other = Thread.ofVirtual().start(() => first(client))
      asked.await(5, TimeUnit.SECONDS) shouldBe true
      closing { () =>
        client.close(); http.close()
      }
      other.join(5000)
      server.opened.get shouldBe 1
      eventually(server.sessions.asScala shouldBe empty)
    }
  }

  "Closing a client that another thread is closing" should "wait for that close, which its HTTP client is needed for" in
    withSessionServer((server, url) => closeBeside(_.close(), server, url)(_()))

  it should "wait for it when interrupted meanwhile too, and keep the interrupt" in withSessionServer { (server, url) =>
    closeBeside(_.close(), server, url) { close =>
      val kept = new AtomicBoolean(false)
      val closer = Thread.ofPlatform().start { () =>
        close()
        kept.set(Thread.currentThread().isInterrupted)
      }
      eventually(closer.getState shouldBe Thread.State.TIMED_WAITING)
      closer.interrupt()
      closer.join(5000)
      kept.get shouldBe true
    }
  }

  it should "wait for a handshake that is giving its session up over the protocol version" in withSessionServer {
    (server, url) =>
      server.handshake = Handshake.replace("2024-11-05", "1999-01-01")
      closeBeside(_.initialize(): Unit, server, url)(_())
  }

  "Closing a client on an interrupted thread" should "still end its session, and keep the interrupt" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        echo(client): Unit
        val kept = new AtomicBoolean(false)
        Thread
          .ofVirtual()
          .start { () =>
            Thread.currentThread().interrupt()
            client.close()
            kept.set(Thread.currentThread().isInterrupted)
          }
          .join(5000)
        kept.get shouldBe true
        eventually(server.sessions.asScala shouldBe empty)
      }
    }

  "A client closed during its first handshake, over HTTP+SSE," should "leave no event stream open" in {
    @volatile var beforeReply: () => Unit = () => ()
    Using.resource(sseServerWith(method => if (method == "initialize") beforeReply())) { server =>
      withClient(MCPServerConfig.sse("sse", server.url, 10.seconds)) { client =>
        beforeReply = closingMeanwhile(client)
        client.getTools().isLeft shouldBe true
        eventually(server.openStreams shouldBe 0)
      }
    }
  }

  "A call that needs a connection while the client is being closed" should "be refused, not open another" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        echo(client): Unit
        val asked = new AtomicReference[Option[Result[Seq[ToolFunction[?]]]]](None)
        val real  = client.transport.getOrElse(fail("no transport"))
        client.transport = Some(new LosesSession(real, () => ()) {
          override def close(): Unit = {
            Thread.ofVirtual().start(() => asked.set(Some(client.getTools()))).join(5000)
            super.close()
          }
        })
        client.close()

        asked.get.map(_.isLeft) shouldBe Some(true)
        server.opened.get shouldBe 1
        server.sessions.asScala shouldBe empty
        echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong")) // closed for good it is not
      }
    }

  // the first call holds the handshake, so the second is still waiting for its turn when the client is closed
  "A call waiting for another's handshake while the client is closed" should "be refused, not connect it again" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val second = new AtomicReference[Option[Result[Unit]]](None)
        val once   = new AtomicBoolean(false)
        val waiter = Thread.ofPlatform().unstarted(() => second.set(Some(client.initialize())))
        server.beforeReply = () =>
          if (once.compareAndSet(false, true)) {
            waiter.start()
            eventually(waiter.getState shouldBe Thread.State.WAITING): Unit
            client.close()
          }
        client.initialize().isLeft shouldBe true
        waiter.join(8000)

        second.get.map(_.isLeft) shouldBe Some(true)
        server.opened.get shouldBe 1
        eventually(server.sessions.asScala shouldBe empty)
        echo(client).execute(ujson.Obj()) shouldBe Right(
          ujson.Str("pong")
        ) // a call made after the close still connects
      }
    }

  // it arrives while the close runs, and gets its turn once the close is over
  it should "be refused when it was made during the close" in withSessionServer { (server, url) =>
    withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
      val second = new AtomicReference[Option[Result[Unit]]](None)
      val once   = new AtomicBoolean(false)
      val waiter = Thread.ofPlatform().unstarted(() => second.set(Some(client.initialize())))
      server.beforeReply = () =>
        if (once.compareAndSet(false, true)) {
          val real = client.transport.getOrElse(fail("no transport"))
          client.transport = Some(new LosesSession(real, () => ()) {
            override def close(): Unit = {
              waiter.start()
              eventually(waiter.getState shouldBe Thread.State.WAITING): Unit
              super.close()
            }
          })
          client.close()
        }
      client.initialize().isLeft shouldBe true
      waiter.join(8000)

      second.get.getOrElse(fail("still waiting")).left.value.message should include("was closed")
      server.opened.get shouldBe 1
      eventually(server.sessions.asScala shouldBe empty)
    }
  }

  // the client closes its transport over the version, which is no reason to tell the second call it was closed
  "A call waiting for a handshake that fails over the protocol version" should "be told of the version too" in
    withSessionServer { (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        val second = new AtomicReference[Option[Result[Unit]]](None)
        val once   = new AtomicBoolean(false)
        val waiter = Thread.ofPlatform().unstarted(() => second.set(Some(client.initialize())))
        server.handshake = Handshake.replace("2024-11-05", "1999-01-01")
        server.beforeReply = () =>
          if (once.compareAndSet(false, true)) {
            waiter.start()
            eventually(waiter.getState shouldBe Thread.State.WAITING): Unit
          }
        client.initialize().left.value.message should include("Unsupported protocol version")
        waiter.join(8000)
        second.get.getOrElse(fail("still waiting")).left.value.message should include("Unsupported protocol version")
        eventually(server.sessions.asScala shouldBe empty)
      }
    }

  "A client whose first handshake failed" should "connect when it is asked again" in withSessionServer {
    (server, url) =>
      withClient(MCPServerConfig.streamableHTTP("http", url, 10.seconds)) { client =>
        server.down = true
        client.getTools().isLeft shouldBe true
        server.down = false
        echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      }
  }

  "Closing a client" should "not lose a transport another call opens meanwhile" in withPidFile { pidFile =>
    withClient(stdio(pidFile)) { client =>
      val next = new LosesSession(StdioTransportImpl.of(StdioTransport(Seq("unused"), "next"), 1.second), () => ())
      client.transport = Some(new LosesSession(next, () => ()) {
        override def close(): Unit = client.transport = Some(next)
      })
      client.close()
      client.transport shouldBe Some(next)
    }
  }

  "A closed client" should "start a server of its own when it is used again, as it always has" in withPidFile {
    pidFile =>
      withClient(stdio(pidFile)) { client =>
        echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        client.close()
        echo(client).execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      }
      eventually(lastServer(pidFile) shouldBe None)
  }

  /**
   * Closes a registry while `ask` has it ask a server for its tools or for a sign of life, on a client that connects
   * again and then answers `listed`. Whether that connection is still open afterwards.
   */
  private def openAfterCloseDuring(ask: MCPToolRegistry => Any, listed: Result[Seq[ToolFunction[?]]]): Boolean = {
    val open   = new AtomicBoolean(false)
    val closed = new CountDownLatch(1)
    lazy val registry: MCPToolRegistry =
      new MCPToolRegistry(Seq(MCPServerConfig.stdio("s", Seq("unused"))), Seq.empty, 1.minute, false) {
        override private[mcp] def createMCPClient(server: MCPServerConfig): MCPClient = stub
      }
    // connects when it is asked anything, a closed one again too, as `MCPClientImpl` does
    lazy val stub: MCPClient = new MCPClient {
      def initialize(): Result[Unit] = Right(open.set(true))
      def close(): Unit = {
        open.set(false)
        closed.countDown()
      }
      def getTools(): Result[Seq[ToolFunction[?]]] = {
        // interrupted, so it closes the client without waiting for the refresh that is running this
        Thread.ofVirtual().start { () =>
          Thread.currentThread().interrupt()
          registry.closeMCPClients()
        }: Unit
        closed.await(10, TimeUnit.SECONDS) shouldBe true
        initialize().flatMap(_ => listed)
      }
    }
    ask(registry): Unit
    open.get
  }

  "A registry closed by an interrupted thread while it lists a server's tools" should "keep no client connected" in {
    openAfterCloseDuring(_.refreshCache(), Right(Seq.empty)) shouldBe false
  }

  it should "keep none connected when the listing fails either" in {
    openAfterCloseDuring(_.refreshCache(), Left(SimpleError("tools/list failed"))) shouldBe false
  }

  it should "keep none connected when it was checking the server's health" in {
    openAfterCloseDuring(_.healthCheck(), Right(Seq.empty)) shouldBe false
  }

  "A registry closed on an interrupted thread" should "have ended its sessions when it returns, and keep the interrupt" in
    withSessionServer { (server, url) =>
      val http = Llm4sHttpClient.create()
      val config =
        MCPServerConfig("s", StreamableHTTPTransport(url, "s", MCPHttpOptions().withHttpClient(http)), 10.seconds)
      val registry = new MCPToolRegistry(Seq(config), Seq.empty, 1.minute, false)
      registry.refreshCache()
      server.sessions.asScala should have size 1
      val kept  = new AtomicBoolean(false)
      val ended = new AtomicBoolean(false)
      Thread
        .ofVirtual()
        .start { () =>
          Thread.currentThread().interrupt()
          registry.close()
          kept.set(Thread.currentThread().isInterrupted)
          ended.set(server.sessions.isEmpty)
          http.close() // the application's own, which the end of the session is sent with
        }
        .join(8000)
      kept.get shouldBe true
      ended.get shouldBe true
    }

  /**
   * A registry connected to `server` with an HTTP client of the application's, whose first close is held up for a while
   * as it asks for the API key, its session not ended yet: `body` is given the registry, a latch that says so, and
   * what closes the registry and then the HTTP client, answering whether the session had ended in between.
   */
  private def heldUpClose(server: SessionServer, url: String)(
    body: (MCPToolRegistry, MCPServerConfig, CountDownLatch, () => Boolean) => Unit
  ): Unit = {
    val http             = Llm4sHttpClient.create()
    val asked            = new CountDownLatch(1)
    @volatile var ending = false
    val keys = new ApiKeyProvider {
      def current(): Result[ApiKey] = {
        if (ending) { asked.countDown(); Thread.sleep(600) } // as one that fetches it: an interrupt fails it
        Right(ApiKey("k"))
      }
    }
    val options  = MCPHttpOptions().withApiKey(keys).withHttpClient(http)
    val config   = MCPServerConfig("s", StreamableHTTPTransport(url, "s", options), 10.seconds)
    val registry = new MCPToolRegistry(Seq(config), Seq.empty, 1.minute, false)
    registry.refreshCache()
    server.sessions.asScala should have size 1
    ending = true
    body(
      registry,
      config,
      asked,
      () => {
        registry.close()
        val ended = server.sessions.isEmpty
        http.close()
        ended
      }
    )
  }

  private def interruptedAtOnce(body: => Unit): Thread =
    Thread.ofVirtual().start { () =>
      Thread.currentThread().interrupt()
      body
    }

  it should "wait for another thread that is closing them, which the HTTP client is needed for" in
    withSessionServer { (server, url) =>
      heldUpClose(server, url) { (registry, _, asked, close) =>
        val other = Thread.ofVirtual().start(() => registry.close())
        asked.await(5, TimeUnit.SECONDS) shouldBe true
        val ended = new AtomicBoolean(false)
        interruptedAtOnce(ended.set(close())).join(8000)
        other.join(5000)
        ended.get shouldBe true
      }
    }

  // that thread did not wait for the server's lock, which a refresh held and has let go of since
  "A registry closed while an interrupted thread is closing it" should "wait for that close too" in
    withSessionServer { (server, url) =>
      heldUpClose(server, url) { (registry, config, asked, close) =>
        val refreshing = new CountDownLatch(1)
        val refreshed  = new CountDownLatch(1)
        val refresh = Thread.ofVirtual().start { () =>
          registry.withServerLock(config) {
            refreshing.countDown()
            refreshed.await(5, TimeUnit.SECONDS)
          }: Unit
        }
        refreshing.await(5, TimeUnit.SECONDS) shouldBe true
        val other = interruptedAtOnce(registry.close())
        asked.await(5, TimeUnit.SECONDS) shouldBe true
        refreshed.countDown()
        refresh.join(5000)
        close() shouldBe true
        other.join(5000)
      }
    }

  "A registry whose close is interrupted while a client is being closed" should "still end its session" in
    withSessionServer { (server, url) =>
      heldUpClose(server, url) { (_, _, asked, close) =>
        val ended = new AtomicBoolean(false)
        val kept  = new AtomicBoolean(false)
        val closer = Thread.ofVirtual().start { () =>
          ended.set(close())
          kept.set(Thread.currentThread().isInterrupted)
        }
        asked.await(5, TimeUnit.SECONDS) shouldBe true
        closer.interrupt()
        closer.join(8000)
        ended.get shouldBe true
        kept.get shouldBe true
      }
    }

  // ---- each transport by itself

  private def refusesOnceClosed(transport: MCPTransportImpl): Unit = {
    transport.sendRequest(list).isRight shouldBe true
    transport.close()
    transport.sendRequest(list.copy(id = "2")).left.value.message should include("closed")
    transport.sendNotification(initialized).isLeft shouldBe true
  }

  "A closed stdio transport" should "refuse a message, and start no server for it" in withPidFile { pidFile =>
    stdio(pidFile).transport match {
      case config: StdioTransport => refusesOnceClosed(StdioTransportImpl.of(config, 10.seconds))
      case other                  => fail(s"a stdio server expected, got $other")
    }
    eventually(lastServer(pidFile) shouldBe None)
  }

  // the HTTP client is made first, so it is closed after the server: a stream left open would hold its close up
  "A closed HTTP+SSE transport" should "refuse a message, and open no stream, on an HTTP client it was given" in
    Using.resource(Llm4sHttpClient.create()) { http =>
      Using.resource(sseServer) { server =>
        refusesOnceClosed(
          new SSETransportImpl(server.url, "sse", 10.seconds, MCPHttpOptions().withHttpClient(http))
        )
        server.streamsOpened shouldBe 1
      }
    }

  /** Runs `act` once, when an SSE transport has logged that the server named its endpoint: no earlier hook is there. */
  private def onceEndpointIsNamed[A](act: => Unit)(body: => A): A = {
    val once = new AtomicBoolean(false)
    val appender = new AppenderBase[ILoggingEvent] {
      override def append(event: ILoggingEvent): Unit =
        if (event.getFormattedMessage.contains("established an MCP session") && once.compareAndSet(false, true)) act
    }
    val logger = LoggerFactory.getLogger(classOf[SSETransportImpl]).asInstanceOf[Logger]
    val level  = logger.getLevel
    logger.setLevel(Level.INFO)
    appender.start()
    logger.addAppender(appender)
    Using.resource(new AutoCloseable {
      def close(): Unit = {
        logger.detachAppender(appender): Unit
        logger.setLevel(level)
      }
    })(_ => body)
  }

  // the stream is then neither one being opened nor the transport's own yet, so the close does not see it
  "An HTTP+SSE transport closed just as the server has named its endpoint" should "leave no stream open, and not hang" in
    Using.resource(sseServer) { server =>
      val transport = new SSETransportImpl(server.url, "sse", 5.seconds)
      onceEndpointIsNamed(transport.close()) {
        transport.sendRequest(list.copy(method = "initialize")).left.value.message should include("closed")
      }
      eventually(server.openStreams shouldBe 0)
    }

  "A closed Streamable HTTP transport" should "refuse a message on an HTTP client it was given" in
    Using.resource(Llm4sHttpClient.create()) { http =>
      withSessionServer { (server, url) =>
        val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds, http)
        transport.sendRequest(list.copy(method = "initialize")).isRight shouldBe true
        server.sessions.asScala should have size 1
        refusesOnceClosed(transport)
        server.sessions.asScala shouldBe empty
      }
    }

  it should "end a session the server opened while it was being closed" in
    Using.resource(Llm4sHttpClient.create()) { http =>
      withSessionServer { (server, url) =>
        val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds, http)
        server.beforeReply = () => transport.close()
        transport.sendRequest(list.copy(method = "initialize")): Unit
        server.opened.get shouldBe 1
        eventually(server.sessions.asScala shouldBe empty)
      }
    }

  it should "end such a session with an HTTP client of its own too, which is closed by then" in
    withSessionServer { (server, url) =>
      val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds)
      server.beforeReply = () => {
        Thread.ofVirtual().start(() => transport.close()): Unit
        eventually(transport.sendNotification(initialized).isLeft shouldBe true): Unit
      }
      transport.sendRequest(list.copy(method = "initialize")): Unit
      server.opened.get shouldBe 1
      eventually(server.sessions.asScala shouldBe empty)
    }

  it should "not wait long for the server to answer the end of such a session" in withSessionServer { (server, url) =>
    val transport = new StreamableHTTPTransportImpl(url, "http", 30.seconds)
    val answer    = new CountDownLatch(1)
    server.beforeReply = () => {
      Thread.ofVirtual().start(() => transport.close()): Unit
      eventually(transport.sendNotification(initialized).isLeft shouldBe true): Unit
    }
    server.beforeEnd = () => answer.await(20, TimeUnit.SECONDS): Unit
    Using.resource(new AutoCloseable { def close(): Unit = answer.countDown() }) { _ =>
      val began = System.nanoTime()
      transport.sendRequest(list.copy(method = "initialize")): Unit
      (System.nanoTime() - began).nanos should be < 5.seconds
      eventually(server.sessions.asScala shouldBe empty)
    }
  }

  it should "end its session on an interrupted thread that goes on to close the HTTP client it was given" in
    withSessionServer { (server, url) =>
      val http      = Llm4sHttpClient.create()
      val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds, http)
      transport.sendRequest(list.copy(method = "initialize")).isRight shouldBe true
      val kept = new AtomicBoolean(false)
      Thread
        .ofVirtual()
        .start { () =>
          Thread.currentThread().interrupt()
          transport.close()
          kept.set(Thread.currentThread().isInterrupted)
          http.close()
        }
        .join(8000)
      kept.get shouldBe true
      server.sessions.asScala shouldBe empty
    }

  it should "end its session with the key the closing thread is given" in withSessionServer { (server, url) =>
    val tenant = new ThreadLocal[String]()
    val keys = new ApiKeyProvider {
      def current(): Result[ApiKey] = Option(tenant.get).toRight(SimpleError("no tenant on this thread")).map(ApiKey(_))
    }
    val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds, MCPHttpOptions().withApiKey(keys))
    tenant.set("t1")
    transport.sendRequest(list.copy(method = "initialize")).isRight shouldBe true
    transport.close()
    server.sessions.asScala shouldBe empty
  }

  /** A transport to `url` that has a session, whose key provider runs `onClose` each time it is asked from then on. */
  private def withSession(url: String, onClose: () => Unit): StreamableHTTPTransportImpl = {
    val open = new AtomicBoolean(false)
    val keys = new ApiKeyProvider {
      def current(): Result[ApiKey] = {
        if (open.get) onClose()
        Right(ApiKey("k"))
      }
    }
    val transport = new StreamableHTTPTransportImpl(url, "http", 10.seconds, MCPHttpOptions().withApiKey(keys))
    transport.sendRequest(list.copy(method = "initialize")).isRight shouldBe true
    open.set(true)
    transport
  }

  it should "end its session on an interrupted thread whose key has to be fetched" in withSessionServer {
    (server, url) =>
      val transport = withSession(url, () => Thread.sleep(20)) // throws if the thread is still interrupted
      val kept      = new AtomicBoolean(false)
      Thread
        .ofVirtual()
        .start { () =>
          Thread.currentThread().interrupt()
          transport.close()
          kept.set(Thread.currentThread().isInterrupted)
        }
        .join(8000)
      kept.get shouldBe true
      eventually(server.sessions.asScala shouldBe empty)
  }

  it should "end its session when it is closed again before the first close has sent the end" in withSessionServer {
    (server, url) =>
      val again = new AtomicBoolean(false)
      lazy val transport: StreamableHTTPTransportImpl = withSession(
        url,
        () => if (again.compareAndSet(false, true)) Thread.ofVirtual().start(() => transport.close()).join(3000): Unit
      )
      transport.close()
      again.get shouldBe true
      eventually(server.sessions.asScala shouldBe empty)
  }

  it should "close, and keep the interrupt, when an interrupt ends the wait for its key" in withSessionServer {
    (_, url) =>
      val transport = withSession(url, () => throw new InterruptedException("no key"))
      val kept      = new AtomicBoolean(false)
      Thread
        .ofVirtual()
        .start { () =>
          transport.close() // a throw would skip the next line, as it would have skipped closing the HTTP client
          kept.set(Thread.currentThread().isInterrupted)
        }
        .join(8000)
      kept.get shouldBe true
  }
}
