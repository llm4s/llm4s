package org.llm4s.mcp

import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/**
 * A tool whose handler throws is answered as failed on every HTTP transport, at once: the client never waits out its
 * timeout for a call that has already failed. (Stdio: [[MCPStdioServerSpec]].)
 */
class MCPToolThrowsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private var server: MCPServer = _
  private var base: String      = _

  override def beforeAll(): Unit = {
    val boom = ToolBuilder[String]("boom", "Throws", Schema.`object`[Map[String, Any]]("None"))
      .withHandler(_ => throw new java.io.IOException("disk on fire"))
      .build()
      .fold(e => fail(e.formatted), identity)
    server = new MCPServer(MCPServerOptions(0, "/mcp", "ThrowingServer", "1.0.0"), Seq(boom))
    server.start().fold(e => throw e, _ => ())
    base = s"http://127.0.0.1:${server.boundPort}/mcp"
  }

  override def afterAll(): Unit = if (server != null) server.stop()

  private def callBoom(client: MCPClientImpl): (Either[ToolCallError, ujson.Value], FiniteDuration) =
    try {
      val boom  = client.getTools().fold(e => fail(e.formatted), _.find(_.name == "boom").get)
      val start = System.nanoTime()
      val r     = boom.execute(ujson.Obj())
      r -> (System.nanoTime() - start).nanos
    } finally client.close()

  "A throwing tool over HTTP+SSE" should "be answered as failed, not left to time out" in {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("throws-sse", base, 30.seconds))
    client.transport = Some(new SSETransportImpl(s"$base/sse", "throws-sse", 30.seconds))
    val (result, elapsed) = callBoom(client)
    result.isLeft shouldBe true
    elapsed should be < 20.seconds
  }

  "A throwing tool over Streamable HTTP" should "be answered as failed, not left to time out" in {
    val (result, elapsed) = callBoom(new MCPClientImpl(MCPServerConfig.streamableHTTP("throws-http", base, 30.seconds)))
    result.isLeft shouldBe true
    elapsed should be < 20.seconds
  }
}
