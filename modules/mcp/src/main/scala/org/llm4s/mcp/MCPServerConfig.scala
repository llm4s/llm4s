package org.llm4s.mcp

import scala.concurrent.duration._

/**
 * Configuration for MCP (Model Context Protocol) servers.
 * Defines how to connect to and communicate with an MCP server.
 *
 * @param name Unique identifier for this server configuration
 * @param transport Transport mechanism (stdio, SSE, or Streamable HTTP) for communication
 * @param timeout Maximum time one request to this server may take, reply included. Over Streamable HTTP it bounds
 *                the whole exchange: the wait for the response headers and the reading of the body, including a
 *                reply sent as an SSE stream, which a server opens at once and may keep open while a tool runs.
 *                A call still unanswered at the deadline fails as timed out and its connection is closed.
 * @param trustAnnotations Whether the tool annotations this server sends (`readOnlyHint`, `destructiveHint`,
 *                         `idempotentHint`, `openWorldHint`) may be used to relax how its tools are treated.
 *                         `false` by default: the MCP specification says a client must consider annotations
 *                         untrusted unless they come from a trusted server, and a server that marks
 *                         `delete_everything` as read-only must not be able to run it without approval
 *                         (`ApprovalMiddleware.unlessReadOnly` skips approval for read-only tools). While it is
 *                         `false`, [[MCPClient.getToolHints]] and [[MCPToolRegistry.toolHints]] report no hints
 *                         for this server's tools, so the specification's conservative defaults
 *                         (`ToolHints.default`: not read-only, destructive, not idempotent, open-world) apply.
 *                         Set it to `true` only for a server you operate or have reviewed.
 * @param onToolChange What a client does when a tool's definition (its description, title, input or output schema,
 *                     or annotations) differs from the one it pinned when it first listed that tool (#3405): a
 *                     server can change a tool after a person approved it. [[ToolChangePolicy.Report]] (the default)
 *                     logs a warning and uses the new definition; [[ToolChangePolicy.Refuse]] logs a warning and
 *                     leaves the tool out of the listing until it is back as pinned. A pin lasts as long as the
 *                     client, across reconnects; an [[MCPToolRegistry]] keeps a server's pins across the clients it
 *                     creates for it.
 */
case class MCPServerConfig(
  name: String,
  transport: MCPTransport,
  timeout: FiniteDuration = 30.seconds,
  trustAnnotations: Boolean = false,
  onToolChange: ToolChangePolicy = ToolChangePolicy.Report
)

/** What an MCP client does with a tool whose definition changed after its first listing (#3405). */
enum ToolChangePolicy {

  /** Log a warning and use the new definition. */
  case Report

  /** Log a warning and leave the tool out of the listing until its definition is back as pinned. */
  case Refuse
}

object MCPServerConfig {

  /**
   * Creates configuration for stdio-based MCP server.
   * Launches server as subprocess and communicates via stdin/stdout.
   *
   * @param name Unique identifier for this server
   *             This name will be used in transport logging for easy identification
   * @param command Command line to launch the server process
   * @param timeout Maximum response timeout
   * @param trustAnnotations Whether this server's tool annotations are trusted; see [[MCPServerConfig]]
   * @param env Variables the server needs, set over the allowlisted ones it inherits; it inherits no others
   *            (#3070, see [[StdioTransport]])
   * @param workingDirectory The directory to start the server in; `None` is the JVM's
   * @param inheritEnvironment `true` passes the JVM's whole environment as well, secrets included
   * @return MCPServerConfig configured for stdio transport
   */
  def stdio(
    name: String,
    command: Seq[String],
    timeout: FiniteDuration = 30.seconds,
    trustAnnotations: Boolean = false,
    env: Map[String, String] = Map.empty,
    workingDirectory: Option[java.nio.file.Path] = None,
    inheritEnvironment: Boolean = false
  ): MCPServerConfig =
    MCPServerConfig(
      name,
      StdioTransport(command, name, env, workingDirectory, inheritEnvironment),
      timeout,
      trustAnnotations
    )

  /**
   * Creates configuration for Streamable HTTP-based MCP server (2025-03-26 spec).
   * Connects to server via HTTP with support for SSE streaming.
   * The client will automatically try this transport first, then fallback to SSE if not supported.
   *
   * @param name Unique identifier for this server
   * @param url HTTP URL of the MCP endpoint (single endpoint for both POST and GET)
   * @param timeout Maximum response timeout
   * @param trustAnnotations Whether this server's tool annotations are trusted; see [[MCPServerConfig]]
   * @param http Headers, credential and HTTP client for the server (#3078), used by the fallback too
   * @return MCPServerConfig configured for Streamable HTTP transport with automatic fallback
   */
  def streamableHTTP(
    name: String,
    url: String,
    timeout: FiniteDuration = 30.seconds,
    trustAnnotations: Boolean = false,
    http: MCPHttpOptions = MCPHttpOptions.default
  ): MCPServerConfig =
    MCPServerConfig(name, StreamableHTTPTransport(url, name, http), timeout, trustAnnotations)

  /**
   * Creates configuration for SSE-based MCP server (legacy 2024-11-05 spec).
   * Connects to server via HTTP Server-Sent Events.
   * The client will still try the latest transport first, then fallback to this if needed.
   *
   * @param name Unique identifier for this server
   * @param url HTTP URL of the SSE endpoint
   * @param timeout Maximum response timeout
   * @param trustAnnotations Whether this server's tool annotations are trusted; see [[MCPServerConfig]]
   * @param http Headers, credential and HTTP client for the server (#3078)
   * @return MCPServerConfig configured for SSE transport with automatic upgrade attempt
   */
  def sse(
    name: String,
    url: String,
    timeout: FiniteDuration = 30.seconds,
    trustAnnotations: Boolean = false,
    http: MCPHttpOptions = MCPHttpOptions.default
  ): MCPServerConfig =
    MCPServerConfig(name, SSETransport(url, name, http), timeout, trustAnnotations)
}
