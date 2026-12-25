package org.llm4s.toolapi.builtin.core

import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson
import upickle.default._

import upickle.core.BufferedValue

import scala.annotation.tailrec
import scala.util.Try

/**
 * Result from JSON operations.
 */
case class JSONResult(
  success: Boolean,
  result: ujson.Value,
  formatted: String
)

object JSONResult {
  // ujson.Value has built-in serialization support via upickle
  implicit val jsonResultRW: ReadWriter[JSONResult] = macroRW[JSONResult]
}

/**
 * Tool for JSON parsing, formatting, and querying.
 *
 * Operations:
 * - parse: Parse JSON string into structured data
 * - format: Pretty-print JSON
 * - query: Extract value using path (e.g., "data.users[0].name")
 * - validate: Check if string is valid JSON
 *
 * Numbers keep their spelling in `formatted` (#3065): `9007199254740993` stays `9007199254740993` and `1.0` stays
 * `1.0`. `result` is a `ujson.Value`, which holds a number as a `Double`, so a number there is the nearest `Double`:
 * a tool's result reaches the model as a `ujson.Value` (`ToolFunction.execute`), so no field can carry more, and the
 * tool's description tells the model to read exact numbers from `formatted`.
 * A key holding `.`, `[` or `]` is written in brackets and quotes, `["a.b"]` or `['a.b']` (a `\` escapes the quote
 * or itself), and a leading `$` is the document itself, as in JSONPath (`$.a` is the key `a`; a key named `$` is
 * `["$"]`).
 *
 * Limits and errors: a document nested more than 512 levels deep (arrays and objects counted together) is
 * refused by every operation with an error instead of being read or written, because pretty-printing recurses
 * once per level. A query path must be read completely: an empty segment (`a..b`, `a.`), an index that is not a
 * non-negative whole number (`a[x]`, `a[-1]`), or any other text the path syntax does not cover is an error
 * naming the text it stopped at, and an array index too large for an `Int` is an error naming the index.
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.core.JSONTool
 *
 * for {
 *   json     <- JSONTool.toolSafe
 *   registry <- ToolRegistry.of(Seq(json))
 * } yield registry
 * }}}
 */
object JSONTool {

  private val schema = Schema
    .`object`[Map[String, Any]]("JSON operation parameters")
    .withProperty(
      Schema.property(
        "operation",
        Schema
          .string("Operation to perform on JSON")
          .withEnum(Seq("parse", "format", "query", "validate"))
      )
    )
    .withProperty(
      Schema.property(
        "json",
        Schema.string("JSON string to process")
      )
    )
    .withProperty(
      Schema.property(
        "path",
        Schema.string(
          "JSON path for query operation (e.g., 'data.users[0].name'). " +
            "Use dot notation for objects, brackets for arrays, and [\"a.b\"] for a key holding '.', '[' or ']'."
        ),
        required = false
      )
    )

  /**
   * The JSON tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[JSONResult]] =
    ToolBuilder[JSONResult](
      name = "json_tool",
      description = "Parse, format, query, or validate JSON data. " +
        "Use 'parse' to convert JSON string to structured data, " +
        "'format' to pretty-print JSON, " +
        "'query' to extract values using path notation (e.g., 'data.users[0].name'), " +
        "'validate' to check if a string is valid JSON. " +
        "'formatted' keeps every number exactly as written; 'result' holds numbers as 64-bit floats, so read a " +
        "large integer or a number's exact spelling from 'formatted'.",
      schema = schema
    ).withHandler { extractor =>
      for {
        operation <- extractor.getString("operation")
        json      <- extractor.getString("json")
        pathOpt   <- extractor.getOptionalString("path")
        result    <- processJSON(operation, json, pathOpt).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.Pure))

  private def processJSON(
    operation: String,
    jsonStr: String,
    pathOpt: Option[String]
  ): Either[String, JSONResult] =
    operation.toLowerCase(java.util.Locale.ROOT) match {
      case "parse" | "format" =>
        withinDepthLimit(jsonStr).flatMap { _ =>
          read(jsonStr).map(parsed => JSONResult(success = true, result = toValue(parsed), formatted = render(parsed)))
        }

      case "query" =>
        pathOpt match {
          case None =>
            Left("Query operation requires a 'path' parameter")
          case Some(path) =>
            for {
              _      <- withinDepthLimit(jsonStr)
              parts  <- parsePathParts(path)
              parsed <- read(jsonStr)
              value  <- queryPath(parsed, parts)
            } yield JSONResult(
              success = true,
              result = toValue(value),
              formatted = value match {
                case s: BufferedValue.Str => s.value0.toString
                case other                => render(other)
              }
            )
        }

      case "validate" =>
        withinDepthLimit(jsonStr).map { _ =>
          val isValid = Try(ujson.read(jsonStr)).isSuccess
          JSONResult(
            success = isValid,
            result = ujson.Bool(isValid),
            formatted = if (isValid) "Valid JSON" else "Invalid JSON"
          )
        }

      case other =>
        Left(s"Unknown operation: $other. Supported: parse, format, query, validate")
    }

  /**
   * Deepest nesting (arrays and objects together) any operation accepts; see the object's Scaladoc. The
   * library's one limit for model- and tool-produced JSON (`BoundedJson`, #1562).
   */
  private val MaxNestingDepth = BoundedJson.MaxDepth

