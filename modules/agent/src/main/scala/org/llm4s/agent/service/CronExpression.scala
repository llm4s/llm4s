package org.llm4s.agent.service

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.time.{ Instant, LocalDate, LocalDateTime, Month, ZoneId, ZoneOffset }
import java.time.zone.ZoneRules
import java.util.Locale
import scala.annotation.tailrec

/**
 * A five-field cron expression, `minute hour day-of-month month day-of-week`, for a scheduled run (#2446, decision 5
 * of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`). Built by [[CronExpression.parse]]; compares,
 * hashes and prints by its normalised text: the fields as written, upper-cased, one space apart.
 *
 * '''Dialect.''' Each field is `*`, a number, a range `a-b`, a list `a,b` of numbers and ranges, or a step `*` + `/n`
 * or `a-b/n`. Months (`JAN`-`DEC`) and days of the week (`SUN`-`SAT`) may be given by three-letter English names, in
 * any case. Day of week is 0 to 7, 0 and 7 both Sunday. As in Vixie cron, when either day field starts with `*` a day
 * must match both, and otherwise either: `0 0 13 * 5` fires on the 13th and on every Friday. There is no seconds or
 * year field, no `?`, `L`, `W` or `#`, and no `@daily` macros.
 *
 * '''Time zones and DST.''' [[next]] reads the fields as local time in the zone it is given, by two rules:
 *   - when the hour field is `*` or `*` + `/n`, the schedule is an interval within the day and follows the timeline: a
 *     local time that does not exist does not fire, and one that happens twice fires both times;
 *   - otherwise the schedule names times of day, and each matching local time fires exactly once: one skipped by a
 *     transition fires at the instant of the transition (several skipped by one transition fire once, there), and
 *     one that happens twice fires at its first occurrence only. A real local time at the transition instant and
 *     the times skipped there fire as one: `0,30 2,3 * * *` in America/New_York fires once at 03:00 on the day
 *     clocks go forward, then at 03:30.
 */
@Experimental
final class CronExpression private (
  private val text: String,
  minutes: Long,
  hours: Long,
  daysOfMonth: Long,
  months: Long,
  daysOfWeek: Long,
  bothDays: Boolean,
  timeline: Boolean
):
  import CronExpression.*

  private val minuteValues: Vector[Int] = (0 to 59).filter(has(minutes, _)).toVector
  private val hourValues: Vector[Int]   = (0 to 23).filter(has(hours, _)).toVector

  /**
   * The first fire time strictly after `after`, reading the fields in `zone` by the DST rules above.
   *
   * Every expression `parse` accepts fires within 400 years of any instant (the Gregorian calendar repeats every 400
   * years, and `parse` refuses one that never fires), and the search stops there. An `after` within a thousand years
   * of `Instant.MAX` gives `Instant.MAX`; one within a thousand years of `Instant.MIN` is read as that bound, as a
   * local date-time cannot hold the years beyond it.
   */
  def next(after: Instant, zone: ZoneId): Instant =
    if after.isAfter(Latest) then Instant.MAX
    else
      val from = if after.isBefore(Earliest) then Earliest else after
      // a local date is at most a day from the UTC date, whatever the zone's offset (at most 18 hours)
      search(from, zone.getRules, LocalDateTime.ofInstant(from, ZoneOffset.UTC).toLocalDate.minusDays(1), None, 0)

  /** Days are scanned in order; a day whose earliest instant (its midnight at +18:00) is after the best found ends it. */
  @tailrec
  private def search(after: Instant, rules: ZoneRules, day: LocalDate, best: Option[Instant], scanned: Int): Instant =
    if scanned > MaxDaysScanned || best.exists(day.atStartOfDay.toInstant(ZoneOffset.MAX).isAfter(_)) then
      best.getOrElse(Instant.MAX)
    else
      val found = if dayMatches(day) then earliestOn(day, after, rules) else None
      search(after, rules, day.plusDays(1), earlierOf(best, found), scanned + 1)

  private def earliestOn(day: LocalDate, after: Instant, rules: ZoneRules): Option[Instant] =
    hourValues.iterator
      .flatMap(h => minuteValues.iterator.flatMap(m => instantsOf(day.atTime(h, m), rules)))
      .filter(_.isAfter(after))
      .foldLeft(Option.empty[Instant])((best, i) => earlierOf(best, Some(i)))

  /** The instants a matching local time fires at, by the two DST rules. */
  private def instantsOf(local: LocalDateTime, rules: ZoneRules): List[Instant] =
    val offsets = rules.getValidOffsets(local)
    offsets.size match
      case 1 => List(local.toInstant(offsets.get(0)))
      case 0 => if timeline then Nil else List(rules.getTransition(local).getInstant)
      case _ =>
        val first  = local.toInstant(offsets.get(0))
        val second = local.toInstant(offsets.get(1))
        if timeline then List(first, second) else earlierOf(Some(first), Some(second)).toList

  private def dayMatches(day: LocalDate): Boolean =
    val byDayOfMonth = has(daysOfMonth, day.getDayOfMonth)
    val byDayOfWeek  = has(daysOfWeek, day.getDayOfWeek.getValue % 7)
    has(months, day.getMonthValue) && (if bothDays then byDayOfMonth && byDayOfWeek else byDayOfMonth || byDayOfWeek)

  /** False only when both day fields must match and no month named has a day of the month named, as 30 February. */
  private def canFire: Boolean =
    !bothDays || (1 to 12).exists(m => has(months, m) && (1 to Month.of(m).maxLength).exists(has(daysOfMonth, _)))

  override def equals(other: Any): Boolean = other match
    case that: CronExpression => that.text == text
    case _                    => false

  override def hashCode: Int    = text.hashCode
  override def toString: String = text

