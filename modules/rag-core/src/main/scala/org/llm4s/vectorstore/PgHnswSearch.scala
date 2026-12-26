package org.llm4s.vectorstore

import java.sql.Connection
import scala.util.{ Try, Using }

/**
 * The scan budget a pgvector search sets before it runs, shared by `PgVectorStore` and the permission index's
 * `PgSearchIndex` (#3005).
 *
 * An HNSW index scan returns at most `hnsw.ef_search` rows (pgvector's default is 40), before any `WHERE` the scan
 * cannot apply. So a search sets it to at least `topK` (capped at pgvector's 1,000), and, on pgvector 0.8 or later,
 * turns on `hnsw.iterative_scan = relaxed_order`: the scan goes on past the budget until enough rows pass the filter,
 * so a selective filter (a metadata filter, or a permission filter that admits few of the rows) still gets `topK`
 * rows. A relaxed-order scan may return rows slightly out of order, so the caller sorts what it reads by score.
 *
 * Both are session settings, set on the connection before each search: a pooled connection keeps them, and every
 * search sets them again. On a server without an HNSW index they change nothing.
 */
private[llm4s] object PgHnswSearch {

  /** The most `hnsw.ef_search` pgvector takes. */
  val MaxEfSearch: Int = 1000

  /** Sets `hnsw.ef_search` for `topK`, and an iterative scan where the server's pgvector supports one. */
  def prepare(conn: Connection, topK: Int): Unit = {
    set(conn, "hnsw.ef_search", math.max(40, math.min(MaxEfSearch, topK)).toString)
    if (extensionAtLeast(conn, 0, 8)) set(conn, "hnsw.iterative_scan", "relaxed_order")
  }

  private def set(conn: Connection, name: String, value: String): Unit =
    Using.resource(conn.prepareStatement("SELECT set_config(?, ?, false)")) { stmt =>
      stmt.setString(1, name)
      stmt.setString(2, value)
      Using.resource(stmt.executeQuery())(_ => ())
    }

  /** Whether the installed `vector` extension is `major.minor` or later: 0.8 has iterative index scans, 0.7 `halfvec`. */
  def extensionAtLeast(conn: Connection, major: Int, minor: Int): Boolean =
    Try {
      Using.resource(conn.prepareStatement("SELECT extversion FROM pg_extension WHERE extname = 'vector'")) { stmt =>
        Using.resource(stmt.executeQuery())(rs => rs.next() && atLeast(rs.getString(1), major, minor))
      }
    }.getOrElse(false)

  private[vectorstore] def atLeast(version: String, major: Int, minor: Int): Boolean =
    Option(version).map(_.split('.').toSeq.flatMap(_.toIntOption)).exists {
      case Seq(ma, mi, _*) => ma > major || (ma == major && mi >= minor)
      case Seq(ma)         => ma > major
      case _               => false
    }
}
