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

  /**
   * The condition for an optional filter, `TRUE` without one, on the server `conn` is connected to. A filter that
   * server cannot run is refused before any SQL is sent: a [[MetadataFilter.CompareTime]] needs PostgreSQL 16.
   */
  def forServer(conn: Connection, filter: Option[MetadataFilter]): Result[(String, Seq[String])] = {
    lazy val server = conn.getMetaData
    if (filter.exists(MetadataFilter.usesTime) && server.getDatabaseMajorVersion < TimeMetadata.MinPostgresVersion)
      Left(
        ValidationError(
          "filter",
          s"CompareTime needs PostgreSQL ${TimeMetadata.MinPostgresVersion} or later, " +
            s"and this server is ${server.getDatabaseProductVersion}"
        )
      )
    else Right(filter.fold(("TRUE", Seq.empty[String]))(apply))
  }

  def apply(filter: MetadataFilter): (String, Seq[String]) = filter match {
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

    case MetadataFilter.And(left, right) =>
      val (leftSql, leftParams)   = apply(left)
      val (rightSql, rightParams) = apply(right)
      (s"($leftSql AND $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Or(left, right) =>
      val (leftSql, leftParams)   = apply(left)
      val (rightSql, rightParams) = apply(right)
      (s"($leftSql OR $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Not(inner) =>
      val (innerSql, innerParams) = apply(inner)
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
