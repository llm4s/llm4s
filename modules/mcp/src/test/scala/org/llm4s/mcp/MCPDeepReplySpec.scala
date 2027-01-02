package org.llm4s.mcp

import com.sun.net.httpserver.HttpExchange
import org.llm4s.testkit.LocalProviderTestServer
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*
import scala.util.Using

/**
 * A server's reply nested more than [[BoundedJson.MaxDepth]] levels deep fails the call it answers, on every transport
 * (#4687), instead of throwing a `StackOverflowError` out of the client: decoding the reply, converting a tool's input
 * schema and rendering it each recursed once per level, and a `StackOverflowError` escapes `Try` and every `Result`.
 */
class MCPDeepReplySpec extends AnyFlatSpec with Matchers with EitherValues {

  /** Deeper than any stack here; stdio's is shallower, as its replies travel on the server's command line. */
  private val Deep      = 100000
  private val StdioDeep = 8000

  private def nested(n: Int): String = "[" * n + "]" * n

  private val Handshake =
    """{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"s","version":"1"}}"""

  /** A reply listing one tool, `echo`, whose input schema has a `default`: `depth` levels deep in all. */
  private def tools(depth: Int): String =
    s"""{"tools":[{"name":"echo","description":"echoes","inputSchema":{"type":"object","properties":""" +
      s"""{"x":{"type":"array","default":${nested(depth - 7)}}}}}]}"""

  private val Shallow = """{"tools":[{"name":"echo","description":"echoes","inputSchema":{"type":"object"}}]}"""

  /** A reply carrying a tool result with structured content: `depth` levels deep in all. */
  private def called(depth: Int): String =
    s"""{"content":[{"type":"text","text":"pong"}],"structuredContent":{"x":${nested(depth - 3)}}}"""

  private def reply(id: String, result: String): String = s"""{"jsonrpc":"2.0","id":"$id","result":$result}"""

  /** `body` on a thread with a 1 MB stack; what it threw, if it threw, as a value. */
  private def onSmallStack[A](body: => A): Either[Throwable, A] = {
    @volatile var out: Either[Throwable, A] = Left(new IllegalStateException("did not run"))
    val worker = new Thread(
      null,
      () =>
        out =
          try Right(body)
          catch { case e: Throwable => Left(e) },
      "mcp-deep-reply",
      1L << 20
    )
    worker.start()
    worker.join()
    out
  }

  private def value[A](result: Either[Throwable, A]): A = result.fold(e => fail(s"threw $e"), identity)

  private def withClient[A](config: MCPServerConfig)(body: MCPClientImpl => A): A = {
    val client = new MCPClientImpl(config)
    Using.resource(new AutoCloseable { def close(): Unit = client.close() })(_ => body(client))
  }

  /** The tools, and the result of calling `echo`, each read on a 1 MB stack. */
  private def listAndCall(
    client: MCPClientImpl
  ): (Result[Seq[ToolFunction[?]]], Option[Either[String, ujson.Value]]) = {
    val listed = value(onSmallStack(client.getTools()))
    val called = listed.toOption.flatMap(_.find(_.name == "echo")).map { tool =>
      value(onSmallStack(tool.execute(ujson.Obj()).left.map(_.message)))
    }
    (listed, called)
  }

  // ---- Streamable HTTP, answering in JSON or in an SSE stream

  /** A Streamable HTTP server answering `tools/list` with `listed` and `tools/call` with `result`, as `sse` says. */
  private def streamable(listed: String, result: String, sse: Boolean)(exchange: HttpExchange): Unit = {
    val body    = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
    val message = ujson.read(body)
    message.obj.get("id").map(_.str) match {
      case None =>
        exchange.sendResponseHeaders(202, -1)
        exchange.close()
      case Some(id) =>
        val answer = message("method").str match {
          case "initialize" => reply(id, Handshake)
          case "tools/list" => reply(id, listed)
          case _            => reply(id, result)
        }
        if (sse) LocalProviderTestServer.sendSseResponse(exchange, s"event: message\ndata: $answer\n\n")
        else LocalProviderTestServer.sendJsonResponse(exchange, 200, answer)
    }
  }

  private def overStreamable[A](listed: String, result: String, sse: Boolean)(body: MCPClientImpl => A): Unit =
    LocalProviderTestServer.withServer("/")(streamable(listed, result, sse)) { url =>
      withClient(MCPServerConfig.streamableHTTP("streamable", url, 10.seconds))(body)
    }

