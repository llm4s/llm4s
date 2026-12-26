package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter.Comparison

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * How a metadata value, which is always text, is read as a time by [[MetadataFilter.CompareTime]] (#4284).
 *
 * A value is a time when it is epoch milliseconds, an optional minus sign and digits that fit in a `Long`, or UTC
 * ISO-8601 text: `yyyy-MM-ddTHH:mm:ss`, a decimal point with one to nine digits if any, and `Z` or `+00:00`, naming a
 * date and time that exist, in the years 0001 to 9999. The two cannot be confused, so one store may hold both.
 *
 * Every backend turns either form into epoch milliseconds, cutting off anything finer, and compares whole numbers.
 * PostgreSQL's own `timestamp` keeps microseconds and rounds the rest, which would move `.9999999` to the next second,
 * so the decimals are read apart from the date. A value that is not a time is treated as if it were missing: no time
 * filter selects it, and `Not` keeps it.
 */
private[llm4s] object TimeMetadata {

  private val MaxMillis: Instant = Instant.ofEpochMilli(Long.MaxValue)
  private val MinMillis: Instant = Instant.ofEpochMilli(Long.MinValue)

  /**
   * The comparison to run against the epoch milliseconds of a value. An `Instant` reaches further than a `Long` of
   * milliseconds does; a bound out there is beyond every value, so it selects all of them or none.
   */
  def bound(op: Comparison, value: Instant): (Comparison, Long) = {
    val upwards = op == Comparison.Gt || op == Comparison.Gte
    val time    = value.truncatedTo(ChronoUnit.MILLIS)
    if (time.isAfter(MaxMillis)) (if (upwards) Comparison.Gt else Comparison.Lte, Long.MaxValue)
    else if (time.isBefore(MinMillis)) (if (upwards) Comparison.Gte else Comparison.Lt, Long.MinValue)
    else (op, time.toEpochMilli)
  }

  /**
   * SQLite: the condition on the `value` column of `json_each` that holds when `value` is a time `op` the bound
   * parameter, epoch milliseconds written as text.
   *
   * SQLite reads 30 February as 2 March, so a date counts only if it is written back unchanged, which also checks its
   * form; the `+0 days` makes older versions work the date out rather than echo it. `instr` refuses text with a NUL
   * character, which every other function here would read only up to it.
   */
  def sqlite(op: Comparison): String = {
    val digits    = "ltrim(value, '-0')"
    val limit     = s"CASE WHEN value GLOB '-*' THEN '${Long.MinValue.toString.drop(1)}' ELSE '${Long.MaxValue}' END"
    val inLong    = s"(length($digits) < 19 OR (length($digits) = 19 AND $digits <= $limit))"
    val isDigits  = "(value GLOB '[0-9]*' OR value GLOB '-[0-9]*') AND substr(value, 2) NOT GLOB '*[^0-9]*'"
    val second    = "substr(local, 1, 19)"
    val isDate    = s"strftime('%Y-%m-%dT%H:%M:%S', $second, '+0 days') = $second AND local NOT GLOB '0000*'"
    val isDecimal = "length(local) BETWEEN 21 AND 29 AND substr(local, 20, 1) = '.'"
    val decimals  = s"(length(local) = 19 OR ($isDecimal AND substr(local, 21) NOT GLOB '*[^0-9]*'))"
    val millis    = "CAST(substr(substr(local, 21) || '000', 1, 3) AS INTEGER)"
    val iso =
      s"SELECT CASE WHEN $isDate AND $decimals THEN CAST(strftime('%s', $second) AS INTEGER) * 1000 + $millis END FROM " +
        "(SELECT CASE WHEN value GLOB '*Z' THEN substr(value, 1, length(value) - 1) " +
        "WHEN value GLOB '*+00:00' THEN substr(value, 1, length(value) - 6) END AS local)"
    s"instr(value, char(0)) = 0 AND CASE WHEN $isDigits THEN CASE WHEN $inLong THEN CAST(value AS INTEGER) END " +
      s"ELSE ($iso) END ${op.sql} CAST(? AS INTEGER)"
  }

  /** The first PostgreSQL version with `pg_input_is_valid`, without which a cast can fail the whole query. */
  val MinPostgresVersion: Int = 16

  /**
   * PostgreSQL: the text forms of `metadata->>key`, as regular expressions. No `?` or backslash, which pgjdbc and
   * `standard_conforming_strings` could each read in their own way.
   */
  val PostgresMillisPattern: String = "^-{0,1}[0-9]+$"
  val PostgresIsoPattern: String =
    "^[0-9]{4}-[0-9]{2}-[0-9]{2}T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]([.][0-9]{1,9}){0,1}(Z|[+]00:00)$"
}
