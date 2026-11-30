package org.llm4s.mcp

import org.llm4s.error.{ CancelledError, SimpleError, TimeoutError }
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * When the client gives up on a call - it timed out, or its thread was interrupted - it sends
 * `notifications/cancelled` for the request (#3402), so the server can stop the tool. A scripted transport shows
 * which failures send one; an in-process [[MCPServer]] shows the tool is interrupted over each HTTP transport.
 */
class MCPClientCancelNotificationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val entered           = new java.util.concurrent.Semaphore(0)
  private val interrupted       = new java.util.concurrent.Semaphore(0)
  private val release           = new CountDownLatch(1)
  private var server: MCPServer = _
  private var base: String      = _

  // ---- which failures cancel, over a scripted transport

  private class Scripted(onCall: JsonRpcRequest => Result[JsonRpcResponse]) extends MCPTransportImpl {
    override val name: String = "scripted"
    val cancels               = new ConcurrentLinkedQueue[(String, String)]()
    val callIds               = new ConcurrentLinkedQueue[String]()
    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = request.method match {
      case "initialize" =>
        Right(JsonRpcResponse(id = request.id, result = Some(ujson.Obj("protocolVersion" -> "2025-06-18"))))
      case "tools/list" =>
        val tool = ujson.Obj("name" -> "slow", "inputSchema" -> ujson.Obj("type" -> "object"))
        Right(JsonRpcResponse(id = request.id, result = Some(ujson.Obj("tools" -> ujson.Arr(tool)))))
      case _ =>
        callIds.add(request.id)
        onCall(request)
    }
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = Right(())
    override def cancelRequest(requestId: String, reason: String): Unit = cancels.add(requestId -> reason): Unit
    override def close(): Unit                                          = ()
  }

  private def slowTool(transport: Scripted): ToolFunction[_] = {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("scripted", "http://127.0.0.1:1/mcp", 2.seconds))
    client.transport = Some(transport)
    client.getTools().fold(e => fail(e.formatted), _.head)
  }

  "MCPClientImpl" should "cancel a tools/call that timed out, naming its request id" in {
    val transport = new Scripted(_ => Left(TimeoutError("no reply", 2.seconds, "test")))
    slowTool(transport).execute(ujson.Obj()).isLeft shouldBe true

    val cancels = transport.cancels.asScala.toList
    cancels.map(_._1) shouldBe transport.callIds.asScala.toList
    cancels.head._2 should include("timed out")
  }

  it should "cancel a tools/call whose thread was interrupted, and leave the flag set" in {
    val transport = new Scripted(_ => { Thread.currentThread().interrupt(); Left(CancelledError("test")) })
    val tool      = slowTool(transport)
    try {
      tool.execute(ujson.Obj()).isLeft shouldBe true
      Thread.currentThread().isInterrupted shouldBe true
    } finally Thread.interrupted(): Unit

    transport.cancels.asScala.map(_._1).toList shouldBe transport.callIds.asScala.toList
  }

  it should "not cancel a call the server answered, even with an error" in {
    val transport = new Scripted(_ => Left(SimpleError("JSON-RPC Error -32602: bad arguments")))
    slowTool(transport).execute(ujson.Obj()).isLeft shouldBe true
    transport.cancels shouldBe empty
  }

  it should "never cancel initialize" in {
    val transport = new Scripted(_ => Right(JsonRpcResponse(id = "x", result = Some(ujson.Obj())))) {
      override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] =
        Left(TimeoutError("no reply", 2.seconds, "test"))
    }
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("scripted", "http://127.0.0.1:1/mcp", 2.seconds))
    client.transport = Some(transport)
    client.initialize().isLeft shouldBe true
    transport.cancels shouldBe empty
  }

  "MCPTransportImpl.cancelledNotification" should "carry the request id and the reason" in {
    val n = MCPTransportImpl.cancelledNotification("7", "gave up")
    n.method shouldBe "notifications/cancelled"
    n.params shouldBe Some(ujson.Obj("requestId" -> "7", "reason" -> "gave up"))
  }

  // ---- end to end: the server's tool is interrupted

  override def beforeAll(): Unit = {
    val noArgs = Schema.`object`[Map[String, Any]]("No parameters")
    val stall = ToolBuilder[String]("stall", "Blocks until interrupted", noArgs)
      .withHandler { _ =>
        entered.release()
        CancelledError.catchInterrupt(release.await(60, TimeUnit.SECONDS)) match {
          case Left(_)  => interrupted.release(); Left(ToolHandlerError.failed("interrupted"))
          case Right(_) => Right("released")
        }
      }
      .build()
      .fold(e => fail(e.formatted), identity)
    server = new MCPServer(MCPServerOptions(0, "/mcp", "CancelServer", "1.0.0"), Seq(stall))
    server.start().fold(e => throw e, _ => ())
    base = s"http://127.0.0.1:${server.boundPort}/mcp"
  }

  override def afterAll(): Unit = {
    release.countDown()
    if (server != null) server.stop()
  }

  private def stallOver(client: MCPClientImpl): ToolFunction[_] = {
    // a call before this one may have left permits: each case counts only its own call
    entered.drainPermits(): Unit
    interrupted.drainPermits(): Unit
    client.getTools().fold(e => fail(e.formatted), _.find(_.name == "stall").getOrElse(fail("no stall tool")))
  }

  private def awaitInterrupted(): Unit =
    withClue("the server's tool was never interrupted: ") {
      interrupted.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
    }

  "A timed-out call over Streamable HTTP" should "interrupt the tool on the server" in {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("cancel-http", base, 1.second))
    try {
      val result = stallOver(client).execute(ujson.Obj())
      result.left.map(_.message).swap.getOrElse("") should include("timed out")
      awaitInterrupted()
    } finally client.close()
  }

  "An interrupted call over Streamable HTTP" should "interrupt the tool on the server" in {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("cancel-interrupt", base, 30.seconds))
    try {
      val stall  = stallOver(client)
      val caller = Thread.ofVirtual().start(() => stall.execute(ujson.Obj()): Unit)
      entered.tryAcquire(15, TimeUnit.SECONDS) shouldBe true
      caller.interrupt()
      caller.join(15000)
      awaitInterrupted()
    } finally client.close()
  }

  "A timed-out call over HTTP+SSE" should "interrupt the tool on the server" in {
    val client = new MCPClientImpl(MCPServerConfig.streamableHTTP("cancel-sse", base, 1.second))
    client.transport = Some(new SSETransportImpl(s"$base/sse", "cancel-sse", 1.second))
    try {
      val result = stallOver(client).execute(ujson.Obj())
      result.isLeft shouldBe true
      awaitInterrupted()
    } finally client.close()
  }
}
