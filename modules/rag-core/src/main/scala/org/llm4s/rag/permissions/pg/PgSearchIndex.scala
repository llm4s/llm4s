package org.llm4s.rag.permissions.pg

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.rag.permissions._
import org.llm4s.types.Result
import org.llm4s.util.{ SqlIdentifier, Redaction }
import org.llm4s.vectorstore.{
  HikariDefaults,
  KeywordSearchResult,
  MetadataFilter,
  PgDataSources,
  PgHnswIndex,
  PgHnswSearch,
  PgIdentifiers,
  PgKeywordRanking,
  PgKeywordSearchOptions,
  ScoredRecord,
  VectorRecord
}
import org.llm4s.util.RateLimitedLogger
import org.llm4s.security.Secret
import org.llm4s.vectorstore.JdbcUrlCredentials
import org.llm4s.vectorstore.{ PgErrors, PgMetadataFilterSql, PgMetadataJson }

import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{ Array => SqlArray, Connection, PreparedStatement, ResultSet }
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * PostgreSQL implementation of SearchIndex with permission-based filtering.
 *
 * Uses a JDBC connection pool - one it creates with HikariCP, or a caller-owned `javax.sql.DataSource` (see
 * [[PgSearchIndex.fromDataSource]]) - and pgvector for efficient vector similarity search.
 *
 * The implementation:
 * 1. Extends the vectors table with collection_id and readable_by columns
 * 2. Uses GIN indexes for efficient array containment queries
 * 3. Applies two-level permission filtering (collection + document)
 * 4. Gracefully handles corrupt embeddings without failing queries
 *
 * Corrupt Embedding Handling:
 * - Records with unparseable embeddings are skipped during query operations
 * - Corrupt records are logged with id and embedding_dim for debugging
 * - Queries continue successfully and return topK valid results
 * - No silent data corruption - failures are observable via logs
 *
 * @param dataSource JDBC connection pool
 * @param vectorTableName Name of the vectors table
 * @param _pgConfig the configuration the index's pool was built from, if it built one
 * @param ownsDataSource whether [[close]] closes `dataSource`
 * @param keywordSearch how [[keywordQuery]] matches and ranks
 */