  /**
   * Refuse a document nested deeper than [[MaxNestingDepth]] before it is read or written.
   *
   * The depth is measured on the raw text by `BoundedJson`'s iterative scan, ignoring brackets inside string
   * literals, so a document that would overflow the stack is never handed to the parser or the writer.
   * Malformed text is not judged here: the parser reports it.
   */
  private def withinDepthLimit(jsonStr: String): Either[String, Unit] =
    if (BoundedJson.exceedsDepth(jsonStr, MaxNestingDepth))
      Left(s"JSON is nested more than $MaxNestingDepth levels deep, which is more than this tool reads or writes")
    else Right(())

  /**
   * The document as a tree that keeps each number as it is written (#3065): `ujson.Value` holds a number as a
   * `Double`, so `9007199254740993` would become `...992` and `1.0` would become `1`.
   */
  private def read(jsonStr: String): Either[String, BufferedValue] =
    Try(ujson.transform(jsonStr, BufferedValue.Builder)).toEither.left.map(e => s"Invalid JSON: ${e.getMessage}")

  /** The tree pretty-printed, each number exactly as the input wrote it. */
  private def render(value: BufferedValue): String =
    BufferedValue.transform(value, ujson.StringRenderer(indent = 2)).toString

  /** The tree as a `ujson.Value`, for `result` (where a number is a `Double`; `formatted` keeps its digits). */
  private def toValue(value: BufferedValue): ujson.Value = BufferedValue.transform(value, ujson.Value)

  /**
   * Query a JSON value using path notation.
   * Supports: object.field, array[0], ["key.with.dots"], a leading `$`, nested paths like data.users[0].name
   */
  private def queryPath(json: BufferedValue, pathParts: Seq[PathPart]): Either[String, BufferedValue] =
    pathParts.foldLeft[Either[String, BufferedValue]](Right(json)) { case (current, part) =>
      current.flatMap { value =>
        (part, value) match {
          case (ArrayIndex(idx), BufferedValue.Arr(items, _)) =>
            items.lift(idx).toRight(s"Array index $idx out of bounds or not an array")
          case (ArrayIndex(idx), _) => Left(s"Array index $idx out of bounds or not an array")
          case (ObjectKey(key), BufferedValue.Obj(fields, _, _)) =>
            // the last occurrence of a repeated key, as ujson.Value keeps it
            fields.reverseIterator
              .collectFirst { case (BufferedValue.Str(k, _), v) if k.toString == key => v }
              .toRight(s"Key '$key' not found or not an object")
          case (ObjectKey(key), _) => Left(s"Key '$key' not found or not an object")
        }
      }
    }

  sealed private trait PathPart
  private case class ArrayIndex(index: Int) extends PathPart
  private case class ObjectKey(key: String) extends PathPart

  private val ArrayPattern = """(?s)^\[(\d+)\](.*)""".r
  private val KeyPattern   = """(?s)^\.?([^\.\[\]]+)(.*)""".r

  /** Where the quote of a `["key"]` or `['key']` segment (optionally after a `.`) is, or -1 when it is not one. */
  private def quotedStart(text: String): Int = {
    val at = if (text.startsWith(".")) 1 else 0
    if (text.length > at + 1 && text.charAt(at) == '[' && (text.charAt(at + 1) == '"' || text.charAt(at + 1) == '\''))
      at + 1
    else -1
  }

  /**
   * The key of the quoted segment whose quote is at `quote`, and the text after its `]` (#3065). Read one character at
   * a time - a regex with a repeated alternation would use stack per character and overflow on a long key - with
   * `\` escaping the next character.
   */
  private def quotedKey(text: String, quote: Int): Either[String, (String, String)] = {
    val delimiter = text.charAt(quote)
    val key       = new java.lang.StringBuilder
    var i         = quote + 1
    var closed    = -1
    while (closed < 0 && i < text.length) {
      val c = text.charAt(i)
      if (c == '\\' && i + 1 < text.length) { key.append(text.charAt(i + 1)); i += 2 }
      else if (c == delimiter) closed = i
      else { key.append(c); i += 1 }
    }
    if (closed < 0 || closed + 1 >= text.length || text.charAt(closed + 1) != ']')
      Left(s"Invalid path: unclosed quoted key in '${text.take(80)}' (write [\"key\"])")
    else Right((key.toString, text.substring(closed + 2)))
  }

  /**
   * Read the whole path, or say where it stops making sense.
   *
   * A path that cannot be read to the end is an error naming the text left over (`..b` for `a..b`, `[x]` for
   * `a[x]`), and an index that does not fit in an `Int` is an error naming the index.
   */
  private def parsePathParts(path: String): Either[String, Seq[PathPart]] = {
    @tailrec
    def loop(remaining: String, acc: Vector[PathPart]): Either[String, Seq[PathPart]] =
      if (remaining.isEmpty) Right(acc)
      else
        remaining match {
          case ArrayPattern(idx, rest) =>
            Try(idx.toInt).toOption match {
              case Some(i) => loop(rest, acc :+ ArrayIndex(i))
              case None    => Left(s"Array index $idx is too large")
            }
          case quoted if quotedStart(quoted) >= 0 =>
            quotedKey(quoted, quotedStart(quoted)) match {
              case Right((key, rest)) => loop(rest, acc :+ ObjectKey(key))
              case Left(error)        => Left(error)
            }
          case KeyPattern(key, rest) =>
            loop(rest, acc :+ ObjectKey(key))
          case _ =>
            Left(s"Invalid path: cannot read '$remaining' (use key.key[0] notation)")
        }

    // `$` is the document itself, as in JSONPath: `$.a` is the key `a`, and `$` alone the whole document
    val withoutRoot =
      if (path == "$") ""
      else if (path.startsWith("$.") || path.startsWith("$[")) path.drop(1)
      else path
    loop(withoutRoot, Vector.empty)
  }
}
