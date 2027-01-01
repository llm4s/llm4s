package org.llm4s.mcp

import org.llm4s.error.SimpleError
import org.llm4s.llmconnect.model.{ AssistantMessage, ContentPart, Message, UserMessage }
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.Result
import org.slf4j.Logger
import ujson.Value

import java.util.Base64
import scala.util.{ Failure, Success }

/**
 * A resource as a server offers it (#4224): what `resources/list` says about it, and how to read it.
 *
 * @param resource its `uri`, by which a client asks for it, and the rest of its listing
 * @param read     its contents now, run for each `resources/read` of its `uri`: from several threads at once over HTTP,
 *                 and interrupted when the client cancels the request. A `Left` is answered as an internal error, and
 *                 its message is sent to the client, as a tool's is. If it throws, the client is told only that it
 *                 failed
 */
final case class MCPServedResource private (resource: MCPResource, read: () => Result[Seq[MCPResourceContents]])

object MCPServedResource {
  def apply(resource: MCPResource, read: () => Result[Seq[MCPResourceContents]]): MCPServedResource =
    new MCPServedResource(resource, read)
}

/**
 * A prompt as a server offers it (#4224): what `prompts/list` says about it, and how to fill it in.
 *
 * @param prompt its `name` and `arguments`. A `prompts/get` without one that is `required` is refused before `get` runs
 * @param get    the prompt filled in with the client's arguments, one it does not declare included; run as
 *               [[MCPServedResource]]'s `read` is. Its messages are `UserMessage`s and `AssistantMessage`s without tool
 *               calls. A block of a user message is text, or an image or audio with its bytes. A prompt with anything
 *               else, such as a document or media by URL, is answered as an internal error. Since an MCP message holds
 *               one block, a user message with several becomes several
 */
final case class MCPServedPrompt private (prompt: MCPPrompt, get: Map[String, String] => Result[MCPPromptResult])

object MCPServedPrompt {
  def apply(prompt: MCPPrompt, get: Map[String, String] => Result[MCPPromptResult]): MCPServedPrompt =
    new MCPServedPrompt(prompt, get)
}

/**
 * The answers to the `resources` and `prompts` methods (MCP 2025-06-18), the same on every transport.
 *
 * @param notFound the message for a method the server does not have, as the transport words it for any other
 */
final private[mcp] class ResourceRequests(logger: Logger, notFound: String => String) {
  import ResourceRequests.*

  def listResources(request: JsonRpcRequest, resources: Seq[MCPServedResource]): JsonRpcResponse =
    offered(request, resources)(ok(request, ujson.Obj("resources" -> resources.map(r => listed(r.resource)))))

  /** A server that has resources has no templates: it reads only the URIs it lists. */
  def listTemplates(request: JsonRpcRequest, resources: Seq[MCPServedResource]): JsonRpcResponse =
    offered(request, resources)(ok(request, ujson.Obj("resourceTemplates" -> ujson.Arr())))

  def read(request: JsonRpcRequest, resources: Seq[MCPServedResource]): JsonRpcResponse =
    offered(request, resources) {
      param(request, "uri").flatMap(_.strOpt) match {
        case None      => refused(request, "resources/read needs a uri, a string")
        case Some(uri) =>
          // of two with one uri the last is read, as the last of two tools with one name is called
          resources.findLast(_.resource.uri == uri) match {
            case None =>
              failed(request, UnknownResource, "Resource not found", Some(ujson.Obj("uri" -> uri)))
            case Some(served) =>
              ran(request)(served.read().map(contents => ujson.Obj("contents" -> contents.map(sent))))
          }
      }
    }

  def listPrompts(request: JsonRpcRequest, prompts: Seq[MCPServedPrompt]): JsonRpcResponse =
    offered(request, prompts)(ok(request, ujson.Obj("prompts" -> prompts.map(p => listed(p.prompt)))))

  def getPrompt(request: JsonRpcRequest, prompts: Seq[MCPServedPrompt]): JsonRpcResponse =
    offered(request, prompts) {
      val name = param(request, "name").flatMap(_.strOpt).getOrElse("")
      (prompts.findLast(_.prompt.name == name), arguments(request)) match {
        case (None, _)      => refused(request, s"Unknown prompt: $name")
        case (_, Left(why)) => refused(request, why)
        case (Some(served), Right(named)) =>
          served.prompt.arguments.filter(a => a.required && !named.contains(a.name)).map(_.name) match {
            case Seq() => filled(request, served, named)
            case missing =>
              refused(request, s"Prompt $name needs ${missing.mkString(", ")}")
          }
      }
    }

  private def filled(request: JsonRpcRequest, served: MCPServedPrompt, args: Map[String, String]): JsonRpcResponse =
    ran(request) {
      served.get(args).flatMap { result =>
        messages(result.messages).left.map(SimpleError(_)).map { messages =>
          val body = ujson.Obj("messages" -> messages)
          result.description.foreach(d => body("description") = d)
          body
        }
      }
    }

  /**
   * The result of the application's code, written out within it, since a lazy one runs more of that code. Code that
   * throws is answered as failed, without the exception's text, which it did not choose to send. An interrupt is let
   * through: it cancels the call.
   */
  private def ran(request: JsonRpcRequest)(body: => Result[Value]): JsonRpcResponse =
    MCPServer.attempt(body) match {
      case Success(Right(result)) => ok(request, result)
      case Success(Left(error)) =>
        logger.error(s"${request.method} ${request.id} failed: ${error.message}")
        failed(request, MCPErrorCodes.INTERNAL_ERROR, error.message)
      case Failure(e) =>
        logger.error(s"${request.method} ${request.id} threw ${e.getClass.getSimpleName}", e)
        failed(request, MCPErrorCodes.INTERNAL_ERROR, s"${request.method} failed")
    }

  /** A server without `items` does not have the capability, so it does not know the method. */
  private def offered(request: JsonRpcRequest, items: Seq[Any])(answer: => JsonRpcResponse): JsonRpcResponse =
    if (items.isEmpty) failed(request, MCPErrorCodes.METHOD_NOT_FOUND, notFound(request.method))
    else answer
}

