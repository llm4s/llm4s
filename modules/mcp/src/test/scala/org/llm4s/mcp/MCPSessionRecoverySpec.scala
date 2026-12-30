package org.llm4s.mcp

import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.CancelledError
import org.llm4s.testkit.LocalProviderTestServer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ CompletableFuture, CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * A lost MCP session, or a restarted server, is recovered (#3072): the client runs the handshake again and retries
 * the call once, but only a call the server provably did not run (refused with 404 for its session, or never sent
 * to a stdio process that had died); and a tool an agent took from a registry follows the registry's reconnect.
 */
class MCPSessionRecoverySpec extends AnyFlatSpec with Matchers {

  // the results of a server that has one tool, `echo`
  private val Agreed = """{"protocolVersion":"2024-11-05","capabilities":{"tools":{}}}"""
  private val Listing =
    """{"tools":[{"name":"echo","description":"e","inputSchema":{"type":"object","properties":{}}}]}"""
  private val Pong = """{"content":[{"type":"text","text":"pong"}]}"""

  /** A Streamable HTTP server that issues a new session on each initialize and answers 404 for any other. */
  final private class SessionServer {
    val sessions     = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
    val initializes  = new AtomicInteger(0)
    val calls        = new AtomicInteger(0)
    val alwaysExpire = new AtomicBoolean(false)
    // when set, refused tool calls are held until two have arrived, so both lose the session at once
    val holdRefused = new AtomicBoolean(false)
    val refused     = new CountDownLatch(2)
    // when set, a handshake is answered with a 500, as by a server that has stopped answering; it is still counted
    val failInitialize = new AtomicBoolean(false)
    // when set, a handshake is answered with a JSON-RPC error, which HTTP carries with a 200, and opens no session
    val refuseInitialize = new AtomicBoolean(false)
    // when set, a handshake is held, once `initializeStarted` has counted down, until `releaseInitialize` does
    val holdInitialize    = new AtomicBoolean(false)
    val initializeStarted = new CountDownLatch(1)
    val releaseInitialize = new CountDownLatch(1)

    def handle(exchange: HttpExchange): Unit = {
      val body    = ujson.read(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      val session = Option(exchange.getRequestHeaders.getFirst("mcp-session-id"))
      def reply(result: ujson.Value): Unit =
        LocalProviderTestServer.sendJsonResponse(
          exchange,
          200,
          ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> body("id"), "result" -> result))
        )
      body("method").str match {
        case "initialize" =>
          val id = s"s${initializes.incrementAndGet()}"
          if (holdInitialize.get) {
            initializeStarted.countDown()
            releaseInitialize.await(10, TimeUnit.SECONDS): Unit
          }
          if (failInitialize.get) {
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
          } else if (refuseInitialize.get) {
            val error = ujson.Obj("code" -> -32603, "message" -> "Still starting")
            LocalProviderTestServer.sendJsonResponse(
              exchange,
              200,
              ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> body("id"), "error" -> error))
            )
          } else {
            if (!alwaysExpire.get) sessions.add(id): Unit
            exchange.getResponseHeaders.set("mcp-session-id", id)
            reply(
              ujson.Obj(
                "protocolVersion" -> "2025-06-18",
                "capabilities"    -> ujson.Obj("tools" -> ujson.Obj()),
                "serverInfo"      -> ujson.Obj("name" -> "sessions", "version" -> "1")
              )
            )
          }
        case method if !session.exists(sessions.contains) =>
          if (method == "tools/call" && holdRefused.get) {
            refused.countDown()
            refused.await(5, TimeUnit.SECONDS): Unit
          }
          exchange.sendResponseHeaders(404, -1)
          exchange.close()
        case _ if !body.obj.contains("id") =>
          exchange.sendResponseHeaders(202, -1)
          exchange.close()
        case "tools/list" =>
          reply(
            ujson.Obj(
              "tools" -> ujson.Arr(
                ujson.Obj(
                  "name"        -> "echo",
                  "description" -> "echoes",
                  "inputSchema" -> ujson.Obj("type" -> "object", "properties" -> ujson.Obj())
                )
              )
            )
          )
        case "tools/call" =>
          calls.incrementAndGet(): Unit
          reply(ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> "pong"))))
        case _ => reply(ujson.Obj())
      }
    }
  }

  private def withSessionServer(body: (SessionServer, String) => Unit): Unit = {
    val server = new SessionServer
    LocalProviderTestServer.withServer("/")(server.handle)(url => body(server, url))
  }

  "MCPClientImpl" should "start a new session and retry a call its expired session refused, once" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      try {
        val echo = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        val before = server.initializes.get

        server.sessions.clear() // the server expires every session, as a restart does
        echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))

        server.initializes.get shouldBe before + 1
        server.calls.get shouldBe 2 // the refused call never ran; its retry is the only second run
        client.getTools().map(_.map(_.name)) shouldBe Right(Seq("echo"))
      } finally client.close()
    }

  it should "share one new session between concurrent calls that lose the old one" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      val pool   = Executors.newVirtualThreadPerTaskExecutor()
      try {
        val echo   = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        val before = server.initializes.get
        server.holdRefused.set(true)
        server.sessions.clear()

        val calls   = Seq.fill(2)(CompletableFuture.supplyAsync(() => echo.execute(ujson.Obj()), pool))
        val results = calls.map(_.get(30, TimeUnit.SECONDS))

        results shouldBe Seq.fill(2)(Right(ujson.Str("pong")))
        server.initializes.get shouldBe before + 1
      } finally {
        pool.shutdownNow(): Unit
        client.close()
      }
    }

  it should "share a failed handshake between concurrent calls that lose the session, after one attempt" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      val pool   = Executors.newVirtualThreadPerTaskExecutor()
      try {
        val echo   = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        val before = server.initializes.get
        server.holdRefused.set(true)
        server.failInitialize.set(true)
        server.sessions.clear()

        val calls   = Seq.fill(2)(CompletableFuture.supplyAsync(() => echo.execute(ujson.Obj()), pool))
        val results = calls.map(_.get(30, TimeUnit.SECONDS))

        results.map(_.isLeft) shouldBe Seq(true, true)
        server.initializes.get shouldBe before + 1 // one failed attempt, not one for each call that lost the session
        server.calls.get shouldBe 0
      } finally {
        pool.shutdownNow(): Unit
        client.close()
      }
    }

  it should "let a call that waits for another call's handshake be interrupted" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      val pool   = Executors.newVirtualThreadPerTaskExecutor()
      try {
        val echo = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        server.holdInitialize.set(true)
        server.sessions.clear()

        // the first call loses the session and runs a handshake that the server holds, with the session lock taken
        val first = CompletableFuture.supplyAsync(() => echo.execute(ujson.Obj()), pool)
        server.initializeStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // the second call waits for that lock
        val cancelled   = new AtomicBoolean(false)
        val flagStaysUp = new AtomicBoolean(false)
        val second = new Thread(() => {
          cancelled.set(client.getTools() match {
            case Left(_: CancelledError) => true
            case _                       => false
          })
          flagStaysUp.set(Thread.currentThread().isInterrupted)
        })
        second.start()
        val deadline = System.nanoTime() + 5.seconds.toNanos
        while (second.getState != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(10)
        second.getState shouldBe Thread.State.WAITING

        second.interrupt()
        second.join(5000)

        // it was cancelled at once, while the handshake was still held
        second.isAlive shouldBe false
        server.releaseInitialize.getCount shouldBe 1
        cancelled.get shouldBe true
        flagStaysUp.get shouldBe true

        server.releaseInitialize.countDown()
        first.get(30, TimeUnit.SECONDS) shouldBe Right(ujson.Str("pong"))
      } finally {
        server.releaseInitialize.countDown()
        pool.shutdownNow(): Unit
        client.close()
      }
    }

  it should "give up after one new session when the server refuses that one too" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      try {
        val echo   = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        val before = server.initializes.get
        server.alwaysExpire.set(true)
        server.sessions.clear()

        echo.execute(ujson.Obj()).isLeft shouldBe true
        server.initializes.get shouldBe before + 1
        server.calls.get shouldBe 0
      } finally client.close()
    }

  it should "run the handshake with a stdio server that was restarted, before sending it the call" in {
    val pidFile = Files.createTempFile("llm4s-mcp-pid", ".txt")
    val command = StdioTestServers.command(
      "--ready",
      "--require-init",
      s"--pidfile=$pidFile",
      StdioTestServers.reply(
        "initialize",
        """{"jsonrpc":"2.0","id":"$id","result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"s","version":"1"}}}"""
      ),
      StdioTestServers.reply(
        "tools/list",
        """{"jsonrpc":"2.0","id":"$id","result":{"tools":[{"name":"echo","description":"echoes","inputSchema":{"type":"object","properties":{}}}]}}"""
      ),
      StdioTestServers.reply(
        "tools/call",
        """{"jsonrpc":"2.0","id":"$id","result":{"content":[{"type":"text","text":"pong"}]}}"""
      )
    )
    val client = new MCPClientImpl(MCPServerConfig.stdio("restarting", command, 10.seconds))
    try {
      val echo = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
      echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))

      val first = Files.readString(pidFile).trim.toLong
      ProcessHandle.of(first).ifPresent { process =>
        process.destroyForcibly(): Unit
        process.onExit().get(10, TimeUnit.SECONDS): Unit
      }

      echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      Files.readString(pidFile).trim.toLong should not be first
    } finally {
      client.close()
      Files.deleteIfExists(pidFile): Unit
    }
  }

  // ---- a handshake for a new session that fails: the next call runs it again, and is sent only after it (#4433)

  /** A stdio server with the tool `echo`, which refuses `initialize` for as long as the file `starting` exists. */
  final private class RefusingStdioServer extends AutoCloseable {
    private val dir     = Files.createTempDirectory("llm4s-mcp-refused")
    private val pidFile = dir.resolve("pid")
    private val record  = dir.resolve("record")
    val starting: Path  = dir.resolve("starting")
    private val command = StdioTestServers.command(
      "--require-init",
      s"--pidfile=$pidFile",
      s"--record=$record",
      s"--fail-init-while=$starting",
      StdioTestServers.reply("initialize", s"""{"jsonrpc":"2.0","id":"$$id","result":$Agreed}"""),
      StdioTestServers.reply("tools/list", s"""{"jsonrpc":"2.0","id":"$$id","result":$Listing}"""),
      StdioTestServers.reply("tools/call", s"""{"jsonrpc":"2.0","id":"$$id","result":$Pong}""")
    )
    val client = new MCPClientImpl(MCPServerConfig.stdio("refusing", command, 10.seconds))

    def kill(): Unit =
      ProcessHandle.of(Files.readString(pidFile).trim.toLong).ifPresent { process =>
        process.destroyForcibly(): Unit
        process.onExit().get(10, TimeUnit.SECONDS): Unit
      }

    /** The methods of the messages that the last process has read. */
    def lastProcessSaw: Seq[String] = {
      val seen = Files.readAllLines(record).asScala.toSeq
      methods(seen.drop(seen.lastIndexOf("started") + 1).map(ujson.read(_)))
    }

    override def close(): Unit = {
      client.close()
      Seq(pidFile, record, starting, dir).foreach(Files.deleteIfExists)
    }
  }

  it should "run the handshake again before the next call when a stdio server refused it" in
    Using.resource(new RefusingStdioServer) { server =>
      val echo = server.client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
      Files.createFile(server.starting)
      server.kill()
      echo.execute(ujson.Obj()).isLeft shouldBe true

      Files.delete(server.starting)
      echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      server.lastProcessSaw shouldBe Seq("initialize", "initialize", "notifications/initialized", "tools/call")
    }

  it should "run the handshake again before the next call when a stdio server refused initialize() after a close" in
    Using.resource(new RefusingStdioServer) { server =>
      val echo = server.client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
      server.client.close()
      Files.createFile(server.starting)
      server.client.initialize().isLeft shouldBe true

      Files.delete(server.starting)
      echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
      server.lastProcessSaw shouldBe Seq("initialize", "initialize", "notifications/initialized", "tools/call")
    }

  Seq(
    "refused it"                 -> Some("error" -> ujson.Obj("code" -> -32603, "message" -> "Still starting")),
    "did not answer it in time"  -> None,
    "named no version answering" -> Some("result" -> ujson.Obj())
  ).foreach { case (how, answer) =>
    it should s"run the handshake again before the next call when an HTTP+SSE server $how" in {
      @volatile var handshake: Option[(String, ujson.Value)] = Some("result" -> ujson.read(Agreed))
      val server = new LegacySseServer(onPost = { body =>
        val reply = body("method").str match {
          case "initialize" => handshake
          case "tools/list" => Some("result" -> ujson.read(Listing))
          case "tools/call" => Some("result" -> ujson.read(Pong))
          case _            => None
        }
        202 -> reply.fold("") { case (key, value) =>
          LegacySseServer.message(ujson.Obj("jsonrpc" -> "2.0", "id" -> body("id"), key -> value).render())
        }
      })
      val client = new MCPClientImpl(MCPServerConfig.sse("refusing", server.url, 1.second))
      try {
        val echo   = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        val agreed = handshake
        handshake = answer
        server.dropStreams()
        val deadline = System.nanoTime() + 5.seconds.toNanos
        while (client.transport.exists(streamOpen) && System.nanoTime() < deadline) Thread.sleep(10)
        echo.execute(ujson.Obj()).isLeft shouldBe true

        handshake = agreed
        server.posted.clear()
        echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        methods(server.posted.asScala.toSeq) shouldBe Seq("initialize", "notifications/initialized", "tools/call")
      } finally {
        client.close()
        server.close()
      }
    }
  }

  it should "run the handshake again before the next call when a Streamable HTTP server refused it" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      try {
        val echo   = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        val before = server.initializes.get
        server.refuseInitialize.set(true)
        server.sessions.clear()
        echo.execute(ujson.Obj()).isLeft shouldBe true

        server.refuseInitialize.set(false)
        echo.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.initializes.get shouldBe before + 2
        server.calls.get shouldBe 1
      } finally client.close()
    }

  private def methods(messages: Seq[ujson.Value]): Seq[String] = messages.map(_("method").str)

  private def streamOpen(transport: MCPTransportImpl): Boolean = transport match {
    case sse: SSETransportImpl => sse.streamOpen
    case other                 => fail(s"expected HTTP+SSE, got $other")
  }

  "Concurrent calls after a failed handshake" should "share the new one" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      val pool   = Executors.newVirtualThreadPerTaskExecutor()
      try {
        val echo = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        server.refuseInitialize.set(true)
        server.sessions.clear()
        echo.execute(ujson.Obj()).isLeft shouldBe true
        val before = server.initializes.get

        server.refuseInitialize.set(false)
        server.holdInitialize.set(true)
        val calls = Seq.fill(4)(CompletableFuture.supplyAsync(() => echo.execute(ujson.Obj()), pool))
        server.initializeStarted.await(5, TimeUnit.SECONDS) shouldBe true
        server.releaseInitialize.countDown()

        calls.map(_.get(30, TimeUnit.SECONDS)) shouldBe Seq.fill(4)(Right(ujson.Str("pong")))
        server.initializes.get shouldBe before + 1
      } finally {
        server.releaseInitialize.countDown()
        pool.shutdownNow(): Unit
        client.close()
      }
    }

  it should "share one that fails too, and not each run their own" in
    withSessionServer { (server, url) =>
      val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds))
      try {
        val echo = client.getTools().toOption.flatMap(_.find(_.name == "echo")).get
        server.refuseInitialize.set(true)
        server.sessions.clear()
        echo.execute(ujson.Obj()).isLeft shouldBe true
        val before = server.initializes.get

        server.holdInitialize.set(true)
        val failed = new AtomicInteger(0)
        val callers = Seq.fill(10)(Thread.ofPlatform().start { () =>
          if (echo.execute(ujson.Obj()).isLeft) failed.incrementAndGet(): Unit
        })
        server.initializeStarted.await(5, TimeUnit.SECONDS) shouldBe true
        // one call runs the handshake; the others are to wait for it before it fails
        def waiting  = callers.count(_.getStackTrace.exists(_.getMethodName == "lockInterruptibly"))
        val deadline = System.nanoTime() + 5.seconds.toNanos
        while (waiting < 9 && System.nanoTime() < deadline) Thread.sleep(10)
        waiting shouldBe 9
        server.releaseInitialize.countDown()

        callers.foreach(_.join(30000))
        failed.get shouldBe 10
        server.initializes.get shouldBe before + 1
      } finally {
        server.releaseInitialize.countDown()
        client.close()
      }
    }

  "A tool taken from MCPToolRegistry" should "follow the registry's reconnect after its client was closed" in
    withSessionServer { (server, url) =>
      val registry = new MCPToolRegistry(
        Seq(MCPServerConfig.streamableHTTP("sessions", url, 10.seconds)),
        initializeOnStartup = false
      )
      try {
        // what AgentBuilder.withTools(registry) does: take the tools once, when the agent is built
        val held = registry.tools.find(_.name == "echo").get
        held.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))

        registry.closeMCPClients() // as the registry does to a client whose refresh failed
        held.execute(ujson.Obj()) shouldBe Right(ujson.Str("pong"))
        server.calls.get shouldBe 2
      } finally registry.close()
    }
}
