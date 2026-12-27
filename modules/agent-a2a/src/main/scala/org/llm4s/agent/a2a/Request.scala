package org.llm4s.agent.a2a

import scala.util.Try

/** One JSON-RPC 2.0 request: its id, method and params object. */
final private[a2a] case class Request(id: ujson.Value, method: String, params: ujson.Obj)

private[a2a] object Request:

  /** A user message: its parts, its text, and the context and task it names. */
  final case class Message(parts: Vector[ujson.Value], text: String, contextId: Option[String], taskId: Option[String])

  /** `[A-Za-z0-9._:-]{1,128}`: a context id is the last segment of its thread's id ([[A2aScope.threadId]]). */
  private val ContextId = "[A-Za-z0-9._:-]{1,128}".r

  /** How deep a request's JSON may nest. A request the adapter reads nests a tool's arguments under five levels. */
  val MaxDepth = 64

  /**
   * `body` as a request, or the error to answer with and the id to answer it under (`null` when unknown); `Left(None)`
   * for a notification, a request with no `id`, which JSON-RPC leaves unanswered. A body longer than `maxChars` or
   * nested deeper than [[MaxDepth]] is refused before it is parsed, so reading and writing its JSON stays within the
   * stack.
   */
  def parse(body: String, maxChars: Int): Either[Option[(ujson.Value, RpcError)], Request] =
    if body.length > maxChars then
      Left(Some(ujson.Null -> RpcError.invalidRequest(s"the request is longer than $maxChars characters")))
    else if tooDeep(body) then
      Left(Some(ujson.Null -> RpcError.invalidRequest(s"the request nests JSON deeper than $MaxDepth levels")))
    else parsed(body)

  /** Whether `body`'s brackets, outside its strings, open more than [[MaxDepth]] deep; reads no further than that. */
  private def tooDeep(body: String): Boolean =
    var depth    = 0
    var deepest  = 0
    var inString = false
    var i        = 0
    while i < body.length && deepest <= MaxDepth do
      body.charAt(i) match
        case '\\' if inString => i += 1
        case '"'              => inString = !inString
        case '[' | '{' if !inString =>
          depth += 1
          deepest = math.max(deepest, depth)
        case ']' | '}' if !inString => depth -= 1
        case _                      => ()
      i += 1
    deepest > MaxDepth

  private def parsed(body: String): Either[Option[(ujson.Value, RpcError)], Request] =
    def refuse(id: ujson.Value, error: RpcError) = Left(Some(id -> error))
    Try(ujson.read(body)).toOption match
      case None => refuse(ujson.Null, RpcError.parse("the body is not JSON"))
      case Some(json) =>
        json.objOpt match
          case None =>
            refuse(ujson.Null, RpcError.invalidRequest("a request is a JSON object; batches are not supported"))
          // a notification is a well-formed request without an id; a malformed one is answered, under a null id
          case Some(obj)
              if !obj.contains("id") && obj.get("jsonrpc").contains(ujson.Str(Wire.Version)) &&
                obj.get("method").exists(_.strOpt.isDefined) =>
            Left(None)
          case Some(obj) =>
            val id = obj.get("id").collect { case v @ (ujson.Str(_) | ujson.Num(_)) => v }
            (id, obj.get("jsonrpc"), obj.get("method").flatMap(_.strOpt), obj.get("params")) match
              case (None, _, _, _) =>
                refuse(ujson.Null, RpcError.invalidRequest("'id' must be a string or a number"))
              case (Some(i), v, _, _) if !v.contains(ujson.Str(Wire.Version)) =>
                refuse(i, RpcError.invalidRequest("'jsonrpc' must be \"2.0\""))
              case (Some(i), _, None, _)       => refuse(i, RpcError.invalidRequest("'method' must be a string"))
              case (Some(i), _, Some(m), None) => Right(Request(i, m, ujson.Obj()))
              case (Some(i), _, Some(m), Some(p: ujson.Obj)) => Right(Request(i, m, p))
              case (Some(i), _, Some(_), Some(_)) => refuse(i, RpcError.invalidParams("'params' must be an object"))

  /**
   * `message` as a user message, checked: role, id, parts, and the context id's form. An empty `contextId` or `taskId`
   * is one that is not set: both are plain strings in A2A's Protocol Buffer definition, where the two are the same.
   */
  def message(message: ujson.Obj): Either[RpcError, Message] =
    for
      contextId <- Field(message, "contextId", "a string")(_.strOpt)
      taskId    <- Field(message, "taskId", "a string")(_.strOpt)
      checked   <- wellFormed(message, contextId.filter(_.nonEmpty), taskId.filter(_.nonEmpty))
    yield checked

  private def wellFormed(
    message: ujson.Obj,
    contextId: Option[String],
    taskId: Option[String]
  ): Either[RpcError, Message] =
    val fields = message.value
    val parts  = fields.get("parts").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val kinds  = parts.map(kindsOf)
    if !fields.get("role").flatMap(_.strOpt).contains("ROLE_USER") then
      Left(RpcError.invalidParams("the message's role must be ROLE_USER"))
    else if !fields.get("messageId").flatMap(_.strOpt).exists(_.nonEmpty) then
      Left(RpcError.invalidParams("the message has no messageId"))
    else if parts.isEmpty then Left(RpcError.invalidParams("the message has no parts"))
    else if kinds.exists(_.size != 1) then
      Left(RpcError.invalidParams("each part must have exactly one of text, raw, url and data"))
    else if kinds.exists(k => k.contains("raw") || k.contains("url")) then
      Left(RpcError.contentType("file parts (raw, url) are not supported: send text or data"))
    else if parts.exists(part => kindsOf(part)("text") && part("text").strOpt.isEmpty) then
      Left(RpcError.invalidParams("a part's text must be a string"))
    else if contextId.exists(c => !ContextId.matches(c)) then
      Left(RpcError.invalidParams("contextId must match [A-Za-z0-9._:-]{1,128}"))
    else
      val text = parts
        .flatMap(part => part.obj.get("text").flatMap(_.strOpt).orElse(part.obj.get("data").map(d => ujson.write(d))))
        .mkString("\n")
      Right(Message(parts, text, contextId, taskId))

  /** The kinds of content `part` has. Null is a kind that is not set, except for `data`, whose value may be null. */
  private def kindsOf(part: ujson.Value): Set[String] =
    part.objOpt.fold(Set.empty[String])(p => PartKinds.filter(k => p.get(k).exists(v => k == "data" || !v.isNull)))

  private val PartKinds = Set("text", "raw", "url", "data")
