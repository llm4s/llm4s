package org.llm4s.agent.a2a

import scala.util.Try

/** One JSON-RPC 2.0 request: its id, method and params object. */
final private[a2a] case class Request(id: ujson.Value, method: String, params: ujson.Obj)

private[a2a] object Request:

  /** A user message: its parts, its text, and the context and task it names. */
  final case class Message(parts: Vector[ujson.Value], text: String, contextId: Option[String], taskId: Option[String])

  /** `[A-Za-z0-9._:-]{1,128}`: a context id is used as a thread id, so it cannot name a subagent's thread. */
  private val ContextId = "[A-Za-z0-9._:-]{1,128}".r

  /** `body` as a request, or the error to answer with and the id to answer it under (`null` when unknown). */
  def parse(body: String): Either[(ujson.Value, RpcError), Request] =
    Try(ujson.read(body)).toOption match
      case None => Left(ujson.Null -> RpcError.parse("the body is not JSON"))
      case Some(json) =>
        json.objOpt match
          case None =>
            Left(ujson.Null -> RpcError.invalidRequest("a request is a JSON object; batches are not supported"))
          case Some(obj) =>
            val id = obj.get("id") match
              case Some(v @ (ujson.Str(_) | ujson.Num(_))) => Some(v)
              case _                                       => None
            (id, obj.get("jsonrpc"), obj.get("method").flatMap(_.strOpt), obj.get("params")) match
              case (None, _, _, _) =>
                Left(ujson.Null -> RpcError.invalidRequest("'id' must be a string or a number"))
              case (Some(i), v, _, _) if !v.contains(ujson.Str(Wire.Version)) =>
                Left(i -> RpcError.invalidRequest("'jsonrpc' must be \"2.0\""))
              case (Some(i), _, None, _)       => Left(i -> RpcError.invalidRequest("'method' must be a string"))
              case (Some(i), _, Some(m), None) => Right(Request(i, m, ujson.Obj()))
              case (Some(i), _, Some(m), Some(p: ujson.Obj)) => Right(Request(i, m, p))
              case (Some(i), _, Some(_), Some(_)) => Left(i -> RpcError.invalidParams("'params' must be an object"))

  /** `message` as a user message, checked: role, id, parts, and the context id's form. */
  def message(message: ujson.Obj): Either[RpcError, Message] =
    val fields    = message.value
    val parts     = fields.get("parts").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val contextId = fields.get("contextId").flatMap(_.strOpt)
    val kinds     = parts.map(part => part.objOpt.map(_.keySet.intersect(PartKinds)).getOrElse(Set.empty[String]))
    if !fields.get("role").flatMap(_.strOpt).contains("ROLE_USER") then
      Left(RpcError.invalidParams("the message's role must be ROLE_USER"))
    else if !fields.get("messageId").flatMap(_.strOpt).exists(_.nonEmpty) then
      Left(RpcError.invalidParams("the message has no messageId"))
    else if parts.isEmpty then Left(RpcError.invalidParams("the message has no parts"))
    else if kinds.exists(_.size != 1) then
      Left(RpcError.invalidParams("each part must have exactly one of text, raw, url and data"))
    else if kinds.exists(k => k.contains("raw") || k.contains("url")) then
      Left(RpcError.contentType("file parts (raw, url) are not supported: send text or data"))
    else if contextId.exists(c => !ContextId.matches(c)) then
      Left(RpcError.invalidParams("contextId must match [A-Za-z0-9._:-]{1,128}"))
    else
      val text = parts
        .flatMap(part => part.obj.get("text").flatMap(_.strOpt).orElse(part.obj.get("data").map(d => ujson.write(d))))
        .mkString("\n")
      Right(Message(parts, text, contextId, fields.get("taskId").flatMap(_.strOpt).filter(_.nonEmpty)))

  private val PartKinds = Set("text", "raw", "url", "data")
