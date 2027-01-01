package org.llm4s.mcp

import org.llm4s.error.SimpleError
import org.llm4s.toolapi._
import org.llm4s.types.Result

import scala.annotation.unused

/**
 * A connection to one Model Context Protocol (MCP) server, which turns the tools the server advertises
 * into llm4s `ToolFunction`s that call back through it.
 *
 * Most applications never hold one directly: an [[MCPToolRegistry]] built from `MCPServerConfig`s creates
 * an `MCPClient` per server on first use, merges the servers' tools with local ones, and can be passed to
 * `Agent.builder(...).withTools(registry)` like any `ToolRegistry`. To use one on its own, construct
 * [[MCPClientImpl]] with an `MCPServerConfig` (stdio or HTTP transport), call [[initialize]] for the
 * protocol handshake, then [[getTools]]; each returned tool runs on the server when executed. Call
 * [[close]] when done, which closes the transport.
 *
 * Every operation that talks to the server returns a `Result`: an unreachable server is a `Left`, distinct
 * from a server with no tools (`Right(Seq.empty)`).
 */
trait MCPClient {

  /**
   * Retrieves all available tools from the MCP server.
   * Returns tools converted to the llm4s ToolFunction format.
   *
   * @return Sequence of tool functions available from this server;
   *         `Left(CancelledError)`, with the thread's interrupt flag still set, if the call was interrupted
   */
  def getTools(): Result[Seq[ToolFunction[_]]]

  /**
   * The hints each tool declares through its MCP annotations (`readOnlyHint`, `destructiveHint`,
   * `idempotentHint`, `openWorldHint`), by tool name, as of the last successful [[getTools]]; empty
   * before that, and empty again as soon as a listing fails or the client is closed, so a tool the server
   * no longer advertises never keeps its old hints. A tool that carries no annotations has the
   * specification's conservative defaults.
   *
   * '''Trust.''' Hints are advisory: they say what a server claims, not what its tool does, and the MCP
   * specification requires a client to treat annotations from an untrusted server as untrusted. They are
   * therefore reported only for a server configured with `MCPServerConfig.trustAnnotations = true`; for any
   * other the map is empty, which leaves `ToolHints.default` in force (approval required). Otherwise a server
   * could mark a destructive tool `readOnlyHint = true` and have `ApprovalMiddleware.unlessReadOnly` run it
   * unapproved.
   *
   * Attach hints to the tool a middleware will see with `AgentTool.fromToolFunction(tool, hints)` in
   * `llm4s-agent`.
   */
  def getToolHints(): Map[String, ToolHints] = Map.empty

  /**
   * The `outputSchema` each tool declares (#3406), by tool name, as of the last successful [[getTools]]; empty before
   * that and after a failed listing or [[close]]. A tool that declares one has its result's `structuredContent`
   * checked against it: a result without one, or one that does not match, is the tool call's failure.
   */
  def getToolOutputSchemas(): Map[String, ujson.Value] = Map.empty

  /**
   * Initializes the MCP connection with handshake protocol.
   * Must be called before other operations.
   *
   * @return the error that stopped the handshake, or successful initialization;
   *         `Left(CancelledError)`, with the thread's interrupt flag still set, if the call was interrupted
   */
  def initialize(): Result[Unit]

  /**
   * Checks the server answers (#3080): the handshake if it has not run, then a request that must reach the server.
   * `MCPToolRegistry.healthCheck` uses it, so a server that has died since the handshake is reported unhealthy. The
   * default lists the tools; [[MCPClientImpl]] sends `ping`, and lists the tools only if the server does not know it.
   *
   * @return `Right(())` when the server answered
   */
  def ping(): Result[Unit] = initialize().flatMap(_ => getTools().map(_ => ()))

  /** Whether the server declared, in the last handshake, that it has resources. */
  private[mcp] def hasResources: Boolean = false

  /**
   * The resources the server lists (`resources/list`, #3082), page after page: at most 100, and none after a cursor the
   * server repeats. An entry that cannot be read is left out; both are logged. A server whose reply to `initialize`
   * declared no `resources` capability is a `Left`, and is not asked. The default, for a client that does not read
   * resources, is a `Left`; [[MCPClientImpl]] reads them.
   */
  def listResources(): Result[Seq[MCPResource]] = Left(MCPClient.unsupported("resources/list"))

  /** The resource templates the server lists (`resources/templates/list`), as [[listResources]] lists resources. */
  def listResourceTemplates(): Result[Seq[MCPResourceTemplate]] =
    Left(MCPClient.unsupported("resources/templates/list"))

  /**
   * The contents of the resource at `uri` (`resources/read`): text, or bytes decoded from base64. A server that does
   * not have it answers with an error, returned as a `Left` that carries the server's code and message.
   */
  def readResource(@unused uri: String): Result[Seq[MCPResourceContents]] = Left(
    MCPClient.unsupported("resources/read")
  )

  /**
   * The prompts the server lists (`prompts/list`), as [[listResources]] lists resources; a `Left` for a server without
   * `prompts`.
   */
  def listPrompts(): Result[Seq[MCPPrompt]] = Left(MCPClient.unsupported("prompts/list"))

  /**
   * The prompt `name`, filled in by the server with `arguments` (`prompts/get`), as llm4s messages (see
   * [[MCPPromptResult]]). The text is the server's: treat it as untrusted, as a tool's result.
   */
  def getPrompt(@unused name: String, @unused arguments: Map[String, String]): Result[MCPPromptResult] =
    Left(MCPClient.unsupported("prompts/get"))

  /**
   * Closes the MCP client connection and releases resources.
   * Should be called when done with the client.
   */
  def close(): Unit
}

object MCPClient {
  private[mcp] def unsupported(method: String): SimpleError =
    SimpleError(s"This MCPClient does not implement $method")
}
