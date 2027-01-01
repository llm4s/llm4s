package org.llm4s.mcp

import org.llm4s.toolapi.ToolHints
import upickle.default._

/**
 * JSON-RPC 2.0 request structure for MCP protocol communication.
 * Used to send requests to MCP servers.
 *
 * @param jsonrpc Protocol version, always "2.0"
 * @param id Unique identifier for this request
 * @param method The method name to invoke on the server
 * @param params Optional parameters for the method
 */
case class JsonRpcRequest(
  jsonrpc: String, // No default value to force explicit setting
  id: String,
  method: String,
  params: Option[ujson.Value] = None
)

/**
 * JSON-RPC 2.0 notification structure for MCP protocol communication.
 * Notifications are requests without an ID - the client doesn't expect a response.
 * Used for fire-and-forget messages like the "initialized" notification.
 *
 * @param jsonrpc Protocol version, always "2.0"
 * @param method The method name to invoke on the server
 * @param params Optional parameters for the method
 */
case class JsonRpcNotification(
  jsonrpc: String, // No default value to force explicit setting
  method: String,
  params: Option[ujson.Value] = None
)

/**
 * JSON-RPC 2.0 response structure returned by MCP servers.
 * Contains either a result or error, never both.
 *
 * @param jsonrpc Protocol version, always "2.0"
 * @param id Identifier matching the original request
 * @param result Optional result data when successful
 * @param error Optional error information when failed
 */
case class JsonRpcResponse(
  jsonrpc: String = "2.0",
  id: String,
  result: Option[ujson.Value] = None,
  error: Option[JsonRpcError] = None
)

/**
 * JSON-RPC 2.0 error structure used in failed responses.
 *
 * @param code Numeric error code
 * @param message Human-readable error description
 * @param data Optional additional error data
 */
case class JsonRpcError(
  code: Int,
  message: String,
  data: Option[ujson.Value] = None
)

/**
 * Client information sent during MCP protocol initialization.
 * Identifies the client application to the server.
 *
 * @param name Name of the client application
 * @param version Version of the client application
 */
case class ClientInfo(
  name: String,
  version: String
)

/**
 * Server information returned during MCP protocol initialization.
 * Identifies the server application to the client.
 *
 * @param name Name of the server application
 * @param version Version of the server application
 */
case class ServerInfo(
  name: String,
  version: String
)

/**
 * Capabilities structure defining what features are supported.
 * Used by both client and server during initialization handshake.
 *
 * @param tools Tool execution capabilities
 * @param logging Logging capabilities
 * @param prompts Prompt management capabilities
 * @param resources Resource access capabilities
 * @param roots Root directory access capabilities
 * @param sampling Sampling capabilities
 */
case class MCPCapabilities(
  tools: Option[ujson.Value] = Some(ujson.Obj()),
  logging: Option[ujson.Value] = None,
  prompts: Option[ujson.Value] = None,
  resources: Option[ujson.Value] = None,
  roots: Option[ujson.Value] = Some(ujson.Obj("listChanged" -> ujson.Bool(false))),
  sampling: Option[ujson.Value] = Some(ujson.Obj())
)

/**
 * Initialization request sent by client to establish MCP connection.
 * First message in the MCP protocol handshake.
 *
 * @param protocolVersion Version of MCP protocol to use
 * @param capabilities Client capabilities being advertised
 * @param clientInfo Information about the client application
 */
case class InitializeRequest(
  protocolVersion: String,
  capabilities: MCPCapabilities,
  clientInfo: ClientInfo
)

/**
 * Initialization response returned by server during MCP handshake.
 * Completes the protocol negotiation process.
 *
 * @param protocolVersion Version of MCP protocol server will use
 * @param capabilities Server capabilities being advertised
 * @param serverInfo Information about the server application
 */
case class InitializeResponse(
  protocolVersion: String,
  capabilities: MCPCapabilities,
  serverInfo: ServerInfo
)

/**
 * Tool definition structure as provided by MCP servers.
 * Describes a tool that can be executed remotely.
 *
 * @param name Unique tool identifier
 * @param description Human-readable tool description
 * @param inputSchema JSON Schema defining expected parameters
 * @param annotations hints about what the tool does (MCP "Tool Annotations")
 * @param outputSchema JSON Schema of the `structuredContent` the tool returns, when it declares one (#3406)
 */
