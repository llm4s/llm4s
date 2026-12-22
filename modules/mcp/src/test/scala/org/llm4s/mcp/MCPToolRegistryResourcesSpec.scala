package org.llm4s.mcp

import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * A server's resources and prompts through the registry (#3082), by the server's name: asked of the client the registry
 * holds for its tools, not of a second one, beside a tool refresh, and with no connection left open behind it. The
 * clients are stubs.
 */
class MCPToolRegistryResourcesSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  private val row = MCPResource("db://rows/1", "row 1", None, None, None, None)

  /** Connects when it is asked anything, a closed one again too, as `MCPClientImpl` does. */
  private class Stub(whileReading: () => Unit = () => (), whileListing: () => Unit = () => ()) extends MCPClient {
    val open                       = new AtomicBoolean(false)
    val asked                      = new ConcurrentLinkedQueue[String]()
    private def ask(what: String)  = { open.set(true); asked.add(what): Unit }
    def initialize(): Result[Unit] = { ask("initialize"); Right(()) }
    def getTools(): Result[Seq[ToolFunction[?]]] = {
      ask("tools")
      whileListing()
      Right(Seq.empty)
    }
    override def listResources(): Result[Seq[MCPResource]]                 = { ask("resources"); Right(Seq(row)) }
    override def listResourceTemplates(): Result[Seq[MCPResourceTemplate]] = { ask("templates"); Right(Seq.empty) }
    override def readResource(uri: String): Result[Seq[MCPResourceContents]] = {
      whileReading()
      ask(s"read $uri")
      Right(Seq(MCPResourceContents.Text(uri, None, "one")))
    }
    override def listPrompts(): Result[Seq[MCPPrompt]] = { ask("prompts"); Right(Seq.empty) }
    override def getPrompt(name: String, arguments: Map[String, String]): Result[MCPPromptResult] = {
      ask(s"prompt $name $arguments")
      Right(MCPPromptResult(None, Seq.empty))
    }
    def close(): Unit = open.set(false)
  }

  private def config(name: String): MCPServerConfig = MCPServerConfig.stdio(name, Seq("echo", "noop"))

  // `created` is a parameter: the registry may ask for a client while it is being built, before a field would be set
  private class Registry(clients: Map[String, () => MCPClient], val created: AtomicInteger = new AtomicInteger())
      extends MCPToolRegistry(clients.keys.toSeq.sorted.map(config), Seq.empty, 1.minute, initializeOnStartup = false) {
    override private[mcp] def createMCPClient(server: MCPServerConfig): MCPClient = {
      created.incrementAndGet(): Unit
      clients(server.name)()
    }
  }

  "The registry" should "ask the named server, through the client it holds for that server's tools" in {
    val files    = new Stub()
    val rows     = new Stub()
    val registry = new Registry(Map("files" -> (() => files), "rows" -> (() => rows)))
    registry.refreshCache()

    registry.listResources("rows").value shouldBe Seq(row)
    registry.listResourceTemplates("rows").value shouldBe Seq.empty
    registry.readResource("rows", "db://rows/1").value shouldBe Seq(
      MCPResourceContents.Text("db://rows/1", None, "one")
    )
    registry.listPrompts("rows").value shouldBe Seq.empty
    registry.getPrompt("rows", "review", Map("code" -> "x")).value.messages shouldBe Seq.empty

    rows.asked.asScala.toVector shouldBe
      Vector("tools", "resources", "templates", "read db://rows/1", "prompts", "prompt review Map(code -> x)")
    files.asked.asScala.toVector shouldBe Vector("tools")
    registry.created.get shouldBe 2
  }

  it should "refuse a name it has no server for, naming it and those it has" in {
    val registry = new Registry(Map("files" -> (() => new Stub()), "rows" -> (() => new Stub())))

    val message = registry.listResources("row").left.value.message
    message should include("'row'")
    message should include("files, rows")
    registry.created.get shouldBe 0
  }

  it should "return the failure to build a server's client, not throw it" in {
    val registry = new Registry(Map("files" -> (() => throw new IllegalStateException("no such command"))))

    registry.readResource("files", "file:///a").left.value.message should include("no such command")
  }

  it should "leave no connection open when the client is replaced or closed while it reads" in {
    val self     = new AtomicReference[Registry]()
    val stub     = new Stub(whileReading = () => self.get.closeMCPClients())
    val registry = new Registry(Map("files" -> (() => stub)))
    self.set(registry)

    // the registry lets go of the client, and closes it, part-way through; asked on, the client connects again
    registry.readResource("files", "file:///a").value should have size 1
    stub.asked.asScala.toVector should contain("read file:///a")
    stub.open.get shouldBe false
  }

  it should "keep the connection of a client it still holds" in {
    val stub     = new Stub()
    val registry = new Registry(Map("files" -> (() => stub)))

    registry.readResource("files", "file:///a").value should have size 1
    stub.open.get shouldBe true
  }

  it should "read while the server's tools are being listed, not after" in {
    val listing  = new CountDownLatch(1)
    val finish   = new CountDownLatch(1)
    val stub     = new Stub(whileListing = () => { listing.countDown(); finish.await(30, TimeUnit.SECONDS): Unit })
    val registry = new Registry(Map("files" -> (() => stub)))
    val refresh  = Thread.ofVirtual().start(() => registry.refreshCache())

    Using.resource(new AutoCloseable { def close(): Unit = finish.countDown() }) { _ =>
      listing.await(10, TimeUnit.SECONDS) shouldBe true
      val read = new AtomicReference[Option[Result[Seq[MCPResourceContents]]]](None)
      Thread.ofVirtual().start(() => read.set(Some(registry.readResource("files", "file:///a")))): Unit
      eventually(read.get.map(_.isRight) shouldBe Some(true))
      refresh.isAlive shouldBe true
    }
    refresh.join(10000)
  }
}
