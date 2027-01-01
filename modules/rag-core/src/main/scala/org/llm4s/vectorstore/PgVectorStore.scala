package org.llm4s.vectorstore

import org.llm4s.types.Result
import org.llm4s.error.{ ProcessingError, LLMError }
import org.llm4s.util.{ SqlIdentifier, Redaction }
import org.llm4s.security.Secret

import java.sql.{ Connection, PreparedStatement, ResultSet }
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Try, Using }
import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }

/**
 * PostgreSQL + pgvector implementation of VectorStore.
 *
 * Uses pgvector extension for efficient vector similarity search
 * with support for IVFFlat and HNSW indexes.
 *
 * Features:
 * - Hardware-accelerated vector operations
 * - HNSW indexing for fast approximate nearest neighbor search
 * - Connection pooling via HikariCP
 * - ACID transactions
 * - Scalable to millions of vectors
 * - Graceful handling of corrupt embeddings
 *
 * Corrupt Embedding Handling:
 * - Records with unparseable embeddings are skipped during search/query/list operations
 * - get() returns None for records with corrupt embeddings
 * - Corrupt records are logged with id and embedding_dim for debugging
 * - Operations continue successfully with remaining valid records
 * - No silent data corruption - failures are observable via logs
 *
 * Requirements:
 * - PostgreSQL 16+ with pgvector extension (18+ recommended)
 * - Run: CREATE EXTENSION IF NOT EXISTS vector;
 *
 * @param dataSource JDBC connection pool: one the store created (HikariCP), or a caller-owned `javax.sql.DataSource`
 * @param tableName  Name of the vectors table
 * @param ownsDataSource Whether to close dataSource on close()
 */