case class MCPTool(
  name: String,
  description: String,
  inputSchema: ujson.Value,
  annotations: Option[MCPToolAnnotations] = None,
  outputSchema: Option[ujson.Value] = None
)

/**
 * The annotations an MCP server attaches to a tool in `tools/list` (MCP specification, "Tool
 * Annotations"): hints about what the tool does, which a client may use to decide, for example, whether to
 * ask for approval before calling it. They are hints, not guarantees.
 *
 * Every field is optional in the protocol, so an absent one is `None`; [[toToolHints]] fills it in with
 * the specification's conservative default.
 *
 * @param title a human-readable title for the tool
 * @param readOnlyHint the tool does not modify its environment (default `false`)
 * @param destructiveHint the tool may perform destructive updates (default `true`; meaningful only when not read-only)
 * @param idempotentHint calling it again with the same arguments has no further effect (default `false`;
 *                       meaningful only when not read-only)
 * @param openWorldHint the tool may interact with an open world of external entities (default `true`)
 */
final case class MCPToolAnnotations(
  title: Option[String] = None,
  readOnlyHint: Option[Boolean] = None,
  destructiveHint: Option[Boolean] = None,
  idempotentHint: Option[Boolean] = None,
  openWorldHint: Option[Boolean] = None
) {

  /** The hints a middleware reads, with the specification's default for each one the server left out. */
  def toToolHints: ToolHints =
    ToolHints(
      readOnly = readOnlyHint.getOrElse(false),
      destructive = destructiveHint.getOrElse(true),
      idempotent = idempotentHint.getOrElse(false),
      openWorld = openWorldHint.getOrElse(true)
    )
}

/**
 * Response from tools/list request containing available tools.
 *
 * @param tools Sequence of tool definitions available on the server
 */
case class ToolsListResponse(
  tools: Seq[MCPTool]
)

/**
 * Request structure for executing a tool via tools/call.
 *
 * @param name Name of the tool to execute
 * @param arguments Optional arguments to pass to the tool
 */
case class ToolsCallRequest(
  name: String,
  arguments: Option[ujson.Value] = None
)

/**
 * Response from tool execution containing the results.
 *
 * @param content Array of content items returned by the tool
 * @param isError Optional flag indicating if this represents an error
 */
case class ToolsCallResponse(
  content: Seq[MCPContent],
  isError: Option[Boolean] = None
)

/**
 * Enhanced content item within a tool response (PR #371 - Structured Tool Output).
 * Supports text, resource links, and structured annotations.
 *
 * @param `type` Content type: "text", "resource", "image", etc.
 * @param text The actual content text (for text type)
 * @param resource Resource reference (for resource type)
 * @param annotations Optional structured metadata
 */
case class MCPContent(
  `type`: String,
  text: Option[String] = None,
  resource: Option[ResourceReference] = None,
  annotations: Option[ujson.Value] = None
)

/**
 * Reference to an MCP resource (PR #603 - Resource links in tool results).
 *
 * @param uri URI of the referenced resource
 * @param `type` Optional MIME type or resource type
 */
case class ResourceReference(
  uri: String,
  `type`: Option[String] = None
)

/**
 * Standard JSON-RPC and MCP-specific error codes, the messages [[getErrorMessage]] gives for them, and helpers that
 * build a [[JsonRpcError]] with one.
 *
 * The first five are JSON-RPC 2.0's own (-32700 and -32600 to -32603). The rest are llm4s's own, not the MCP
 * specification's, in JSON-RPC's range for implementation-defined server errors, -32000 to -32099.
 */
object MCPErrorCodes {

  /** The request body is not valid JSON. `MCPServer` answers an unreadable body with it. */
  val PARSE_ERROR = -32700

  /**
   * The JSON is not a valid JSON-RPC request. On stdio `MCPServer` also answers a message over its size limit with it;
   * over HTTP that gets a plain 413.
   */
  val INVALID_REQUEST = -32600

  /** The request names a method the server does not handle. */
  val METHOD_NOT_FOUND = -32601

  /** The parameters do not fit the method. `MCPServer` answers a `tools/call` naming an unknown tool with it. */
  val INVALID_PARAMS = -32602

