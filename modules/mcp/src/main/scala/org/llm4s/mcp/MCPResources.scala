package org.llm4s.mcp

import org.llm4s.error.{ LLMError, SimpleError }
import org.llm4s.llmconnect.model.{ AssistantMessage, ContentPart, Message, UserMessage }
import org.llm4s.media.{ AudioMediaType, ImageMediaType, MediaSource, MediaType }
import org.llm4s.types.Result
import ujson.Value

import java.util.Base64
import scala.collection.immutable.ArraySeq
import scala.util.Try

/**
 * A resource an MCP server lists (`resources/list`, MCP 2025-06-18): data the server offers by `uri`, read with
 * [[MCPClient.readResource]].
 *
 * @param uri         the resource's URI, as the server names it
 * @param name        its name
 * @param title       a name for display, when the server gives one
 * @param description what it is, when the server says
 * @param mimeType    its MIME type, when the server says
 * @param size        its size in bytes, when the server says
 *
 * The specification's `annotations` (audience, priority, last change) are not read.
 */
final case class MCPResource private (
  uri: String,
  name: String,
  title: Option[String],
  description: Option[String],
  mimeType: Option[String],
  size: Option[Long]
) {
  def withUri(uri: String): MCPResource                         = copy(uri = uri)
  def withName(name: String): MCPResource                       = copy(name = name)
  def withTitle(title: String): MCPResource                     = copy(title = Some(title))
  def withTitle(title: Option[String]): MCPResource             = copy(title = title)
  def withDescription(description: String): MCPResource         = copy(description = Some(description))
  def withDescription(description: Option[String]): MCPResource = copy(description = description)
  def withMimeType(mimeType: String): MCPResource               = copy(mimeType = Some(mimeType))
  def withMimeType(mimeType: Option[String]): MCPResource       = copy(mimeType = mimeType)
  def withSize(size: Long): MCPResource                         = copy(size = Some(size))
  def withSize(size: Option[Long]): MCPResource                 = copy(size = size)
}

object MCPResource {

  /** A resource of which only the `uri` and the `name` are known; the `with` methods add the rest. */
  def apply(uri: String, name: String): MCPResource = new MCPResource(uri, name, None, None, None, None)
}

/**
 * A family of resources an MCP server offers by an RFC 6570 URI template (`resources/templates/list`): a URI the
 * template expands to can be read with [[MCPClient.readResource]].
 */
final case class MCPResourceTemplate private (
  uriTemplate: String,
  name: String,
  title: Option[String],
  description: Option[String],
  mimeType: Option[String]
) {
  def withUriTemplate(uriTemplate: String): MCPResourceTemplate         = copy(uriTemplate = uriTemplate)
  def withName(name: String): MCPResourceTemplate                       = copy(name = name)
  def withTitle(title: String): MCPResourceTemplate                     = copy(title = Some(title))
  def withTitle(title: Option[String]): MCPResourceTemplate             = copy(title = title)
  def withDescription(description: String): MCPResourceTemplate         = copy(description = Some(description))
  def withDescription(description: Option[String]): MCPResourceTemplate = copy(description = description)
  def withMimeType(mimeType: String): MCPResourceTemplate               = copy(mimeType = Some(mimeType))
  def withMimeType(mimeType: Option[String]): MCPResourceTemplate       = copy(mimeType = mimeType)
}

object MCPResourceTemplate {

  /** A template of which only the `uriTemplate` and the `name` are known; the `with` methods add the rest. */
  def apply(uriTemplate: String, name: String): MCPResourceTemplate =
    new MCPResourceTemplate(uriTemplate, name, None, None, None)
}

/** What [[MCPClient.readResource]] returns: one resource's text, or its bytes. */
sealed trait MCPResourceContents {
  def uri: String
  def mimeType: Option[String]
}

object MCPResourceContents {

  /** A resource's contents as text. */
  final case class Text private (uri: String, mimeType: Option[String], text: String) extends MCPResourceContents {
    def withUri(uri: String): Text                   = copy(uri = uri)
    def withMimeType(mimeType: String): Text         = copy(mimeType = Some(mimeType))
    def withMimeType(mimeType: Option[String]): Text = copy(mimeType = mimeType)
    def withText(text: String): Text                 = copy(text = text)
  }

  object Text {
    def apply(uri: String, text: String): Text = new Text(uri, None, text)
  }

  /** A resource's contents as bytes, decoded from the base64 `blob` the server sent. */
  final case class Blob private (uri: String, mimeType: Option[String], bytes: ArraySeq[Byte])
      extends MCPResourceContents {
    def withUri(uri: String): Blob                   = copy(uri = uri)
    def withMimeType(mimeType: String): Blob         = copy(mimeType = Some(mimeType))
    def withMimeType(mimeType: Option[String]): Blob = copy(mimeType = mimeType)
    def withBytes(bytes: ArraySeq[Byte]): Blob       = copy(bytes = bytes)

    override def toString: String = s"Blob($uri, $mimeType, ${bytes.length} bytes)"
  }

