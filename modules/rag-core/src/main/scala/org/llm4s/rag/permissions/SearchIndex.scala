package org.llm4s.rag.permissions

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordSearchResult, MetadataFilter, PgKeywordSearchOptions, ScoredRecord }
import org.llm4s.security.Secret

/**
 * Top-level search index with permission-based filtering.
 *
 * SearchIndex is the main entry point for permission-aware RAG operations.
 * It combines:
 * - Collection hierarchy management
 * - User/group principal mapping
 * - Permission-filtered vector search
 * - Document ingestion with access control
 *
 * Query flow:
 * 1. Resolve accessible collection IDs based on pattern + user authorization
 * 2. Perform vector search within those collections
 * 3. Apply document-level permission filtering (readable_by)
 * 4. Return permission-filtered results
 */
trait SearchIndex {

  /** Access to principal (user/group) management */
  def principals: PrincipalStore

  /** Access to collection management */
  def collections: CollectionStore

  /**
   * Main query method with permission filtering.
   *
   * Performs a two-stage permission filter:
   * 1. Collection-level: Only search collections the user can access
   * 2. Document-level: Only return documents the user can read
   *
   * @param auth User authorization context
   * @param collectionPattern Pattern to filter collections (e.g., confluence/STAR)
   * @param queryVector Embedding vector for semantic search
   * @param topK Maximum number of results to return
   * @param additionalFilter Optional additional metadata filter
   * @return Permission-filtered search results
   */
  def query(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryVector: Array[Float],
    topK: Int = 10,
    additionalFilter: Option[MetadataFilter] = None
  ): Result[Seq[ScoredRecord]]

  /**
   * Keyword (full-text) search with the same two-stage permission filter as [[query]].
   *
   * `RAG.queryWithPermissions` calls it for every fusion strategy except `FusionStrategy.VectorOnly`, and fuses its
   * results with [[query]]'s as `RAG.query` does. An index without keyword search keeps this default, which fails
   * rather than return vector-only results: configure the pipeline with `.vectorOnly` to query such an index.
   *
   * @param auth User authorization context
   * @param collectionPattern Pattern to filter collections
   * @param queryText Text for keyword search
   * @param topK Maximum number of results
   * @param additionalFilter Optional additional metadata filter
   * @return Permission-filtered keyword results, best first
   */
  def keywordQuery(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Int = 10,
    additionalFilter: Option[MetadataFilter] = None
  ): Result[Seq[KeywordSearchResult]] = {
    val _ = (auth, collectionPattern, queryText, topK, additionalFilter)
    Left(
      ConfigurationError(
        s"${getClass.getSimpleName} has no keyword search, so it cannot serve a hybrid or keyword-only permission " +
          "query. Configure the pipeline with .vectorOnly, or implement SearchIndex.keywordQuery."
      )
    )
  }

  /**
   * Ingest a document into a specific collection.
   *
   * The collection must:
   * - Exist (call ensureExists first if needed)
   * - Be a leaf collection (can contain documents)
   *
   * Ingesting a document again replaces it in that collection: the chunks it had there before are deleted, so none
   * stays searchable under its old content or `readableBy`. A copy of the document in another collection is a
   * separate copy and is kept; [[moveDocument]] replaces the document everywhere.
   *
   * @param collectionPath Target collection path
   * @param documentId Unique document identifier
   * @param chunks Pre-chunked content with embeddings
   * @param metadata Document metadata
   * @param readableBy Document-level permission override (empty = inherit from collection); the [[Visibility]]
   *                   overload says it without an empty set
   * @return the ids the chunks are stored under, one per chunk in the order given: the `id` a search result for
   *         each carries
   */
  def ingest(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[String]]

  /**
   * [[ingest]] with the document's visibility said explicitly (#3350): [[Visibility.Public]] for anyone who may query
   * the collection (what an empty `readableBy` means), [[Visibility.Nobody]] for no one but an admin, or a
   * [[Visibility.restricted]] set, which is never empty. A `readableBy` set built from a lookup that found no
   * principal is empty, and so readable by everyone the collection admits; a `Visibility` cannot be.
   */
  def ingest(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Visibility
  ): Result[Seq[String]] =
    ingest(collectionPath, documentId, chunks, metadata, readableBy.principals)