  /** The server failed while handling the request, for example a tool call that threw or was interrupted. */
  val INTERNAL_ERROR = -32603

  /** The request's `MCP-Protocol-Version` is one the server does not support. */
  val INVALID_PROTOCOL_VERSION = -32000

  /**
   * No tool has the requested name; [[toolNotFound]] builds this error. `MCPServer` does not use it: it answers an
   * unknown tool with [[INVALID_PARAMS]].
   */
  val TOOL_NOT_FOUND = -32001

  /**
   * A tool ran and failed; [[toolExecutionError]] builds this error. `MCPServer` does not use it: it reports a failed
   * tool as a result with `isError` set. The MCP specification gives the same number to a resource that does not exist,
   * so from a `resources/read` it means that.
   */
  val TOOL_EXECUTION_ERROR = -32002

  /**
   * The `mcp-session-id` names no live session. `MCPServer` answers with it as an HTTP 404, and llm4s's client then
   * starts a new session.
   */
  val SESSION_EXPIRED = -32003

  /**
   * The request has no valid credentials. Not raised by llm4s's server, which answers bad credentials with a plain
   * HTTP 401.
   */
  val UNAUTHORIZED = -32004

  /**
   * The requested resource does not exist. Not raised by llm4s's server or client: the specification's number for it is
   * -32002, which `MCPServer` sends.
   */
  val RESOURCE_NOT_FOUND = -32005

  /**
   * The transport could not deliver a request or its response; [[transportError]] builds this error. Not raised by
   * llm4s's server or client.
   */
  val TRANSPORT_ERROR = -32006

  /** No response arrived in time; [[timeoutError]] builds this error. Not raised by llm4s's server or client. */
  val TIMEOUT_ERROR = -32007

  /** A short description of `code`, or `Unknown error (<code>)` for a code not defined here. */
  def getErrorMessage(code: Int): String = code match {
    case PARSE_ERROR              => "Parse error"
    case INVALID_REQUEST          => "Invalid Request"
    case METHOD_NOT_FOUND         => "Method not found"
    case INVALID_PARAMS           => "Invalid params"
    case INTERNAL_ERROR           => "Internal error"
    case INVALID_PROTOCOL_VERSION => "Invalid protocol version"
    case TOOL_NOT_FOUND           => "Tool not found"
    case TOOL_EXECUTION_ERROR     => "Tool execution error"
    case SESSION_EXPIRED          => "Session expired"
    case UNAUTHORIZED             => "Unauthorized"
    case RESOURCE_NOT_FOUND       => "Resource not found"
    case TRANSPORT_ERROR          => "Transport error"
    case TIMEOUT_ERROR            => "Timeout error"
    case _                        => s"Unknown error ($code)"
  }

  /**
   * A JSON-RPC error object.
   *
   * @param code    the error code, one of the constants here or another
   * @param message the message the peer sees
   * @param data    extra detail for the peer, if any
   */
  def createError(code: Int, message: String, data: Option[ujson.Value] = None): JsonRpcError =
    JsonRpcError(code, message, data)

  /** A [[TRANSPORT_ERROR]] with `message`. */
  def transportError(message: String): JsonRpcError =
    createError(TRANSPORT_ERROR, message)

  /** A [[TIMEOUT_ERROR]] with `message`. */
  def timeoutError(message: String): JsonRpcError =
    createError(TIMEOUT_ERROR, message)

  /** A [[TOOL_NOT_FOUND]] naming `toolName`: `Tool not found: <toolName>`. */
  def toolNotFound(toolName: String): JsonRpcError =
    createError(TOOL_NOT_FOUND, s"Tool not found: $toolName")

  /** A [[TOOL_EXECUTION_ERROR]] naming the tool and its error: `Tool execution failed: <toolName> - <error>`. */
  def toolExecutionError(toolName: String, error: String): JsonRpcError =
    createError(TOOL_EXECUTION_ERROR, s"Tool execution failed: $toolName - $error")
}

// Serialization support for JSON marshalling/unmarshalling
object JsonRpcRequest {
  implicit val rw: ReadWriter[JsonRpcRequest] = macroRW
}

