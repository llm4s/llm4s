package org.llm4s.vectorstore

/**
 * How a metadata value, which is always text, is read as a list by [[MetadataFilter.ContainsAny]] and
 * [[MetadataFilter.ContainsAll]] (#4284).
 *
 * A value is a list when it is a JSON array of at most [[MaxLength]] characters with at most [[MaxBrackets]] opening
 * brackets in its text, and its strings are the elements. Both are checked first, because counting cannot fail:
 * PostgreSQL stops the whole query with "stack depth limit exceeded" when it reads text that is nested too deeply, and
 * with "invalid memory alloc request size" when an array has too many elements, and even `pg_input_is_valid` does. A
 * value that is not a list is treated as if it were missing: no list filter selects it, and `Not` keeps it.
 */
private[llm4s] object ListMetadata {

  /**
   * The most `[` and `{` in the text of a list, so the deepest nesting too. PostgreSQL reads about 690 levels at its
   * smallest `max_stack_depth`, and SQLite 1,000 at most, so both read the same lists.
   */
  val MaxBrackets: Int = 500

  /**
   * The most characters in the text of a list. An element takes two at least (`1,`), so this is at most five million of
   * them; PostgreSQL cannot read an array of 17 million.
   */
  val MaxLength: Int = 10000000

  /** SQLite: the condition on the `value` column of `json_each` for a list with any of `count` bound strings. */
  def sqliteAny(count: Int): String = sqlite(s"EXISTS (SELECT 1 ${elements(count)})")

  /** SQLite: the condition on `value` for a list with all of `count` different bound strings, any list for none. */
  def sqliteAll(count: Int): String =
    sqlite(if (count == 0) "1" else s"(SELECT count(DISTINCT x.value) ${elements(count)}) = $count")

  // `json_each.value` is the metadata value: inside `json_each(value) x`, the bare name would mean `x.value`
  private def elements(count: Int): String =
    s"FROM json_each(json_each.value) x WHERE x.type = 'text' AND x.value IN (${Seq.fill(count)("?").mkString(",")})"

  // each `CASE` runs its branch only for text it holds for: `json_type` fails the query for text that is not JSON.
  // `instr` refuses text with a NUL character, which the other functions would read only up to it
  private def sqlite(condition: String): String =
    "instr(value, char(0)) = 0 AND " +
      s"CASE WHEN length(value) <= $MaxLength THEN " +
      s"CASE WHEN length(value) - length(replace(replace(value, '[', ''), '{', '')) <= $MaxBrackets THEN " +
      s"CASE WHEN json_valid(value) THEN CASE WHEN json_type(value) = 'array' THEN $condition END END END END"
}
