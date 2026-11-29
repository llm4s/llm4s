package org.llm4s.toolapi.builtin.core

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.util.UUID

/**
 * Result from UUID generation.
 */
case class UUIDResult(
  uuid: String,
  version: Int,
  variant: String
)

object UUIDResult {
  implicit val uuidResultRW: ReadWriter[UUIDResult] = macroRW[UUIDResult]
}

/**
 * Tool for generating UUIDs.
 *
 * Generates standard UUID v4 (random) identifiers.
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.core.UUIDTool
 *
 * for {
 *   uuid     <- UUIDTool.toolSafe
 *   registry <- ToolRegistry.of(Seq(uuid))
 * } yield registry
 * }}}
 */
object UUIDTool {

  private val schema = Schema
    .`object`[Map[String, Any]]("UUID generation parameters")
    .withProperty(
      Schema.property(
        "count",
        Schema.integer("Number of UUIDs to generate (default: 1; values below 1 give 1, above 10 give 10)")
      )
    )
    .withProperty(
      Schema.property(
        "format",
        Schema
          .string("Output format: 'standard' with dashes, 'compact' without dashes")
          .withEnum(Seq("standard", "compact"))
      )
    )

  /**
   * Result containing multiple UUIDs.
   */
  case class UUIDsResult(uuids: Seq[UUIDResult])

  object UUIDsResult {
    implicit val uuidsResultRW: ReadWriter[UUIDsResult] = macroRW[UUIDsResult]
  }

  /**
   * The number of UUIDs asked for: 1 when `count` is absent, otherwise `count` clamped to 1..10. A `count` that is not a
   * whole number in the `Int` range (`3.5`, `"5"`, `null`) is an error, not the default, so a caller asking for several
   * UUIDs is never silently given one.
   */
  private def requestedCount(extractor: SafeParameterExtractor): Either[ToolHandlerError, Int] =
    extractor.getInt("count") match {
      case Right(count)                                 => Right(count.min(10).max(1))
      case Left(_: ToolParameterError.MissingParameter) => Right(1)
      case Left(error)                                  => Left(ToolHandlerError.failed(error.message))
    }

  /** The name of a `java.util.UUID#variant` value. */
  private[builtin] def variantName(variant: Int): String = variant match {
    case 0 => "NCS"
    case 2 => "Leach-Salz (standard)"
    case 6 => "Microsoft"
    case 7 => "Future"
    case _ => "Unknown"
  }

  /**
   * The UUID generator tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[UUIDsResult]] =
    ToolBuilder[UUIDsResult](
      name = "generate_uuid",
      description = "Generate one or more universally unique identifiers (UUIDs). " +
        "Useful for creating unique IDs for transactions, records, or entities.",
      schema = schema
    ).withHandler { extractor =>
      val format = extractor.getString("format").fold(_ => "standard", identity)

      requestedCount(extractor).map { count =>
        val uuids = (1 to count).map { _ =>
          val uuid = UUID.randomUUID()
          val uuidStr = format.toLowerCase(java.util.Locale.ROOT) match {
            case "compact" => uuid.toString.replace("-", "")
            case _         => uuid.toString
          }

          UUIDResult(
            uuid = uuidStr,
            version = uuid.version(),
            variant = variantName(uuid.variant())
          )
        }

        UUIDsResult(uuids)
      }
    }.build()
      .map(org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.Pure))

}