object JsonRpcNotification {
  implicit val rw: ReadWriter[JsonRpcNotification] = macroRW
}

object JsonRpcResponse {
  private val derived: ReadWriter[JsonRpcResponse] = macroRW

  /**
   * Writes `jsonrpc` always (#3071): JSON-RPC 2.0 requires it on every response, and the derived writer leaves
   * out a field equal to its default. A response read without it still reads, as `"2.0"`.
   */
  implicit val rw: ReadWriter[JsonRpcResponse] = readwriter[ujson.Value].bimap[JsonRpcResponse](
    response => {
      val fields = writeJs(response)(using derived).obj.view.filterKeys(_ != "jsonrpc").toSeq
      ujson.Obj.from(("jsonrpc" -> ujson.Str(response.jsonrpc)) +: fields)
    },
    json => read[JsonRpcResponse](json)(using derived)
  )
}

object JsonRpcError {
  implicit val rw: ReadWriter[JsonRpcError] = macroRW
}

object ClientInfo {
  implicit val rw: ReadWriter[ClientInfo] = macroRW
}

object ServerInfo {
  implicit val rw: ReadWriter[ServerInfo] = macroRW
}

object MCPCapabilities {
  implicit val rw: ReadWriter[MCPCapabilities] = macroRW
}

object InitializeRequest {
  implicit val rw: ReadWriter[InitializeRequest] = macroRW
}

object InitializeResponse {
  implicit val rw: ReadWriter[InitializeResponse] = macroRW
}

object MCPToolAnnotations {

  /**
   * Reads a tool's `annotations` value. Lenient on purpose: a server's annotations are advisory, so a
   * missing value, a value that is not an object, an unknown key, or a hint of the wrong type is
   * ignored (that field is `None`) rather than failing the whole tool list.
   */
  def fromJson(value: ujson.Value): MCPToolAnnotations =
    value.objOpt.fold(MCPToolAnnotations()) { fields =>
      MCPToolAnnotations(
        title = fields.get("title").flatMap(_.strOpt),
        readOnlyHint = fields.get("readOnlyHint").flatMap(_.boolOpt),
        destructiveHint = fields.get("destructiveHint").flatMap(_.boolOpt),
        idempotentHint = fields.get("idempotentHint").flatMap(_.boolOpt),
        openWorldHint = fields.get("openWorldHint").flatMap(_.boolOpt)
      )
    }

  /**
   * The annotations that state `hints` (#3406), every hint set, so a client reads back the same `ToolHints`
   * whatever its defaults; `title` when given.
   */
  def fromToolHints(hints: ToolHints, title: Option[String] = None): MCPToolAnnotations =
    MCPToolAnnotations(
      title = title,
      readOnlyHint = Some(hints.readOnly),
      destructiveHint = Some(hints.destructive),
      idempotentHint = Some(hints.idempotent),
      openWorldHint = Some(hints.openWorld)
    )

  /** The wire form: only the fields that are set. */
  def toJson(annotations: MCPToolAnnotations): ujson.Value = {
    val fields = Seq(
      annotations.title.map("title" -> ujson.Str(_)),
      annotations.readOnlyHint.map("readOnlyHint" -> ujson.Bool(_)),
      annotations.destructiveHint.map("destructiveHint" -> ujson.Bool(_)),
      annotations.idempotentHint.map("idempotentHint" -> ujson.Bool(_)),
      annotations.openWorldHint.map("openWorldHint" -> ujson.Bool(_))
    ).flatten
    ujson.Obj.from(fields)
  }

  implicit val rw: ReadWriter[MCPToolAnnotations] = readwriter[ujson.Value].bimap(toJson, fromJson)
}

object MCPTool {
  implicit val rw: ReadWriter[MCPTool] = macroRW
}

object ToolsListResponse {
  implicit val rw: ReadWriter[ToolsListResponse] = macroRW
}

object ToolsCallRequest {
  implicit val rw: ReadWriter[ToolsCallRequest] = macroRW
}

object ToolsCallResponse {
  implicit val rw: ReadWriter[ToolsCallResponse] = macroRW
}

object MCPContent {
  implicit val rw: ReadWriter[MCPContent] = macroRW
}

object ResourceReference {
  implicit val rw: ReadWriter[ResourceReference] = macroRW
}
