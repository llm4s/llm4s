package org.llm4s.mcp

import org.slf4j.Logger

/** The answers to `initialize`, `tools/list` and `tools/call`, the same on every transport. */
final private[mcp] class ToolRequests(logger: Logger, serverName: String, serverVersion: String) {

  /**
   * The capabilities this server implements: tools, and `resources` and `prompts` when it has some, none with
   * list-changed notifications. Written out, not through `MCPCapabilities`, whose defaults are a client's (roots,
   * sampling) and whose writer leaves out `tools` (#3071).
   */
  def initialize(
    protocolVersion: String,
    instructions: Option[String],
    resources: Boolean,
    prompts: Boolean
  ): ujson.Value = {
    val capabilities = ujson.Obj("tools" -> ujson.Obj("listChanged" -> false))
    if (resources) capabilities("resources") = ujson.Obj("listChanged" -> false)
    if (prompts) capabilities("prompts") = ujson.Obj("listChanged" -> false)
    val result = ujson.Obj(
      "protocolVersion" -> protocolVersion,
      "capabilities"    -> capabilities,
      "serverInfo"      -> upickle.default.writeJs(ServerInfo(serverName, serverVersion))
    )
    instructions.foreach(text => result("instructions") = text)
    result
  }

  /**
   * The version to answer `initialize` with: the client's when it is supported, otherwise `fallback` (the latest on
   * Streamable HTTP, 2024-11-05 on the legacy transport, which is that version's).
   */
  def negotiate(request: JsonRpcRequest, fallback: String = MCPServer.LatestVersion): String = {
    val offered = request.params.flatMap(_.objOpt).flatMap(_.get("protocolVersion")).flatMap(_.strOpt)
    offered.filter(MCPServer.SupportedVersions.contains).getOrElse(fallback)
  }

  def list(request: JsonRpcRequest, tools: Seq[MCPServedTool]): JsonRpcResponse = {
    val mcpTools = tools.map { served =>
      MCPTool(
        name = served.tool.name,
        description = served.tool.description,
        inputSchema = served.tool.toolDefinition(strict = false)("function")("parameters"),
        annotations = served.annotations,
        outputSchema = served.outputSchema
      )
    }
    JsonRpcResponse(id = request.id, result = Some(upickle.default.writeJs(ToolsListResponse(mcpTools))))
  }

  /** Runs the tool the request names, if it is one of `tools`. */
  def call(request: JsonRpcRequest, tools: Seq[MCPServedTool]): JsonRpcResponse = {
    val paramFields = request.params.flatMap(_.objOpt)
    val toolName    = paramFields.flatMap(_.get("name")).flatMap(_.strOpt).getOrElse("")
    val arguments   = paramFields.flatMap(_.get("arguments")).getOrElse(ujson.Obj())
    logger.info(s"Executing tool: $toolName")
    // of two tools with one name the last is called, as when the tools were kept in a map
    tools.findLast(_.tool.name == toolName).map(_.tool) match {
      case Some(tool) =>
        MCPToolCallMeta
          .fromParams(request.params, request.id)
          .fold(tool.execute(arguments))(tool.execute(arguments, _)) match {
          case Right(resultJson) =>
            val resultString = resultJson match {
              case ujson.Str(s) => s
              case other        => other.render()
            }
            val response = ToolsCallResponse(
              content = Seq(MCPContent(`type` = "text", text = Some(resultString))),
              isError = Some(false)
            )
            val body = upickle.default.writeJs(response)
            // An object result travels as structuredContent too, so a client gets the value, not its rendering. Only an
            // object: the specification types structuredContent as one, and a schema-validating client rejects a
            // number, array or null there. Any other result is its JSON text alone.
            resultJson match {
              case obj: ujson.Obj => body.obj("structuredContent") = obj
              case _              => ()
            }
            JsonRpcResponse(id = request.id, result = Some(body))
          case Left(error) =>
            // A tool-level failure is a normal result flagged isError (MCP specification, tools/call); a JSON-RPC
            // error is for a protocol problem such as an unknown tool.
            logger.error(s"Tool execution failed: $toolName - ${error.message}")
            val response = ToolsCallResponse(
              content = Seq(MCPContent(`type` = "text", text = Some(error.message))),
              isError = Some(true)
            )
            JsonRpcResponse(id = request.id, result = Some(upickle.default.writeJs(response)))
        }
      case None =>
        JsonRpcResponse(
          id = request.id,
          // An unknown tool is invalid params (MCP specification, tools/call error handling)
          error = Some(JsonRpcError(MCPErrorCodes.INVALID_PARAMS, s"Unknown tool: $toolName", None))
        )
    }
  }
}