  /** [[moveDocument]] with the document's visibility said explicitly, as the [[Visibility]] form of [[ingest]]. */
  def moveDocument(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String],
    readableBy: Visibility
  ): Result[Seq[String]] =
    moveDocument(collectionPath, documentId, chunks, metadata, readableBy.principals)

  /**
   * Ingest a document into `collectionPath` and delete it from every other collection: a move, for a document whose
   * collection (and so whose readers) changed. [[ingest]] alone keeps the copy in the old collection.
   *
   * `PgSearchIndex` does both in one transaction. This default ingests first and then deletes the document from each
   * other collection, stopping at the first failure; an index that can do it atomically should override it.
   *
   * @return the ids the chunks are stored under, as [[ingest]] returns them
   */
  def moveDocument(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[String]] =
    for {
      ids    <- ingest(collectionPath, documentId, chunks, metadata, readableBy)
      others <- collections.list(CollectionPattern.All).map(_.filterNot(_.path == collectionPath))
      _ <- others.foldLeft[Result[Long]](Right(0L)) { (acc, collection) =>
        acc.flatMap(total => deleteDocument(collection.path, documentId).map(total + _))
      }
    } yield ids

  /**
   * Delete a document from a collection.
   *
   * Removes all chunks associated with the document.
   *
   * @param collectionPath The collection containing the document
   * @param documentId The document identifier
   * @return Number of chunks deleted
   */
  def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long]

  /**
   * Delete a document from every collection that holds it.
   *
   * `RAG.deleteDocument` calls it, so that deleting a document by id removes what [[ingest]] wrote for it in any
   * collection, not only what the plain ingest API wrote. The default deletes it from each collection in turn, leaves
   * and parents alike (a parent made one while it held documents still holds them), and stops at the first failure; an index that can do it in one statement should override it.
   *
   * @param documentId The document identifier
   * @return Number of chunks deleted
   */
  def deleteDocumentFromAllCollections(documentId: String): Result[Long] =
    collections.list(CollectionPattern.All).flatMap { all =>
      all.foldLeft[Result[Long]](Right(0L)) { (acc, collection) =>
        acc.flatMap(total => deleteDocument(collection.path, documentId).map(total + _))
      }
    }

  /**
   * Delete all documents in a collection.
   *
   * Does not delete the collection itself.
   *
   * @param collectionPath The collection to clear
   * @return Number of chunks deleted
   */
  def clearCollection(collectionPath: CollectionPath): Result[Long]

  /**
   * Get statistics for a collection.
   *
   * @param collectionPath The collection path
   * @return Collection statistics
   */
  def stats(collectionPath: CollectionPath): Result[CollectionStats] =
    collections.stats(collectionPath)

  /**
   * Statistics for a collection as `auth` may see them: `CollectionStore.stats(path, auth)` (#3350). [[stats]] counts
   * everything, so it belongs to the trusted side of the API.
   */
  def stats(collectionPath: CollectionPath, auth: UserAuthorization): Result[CollectionStats] =
    collections.stats(collectionPath, auth)

  /**
   * Initialize the permission schema.
   *
   * Creates necessary tables and indexes if they don't exist.
   * Safe to call multiple times (idempotent).
   *
   * @return Success or error
   */
  def initializeSchema(): Result[Unit]

  /**
   * Drop the permission schema: a complete reset of the index.
   *
   * WARNING: This is destructive. It deletes every document ingested into a collection, with all permission data,
   * so that none of it survives without its permissions; `initializeSchema()` then starts an empty index.
   * `PgSearchIndex` refuses, changing nothing, while another vectors table in the database still holds documents in
   * the collections it would drop.
   *
   * @return Success or error
   */
  def dropSchema(): Result[Unit]

  /**
   * Close the search index and release resources.
   */
  def close(): Unit

  /**
   * Get the PostgreSQL configuration if this is a PostgreSQL-backed index.
   *
   * This is used by RAGConfig to automatically configure the underlying
   * vector store when a SearchIndex is provided.
   *
   * @return Some(config) if PostgreSQL-backed, None otherwise
   */
  def pgConfig: Option[SearchIndex.PgConfig] = None
}

/**
 * Factory for creating SearchIndex instances.
 */
object SearchIndex {

  /**
   * Configuration for creating a PostgreSQL-backed SearchIndex.
   *
   * @param host Database host
   * @param port Database port
   * @param database Database name
   * @param user Database user
   * @param password Database password
   * @param vectorTableName Name of the vectors table
   * @param keywordTableName Name of the keyword index table
   * @param maxPoolSize Maximum connection pool size
   * @param keywordSearch How `PgSearchIndex.keywordQuery` matches and ranks
   */
  final case class PgConfig(
    host: String = "localhost",
    port: Int = 5432,
    database: String = "postgres",
    user: String = "postgres",
    password: Secret = Secret(""),
    vectorTableName: String = "vectors",
    keywordTableName: String = "documents",
    maxPoolSize: Int = 10,
    keywordSearch: PgKeywordSearchOptions = PgKeywordSearchOptions.default
  ) {
    def jdbcUrl: String = s"jdbc:postgresql://$host:$port/$database"
  }
}