  object Blob {
    def apply(uri: String, bytes: ArraySeq[Byte]): Blob = new Blob(uri, None, bytes)
  }
}

/** An argument an MCP prompt takes; `required` is `false` unless the server says otherwise. */
final case class MCPPromptArgument private (
  name: String,
  title: Option[String],
  description: Option[String],
  required: Boolean
) {
  def withName(name: String): MCPPromptArgument                       = copy(name = name)
  def withTitle(title: String): MCPPromptArgument                     = copy(title = Some(title))
  def withTitle(title: Option[String]): MCPPromptArgument             = copy(title = title)
  def withDescription(description: String): MCPPromptArgument         = copy(description = Some(description))
  def withDescription(description: Option[String]): MCPPromptArgument = copy(description = description)
  def withRequired(required: Boolean): MCPPromptArgument              = copy(required = required)
}

object MCPPromptArgument {

  /** An optional argument; the `with` methods add the rest. */
  def apply(name: String): MCPPromptArgument = new MCPPromptArgument(name, None, None, required = false)
}

/** A prompt an MCP server lists (`prompts/list`), filled in with [[MCPClient.getPrompt]]. */
final case class MCPPrompt private (
  name: String,
  title: Option[String],
  description: Option[String],
  arguments: Seq[MCPPromptArgument]
) {
  def withName(name: String): MCPPrompt                           = copy(name = name)
  def withTitle(title: String): MCPPrompt                         = copy(title = Some(title))
  def withTitle(title: Option[String]): MCPPrompt                 = copy(title = title)
  def withDescription(description: String): MCPPrompt             = copy(description = Some(description))
  def withDescription(description: Option[String]): MCPPrompt     = copy(description = description)
  def withArguments(arguments: Seq[MCPPromptArgument]): MCPPrompt = copy(arguments = arguments)
}

object MCPPrompt {

  /** A prompt without arguments; the `with` methods add the rest. */
  def apply(name: String): MCPPrompt = new MCPPrompt(name, None, None, Seq.empty)
}

/**
 * A prompt a server filled in (`prompts/get`), as llm4s messages: each of the server's messages is a `UserMessage` or
 * an `AssistantMessage`, in order. Their text is the server's, and as untrusted as a tool's result.
 */
final case class MCPPromptResult private (description: Option[String], messages: Seq[Message]) {
  def withDescription(description: String): MCPPromptResult         = copy(description = Some(description))
  def withDescription(description: Option[String]): MCPPromptResult = copy(description = description)
  def withMessages(messages: Seq[Message]): MCPPromptResult         = copy(messages = messages)
}

object MCPPromptResult {
  def apply(messages: Seq[Message]): MCPPromptResult = new MCPPromptResult(None, messages)
}

