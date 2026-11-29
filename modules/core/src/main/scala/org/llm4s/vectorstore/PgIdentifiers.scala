package org.llm4s.vectorstore

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Names derived from a validated Postgres table name - its indexes, constraints and companion tables - that always fit
 * in an identifier and stay distinct (#3374, #3382).
 *
 * PostgreSQL truncates an identifier to 63 bytes, so `idx_<table>_dim`, `idx_<table>_created` and
 * `idx_<table>_metadata` used to become one name for a table of 59 or more characters, and `CREATE INDEX IF NOT EXISTS`
 * skipped all but the first. A derived name that fits is kept as it is, so the indexes of every table that fitted
 * before are still found. One that does not keeps its prefix and suffix whole and shortens the table name, followed by
 * a hash of the whole table name: two tables that share a long prefix still get different names, and the suffix
 * keeps one table's names apart from each other.
 *
 * It is in core, beside [[PostgresVectorHelpers]], because `llm4s-rag` and `llm4s-memory-postgres` both derive names this
 * way and must not depend on each other (#3382).
 *
 * Callers pass a validated table name (ASCII letters, digits and `_`, so a character is a byte). The hash is of its
 * lower-cased form, the name Postgres folds an unquoted identifier to, so `Docs` and `docs` derive the same names, as
 * they name the same table.
 */
private[llm4s] object PgIdentifiers {

  /** The longest identifier PostgreSQL keeps whole (`NAMEDATALEN - 1`). */
  val MaxLength: Int = 63

  private val HashLength = 8

  /** `prefix + base + suffix` when it fits in [[MaxLength]], else a shortened `base` and a hash of it in between. */
  def derived(prefix: String, base: String, suffix: String): String = {
    val plain = prefix + base + suffix
    if (plain.length <= MaxLength) plain
    else {
      val tag  = "_" + hash(base)
      val keep = MaxLength - prefix.length - suffix.length - tag.length
      require(keep > 0, s"prefix and suffix leave no room for the table name: $prefix...$suffix")
      prefix + base.take(keep) + tag + suffix
    }
  }

  /** `idx_<table><suffix>`, fitted. */
  def index(table: String, suffix: String): String = derived("idx_", table, suffix)

  /** The name PostgreSQL used for `name` before this was fitted: its first [[MaxLength]] bytes. */
  def truncated(name: String): String = name.take(MaxLength)

  private def hash(base: String): String = {
    val digest = MessageDigest
      .getInstance("SHA-256")
      .digest(base.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))
    digest.take(HashLength / 2).map(b => f"${b & 0xff}%02x").mkString
  }
}
