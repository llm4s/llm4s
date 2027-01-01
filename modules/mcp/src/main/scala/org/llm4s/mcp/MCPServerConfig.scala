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
 * @param toolPrefix Prepended, as it is, to the name of each of this server's tools that an [[MCPToolRegistry]] offers
 *                   (#3404), so two servers' tools of the same name can both be offered: `Some("github_")` offers
 *                   `create_issue` as `github_create_issue`. The server is still called with the tool's own name.
 *                   A prefixed name is kept within what every provider accepts: a character other
 *                   than a letter, digit, `_` or `-` becomes `_`, and a name longer than 64 characters is shortened,
 *                   ending in a hash of the whole name. `None` (the default) leaves the names as the server lists them
 * @param resourceTool Whether an [[MCPToolRegistry]] also offers a tool by which the model reads this server's
 *                     resources (#4224), named `read_resource` after the [[toolPrefix]], which it needs. It reads a URI
 *                     the server listed, one that a simple listed template expands to, or one that a result of the
 *                     server's tools gave, and no other. Its hints are llm4s's: read-only, so
 *                     `ApprovalMiddleware.unlessReadOnly` runs it without asking, whatever [[trustAnnotations]] says.
 *                     `false` by default
 * @param maxResultChars The most characters of one result of this server's that a model is given: of a tool's result,
 *                       of the error of a call that failed, and of what the [[resourceTool]] reads. A longer one is cut,
 *                       and starts with a note of its whole length; a structured result becomes the text of its JSON,
 *                       cut. A value below 1 leaves only the note. [[MCPServerConfig.DefaultMaxResultChars]] by
 *                       default, which most models' context cannot hold: set it lower for an agent that does not keep
 *                       large results out of the conversation some other way. What the application reads itself with
 *                       [[MCPClient.readResource]] is not cut
 */
case class MCPServerConfig(
  name: String,
  transport: MCPTransport,
  timeout: FiniteDuration = 30.seconds,
  trustAnnotations: Boolean = false,
  onToolChange: ToolChangePolicy = ToolChangePolicy.Report,
  toolPrefix: Option[String] = None,
  resourceTool: Boolean = false,
  maxResultChars: Int = MCPServerConfig.DefaultMaxResultChars
) {

  /** This config with `prefix` prepended to the names its tools are offered under (#3404); see [[toolPrefix]]. */
  def withToolPrefix(prefix: String): MCPServerConfig = copy(toolPrefix = Some(prefix))

  /** This config with a tool by which the model reads the server's resources (#4224); see [[resourceTool]]. */
  def withResourceTool: MCPServerConfig = copy(resourceTool = true)

  /** This config with at most `chars` characters of one result given to the model; see [[maxResultChars]]. */
  def withMaxResultChars(chars: Int): MCPServerConfig = copy(maxResultChars = chars)
}

/**
 * The name a prefixed MCP tool is offered under (#3404). Providers restrict tool names: OpenAI, Bedrock and Gemini
 * accept at most 64 characters, and OpenAI and Anthropic only letters, digits, `_` and `-`. A prefixed name is kept
 * within both rules.
 */
private[mcp] object MCPToolNames {

  /** The longest name every provider accepts. */
  val MaxLength: Int = 64

  private val Allowed: Char => Boolean = c =>
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c.isDigit || c == '_' || c == '-'

  /**
   * `prefix` followed by `name`, each character other than a letter, digit, `_` or `-` replaced by `_`; a result
   * longer than [[MaxLength]] keeps its first 55 characters and ends in `_` and 8 hex characters of a SHA-256 of the
   * whole name, so two long names that share their start stay apart.
   */
  def prefixed(prefix: String, name: String): String = {
    val whole = (prefix + name).map(c => if (Allowed(c)) c else '_')
    if (whole.length <= MaxLength) whole
    else {
      val digest = org.llm4s.util.Hex.sha256(prefix + name).take(8)
      s"${whole.take(MaxLength - 9)}_$digest"
    }
  }
}

/** What an MCP client does with a tool whose definition changed after its first listing (#3405). */
enum ToolChangePolicy {

  /** Log a warning and use the new definition. */
  case Report

  /** Log a warning and leave the tool out of the listing until its definition is back as pinned. */
  case Refuse
}

object MCPServerConfig {

  /**
   * The default for `maxResultChars`: 1,048,576. An agent's `ToolOutputOffload` stores up to 1 MiB of a large result
   * by default for the model to read in pages, so a lower default would lose it text that it would have kept.
   */
  val DefaultMaxResultChars: Int = 1024 * 1024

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
