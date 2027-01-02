package org.llm4s.vectorstore

import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.sql.Connection
import java.time.Instant

/**
 * The SQL condition a [[MetadataFilter]] becomes over a `jsonb` `metadata` column, shared by [[PgVectorStore]],
 * [[PgKeywordIndex]] and `PgSearchIndex` (#2996).
 *
 * It selects the records `SQLiteVectorStore` selects:
 *  - every leaf is two-valued (`COALESCE(..., FALSE)`), so `Not` keeps a record that lacks the key instead of
 *    dropping it on a NULL;
 *  - `HasKey` is `jsonb_exists`, not the `?` operator, which pgjdbc reads as a placeholder;
 *  - `Contains` is `strpos`, a literal, case-sensitive substring test: `LIKE` would read `%` and `_` as wildcards;
 *  - an empty `In` is `FALSE`, not `IN ()`, a syntax error;
 *  - `All` is `TRUE`, so `Not(All)` matches nothing.
 *
 * Returns the condition and its parameters, all strings, in order.
 */
private[llm4s] object PgMetadataFilterSql {

  /** The first PostgreSQL version with `pg_input_is_valid`, without which a cast can fail the whole query. */
  private val InputIsValidVersion: Int = 16

  /**
   * The condition for an optional filter, `TRUE` without one, on the server `conn` is connected to. A filter that
   * server cannot run is refused before any SQL is sent: a [[MetadataFilter.CompareTime]],
   * [[MetadataFilter.ContainsAny]] or [[MetadataFilter.ContainsAll]] needs PostgreSQL 16.
   */
  def forServer(conn: Connection, filter: Option[MetadataFilter]): Result[(String, Seq[String])] = {
    lazy val server = conn.getMetaData
    val castsText   = filter.exists(f => MetadataFilter.usesTime(f) || MetadataFilter.usesList(f))
    if (castsText && server.getDatabaseMajorVersion < InputIsValidVersion)
      Left(
        ValidationError(
          "filter",
          s"CompareTime, ContainsAny and ContainsAll need PostgreSQL $InputIsValidVersion or later, " +
            s"and this server is ${server.getDatabaseProductVersion}"
        )
      )
    else Right(filter.fold(("TRUE", Seq.empty[String]))(apply))
  }

  // balanced first: a long chain of And or Or is rendered as a tree of logarithmic depth, never overflowing the stack (#4682)
  def apply(filter: MetadataFilter): (String, Seq[String]) = render(MetadataFilter.balanced(filter))

  private def render(filter: MetadataFilter): (String, Seq[String]) = filter match {
    case MetadataFilter.All => ("TRUE", Seq.empty)

    case MetadataFilter.Equals(key, value) =>
      ("COALESCE(metadata->>? = ?, FALSE)", Seq(key, value))

    case MetadataFilter.Contains(key, substring) =>
      ("COALESCE(strpos(metadata->>?, ?) > 0, FALSE)", Seq(key, substring))

    case MetadataFilter.HasKey(key) =>
      ("jsonb_exists(metadata, ?)", Seq(key))

    case MetadataFilter.In(_, values) if values.isEmpty =>
      ("FALSE", Seq.empty)

    case MetadataFilter.In(key, values) =>
      val ordered = values.toSeq
      (s"COALESCE(metadata->>? IN (${ordered.map(_ => "?").mkString(",")}), FALSE)", key +: ordered)

    case MetadataFilter.Gt(key, bound)  => range(key, ">", bound)
    case MetadataFilter.Gte(key, bound) => range(key, ">=", bound)
    case MetadataFilter.Lt(key, bound)  => range(key, "<", bound)
    case MetadataFilter.Lte(key, bound) => range(key, "<=", bound)

    case MetadataFilter.CompareTime(key, op, value)    => time(key, op, value)
    case MetadataFilter.CompareInteger(key, op, value) => integer(key, op, value)

    case MetadataFilter.ContainsAny(_, values) if values.isEmpty => ("FALSE", Seq.empty)
    case MetadataFilter.ContainsAny(key, values)                 => list(key, "jsonb_exists_any", values.toSeq)
    case MetadataFilter.ContainsAll(key, values)                 => list(key, "jsonb_exists_all", values.toSeq)

    case MetadataFilter.And(left, right) =>
      val (leftSql, leftParams)   = render(left)
      val (rightSql, rightParams) = render(right)
      (s"($leftSql AND $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Or(left, right) =>
      val (leftSql, leftParams)   = render(left)
      val (rightSql, rightParams) = render(right)
      (s"($leftSql OR $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Not(inner) =>
      val (innerSql, innerParams) = render(inner)
      (s"NOT ($innerSql)", innerParams)
  }

  /**
   * A range filter: the value is cast to a number only where it is short enough and matches [[NumericMetadata.PostgresPattern]], because
   * `CASE` runs its branch only for a row it holds for, whereas a cast in an `AND` can run first and fail the whole
   * query. A value that is not a number gives NULL, so the leaf is `FALSE`, like a missing key. An unusable bound
   * (NaN, which PostgreSQL orders above every number, or infinite) selects nothing.
   */
  private def range(key: String, op: String, bound: Double): (String, Seq[String]) =
    if (NumericMetadata.usable(bound))
      (
        s"COALESCE(CASE WHEN length(metadata->>?) <= ${NumericMetadata.MaxLength} " +
          s"AND metadata->>? ~ '${NumericMetadata.PostgresPattern}' " +
          s"THEN CAST(metadata->>? AS double precision) $op CAST(? AS double precision) END, FALSE)",
        Seq(key, key, key, NumericMetadata.text(bound))
      )
    else ("FALSE", Seq.empty)

  /**
   * An integer filter, on any PostgreSQL version. `numeric` holds every number that [[IntegerMetadata.PostgresPattern]]
   * matches, so its cast cannot fail, and the cast to `bigint` is reached only for a value that fits.
   */
  private def integer(key: String, op: MetadataFilter.Comparison, value: Long): (String, Seq[String]) =
    (
      s"COALESCE(CASE WHEN metadata->>? ~ '${IntegerMetadata.PostgresPattern}' THEN " +
        s"CASE WHEN CAST(metadata->>? AS numeric) BETWEEN ${Long.MinValue} AND ${Long.MaxValue} " +
        s"THEN CAST(metadata->>? AS bigint) ${op.sql} CAST(? AS bigint) END END, FALSE)",
      Seq(key, key, key, value.toString)
    )

  /**
   * A list filter: the text is read as JSON only where it is short enough ([[ListMetadata.MaxLength]]), has few enough
   * brackets ([[ListMetadata.MaxBrackets]]) and the server says that it is `jsonb`. `jsonb_exists_any` and
   * `jsonb_exists_all` look at an array's strings only; they are the `?|` and `?&` operators, which pgjdbc would read as
   * placeholders.
   */
  private def list(key: String, function: String, values: Seq[String]): (String, Seq[String]) = {
    val holds =
      if (values.isEmpty) "TRUE"
      else s"$function(CAST(metadata->>? AS jsonb), CAST(ARRAY[${values.map(_ => "?").mkString(",")}] AS text[]))"
    (
      s"COALESCE(CASE WHEN length(metadata->>?) <= ${ListMetadata.MaxLength} THEN " +
        "CASE WHEN length(metadata->>?) - length(translate(metadata->>?, '[{', '')) " +
        s"<= ${ListMetadata.MaxBrackets} THEN CASE WHEN pg_input_is_valid(metadata->>?, 'jsonb') THEN " +
        s"CASE WHEN jsonb_typeof(CAST(metadata->>? AS jsonb)) = 'array' THEN $holds END END END END, FALSE)",
      Seq.fill(if (values.isEmpty) 5 else 6)(key) ++ values
    )
  }

  /**
   * A time filter: the value becomes epoch milliseconds, and each cast is reached only where the server says that it
   * will work (`pg_input_is_valid`, PostgreSQL 16). A pattern is not enough: `2026-02-30T00:00:00Z` matches one, and
   * its cast fails the whole query. It is still needed, because the casts also take text such as `now` or `1_000`.
   */
  private def time(key: String, op: MetadataFilter.Comparison, value: Instant): (String, Seq[String]) = {
    val (operator, millis) = TimeMetadata.bound(op, value)
    (
      s"COALESCE(CASE WHEN metadata->>? ~ '${TimeMetadata.PostgresMillisPattern}' THEN " +
        "CASE WHEN pg_input_is_valid(metadata->>?, 'bigint') THEN CAST(metadata->>? AS bigint) END " +
        s"WHEN metadata->>? ~ '${TimeMetadata.PostgresIsoPattern}' THEN " +
        "CASE WHEN pg_input_is_valid(substr(metadata->>?, 1, 19), 'timestamp') THEN " +
        "CAST(extract(epoch FROM CAST(substr(metadata->>?, 1, 19) AS timestamp)) AS bigint) * 1000 + " +
        "CAST(rpad(COALESCE(substring(metadata->>? FROM '[.]([0-9]{1,3})'), '0'), 3, '0') AS bigint) END " +
        s"END ${operator.sql} CAST(? AS bigint), FALSE)",
      Seq.fill(7)(key) :+ millis.toString
    )
  }
}
