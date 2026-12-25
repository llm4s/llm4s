package org.llm4s.vectorstore

/**
 * How a metadata value, which is always text, is read as a number by the range filters
 * ([[MetadataFilter.Gt]], [[MetadataFilter.Gte]], [[MetadataFilter.Lt]] and [[MetadataFilter.Lte]]).
 *
 * A value is a number when it is an optional minus sign followed by digits with at most one decimal point and at least
 * one digit, in at most [[MaxLength]] characters: `10`, `-2.5`, `.5` and `5.` are numbers, `+1`, `1e3`, `1,000`, ` 5`
 * and `abc` are not. The length limit keeps every number inside a double: PostgreSQL's cast raises an error for one
 * that does not fit, and that error would fail the whole query. The rule is this
 * strict so that every backend reads the same set, and so that text is never taken for a number by accident: SQLite's
 * own `CAST('abc' AS REAL)` is `0.0`, and PostgreSQL's cast of text that is not a number fails the whole query.
 *
 * A value that is not a number is treated as if it were missing: no range filter selects it, and `Not` keeps it.
 */
private[llm4s] object NumericMetadata {

  /** The longest text read as a number; any number this short fits in a double, large or small. */
  val MaxLength: Int = 300

  /** Whether a range filter can compare against `bound`: it is not NaN and not infinite. Otherwise it selects nothing. */
  def usable(bound: Double): Boolean = !bound.isNaN && !bound.isInfinite

  /** The bound as text, exactly: the shortest form that reads back as the same double (`3.0`, `1.0E10`). */
  def text(bound: Double): String = bound.toString

  /**
   * SQLite: the condition on the `value` column of `json_each` that holds when `value` is a number `op` the bound
   * parameter, written as text. GLOB has no alternation, so the grammar is spelt as five tests: only `0-9 . -`, at
   * least one digit, at most one `.`, at most one `-`, and that `-` first; plus the length limit.
   */
  def sqlite(op: String): String =
    s"length(value) <= $MaxLength AND value NOT GLOB '*[^0-9.-]*' AND value GLOB '*[0-9]*' AND value NOT GLOB '*.*.*' " +
      "AND value NOT GLOB '*-*-*' AND value NOT GLOB '*[0-9.]-*' " +
      s"AND CAST(value AS REAL) $op CAST(? AS REAL)"

  /**
   * PostgreSQL: whether the text `metadata->>key` is a number, as a regular expression. No `?` or backslash, which
   * pgjdbc and `standard_conforming_strings` could each read in their own way.
   */
  val PostgresPattern: String = "^-{0,1}([0-9]+[.]{0,1}[0-9]*|[.][0-9]+)$"
}
