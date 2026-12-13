package org.llm4s.mcp

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Each code and helper against literal values, so a swapped code or a changed message fails. */
class MCPErrorCodesSpec extends AnyFlatSpec with Matchers {

  private val messages = Seq(
    -32700 -> "Parse error",
    -32600 -> "Invalid Request",
    -32601 -> "Method not found",
    -32602 -> "Invalid params",
    -32603 -> "Internal error",
    -32000 -> "Invalid protocol version",
    -32001 -> "Tool not found",
    -32002 -> "Tool execution error",
    -32003 -> "Session expired",
    -32004 -> "Unauthorized",
    -32005 -> "Resource not found",
    -32006 -> "Transport error",
    -32007 -> "Timeout error"
  )

  private val mcpCodes = Seq(
    MCPErrorCodes.INVALID_PROTOCOL_VERSION,
    MCPErrorCodes.TOOL_NOT_FOUND,
    MCPErrorCodes.TOOL_EXECUTION_ERROR,
    MCPErrorCodes.SESSION_EXPIRED,
    MCPErrorCodes.UNAUTHORIZED,
    MCPErrorCodes.RESOURCE_NOT_FOUND,
    MCPErrorCodes.TRANSPORT_ERROR,
    MCPErrorCodes.TIMEOUT_ERROR
  )

  "MCPErrorCodes.getErrorMessage" should "describe each of the thirteen codes" in {
    messages.foreach { case (code, message) =>
      withClue(s"code $code: ") {
        MCPErrorCodes.getErrorMessage(code) shouldBe message
      }
    }
  }

  it should "say a code it does not know is unknown, and name it" in {
    MCPErrorCodes.getErrorMessage(-31999) shouldBe "Unknown error (-31999)"
  }

  "The MCP-specific codes" should "be distinct and inside JSON-RPC's server range, -32099 to -32000" in {
    mcpCodes.distinct.size shouldBe 8
    all(mcpCodes) should ((be >= -32099).and(be <= -32000))
  }

  "MCPErrorCodes.toolNotFound" should "name the tool under code -32001" in {
    MCPErrorCodes.toolNotFound("x") shouldBe JsonRpcError(-32001, "Tool not found: x", None)
  }

  "MCPErrorCodes.toolExecutionError" should "name the tool and its error under code -32002" in {
    MCPErrorCodes.toolExecutionError("t", "boom") shouldBe JsonRpcError(-32002, "Tool execution failed: t - boom", None)
  }

  "MCPErrorCodes.transportError and timeoutError" should "keep the message under codes -32006 and -32007" in {
    MCPErrorCodes.transportError("m") shouldBe JsonRpcError(-32006, "m", None)
    MCPErrorCodes.timeoutError("m") shouldBe JsonRpcError(-32007, "m", None)
  }

  "MCPErrorCodes.createError" should "keep the code, the message and the data" in {
    val data = ujson.Obj("retryAfter" -> 5)

    MCPErrorCodes.createError(-32099, "busy", Some(data)) shouldBe JsonRpcError(-32099, "busy", Some(data))
    MCPErrorCodes.createError(-32099, "busy") shouldBe JsonRpcError(-32099, "busy", None)
  }
}