@Experimental
object CronExpression:

  /**
   * `text` as a cron expression; a `ValidationError` naming the field (`minute`, `hour`, `day-of-month`, `month`,
   * `day-of-week`, or `cron` for the expression as a whole) when it is not one of the dialect, and naming
   * `day-of-month` when it can never fire (`0 0 30 2 *`).
   */
  def parse(text: String): Result[CronExpression] =
    val trimmed = text.trim
    val fields  = if trimmed.isEmpty then Array.empty[String] else trimmed.split("\\s+")
    if trimmed.startsWith("@") then
      Left(
        ValidationError("cron", s"'${fields.head}': macros such as @daily are not supported; write the five fields")
      )
    else if fields.length != 5 then
      Left(
        ValidationError(
          "cron",
          s"expected 5 fields (minute hour day-of-month month day-of-week), found ${fields.length}"
        )
      )
    else
      for
        minutes     <- field(fields(0), MinuteField)
        hours       <- field(fields(1), HourField)
        daysOfMonth <- field(fields(2), DayOfMonthField)
        months      <- field(fields(3), MonthField)
        daysOfWeek  <- field(fields(4), DayOfWeekField)
        expression = new CronExpression(
          fields.map(_.toUpperCase(Locale.ROOT)).mkString(" "),
          minutes,
          hours,
          daysOfMonth,
          months,
          daysOfWeek,
          bothDays = fields(2).startsWith("*") || fields(4).startsWith("*"),
          timeline = fields(1).startsWith("*")
        )
        _ <- Either.cond(
          expression.canFire,
          (),
          ValidationError(
            "day-of-month",
            s"'$expression' never fires: no month it names has a day of the month it names"
          )
        )
      yield expression

  /** The Gregorian calendar repeats every 400 years, so a day that matches at all matches within this many. */
  private val MaxDaysScanned: Int = 400 * 366 + 3

  /** The instants a local date-time can still be computed for, with 400 years of search to spare. */
  private val Earliest: Instant = LocalDateTime.of(-999_999_000, 1, 1, 0, 0).toInstant(ZoneOffset.UTC)
  private val Latest: Instant   = LocalDateTime.of(999_999_000, 1, 1, 0, 0).toInstant(ZoneOffset.UTC)

  /**
   * One field's rules: its name in errors, the values a number may take, the range `*` stands for, its names and
   * whether 7 means 0 (day of week).
   */
  final private case class FieldSpec(
    name: String,
    min: Int,
    max: Int,
    starMax: Int,
    names: Map[String, Int],
    nameKind: String,
    sevenIsZero: Boolean
  ):
    val size: Int = starMax - min + 1

  private val MinuteField     = FieldSpec("minute", 0, 59, 59, Map.empty, "", sevenIsZero = false)
  private val HourField       = FieldSpec("hour", 0, 23, 23, Map.empty, "", sevenIsZero = false)
  private val DayOfMonthField = FieldSpec("day-of-month", 1, 31, 31, Map.empty, "", sevenIsZero = false)

  private val MonthField = FieldSpec(
    "month",
    1,
    12,
    12,
    Seq("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC").zipWithIndex
      .map((n, i) => n -> (i + 1))
      .toMap,
    " or a month name",
    sevenIsZero = false
  )

  private val DayOfWeekField = FieldSpec(
    "day-of-week",
    0,
    7,
    6,
    Seq("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT").zipWithIndex.toMap,
    " or a day name",
    sevenIsZero = true
  )

  private def has(mask: Long, value: Int): Boolean = (mask & (1L << value)) != 0

  private def earlierOf(a: Option[Instant], b: Option[Instant]): Option[Instant] = (a, b) match
    case (Some(x), Some(y)) => Some(if y.isBefore(x) then y else x)
    case _                  => a.orElse(b)

  private def error(spec: FieldSpec, reason: String): ValidationError = ValidationError(spec.name, reason)

  /** A field as a bit mask of the values it means. */
  private def field(token: String, spec: FieldSpec): Result[Long] =
    val elements = token.split(",", -1).toList
    if elements.exists(_.isEmpty) then Left(error(spec, s"'$token' has an empty list element"))
    else if elements.size > 1 && elements.exists(_.startsWith("*")) then
      Left(error(spec, s"'$token': * cannot be part of a list"))
    else elements.foldLeft[Result[Long]](Right(0L))((acc, el) => acc.flatMap(mask => element(el, spec).map(_ | mask)))

  private def element(el: String, spec: FieldSpec): Result[Long] =
    el.split("/", -1) match
      case Array(base) => bounds(base, el, spec).map(b => maskOf(b._1, b._2, 1, spec))
      case Array(base, step) =>
        if base != "*" && !base.contains('-') then
          Left(error(spec, s"'$el': a step follows * or a range, as */n or a-b/n"))
        else
          for
            n <- stepOf(step, el, spec)
            b <- bounds(base, el, spec)
          yield maskOf(b._1, b._2, n, spec)
      case _ => Left(error(spec, s"'$el' has more than one step"))

  private def bounds(base: String, el: String, spec: FieldSpec): Result[(Int, Int)] =
    if base == "*" then Right((spec.min, spec.starMax))
    else if base.contains('-') then
      base.split("-", -1) match
        case Array(a, b) if a.nonEmpty && b.nonEmpty =>
          for
            from <- value(a, el, spec)
            to   <- value(b, el, spec)
            r <-
              if from <= to then Right((from, to))
              else Left(error(spec, s"'$el' runs backwards: $a is after $b"))
          yield r
        case _ => Left(error(spec, s"'$el' is not a range a-b"))
    else value(base, el, spec).map(v => (v, v))

  private def isAsciiNumber(s: String): Boolean = s.nonEmpty && s.forall(c => c >= '0' && c <= '9')

  /** ASCII digits as their value, leading zeros ignored; `None` when it does not fit in nine digits. */
  private def numberOf(digits: String): Option[Int] =
    val significant = digits.dropWhile(_ == '0')
    Option.when(significant.length <= 9)(if significant.isEmpty then 0 else significant.toInt)

  private def value(s: String, el: String, spec: FieldSpec): Result[Int] =
    val where = if s == el then "" else s" in '$el'"
    if isAsciiNumber(s) then
      numberOf(s)
        .filter(v => v >= spec.min && v <= spec.max)
        .toRight(error(spec, s"'$s'$where is outside ${spec.min} to ${spec.max}"))
    else
      // names are ASCII: upper-casing alone would read the long s as S and the dotless i as I
      Option
        .when(s.forall(_ < 128))(s.toUpperCase(Locale.ROOT))
        .flatMap(spec.names.get)
        .toRight(error(spec, s"'$s'$where is not a number${spec.nameKind}"))

  private def stepOf(step: String, el: String, spec: FieldSpec): Result[Int] =
    if isAsciiNumber(step) then
      numberOf(step)
        .filter(n => n >= 1 && n <= spec.size)
        .toRight(error(spec, s"step $step in '$el' must be 1 to ${spec.size}"))
    else Left(error(spec, s"step '$step' in '$el' is not a number"))

  private def maskOf(from: Int, to: Int, step: Int, spec: FieldSpec): Long =
    (from to to by step).foldLeft(0L)((mask, v) => mask | (1L << (if spec.sevenIsZero && v == 7 then 0 else v)))