private[mcp] object ResourceRequests {

  /**
   * The specification's code for a `resources/read` of a URI the server does not have (server/resources, "Error
   * Handling"). Its number is also [[MCPErrorCodes.TOOL_EXECUTION_ERROR]]'s, one of llm4s's own, which no server sends.
   */
  val UnknownResource: Int = -32002

  private def param(request: JsonRpcRequest, name: String): Option[Value] =
    request.params.flatMap(_.objOpt).flatMap(_.get(name))

  private def ok(request: JsonRpcRequest, result: Value): JsonRpcResponse =
    JsonRpcResponse(id = request.id, result = Some(result))

  private def failed(request: JsonRpcRequest, code: Int, message: String, data: Option[Value] = None) =
    JsonRpcResponse(id = request.id, error = Some(JsonRpcError(code, message, data)))

  private def refused(request: JsonRpcRequest, why: String): JsonRpcResponse =
    failed(request, MCPErrorCodes.INVALID_PARAMS, why)

  /** The arguments of a `prompts/get`: an object of strings, or none. */
  private def arguments(request: JsonRpcRequest): Either[String, Map[String, String]] =
    param(request, "arguments") match {
      case None | Some(ujson.Null) => Right(Map.empty)
      case Some(ujson.Obj(fields)) =>
        fields.collectFirst { case (name, value) if value.strOpt.isEmpty => name } match {
          case Some(name) => Left(s"Prompt argument $name is not a string")
          case None       => Right(fields.iterator.map { case (name, value) => name -> value.str }.toMap)
        }
      case Some(_) => Left("Prompt arguments must be an object of strings")
    }

  private def fields(required: (String, Value)*)(optional: (String, Option[Value])*): ujson.Obj = {
    val obj = ujson.Obj()
    required.foreach { case (name, value) => obj(name) = value }
    optional.foreach { case (name, value) => value.foreach(v => obj(name) = v) }
    obj
  }

  private def str(value: Option[String]): Option[Value] = value.map(ujson.Str(_))

  private def listed(r: MCPResource): Value =
    fields("uri" -> r.uri, "name" -> r.name)(
      "title"       -> str(r.title),
      "description" -> str(r.description),
      "mimeType"    -> str(r.mimeType),
      // a JSON number, not ujson's rendering of a Long, which is a string
      "size" -> r.size.map(n => ujson.Num(n.toDouble))
    )

  private def listed(p: MCPPrompt): Value =
    fields("name" -> p.name)(
      "title"       -> str(p.title),
      "description" -> str(p.description),
      "arguments" -> Option.when(p.arguments.nonEmpty)(
        ujson.Arr.from(p.arguments.map { a =>
          fields("name" -> a.name, "required" -> a.required)(
            "title"       -> str(a.title),
            "description" -> str(a.description)
          )
        })
      )
    )

  private def sent(contents: MCPResourceContents): Value = contents match {
    case MCPResourceContents.Text(uri, mimeType, text) =>
      fields("uri" -> uri, "text" -> text)("mimeType" -> str(mimeType))
    case MCPResourceContents.Blob(uri, mimeType, bytes) =>
      fields("uri" -> uri, "blob" -> base64(bytes.toArray))("mimeType" -> str(mimeType))
  }

  private def base64(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)

  /** `messages` as MCP's, one content block each; a `Left` names the first that cannot be sent. */
  private def messages(messages: Seq[Message]): Either[String, Vector[Value]] =
    messages.zipWithIndex.foldLeft[Either[String, Vector[Value]]](Right(Vector.empty)) { case (acc, (message, i)) =>
      def none(what: String): Either[String, Nothing] =
        Left(s"Message ${i + 1} of the prompt $what, which cannot be sent")
      acc.flatMap { done =>
        message match {
          case u: UserMessage if u.parts.isEmpty => none("has no content")
          case u: UserMessage =>
            u.parts.foldLeft[Either[String, Vector[Value]]](Right(done)) { (acc, part) =>
              acc.flatMap(d => block(part).fold(none(unsendable(part)))(b => Right(d :+ said("user", b))))
            }
          case a: AssistantMessage if a.toolCalls.isEmpty =>
            Right(done :+ said("assistant", textBlock(a.text.getOrElse(""))))
          case _: AssistantMessage => none("has tool calls")
          case other               => none(s"is a ${other.role.name} message")
        }
      }
    }

  private def said(role: String, content: Value): Value = ujson.Obj("role" -> role, "content" -> content)

  private def textBlock(text: String): Value = ujson.Obj("type" -> "text", "text" -> text)

  private def block(part: ContentPart): Option[Value] = part match {
    case ContentPart.Text(text)               => Some(textBlock(text))
    case ContentPart.Image(source, mediaType) => media("image", source, mediaType)
    case ContentPart.Audio(source, mediaType) => media("audio", source, mediaType)
    case _: ContentPart.Document              => None
  }

  private def media(kind: String, source: MediaSource, mediaType: MediaType): Option[Value] = source match {
    case MediaSource.Inline(bytes) =>
      val data = base64(IArray.genericWrapArray(bytes).toArray)
      Some(ujson.Obj("type" -> kind, "data" -> data, "mimeType" -> mediaType.mimeType))
    case _ => None
  }

  private def unsendable(part: ContentPart): String = part match {
    case _: ContentPart.Document => "has a document"
    case _                       => "has media without its bytes"
  }
}
