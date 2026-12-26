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
 *
 * An iterative scan still gives up, after `hnsw.max_scan_tuples` rows or at its memory limit, and an earlier pgvector
 * never goes past the budget. When the rows a caller may read are all far from the query, the search then returns too
 * few of them, or none. [[mayStopShort]] and [[exact]] let the permission index repeat such a search (#4381).
 */
private[llm4s] object PgHnswSearch {

  /** The most `hnsw.ef_search` pgvector takes. */
  val MaxEfSearch: Int = 1000

  /** Sets `hnsw.ef_search` for `topK`, and an iterative scan where the server's pgvector supports one. */
  def prepare(conn: Connection, topK: Int): Unit = {
    set(conn, "hnsw.ef_search", math.max(40, math.min(MaxEfSearch, topK)).toString)
    if (extensionAtLeast(conn, 0, 8)) set(conn, "hnsw.iterative_scan", "relaxed_order")
  }

  /**
   * Whether a search of `tableName` can miss rows that pass its filter: whether the table has an approximate index,
   * HNSW or IVFFlat, under any name.
   */
  def mayStopShort(conn: Connection, tableName: String): Boolean =
    Using.resource(
      conn.prepareStatement(
        "SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_am a ON a.oid = c.relam " +
          "WHERE i.indrelid = to_regclass(?) AND a.amname IN ('hnsw', 'ivfflat') LIMIT 1"
      )
    ) { stmt =>
      stmt.setString(1, tableName)
      Using.resource(stmt.executeQuery())(_.next())
    }

  /**
   * Runs `search` without an approximate index: the server sorts all the rows that pass its `WHERE`. It can still find
   * those rows through a B-tree or GIN index, by a bitmap scan.
   *
   * The settings hold for `search` only. They are rolled back to a savepoint, so a pooled connection does not keep them,
   * and a transaction the caller has open goes on as before. `search` must only read, as the rollback would undo a
   * write.
   */
  def exact[A](conn: Connection)(search: => A): A = {
    val autoCommit = conn.getAutoCommit
    if (autoCommit) conn.setAutoCommit(false)
    Using.resource(new AutoCloseable {
      override def close(): Unit = if (autoCommit) conn.setAutoCommit(true)
    }) { _ =>
      val before = conn.setSavepoint()
      Using.resource(new AutoCloseable {
        override def close(): Unit = {
          conn.rollback(before)
          conn.releaseSavepoint(before)
        }
      }) { _ =>
        ExactSettings.foreach { case (name, value) => set(conn, name, value, local = true) }
        search
      }
    }
  }

  /**
   * An approximate index is only read by a plain index scan. The second setting makes the server plan the search again:
   * a prepared statement may have a cached plan that reads the index, and the first does not change that one.
   */
  private val ExactSettings = Seq(
    "enable_indexscan" -> "off",
    "plan_cache_mode"  -> "force_custom_plan"
  )

  private def set(conn: Connection, name: String, value: String, local: Boolean = false): Unit =
    Using.resource(conn.prepareStatement(s"SELECT set_config(?, ?, $local)")) { stmt =>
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