final class PgSearchIndex private (
  private val dataSource: DataSource,
  private val vectorTableName: String,
  private val _pgConfig: Option[SearchIndex.PgConfig],
  private val ownsDataSource: Boolean,
  private val keywordSearch: PgKeywordSearchOptions,
  private val keywordEngine: PgKeywordEngine = PgKeywordEngine.FullText
) extends SearchIndex {

  private val logger            = LoggerFactory.getLogger(getClass)
  private val rateLimitedLogger = RateLimitedLogger(logger, throttle = 60.seconds, throttleCount = 100)
  private val keywordBackend: PgKeywordBackend = keywordEngine match {
    case PgKeywordEngine.FullText   => new FullTextBackend(keywordSearch, logger)
    case bm25: PgKeywordEngine.Bm25 =>
      // a query with nothing to rank by, such as only `-word`, is answered as the full-text backend answers it
      new Bm25Backend(bm25.k1, bm25.b, new FullTextBackend(PgKeywordSearchOptions.default, logger))
  }

  /**
   * This index with `engine` answering its keyword queries. The new index shares this one's connections, so use it in
   * place of this one and close only one of them. Call `initializeSchema()` on it: that creates what the engine
   * needs, and fails if the database cannot provide it. No other engine is used in its place.
   *
   * @return an error when `k1` or `b` is out of range
   */
  def withKeywordEngine(engine: PgKeywordEngine): Result[PgSearchIndex] = {
    val valid = engine match {
      case bm25: PgKeywordEngine.Bm25 => bm25.k1 >= 0.1 && bm25.k1 <= 10 && bm25.b >= 0 && bm25.b <= 1
      case PgKeywordEngine.FullText   => true
    }
    if (valid)
      Right(new PgSearchIndex(dataSource, vectorTableName, _pgConfig, ownsDataSource, keywordSearch, engine))
    else Left(ProcessingError("pg-search-index-bm25", s"k1 must be 0.1 to 10 and b 0 to 1, got $engine"))
  }

  /** Expose PostgreSQL configuration for automatic RAG integration */
  override def pgConfig: Option[SearchIndex.PgConfig] = _pgConfig

  private val _principals  = new PgPrincipalStore(() => dataSource.getConnection)
  private val _collections = new PgCollectionStore(() => dataSource.getConnection, vectorTableName)

  override def principals: PrincipalStore   = _principals
  override def collections: CollectionStore = _collections

  /**
   * Query for the most similar vectors matching the user's permissions.
   *
   * An approximate index can give up before it reaches `topK` rows the user may read. A search that finds fewer is
   * repeated without the index, so it returns `topK` whenever there are that many (#4381).
   *
   * Note: if the database contains corrupt embeddings, those rows are silently skipped.
   * Because filtering happens after the SQL `LIMIT topK`, fewer than `topK` results may
   * be returned when corrupt rows are present.
   */
  override def query(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryVector: Array[Float],
    topK: Int,
    additionalFilter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] =
    Try {
      inSnapshot { conn =>
        // Not only leaves: a collection made a non-leaf while it held documents (before #2991, creating a child did
        // that) still has them, and they stay searchable.
        val collectionIds = _collections.accessibleOn(conn, auth, collectionPattern).map(_.id)
        if (collectionIds.isEmpty) Right(Seq.empty[ScoredRecord])
        else searchWithPermissions(conn, auth, collectionIds, queryVector, topK, additionalFilter)
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pg-search-index-query", Redaction.scrubKnown(e.getMessage)))
      .flatMap(identity)

  /** Runs `f` with [[permissionFilter]], once `filter` is known to run on this server; if it cannot, it is refused. */
  private def withPermissionFilter[A](
    conn: Connection,
    auth: UserAuthorization,
    collectionIds: Seq[Int],
    filter: Option[MetadataFilter]
  )(f: (String, (Connection, PreparedStatement, Int) => Int) => A): Result[A] =
    PgMetadataFilterSql.forServer(conn, filter).map { sql =>
      val (whereClause, bind) = permissionFilter(auth, collectionIds, filter.map(_ => sql))
      f(whereClause, bind)
    }

  /**
   * The permission filter both searches share: the accessible collections, `readable_by` unless `auth` is admin, and
   * `additionalFilter`, given as SQL and its parameters. Returns the `WHERE` condition and a binder that sets its
   * parameters from a given index, returning the next free one.
   */
  private def permissionFilter(
    auth: UserAuthorization,
    collectionIds: Seq[Int],
    additionalFilter: Option[(String, Seq[String])]
  ): (String, (Connection, PreparedStatement, Int) => Int) = {
    val collectionPlaceholders = collectionIds.map(_ => "?").mkString(",")

    val (additionalWhereClause, additionalParams) = additionalFilter.getOrElse(("", Seq.empty[String]))

    val whereClause = if (auth.isAdmin) {
      s"collection_id IN ($collectionPlaceholders)" +
        (if (additionalWhereClause.nonEmpty) s" AND $additionalWhereClause" else "")
    } else {
      s"collection_id IN ($collectionPlaceholders) AND (readable_by = '{}' OR readable_by && ?)" +
        (if (additionalWhereClause.nonEmpty) s" AND $additionalWhereClause" else "")
    }

    val bind = (conn: Connection, stmt: PreparedStatement, from: Int) => {
      var paramIdx = from

      collectionIds.foreach { id =>
        stmt.setInt(paramIdx, id)
        paramIdx += 1
      }

      // Permission filter (unless admin)
      if (!auth.isAdmin) {
        stmt.setArray(paramIdx, createIntArray(conn, auth.asSeq))
        paramIdx += 1
      }

      additionalParams.foreach { param =>
        stmt.setString(paramIdx, param)
        paramIdx += 1
      }

      paramIdx
    }

    (whereClause, bind)
  }

  private def searchWithPermissions(
    conn: Connection,
    auth: UserAuthorization,
    collectionIds: Seq[Int],
    queryVector: Array[Float],
    topK: Int,
    additionalFilter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] =
    withPermissionFilter(conn, auth, collectionIds, additionalFilter) { (whereClause, bind) =>
      val vectorStr = embeddingToString(queryVector)

      // only rows of the query's dimension compare; the distance becomes (1 + cos) / 2, as in PgVectorStore (#3006)
      val dim = queryVector.length
      def sql(ordered: String) = s"""
        SELECT id, embedding, embedding_dim, content, metadata,
               (embedding::vector($dim)) <=> ?::vector($dim) AS distance
        FROM $vectorTableName
        WHERE embedding_dim = $dim AND ($whereClause)
        ORDER BY (embedding::$ordered) <=> ?::$ordered
        LIMIT ?
      """

      // the same scan budget as PgVectorStore: a permission filter that admits few rows still gets topK (#3005)
      PgHnswSearch.prepare(conn, topK)

      def run(ordered: String): Seq[ScoredRecord] =
        Using.resource(conn.prepareStatement(sql(ordered))) { stmt =>
          // Query vector for similarity calculation
          stmt.setString(1, vectorStr)
          val next = bind(conn, stmt, 2)
          // Query vector for ordering, then the limit
          stmt.setString(next, vectorStr)
          stmt.setInt(next + 1, topK)

          Using.resource(stmt.executeQuery()) { rs =>
            val buffer = ArrayBuffer[ScoredRecord]()
            while (rs.next())
              rowToRecord(rs).foreach { record =>
                buffer += ScoredRecord(
                  record,
                  org.llm4s.vectorstore.VectorScores.fromCosineDistance(rs.getDouble("distance"))
                )
              }
            // a relaxed-order iterative scan may return rows slightly out of order (PgHnswSearch)
            buffer.toSeq.sortBy(r => (-r.score, r.record.id))
          }
        }

      val found = run(PgHnswIndex.searchType(conn, vectorTableName, dim))
      if (found.size < topK && PgHnswSearch.mayStopShort(conn, vectorTableName))
        // at full precision, also where the index is on `halfvec`
        PgHnswSearch.exact(conn)(run(s"vector($dim)"))
      else found
    }

  /**
   * Full-text search over the vectors table's `content`, with the permission filter of [[query]].
   *
   * It matches and ranks as `PgKeywordIndex` does, under the `english` text search configuration: a chunk must hold
   * every word, `"..."` is a phrase, `-` excludes, and the index's `PgKeywordSearchOptions` can ask for any or some of
   * the words instead (#4291). `initializeSchema` creates the GIN index this search uses, and `ANALYZE` (autovacuum
   * runs it) the statistics on it that say which words are rare. PostgreSQL shows those to the owner of the table only:
   * for any other role, each search counts words in the first rows instead.
   *
   * [[withKeywordEngine]] can have BM25 answer these queries instead, matching as `KeywordMatch.AnyTerm` does.
   */
  override def keywordQuery(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Int,
    additionalFilter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    Try {
      inSnapshot { conn =>
        val collectionIds = _collections.accessibleOn(conn, auth, collectionPattern).map(_.id)
        if (collectionIds.isEmpty || queryText.trim.isEmpty) Right(Seq.empty[KeywordSearchResult])
        else
          withPermissionFilter(conn, auth, collectionIds, additionalFilter) { (whereClause, bind) =>
            keywordBackend.search(conn, vectorTableName, whereClause, bind, queryText, topK)
          }
      }
    }.toEither.left
      .map[LLMError](e => ProcessingError("pg-search-index-keyword-query", Redaction.scrubKnown(e.getMessage)))
      .flatMap(identity)

  /**
   * Replaces the document's chunks in `collectionPath` in one transaction: the chunks it had there before are deleted,
   * so none of them stays searchable under its old content or permissions (#2988). A copy in another collection is
   * kept; [[moveDocument]] removes those too.
   */
  override def ingest(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId]
  ): Result[Seq[String]] =
    write(collectionPath, documentId, chunks, metadata, readableBy, everywhere = false)

  /** [[ingest]], deleting the document from every other collection in the same transaction. */
  override def moveDocument(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId]
  ): Result[Seq[String]] =
    write(collectionPath, documentId, chunks, metadata, readableBy, everywhere = true)

  private def write(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    everywhere: Boolean
  ): Result[Seq[String]] =
    for {
      // Verify collection exists and is a leaf
      collectionOpt <- _collections.get(collectionPath)
      collection <- collectionOpt.toRight(
        ProcessingError("pg-search-index-ingest", s"Collection not found: ${collectionPath.value}")
      )
      _ <-
        if (!collection.isLeaf) {
          Left(
            ProcessingError(
              "pg-search-index-ingest",
              s"Cannot ingest into non-leaf collection: ${collectionPath.value}"
            )
          )
        } else {
          Right(())
        }

      // Insert chunks
      count <- replaceChunks(collection.id, documentId, chunks, metadata, readableBy, everywhere)
    } yield count

  /**
   * Deletes the document's chunks (in `collectionId`, or in every collection if `everywhere`) and inserts `chunks`, in
   * one transaction. Two writes of one document run one after the other, under a transaction-scoped advisory lock on
   * its id: otherwise the later one's delete could miss rows the earlier one inserted, and keep them.
   */
  private def replaceChunks(
    collectionId: Int,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    everywhere: Boolean
  ): Result[Seq[String]] = Try {
    withConnection { conn =>
      Using.resource(new AutoCloseable {
        private val original = conn.getAutoCommit
        conn.setAutoCommit(false)
        override def close(): Unit = conn.setAutoCommit(original)
      }) { _ =>
        val attempt =
          Try {
            // Re-checked under a share lock: PgCollectionStore.create locks the row to make a leaf a parent, so a
            // child created meanwhile either waits for this ingest or has already made the collection a non-leaf.
            if (!isLeafLocked(conn, collectionId))
              throw new IllegalStateException(s"Cannot ingest into non-leaf collection (id $collectionId)")

            lockDocument(conn, documentId)
            deleteChunks(conn, collectionId, documentId, everywhere)

            val sql = s"""
              INSERT INTO $vectorTableName
              (id, embedding, embedding_dim, content, metadata, collection_id, readable_by)
              VALUES (?, ?::vector, ?, ?, ?::jsonb, ?, ?)
              ON CONFLICT (id) DO UPDATE SET
                embedding = EXCLUDED.embedding,
                embedding_dim = EXCLUDED.embedding_dim,
                content = EXCLUDED.content,
                metadata = EXCLUDED.metadata,
                collection_id = EXCLUDED.collection_id,
                readable_by = EXCLUDED.readable_by
            """

            val readableByArray = createIntArray(conn, readableBy.map(_.value).toSeq)

            Using.resource(conn.prepareStatement(sql)) { stmt =>
              chunks.foreach { chunk =>
                // Include collectionId in chunk ID to prevent cross-collection overwrites
                // when the same documentId is ingested into multiple collections
                val chunkId = PgSearchIndex.chunkId(collectionId, documentId, chunk.chunkIndex)
                val chunkMetadata =
                  metadata ++ chunk.metadata + ("docId" -> documentId) + ("chunkIndex" -> chunk.chunkIndex.toString)

                stmt.setString(1, chunkId)
                stmt.setString(2, embeddingToString(chunk.embedding))
                stmt.setInt(3, chunk.dimensions)
                stmt.setString(4, chunk.content)
                stmt.setString(5, PgMetadataJson.write(chunkMetadata))
                stmt.setInt(6, collectionId)
                stmt.setArray(7, readableByArray)
                stmt.addBatch()
              }
              stmt.executeBatch()
            }

            chunks.map(chunk => PgSearchIndex.chunkId(collectionId, documentId, chunk.chunkIndex))
          }.flatMap(v => Try(conn.commit()).map(_ => v))

        attempt.recoverWith { case e: Exception =>
          Try(conn.rollback()).flatMap(_ => scala.util.Failure(e))
        }.get
      }
    }
  }.toEither.left.map(e => ProcessingError("pg-search-index-insert", PgErrors.message(e)))

  private def lockDocument(conn: Connection, documentId: String): Unit =
    Using.resource(conn.prepareStatement("SELECT pg_advisory_xact_lock(?, hashtext(?))")) { stmt =>
      stmt.setInt(1, PgSearchIndex.DocumentLockClass)
      stmt.setString(2, documentId)
      Using.resource(stmt.executeQuery())(_ => ())
    }

  private def deleteChunks(conn: Connection, collectionId: Int, documentId: String, everywhere: Boolean): Unit = {
    val scope = if (everywhere) "collection_id IS NOT NULL" else "collection_id = ?"
    Using.resource(
      conn.prepareStatement(s"DELETE FROM $vectorTableName WHERE $scope AND ${PgSearchIndex.DocIdMatch}")
    ) { stmt =>
      if (everywhere) stmt.setString(1, documentId)
      else {
        stmt.setInt(1, collectionId)
        stmt.setString(2, documentId)
      }
      stmt.executeUpdate()
      ()
    }
  }

  private def isLeafLocked(conn: Connection, collectionId: Int): Boolean =
    Using.resource(conn.prepareStatement("SELECT is_leaf FROM llm4s_collections WHERE id = ? FOR SHARE")) { stmt =>
      stmt.setInt(1, collectionId)
      Using.resource(stmt.executeQuery())(rs => rs.next() && rs.getBoolean("is_leaf"))
    }

  override def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long] =
    for {
      collectionOpt <- _collections.get(collectionPath)
      collection <- collectionOpt.toRight(
        ProcessingError("pg-search-index-delete", s"Collection not found: ${collectionPath.value}")
      )
      count <- doDeleteDocument(collection.id, documentId)
    } yield count

  private def doDeleteDocument(collectionId: Int, documentId: String): Result[Long] = Try {
    withConnection { conn =>
      Using.resource(conn.prepareStatement(s"""
        DELETE FROM $vectorTableName
        WHERE collection_id = ? AND ${PgSearchIndex.DocIdMatch}
      """)) { stmt =>
        stmt.setInt(1, collectionId)
        stmt.setString(2, documentId)
        stmt.executeUpdate().toLong
      }
    }
  }.toEither.left.map(e => ProcessingError("pg-search-index-delete-doc", Redaction.scrubKnown(e.getMessage)))

  /** One statement over every collection: each chunk [[ingest]] writes carries its document id as `docId`. */
  override def deleteDocumentFromAllCollections(documentId: String): Result[Long] = Try {
    withConnection { conn =>
      Using.resource(conn.prepareStatement(s"""
        DELETE FROM $vectorTableName
        WHERE collection_id IS NOT NULL AND ${PgSearchIndex.DocIdMatch}
      """)) { stmt =>
        stmt.setString(1, documentId)
        stmt.executeUpdate().toLong
      }
    }
  }.toEither.left.map(e => ProcessingError("pg-search-index-delete-doc", Redaction.scrubKnown(e.getMessage)))

  override def clearCollection(collectionPath: CollectionPath): Result[Long] =
    for {
      collectionOpt <- _collections.get(collectionPath)
      collection <- collectionOpt.toRight(
        ProcessingError("pg-search-index-clear", s"Collection not found: ${collectionPath.value}")
      )
      count <- doClearCollection(collection.id)
    } yield count

  private def doClearCollection(collectionId: Int): Result[Long] = Try {
    withConnection { conn =>
      Using.resource(conn.prepareStatement(s"""
        DELETE FROM $vectorTableName WHERE collection_id = ?
      """)) { stmt =>
        stmt.setInt(1, collectionId)
        stmt.executeUpdate().toLong
      }
    }
  }.toEither.left.map(e => ProcessingError("pg-search-index-clear", Redaction.scrubKnown(e.getMessage)))

  // a connection that cannot be had is a Left, not an exception out of a Result API (#3015)
  /**
   * Creates an HNSW index for faster permission searches: one per embedding dimension the table holds, each a partial
   * index on `(embedding::vector(n))` for the rows of dimension `n`, the expression [[query]] orders by. The same
   * indexes `PgVectorStore.createHnswIndex` builds on a table the two share (#3351). Call it after bulk loading; a
   * dimension added later needs another call. An index is rebuilt under a new name before the old one is dropped, so a
   * failed build leaves the old one in place. For 2,001 to 4,000 dimensions the index is on `(embedding::halfvec(n))`,
   * which needs pgvector 0.7 or later (#4283).
   *
   * @param m maximum connections per layer (pgvector's default 16)
   * @param efConstruction size of the candidate list while building (pgvector's default 64)
   * @param concurrently build without blocking writes to the table (`CREATE INDEX CONCURRENTLY`): slower, and for a
   *                     table in use
   */
  def createHnswIndex(m: Int = 16, efConstruction: Int = 64, concurrently: Boolean = false): Result[Unit] =
    hnsw("create HNSW index") { conn =>
      val options = PgHnswIndex.Build(m, efConstruction, concurrently)
      PgHnswIndex.buildAll(conn, vectorTableName, options, "pg-search-index")
    }

  /** The method as 1.1.0 had it, for Java callers and for code compiled against that version. */
  def createHnswIndex(m: Int, efConstruction: Int): Result[Unit] =
    createHnswIndex(m, efConstruction, concurrently = false)

  /**
   * Creates the HNSW index for the rows of dimension `dimensions` (see the other overload), whether or not the table
   * holds any yet: 1 to 4,000 dimensions, pgvector's limit.
   */
  def createHnswIndex(dimensions: Int, m: Int, efConstruction: Int): Result[Unit] =
    createHnswIndex(dimensions, m, efConstruction, concurrently = false)

  /** Creates the HNSW index for the rows of dimension `dimensions`, blocking no writes if `concurrently`. */
  def createHnswIndex(dimensions: Int, m: Int, efConstruction: Int, concurrently: Boolean): Result[Unit] =
    PgHnswIndex.checkDimensions(dimensions, "pg-search-index").flatMap { _ =>
      hnsw("create HNSW index") { conn =>
        val options = PgHnswIndex.Build(m, efConstruction, concurrently)
        PgHnswIndex.build(conn, vectorTableName, dimensions, options, "pg-search-index")
      }
    }

  /**
   * Whether the table has an HNSW index for the rows of dimension `dimensions` that searches can use, so that an
   * application can create it only when it is missing: `createHnswIndex` builds it again each time.
   */
  def hasHnswIndex(dimensions: Int): Result[Boolean] =
    hnsw("look up HNSW index")(conn => Right(PgHnswIndex.exists(conn, vectorTableName, dimensions)))

  private def hnsw[A](action: String)(f: Connection => Result[A]): Result[A] =
    Try(withConnection(f)).toEither.left
      .map(e => ProcessingError("pg-search-index", s"Failed to $action: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def initializeSchema(): Result[Unit] =
    Try {
      withConnection { conn =>
        for {
          _ <- PgSchemaManager.initializeSchema(conn)
          _ <- PgSchemaManager.extendVectorsTable(conn, vectorTableName)
          _ <- keywordBackend.initialize(conn, vectorTableName)
        } yield ()
      }
    }.toEither.left
      .map(e => ProcessingError("pg-schema-init", Redaction.scrubKnown(e.getMessage)))
      .flatMap(identity)

  override def dropSchema(): Result[Unit] =
    Try(withConnection(conn => PgSchemaManager.dropSchema(conn, vectorTableName))).toEither.left
      .map(e => ProcessingError("pg-schema-drop", Redaction.scrubKnown(e.getMessage)))
      .flatMap(identity)

  private val closed = new AtomicBoolean(false)

  /** Closes the connection pool only if this index created it; a caller-owned `DataSource` is left open. */
  override def close(): Unit =
    if (ownsDataSource && closed.compareAndSet(false, true)) PgDataSources.closeOwned(dataSource)

  // Helper methods

  private def rowToRecord(rs: ResultSet): Option[VectorRecord] = {
    val id           = rs.getString("id")
    val embeddingStr = rs.getString("embedding")
    val embeddingDim = rs.getInt("embedding_dim")

    parseEmbedding(embeddingStr) match {
      case Some(embedding) =>
        val metadata = PgMetadataJson.read(rs.getString("metadata"))

        Some(
          VectorRecord(
            id = id,
            embedding = embedding,
            content = Option(rs.getString("content")),
            metadata = metadata
          )
        )

      case None =>
        rateLimitedLogger.warn(PgSearchIndex.corruptRecordWarning(id, embeddingDim))
        None
    }
  }

  private def embeddingToString(embedding: Array[Float]): String =
    "[" + embedding.map(f => f.toString).mkString(",") + "]"

  /**
   * Parse embedding string to float array.
   * Returns None if parsing fails (logged by caller with context).
   * Package-private for unit testing.
   */
  private[pg] def parseEmbedding(str: String): Option[Array[Float]] =
    org.llm4s.vectorstore.EmbeddingParser.parse(str)

  private def createIntArray(conn: Connection, values: Seq[Int]): SqlArray =
    conn.createArrayOf("integer", values.map(Int.box).toArray)

  private def withConnection[A](f: Connection => A): A =
    Using.resource(dataSource.getConnection)(f)

  /**
   * Runs `f` in one `REPEATABLE READ` transaction, so every statement in it sees the same committed data: a search
   * cannot read rows committed after its permission check (#4434). A connection already in a transaction is left to
   * its owner, who chooses the isolation level.
   */
  private def inSnapshot[A](f: Connection => A): A =
    withConnection { conn =>
      if (!conn.getAutoCommit) f(conn)
      else {
        conn.setAutoCommit(false)
        Using.resource(new AutoCloseable {
          override def close(): Unit = conn.setAutoCommit(true)
        }) { _ =>
          Try {
            // for this transaction only, so the pooled connection keeps its own level
            Using.resource(conn.createStatement())(_.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"))
            val result = f(conn)
            conn.commit()
            result
          }.recoverWith { case e: Exception => Try(conn.rollback()).flatMap(_ => scala.util.Failure(e)) }.get
        }
      }
    }
}

object PgSearchIndex {

  /** The first key of the advisory lock a write of one document takes: `pg_advisory_xact_lock(class, hashtext(id))`. */
  private[pg] val DocumentLockClass: Int = 0x6c347264 // "l4rd"

  /**
   * Selects a document's chunks by the `docId` each carries, binding the id as one parameter. A containment test, not
   * `metadata->>'docId' = ?`, so the GIN index on `metadata` serves it: a re-ingest's delete would otherwise scan the
   * whole collection, and a bulk load would grow quadratically.
   */
  private[pg] val DocIdMatch = "metadata @> jsonb_build_object('docId', ?::text)"

  /** The text search configuration of [[PgSearchIndex.keywordQuery]]. */
  private[pg] val TextSearchConfig = "english"

  /**
   * The expression [[PgSearchIndex.keywordQuery]] matches on. `PgSchemaManager.extendVectorsTable` indexes exactly
   * this expression, so the two must stay identical for the index to be used.
   */
  private[pg] val ContentTsVector = s"to_tsvector('$TextSearchConfig', coalesce(content, ''))"

  /** What [[PgSearchIndex.keywordQuery]] searches; the statistics are those of the index on [[ContentTsVector]]. */
  private[pg] def target(vectorTableName: String): PgKeywordRanking.Target =
    PgKeywordRanking.Target(
      vectorTableName,
      ContentTsVector,
      (PgIdentifiers.index(vectorTableName, "_content_fts"), None),
      TextSearchConfig
    )

  /**
   * The id a chunk is stored under. It includes the collection id, so the same document id ingested into two
   * collections does not overwrite the other's chunks.
   */
  /**
   * The warning for a row whose embedding cannot be read. A record id holds the document id, which can be a URL with
   * a secret, so the row is named by a digest of the id. To find it:
   * `SELECT id FROM <table> WHERE left(encode(sha256(convert_to(id, 'UTF8')), 'hex'), 12) = '<digest>'`
   */
  private[pg] def corruptRecordWarning(id: String, embeddingDim: Int): String = {
    val digest = MessageDigest
      .getInstance("SHA-256")
      .digest(id.getBytes(StandardCharsets.UTF_8))
      .take(6)
      .map(b => f"${b & 0xff}%02x")
      .mkString
    s"Skipping corrupt vector record: id_sha256=$digest, embedding_dim=$embeddingDim"
  }

  private[pg] def chunkId(collectionId: Int, documentId: String, chunkIndex: Int): String =
    s"coll-$collectionId-$documentId-chunk-$chunkIndex"

  /**
   * Create a new PgSearchIndex with the given configuration.
   *
   * @param config PostgreSQL configuration
   * @return The search index, or error
   */
  def apply(config: SearchIndex.PgConfig): Result[PgSearchIndex] =
    for {
      _             <- SqlIdentifier.validate(config.vectorTableName, "pg-search-index-create")
      keywordSearch <- config.keywordSearch.validated("pg-search-index-create")
      index <- Try {
        val hikariConfig = new HikariConfig()
        hikariConfig.setJdbcUrl(config.jdbcUrl)
        hikariConfig.setUsername(config.user)
        hikariConfig.setPassword(config.password.reveal)
        hikariConfig.setMaximumPoolSize(config.maxPoolSize)
        hikariConfig.setMinimumIdle(1)
        hikariConfig.setConnectionTimeout(HikariDefaults.ConnectionTimeout.toMillis)
        hikariConfig.setIdleTimeout(HikariDefaults.IdleTimeout.toMillis)
        hikariConfig.setMaxLifetime(HikariDefaults.MaxLifetime.toMillis)
        hikariConfig.addDataSourceProperty(PgErrors.DetailProperty, "false")

        val dataSource = new HikariDataSource(hikariConfig)
        new PgSearchIndex(dataSource, config.vectorTableName, Some(config), ownsDataSource = true, keywordSearch)
      }.toEither.left.map(e => ProcessingError("pg-search-index-create", Redaction.scrubKnown(e.getMessage)))
    } yield index

  /**
   * A search index over `dataSource`, a pool the caller already has - a doobie `HikariTransactor`'s `kernel`, a Play
   * or Slick pool, or pgjdbc's `PGSimpleDataSource`. [[PgSearchIndex.close]] leaves `dataSource` open for its owner.
   * Call `initializeSchema()` before first use, as with [[PgSearchIndex.apply]]. Store calls are blocking JDBC; run
   * them on a blocking pool from effectful code.
   *
   * The index has no connection settings to share, so its `pgConfig` is `None`: `RAGConfig.withSearchIndex` does not
   * point the RAG pipeline's own vector store at the same database.
   *
   * @param dataSource a `javax.sql.DataSource` the caller owns and closes
   * @param vectorTableName Name of the vectors table
   * @param keywordSearch How `keywordQuery` matches and ranks
   * @return The search index, or error
   */
  def fromDataSource(
    dataSource: DataSource,
    vectorTableName: String = "vectors",
    keywordSearch: PgKeywordSearchOptions = PgKeywordSearchOptions.default
  ): Result[PgSearchIndex] =
    if (dataSource == null) Left(ProcessingError("pg-search-index-create", "dataSource must not be null"))
    else
      for {
        _       <- SqlIdentifier.validate(vectorTableName, "pg-search-index-create")
        options <- keywordSearch.validated("pg-search-index-create")
      } yield new PgSearchIndex(dataSource, vectorTableName, None, ownsDataSource = false, options)

  /**
   * Create a PgSearchIndex from a JDBC URL.
   *
   * @param jdbcUrl JDBC URL (e.g., "jdbc:postgresql://localhost:5432/mydb")
   * @param user Database user
   * @param password Database password
   * @param vectorTableName Name of the vectors table
   * @return The search index, or error
   */
  def fromJdbcUrl(
    jdbcUrl: String,
    user: String,
    password: Secret,
    vectorTableName: String = "vectors"
  ): Result[PgSearchIndex] = {
    JdbcUrlCredentials.register(jdbcUrl)
    // Parse JDBC URL to extract host, port, database
    val pattern = """jdbc:postgresql://([^:/]+):?(\d+)?/(.+)""".r
    jdbcUrl match {
      case pattern(host, portStr, database) =>
        // a port that is no port is a Left, not a NumberFormatException (#3015)
        Option(portStr).fold[Option[Int]](Some(5432))(_.toIntOption.filter(p => p > 0 && p <= 65535)) match {
          case None =>
            Left(
              ProcessingError(
                "pg-search-index",
                s"Invalid port in JDBC URL: jdbc:${Redaction.url(jdbcUrl.stripPrefix("jdbc:"))}"
              )
            )
          case Some(port) =>
            apply(
              SearchIndex.PgConfig(
                host = host,
                port = port,
                database = database,
                user = user,
                password = password,
                vectorTableName = vectorTableName
              )
            )
        }
      case _ =>
        // the URL may carry `?password=`: it is not echoed whole (#3015)
        Left(
          ProcessingError("pg-search-index", s"Invalid JDBC URL: jdbc:${Redaction.url(jdbcUrl.stripPrefix("jdbc:"))}")
        )
    }
  }
}
