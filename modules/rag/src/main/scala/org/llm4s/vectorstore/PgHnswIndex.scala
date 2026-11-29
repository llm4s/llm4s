package org.llm4s.vectorstore

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result

import java.sql.Connection
import scala.collection.mutable.ArrayBuffer
import scala.util.Using

/**
 * The HNSW indexes on a pgvector vectors table, built the same way for `PgVectorStore` and the permission index's
 * `PgSearchIndex`, which share the table's shape (`PgVectorTableSchema`) and its search expression (#3005, #3351).
 *
 * pgvector indexes only a column of a fixed dimension, and the table's `embedding` column takes any, so there is one
 * partial index per dimension: `idx_<table>_hnsw_<n>` on `(embedding::vector(n))` for the rows of dimension `n`, the
 * expression both searches order by. An index is built under a new name before the one it replaces is dropped, so a
 * failed build leaves the old index in place. Names are fitted to Postgres's 63-byte limit by [[PgIdentifiers]]. The table name is interpolated into SQL, so callers have validated it.
 */
private[llm4s] object PgHnswIndex {

  /** The most dimensions pgvector's HNSW index takes for a `vector` column. */
  val MaxIndexedDimensions: Int = 2000

  /** A refusal of `dimensions` outside `1` to [[MaxIndexedDimensions]], with `errorId` as the error's context. */
  def checkDimensions(dimensions: Int, errorId: String): Result[Unit] =
    if (dimensions <= 0 || dimensions > MaxIndexedDimensions)
      Left(ProcessingError(errorId, s"An HNSW index takes 1 to $MaxIndexedDimensions dimensions, not $dimensions"))
    else Right(())

  /**
   * Builds one index per dimension the table holds, then drops the whole-column index (`idx_<table>_hnsw`) earlier
   * versions of `PgVectorStore` tried to build.
   */
  def buildAll(conn: Connection, tableName: String, m: Int, efConstruction: Int): Unit =
    Using.resource(conn.createStatement()) { stmt =>
      val dims = Using.resource(stmt.executeQuery(s"SELECT DISTINCT embedding_dim FROM $tableName")) { rs =>
        val found = ArrayBuffer.empty[Int]
        while (rs.next()) found += rs.getInt(1)
        found.toSeq
      }
      dims.foreach(dim => build(stmt, tableName, dim, m, efConstruction))
      stmt.execute(s"DROP INDEX IF EXISTS ${PgIdentifiers.index(tableName, "_hnsw")}")
      ()
    }

  /** Builds the index for the rows of dimension `dim`, whether or not the table holds any yet. */
  def build(conn: Connection, tableName: String, dim: Int, m: Int, efConstruction: Int): Unit =
    Using.resource(conn.createStatement())(stmt => build(stmt, tableName, dim, m, efConstruction))

  private def build(stmt: java.sql.Statement, tableName: String, dim: Int, m: Int, efConstruction: Int): Unit = {
    val name  = PgIdentifiers.index(tableName, s"_hnsw_$dim")
    val fresh = PgIdentifiers.index(tableName, s"_hnsw_${dim}_new")
    stmt.execute(s"DROP INDEX IF EXISTS $fresh")
    stmt.execute(
      s"CREATE INDEX $fresh ON $tableName USING hnsw ((embedding::vector($dim)) vector_cosine_ops) " +
        s"WITH (m = ${m.toInt}, ef_construction = ${efConstruction.toInt}) WHERE embedding_dim = $dim"
    )
    stmt.execute(s"DROP INDEX IF EXISTS $name")
    stmt.execute(s"ALTER INDEX $fresh RENAME TO $name")
  }
}
