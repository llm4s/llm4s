package org.llm4s.rag.permissions.pg

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.llm4s.util.Redaction
import org.llm4s.vectorstore.{
  KeywordSearchResult,
  PgIdentifiers,
  PgKeywordRanking,
  PgMetadataJson,
  PgVectorTableSchema
}
import org.postgresql.PGStatement

import java.sql.{ Connection, PreparedStatement }
import java.util.Locale
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Failure, Try, Using }

/**
 * BM25 through pg_textsearch.
 *
 * @param fallback answers a query that has no word to rank by
 */
final private[pg] class Bm25Backend(k1: Double, b: Double, fallback: PgKeywordBackend) extends PgKeywordBackend {

  private val Operation = "pg-search-index-bm25"
  private val MaxTerms  = 64

  private def indexName(tableName: String): String =
    Bm25Backend.indexName(tableName)

  override def initialize(conn: Connection, tableName: String): Result[Unit] =
    Try(conn.getAutoCommit)
      .flatMap { autoCommit =>
        val built = Try {
          conn.setAutoCommit(false)
          val problem = build(conn, indexName(tableName), tableName)
          if (problem.isEmpty) conn.commit() else conn.rollback()
          problem
        }.recoverWith { case e =>
          Try(conn.rollback())
          Failure(e)
        }
        val restored = Try(conn.setAutoCommit(autoCommit))
        built.flatMap(problem => restored.map(_ => problem))
      }
      .toEither
      .left
      .map(e => Redaction.scrubKnown(e.getMessage))
      .flatMap(_.toLeft(()))
      .left
      .map(reason => ProcessingError(Operation, s"BM25 keyword search is not available: $reason"))

  /** Creates the extension and the index, and says what is wrong with them, if anything. */
  private def build(conn: Connection, index: String, tableName: String): Option[String] = {
    Using.resource(conn.createStatement()) { stmt =>
      // so that replicas starting together do not both create the extension or the index
      stmt.execute("SELECT pg_advisory_xact_lock(hashtext('llm4s-pg-bm25'))")
      stmt.execute("CREATE EXTENSION IF NOT EXISTS pg_textsearch")
    }
    val version = column(conn, "SELECT extversion FROM pg_extension WHERE extname = ?", "pg_textsearch")
    if (!version.headOption.exists(Bm25Backend.supported))
      Some(
        s"pg_textsearch 1.6.1 or later is needed, found ${version.mkString}. " +
          "Upgrade it and run ALTER EXTENSION pg_textsearch UPDATE."
      )
    else {
      Using.resource(conn.createStatement()) { stmt =>
        // built over the rows already there, so nothing is embedded again
        // the helper takes no lock when the index exists, so a restart cannot deadlock a concurrent build (#4354)
        stmt.execute(
          PgVectorTableSchema.createIndex(
            tableName.toLowerCase(Locale.ROOT),
            "_content_bm25",
            s"USING bm25 (content) WITH (text_config='${PgSearchIndex.TextSearchConfig}', k1=$k1, b=$b)"
          )
        )
        // fails now, not at the first query, if the library cannot be used
        stmt.execute(s"SELECT to_bm25query('probe', '$index')")
      }
      val options = column(conn, "SELECT unnest(reloptions) FROM pg_class WHERE oid = to_regclass(?)", index)
        .map(_.split("=", 2))
        .collect { case Array(key, value) => key -> value }
        .toMap
      val same = options.get("k1").flatMap(_.toDoubleOption).contains(k1) &&
        options.get("b").flatMap(_.toDoubleOption).contains(b)
      Option.when(!same)(s"Index $index exists with other options than k1=$k1, b=$b. Drop it to rebuild it.")
    }
  }

  private def column(conn: Connection, sql: String, parameter: String): Seq[String] =
    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setString(1, parameter)
      Using.resource(stmt.executeQuery()) { rs =>
        val values = ArrayBuffer[String]()
        while (rs.next()) values += rs.getString(1)
        values.toSeq
      }
    }

  /** The terms that hold a word once stop words are dropped. */
  private def searchable(conn: Connection, terms: Seq[String]): Seq[String] =
    if (terms.isEmpty) Seq.empty
    else
      Using.resource(
        conn.prepareStatement(
          "SELECT t.word FROM unnest(?::text[]) WITH ORDINALITY AS t(word, ord) " +
            s"WHERE numnode(phraseto_tsquery('${PgSearchIndex.TextSearchConfig}', t.word)) > 0 ORDER BY t.ord"
        )
      ) { stmt =>
        stmt.setArray(1, conn.createArrayOf("text", terms.toArray[AnyRef]))
        Using.resource(stmt.executeQuery()) { rs =>
          val words = ArrayBuffer[String]()
          while (rs.next()) words += rs.getString(1)
          words.toSeq
        }
      }

  override def search(
    conn: Connection,
    tableName: String,
    whereClause: String,
    bind: (Connection, PreparedStatement, Int) => Int,
    queryText: String,
    topK: Int
  ): Seq[KeywordSearchResult] = {
    val terms = PgKeywordRanking.terms(queryText)
    // only the wanted words are limited: every excluded one must exclude
    val wanted = searchable(conn, terms.wanted).take(MaxTerms)
    if (wanted.isEmpty) fallback.search(conn, tableName, whereClause, bind, queryText, topK)
    else
      ranked(conn, tableName, whereClause, bind, wanted, searchable(conn, terms.excluded), topK)
  }

  private def ranked(
    conn: Connection,
    tableName: String,
    whereClause: String,
    bind: (Connection, PreparedStatement, Int) => Int,
    wanted: Seq[String],
    excluded: Seq[String],
    topK: Int
  ): Seq[KeywordSearchResult] = {
    // the configuration is named, so the connection's default_text_search_config does not matter
    val holds =
      s"${PgSearchIndex.ContentTsVector} @@ phraseto_tsquery('${PgSearchIndex.TextSearchConfig}', ?)"
    val matches =
      (Seq(wanted.map(_ => holds).mkString("(", " OR ", ")")) ++ excluded.map(_ => s"NOT $holds")).mkString(" AND ")
    val distance = s"content <@> to_bm25query(?, '${indexName(tableName)}')"
    // pg_textsearch returns negative scores, lower being better
    val sql = s"""
      SELECT id, content, metadata, -distance AS score
      FROM (
        SELECT id, content, metadata, $distance AS distance
        FROM $tableName
        WHERE $matches AND $whereClause
        ORDER BY $distance, id
        LIMIT ?
      ) AS ranked
      WHERE distance < 0
      ORDER BY score DESC, id
    """
    val rankedText = wanted.mkString(" ")

    Using.resource(conn.prepareStatement(sql)) { stmt =>
      // a generic plan cannot use the BM25 index's order, so never switch to a server-side prepared statement
      stmt.unwrap(classOf[PGStatement]).setPrepareThreshold(0)
      stmt.setString(1, rankedText)
      (wanted ++ excluded).zipWithIndex.foreach { case (term, i) => stmt.setString(i + 2, term) }
      val next = bind(conn, stmt, wanted.size + excluded.size + 2)
      stmt.setString(next, rankedText)
      stmt.setInt(next + 1, topK)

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

private[pg] object Bm25Backend {

  /** The BM25 index of a vectors table, named from the folded table name, as `dropSchema` finds it. */
  def indexName(tableName: String): String =
    PgIdentifiers.index(tableName.toLowerCase(Locale.ROOT), "_content_bm25").toLowerCase(Locale.ROOT)

  private val Version = raw"(\d+)\.(\d+)\.(\d+).*".r

  /** Whether this extension version is 1.6.1 or later; 1.5.1 fixed an index corruption. */
  def supported(version: String): Boolean = version match {
    case Version(major, minor, patch) =>
      Ordering[(Int, Int, Int)].gteq((major.toInt, minor.toInt, patch.toInt), (1, 6, 1))
    case _ => false
  }
}
