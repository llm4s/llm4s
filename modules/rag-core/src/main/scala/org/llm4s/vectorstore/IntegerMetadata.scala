package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter.Comparison

/**
 * How a metadata value, which is always text, is read as an integer by [[MetadataFilter.CompareInteger]] (#4284).
 *
 * A value is an integer when it is an optional minus sign and digits that fit in a `Long`, whatever zeros it starts
 * with. The size is checked before the cast: SQLite's turns a number past either end of a `Long` into that end, and
 * PostgreSQL's fails the whole query. Nothing goes through a double, which cannot tell 2^53 from 2^53 + 1. A value
 * that is not an integer is treated as if it were missing: no integer filter selects it, and `Not` keeps it.
 */
private[llm4s] object IntegerMetadata {

  /** SQLite: whether the `value` column of `json_each` is an optional minus sign and digits, up to a NUL character. */
  val SqliteIsDigits: String =
    "(value GLOB '[0-9]*' OR value GLOB '-[0-9]*') AND substr(value, 2) NOT GLOB '*[^0-9]*'"

  /** SQLite: a `value` for which [[SqliteIsDigits]] holds as a 64-bit integer, or NULL when it does not fit in one. */
  val SqliteLong: String = {
    val digits = "ltrim(value, '-0')"
    val limit  = s"CASE WHEN value GLOB '-*' THEN '${Long.MinValue.toString.drop(1)}' ELSE '${Long.MaxValue}' END"
    s"CASE WHEN (length($digits) < 19 OR (length($digits) = 19 AND $digits <= $limit)) THEN CAST(value AS INTEGER) END"
  }

  /**
   * SQLite: the condition on `value` that holds when it is an integer `op` the bound parameter, written as text.
   * `instr` refuses text with a NUL character, which the other functions would read only up to it.
   */
  def sqlite(op: Comparison): String =
    s"instr(value, char(0)) = 0 AND CASE WHEN $SqliteIsDigits THEN $SqliteLong END ${op.sql} CAST(? AS INTEGER)"

  /**
   * PostgreSQL: the text `metadata->>key` that may be an integer, as a regular expression: at most 19 digits after any
   * zeros, which `numeric` always holds. No `?` or backslash, which pgjdbc and `standard_conforming_strings` could
   * each read in their own way.
   */
  val PostgresPattern: String = "^-{0,1}0*[0-9]{1,19}$"
}
