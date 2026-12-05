package org.llm4s.samples.mcp

import org.llm4s.agent.Agent
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId, ToolMessage }
import org.llm4s.mcp.{ MCPServer, MCPServerConfig, MCPServerOptions, MCPToolRegistry }
import org.llm4s.syntax.toResult
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.ToolCallRequest
import org.llm4s.types.Result

import scala.util.Using

/**
 * An MCP round trip in one process: `DemonstrationMCPServer`'s tools served by an `MCPServer` on a free loopback
 * port, read back through an `MCPToolRegistry`, called directly, and then called by an agent whose model is scripted.
 * The server and the registry are closed however the run ends.
 *
 * Run with no API key, no other process and no network beyond loopback:
 * `sbt "samples/runMain org.llm4s.samples.mcp.OfflineMCPRoundTripExample"`
 */
object OfflineMCPRoundTripExample {

  /**
   * What the sample did, for `main` to print and for the spec to check.
   *
   * @param toolNames        the tools the registry found on the server, sorted
   * @param convertedAmount  what `currency_convert` gave for 10 USD to EUR, called directly
   * @param toolMessage      the tool result the scripted model received from the agent
   * @param answer           the agent's answer
   * @param port             the loopback port the server was given, closed again by the time `run` returns
   */
  final case class RoundTripResult(
    toolNames: Vector[String],
    convertedAmount: Double,
    toolMessage: String,
    answer: String,
    port: Int
  )

  val Answer = "10 USD is 8.50 EUR."

  private val convertArgs = ujson.Obj("amount" -> 10, "from_currency" -> "USD", "to_currency" -> "EUR")

  private given Using.Releasable[MCPServer] = server => server.stop()

  private def fail(why: String): ValidationError = ValidationError("MCP round trip example", why)

  /** Asks for one conversion, then answers. */
  private def scriptedClient: ScriptedLLMClient = ScriptedLLMClient.sequence(
    Reply.toolCalls(ToolCall(ToolCallId("convert-1"), "currency_convert", convertArgs)),
    Reply.text(Answer)
  )

  private def roundTrip(registry: MCPToolRegistry, port: Int): Result[RoundTripResult] = {
    val client = scriptedClient
    for {
      direct <- registry
        .execute(ToolCallRequest("currency_convert", convertArgs))
        .left
        .map(error => fail(s"currency_convert failed: ${error.formatted}"))
      amount <- direct.objOpt
        .flatMap(_.get("converted_amount"))
        .flatMap(_.numOpt)
        .toRight(fail(s"no converted_amount in $direct"))
      agent  <- Agent.builder("converter", client).withTools(registry).build()
      result <- agent.run("Convert 10 USD to EUR.")
      answer <- result.answer.toRight(fail(s"expected an answer, got ${result.status}"))
      toolMessage <- client.calls
        .lift(1)
        .flatMap(_.messages.collectFirst { case m: ToolMessage => m.content })
        .toRight(fail("the model's second call held no tool result"))
    } yield RoundTripResult(registry.getAllTools.map(_.name).sorted.toVector, amount, toolMessage, answer, port)
  }

  def run(): Result[RoundTripResult] =
    DemonstrationMCPServer.demoTools.flatMap { tools =>
      Using
        .Manager { use =>
          val server =
            use(new MCPServer(MCPServerOptions(0, "/mcp", "Demo", "1.0"), tools, DemonstrationMCPServer.annotations))
          server.start().left.map(e => fail(s"the server did not start: ${e.getMessage}")).flatMap { _ =>
            val config = MCPServerConfig.streamableHTTP("demo", s"http://127.0.0.1:${server.boundPort}/mcp")
            roundTrip(use(new MCPToolRegistry(mcpServers = Seq(config), localTools = Nil)), server.boundPort)
          }
        }
        .toResult
        .flatten
    }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        println(s"tools on the server: ${result.toolNames.mkString(", ")}")
        println(s"currency_convert, 10 USD to EUR: ${result.convertedAmount}")
        println(s"tool result the model received: ${result.toolMessage}")
        println(s"agent's answer: ${result.answer}")
      case Left(error) =>
        println(s"MCP round trip example failed: ${error.formatted}")
        sys.exit(1)
    }
}
