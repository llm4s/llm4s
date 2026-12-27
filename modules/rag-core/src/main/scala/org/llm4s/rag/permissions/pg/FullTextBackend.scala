package org.llm4s.rag.permissions.pg

import org.llm4s.types.Result
import org.llm4s.vectorstore.{
  KeywordMatch,
  KeywordSearchResult,
  PgKeywordRanking,
  PgKeywordSearchOptions,
  PgMetadataJson
}
import org.slf4j.Logger

import java.sql.{ Connection, PreparedStatement }
import scala.collection.mutable.ArrayBuffer
import scala.util.Using

/** Stock PostgreSQL full-text search, matching and ranking as `keywordSearch` says. The default backend. */
final private[pg] class FullTextBackend(keywordSearch: PgKeywordSearchOptions, logger: Logger)
    extends PgKeywordBackend {

  private val statisticsWarning = new PgKeywordRanking.StatisticsWarning(logger)

  // PgSchemaManager.extendVectorsTable already creates the GIN index this search uses
  override def initialize(conn: Connection, tableName: String): Result[Unit] = Right(())

  override def search(
    conn: Connection,
    tableName: String,
    whereClause: String,
    bind: (Connection, PreparedStatement, Int) => Int,
    queryText: String,
    topK: Int
  ): Seq[KeywordSearchResult] = {
    val ranked =
      if (keywordSearch.matching == KeywordMatch.AllTerms) None
      else {
        val condition = PgKeywordRanking.Condition(whereClause, bind)
        PgKeywordRanking.search(
          conn,
          PgSearchIndex.target(tableName),
          queryText,
          topK,
          keywordSearch,
          condition,
          statisticsWarning
        )
      }
    ranked.getOrElse(websearch(conn, tableName, queryText, topK, whereClause, bind))
  }

  /** Every term required, ranked with `ts_rank_cd`; and a query with no term to rank by, such as `-word`. */
  private def websearch(
    conn: Connection,
    tableName: String,
    queryText: String,
    topK: Int,
    whereClause: String,
    bind: (Connection, PreparedStatement, Int) => Int
  ): Seq[KeywordSearchResult] = {
    val sql = s"""
      SELECT id, content, metadata, ts_rank_cd(${PgSearchIndex.ContentTsVector}, tsq) AS score
      FROM $tableName, websearch_to_tsquery('${PgSearchIndex.TextSearchConfig}', ?) AS tsq
      WHERE ${PgSearchIndex.ContentTsVector} @@ tsq AND $whereClause
      ORDER BY score DESC, id
      LIMIT ?
    """

    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setString(1, queryText)
      val next = bind(conn, stmt, 2)
      stmt.setInt(next, topK)

      Using.resource(stmt.executeQuery()) { rs =>
        val buffer = ArrayBuffer[KeywordSearchResult]()
        while (rs.next())
          buffer += KeywordSearchResult(
            id = rs.getString("id"),
            content = Option(rs.getString("content")).getOrElse(""),
            score = rs.getDouble("score"),
            metadata = PgMetadataJson.read(rs.getString("metadata"))
          )
        buffer.toSeq
      }
    }
  }
}
