package org.llm4s.toolapi.builtin.core

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.time._
import java.time.format.DateTimeFormatter
import java.util.Locale
import scala.util.Try

/**
 * Result from date/time operations.
 *
 * @param timezone the zone the time is given in, as `ZoneId` names it (`Europe/Berlin` for `europe/berlin`)
 * @param timestamp the instant in milliseconds since the Unix epoch (see `epochSeconds` for seconds)
 * @param iso8601 the time with its offset and, in brackets, its zone (`2026-11-26T10:00:00+01:00[Europe/Berlin]`),
 *                as `DateTimeFormatter.ISO_ZONED_DATE_TIME` writes it; an RFC 3339 parser refuses the bracket
 * @param rfc3339 the time with its offset only (`2026-11-26T10:00:00+01:00`), which RFC 3339 parsers read (#3065);
 *                in UTC (`Z`) when the zone's offset has seconds, which RFC 3339 cannot write
 * @param epochSeconds the instant in whole seconds since the Unix epoch, a Unix timestamp (#3065)
 */
case class DateTimeResult(
  datetime: String,
  timezone: String,
  timestamp: Long,
  iso8601: String,
  components: DateTimeComponents,
  rfc3339: String = "",
  epochSeconds: Long = 0L
)

case class DateTimeComponents(
  year: Int,
  month: Int,
  day: Int,
  hour: Int,
  minute: Int,
  second: Int,
  dayOfWeek: String
)

object DateTimeResult {
  implicit val componentsRW: ReadWriter[DateTimeComponents] = macroRW[DateTimeComponents]
  implicit val dateTimeResultRW: ReadWriter[DateTimeResult] = macroRW[DateTimeResult]
}

/**
 * Tool for getting current date and time information.
 *
 * Features:
 * - Current date/time in any timezone
 * - Multiple output formats (ISO, human-readable)
 * - Date component extraction
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.core.DateTimeTool
 *
 * for {
 *   dateTime <- DateTimeTool.toolSafe
 *   registry <- ToolRegistry.of(Seq(dateTime))
 * } yield registry
 * }}}
 */
object DateTimeTool {

  private enum Format {
    case Iso, Human
  }

  /**
   * The `human` format. The locale is fixed, not the host's default, so the same call reads the same on every host: a
   * model sees English month and weekday names and an `AM`/`PM` marker whatever `-Duser.language` the JVM runs with.
   */
  private val HumanFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy 'at' h:mm:ss a z", Locale.US)

  private val SupportedFormats: Seq[String] = Seq("iso", "human")

  /** Case-insensitive, like the parameter always was; anything else is an error rather than a silent ISO fallback. */
  private def parseFormat(value: String): Either[String, Format] =
    value.toLowerCase(Locale.ROOT) match {
      case "iso"   => Right(Format.Iso)
      case "human" => Right(Format.Human)
      case _ =>
        Left(s"Unsupported format '$value': supported formats are ${SupportedFormats.map(f => s"'$f'").mkString(", ")}")
    }

  private val schema = Schema
    .`object`[Map[String, Any]]("Date/time query parameters")
    .withProperty(
      Schema.property(
        "timezone",
        Schema.nullable(
          Schema
            .string(
              "Timezone identifier (e.g., 'UTC', 'America/New_York', 'Europe/London', 'Asia/Tokyo'). Defaults to UTC when omitted or null."
            )
        ),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "format",
        Schema.nullable(
          Schema
            .string(
              "Output format: 'iso' for ISO-8601, 'human' for human-readable. Defaults to 'iso' when omitted or null."
            )
            .withEnum(SupportedFormats)
        ),
        required = false
      )
    )