final class PgVectorStore private (
  private val dataSource: DataSource,
  val tableName: String,
  private val ownsDataSource: Boolean
) extends VectorStore {

  // Initialize schema on creation
  initializeSchema()

  // The table's DDL is shared with PgSearchIndex, which writes to the same table (see PgVectorTableSchema).
  private def initializeSchema(): Unit =
    withConnection { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        PgVectorTableSchema.statements(tableName).foreach(sql => stmt.execute(sql))
      }
      ()
    }

  /**
   * Creates an HNSW index for faster similarity search: one per embedding dimension the table holds, since pgvector
   * indexes only a column of a fixed dimension and the store's `embedding` column takes any (#3005). Each is a
   * partial index on `(embedding::vector(n))` for the rows of dimension `n`, the expression [[search]] orders by; for
   * 2,001 to 4,000 dimensions on `(embedding::halfvec(n))`, which needs pgvector 0.7 or later (#4283).
   * Call this after bulk loading data for best performance; a dimension added later needs another call.
   *
   * An index is built under a new name before the one it replaces is dropped, so a failed build leaves the old index
   * in place. The whole-column index earlier versions tried to build is dropped once the new ones exist.
   *
   * @param m Maximum number of connections per layer (default 16)
   * @param efConstruction Size of dynamic candidate list (default 64)
   * @param concurrently build without blocking writes to the table (`CREATE INDEX CONCURRENTLY`): slower, and for a
   *                     table in use
   */
  def createHnswIndex(m: Int = 16, efConstruction: Int = 64, concurrently: Boolean = false): Result[Unit] =
    hnsw("create HNSW index") { conn =>
      PgHnswIndex.buildAll(conn, tableName, PgHnswIndex.Build(m, efConstruction, concurrently), "pgvector-store")
    }

  /** The method as 1.1.0 had it, for Java callers and for code compiled against that version. */
  def createHnswIndex(m: Int, efConstruction: Int): Result[Unit] =
    createHnswIndex(m, efConstruction, concurrently = false)

  /**
   * Creates the HNSW index for the rows of dimension `dimensions` (see the other overload), whether or not the table
   * holds any yet: 1 to 4,000 dimensions.
   */
  def createHnswIndex(dimensions: Int, m: Int, efConstruction: Int): Result[Unit] =
    createHnswIndex(dimensions, m, efConstruction, concurrently = false)

  /** Creates the HNSW index for the rows of dimension `dimensions`, blocking no writes if `concurrently`. */
  def createHnswIndex(dimensions: Int, m: Int, efConstruction: Int, concurrently: Boolean): Result[Unit] =
    PgHnswIndex.checkDimensions(dimensions, "pgvector-store").flatMap { _ =>
      hnsw("create HNSW index") { conn =>
        val options = PgHnswIndex.Build(m, efConstruction, concurrently)
        PgHnswIndex.build(conn, tableName, dimensions, options, "pgvector-store")
      }
    }

  /**
   * Whether the table has an HNSW index for the rows of dimension `dimensions` that searches can use, so that an
   * application can create it only when it is missing: `createHnswIndex` builds it again each time.
   */
  def hasHnswIndex(dimensions: Int): Result[Boolean] =
    hnsw("look up HNSW index")(conn => Right(PgHnswIndex.exists(conn, tableName, dimensions)))

  private def hnsw[A](action: String)(f: Connection => Result[A]): Result[A] =
    Try(withConnection(f)).toEither.left
      .map(e => ProcessingError("pgvector-store", s"Failed to $action: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def upsert(record: VectorRecord): Result[Unit] =
    Try {
      withConnection { conn =>
        val sql = s"""
          INSERT INTO $tableName (id, embedding, embedding_dim, content, metadata, created_at)
          VALUES (?, ?::vector, ?, ?, ?::jsonb, clock_timestamp())
          ON CONFLICT (id) DO UPDATE SET
            embedding = EXCLUDED.embedding,
            embedding_dim = EXCLUDED.embedding_dim,
            content = EXCLUDED.content,
            metadata = EXCLUDED.metadata,
            created_at = clock_timestamp()
        """

        Using.resource(conn.prepareStatement(sql)) { stmt =>
          stmt.setString(1, record.id)
          stmt.setString(2, PostgresVectorHelpers.embeddingToString(record.embedding))
          stmt.setInt(3, record.dimensions)
          record.content match {
            case Some(c) => stmt.setString(4, c)
            case None    => stmt.setNull(4, java.sql.Types.VARCHAR)
          }
          stmt.setString(5, PgMetadataJson.write(record.metadata))
          stmt.executeUpdate()
          ()
        }
      }
    }.toEither.left.map(e => ProcessingError("pgvector-store", s"Failed to upsert: ${PgErrors.message(e)}"))

  override def upsertBatch(records: Seq[VectorRecord]): Result[Unit] =
    if (records.isEmpty) Right(())
    else
      Try {
        withConnection { conn =>
          conn.setAutoCommit(false)
          val result = Try {
            val sql = s"""
            INSERT INTO $tableName (id, embedding, embedding_dim, content, metadata, created_at)
            VALUES (?, ?::vector, ?, ?, ?::jsonb, clock_timestamp())
            ON CONFLICT (id) DO UPDATE SET
              embedding = EXCLUDED.embedding,
              embedding_dim = EXCLUDED.embedding_dim,
              content = EXCLUDED.content,
              metadata = EXCLUDED.metadata,
              created_at = clock_timestamp()
          """

            Using.resource(conn.prepareStatement(sql)) { stmt =>
              records.foreach { record =>
                stmt.setString(1, record.id)
                stmt.setString(2, PostgresVectorHelpers.embeddingToString(record.embedding))
                stmt.setInt(3, record.dimensions)
                record.content match {
                  case Some(c) => stmt.setString(4, c)
                  case None    => stmt.setNull(4, java.sql.Types.VARCHAR)
                }
                stmt.setString(5, PgMetadataJson.write(record.metadata))
                stmt.addBatch()
              }
              stmt.executeBatch()
            }
          }

          result match {
            case scala.util.Success(_) =>
              conn.commit()
              conn.setAutoCommit(true)
              Right(())
            case scala.util.Failure(e) =>
              conn.rollback()
              conn.setAutoCommit(true)
              Left(ProcessingError("pgvector-store", s"Failed to upsert batch: ${PgErrors.message(e)}"))
          }
        }
      }.toEither.left
        .map[LLMError](e => ProcessingError("pgvector-store", s"Failed to upsert batch: ${PgErrors.message(e)}"))
        .flatMap(identity)

  /**
   * Search for the most similar vectors.
   *
   * Note: if the database contains corrupt embeddings, those rows are silently skipped.
   * Because filtering happens after the SQL `LIMIT topK`, fewer than `topK` results may
   * be returned when corrupt rows are present.
   */
  override def search(
    queryVector: Array[Float],
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] =
    Try {
      withFilter(filter) { (conn, whereClause, params) =>

        // Only rows of the query's dimension can be compared, and ordering by `embedding::vector(n)` within them is
        // the expression `createHnswIndex` indexes, so an index is used when one exists (#3005). The cosine distance
        // `<=>` in [0, 2] becomes (1 + cos) / 2, the scale every store returns (#3006). It is computed from the full
        // vectors, also when a half-precision index over 2,000 dimensions chose the rows (#4283).
        val dim     = queryVector.length
        val ordered = PgHnswIndex.searchType(conn, tableName, dim)
        val sql = s"""
          SELECT id, embedding, embedding_dim, content, metadata,
                 (embedding::vector($dim)) <=> ?::vector($dim) AS distance
          FROM $tableName
          WHERE embedding_dim = $dim AND ($whereClause)
          ORDER BY (embedding::$ordered) <=> ?::$ordered
          LIMIT ?
        """

        // an HNSW scan's budget: at least topK rows, and an iterative scan past a filter where pgvector has one
        PgHnswSearch.prepare(conn, topK)

        Using.resource(conn.prepareStatement(sql)) { stmt =>
          val vectorStr = PostgresVectorHelpers.embeddingToString(queryVector)
          stmt.setString(1, vectorStr)

          params.zipWithIndex.foreach { case (param, idx) =>
            setParameter(stmt, idx + 2, param)
          }

          stmt.setString(params.size + 2, vectorStr)
          stmt.setInt(params.size + 3, topK)

          Using.resource(stmt.executeQuery()) { rs =>
            val results                 = ArrayBuffer.empty[ScoredRecord]
            var error: Option[LLMError] = None

            while (rs.next() && error.isEmpty)
              rowToRecord(rs) match {
                case Right(record) =>
                  // a zero vector has no direction: pgvector's distance to it is NaN, which scores 0 (#3006)
                  results += ScoredRecord(record, VectorScores.fromCosineDistance(rs.getDouble("distance")))
                case Left(e) =>
                  error = Some(e)
              }

            // a relaxed-order iterative scan may return rows slightly out of order (PgHnswSearch)
            error match {
              case Some(e) => Left(e)
              case None    => Right(results.toSeq.sortBy(r => (-r.score, r.record.id)))
            }
          }
        }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pgvector-store", s"Search failed: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)
      .flatMap(results =>
        if (results.nonEmpty) Right(results) else dimensionMismatch(queryVector.length).toLeft(results)
      )

  /**
   * The error for a query of `dim` dimensions on a table that holds rows, none of that dimension: refused, as before
   * the search filtered on the dimension (#3005), rather than answered with nothing.
   */
  private def dimensionMismatch(dim: Int): Option[LLMError] =
    Try {
      withConnection { conn =>
        Using.resource(
          conn.prepareStatement(
            s"SELECT embedding_dim FROM $tableName WHERE NOT EXISTS (SELECT 1 FROM $tableName WHERE embedding_dim = ?) LIMIT 1"
          )
        ) { stmt =>
          stmt.setInt(1, dim)
          Using.resource(stmt.executeQuery())(rs => Option.when(rs.next())(rs.getInt(1)))
        }
      }
    }.toOption.flatten.map(stored =>
      ProcessingError(
        "pgvector-store",
        s"Dimension mismatch: query vector has $dim dimensions, but stored vectors have $stored dimensions"
      )
    )

  override def get(id: String): Result[Option[VectorRecord]] =
    Try {
      withConnection { conn =>
        Using.resource(conn.prepareStatement(s"SELECT * FROM $tableName WHERE id = ?")) { stmt =>
          stmt.setString(1, id)
          Using.resource(stmt.executeQuery()) { rs =>
            if (rs.next()) {
              rowToRecord(rs).map(Some(_))
            } else {
              Right(None)
            }
          }
        }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pgvector-store", s"Failed to get: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] =
    if (ids.isEmpty) Right(Seq.empty)
    else
      Try {
        withConnection { conn =>
          // one array parameter, however many ids: `IN (?, ...)` failed past 65,535 bind parameters (#3025)
          val sql = s"SELECT * FROM $tableName WHERE id = ANY(?)"

          Using.resource(conn.prepareStatement(sql)) { stmt =>
            stmt.setArray(1, conn.createArrayOf("text", ids.toArray[AnyRef]))
            Using.resource(stmt.executeQuery()) { rs =>
              val records                 = ArrayBuffer.empty[VectorRecord]
              var error: Option[LLMError] = None

              while (rs.next() && error.isEmpty)
                rowToRecord(rs) match {
                  case Right(r) => records += r
                  case Left(e)  => error = Some(e)
                }

              error match {
                case Some(e) => Left(e)
                case None    => Right(records.toSeq)
              }
            }
          }
        }
      }.toEither.left
        .map[LLMError](e =>
          ProcessingError("pgvector-store", s"Failed to get batch: ${Redaction.scrubKnown(e.getMessage)}")
        )
        .flatMap(identity)

  override def delete(id: String): Result[Unit] =
    Try {
      withConnection { conn =>
        Using.resource(conn.prepareStatement(s"DELETE FROM $tableName WHERE id = ?")) { stmt =>
          stmt.setString(1, id)
          stmt.executeUpdate()
          ()
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pgvector-store", s"Failed to delete: ${Redaction.scrubKnown(e.getMessage)}")
    )

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else
      Try {
        withConnection { conn =>
          Using.resource(conn.prepareStatement(s"DELETE FROM $tableName WHERE id = ANY(?)")) { stmt =>
            stmt.setArray(1, conn.createArrayOf("text", ids.toArray[AnyRef]))
            stmt.executeUpdate()
            ()
          }
        }
      }.toEither.left.map(e =>
        ProcessingError("pgvector-store", s"Failed to delete batch: ${Redaction.scrubKnown(e.getMessage)}")
      )

  override def deleteByPrefix(prefix: String): Result[Long] =
    Try {
      withConnection { conn =>
        Using.resource(
          conn.prepareStatement(s"DELETE FROM $tableName WHERE id LIKE ? ${SqlLikePattern.EscapeClause}")
        ) { stmt =>
          stmt.setString(1, SqlLikePattern.prefix(prefix))
          stmt.executeUpdate().toLong
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pgvector-store", s"Failed to delete by prefix: ${Redaction.scrubKnown(e.getMessage)}")
    )

  override def deleteByFilter(filter: MetadataFilter): Result[Long] =
    Try {
      withFilter(Some(filter)) { (conn, whereClause, params) =>
        val sql = s"DELETE FROM $tableName WHERE $whereClause"

        Using.resource(conn.prepareStatement(sql)) { stmt =>
          params.zipWithIndex.foreach { case (param, idx) =>
            setParameter(stmt, idx + 1, param)
          }
          Right(stmt.executeUpdate().toLong)
        }
      }
    }.toEither.left
      .map[LLMError](e =>
        ProcessingError("pgvector-store", s"Failed to delete by filter: ${Redaction.scrubKnown(e.getMessage)}")
      )
      .flatMap(identity)

  override def count(filter: Option[MetadataFilter]): Result[Long] =
    Try {
      withFilter(filter) { (conn, whereClause, params) =>
        val sql = s"SELECT COUNT(*) FROM $tableName WHERE $whereClause"

        Using.resource(conn.prepareStatement(sql)) { stmt =>
          params.zipWithIndex.foreach { case (param, idx) =>
            setParameter(stmt, idx + 1, param)
          }
          Using.resource(stmt.executeQuery()) { rs =>
            rs.next()
            Right(rs.getLong(1))
          }
        }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pgvector-store", s"Failed to count: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    Try {
      withFilter(filter) { (conn, whereClause, params) =>
        val sql = s"SELECT * FROM $tableName WHERE $whereClause ORDER BY created_at, id LIMIT ? OFFSET ?"

        Using.resource(conn.prepareStatement(sql)) { stmt =>
          params.zipWithIndex.foreach { case (param, idx) =>
            setParameter(stmt, idx + 1, param)
          }
          stmt.setInt(params.size + 1, limit)
          stmt.setInt(params.size + 2, offset)

          Using.resource(stmt.executeQuery()) { rs =>
            val records                 = ArrayBuffer.empty[VectorRecord]
            var error: Option[LLMError] = None

            while (rs.next() && error.isEmpty)
              rowToRecord(rs) match {
                case Right(r) => records += r
                case Left(e)  => error = Some(e)
              }

            error match {
              case Some(e) => Left(e)
              case None    => Right(records.toSeq)
            }
          }
        }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pgvector-store", s"Failed to list: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  /**
   * Every record, by id (#4419): `id` is the primary key, so each page starts after the last id read, every page costs
   * the same, and a record deleted meanwhile shifts nothing.
   */
  override private[llm4s] def foreachPage(pageSize: Int)(visit: Seq[VectorRecord] => Result[Unit]): Result[Long] =
    VectorStore.Cursor.checked(pageSize)(VectorStore.Cursor.walk[String](None)(pageAfter(_, pageSize))(visit))

  private def pageAfter(after: Option[String], pageSize: Int): Result[(Seq[VectorRecord], Option[String])] =
    Try {
      withConnection { conn =>
        val where = if (after.isDefined) "WHERE id > ? " else ""
        Using.resource(conn.prepareStatement(s"SELECT * FROM $tableName ${where}ORDER BY id LIMIT ?")) { stmt =>
          after.foreach(stmt.setString(1, _))
          stmt.setInt(if (after.isDefined) 2 else 1, pageSize)
          Using.resource(stmt.executeQuery()) { rs =>
            val records = ArrayBuffer.empty[Result[VectorRecord]]
            while (rs.next())
              records += rowToRecord(rs)
            org.llm4s.types.Result.sequence(records.toList)
          }
        }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pgvector-store", s"Failed to list: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)
      .map(records => (records, if (records.size < pageSize) None else records.lastOption.map(_.id)))

  override def clear(): Result[Unit] =
    Try {
      withConnection { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          stmt.execute(s"TRUNCATE TABLE $tableName")
          ()
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pgvector-store", s"Failed to clear: ${Redaction.scrubKnown(e.getMessage)}")
    )

  override def stats(): Result[VectorStoreStats] =
    Try {
      withConnection { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          val total = Using.resource(stmt.executeQuery(s"SELECT COUNT(*) FROM $tableName")) { rs =>
            rs.next()
            rs.getLong(1)
          }

          val dims =
            Using.resource(stmt.executeQuery(s"SELECT DISTINCT embedding_dim FROM $tableName")) { rs =>
              val buffer = ArrayBuffer.empty[Int]
              while (rs.next())
                buffer += rs.getInt(1)
              buffer.toSet
            }

          // Get table size
          val size = Try {
            Using.resource(stmt.executeQuery(s"SELECT pg_total_relation_size('$tableName')")) { rs =>
              rs.next()
              Some(rs.getLong(1))
            }
          }.getOrElse(None)

          VectorStoreStats(
            totalRecords = total,
            dimensions = dims,
            sizeBytes = size
          )
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pgvector-store", s"Failed to get stats: ${Redaction.scrubKnown(e.getMessage)}")
    )

  private val closed = new AtomicBoolean(false)

  /** Closes the connection pool only if this store owns it; a caller-owned `DataSource` is left open. */
  override def close(): Unit =
    if (ownsDataSource && closed.compareAndSet(false, true)) PgDataSources.closeOwned(dataSource)

  // ============================================================
  // Helper Methods
  // ============================================================

  private def withConnection[A](f: Connection => A): A =
    Using.resource(dataSource.getConnection)(f)

  private def rowToRecord(rs: ResultSet): Result[VectorRecord] = {
    val embeddingStr = rs.getString("embedding")

    PostgresVectorHelpers.stringToEmbedding(embeddingStr).map { embedding =>
      val content      = Option(rs.getString("content")).filter(_.nonEmpty)
      val metadataJson = rs.getString("metadata")
      val metadata     = PgMetadataJson.read(metadataJson)

      VectorRecord(
        id = rs.getString("id"),
        embedding = embedding,
        content = content,
        metadata = metadata
      )
    }
  }

  /** [[withConnection]], with `filter` as SQL this server can run; a filter it cannot run is refused. */
  private def withFilter[A](filter: Option[MetadataFilter])(
    f: (Connection, String, Seq[String]) => Result[A]
  ): Result[A] =
    withConnection { conn =>
      PgMetadataFilterSql.forServer(conn, filter).flatMap { case (condition, params) => f(conn, condition, params) }
    }

  private def setParameter(stmt: PreparedStatement, index: Int, value: Any): Unit = value match {
    case s: String  => stmt.setString(index, s)
    case i: Int     => stmt.setInt(index, i)
    case l: Long    => stmt.setLong(index, l)
    case d: Double  => stmt.setDouble(index, d)
    case b: Boolean => stmt.setBoolean(index, b)
    case null       => stmt.setNull(index, java.sql.Types.NULL)
    case other      => stmt.setString(index, other.toString)
  }

}

object PgVectorStore {

  /** The most dimensions pgvector's HNSW index takes on a `vector` column. */
  val MaxIndexedDimensions: Int = PgHnswIndex.MaxIndexedDimensions

  /**
   * Validate a table name against PostgreSQL identifier rules.
   * Delegates to the shared SqlIdentifier validator.
   */
  def validateTableName(name: String): Result[String] =
    SqlIdentifier.validate(name, "pgvector-store")

  /**
   * Create a PgVectorStore from an existing `javax.sql.DataSource` after validating the table name.
   * Validation is performed before any side-effects (like opening connections) occur.
   *
   * By default, the dataSource is NOT owned (ownsDataSource = false), meaning the caller remains
   * responsible for managing the dataSource lifecycle. Pass ownsDataSource = true if you want
   * the PgVectorStore to close the dataSource on close(). This is safe for exclusive-use pools
   * but dangerous for shared pools across multiple stores. An owned `dataSource` is closed only if it is
   * `AutoCloseable`, as HikariCP's is.
   *
   * Any `DataSource` works: a doobie `HikariTransactor`'s `kernel`, a Play or Slick pool, or pgjdbc's
   * `PGSimpleDataSource`. Store calls are blocking JDBC; run them on a blocking pool from effectful code.
   */
  def create(dataSource: DataSource, tableName: String, ownsDataSource: Boolean = false): Result[PgVectorStore] =
    validateTableName(tableName).flatMap { _ =>
      Try {
        new PgVectorStore(dataSource, tableName, ownsDataSource)
      }.toEither.left.map(e =>
        ProcessingError("pgvector-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}")
      )
    }

  /**
   * Configuration for PgVectorStore.
   *
   * @param host Database host
   * @param port Database port
   * @param database Database name
   * @param user Database user
   * @param password Database password
   * @param tableName Table name for vectors (default: "vectors")
   * @param maxPoolSize Maximum connection pool size (default: 10)
   */
  final case class Config(
    host: String = "localhost",
    port: Int = 5432,
    database: String = "postgres",
    user: String = "postgres",
    password: Secret = Secret(""),
    tableName: String = "vectors",
    maxPoolSize: Int = 10
  ) {
    def jdbcUrl: String = s"jdbc:postgresql://$host:$port/$database"
  }

  /**
   * Create a PgVectorStore from configuration.
   *
   * @param config The store configuration
   * @return The vector store or error
   */
  def apply(config: Config): Result[PgVectorStore] =
    validateTableName(config.tableName).flatMap { _ =>
      Try {
        val hikariConfig = new HikariConfig()
        hikariConfig.setJdbcUrl(config.jdbcUrl)
        hikariConfig.setUsername(config.user)
        hikariConfig.setPassword(config.password.reveal)
        hikariConfig.setMaximumPoolSize(config.maxPoolSize)
        hikariConfig.setMinimumIdle(1)
        hikariConfig.setConnectionTimeout(HikariDefaults.ConnectionTimeout.toMillis)
        hikariConfig.setIdleTimeout(HikariDefaults.IdleTimeout.toMillis)
        hikariConfig.setMaxLifetime(HikariDefaults.MaxLifetime.toMillis)
        hikariConfig
      }.toEither.left
        .map(e => ProcessingError("pgvector-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(ownedStore(_, config.tableName))
    }

  /**
   * Create a PgVectorStore from connection string.
   *
   * @param connectionString PostgreSQL connection string (jdbc:postgresql://...)
   * @param user Database user
   * @param password Database password
   * @param tableName Table name for vectors
   * @return The vector store or error
   */
  def apply(
    connectionString: String,
    user: String = "postgres",
    password: Secret = Secret(""),
    tableName: String = "vectors"
  ): Result[PgVectorStore] =
    validateTableName(tableName).flatMap { _ =>
      JdbcUrlCredentials.register(connectionString)
      Try {
        val hikariConfig = new HikariConfig()
        hikariConfig.setJdbcUrl(connectionString)
        hikariConfig.setUsername(user)
        hikariConfig.setPassword(password.reveal)
        hikariConfig.setMaximumPoolSize(10)
        hikariConfig.setMinimumIdle(1)
        hikariConfig
      }.toEither.left
        .map(e => ProcessingError("pgvector-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(ownedStore(_, tableName))
    }

  /** A store over a pool it creates from `hikariConfig` and owns; the pool is closed if the schema cannot be set up. */
  private def ownedStore(hikariConfig: HikariConfig, tableName: String): Result[PgVectorStore] = {
    hikariConfig.addDataSourceProperty(PgErrors.DetailProperty, "false")
    Try(new HikariDataSource(hikariConfig)).toEither.left
      .map(e => ProcessingError("pgvector-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(dataSource =>
        create(dataSource, tableName, ownsDataSource = true).left.map { e =>
          dataSource.close()
          e
        }
      )
  }

  /**
   * Create a PgVectorStore with default local settings.
   *
   * Connects to localhost:5432/postgres with user postgres.
   *
   * @param tableName Table name for vectors
   * @return The vector store or error
   */
  def local(tableName: String = "vectors"): Result[PgVectorStore] =
    apply(Config(tableName = tableName))

  /**
   * Create a PgVectorStore with an existing `javax.sql.DataSource`.
   *
   * Useful for sharing a connection pool with other PostgreSQL stores
   * (e.g., PgKeywordIndex for hybrid search).
   *
   * Note: The provided dataSource will NOT be closed when the store is closed.
   * The caller is responsible for managing the dataSource lifecycle.
   *
   * @param dataSource Existing `javax.sql.DataSource`, owned by the caller
   * @param tableName Table name for vectors
   * @return The vector store or error
   */
  def apply(dataSource: DataSource, tableName: String): Result[PgVectorStore] =
    create(dataSource, tableName, ownsDataSource = false)
}
