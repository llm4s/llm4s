package org.llm4s.mcp

import org.llm4s.http.Llm4sHttpClient
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }

import java.nio.file.{ Files, Path }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * A closed transport stays closed (#3082): a message sent on it afterwards is refused, and starts no server process
 * nobody would stop. The registry closes a client while a read may still run on it, so the read's next message is such
 * a message. The servers are real processes; the moment of the close is not left to timing.
 */
class MCPClosedTransportSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  private def withPidFile[A](body: Path => A): A = {
    val file = Files.createTempFile("llm4s-mcp-closed", ".pid")
    Using.resource(new AutoCloseable {
      def close(): Unit = {
        // whatever the test found, leave no server behind it
        pidIn(file).flatMap(running).foreach(_.destroyForcibly())
        Files.deleteIfExists(file): Unit
      }
    })(_ => body(file))
  }

  private def pidIn(file: Path): Option[Long] =
    Option.when(Files.exists(file))(Files.readString(file).trim).filter(_.nonEmpty).map(_.toLong)

  /** The process, when this JVM started it and it still runs: never one that was given the same id since. */
  private def running(pid: Long): Option[ProcessHandle] =
    ProcessHandle.current().descendants().iterator().asScala.find(p => p.pid == pid && p.isAlive)

  /** The last server started, which wrote its process id to `file`, has ended. */
  private def ended(file: Path) = eventually(pidIn(file).flatMap(running) shouldBe None)

  /** Declares resources, lists its tools with `tools`, and has one resource. */
  private def server(pidFile: Path, tools: String): Seq[String] =
    StdioTestServers.command(
      s"--pidfile=$pidFile",
      StdioTestServers.reply(
        "initialize",
        """{"jsonrpc":"2.0","id":"$id","result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{},"resources":{}},"serverInfo":{"name":"s","version":"1"}}}"""
      ),
      StdioTestServers.reply("tools/list", tools),
      StdioTestServers.reply(
        "resources/read",
        """{"jsonrpc":"2.0","id":"$id","result":{"contents":[{"uri":"file:///a","text":"one"}]}}"""
      )
    )

  private val noTools  = """{"jsonrpc":"2.0","id":"$id","result":{"tools":[]}}"""
  private val toolsErr = """{"jsonrpc":"2.0","id":"$id","error":{"code":-32603,"message":"no tools today"}}"""

  /** The real stdio transport, with `meanwhile` run just before a `resources/read` goes out. */
  private class Interrupted(real: MCPTransportImpl, meanwhile: () => Unit) extends MCPTransportImpl {
    private val once          = new AtomicBoolean(false)
    override def name: String = "interrupted"
    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
      if (request.method == "resources/read" && once.compareAndSet(false, true)) meanwhile()
      real.sendRequest(request)
    }
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = real.sendNotification(notification)
    override def close(): Unit                                                     = real.close()
  }

  private class Registry(config: MCPServerConfig, meanwhile: AtomicReference[() => Unit])
      extends MCPToolRegistry(Seq(config), Seq.empty, 1.minute, initializeOnStartup = false) {
    override private[mcp] def clientWith(server: MCPServerConfig, pins: MCPClientImpl.ToolPins): MCPClient = {
      val client = new MCPClientImpl(server, pins)
      server.transport match {
        case stdio: StdioTransport =>
          client.transport = Some(
            new Interrupted(StdioTransportImpl.of(stdio, server.timeout), () => meanwhile.get()())
          )
        case other => fail(s"a stdio server expected, got $other")
      }
      client
    }
  }

  private def readWhile(tools: String)(meanwhile: MCPToolRegistry => Unit): Unit = withPidFile { pidFile =>
    val hook     = new AtomicReference[() => Unit](() => ())
    val registry = new Registry(MCPServerConfig.stdio("files", server(pidFile, tools), 10.seconds), hook)
    hook.set(() => meanwhile(registry))

    registry.readResource("files", "file:///a").left.value.message should include("closed")
    ended(pidFile)
  }

  "A registry closed while a resource is read" should "leave no server process behind" in
    readWhile(noTools)(_.closeMCPClients())

  "A tool refresh that fails while a resource is read" should "leave no server process behind" in
    readWhile(toolsErr)(_.refreshCache())

  "A closed stdio transport" should "refuse a message, and start no server for it" in withPidFile { pidFile =>
    val transport = MCPServerConfig.stdio("files", server(pidFile, noTools), 10.seconds).transport match {
      case stdio: StdioTransport => StdioTransportImpl.of(stdio, 10.seconds)
      case other                 => fail(s"a stdio server expected, got $other")
    }
    val ping = JsonRpcRequest("2.0", "1", "tools/list", None)
    transport.sendRequest(ping).isRight shouldBe true
    val first = pidIn(pidFile)
    transport.close()

    transport.sendRequest(ping.copy(id = "2")).left.value.message should include("closed")
    transport.sendNotification(JsonRpcNotification("2.0", "notifications/initialized", None)).isLeft shouldBe true
    pidIn(pidFile) shouldBe first
    ended(pidFile)
  }

  "A closed HTTP+SSE transport" should "refuse a message, and open no stream for it, on an HTTP client it was given" in
    Using.resource(new LegacySseServer()) { server =>
      Using.resource(Llm4sHttpClient.create()) { http =>
        val transport =
          new SSETransportImpl(server.url, "legacy", 5.seconds, MCPHttpOptions().withHttpClient(http))
        val ping = JsonRpcRequest("2.0", "1", "tools/list", None)
        transport.sendRequest(ping).isRight shouldBe true
        transport.close()

        transport.sendRequest(ping.copy(id = "2")).left.value.message should include("closed")
        server.streamsOpened shouldBe 1
      }
    }

  "A client closed and used again" should "start a server of its own, as it always has" in withPidFile { pidFile =>
    val client = new MCPClientImpl(MCPServerConfig.stdio("files", server(pidFile, noTools), 10.seconds))
    Using.resource(new AutoCloseable { def close(): Unit = client.close() }) { _ =>
      client.readResource("file:///a").value should have size 1
      client.close()
      client.readResource("file:///a").value should have size 1
    }
    ended(pidFile)
  }
}