  /**
   * The date/time tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[DateTimeResult]] = toolSafe(Clock.systemUTC())

  /**
   * The tool reading the time from `clock`, so tests can pin the instant (a daylight-saving transition, a year end).
   * Only the clock's instant is used; its zone is ignored, the `timezone` parameter decides that.
   */
  private[core] def toolSafe(clock: Clock): Result[ToolFunction[DateTimeResult]] =
    ToolBuilder[DateTimeResult](
      name = "get_current_datetime",
      description = "Get the current date and time, optionally in a specific timezone. " +
        "Returns the datetime in ISO-8601 format (iso8601 with the zone in brackets, rfc3339 with the offset only), " +
        "the instant as epochSeconds (a Unix timestamp) and timestamp (milliseconds), and broken down components.",
      schema = schema
    ).withHandler { extractor =>
      for {
        timezoneParam <- extractor.getOptionalString("timezone")
        formatParam   <- extractor.getOptionalString("format")
        timezone = timezoneParam.map(_.trim).getOrElse("UTC")
        format <- parseFormat(formatParam.getOrElse("iso")).left.map(ToolHandlerError.failed)
        zoneId <- zoneOf(timezone).left.map { e =>
          // the value as sent, so the model sees which one was refused
          ToolHandlerError.failed(s"Invalid timezone '${timezoneParam.getOrElse(timezone)}': $e")
        }
      } yield describe(
        ZonedDateTime.ofInstant(clock.instant(), zoneId),
        // the zone's own spelling of a name given in another case, otherwise the name as given
        if (zoneId.getId.equalsIgnoreCase(timezone)) zoneId.getId else timezone,
        format
      )
    }.build()
      .map(org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.Pure))

  /**
   * The zone `name` names, trimmed and without regard to case (#3065): `europe/berlin` is `Europe/Berlin`, as a
   * region id is unique whatever its case. An offset (`+01:00`, `UTC+1`) is read as `ZoneId.of` reads it, with its
   * `UTC`, `GMT` or `UT` prefix in any case (`utc+1`).
   */
  private def zoneOf(name: String): Either[String, ZoneId] =
    Try(ZoneId.of(name)).toEither.left.flatMap { e =>
      val lower = name.toLowerCase(Locale.ROOT)
      val canonical = lower match {
        case PrefixedOffset(prefix, offset) => Some(prefix.toUpperCase(Locale.ROOT) + offset)
        case _                              => RegionIds.get(lower)
      }
      canonical
        .flatMap(id => Try(ZoneId.of(id)).toOption)
        .toRight(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    }

  /** An offset after a `UTC`, `GMT` or `UT` prefix, lower-cased: `utc+1`, `gmt-05:00`. */
  private val PrefixedOffset = "^(utc|gmt|ut)([+-].*)$".r

  private lazy val RegionIds: Map[String, String] =
    scala.jdk.CollectionConverters
      .SetHasAsScala(ZoneId.getAvailableZoneIds)
      .asScala
      .map(id => id.toLowerCase(Locale.ROOT) -> id)
      .toMap ++ Map("utc" -> "UTC", "gmt" -> "GMT", "z" -> "Z")

  private def describe(now: ZonedDateTime, timezone: String, format: Format): DateTimeResult = {
    val iso = now.format(DateTimeFormatter.ISO_ZONED_DATE_TIME)
    DateTimeResult(
      datetime = format match {
        case Format.Human => now.format(HumanFormatter)
        case Format.Iso   => iso
      },
      timezone = timezone,
      timestamp = now.toInstant.toEpochMilli,
      iso8601 = iso,
      components = DateTimeComponents(
        year = now.getYear,
        month = now.getMonthValue,
        day = now.getDayOfMonth,
        hour = now.getHour,
        minute = now.getMinute,
        second = now.getSecond,
        dayOfWeek = now.getDayOfWeek.toString
      ),
      // RFC 3339 allows only `Z` or `±HH:MM`: an offset with seconds (`+01:00:30`) is given as the same instant in UTC
      rfc3339 = (if (now.getOffset.getTotalSeconds % 60 == 0) now else now.withZoneSameInstant(ZoneOffset.UTC))
        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
      epochSeconds = now.toInstant.getEpochSecond
    )
  }

  /**
   * Get list of common timezone identifiers.
   */
  val commonTimezones: Seq[String] = Seq(
    "UTC",
    "America/New_York",
    "America/Los_Angeles",
    "America/Chicago",
    "America/Denver",
    "Europe/London",
    "Europe/Paris",
    "Europe/Berlin",
    "Asia/Tokyo",
    "Asia/Shanghai",
    "Asia/Singapore",
    "Australia/Sydney",
    "Pacific/Auckland"
  )
}
