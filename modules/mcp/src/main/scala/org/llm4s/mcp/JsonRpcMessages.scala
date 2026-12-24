package org.llm4s.mcp

import org.llm4s.util.BoundedJson

/** The JSON-RPC 2.0 envelope a server reads and writes, the same on every transport (#3071). */
private[mcp] object JsonRpcMessages {

  /**
   * What a client's message is. A request keeps its id as it arrived, a string or a number, so the reply carries the
   * same value back; `JsonRpcRequest.id` holds its text only for logging and as a tool call's fallback id.
   */
  enum Incoming:
    case Request(request: JsonRpcRequest, id: ujson.Value)
    case Notification(notification: JsonRpcNotification)
    case ClientResponse
    case Invalid(id: ujson.Value, message: String)

  def classify(json: ujson.Value): Incoming = json match {
    case _: ujson.Arr => Incoming.Invalid(ujson.Null, "Batch requests are not supported")
    case obj: ujson.Obj =>
      val fields = obj.value
      val id     = fields.get("id")
      val validId = id.collect {
        case s: ujson.Str => s
        case n: ujson.Num => n
      }
      val replyId = validId.getOrElse(ujson.Null)
      val params  = fields.get("params")
      fields.get("method") match {
        case Some(ujson.Str(_)) if !fields.get("jsonrpc").contains(ujson.Str("2.0")) =>
          Incoming.Invalid(replyId, "jsonrpc must be \"2.0\"")
        case Some(_) if params.exists(p => p.objOpt.isEmpty && p.arrOpt.isEmpty) =>
          Incoming.Invalid(replyId, "params must be an object or an array")
        case Some(ujson.Str(method)) =>
          (id, validId) match {
            case (None, _) => Incoming.Notification(JsonRpcNotification("2.0", method, params))
            case (Some(_), Some(value)) =>
              Incoming.Request(JsonRpcRequest("2.0", idText(value), method, params), value)
            case (Some(_), None) => Incoming.Invalid(ujson.Null, "id must be a string or a number")
          }
        case Some(_) => Incoming.Invalid(replyId, "method must be a string")
        case None if validId.isDefined && (fields.contains("result") || fields.contains("error")) =>
          Incoming.ClientResponse
        case None => Incoming.Invalid(replyId, "Invalid Request")
      }
    case _ => Incoming.Invalid(ujson.Null, "Invalid Request")
  }

  def idText(id: ujson.Value): String = id match {
    case ujson.Str(s) => s
    case other        => other.render()
  }

  /** The reply's text: `jsonrpc`, the request's own id (null when it could not be read), then a result or an error. */
  def renderReply(id: ujson.Value, response: JsonRpcResponse): String = {
    val reply = ujson.Obj("jsonrpc" -> "2.0", "id" -> id)
    response.error match {
      case Some(error) => reply("error") = upickle.default.writeJs(error)
      case None        => reply("result") = response.result.getOrElse(ujson.Obj())
    }
    ujson.write(reply)
  }

  /** The `Invalid Request` message for a request nested deeper than [[BoundedJson.MaxDepth]] (#4139). */
  val tooDeepMessage: String =
    s"Request nests JSON more than ${BoundedJson.MaxDepth} levels deep"

  def errorReply(id: ujson.Value, code: Int, message: String): String =
    renderReply(id, JsonRpcResponse(id = idText(id), error = Some(JsonRpcError(code, message, None))))
}
