package org.llm4s.vectorstore

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result

import java.sql.Connection
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Failure, Try, Using }

/**
 * The HNSW indexes on a pgvector vectors table, built the same way for `PgVectorStore` and the permission index's
 * `PgSearchIndex`, which share the table's shape (`PgVectorTableSchema`) and its search expression (#3005, #3351).
 *
 * pgvector indexes only a column of a fixed dimension, and the table's `embedding` column takes any, so there is one
 * partial index per dimension: `idx_<table>_hnsw_<n>` on `(embedding::vector(n))` for the rows of dimension `n`, the
 * expression both searches order by. Above pgvector's 2,000 dimensions for `vector` it is on
 * `(embedding::halfvec(n))`, half precision, which takes 4,000 (#4283). An index is built under a new name before the
 * one it replaces is dropped, and only a valid one replaces it, so a failed build leaves the old index in place, and
 * the next one clears what a build that stopped halfway left. One session at a time builds an index on a table. Names
 * are fitted to Postgres's 63-byte limit by [[PgIdentifiers]]. The table name is interpolated into SQL, so callers have
 * validated it.
 */
private[llm4s] object PgHnswIndex {

  /** The most dimensions pgvector's HNSW index takes for a `vector`. */
  val MaxVectorDimensions: Int = 2000

  /** The most dimensions pgvector's HNSW index takes, for a `halfvec`. */
  val MaxIndexedDimensions: Int = 4000

  /**
   * How an index is built.
   *
   * @param m maximum connections per layer
   * @param efConstruction size of the candidate list while building
   * @param concurrently build without blocking writes to the table (`CREATE INDEX CONCURRENTLY`)
   */
  final case class Build(m: Int, efConstruction: Int, concurrently: Boolean)

  /** A refusal of `dimensions` outside `1` to [[MaxIndexedDimensions]], with `errorId` as the error's context. */
  def checkDimensions(dimensions: Int, errorId: String): Result[Unit] =
    if (dimensions <= 0 || dimensions > MaxIndexedDimensions)
      Left(ProcessingError(errorId, s"An HNSW index takes 1 to $MaxIndexedDimensions dimensions, not $dimensions"))
    else Right(())

  /** The type the rows of dimension `dim` are indexed as. */
  private def indexedType(dim: Int): String = if (dim > MaxVectorDimensions) s"halfvec($dim)" else s"vector($dim)"

  /**
   * The type a search over the rows of dimension `dim` orders by: the index's, so that it is used. Above
   * [[MaxVectorDimensions]] that is `halfvec` only once such an index exists; until then a search compares every row,
   * at full precision, on any version of pgvector.
   */
  def searchType(conn: Connection, tableName: String, dim: Int): String =
    if (dim > MaxVectorDimensions && dim <= MaxIndexedDimensions && exists(conn, tableName, dim)) indexedType(dim)
    else s"vector($dim)"

  /** Whether the table has a valid index for the rows of dimension `dim`; one still being built is not valid. */
  def exists(conn: Connection, tableName: String, dim: Int): Boolean =
    isValid(conn, name(tableName, dim)) || isValid(conn, freshName(tableName, dim))

  /**
   * Builds one index per dimension the table holds, then drops the whole-column index (`idx_<table>_hnsw`) earlier
   * versions of `PgVectorStore` tried to build. A dimension pgvector cannot index is a `Left`, after the others are
   * built. The lock is held until all of it is done: dropping an index deadlocks with a concurrent build too.
   */
  def buildAll(conn: Connection, tableName: String, options: Build, errorId: String): Result[Unit] =
    alone(conn, tableName, options, errorId) {
      val dims = Using.resource(conn.createStatement()) { stmt =>
        Using.resource(stmt.executeQuery(s"SELECT DISTINCT embedding_dim FROM $tableName ORDER BY embedding_dim")) {
          rs =>
            val found = ArrayBuffer.empty[Int]
            while (rs.next()) found += rs.getInt(1)
            found.toSeq
        }
      }
      val (indexed, refused) = dims.partition(checkDimensions(_, errorId).isRight)
      for {
        _ <- indexed.foldLeft[Result[Unit]](Right(()))((built, dim) =>
          built.flatMap(_ => checkVersion(conn, dim, errorId)).map(_ => replace(conn, tableName, dim, options))
        )
        _ = execute(conn, s"DROP INDEX ${concurrently(options)}IF EXISTS ${PgIdentifiers.index(tableName, "_hnsw")}")
        _ <- refused.headOption.fold[Result[Unit]](Right(()))(checkDimensions(_, errorId))
      } yield ()
    }

  /** Builds the index for the rows of dimension `dim`, whether or not the table holds any yet. */
  def build(conn: Connection, tableName: String, dim: Int, options: Build, errorId: String): Result[Unit] =
    for {
      _ <- checkDimensions(dim, errorId)
      _ <- checkVersion(conn, dim, errorId)
      _ <- alone(conn, tableName, options, errorId)(Right(replace(conn, tableName, dim, options)))
    } yield ()

  /** A refusal of a dimension that needs `halfvec`, on a pgvector without it. */
  private def checkVersion(conn: Connection, dim: Int, errorId: String): Result[Unit] =
    if (dim > MaxVectorDimensions && !PgHnswSearch.extensionAtLeast(conn, 0, 7))
      Left(
        ProcessingError(
          errorId,
          s"An HNSW index on $dim dimensions, over $MaxVectorDimensions, needs pgvector 0.7 or later"
        )
      )
    else Right(())

  /**
   * Runs `f` while this session holds the lock on building an index on the table, or says that another one does. The
   * lock is on the table and not on one dimension of it, since Postgres runs one `CREATE INDEX CONCURRENTLY` on a table
   * at a time: a second one, for any dimension, waits for the table while the first waits for its transaction, which is
   * a deadlock. For the same reason it never waits for the lock. The lock is the transaction's when there is one, since
   * a failed statement in it would keep `pg_advisory_unlock` from running.
   */
  private def alone(conn: Connection, tableName: String, options: Build, errorId: String)(
    f: => Result[Unit]
  ): Result[Unit] = {
    def call(function: String): Boolean =
      Using.resource(
        conn.prepareStatement(
          s"SELECT $function(hashtextextended(concat_ws(' ', 'llm4s-hnsw', to_regclass(?)::oid), 0))"
        )
      ) { stmt =>
        stmt.setString(1, tableName)
        Using.resource(stmt.executeQuery())(rs => rs.next() && rs.getBoolean(1))
      }

    def locked: Result[Unit] = {
      val session = conn.getAutoCommit
      if (!call(if (session) "pg_try_advisory_lock" else "pg_try_advisory_xact_lock"))
        Left(ProcessingError(errorId, s"Another session is building an HNSW index of $tableName"))
      else if (session)
        Using.resource(new AutoCloseable {
          override def close(): Unit = { call("pg_advisory_unlock"); () }
        })(_ => f)
      else f
    }
    if (options.concurrently) outsideTransaction(conn)(locked) else locked
  }

  private def concurrently(options: Build): String = if (options.concurrently) "CONCURRENTLY " else ""

  private def replace(conn: Connection, tableName: String, dim: Int, options: Build): Unit = {
    val current = name(tableName, dim)
    val fresh   = freshName(tableName, dim)

    // a build that stopped between dropping the old index and renaming the new one left only the new one: keep it
    if (isValid(conn, fresh) && !isValid(conn, current)) {
      execute(conn, s"DROP INDEX ${concurrently(options)}IF EXISTS $current")
      execute(conn, s"ALTER INDEX $fresh RENAME TO $current")
    }
    def dropFresh(): Unit = execute(conn, s"DROP INDEX ${concurrently(options)}IF EXISTS $fresh")

    dropFresh()
    // a failed concurrent build leaves an invalid index, which every write would go on maintaining
    Try(
      execute(
        conn,
        s"CREATE INDEX ${concurrently(options)}$fresh ON $tableName USING hnsw " +
          s"((embedding::${indexedType(dim)}) ${indexedType(dim).takeWhile(_ != '(')}_cosine_ops) " +
          s"WITH (m = ${options.m}, ef_construction = ${options.efConstruction}) WHERE embedding_dim = $dim"
      )
    ).recoverWith { case e if options.concurrently => Try(dropFresh()); Failure(e) }.get

    execute(conn, s"DROP INDEX ${concurrently(options)}IF EXISTS $current")
    execute(conn, s"ALTER INDEX $fresh RENAME TO $current")
  }

  private def name(tableName: String, dim: Int): String      = PgIdentifiers.index(tableName, s"_hnsw_$dim")
  private def freshName(tableName: String, dim: Int): String = PgIdentifiers.index(tableName, s"_hnsw_${dim}_new")

  private def isValid(conn: Connection, index: String): Boolean =
    Using.resource(conn.prepareStatement("SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass(?)")) { stmt =>
      stmt.setString(1, index)
      Using.resource(stmt.executeQuery())(rs => rs.next() && rs.getBoolean(1))
    }

  private def execute(conn: Connection, sql: String): Unit =
    Using.resource(conn.createStatement()) { stmt =>
      stmt.execute(sql)
      ()
    }

  /** Runs `f` with auto-commit on, as `CONCURRENTLY` needs: a caller's pool may hand out connections without it. */
  private def outsideTransaction[A](conn: Connection)(f: => A): A =
    if (conn.getAutoCommit) f
    else
      Using.resource(new AutoCloseable {
        conn.setAutoCommit(true)
        override def close(): Unit = conn.setAutoCommit(false)
      })(_ => f)
}
