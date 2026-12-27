package org.llm4s.rag.permissions.pg

import org.llm4s.types.Result
import org.llm4s.vectorstore.KeywordSearchResult

import java.sql.{ Connection, PreparedStatement }

/**
 * How [[PgSearchIndex.keywordQuery]] matches and ranks chunks. Who may see a chunk is decided by [[PgSearchIndex]],
 * which passes that decision in as `whereClause`: an implementation must apply it inside its query, before the limit.
 */
private[pg] trait PgKeywordBackend {

  /** Prepares what this backend needs, after the vectors table exists. Safe to run repeatedly. */
  def initialize(conn: Connection, tableName: String): Result[Unit]

  /**
   * @param whereClause the permission and metadata condition, with `?` parameters
   * @param bind sets the parameters of `whereClause` from the given index, returning the next free one
   * @return at most `topK` matching chunks, best first, higher scores being better. Database errors are thrown.
   */
  def search(
    conn: Connection,
    tableName: String,
    whereClause: String,
    bind: (Connection, PreparedStatement, Int) => Int,
    queryText: String,
    topK: Int
  ): Seq[KeywordSearchResult]
}
