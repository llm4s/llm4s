package org.llm4s.mcp

import cats.implicits._
import org.llm4s.error.{ LLMError, SimpleError }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolFunction, ToolHandlerError, ToolHints }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import ujson.Value

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Try

/**
 * The tool by which a model reads a server's resources (#4224), offered by an [[MCPToolRegistry]] for a server whose
 * config has [[MCPServerConfig.resourceTool]].
 */
private[mcp] object MCPResourceTool {

  private val logger = LoggerFactory.getLogger(getClass)

  /** Its name, before the server's prefix. */
  val Name: String = "read_resource"

  /**
   * llm4s's own hints, not the server's, so they hold for a server whose annotations are not trusted: reading changes
   * nothing, and what it returns is the server's.
   */
  val Hints: ToolHints =
    ToolHints.default.withReadOnly(true).withDestructive(false).withIdempotent(true).withOpenWorld(true)

  /** The most listed URIs a refusal names, for the model to choose from. */
  private val MaxSuggested = 20

  /**
   * The tool, offered as `name`, for the server called `serverName`; `read` gives the text for a URI. The model is given
   * at most `maxChars` characters of that text, or of the error.
   */
  def apply(name: String, serverName: String, maxChars: Int)(read: String => Result[String]): Result[ToolFunction[?]] =
    ToolBuilder[String](
      name,
      s"Reads a resource of the MCP server '$serverName' by its URI: one the server lists, one that fills in a " +
        "template it lists, or one a result of its tools gave as a resource or a resource link.",
      Schema
        .`object`[Map[String, Any]]("The resource to read")
        .withRequiredField(
          "uri",
          Schema.string("The resource's URI, exactly as the server gave it, or a template filled in")
        )
    ).withHandler(params =>
      params
        .getString("uri")
        .flatMap(uri =>
          read(uri).bimap(
            e => ToolHandlerError.failed(MCPClientImpl.limited(e.message, maxChars)),
            MCPClientImpl.limited(_, maxChars)
          )
        )
    ).build()

  /**
   * `contents` as the model reads them: one text as it is; several each introduced by its URI, and binary data
   * described, both as a tool's result has them ([[MCPClientImpl.contentText]]).
   */
  def text(uri: String, contents: Seq[MCPResourceContents]): String = contents match {
    case Seq()                                    => s"[resource ${MCPResources.shown(uri)} (empty)]"
    case Seq(MCPResourceContents.Text(_, _, one)) => one
    case several                                  => MCPClientImpl.contentText(several.map(embedded))
  }

  private def embedded(contents: MCPResourceContents): Value = {
    val resource = ujson.Obj("uri" -> contents.uri)
    contents.mimeType.foreach(m => resource("mimeType") = m)
    contents match {
      case t: MCPResourceContents.Text => resource("text") = t.text
      case _: MCPResourceContents.Blob => ()
    }
    ujson.Obj("type" -> "resource", "resource" -> resource)
  }

  /** Why `uri` is not read, with URIs that would be. */
  def refusal(uri: String, serverName: String, listing: Listing): LLMError = {
    def some(what: String, all: Seq[String]) = {
      val more = if (all.size > MaxSuggested) s", and ${all.size - MaxSuggested} more" else ""
      if (all.isEmpty) "" else s". $what ${all.take(MaxSuggested).map(MCPResources.shown).mkString(", ")}$more"
    }
    val hint = some("It lists", listing.uris) + some("Its templates to fill in are", listing.templates.map(_.template))
    SimpleError(
      s"${MCPResources.shown(uri)} is not a resource that MCP server $serverName listed, or that its tools gave$hint"
    )
  }

  /** What a server lists, as asked at one time; `failure` when it could not list its resources. */
  final class Listing(val uris: Vector[String], val templates: Vector[UriTemplate], val failure: Option[LLMError]) {
    private val known = uris.toSet

    def covers(uri: String): Boolean = known.contains(uri) || templates.exists(_.matches(uri))
  }

  /**
   * The resources and templates a server lists, as last asked. Asked again for a URI they do not cover, since a server
   * may have added it. One lasts as long as the registry's listing of the server's tools.
   *
   * @param serverName the server, for the log
   */
  final class Listed(serverName: String) {
    @volatile private var last = new Listing(Vector.empty, Vector.empty, None)
    private val warned         = new AtomicBoolean(false)

    def covers(uri: String): Boolean = last.covers(uri)

    /**
     * Asks `client` for both lists. One it fails to answer stays as it was: a server need not have templates, and one
     * that is busy still has what it listed.
     */
    def refresh(client: MCPClient): Listing = {
      val resources = client.listResources()
      val templates = client.listResourceTemplates()
      val before    = last
      val now = new Listing(
        resources.fold(_ => before.uris, _.map(_.uri).toVector),
        templates.fold(_ => before.templates, usable),
        resources.left.toOption
      )
      last = now
      now
    }

    private def usable(templates: Seq[MCPResourceTemplate]): Vector[UriTemplate] = {
      val all = templates.flatMap(t => UriTemplate.of(t.uriTemplate)).toVector
      if (all.size > MaxTemplates && warned.compareAndSet(false, true))
        logger.warn(
          s"MCP server '$serverName' lists ${all.size} resource templates; its $Name tool reads by the first $MaxTemplates"
        )
      all.take(MaxTemplates)
    }
  }

  /**
   * The URIs a server's tool results gave, as a `resource_link` or an embedded `resource`: the specification says a
   * link need not be of a listed resource. The server chooses them, so at most `max` are kept, the newest, and none
   * longer than [[MaxUriLength]].
   */
  final class Linked(max: Int = MaxLinked) {
    private val uris = scala.collection.mutable.LinkedHashSet.empty[String]

    def addFrom(content: Seq[Value]): Unit = synchronized {
      content.flatMap(linkOf).filter(uri => uri.nonEmpty && uri.length <= MaxUriLength).foreach { uri =>
        uris.remove(uri) // to the end: the newest
        uris.add(uri)
        if (uris.size > max) uris.headOption.foreach(uris.remove)
      }
    }

    def contains(uri: String): Boolean = synchronized(uris.contains(uri))
  }

  val MaxLinked: Int    = 1000
  val MaxUriLength: Int = 2048

  /** The most templates kept of a server's, and the most expressions in one: they bound what matching a URI costs. */
  val MaxTemplates: Int   = 200
  val MaxExpressions: Int = 20

  private def linkOf(block: Value): Option[String] = {
    val fields = block.objOpt
    fields.flatMap(_.get("type")).flatMap(_.strOpt) match {
      case Some("resource_link") => fields.flatMap(_.get("uri")).flatMap(_.strOpt)
      case Some("resource") =>
        fields.flatMap(_.get("resource")).flatMap(_.objOpt).flatMap(_.get("uri")).flatMap(_.strOpt)
      case _ => None
    }
  }

  /**
   * An RFC 6570 template of literals and simple `{name}` expressions. An expression expands to unreserved characters
   * and percent-encoded ones, so its value never has a `/` that is not encoded.
   */
  final class UriTemplate private (val template: String, parts: Vector[UriTemplate.Part]) {
    import UriTemplate.*

    /**
     * Whether `uri` is an expansion of the template, no expression empty, that names nothing outside what the template
     * describes. A value must not start with an encoded `/` or `\`, which a server may take for a path from the root,
     * nor have `.` or `..` as one of the names that those separate. A URI that could be read as having such a value is
     * refused, since the server may read it so.
     */
    def matches(uri: String): Boolean =
      uri.length <= MaxUriLength && startsAsTemplate(uri) && !unsafe(uri) && {
        val tokens = Token.allOf(uri)
        val start  = new Array[Int](uri.length + 1)
        start(0) = Fits
        // where the parts so far can end, and whether with a bad value; each part is one pass over the URI
        parts.foldLeft(start) {
          case (ends, Part.Literal(text)) => afterLiteral(uri, ends, text)
          case (ends, Part.Expression)    => afterExpression(tokens, ends)
        }(uri.length) == Fits
      }

    private def startsAsTemplate(uri: String): Boolean = parts.headOption match {
      case Some(Part.Literal(text)) => uri.startsWith(text)
      case _                        => true
    }
  }

  object UriTemplate {
    enum Part {
      case Literal(text: String)
      case Expression
    }

    private val Simple = """\{[A-Za-z0-9_.%]+\}""".r

    /**
     * `template`, or `None` when it has another kind of expression (`{+path}`, `{?q}`, `{a,b}`) or a stray brace, or is
     * over [[MaxUriLength]] or [[MaxExpressions]].
     */
    def of(template: String): Option[UriTemplate] = {
      val short    = template.length <= MaxUriLength
      val literals = if (short) Simple.split(template) else Array.empty[String]
      val count    = if (short) Simple.findAllIn(template).size else 0
      Option.when(count > 0 && count <= MaxExpressions && !literals.exists(l => l.contains('{') || l.contains('}'))) {
        // `split` drops the empty strings at the end, never one between two expressions
        val parts = (0 to count).flatMap { i =>
          val text = literals.lift(i).filter(_.nonEmpty).map(Part.Literal(_))
          text ++ Option.when(i < count)(Part.Expression)
        }
        new UriTemplate(template, parts.toVector)
      }
    }

    // What is known of the ways to read a URI up to a position, as bits: one has only good values, one has a bad one
    private val Fits = 1
    private val Bad  = 2

    private def afterLiteral(uri: String, ends: Array[Int], text: String): Array[Int] = {
      val next = new Array[Int](ends.length)
      ends.indices.foreach(i => if (ends(i) != 0 && uri.startsWith(text, i)) next(i + text.length) = ends(i))
      next
    }

    private def afterExpression(tokens: Array[Token], ends: Array[Int]): Array[Int] = {
      val next = new Array[Int](ends.length)
      // by position, then by how far the current name of the value has got: the ways to be there
      val at = Array.fill(ends.length)(new Array[Int](Name.values.length))
      ends.indices.foreach { i =>
        val here = at(i)
        Name.values.foreach { name =>
          val ways = here(name.ordinal)
          if (ways != 0) next(i) |= (if (name.isDots) Bad else ways)
        }
        here(Name.Start.ordinal) |= ends(i)
        Option(tokens.lift(i).orNull).foreach { token =>
          Name.values.foreach { name =>
            val ways = here(name.ordinal)
            if (ways != 0) {
              val (then_, bad) = name.after(token.char)
              at(i + token.length)(then_.ordinal) |= (if (bad) Bad else ways)
            }
          }
        }
      }
      next
    }

    /** How far the name being read has got, between the start or a separator and the next separator or the end. */
    private enum Name {
      case Start, New, Dot, DotDot, Other

      /** Whether a name that ends here is `.` or `..`. */
      def isDots: Boolean = this == Dot || this == DotDot

      /** Where `c` leads, and whether it makes the value bad. */
      def after(c: Char): (Name, Boolean) = c match {
        case '/' | '\\'                 => (New, isDots || this == Start)
        case '.'                        => (dotted, false)
        case c if isDots && endsDots(c) => (Other, true)
        case _                          => (Other, false)
      }

      private def dotted: Name = this match {
        case Start | New => Dot
        case Dot         => DotDot
        case _           => Other
      }
    }

    /** What some servers end a `..` at, as they do at a separator: a path parameter, or a space. */
    private def endsDots(c: Char): Boolean = c == ';' || c == ' '

    /** One character of a value: itself, or the byte that `%hh` encodes. */
    final private class Token(val char: Char, val length: Int)

    private object Token {

      /** The token that starts at each position of `uri`, `null` where none does. */
      def allOf(uri: String): Array[Token] = Array.tabulate(uri.length) { i =>
        val c = uri.charAt(i)
        if (c == '%') {
          val high = if (i + 2 < uri.length) Character.digit(uri.charAt(i + 1), 16) else -1
          val low  = if (i + 2 < uri.length) Character.digit(uri.charAt(i + 2), 16) else -1
          if (high >= 0 && low >= 0) new Token((high * 16 + low).toChar, 3) else null
        } else if (unreserved(c)) new Token(c, 1)
        else null
      }

      private def unreserved(c: Char): Boolean =
        (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "-._~".indexOf(c.toInt) >= 0
    }

    /**
     * Whether a path segment of `uri`, decoded, is `.` or `..`, which a value beside a literal `.` can make; or `uri` is
     * not UTF-8, some of which a lenient decoder reads as a `.` or a `/`; or it has a control character, at which a server
     * may cut it short.
     */
    private def unsafe(uri: String): Boolean =
      Try(URLDecoder.decode(uri.replace("+", "%2B"), StandardCharsets.UTF_8)).toOption.forall(decoded =>
        decoded.exists(c => c == '\uFFFD' || Character.isISOControl(c)) || decoded.split("[/\\\\?#]").exists {
          segment =>
            val name = segment.takeWhile(c => !endsDots(c))
            name == "." || name == ".."
        }
      )
  }
}