  "An MCP client over Streamable HTTP" should "refuse a tool list nested too deep in a JSON reply, not overflow" in
    overStreamable(tools(Deep), called(3), sse = false) { client =>
      val (listed, _) = listAndCall(client)
      listed.left.value.message should include(s"more than ${BoundedJson.MaxDepth} levels deep")
    }

  it should "refuse a tool list nested too deep in an SSE reply, not overflow" in
    overStreamable(tools(Deep), called(3), sse = true) { client =>
      val (listed, _) = listAndCall(client)
      listed.left.value.message should include(s"more than ${BoundedJson.MaxDepth} levels deep")
    }

  it should "fail a tool call whose result is nested too deep, in JSON and in SSE" in {
    Seq(false, true).foreach { sse =>
      overStreamable(Shallow, called(Deep), sse) { client =>
        val (listed, called) = listAndCall(client)
        listed.value.map(_.name) shouldBe Seq("echo")
        called.getOrElse(fail("no echo tool")).left.value should include("levels deep")
      }
    }
  }

  it should "read a reply exactly as deep as the limit" in
    overStreamable(tools(BoundedJson.MaxDepth), called(BoundedJson.MaxDepth), sse = false) { client =>
      val (listed, called) = listAndCall(client)
      listed.value.map(_.name) shouldBe Seq("echo")
      called.getOrElse(fail("no echo tool")).isRight shouldBe true
    }

  // ---- HTTP+SSE

  private def legacy(listed: String, result: String) = new LegacySseServer(onPost =
    body =>
      202 -> body.obj.get("id").fold("") { id =>
        val answer = body("method").str match {
          case "initialize" => Handshake
          case "tools/list" => listed
          case _            => result
        }
        LegacySseServer.message(reply(id.str, answer))
      }
  )

  "An MCP client over HTTP+SSE" should "refuse a tool list nested too deep, and fail the call at once" in
    Using.resource(legacy(tools(Deep), called(3))) { server =>
      withClient(MCPServerConfig.sse("sse", server.url, 10.seconds)) { client =>
        val started     = System.nanoTime()
        val (listed, _) = listAndCall(client)
        listed.left.value.message should include(s"more than ${BoundedJson.MaxDepth} levels deep")
        // failed as the reply arrived, not after waiting out the timeout for a reply the reader dropped
        (System.nanoTime() - started).nanos should be < 8.seconds
      }
    }

  it should "fail a tool call whose result is nested too deep, and read one as deep as the limit" in {
    Using.resource(legacy(Shallow, called(Deep))) { server =>
      withClient(MCPServerConfig.sse("sse", server.url, 10.seconds)) { client =>
        listAndCall(client)._2.getOrElse(fail("no echo tool")).left.value should include("levels deep")
      }
    }
    Using.resource(legacy(tools(BoundedJson.MaxDepth), called(BoundedJson.MaxDepth))) { server =>
      withClient(MCPServerConfig.sse("sse", server.url, 10.seconds)) { client =>
        listAndCall(client)._2.getOrElse(fail("no echo tool")).isRight shouldBe true
      }
    }
  }

  // ---- stdio

  private def stdio(listed: String, result: String): MCPServerConfig =
    MCPServerConfig.stdio(
      "stdio",
      StdioTestServers.command(
        StdioTestServers.reply("initialize", reply("$id", Handshake)),
        StdioTestServers.reply("tools/list", reply("$id", listed)),
        StdioTestServers.reply("tools/call", reply("$id", result))
      ),
      10.seconds
    )

  "An MCP client over stdio" should "refuse a tool list nested too deep, and fail the call at once" in
    withClient(stdio(tools(StdioDeep), called(3))) { client =>
      val started     = System.nanoTime()
      val (listed, _) = listAndCall(client)
      listed.left.value.message should include(s"more than ${BoundedJson.MaxDepth} levels deep")
      (System.nanoTime() - started).nanos should be < 8.seconds
    }

  it should "fail a tool call whose result is nested too deep, and read one as deep as the limit" in {
    withClient(stdio(Shallow, called(StdioDeep))) { client =>
      listAndCall(client)._2.getOrElse(fail("no echo tool")).left.value should include("levels deep")
    }
    withClient(stdio(tools(BoundedJson.MaxDepth), called(BoundedJson.MaxDepth))) { client =>
      listAndCall(client)._2.getOrElse(fail("no echo tool")).isRight shouldBe true
    }
  }
}
