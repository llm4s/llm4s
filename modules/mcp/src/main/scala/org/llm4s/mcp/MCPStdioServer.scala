package org.llm4s.mcp

import org.llm4s.toolapi.{ ToolFunction, ToolRegistry }

import java.io.{ InputStream, OutputStream, PrintStream }
import scala.concurrent.duration.*

/**
 * An llm4s tool set served over stdio (#3403), so a desktop MCP client can launch it as a subprocess: the client
 * writes newline-delimited JSON-RPC to the process's standard input and reads the replies from its standard output.
 * It speaks what [[MCPServer]] speaks over HTTP - `initialize`, `ping`, its tools, and any resources and prompts, with
 * `notifications/cancelled` interrupting a running call - with no session and no authentication: the client that
 * started the process is the only one that can reach it.
 *
 * {{{
 * object WeatherServer {
 *   def main(args: Array[String]): Unit =
 *     MCPStdioServer("weather", "1.0.0", Seq(forecastTool)).serve()
 * }
 * }}}
 *
 * '''Standard output is the protocol.''' [[serve]] points `System.out`, and Scala's `Console.out` for the thread it
 * runs on and the threads it starts, at standard error while it runs, so a stray `println` or a logger writing to the
 * console cannot corrupt the stream; configure logging to standard error (or a
 * file) so nothing else does.
 *
 * When standard input ends - the client closed it, or exited - the session is over: calls still running are
 * cancelled, as when an HTTP session ends, and [[serve]] returns once they finish or `drain` has passed.
 *
 * @param drain the longest [[serve]] waits, after the input ends, for cancelled calls to finish
 */
final class MCPStdioServer private (make: () => MCPServer, drain: FiniteDuration) {

  // built on first use, inside serve()'s redirection: building it may initialise logging, and a logging library can
  // print its own status to System.out as it starts
  private lazy val server: MCPServer = make()

  /**
   * Serves the client on this process's standard input and output until the input ends. `System.out` writes to
   * standard error meanwhile, and is restored when it returns.
   */
  def serve(): Unit = {
    val protocol = System.out
    System.setOut(new PrintStream(System.err, true))
    // scalafix:off DisableSyntax.NoKeywordFinally
    // Console.out is captured when Console is first used, so it is redirected too; it is inheritable, so the threads
    // the server starts for tool calls inherit the redirection
    try Console.withOut(System.err)(serve(System.in, protocol))
    finally System.setOut(protocol)
    // scalafix:on
  }

  /** Serves one client over `in` and `out` until `in` ends; for a test, or a process with streams of its own. */
  def serve(in: InputStream, out: OutputStream): Unit = server.serveStdio(in, out, drain)
}

object MCPStdioServer {

  /**
   * A stdio server for `tools`.
   *
   * @param name          the server name reported to `initialize`
   * @param version       the server version reported to `initialize`
   * @param annotations   the MCP tool annotations to list, by tool name
   * @param outputSchemas the `outputSchema` to list, by tool name (#3406)
   * @param drain         the longest to wait, once the input ends, for cancelled calls to finish
   * @param instructions  how to use the server as a whole, for the client's model: sent in the `initialize` result
   * @param resources     the resources to list and read (#4224)
   * @param prompts       the prompts to list and fill in (#4224)
   */
  def apply(
    name: String,
    version: String,
    tools: Seq[ToolFunction[_]],
    annotations: Map[String, MCPToolAnnotations] = Map.empty,
    outputSchemas: Map[String, ujson.Value] = Map.empty,
    drain: FiniteDuration = 5.seconds,
    instructions: Option[String] = None,
    resources: Seq[MCPServedResource] = Seq.empty,
    prompts: Seq[MCPServedPrompt] = Seq.empty
  ): MCPStdioServer =
    new MCPStdioServer(
      () => new MCPServer(options(name, version, instructions), tools, annotations, outputSchemas, resources, prompts),
      drain
    )

  /**
   * A stdio server for `registry`'s tools, annotated from the `ToolHints` it reports, as [[MCPServer.fromRegistry]].
   */
  def fromRegistry(
    name: String,
    version: String,
    registry: ToolRegistry,
    annotations: Map[String, MCPToolAnnotations] = Map.empty,
    outputSchemas: Map[String, ujson.Value] = Map.empty,
    drain: FiniteDuration = 5.seconds,
    instructions: Option[String] = None,
    resources: Seq[MCPServedResource] = Seq.empty,
    prompts: Seq[MCPServedPrompt] = Seq.empty
  ): MCPStdioServer =
    new MCPStdioServer(
      () =>
        MCPServer.fromRegistry(
          options(name, version, instructions),
          registry,
          annotations,
          outputSchemas,
          resources,
          prompts
        ),
      drain
    )

  // A server that is never started: only its dispatch is used, so the HTTP options are placeholders
  private def options(name: String, version: String, instructions: Option[String]) =
    MCPServerOptions(0, "/mcp", name, version, instructions = instructions)
}