/** Reading the replies of the `resources` and `prompts` methods (MCP 2025-06-18). */
private[mcp] object MCPResources {

  private def str(fields: collection.Map[String, Value], name: String): Option[String] =
    fields.get(name).flatMap(_.strOpt)

  private def text(fields: collection.Map[String, Value], name: String): Option[String] =
    str(fields, name).filter(_.nonEmpty)

  private val MaxExactSize = 9007199254740992.0 // 2^53

  /**
   * Base64 as servers send it: the standard alphabet the specification means, and also the URL-safe one (older Python
   * SDK servers send it) and line breaks. `None` for anything else.
   */
  private def decoded(base64: String): Option[Array[Byte]] = {
    val standard = base64.filterNot(c => c == '\r' || c == '\n').replace('-', '+').replace('_', '/')
    Try(Base64.getDecoder.decode(standard)).toOption
  }

  /** Text for an error message, as the transports report a server's: redacted, and cut to a bound. */
  def shown(serverText: String): String = PayloadLog.preview(serverText)

  /** A listed resource, or `None` for an entry without a `uri` or a `name`. */
  def resource(entry: Value): Option[MCPResource] =
    entry.objOpt.flatMap { f =>
      for {
        uri  <- text(f, "uri")
        name <- text(f, "name")
      } yield MCPResource(uri, name)
        .withTitle(text(f, "title"))
        .withDescription(text(f, "description"))
        .withMimeType(text(f, "mimeType"))
        // a JSON number is a Double here: past 2^53 it no longer says which size was meant
        .withSize(f.get("size").flatMap(_.numOpt).filter(n => n >= 0 && n.isWhole && n <= MaxExactSize).map(_.toLong))
    }

  /** A listed resource template, or `None` for an entry without a `uriTemplate` or a `name`. */
  def template(entry: Value): Option[MCPResourceTemplate] =
    entry.objOpt.flatMap { f =>
      for {
        uriTemplate <- text(f, "uriTemplate")
        name        <- text(f, "name")
      } yield MCPResourceTemplate(uriTemplate, name)
        .withTitle(text(f, "title"))
        .withDescription(text(f, "description"))
        .withMimeType(text(f, "mimeType"))
    }

  /** A listed prompt, or `None` for an entry without a `name`; an argument without a name is left out. */
  def prompt(entry: Value): Option[MCPPrompt] =
    entry.objOpt.flatMap { f =>
      text(f, "name").map { name =>
        val arguments = f.get("arguments").flatMap(_.arrOpt).toSeq.flatten.flatMap(_.objOpt).flatMap { a =>
          text(a, "name").map { argument =>
            MCPPromptArgument(argument)
              .withTitle(text(a, "title"))
              .withDescription(text(a, "description"))
              .withRequired(a.get("required").flatMap(_.boolOpt).contains(true))
          }
        }
        MCPPrompt(name)
          .withTitle(text(f, "title"))
          .withDescription(text(f, "description"))
          .withArguments(arguments)
      }
    }

  /**
   * The `contents` of a `resources/read` reply. An entry is text when it has `text`, bytes when it has a base64
   * `blob`; an entry with neither, or a blob that is not base64, makes the whole reply a `Left`, so a caller never
   * gets part of a resource as if it were all of it.
   */
  def contents(result: Value, uri: String): Result[Seq[MCPResourceContents]] = {
    def bad(why: String): LLMError = SimpleError(s"Unreadable resources/read reply for ${shown(uri)}: $why")
    result.objOpt.flatMap(_.get("contents")).flatMap(_.arrOpt) match {
      case None => Left(bad("no contents array"))
      case Some(entries) =>
        entries.toSeq.foldLeft[Result[Vector[MCPResourceContents]]](Right(Vector.empty)) { (acc, entry) =>
          acc.flatMap { read =>
            val f        = entry.objOpt.getOrElse(collection.mutable.LinkedHashMap.empty[String, Value])
            val entryUri = text(f, "uri").getOrElse(uri)
            val mime     = text(f, "mimeType")
            (str(f, "text"), str(f, "blob")) match {
              case (Some(t), _) => Right(read :+ MCPResourceContents.Text(entryUri, t).withMimeType(mime))
              case (None, Some(blob)) =>
                decoded(blob)
                  .toRight(bad(s"the blob of ${shown(entryUri)} is not base64"))
                  .map(bytes =>
                    read :+ MCPResourceContents.Blob(entryUri, ArraySeq.unsafeWrapArray(bytes)).withMimeType(mime)
                  )
              case (None, None) => Left(bad(s"an entry for ${shown(entryUri)} has neither text nor blob"))
            }
          }
        }
    }
  }

  /**
   * A `prompts/get` reply as llm4s messages. A user message keeps an image or audio block whose MIME type core knows,
   * within core's inline bound, as a content part; every other block, and every block of an assistant message, is
   * text, described as a tool result's block is ([[MCPClientImpl.contentText]]). A role other than `user` or
   * `assistant`, a message without a content block, or a text block without its text, makes the reply a
   * `Left`.
   */
  def promptResult(result: Value, name: String): Result[MCPPromptResult] = {
    def bad(why: String): LLMError = SimpleError(s"Unreadable prompts/get reply for prompt ${shown(name)}: $why")
    result.objOpt.flatMap(f => f.get("messages").flatMap(_.arrOpt).map(f -> _)) match {
      case None => Left(bad("no messages array"))
      case Some((fields, entries)) =>
        entries.toSeq.zipWithIndex
          .foldLeft[Result[Vector[Message]]](Right(Vector.empty)) { case (acc, (entry, index)) =>
            acc.flatMap { messages =>
              val f = entry.objOpt.getOrElse(collection.mutable.LinkedHashMap.empty[String, Value])
              (str(f, "role"), f.get("content").filter(_.objOpt.isDefined)) match {
                case (Some("user" | "assistant"), Some(content))
                    if str(content.obj, "type").contains("text") && str(content.obj, "text").isEmpty =>
                  Left(bad(s"message ${index + 1} has a text block without text"))
                case (Some("user"), Some(content)) => Right(messages :+ UserMessage(Vector(part(content))))
                case (Some("assistant"), Some(content)) =>
                  Right(messages :+ AssistantMessage(MCPClientImpl.contentText(Seq(content))))
                case (Some("user" | "assistant"), None) => Left(bad(s"message ${index + 1} has no content block"))
                case (other, _) =>
                  Left(bad(s"message ${index + 1} has role ${other.fold("(none)")(shown)}, not user or assistant"))
              }
            }
          }
          .map(messages => MCPPromptResult(messages).withDescription(text(fields, "description")))
    }
  }

  /** A user message's content block as a part: media core can carry, else its description as text. */
  private def part(block: Value): ContentPart = {
    val f      = block.objOpt.getOrElse(collection.mutable.LinkedHashMap.empty[String, Value])
    val mime   = str(f, "mimeType").flatMap(MediaType.fromMimeType)
    def source = str(f, "data").flatMap(decoded).map(b => MediaSource.Inline(IArray.from(b)))
    val media = (str(f, "type"), mime) match {
      case (Some("image"), Some(t: ImageMediaType)) => source.flatMap(ContentPart.image(_, t).toOption)
      case (Some("audio"), Some(t: AudioMediaType)) => source.flatMap(ContentPart.audio(_, t).toOption)
      case _                                        => None
    }
    media.getOrElse(ContentPart.Text(MCPClientImpl.contentText(Seq(block))))
  }
}
