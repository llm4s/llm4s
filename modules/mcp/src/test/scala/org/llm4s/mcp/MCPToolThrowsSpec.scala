package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import scala.concurrent.duration.*

/**
 * A tool whose handler throws is answered as failed on every HTTP transport, at once: the client never waits out its
 * timeout for a call that has already failed. (Stdio: [[MCPStdioServerSpec]].)
 */
class MCPToolThrowsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private var server: MCPServer = _
  private var base: String      = _

  private val serverLog = LoggerFactory.getLogger(classOf[MCPServer]).asInstanceOf[LBLogger]

  override def beforeAll(): Unit = {
    serverLog.setLevel(Level.OFF)
    server = new MCPServer(MCPServerOptions(0, "/mcp", "ThrowingServer", "1.0.0"), ThrowingTools.all)
    server.start().fold(e => throw e, _ => ())
    base = s"http://127.0.0.1:${server.boundPort}/mcp"
  }

  override def afterAll(): Unit = {
    if (server != null) server.stop()
    serverLog.setLevel(null)
  }

  private def overHttp(): MCPClientImpl =
    new MCPClientImpl(MCPServerConfig.streamableHTTP("throws-http", base, 30.seconds))

  private def overSse(): MCPClientImpl = {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("throws-sse", base, 30.seconds))
    client.transport = Some(new SSETransportImpl(s"$base/sse", "throws-sse", 30.seconds))
    client
  }

  Seq("Streamable HTTP" -> (() => overHttp()), "HTTP+SSE" -> (() => overSse())).foreach { case (transport, connect) =>
    def call(name: String): (Either[ToolCallError, ujson.Value], FiniteDuration) = {
      val client = connect()
      try {
        val tool  = client.getTools().fold(e => fail(e.formatted), _.find(_.name == name).get)
        val start = System.nanoTime()
        val r     = tool.execute(ujson.Obj())
        r -> (System.nanoTime() - start).nanos
      } finally client.close()
    }

    ThrowingTools.failing.foreach { tool =>
      s"A tool over $transport that ${tool.description}" should "be answered as failed, not left to time out" in {
        val (result, elapsed) = call(tool.name)
        result.isLeft shouldBe true
        elapsed should be < 20.seconds
        server.registeredCalls shouldBe 0
      }
    }

    s"A tool over $transport that leaves its thread interrupted" should "still have its result sent" in {
      call(ThrowingTools.interrupting.name)._1 shouldBe Right(ujson.Str("done"))
    }
  }
}

/** Tools that fail in the ways `Try` catches and in the ways it does not, for a spec of each transport. */
private[mcp] object ThrowingTools {

  private def tool(name: String, description: String)(run: => String): ToolFunction[String] =
    ToolBuilder[String](name, description, Schema.`object`[Map[String, Any]]("None"))
      .withHandler(_ => Right(run))
      .build()
      .fold(e => throw new IllegalStateException(e.formatted), identity)

  /** Each named for what it does, which its description says. */
  val failing: Seq[ToolFunction[String]] = Seq(
    tool("boom", "throws an exception")(throw new java.io.IOException("disk on fire")),
    tool("missing", "needs a class that is missing")(throw new NoClassDefFoundError("com/example/Driver")),
    tool("endless", "overflows the stack")(throw new StackOverflowError()),
    tool("stopped", "is interrupted")(throw new InterruptedException("stopped"))
  )

  val interrupting: ToolFunction[String] =
    tool("interrupting", "leaves its thread interrupted") { Thread.currentThread().interrupt(); "done" }

  val all: Seq[ToolFunction[String]] = failing :+ interrupting
}
