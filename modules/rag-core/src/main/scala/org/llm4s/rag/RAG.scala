package org.llm4s.rag

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.chunking.{ ChunkMetadata, ChunkerFactory, DocumentChunk, DocumentChunker }
import org.llm4s.error.Safety
import org.llm4s.error.{ ConfigurationError, ContextError, LLMError, ProcessingError, ValidationError }
import org.llm4s.security.Secret
import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge }
import org.llm4s.knowledgegraph.extraction.{ DocumentSource, MultiDocumentGraphBuilder, SourceTrackedGraph }
import org.llm4s.knowledgegraph.graphrag.{ GraphCommunityHierarchy, GraphRAG, GraphRAGAnswer, GraphRAGMode }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.*
import org.llm4s.error.EmbeddingError
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, EmbeddingProviderDescriptor, ProviderRegistry }
import org.llm4s.model.ModelRegistryService
import org.llm4s.extract.DocumentExtractor
import org.llm4s.rag.loader.*
import org.llm4s.rag.permissions.*
import org.llm4s.rag.transform.QueryTransformer
import org.llm4s.reranker.{ RerankProviderConfig, RerankRequest, Reranker, RerankerFactory }
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
import org.llm4s.vectorstore.*

import org.slf4j.LoggerFactory

import java.io.{ Closeable, File }
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ ExecutionContext, Future }

/**
 * High-level RAG (Retrieval-Augmented Generation) pipeline.
 *
 * Provides a unified interface for:
 * - Document ingestion (from files, directories, or raw text)
 * - Semantic search with hybrid fusion
 * - Answer generation with retrieved context
 *
 * @example
 * {{{
 * import org.llm4s.chunking.ChunkerFactory
 * import org.llm4s.config.Llm4sConfig
 * import org.llm4s.model.ModelRegistryService
 * import org.llm4s.rag.RAG
 * import org.llm4s.rag.RAG.RAGConfigOps // `build` is an extension of RAGConfig; without this import it is not found
 *
 * // `build` also needs a ModelRegistryService and a ProviderRegistry in scope. The registry
 * // below comes from `Llm4sConfig.modelRegistryService()`; ProviderRegistry.default is a given already.
 * given ModelRegistryService = Llm4sConfig.modelRegistryService().toOption.get
 *
 * // Create pipeline
 * val rag = RAG.builder()
 *   .withEmbeddings("openai")
 *   .withChunking(ChunkerFactory.Strategy.Sentence, 800, 150)
 *   .build
 *   .toOption.get
 *
 * // Ingest documents
 * rag.ingest("./docs")
 *
 * // Search
 * val results = rag.query("What is X?")
 *
 * // With answer generation (requires LLM client)
 * val ragWithLLM = RAG.builder()
 *   .withEmbeddings("openai")
 *   .withLLM(llmClient)
 *   .build
 *   .toOption.get
 *
 * val answer = ragWithLLM.queryWithAnswer("What is X?")
 * }}}
 */
final class RAG private (
  val config: RAGConfig,
  private val embeddingClient: EmbeddingClient,
  private val embeddingModelConfig: EmbeddingModelConfig,
  private val chunker: DocumentChunker,
  private[rag] val hybridSearcher: HybridSearcher,
  private val reranker: Option[Reranker],
  private val llmClient: Option[LLMClient],
  private val tracer: Option[Tracing],
  private val registry: DocumentRegistry,
  // builds a GraphRAG engine over the configured graph store; a fresh one reads the graph again (#2980)
  private val newGraphRAG: Option[() => GraphRAG],
  // closes the stores this pipeline built, never one the caller supplied (#3023)
  private val closeOwnedStores: () => Unit
) extends Closeable {

  // The GraphRAG engine queries use. It caches the graph and its communities on first use, so it is replaced by a
  // fresh one whenever this pipeline changes the graph, and by refreshGraph (#2980).
  private val graphEngine = new AtomicReference[Option[GraphRAG]](newGraphRAG.map(_()))

  private def graphRAG: Option[GraphRAG] = graphEngine.get()

  // What ingest extracts the graph with: only with withGraphExtraction, a graph store and an LLM client (#2980)
  private lazy val graphBuilder: Option[MultiDocumentGraphBuilder] =
    for {
      extraction <- config.graphExtraction
      store      <- config.graphStore
      client     <- llmClient
    } yield new MultiDocumentGraphBuilder(client, extraction, Some(store))

  // Serialises this pipeline's writes to the graph store: each reads the stored graph, then writes what it changed.
  // shortcut: held across a document's model calls (replaceDocument extracts and writes in one call), so extraction is
  // one document at a time; upgrade when the builder can write an already-extracted document.
  private val graphLock = new Object

  // Traced embedding client
  private lazy val tracedEmbeddingClient: EmbeddingClient = tracer match {
    case Some(t) => embeddingClient.withTracing(t).withOperation("rag")
    case None    => embeddingClient
  }

  // The answer's LLM client: with a tracer, each call is traced and its usage tagged `rag.answer` (#2734)
  private lazy val answerClient: Option[LLMClient] =
    llmClient.map(client => tracer.fold(client)(t => RAGTracing.llm(client, t, RAGTracing.Answer)))

  // The query transformers, each traced (an LLMQueryRewriter's calls tagged `rag.rewrite`) when there is a tracer
  private lazy val queryTransformers: Seq[QueryTransformer] =
    tracer.fold(config.queryTransformers)(t => config.queryTransformers.map(_.withTracing(t)))

  // The question condenser, traced (QuestionCondenser.llm's calls tagged `rag.condense`) when there is a tracer
  private lazy val questionCondenser: Option[QuestionCondenser] =
    tracer.fold(config.questionCondenser)(t => config.questionCondenser.map(_.withTracing(t)))

  // ========== Ingestion API ==========

  /**
   * Ingest a document from a file path.
   *
   * Supports: .txt, .md, .pdf, .docx and other text-like formats.
   *
   * @param path Path to file or directory
   * @param metadata Additional metadata to attach to all chunks
   * @return Number of chunks created
   */
  def ingest(path: String, metadata: Map[String, String] = Map.empty): Result[Int] =
    ingestPath(new File(path).toPath, metadata)

  /**
   * Ingest a document from a Path.
   */
  def ingest(path: Path): Result[Int] =
    ingestPath(path, Map.empty)

  /**
   * Ingest a document from a Path with metadata.
   *
   * A file is read with [[org.llm4s.rag.loader.FileLoader FileLoader]] and a directory, recursively, with
   * [[org.llm4s.rag.loader.DirectoryLoader DirectoryLoader]], so ids, recursion and failures are the loader API's
   * (#3003): a document's id is its absolute path, so `a/readme.md` and `b/readme.md` are two documents. In a directory,
   * a file that cannot be read fails the call under `failFast`; otherwise it is skipped and logged at WARN, and the rest
   * are ingested. A path that does not exist, a single file that cannot be read, and a directory that cannot be listed
   * fail the call.
   *
   * @return the number of chunks indexed
   */
  def ingestPath(path: Path, metadata: Map[String, String]): Result[Int] =
    plainIngestAllowed("ingest").flatMap { _ =>
      val isDirectory = path.toFile.isDirectory
      // a single file is what the caller asked for: its failure is the call's, failFast or not
      val failFast = config.loadingConfig.failFast || !isDirectory
      val loader: DocumentLoader =
        if (isDirectory) DirectoryLoader(path.toFile).withMetadata(metadata)
        else FileLoader(path.toFile.getPath, metadata)
      if (!path.toFile.exists())
        Left(org.llm4s.error.ValidationError("path", s"$path does not exist"))
      else {
        // pulls from the loader only while the result is a Right: a fold drained it, reading and extracting every
        // remaining file after a failFast error
        val results = loader.load()
        @scala.annotation.tailrec
        def loop(acc: Result[Int]): Result[Int] =
          if (acc.isLeft || !results.hasNext) acc else loop(acc.flatMap(count => step(count, results.next())))
        def step(count: Int, result: LoadResult): Result[Int] =
          result match {
            case LoadResult.Success(doc) =>
              ingestDocument(doc) match {
                case Right(added)            => Right(count + added)
                case Left(error) if failFast => Left(error)
                case Left(error) =>
                  RAG.logger.warn(s"ingest: skipping ${doc.id}: ${error.message}")
                  Right(count)
              }
            case LoadResult.ListingFailure(_, error)            => Left(error)
            case LoadResult.Failure(_, error, _, _) if failFast => Left(error)
            case LoadResult.Failure(source, error, _, _) =>
              RAG.logger.warn(s"ingest: skipping $source: ${error.message}")
              Right(count)
            case LoadResult.Skipped(_, _) | LoadResult.Unchanged(_, _) => Right(count)
          }
        loop(Right(0))
      }
    }

  /**
   * Ingest raw text content.
   *
   * Ingesting an id that is already indexed replaces what is indexed under it. Replacing one document is not
   * atomic across the two stores, so concurrent re-ingests of the SAME document id are not supported: serialise
   * them in the caller. Different documents may be ingested concurrently.
   *
   * With `RAGConfig.withGraphExtraction`, the document's entities and relations are then extracted into the graph
   * store, replacing what an earlier version of it contributed (#2980); a failed extraction is the `Left`, with the
   * chunks already indexed.
   *
   * @param content The text content to ingest
   * @param documentId Unique identifier for this document
   * @param metadata Additional metadata
   * @return Number of chunks created
   */
  def ingestText(
    content: String,
    documentId: String,
    metadata: Map[String, String] = Map.empty
  ): Result[Int] =
    for {
      chunks <- indexChunks(documentId, chunk(content), metadata)
      _      <- extractGraph(documentId, content)
    } yield chunks.size

  /**
   * Split text into chunks with this pipeline's chunker and chunking config: the chunks [[ingestText]] and
   * [[ingestWithPermissions]] would index. Chunk once with this, keep the chunks, and hand them to [[ingestChunks]]
   * or [[ingestChunksWithPermissions]] to know exactly what was indexed without chunking the text twice.
   *
   * @param content the text to split
   * @return the chunks, indexed from 0
   */
  def chunk(content: String): Seq[DocumentChunk] =
    chunker.chunk(content, config.chunkingConfig)

  /**
   * Ingest a document that is already chunked.
   *
   * Each chunk's [[org.llm4s.chunking.ChunkMetadata ChunkMetadata]] is stored in its record's metadata next to the
   * document's `metadata` (see [[org.llm4s.chunking.ChunkMetadata.toRecordMetadata ChunkMetadata.toRecordMetadata]]),
   * so a search result carries it. Ingesting an id that is already indexed replaces it, as [[ingestText]] does.
   *
   * @param documentId unique identifier for this document
   * @param chunks     the document's chunks, whose indices must run `0, 1, 2, ...` in order
   * @param metadata   metadata attached to every chunk of the document
   * @return the chunks as indexed, with the ids their records are stored under, in chunk order; a
   *         `ValidationError` if the chunk indices are not `0, 1, 2, ...`
   */
  def ingestChunks(
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String] = Map.empty
  ): Result[Seq[IndexedChunk]] =
    RAG.sequentialIndices(chunks).flatMap(_ => indexChunks(documentId, chunks, metadata))

  // ========== Byte-Based Ingestion API ==========

  /**
   * Ingest a document from raw bytes.
   *
   * This enables source-agnostic document ingestion - the same extraction
   * logic works for documents from S3, HTTP responses, databases, etc.
   *
   * Reads what `DocumentExtractor.default` does: text and HTML, and PDF and DOCX with `llm4s-rag-documents`.
   *
   * @param content Raw document bytes
   * @param filename Filename for format detection (e.g., "report.pdf")
   * @param documentId Unique identifier for this document
   * @param metadata Additional metadata
   * @return Number of chunks created
   */
  def ingestBytes(
    content: Array[Byte],
    filename: String,
    documentId: String,
    metadata: Map[String, String] = Map.empty
  ): Result[Int] =
    plainIngestAllowed("ingestBytes").flatMap(_ => DocumentExtractor.default.extract(content, filename)).flatMap {
      extracted =>
        val enrichedMetadata = metadata ++ extracted.metadata + ("format" -> extracted.format.name)
        ingestText(extracted.text, documentId, enrichedMetadata)
    }

  /**
   * Ingest a document from raw bytes into a collection with permission control: [[ingestBytes]]'s extraction, then
   * [[ingestWithPermissions]].
   *
   * @param collectionPath target collection (must be a leaf collection)
   * @param content        raw document bytes
   * @param filename       filename for format detection (e.g., "report.pdf")
   * @param documentId     unique document identifier
   * @param metadata       additional document metadata
   * @param readableBy     principal IDs that can read this document (empty = inherit from collection)
   * @return number of chunks indexed
   */
  def ingestBytesWithPermissions(
    collectionPath: CollectionPath,
    content: Array[Byte],
    filename: String,
    documentId: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int] =
    permissionIndex.flatMap(_ => DocumentExtractor.default.extract(content, filename)).flatMap { extracted =>
      val enrichedMetadata = metadata ++ extracted.metadata + ("format" -> extracted.format.name)
      ingestWithPermissions(collectionPath, documentId, extracted.text, enrichedMetadata, readableBy)
    }

  /**
   * Ingest multiple documents from raw bytes.
   *
   * @param documents Iterator of (content, filename, documentId, metadata) tuples
   * @return Loading statistics with success/failure counts
   */
  def ingestBytesMultiple(
    documents: Iterator[(Array[Byte], String, String, Map[String, String])]
  ): Result[LoadStats] = plainIngestAllowed("ingestBytesMultiple").flatMap { _ =>
    var successful = 0
    var failed     = 0
    val errors     = scala.collection.mutable.ListBuffer[(String, org.llm4s.error.LLMError)]()

    documents.foreach { case (content, filename, docId, metadata) =>
      ingestBytes(content, filename, docId, metadata) match {
        case Right(_) =>
          successful += 1
        case Left(err) =>
          failed += 1
          errors += ((docId, err))
      }
    }

    Right(
      LoadStats(
        totalAttempted = successful + failed,
        successful = successful,
        failed = failed,
        skipped = 0,
        errors = errors.toSeq
      )
    )
  }

  // ========== Document Loader API ==========

  /**
   * Ingest documents from a DocumentLoader.
   *
   * A document that fails to load or ingest is counted in the returned [[org.llm4s.rag.loader.LoadStats LoadStats]] (or, with
   * `failFast`, returned as the `Left`). A [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] - the loader could not
   * enumerate its documents at all - is always returned as the `Left`.
   *
   * @param loader The document loader to ingest from
   * @return Loading statistics with success/failure counts
   */
  def ingest(loader: DocumentLoader): Result[LoadStats] =
    plainIngestAllowed("ingest").flatMap(_ => ingestResults(loader.load()))

  private def ingestResults(results: Iterator[LoadResult], failOnRegister: Boolean = false): Result[LoadStats] = {
    case class State(
      totalAttempted: Int = 0,
      successful: Int = 0,
      failed: Int = 0,
      skipped: Int = 0,
      errors: Seq[(String, org.llm4s.error.LLMError)] = Seq.empty,
      abortError: Option[org.llm4s.error.LLMError] = None
    )

    // pulls from the loader only until an abort: a fold read every remaining document after it
    def step(state: State, result: LoadResult): State = {
      val newTotal = state.totalAttempted + 1
      result match {
        case LoadResult.Success(doc) =>
          if (config.loadingConfig.skipEmptyDocuments && doc.isEmpty) {
            state.copy(totalAttempted = newTotal, skipped = state.skipped + 1)
          } else {
            ingestDocument(doc, failOnRegister = failOnRegister) match {
              case Right(_) =>
                state.copy(totalAttempted = newTotal, successful = state.successful + 1)
              case Left(error) =>
                val newState = state.copy(
                  totalAttempted = newTotal,
                  failed = state.failed + 1,
                  errors = state.errors :+ (doc.id, error)
                )
                if (config.loadingConfig.failFast) {
                  newState.copy(abortError = Some(error))
                } else {
                  newState
                }
            }
          }

        case LoadResult.Failure(source, error, _, _) =>
          val newState = state.copy(
            totalAttempted = newTotal,
            failed = state.failed + 1,
            errors = state.errors :+ (source, error)
          )
          if (config.loadingConfig.failFast) {
            newState.copy(abortError = Some(error))
          } else {
            newState
          }

        case LoadResult.Skipped(_, _) | LoadResult.Unchanged(_, _) =>
          state.copy(totalAttempted = newTotal, skipped = state.skipped + 1)

        case LoadResult.ListingFailure(_, error) =>
          // Not one failed document: what the loader holds is unknown, so ingest fails
          // whatever `failFast` says, rather than report success over a partial listing.
          state.copy(abortError = Some(error))
      }
    }

    @scala.annotation.tailrec
    def loop(state: State): State =
      if (state.abortError.isDefined || !results.hasNext) state else loop(step(state, results.next()))

    val finalState = loop(State())

    finalState.abortError match {
      case Some(error) => Left(error)
      case None =>
        Right(
          LoadStats(
            finalState.totalAttempted,
            finalState.successful,
            finalState.failed,
            finalState.skipped,
            finalState.errors
          )
        )
    }
  }

  /**
   * Sync with a loader - only process changed documents.
   *
   * Compares document versions to detect:
   * - New documents (added)
   * - Changed documents (updated - old chunks removed, new chunks added)
   * - Deleted documents (removed from source)
   * - Unchanged documents (skipped)
   *
   * Sync streams the loader, holding one document at a time plus the ids it has seen. Its
   * deletion pass removes only documents the source no longer lists, never ones it could not
   * read:
   *
   *  - If the loader reports a [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] - it could not enumerate its
   *    documents, e.g. an S3 listing with no credentials or a missing bucket - sync stops there
   *    and returns that error, and deletes nothing: an unlistable source is not an empty one.
   *    Documents synced before the failure (earlier S3 pages) stay synced.
   *  - A document that is listed but whose read fails - a [[org.llm4s.rag.loader.LoadResult.Failure LoadResult.Failure]] with a
   *    `documentId`, e.g. a transient S3 `GetObject` error or a failed extraction - keeps its
   *    indexed version. It is not deleted, and not counted in the returned [[org.llm4s.rag.loader.SyncStats SyncStats]]: it was
   *    neither verified unchanged nor updated. The next sync that reads it picks up any change.
   *  - A [[org.llm4s.rag.loader.LoadResult.Failure LoadResult.Failure]] with no `documentId` could be any document, so sync cannot tell
   *    which unlisted documents are really gone: it skips the deletion pass for that run, and
   *    logs a warning. Adds and updates still apply.
   *
   * Read failures are logged at WARN.
   *
   * '''What sync reads.''' Sync loads through [[org.llm4s.rag.loader.DocumentLoader.loadChanged DocumentLoader.loadChanged]],
   * so a loader that knows a document's version before reading it skips each document already registered at that
   * version (#3027): an S3 sync reads only the objects whose ETag changed. Other loaders read every document and
   * sync compares content hashes. Sync never closes the loader: its caller does.
   *
   * '''What sync remembers.''' Versions are kept in the pipeline's [[org.llm4s.rag.loader.DocumentRegistry DocumentRegistry]],
   * which is in memory unless `RAGConfig.withDocumentRegistry` names another. An in-memory registry starts empty in
   * every new `RAG`: its first sync treats every document as new and re-embeds it, and a document the source dropped
   * while no `RAG` was running is never deleted. For an index that outlives the process, use a registry that does
   * too: `PgDocumentRegistry` or `SQLiteDocumentRegistry`.
   *
   * '''Sources.''' This form syncs the default source ([[org.llm4s.rag.loader.DocumentRegistry.DefaultSourceId]]),
   * which also holds plainly ingested documents. To sync several loaders into one pipeline, give each its own
   * `sourceId` with [[sync(loader:org\.llm4s\.rag\.loader\.DocumentLoader,sourceId:String)* sync(loader, sourceId)]]:
   * otherwise each sync deletes the documents the others indexed.
   *
   * @param loader The document loader to sync with
   * @return Sync statistics, or the listing error
   */
  def sync(loader: DocumentLoader): Result[SyncStats] =
    sync(loader, DocumentRegistry.DefaultSourceId)

  /**
   * Sync with a loader as one source among several: as [[sync(loader:org\.llm4s\.rag\.loader\.DocumentLoader)* sync(loader)]],
   * but the deletion pass considers only the documents `sourceId` owns - the ones a sync of `sourceId` registered
   * last. Syncing source B never deletes what source A indexed.
   *
   * A document belongs to the source that registered it last: if two sources list the same document id, it moves to
   * whichever synced it most recently, and only that source's sync deletes it.
   *
   * @param loader The document loader to sync with
   * @param sourceId A stable name for the loader's source, e.g. `s3://bucket/prefix`; the same on every run
   * @return Sync statistics, or the listing error
   */
  def sync(loader: DocumentLoader, sourceId: String): Result[SyncStats] =
    plainIngestAllowed("sync").flatMap(_ => syncLoader(loader, sourceId))

  private def syncLoader(loader: DocumentLoader, sourceId: String): Result[SyncStats] = {
    var added                          = 0
    var updated                        = 0
    var unchanged                      = 0
    val seenIds                        = scala.collection.mutable.Set[String]()
    val readFailures                   = Vector.newBuilder[LoadResult.Failure]
    val failures                       = Vector.newBuilder[SyncFailure]
    var listingError: Option[LLMError] = None
    val results                        = loader.loadChanged(isCurrent)
    // read once, and only if a document is unchanged
    lazy val owned = registry.documentIds(sourceId)

    // Process documents from the loader, stopping at a listing failure
    while (listingError.isEmpty && results.hasNext) results.next() match {
      case LoadResult.ListingFailure(_, error) =>
        listingError = Some(error)

      case LoadResult.Success(doc) =>
        if (config.loadingConfig.skipEmptyDocuments && doc.isEmpty) {
          // Skip empty
        } else {
          seenIds += doc.id
          val docVersion = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))

          registry.getVersion(doc.id) match {
            case Right(None) =>
              // New document
              ingestAndRegister(doc, docVersion, sourceId, "sync") match {
                case None          => added += 1
                case Some(failure) => failures += failure
              }

            case Right(Some(existingVersion)) if existingVersion.contentHash != docVersion.contentHash =>
              // Changed document - re-ingest, which replaces its chunks. No delete first: a document
              // that fails to re-ingest keeps its previous version.
              ingestAndRegister(doc, docVersion, sourceId, "sync") match {
                case None          => updated += 1
                case Some(failure) => failures += failure
              }

            case Right(Some(existingVersion)) =>
              // Unchanged: nothing to ingest, but the document now belongs to this source (#3920)
              unchanged += 1
              failures ++= claimUnchanged(doc.id, Some(existingVersion), sourceId, owned, "sync")

            case Left(error) =>
              // Registry error: the document was listed, so it is kept, and the failure reported (#3002)
              failures += RAG.syncFailure("sync", Some(doc.id), error)
          }
        }

      case LoadResult.Unchanged(_, documentId) =>
        // Already at the version the loader listed, so not read (#3027): listed, so kept by the deletion pass
        seenIds += documentId
        unchanged += 1
        failures ++= claimUnchanged(documentId, None, sourceId, owned, "sync")

      case failure: LoadResult.Failure =>
        // Listed but unreadable: not ingested, and not deleted by the deletion pass
        readFailures += failure

      case LoadResult.Skipped(_, _) =>
      // Skip skipped documents
    }

    listingError match {
      case Some(error) =>
        // seenIds is incomplete, so the deletion pass would remove documents that still exist
        Left(error)

      case None =>
        val (deleted, deleteFailures) = deleteUnlisted(sourceId, seenIds.toSet, readFailures.result(), "sync")
        Right(RAG.syncStats(added, updated, deleted, unchanged, failures.result() ++ deleteFailures))
    }
  }

  /**
   * What sync hands [[org.llm4s.rag.loader.DocumentLoader.loadChanged DocumentLoader.loadChanged]] (#3027): whether
   * the document indexed as `id` is registered at `version`, the comparison sync itself makes after a read. A registry
   * that cannot be read answers false, so the document is read and the error met, and reported, as before.
   */
  private def isCurrent(id: String, version: DocumentVersion): Boolean =
    registry.getVersion(id) match {
      case Right(Some(existing)) => existing.contentHash == version.contentHash
      case _                     => false
    }

  /**
   * The deletion pass shared by [[sync]] and [[syncAsync]]: remove each document registered to
   * `sourceId` that the loader did not list; other sources' documents are never considered. A document whose read failed counts as listed. A read failure that does
   * not name its document could be any unlisted one, so then nothing is deleted.
   *
   * A document is unregistered only once its chunks are deleted: one whose delete failed stays registered, so the
   * next sync tries again, and is reported rather than counted (#3002).
   *
   * @return the number of documents deleted, and what failed
   */
  private def deleteUnlisted(
    sourceId: String,
    seenIds: Set[String],
    readFailures: Seq[LoadResult.Failure],
    operation: String
  ): (Int, Seq[SyncFailure]) = {
    val (named, unnamed) = readFailures.partition(_.documentId.isDefined)
    val keptIds          = named.flatMap(_.documentId).toSet

    if (named.nonEmpty) {
      RAG.logger.warn(
        s"$operation: ${named.size} listed document(s) could not be read, and keep their indexed version: " +
          RAG.describeFailures(named)
      )
    }

    if (unnamed.nonEmpty) {
      RAG.logger.warn(
        s"$operation: skipping the deletion pass: ${unnamed.size} read failure(s) do not name their document, " +
          s"so any unlisted document could be one of them: ${RAG.describeFailures(unnamed)}"
      )
      (0, Seq.empty)
    } else {
      registry.documentIds(sourceId) match {
        case Right(registeredIds) =>
          val outcomes = (registeredIds -- seenIds -- keptIds).toSeq.sorted.map { id =>
            deleteDocumentChunks(id).flatMap(_ => removeFromGraph(id)).flatMap(_ => registry.unregister(id)) match {
              case Right(_)    => None
              case Left(error) => Some(RAG.syncFailure(operation, Some(id), error))
            }
          }
          (outcomes.count(_.isEmpty), outcomes.flatten)

        case Left(error) =>
          // the registry could not be read: nothing is deleted, and that is reported (#3002)
          (0, Seq(RAG.syncFailure(operation, None, error)))
      }
    }
  }

  /**
   * Moves an unchanged document to `sourceId`, the source that listed it last, so that only this source's sync deletes
   * it (#3920). `owned` is what the source held when the sync began: a document in it is left alone, so a sync of one
   * source writes nothing here, and the document itself is never read (#3027). `version` is the registered one, looked
   * up when the caller does not have it. An unreadable `owned` moves nothing: the deletion pass reports that error.
   */
  private def claimUnchanged(
    docId: String,
    version: Option[DocumentVersion],
    sourceId: String,
    owned: Result[Set[String]],
    operation: String
  ): Option[SyncFailure] =
    owned match {
      case Right(ids) if !ids.contains(docId) =>
        version
          .fold(registry.getVersion(docId))(v => Right(Some(v)))
          .flatMap(_.fold[Result[Unit]](Right(()))(registry.register(docId, _, sourceId)))
          .left
          .toOption
          .map(RAG.syncFailure(operation, Some(docId), _))
      case _ => None
    }

  /**
   * Ingests `doc` and registers `version` for it; the failure, logged, when either fails (#3002). A document that
   * fails to ingest keeps its previous version; one that ingested but could not be registered is re-ingested by the
   * next sync.
   */
  private def ingestAndRegister(
    doc: Document,
    version: DocumentVersion,
    sourceId: String,
    operation: String
  ): Option[SyncFailure] =
    ingestDocument(doc, sourceId).flatMap(_ => registry.register(doc.id, version, sourceId)) match {
      case Right(_)    => None
      case Left(error) => Some(RAG.syncFailure(operation, Some(doc.id), error))
    }

  /**
   * Full refresh - re-process all documents.
   *
   * Clears the registry and the index, then re-ingests every document from the loader. Use this
   * when you want to ensure a clean slate. It clears every source, not only the default one: after
   * a refresh, the pipeline holds this loader's documents alone.
   *
   * '''The index is cleared only after the loader has been read in full.''' If the loader
   * reports a [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] (at any point, including a later S3 page), or - with
   * `failFast` - any [[org.llm4s.rag.loader.LoadResult.Failure LoadResult.Failure]], refresh returns that error as the `Left` and leaves
   * the existing index and registry untouched. Without `failFast`, a document that fails to read
   * is left out of the rebuilt index, as a clean slate implies, and logged at WARN; use [[sync]]
   * to keep a document's indexed version while its source is unreadable.
   *
   * '''Memory:''' to give that guarantee, refresh holds every loaded [[org.llm4s.rag.loader.Document Document]] - its extracted
   * text and metadata, not the raw bytes - in memory before it clears anything. For a source too
   * large for that, use [[sync]], which streams one document at a time.
   *
   * The guarantee covers reading the loader, not ingesting: an embedding or store error after the
   * index is cleared counts that document as failed (or, with `failFast`, is returned as the
   * `Left`), and the index then holds what was ingested before it.
   *
   * Without `failFast`, every document that failed to read or to index is reported in the returned
   * [[org.llm4s.rag.loader.SyncStats SyncStats]] (`failed` and `failures`) (#3939). Unlike [[sync]], which keeps an
   * unreadable document's indexed version, refresh drops it from the index and counts it as failed. Its failure names
   * the loader's `documentId`, or the source when the loader gives none.
   * A document that was indexed but whose version could not be registered is reported as failed too, and is not
   * counted as added: the next [[sync]] ingests it again.
   *
   * @param loader The document loader to refresh from
   * @return Sync statistics (every ingested document as "added", the failures in `failed` and `failures`), or the
   *         loader's error with the index untouched
   */
  def refresh(loader: DocumentLoader): Result[SyncStats] =
    for {
      _       <- plainIngestAllowed("refresh")
      results <- readForRefresh(loader)
      _       <- registry.clear()
      _       <- clearStores()
      stats <- ingestResults(
        results.iterator.filterNot(_.isInstanceOf[LoadResult.Failure]),
        failOnRegister = true
      )
    } yield RAG.syncStats(
      added = stats.successful,
      updated = 0,
      deleted = 0,
      unchanged = 0,
      failures = results.collect { case failure: LoadResult.Failure =>
        RAG.syncFailure("refresh", failure.documentId.orElse(Some(failure.source)), failure.error)
      } ++ stats.errors.map { case (docId, error) => RAG.syncFailure("refresh", Some(docId), error) }
    )

  /**
   * Read the whole loader before [[refresh]] clears anything, stopping at the first result that
   * must abort the refresh: a listing failure, or any read failure under `failFast`.
   */
  private def readForRefresh(loader: DocumentLoader): Result[Vector[LoadResult]] = {
    val results                 = loader.load()
    val read                    = Vector.newBuilder[LoadResult]
    var abort: Option[LLMError] = None

    while (abort.isEmpty && results.hasNext) results.next() match {
      case LoadResult.ListingFailure(_, error)                          => abort = Some(error)
      case failure: LoadResult.Failure if config.loadingConfig.failFast => abort = Some(failure.error)
      case result                                                       => read += result
    }

    abort match {
      case Some(error) => Left(error)
      case None =>
        val loaded   = read.result()
        val failures = loaded.collect { case failure: LoadResult.Failure => failure }
        if (failures.nonEmpty) {
          RAG.logger.warn(
            s"refresh: ${failures.size} document(s) could not be read, and will not be in the rebuilt index: " +
              RAG.describeFailures(failures)
          )
        }
        Right(loaded)
    }
  }

  /**
   * Delete a specific document and its chunks.
   *
   * Only the document's own chunks go, found by their exact ids (`<docId>-chunk-0` and on): a document whose id
   * merely starts with `<docId>-chunk-`, such as `a-chunk-1` when deleting `a`, keeps its chunks (#4187).
   *
   * With a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] configured it also deletes the document from every
   * collection [[ingestWithPermissions]] wrote it to (`SearchIndex.deleteDocumentFromAllCollections`), whose chunks
   * are named differently. It returns `Right` only once both kinds are gone; if either delete fails it returns that
   * error, and the document stays registered so that the delete can be retried.
   *
   * With a graph store it also removes the document from the graph by the provenance its elements record
   * (`GraphStore.removeDocument`, #2980): an entity or relation only this document contributed is deleted, one other
   * documents also contributed keeps them, and an element with no recorded provenance is never touched. GraphRAG
   * then reads the graph afresh.
   *
   * @param docId Document ID to delete
   * @return Unit on success
   */
  def deleteDocument(docId: String): Result[Unit] =
    for {
      _ <- deleteDocumentChunks(docId)
      _ <- config.searchIndex.fold[Result[Long]](Right(0L))(_.deleteDocumentFromAllCollections(docId))
      _ <- removeFromGraph(docId)
      _ <- registry.unregister(docId)
    } yield ()

  /**
   * Check if a document needs updating based on version.
   *
   * @param doc Document to check
   * @return true if document is new or changed
   */
  def needsUpdate(doc: Document): Result[Boolean] = {
    val docVersion = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))
    registry.getVersion(doc.id).map {
      case None                                                             => true
      case Some(existing) if existing.contentHash != docVersion.contentHash => true
      case _                                                                => false
    }
  }

  // ========== Async Document Loader API ==========

  /**
   * Async version of ingest with parallel document processing.
   *
   * Processes documents in batches with configurable parallelism.
   * Uses the parallelism and batchSize settings from LoadingConfig.
   *
   * As with [[ingest]], a [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] is returned as the `Left`; as the
   * results are collected first, nothing is ingested in that case. Under `failFast` the loader is instead read one
   * group of `parallelism` documents at a time, so nothing is read after the group that failed, and a listing failure
   * stops the call at its group.
   *
   * @param loader The document loader to ingest from
   * @param ec Execution context for async operations
   * @return Future with loading statistics
   */
  def ingestAsync(loader: DocumentLoader)(implicit ec: ExecutionContext): Future[Result[LoadStats]] =
    plainIngestAllowed("ingestAsync") match {
      case Left(error) => Future.successful(Left(error))
      case Right(_) =>
        if (config.loadingConfig.failFast)
          // read a group at a time, so nothing is read after the group that failed
          ingestResultsAsync(loader.load())
        else {
          // Collect all results first, so a listing failure anywhere ingests nothing
          val results = loader.load().toSeq
          firstListingError(results) match {
            case Some(error) => Future.successful(Left(error))
            case None        => ingestResultsAsync(results.iterator)
          }
        }
    }

  private def firstListingError(results: Seq[LoadResult]): Option[LLMError] =
    results.collectFirst { case LoadResult.ListingFailure(_, error) => error }

  private def ingestResultsAsync(
    results: Iterator[LoadResult]
  )(implicit ec: ExecutionContext): Future[Result[LoadStats]] = {
    type Outcome = (String, Option[(String, org.llm4s.error.LLMError)])

    // One result's outcome, run on `ec`; created only when its group starts
    def outcome(result: LoadResult): Future[Outcome] =
      Future {
        result match {
          case LoadResult.Success(doc) =>
            if (config.loadingConfig.skipEmptyDocuments && doc.isEmpty) {
              ("skipped", None)
            } else {
              ingestDocument(doc) match {
                case Right(_)    => ("success", None)
                case Left(error) => ("failed", Some((doc.id, error)))
              }
            }
          case LoadResult.Failure(source, error, _, _) =>
            ("failed", Some((source, error)))
          case LoadResult.ListingFailure(source, error) => // ingestAsync returns these as the Left first
            ("failed", Some((source, error)))
          case LoadResult.Skipped(_, _) | LoadResult.Unchanged(_, _) =>
            ("skipped", None)
        }
      }.recover { case ex =>
        ("failed", Some(("unknown", org.llm4s.error.Safety.fromThrowable(ex))))
      }

    // At most `parallelism` documents at once: each group's futures are created only after the previous group has
    // finished, and under failFast no group starts after one that failed (#3003). Before, every future was created
    // up front, so all documents ran at once and failFast stopped nothing.
    // Groups are pulled from the loader one at a time, so under failFast nothing is read after the failed group.
    val parallelism = math.max(1, config.loadingConfig.parallelism)
    val groups      = results.grouped(parallelism)

    def loop(done: Vector[Outcome], attempted: Int): Future[Result[(Vector[Outcome], Int)]] =
      if ((config.loadingConfig.failFast && done.exists(_._1 == "failed")) || !groups.hasNext)
        Future.successful(Right((done, attempted)))
      else {
        val group = groups.next()
        group.collectFirst { case LoadResult.ListingFailure(_, error) => error } match {
          case Some(error) => Future.successful(Left(error))
          case None        => Future.sequence(group.map(outcome)).flatMap(o => loop(done ++ o, attempted + group.size))
        }
      }

    loop(Vector.empty, 0).map(_.flatMap { case (outcomes, attempted) =>
      val errors     = outcomes.collect { case ("failed", Some(err)) => err }
      val successful = outcomes.count(_._1 == "success")
      val skipped    = outcomes.count(_._1 == "skipped")
      if (config.loadingConfig.failFast && errors.nonEmpty) {
        Left(errors.head._2)
      } else {
        Right(LoadStats(attempted, successful, errors.size, skipped, errors))
      }
    })
  }

  /**
   * Async sync with parallel change detection.
   *
   * Performs change detection in parallel, but applies updates sequentially
   * to avoid conflicts in the vector store.
   *
   * As with [[sync]], a [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] is returned as the `Left`; as the
   * results are collected first, nothing is added, updated or deleted in that case. A document
   * whose read fails keeps its indexed version, and a read failure that does not name its
   * document skips the deletion pass, as in [[sync]]. Unlike [[sync]], it holds every loaded
   * document in memory. It syncs the default source; see [[sync]] on sources and on what a sync remembers.
   *
   * @param loader The document loader to sync with
   * @param ec Execution context for async operations
   * @return Future with sync statistics
   */
  def syncAsync(loader: DocumentLoader)(implicit ec: ExecutionContext): Future[Result[SyncStats]] =
    syncAsync(loader, DocumentRegistry.DefaultSourceId)

  /**
   * [[syncAsync(loader:org\.llm4s\.rag\.loader\.DocumentLoader)* syncAsync(loader)]] as one source among several:
   * the deletion pass considers only the documents `sourceId` owns, as in
   * [[sync(loader:org\.llm4s\.rag\.loader\.DocumentLoader,sourceId:String)* sync(loader, sourceId)]].
   *
   * @param loader The document loader to sync with
   * @param sourceId A stable name for the loader's source, the same on every run
   * @param ec Execution context for async operations
   * @return Future with sync statistics
   */
  def syncAsync(loader: DocumentLoader, sourceId: String)(implicit ec: ExecutionContext): Future[Result[SyncStats]] =
    plainIngestAllowed("syncAsync") match {
      case Left(error) => Future.successful(Left(error))
      case Right(_) =>
        val results = loader.loadChanged(isCurrent).toSeq
        firstListingError(results) match {
          case Some(error) => Future.successful(Left(error))
          case None =>
            syncDocumentsAsync(
              sourceId,
              results.collect { case LoadResult.Success(d) => d },
              results.collect { case failure: LoadResult.Failure => failure },
              results.collect { case LoadResult.Unchanged(_, id) => id }
            )
        }
    }

  private def syncDocumentsAsync(
    sourceId: String,
    docs: Seq[Document],
    readFailures: Seq[LoadResult.Failure],
    unchangedIds: Seq[String]
  )(implicit ec: ExecutionContext): Future[Result[SyncStats]] = {
    // at least 1: LoadingConfig's constructor and copy take any Int, and grouped(0) throws (#4045)
    val batchSize = math.max(1, config.loadingConfig.batchSize)

    // Sealed trait for change detection results
    sealed trait ChangeType
    case object NewDoc       extends ChangeType
    case object UpdatedDoc   extends ChangeType
    case object UnchangedDoc extends ChangeType
    // listed, but its version could not be checked: kept, and the error reported as sync reports it (#3002)
    case class KeptDoc(error: org.llm4s.error.LLMError) extends ChangeType
    case class ProcessDoc(doc: Document, change: ChangeType)

    // One document's change detection, started when called
    def detect(doc: Document): Future[Option[ProcessDoc]] =
      Future {
        if (config.loadingConfig.skipEmptyDocuments && doc.isEmpty) {
          None
        } else {
          val docVersion = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))
          registry.getVersion(doc.id) match {
            case Right(None) =>
              Some(ProcessDoc(doc, NewDoc))
            case Right(Some(existing)) if existing.contentHash != docVersion.contentHash =>
              Some(ProcessDoc(doc, UpdatedDoc))
            case Right(Some(_)) =>
              Some(ProcessDoc(doc, UnchangedDoc))
            case Left(error) =>
              // Registry error: as in sync, the document was listed, so it is not deleted
              Some(ProcessDoc(doc, KeptDoc(error)))
          }
        }
      }.recover { case ex =>
        // A throw is kept and reported the same way: the document stays in seenIds, so the deletion step leaves it
        Some(ProcessDoc(doc, KeptDoc(org.llm4s.error.Safety.fromThrowable(ex))))
      }

    // At most `batchSize` documents' change detection at once: each batch's futures are created only after the
    // previous batch has finished (#4045), as ingestAsync's groups are (#3003). Before, every document's future was
    // created up front and only then grouped, so all of them ran at once and the batches bounded nothing.
    docs
      .grouped(batchSize)
      .foldLeft(Future.successful(Seq.empty[ProcessDoc])) { (accFuture, batch) =>
        accFuture.flatMap(acc => Future.sequence(batch.map(detect)).map(acc ++ _.flatten))
      }
      .map { changeResults =>
        // Apply changes sequentially to avoid conflicts
        var added   = 0
        var updated = 0
        // the documents loadChanged did not read, being current (#3027)
        var unchanged = unchangedIds.size
        val seenIds   = scala.collection.mutable.Set[String]() ++= unchangedIds
        val failures  = Vector.newBuilder[SyncFailure]
        // read once, and only if a document is unchanged
        lazy val owned = registry.documentIds(sourceId)
        unchangedIds.foreach(id => failures ++= claimUnchanged(id, None, sourceId, owned, "syncAsync"))

        changeResults.foreach {
          case ProcessDoc(doc, NewDoc) =>
            seenIds += doc.id
            val docVersion = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))
            ingestAndRegister(doc, docVersion, sourceId, "syncAsync") match {
              case None          => added += 1
              case Some(failure) => failures += failure
            }

          case ProcessDoc(doc, UpdatedDoc) =>
            seenIds += doc.id
            val docVersion = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))
            // Re-ingesting replaces the chunks; a failure keeps the previous version, as in sync.
            ingestAndRegister(doc, docVersion, sourceId, "syncAsync") match {
              case None          => updated += 1
              case Some(failure) => failures += failure
            }

          case ProcessDoc(doc, UnchangedDoc) =>
            seenIds += doc.id
            unchanged += 1
            failures ++= claimUnchanged(doc.id, None, sourceId, owned, "syncAsync")

          case ProcessDoc(doc, KeptDoc(error)) =>
            seenIds += doc.id
            failures += RAG.syncFailure("syncAsync", Some(doc.id), error)
        }

        val (deleted, deleteFailures) = deleteUnlisted(sourceId, seenIds.toSet, readFailures, "syncAsync")
        Right(RAG.syncStats(added, updated, deleted, unchanged, failures.result() ++ deleteFailures))
      }
  }

  /**
   * Async full refresh: [[refresh]], run on `ec`.
   *
   * It gives the same guarantee: the loader is read in full before the index is cleared, so a
   * [[org.llm4s.rag.loader.LoadResult.ListingFailure LoadResult.ListingFailure]] (or, with `failFast`, any read failure) is returned as the
   * `Left` with the index untouched - and it holds every loaded document in memory to do so.
   *
   * @param loader The document loader to refresh from
   * @param ec Execution context for async operations
   * @return Future with sync statistics
   */
  def refreshAsync(loader: DocumentLoader)(implicit ec: ExecutionContext): Future[Result[SyncStats]] =
    Future(refresh(loader)).recover { case ex => Left(org.llm4s.error.Safety.fromThrowable(ex)) }

  /**
   * Chunk, embed and index `doc`, and register its version when versioning is on. A failed registration is ignored
   * unless `failOnRegister` is set, which makes it the `Left`: the document is then indexed but not registered, as
   * [[sync]] treats it (the next sync ingests it again).
   */
  private def ingestDocument(
    doc: Document,
    sourceId: String = DocumentRegistry.DefaultSourceId,
    failOnRegister: Boolean = false
  ): Result[Int] = {
    // Choose chunker based on hints if configured
    // A hint never replaces a configured semantic chunker, and a semantic hint gets the embedding-backed chunker,
    // not the sentence chunker ChunkerFactory.create falls back to (#3003).
    val effectiveChunker = if (config.loadingConfig.useHints) {
      doc.hints.flatMap(_.chunkingStrategy) match {
        case Some(_) if config.chunkingStrategy == ChunkerFactory.Strategy.Semantic => chunker
        case Some(ChunkerFactory.Strategy.Semantic) => ChunkerFactory.semantic(embeddingClient, embeddingModelConfig)
        case Some(strategy)                         => ChunkerFactory.create(strategy)
        case None                                   => chunker
      }
    } else {
      chunker
    }

    val effectiveConfig = if (config.loadingConfig.useHints) {
      doc.hints.flatMap(_.chunkingConfig).getOrElse(config.chunkingConfig)
    } else {
      config.chunkingConfig
    }

    val chunks = effectiveChunker.chunk(doc.content, effectiveConfig)
    val result = indexChunks(doc.id, chunks, doc.metadata).flatMap(indexed =>
      extractGraph(doc.id, doc.content).map(_ => indexed.size)
    )

    // Register version if enabled - only once it is indexed: a document that failed keeps its previous
    // version, and registering the new one would make the next sync skip it as unchanged.
    if (config.loadingConfig.enableVersioning && result.isRight) {
      val version    = doc.version.getOrElse(DocumentVersion.fromContent(doc.content))
      val registered = registry.register(doc.id, version, sourceId)
      if (failOnRegister) registered.flatMap(_ => result) else result
    } else {
      result
    }
  }

  private def deleteDocumentChunks(docId: String): Result[Unit] =
    // Chunks are named "docId-chunk-N". Deleting them by that prefix would also take the chunks of another document
    // whose id itself starts with it: deleting "a" would remove "a-chunk-1-chunk-0", a chunk of the document
    // "a-chunk-1" (#4187). So the document's own chunk ids are read back and deleted exactly.
    //
    // A document is found again by its chunk 0 in the vector store, and a delete that fails is retried by the caller
    // (the document stays registered). So the keyword index goes first, and chunk 0 goes last in the vector store:
    // whichever step fails, the document is still found and the next attempt finishes the job.
    storedChunkIds(docId).flatMap { ids =>
      if (ids.isEmpty) Right(())
      else
        for {
          _ <- hybridSearcher.keywordIndex.deleteBatch(ids)
          _ <- if (ids.size > 1) hybridSearcher.vectorStore.deleteBatch(ids.tail) else Right(())
          _ <- hybridSearcher.vectorStore.delete(ids.head)
        } yield ()
    }

  /**
   * The ids of the chunks of `docId` the vector store holds, chunk 0 first, or none when it holds no chunk 0.
   *
   * Every write stores chunk 0 and a delete removes it last, so a document is stored exactly when its chunk 0 is.
   * The other ids are read back by `docId` rather than rebuilt from a count, because a batch delete that failed
   * part way leaves gaps. Only ids of the form `docId-chunk-N` are taken.
   *
   * If an older version left a document partially deleted with vector chunk 0 missing, this returns no ids.
   * Any legacy orphaned keyword chunks need manual cleanup.
   */
  private def storedChunkIds(docId: String): Result[Seq[String]] =
    hybridSearcher.vectorStore.get(chunkId(docId, 0)).flatMap {
      case None => Right(Seq.empty[String])
      case Some(_) =>
        val first  = chunkId(docId, 0)
        val prefix = s"$docId-chunk-"
        val filter = Some(MetadataFilter.Equals("docId", docId))

        hybridSearcher.vectorStore.list(RAG.MaxListedChunks, 0, filter).flatMap { records =>
          val others =
            if (records.size < RAG.MaxListedChunks)
              Right(records.map(_.id).filter(id => id.startsWith(prefix) && id.drop(prefix.length).forall(_.isDigit)))
            // ponytail: a document with more chunks than one page falls back to counting, which misses gaps.
            // Page by a cursor once `VectorStore` has one.
            else hybridSearcher.vectorStore.count(filter).map(n => (0 until n.toInt).map(chunkId(docId, _)))
          others.map(ids => first +: ids.filterNot(_ == first))
        }
    }

  private def chunkId(docId: String, index: Int): String = s"$docId-chunk-$index"

  // ========== Graph lifecycle (#2980) ==========

  /**
   * With `withGraphExtraction`, extracts the document's entities and relations into the graph store in place of what
   * an earlier version of it contributed (`MultiDocumentGraphBuilder.replaceDocument`), each element recording the
   * document in its provenance. With entity linking on, the new version is linked against the whole stored graph,
   * read once per document. A document with no text is only taken out of the graph. Without graph extraction this
   * does nothing.
   */
  private def extractGraph(docId: String, text: String): Result[Unit] =
    (graphBuilder, config.graphStore) match {
      case (Some(builder), Some(store)) =>
        graphLock.synchronized {
          def linkAgainst: Result[Option[SourceTrackedGraph]] =
            if (config.graphExtraction.exists(_.enableEntityLinking))
              store.loadAll().map(g => Some(SourceTrackedGraph.fromStamped(g)))
            else Right(None)
          val written =
            if (text.trim.isEmpty) store.removeDocument(docId).map(_ => ())
            else
              linkAgainst
                .flatMap(existing => builder.replaceDocument(text, DocumentSource(docId), existing))
                .map(_ => ())
          // even a failure may have changed the store part way
          invalidateGraph()
          written
        }
      case _ => Right(())
    }

  /**
   * Removes a document from the graph store by provenance (`GraphStore.removeDocument`): what only it contributed is
   * deleted, and shared elements lose it. GraphRAG reads the graph afresh when anything changed. No graph store, or a
   * blank id, changes nothing.
   */
  private def removeFromGraph(docId: String): Result[Unit] =
    config.graphStore match {
      case Some(store) if docId.trim.nonEmpty =>
        graphLock.synchronized {
          val removal = store.removeDocument(docId)
          if (removal.forall(!_.isEmpty)) invalidateGraph()
          removal.map(_ => ())
        }
      case _ => Right(())
    }

  /**
   * Deletes every node and edge of the graph store that records provenance: everything ingest extracted, and anything
   * else written with document provenance. Elements with none, written outside the document lifecycle, are kept, but
   * an edge between them and a deleted node goes with the node.
   */
  private def clearGraph(): Result[Unit] =
    config.graphStore.fold[Result[Unit]](Right(())) { store =>
      graphLock.synchronized {
        // A loop, not recursion through flatMap: a graph may have any number of pages
        @scala.annotation.tailrec
        def scan(
          after: Option[String],
          nodes: Vector[String],
          edges: Vector[Edge]
        ): Result[(Vector[String], Vector[Edge])] =
          store.loadPage(RAG.GraphScanPageSize, after) match {
            case Left(error) => Left(error)
            case Right(page) =>
              val tracked = page.graph.nodes.values.filter(n => DocumentProvenance.isTracked(n.properties)).map(_.id)
              val trackedEdges = page.graph.edges.filter(e => DocumentProvenance.isTracked(e.properties))
              page.next match {
                case None         => Right((nodes ++ tracked, edges ++ trackedEdges))
                case Some(cursor) => scan(Some(cursor), nodes ++ tracked, edges ++ trackedEdges)
              }
          }
        def each[A](items: Seq[A])(f: A => Result[Unit]): Result[Unit] =
          items.foldLeft[Result[Unit]](Right(()))((acc, a) => acc.flatMap(_ => f(a)))
        val cleared = for {
          found <- scan(None, Vector.empty, Vector.empty)
          (nodeIds, edges) = found
          _ <- each(edges.distinctBy(_.key))(e => store.deleteEdge(e.source, e.target, e.relationship))
          _ <- each(nodeIds.distinct)(store.deleteNode)
        } yield ()
        invalidateGraph()
        cleared
      }
    }

  /** Replaces the GraphRAG engine with a fresh one, whose first query reads the graph store again. */
  private def invalidateGraph(): Unit =
    newGraphRAG.foreach(build => graphEngine.set(Some(build())))

  // ========== Query API ==========

  /**
   * Search for relevant chunks.
   *
   * If query transformers are configured, they are applied sequentially
   * to the query before embedding. The transformed query is used for
   * both vector search and keyword search.
   *
   * On a RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] it returns a `ConfigurationError`: it would
   * search every document with no permission filter. Use [[queryWithPermissions]].
   *
   * @param query The search query
   * @param topK Override default topK (optional)
   * @return Ranked search results
   */
  def query(query: String, topK: Option[Int] = None): Result[Seq[RAGSearchResult]] =
    this.query(query, RAGQueryOptions(topK = topK))

  /**
   * Search for relevant chunks, as `query(query, topK)` does, with `options`' metadata filter, minimum vector score
   * and `topK` (#3022). A minimum score can leave fewer than `topK` results, or none.
   *
   * @param query   the search query
   * @param options the filter, minimum score and `topK` of this search
   * @return ranked search results
   */
  def query(query: String, options: RAGQueryOptions): Result[Seq[RAGSearchResult]] = {
    val meter = new QueryMeter
    for {
      _       <- plainQueryAllowed("query", "queryWithPermissions")
      results <- retrieve(query, options, meter)
    } yield {
      RAGTracing.emit(tracer, meter.metrics(results.size).toTraceEvent("query"))
      results
    }
  }

  /** [[query]]'s search, timed by `meter`, emitting nothing. */
  private def retrieve(query: String, options: RAGQueryOptions, meter: QueryMeter): Result[Seq[RAGSearchResult]] =
    for {
      k                <- RAG.validTopK(options.topK.getOrElse(config.topK))
      minScore         <- RAGQueryOptions.validMinScore(options, config.fusionStrategy)
      transformedQuery <- applyQueryTransforms(query, meter)
      queryEmbedding   <- embedQuery(transformedQuery, meter)
      results          <- searchWithStrategy(queryEmbedding, transformedQuery, k, options.filter, minScore, meter)
    } yield results.map(toSearchResult)

  /**
   * Search and generate an answer using LLM.
   *
   * Requires an LLM client to be configured.
   *
   * @param question The question to answer
   * @param topK Override default topK (optional)
   * @param options the completion options for this answer; the config's (`RAGConfig.withCompletionOptions`,
   *                temperature 0.0 by default) unless given, so one pipeline can compare settings per call
   * @param history the conversation so far, oldest first, for a chat: sent to the model between the system prompt and
   *                the message with the contexts and the question. It holds no `SystemMessage` (the pipeline's system
   *                prompt is the only one), or the call is a `ValidationError`. With a
   *                [[RAGConfig.withQuestionCondenser question condenser]] configured and a non-empty history, the
   *                search uses the standalone question the condenser builds; the model still gets `question`.
   * On a RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] it returns a `ConfigurationError`, as
   * [[query]] does: use [[queryWithPermissionsAndAnswer]].
   *
   * @return Answer with supporting contexts
   */
  def queryWithAnswer(
    question: String,
    topK: Option[Int] = None,
    options: CompletionOptions = config.completionOptions,
    history: Seq[Message] = Seq.empty
  ): Result[RAGAnswerResult] =
    queryWithAnswer(question, RAGQueryOptions(topK = topK), options, history)

  /**
   * `queryWithAnswer` with `queryOptions`' filter, minimum score and `topK` (#3022), the config's completion options
   * and no history.
   */
  def queryWithAnswer(question: String, queryOptions: RAGQueryOptions): Result[RAGAnswerResult] =
    queryWithAnswer(question, queryOptions, config.completionOptions, Seq.empty)

  /**
   * Search with `queryOptions`' filter, minimum score and `topK` (#3022), and generate an answer from what is found,
   * as `queryWithAnswer(question, topK, options, history)` does.
   */
  def queryWithAnswer(
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message]
  ): Result[RAGAnswerResult] =
    plainQueryAllowed("queryWithAnswer", "queryWithPermissionsAndAnswer")
      .flatMap(_ => answerFromQuery(question, queryOptions, options, history))

  private def answerFromQuery(
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message]
  ): Result[RAGAnswerResult] =
    answerClient match {
      case None =>
        Left(
          ConfigurationError(
            "LLM client required for answer generation. Use .withLLM(client) when building RAG."
          )
        )
      case Some(client) =>
        val meter = new QueryMeter
        for {
          searchQuestion <- searchQuestion(question, history)
          searchResults  <- retrieve(searchQuestion, queryOptions, meter)
          answer         <- generateAnswer(client, question, history, searchResults, options, queryOptions, meter)
        } yield answer
    }

  /**
   * [[queryWithAnswer]], with the answer streamed as it is generated (#2717): for a chat UI that shows the sources
   * while the answer arrives, over SSE or a WebSocket.
   *
   * In order, on the calling thread: `onContexts` gets the contexts the answer is generated from, once, before the
   * model is called, so the citations can be shown first; `onChunk` gets each [[org.llm4s.llmconnect.model.StreamedChunk StreamedChunk]] of the answer as the
   * provider sends it (through `LLMClient.streamComplete`); and the method returns the whole [[RAGAnswerResult]],
   * as `queryWithAnswer` would, with the usage the provider reported.
   *
   * A failure before the contexts are found (no LLM client, the search, a RAG with a `SearchIndex`, which must use
   * [[queryWithPermissionsAndAnswerStreaming]]) calls neither callback. A failure of the
   * model's call, or an exception `onContexts` throws, is a `Left`, after the chunks already delivered.
   *
   * {{{
   * rag.queryWithAnswerStreaming("What is X?")(
   *   contexts => sendSources(contexts),
   *   chunk    => chunk.content.foreach(sendText)
   * )
   * }}}
   *
   * @param question   the question to answer
   * @param topK       override the default topK
   * @param options    the completion options for this answer; the config's unless given
   * @param history    the conversation so far, as [[queryWithAnswer]] takes it
   * @param onContexts the contexts the answer is generated from, before any chunk
   * @param onChunk    each piece of the answer as it arrives
   * @return the whole answer with its contexts, once the stream has ended
   */
  def queryWithAnswerStreaming(
    question: String,
    topK: Option[Int] = None,
    options: CompletionOptions = config.completionOptions,
    history: Seq[Message] = Seq.empty
  )(onContexts: Seq[RAGSearchResult] => Unit, onChunk: StreamedChunk => Unit): Result[RAGAnswerResult] =
    queryWithAnswerStreaming(question, RAGQueryOptions(topK = topK), options, history)(onContexts, onChunk)

  /**
   * `queryWithAnswerStreaming` with `queryOptions`' filter, minimum score and `topK` (#3022), the config's completion
   * options and no history.
   */
  def queryWithAnswerStreaming(question: String, queryOptions: RAGQueryOptions)(
    onContexts: Seq[RAGSearchResult] => Unit,
    onChunk: StreamedChunk => Unit
  ): Result[RAGAnswerResult] =
    queryWithAnswerStreaming(question, queryOptions, config.completionOptions, Seq.empty)(onContexts, onChunk)

  /**
   * `queryWithAnswerStreaming` with `queryOptions`' filter, minimum score and `topK` (#3022). When nothing is
   * retrieved the model is not called: `onContexts` gets no contexts, `onChunk` the whole of
   * `queryOptions.noContextAnswer` as one chunk, and the result has no usage.
   */
  def queryWithAnswerStreaming(
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message]
  )(onContexts: Seq[RAGSearchResult] => Unit, onChunk: StreamedChunk => Unit): Result[RAGAnswerResult] =
    plainQueryAllowed("queryWithAnswerStreaming", "queryWithPermissionsAndAnswerStreaming").flatMap { _ =>
      streamAnswerFromQuery(question, queryOptions, options, history, onContexts, onChunk)
    }

  private def streamAnswerFromQuery(
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message],
    onContexts: Seq[RAGSearchResult] => Unit,
    onChunk: StreamedChunk => Unit
  ): Result[RAGAnswerResult] =
    answerClient match {
      case None =>
        Left(
          ConfigurationError(
            "LLM client required for answer generation. Use .withLLM(client) when building RAG."
          )
        )
      case Some(client) =>
        val meter = new QueryMeter
        for {
          searchQuestion <- searchQuestion(question, history)
          searchResults  <- retrieve(searchQuestion, queryOptions, meter)
          answer <-
            streamAnswer(client, question, history, searchResults, options, queryOptions, onContexts, onChunk, meter)
        } yield answer
    }

  /**
   * Query through GraphRAG in the mode `GraphRAG.route` selects: Global for a broad question or one that names no
   * entity of the graph, Local when a whole word of the question matches a node. By default the router never selects
   * Hybrid, so this runs no vector retrieval; for Hybrid, call `queryWithGraphRAGMode(question, GraphRAGMode.Hybrid)`,
   * or set `GraphRAGConfig.routeToHybrid` to have every question that is not broad run Hybrid, at the cost of a query
   * embedding and a vector search each (#3336).
   */
  def queryWithGraphRAG(question: String, topK: Option[Int] = None): Result[GraphRAGAnswer] =
    graphRAG match {
      case None =>
        Left(
          ConfigurationError(
            "GraphRAG not configured. Use .withGraphStore(graphStore) and .withLLM(client) when building RAG."
          )
        )
      case Some(engine) =>
        for {
          // Checked before routing, so a refused query never reaches the model
          _      <- graphRAGAllowed
          routed <- engine.route(question, vectorSearchAvailable = true)
          answer <- queryWithGraphRAGMode(question, routed, topK)
        } yield answer
    }

  /**
   * Detects the graph's communities and summarises every one not yet summarised, so no GraphRAG query waits for
   * summaries: run it at ingest time, after the graph is written. It resumes after a failure, and reuses the
   * summaries in `GraphRAGConfig.summaryStore` (#2981).
   *
   * @param forceRefresh Reload the graph first, as after writing to it; unchanged communities keep their summaries
   */
  def summarizeGraphCommunities(forceRefresh: Boolean = false): Result[GraphCommunityHierarchy] =
    graphRAG match {
      case None =>
        Left(
          ConfigurationError(
            "GraphRAG not configured. Use .withGraphStore(graphStore) and .withLLM(client) when building RAG."
          )
        )
      case Some(engine) => graphRAGAllowed.flatMap(_ => engine.summarizeCommunities(forceRefresh))
    }

  /**
   * Query GraphRAG in a specific mode.
   */
  def queryWithGraphRAGMode(question: String, mode: GraphRAGMode, topK: Option[Int] = None): Result[GraphRAGAnswer] =
    graphRAG match {
      case None =>
        Left(
          ConfigurationError(
            "GraphRAG not configured. Use .withGraphStore(graphStore) and .withLLM(client) when building RAG."
          )
        )
      case Some(engine) =>
        graphRAGAllowed.flatMap(_ => graphRAGSearch(engine, question, mode, topK))
    }

  /**
   * Every GraphRAG mode reads the whole graph and every community summary, with no principal or collection, and
   * Hybrid's vector half is a plain search; so a RAG with a `SearchIndex` refuses all three (#2964).
   */
  private def graphRAGAllowed: Result[Unit] =
    plainQueryAllowed("GraphRAG", "queryWithPermissionsAndAnswer")

  private def graphRAGSearch(
    engine: GraphRAG,
    question: String,
    mode: GraphRAGMode,
    topK: Option[Int]
  ): Result[GraphRAGAnswer] =
    mode match {
      case GraphRAGMode.Global =>
        engine.globalSearch(question, config.graphRAGConfig.globalTopCommunities).map { res =>
          GraphRAGAnswer(
            query = question,
            mode = GraphRAGMode.Global,
            answer = res.answer,
            communityIds = res.rankedCommunities.map(_._1.id),
            nodeIds = Seq.empty
          )
        }
      case GraphRAGMode.Local =>
        engine.localSearch(question, config.graphRAGConfig.localTraversalDepth).map { res =>
          GraphRAGAnswer(
            query = question,
            mode = GraphRAGMode.Local,
            answer = res.answer,
            communityIds = res.supportingCommunities.map(_.id),
            nodeIds = res.visitedNodeIds
          )
        }
      case GraphRAGMode.Hybrid =>
        // The vector half searches as `query` does, with the configured query transformers applied (#3022); the
        // graph half and the answer get the question as asked
        val meter = new QueryMeter
        for {
          k                <- RAG.validTopK(topK.getOrElse(config.topK))
          transformedQuery <- applyQueryTransforms(question, meter)
          queryEmbedding   <- embedQuery(transformedQuery, meter)
          vectorResults    <- searchWithStrategy(queryEmbedding, transformedQuery, k, None, None, meter)
          hybrid           <- engine.hybridSearch(question, vectorResults, config.graphRAGConfig.localTraversalDepth)
        } yield GraphRAGAnswer(
          query = question,
          mode = GraphRAGMode.Hybrid,
          answer = hybrid.answer,
          communityIds = hybrid.communities.map(_.id),
          nodeIds = hybrid.hits.map(_.node.id)
        )
    }

  /** Check if GraphRAG is available for this pipeline. */
  def hasGraphRAG: Boolean = graphRAG.isDefined

  /**
   * Makes GraphRAG read the graph store afresh (#2980). GraphRAG caches the graph and its communities on the first
   * query; this pipeline's own changes to the graph (graph extraction at ingest, [[deleteDocument]], sync's deletions,
   * [[clear]]) already drop that cache, so call this after writing to the graph store some other way. The next
   * GraphRAG query then reloads the graph and detects and summarises its communities again.
   *
   * @return a `ConfigurationError` when GraphRAG is not configured
   */
  def refreshGraph(): Result[Unit] =
    if (newGraphRAG.isEmpty)
      Left(
        ConfigurationError(
          "GraphRAG not configured. Use .withGraphStore(graphStore) and .withLLM(client) when building RAG."
        )
      )
    else Right(invalidateGraph())

  // ========== Permission-Aware API ==========

  /** Access the permission-based search index (if configured) */
  def searchIndex: Option[SearchIndex] = config.searchIndex

  /** Check if permission-based search is available */
  def hasPermissions: Boolean = config.searchIndex.isDefined

  /**
   * Search with permission filtering.
   *
   * Requires a SearchIndex to be configured via .withSearchIndex().
   * Results are filtered based on user authorization:
   * - Collection-level: Only search collections the user can access
   * - Document-level: Only return documents the user can read
   *
   * The search runs as [[query]] does, inside those permissions: the configured query transformers, then the
   * fusion strategy - vector search ([[org.llm4s.rag.permissions.SearchIndex.query SearchIndex.query]]), keyword
   * search ([[org.llm4s.rag.permissions.SearchIndex.keywordQuery SearchIndex.keywordQuery]]) or both, fused - then
   * the reranker, if one is configured. An index with no keyword search fails a hybrid or keyword-only query rather
   * than fall back to vector search; configure `.vectorOnly` to query it.
   *
   * @param auth User authorization context with principal IDs
   * @param collectionPattern Pattern to filter collections (e.g., "confluence" for all descendants)
   * @param queryText The search query
   * @param topK Maximum number of results (defaults to config.topK)
   * @return Permission-filtered search results
   */
  def queryWithPermissions(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Option[Int] = None
  ): Result[Seq[RAGSearchResult]] =
    queryWithPermissions(auth, collectionPattern, queryText, RAGQueryOptions(topK = topK))

  /**
   * Search with permission filtering, as `queryWithPermissions(auth, collectionPattern, queryText, topK)` does, with
   * `options`' metadata filter (passed to the index as `additionalFilter`, on top of the permission filter), minimum
   * vector score and `topK` (#3022).
   */
  def queryWithPermissions(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    options: RAGQueryOptions
  ): Result[Seq[RAGSearchResult]] = {
    val meter = new QueryMeter
    retrieveWithPermissions(auth, collectionPattern, queryText, options, meter).map { results =>
      RAGTracing.emit(tracer, meter.metrics(results.size).toTraceEvent("query"))
      results
    }
  }

  /** [[queryWithPermissions]]'s search, timed by `meter`, emitting nothing. */
  private def retrieveWithPermissions(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    options: RAGQueryOptions,
    meter: QueryMeter
  ): Result[Seq[RAGSearchResult]] =
    config.searchIndex match {
      case None =>
        Left(
          ConfigurationError(
            "SearchIndex required for permission-aware queries. Use .withSearchIndex(index) when building RAG."
          )
        )
      case Some(index) =>
        // As HybridSearcher.searchWithReranking: with a reranker, at least rerankTopK candidates for it to order,
        // and never fewer than topK (#3003)
        for {
          k        <- RAG.validTopK(options.topK.getOrElse(config.topK))
          minScore <- RAGQueryOptions.validMinScore(options, config.fusionStrategy)
          candidates = if (reranker.isDefined) math.max(config.rerankTopK, k) else k
          transformedQuery <- applyQueryTransforms(queryText, meter)
          fused <- meter.search(
            permissionSearch(index, auth, collectionPattern, transformedQuery, candidates, options.filter, meter)
          )
          results <- rerankOrTake(transformedQuery, fused, k, minScore, meter)
        } yield results.map(toSearchResult)
    }

  /**
   * The candidates at or above `minScore` (#3022), reranked to `k`, or the first `k` of them without a reranker. With
   * none left the reranker is not called.
   */
  private def rerankOrTake(
    queryText: String,
    fused: Seq[HybridSearchResult],
    k: Int,
    minScore: Option[Double],
    meter: QueryMeter
  ): Result[Seq[HybridSearchResult]] = {
    meter.retrieved(fused.size)
    val candidates = RAGQueryOptions.aboveMinimum(fused, minScore)(_.vectorScore)
    reranker match {
      case Some(r) if candidates.nonEmpty =>
        meter.rerank(
          r.rerank(RerankRequest(queryText, candidates.map(_.content), Some(k)))
            .flatMap(response => RerankMapping.applyRerank(candidates, response.results))
        )
      case _ => Right(candidates.take(k))
    }
  }

  /**
   * One permission-filtered search under the configured fusion strategy. The fused strategies fetch twice `topK`
   * from each channel, as `HybridSearcher` does.
   */
  private def permissionSearch(
    index: SearchIndex,
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Int,
    filter: Option[MetadataFilter],
    meter: QueryMeter
  ): Result[Seq[HybridSearchResult]] = {
    def vector(n: Int): Result[Seq[ScoredRecord]] =
      embedQuery(queryText, meter).flatMap(embedding => index.query(auth, collectionPattern, embedding, n, filter))
    def keyword(n: Int): Result[Seq[KeywordSearchResult]] =
      index.keywordQuery(auth, collectionPattern, queryText, n, filter)

    config.fusionStrategy match {
      case FusionStrategy.VectorOnly =>
        vector(topK).map(HybridFusion.fuse(FusionStrategy.VectorOnly, _, Seq.empty, topK))
      case FusionStrategy.KeywordOnly =>
        keyword(topK).map(HybridFusion.fuse(FusionStrategy.KeywordOnly, Seq.empty, _, topK))
      case fused =>
        // The keyword leg first: an index without keyword search fails, as a configuration error, before embedding.
        // Any other failure of one leg is handled by the configured LegFailurePolicy (#2995).
        keyword(HybridFusion.candidates(topK)) match {
          case Left(e: ConfigurationError) => Left(e)
          case keywordResults =>
            HybridLegs
              .combine(vector(HybridFusion.candidates(topK)), keywordResults, config.legFailurePolicy)
              .map { case (vectorResults, keywordResults) =>
                HybridFusion.fuse(fused, vectorResults, keywordResults, topK)
              }
        }
    }
  }

  /**
   * A RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] ingests only through [[ingestWithPermissions]].
   *
   * The plain ingest API writes no collection, so a permission query could never return what it wrote; with a
   * `PgSearchIndex` it would write rows with a `NULL` collection into the same table. Routing such writes to a default
   * collection instead was rejected: `PgSchemaManager`'s default collection is public, so a document ingested
   * without naming its readers would become readable by every principal.
   */
  /**
   * A RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] searches only through the permission API.
   *
   * With a `PgSearchIndex` the plain search reads the index's own table with no collection or `readable_by` filter,
   * so it would return every principal's documents to any caller.
   */
  private def plainQueryAllowed(operation: String, instead: String): Result[Unit] =
    config.searchIndex match {
      case None => Right(())
      case Some(_) =>
        Left(
          ConfigurationError(
            s"$operation is not available on a RAG built with .withSearchIndex: it would search every document " +
              s"with no permission filter. Use $instead(auth, collectionPattern, ...) instead."
          )
        )
    }

  private def plainIngestAllowed(operation: String): Result[Unit] =
    config.searchIndex match {
      case None => Right(())
      case Some(_) =>
        Left(
          ConfigurationError(
            s"$operation is not available on a RAG built with .withSearchIndex: documents it ingested would belong " +
              "to no collection, so queryWithPermissions could never return them. Ingest with " +
              "ingestWithPermissions(collectionPath, documentId, content, ...) or ingestChunksWithPermissions instead. " +
              "deleteDocument still " +
              "deletes a document from every collection."
          )
        )
    }

  /**
   * Search with permissions and generate an answer using LLM.
   *
   * Requires both a SearchIndex and LLM client to be configured.
   *
   * @param auth User authorization context
   * @param collectionPattern Pattern to filter collections
   * @param question The question to answer
   * @param topK Maximum number of results
   * @param options the completion options for this answer; the config's (`RAGConfig.withCompletionOptions`,
   *                temperature 0.0 by default) unless given
   * @param history the conversation so far, as [[queryWithAnswer]] takes it
   * @return Answer with permission-filtered supporting contexts
   */
  def queryWithPermissionsAndAnswer(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    topK: Option[Int] = None,
    options: CompletionOptions = config.completionOptions,
    history: Seq[Message] = Seq.empty
  ): Result[RAGAnswerResult] =
    queryWithPermissionsAndAnswer(auth, collectionPattern, question, RAGQueryOptions(topK = topK), options, history)

  /**
   * `queryWithPermissionsAndAnswer` with `queryOptions`' filter, minimum score and `topK` (#3022), the config's
   * completion options and no history.
   */
  def queryWithPermissionsAndAnswer(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    queryOptions: RAGQueryOptions
  ): Result[RAGAnswerResult] =
    queryWithPermissionsAndAnswer(auth, collectionPattern, question, queryOptions, config.completionOptions, Seq.empty)

  /**
   * Search with permissions and `queryOptions`' filter, minimum score and `topK` (#3022), and generate an answer, as
   * `queryWithPermissionsAndAnswer(auth, collectionPattern, question, topK, options, history)` does.
   */
  def queryWithPermissionsAndAnswer(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message]
  ): Result[RAGAnswerResult] =
    answerClient match {
      case None =>
        Left(
          ConfigurationError(
            "LLM client required for answer generation. Use .withLLM(client) when building RAG."
          )
        )
      case Some(client) =>
        val meter = new QueryMeter
        for {
          searchQuestion <- searchQuestion(question, history)
          searchResults  <- retrieveWithPermissions(auth, collectionPattern, searchQuestion, queryOptions, meter)
          answer         <- generateAnswer(client, question, history, searchResults, options, queryOptions, meter)
        } yield answer
    }

  /**
   * [[queryWithPermissionsAndAnswer]], with the answer streamed as [[queryWithAnswerStreaming]] streams it: the
   * permission-filtered contexts to `onContexts` first, then each chunk of the answer to `onChunk`, then the whole
   * answer returned.
   *
   * @param auth              user authorization context
   * @param collectionPattern pattern to filter collections
   * @param question          the question to answer
   * @param topK              maximum number of results
   * @param options           the completion options for this answer; the config's unless given
   * @param history           the conversation so far, as [[queryWithAnswer]] takes it
   * @param onContexts        the permission-filtered contexts the answer is generated from, before any chunk
   * @param onChunk           each piece of the answer as it arrives
   * @return the whole answer with its contexts, once the stream has ended
   */
  def queryWithPermissionsAndAnswerStreaming(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    topK: Option[Int] = None,
    options: CompletionOptions = config.completionOptions,
    history: Seq[Message] = Seq.empty
  )(onContexts: Seq[RAGSearchResult] => Unit, onChunk: StreamedChunk => Unit): Result[RAGAnswerResult] =
    queryWithPermissionsAndAnswerStreaming(
      auth,
      collectionPattern,
      question,
      RAGQueryOptions(topK = topK),
      options,
      history
    )(onContexts, onChunk)

  /**
   * `queryWithPermissionsAndAnswerStreaming` with `queryOptions`' filter, minimum score and `topK` (#3022), the
   * config's completion options and no history.
   */
  def queryWithPermissionsAndAnswerStreaming(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    queryOptions: RAGQueryOptions
  )(onContexts: Seq[RAGSearchResult] => Unit, onChunk: StreamedChunk => Unit): Result[RAGAnswerResult] =
    queryWithPermissionsAndAnswerStreaming(
      auth,
      collectionPattern,
      question,
      queryOptions,
      config.completionOptions,
      Seq.empty
    )(onContexts, onChunk)

  /**
   * `queryWithPermissionsAndAnswerStreaming` with `queryOptions`' filter, minimum score and `topK` (#3022); with
   * nothing retrieved, the model is not called, as for `queryWithAnswerStreaming`.
   */
  def queryWithPermissionsAndAnswerStreaming(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    queryOptions: RAGQueryOptions,
    options: CompletionOptions,
    history: Seq[Message]
  )(onContexts: Seq[RAGSearchResult] => Unit, onChunk: StreamedChunk => Unit): Result[RAGAnswerResult] =
    answerClient match {
      case None =>
        Left(
          ConfigurationError(
            "LLM client required for answer generation. Use .withLLM(client) when building RAG."
          )
        )
      case Some(client) =>
        val meter = new QueryMeter
        for {
          searchQuestion <- searchQuestion(question, history)
          searchResults  <- retrieveWithPermissions(auth, collectionPattern, searchQuestion, queryOptions, meter)
          answer <-
            streamAnswer(client, question, history, searchResults, options, queryOptions, onContexts, onChunk, meter)
        } yield answer
    }

  /**
   * Ingest a document into a specific collection with permission control.
   *
   * Requires a SearchIndex to be configured via .withSearchIndex().
   *
   * Ingesting a document again replaces it in that collection: its old chunks are deleted, whatever their number or
   * permissions. A copy in another collection is kept; [[moveWithPermissions]] deletes it.
   *
   * @param collectionPath Target collection (must be a leaf collection)
   * @param documentId Unique document identifier
   * @param content Document text content
   * @param metadata Additional document metadata
   * @param readableBy Principal IDs that can read this document (empty = inherit from collection)
   * @return Number of chunks indexed
   */
  def ingestWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int] =
    permissionIndex.flatMap { index =>
      indexWithPermissions(index, collectionPath, documentId, chunk(content), metadata, readableBy, move = false)
        .map(_.size)
    }

  /**
   * [[ingestWithPermissions]], deleting the document from every other collection: a move, for a document whose
   * collection changed (`SearchIndex.moveDocument`). Re-ingesting into the same collection replaces the document
   * there either way; `ingestWithPermissions` into another collection keeps the old copy, so a document moved to a
   * more restricted collection stays readable where it was.
   *
   * @return Number of chunks indexed
   */
  def moveWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int] =
    permissionIndex.flatMap { index =>
      indexWithPermissions(index, collectionPath, documentId, chunk(content), metadata, readableBy, move = true)
        .map(_.size)
    }

  /**
   * [[ingestWithPermissions]] with the document's visibility said explicitly (#3350): `Visibility.Public` for anyone
   * who may query the collection (what an empty `readableBy` set means), `Visibility.Nobody` for no one but an admin,
   * or a `Visibility.restricted` set, which is never empty. A `readableBy` set built from a lookup that found no
   * principal is empty, and so readable by everyone the collection admits; a `Visibility` cannot be.
   */
  def ingestWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    readableBy: Visibility
  ): Result[Int] =
    ingestWithPermissions(collectionPath, documentId, content, metadata, readableBy.principals)

  /**
   * [[moveWithPermissions]] with the document's visibility said explicitly, as the
   * [[org.llm4s.rag.permissions.Visibility]] form of [[ingestWithPermissions]].
   */
  def moveWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    readableBy: Visibility
  ): Result[Int] =
    moveWithPermissions(collectionPath, documentId, content, metadata, readableBy.principals)

  /**
   * Ingest an already chunked document into a collection with permission control: [[ingestChunks]] for a `RAG` built
   * with `.withSearchIndex`. Each chunk's [[org.llm4s.chunking.ChunkMetadata ChunkMetadata]] is stored in its record's
   * metadata next to the document's `metadata`.
   *
   * @param collectionPath target collection (must be a leaf collection)
   * @param documentId     unique document identifier
   * @param chunks         the document's chunks, whose indices must run `0, 1, 2, ...` in order
   * @param metadata       additional document metadata
   * @param readableBy     principal IDs that can read this document (empty = inherit from collection)
   * @return the chunks as indexed, with the ids the `SearchIndex` stored them under, in chunk order; a
   *         `ValidationError` if the chunk indices are not `0, 1, 2, ...`
   */
  def ingestChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[IndexedChunk]] =
    indexChunksWithPermissions(collectionPath, documentId, chunks, metadata, readableBy, move = false)

  /**
   * [[ingestChunksWithPermissions]], deleting the document from every other collection: [[moveWithPermissions]] for a
   * document the caller chunked. The chunks are embedded first, so a failure there leaves the old copy as it was.
   *
   * @return the chunks as indexed, as [[ingestChunksWithPermissions]] returns them; a `ValidationError` if the chunk
   *         indices are not `0, 1, 2, ...`
   */
  def moveChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[IndexedChunk]] =
    indexChunksWithPermissions(collectionPath, documentId, chunks, metadata, readableBy, move = true)

  /**
   * [[moveChunksWithPermissions]] with the document's visibility said explicitly, as the
   * [[org.llm4s.rag.permissions.Visibility]] form of [[ingestWithPermissions]].
   */
  def moveChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String],
    readableBy: Visibility
  ): Result[Seq[IndexedChunk]] =
    moveChunksWithPermissions(collectionPath, documentId, chunks, metadata, readableBy.principals)

  private def indexChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    move: Boolean
  ): Result[Seq[IndexedChunk]] =
    for {
      index   <- permissionIndex
      _       <- RAG.sequentialIndices(chunks)
      indexed <- indexWithPermissions(index, collectionPath, documentId, chunks, metadata, readableBy, move)
    } yield indexed

  private def permissionIndex: Result[SearchIndex] =
    config.searchIndex.toRight(
      ConfigurationError(
        "SearchIndex required for permission-aware ingestion. Use .withSearchIndex(index) when building RAG."
      )
    )

  private def indexWithPermissions(
    index: SearchIndex,
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    move: Boolean
  ): Result[Seq[IndexedChunk]] =
    for {
      embeddings <- if (chunks.isEmpty) Right(Seq.empty[Array[Float]]) else embedBatch(chunks.map(_.content))
      chunksWithEmbeddings = chunks.zip(embeddings).map { case (chunk, embedding) =>
        ChunkWithEmbedding(
          content = chunk.content,
          embedding = embedding,
          chunkIndex = chunk.index,
          metadata = ChunkMetadata.toRecordMetadata(chunk.metadata)
        )
      }
      ids <-
        if (move) index.moveDocument(collectionPath, documentId, chunksWithEmbeddings, metadata, readableBy)
        else index.ingest(collectionPath, documentId, chunksWithEmbeddings, metadata, readableBy)
      _ <-
        if (ids.size == chunks.size) Right(())
        else
          Left(
            ProcessingError(
              "rag-ingest-permissions",
              s"SearchIndex.ingest returned ${ids.size} chunk ids for the ${chunks.size} chunks of $documentId"
            )
          )
    } yield chunks.zip(ids).map { case (chunk, id) => IndexedChunk(id, chunk.index, chunk.content) }

  /**
   * Delete a document from a collection.
   *
   * @param collectionPath The collection containing the document
   * @param documentId The document identifier
   * @return Number of chunks deleted
   */
  def deleteFromCollection(collectionPath: CollectionPath, documentId: String): Result[Long] =
    config.searchIndex match {
      case None =>
        Left(
          ConfigurationError(
            "SearchIndex required for permission-aware deletion. Use .withSearchIndex(index) when building RAG."
          )
        )
      case Some(index) =>
        index.deleteDocument(collectionPath, documentId)
    }

  // ========== Statistics API ==========

  /**
   * Number of documents the store holds, read from the store (#3022): what an earlier run of a persistent store
   * indexed counts too. A document counts once, however many chunks it has; one re-ingested with no chunks does not
   * count. A store that cannot be read counts 0, logged at WARN: [[stats]] returns the error instead. On a RAG with a
   * [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] it is 0, as [[stats]] is refused there (#3014): use
   * `searchIndex.stats(collectionPath)`.
   */
  def documentCount: Int = countOrZero("documentCount")(_.documentCount)

  /**
   * Number of chunks the store holds, read from the store (#3022): a re-ingest replaces a document's chunks. As
   * [[documentCount]], 0 for a store that cannot be read (logged at WARN) and on a RAG with a `SearchIndex`.
   */
  def chunkCount: Int = countOrZero("chunkCount")(_.chunkCount)

  private def countOrZero(name: String)(count: RAGStats => Int): Int =
    if (config.searchIndex.isDefined) 0
    else
      stats.fold(
        { error =>
          RAG.logger.warn(s"RAG.$name: the store could not be read, counting 0: ${error.message}")
          0
        },
        count
      )

  /**
   * The store's statistics, read from the store (#3022), so they count what an earlier run of a persistent store
   * indexed: `documentCount`, the documents this pipeline indexed (each one's chunk 0); `chunkCount`, their chunks;
   * `vectorCount`, every record in the vector store, including any written there other than through this pipeline.
   * On a RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] it is a `ConfigurationError` (#3014).
   */
  def stats: Result[RAGStats] =
    for {
      // on a permissioned RAG the shared table's totals would count every collection's chunks for any caller (#3014)
      _ <- config.searchIndex.fold[Result[Unit]](Right(()))(_ =>
        Left(
          ConfigurationError(
            "stats is not available on a RAG built with .withSearchIndex: the store's totals count every " +
              "collection's chunks, whoever asks. Use searchIndex.stats(collectionPath) instead."
          )
        )
      )
      store = hybridSearcher.vectorStore
      chunks      <- store.count(Some(RAG.ChunkRecords))
      documents   <- store.count(Some(RAG.FirstChunkRecords))
      vectorCount <- store.count()
    } yield RAGStats(
      documentCount = RAG.clampToInt(documents),
      chunkCount = RAG.clampToInt(chunks),
      vectorCount = vectorCount
    )

  /**
   * Index every chunk the vector store holds into the keyword index, from the content and metadata stored with it
   * (#4419). This is how a keyword index kept in memory beside a durable vector store (pgvector without `withPgHybrid`,
   * or a store passed to `RAGConfig.withVectorStore` with no keyword index) gets its keywords back after a restart,
   * without re-ingesting. Returns how many chunks the keyword index now holds from the vector store.
   *
   * Run it before the pipeline serves or ingests, with no other process writing to the vector store. It reads a page,
   * then writes it: a chunk deleted or re-ingested in between has its old text put back in the keyword index, where
   * nothing removes it later.
   *
   *  - Each chunk replaces its own entry; one whose entry is already identical is left alone, so running it again is
   *    quick. An entry for a chunk the vector store no longer holds stays in the keyword index.
   *  - The vector store is read with `VectorStore.foreachPage`: by cursor on the stores in llm4s, so it reads all of a
   *    large store, no page costing more than the one before. Another store is read by `list` offset, which a store that caps how
   *    far `list` reads cannot finish; such a pipeline needs a keyword index kept beside the vectors instead
   *    (`withKeywordIndex`, `keywordIndexPath`).
   *  - A failure stops it, with the pages before it indexed, and is returned as a `ProcessingError` that says how far
   *    it got; running it again starts over, skipping what is already indexed.
   *
   * Not available on a RAG built with `.withSearchIndex`, which searches its own index and has no separate keyword
   * index to rebuild.
   */
  def rebuildKeywordIndex(): Result[Long] =
    config.searchIndex match {
      case Some(_) =>
        Left(
          ConfigurationError(
            "rebuildKeywordIndex is not available on a RAG built with .withSearchIndex: its searches read the " +
              "search index's own keyword data, which ingestWithPermissions keeps up to date."
          )
        )
      case None =>
        RAG.copyToKeywordIndex(hybridSearcher.vectorStore, hybridSearcher.keywordIndex, RAG.RebuildPageSize)
    }

  // ========== Lifecycle API ==========

  /**
   * Clear all indexed data, and the document registry with it, so that the next [[sync]] indexes every document again.
   *
   * On a RAG with a [[org.llm4s.rag.permissions.SearchIndex SearchIndex]] it returns a `ConfigurationError` and
   * deletes nothing: with a `PgSearchIndex` the pipeline's vector store is the index's own table, so clearing it
   * would delete every collection's documents, outside the permission API. Clear a collection with
   * `searchIndex.clearCollection(path)`, delete a document everywhere with [[deleteDocument]], or reset the whole
   * index with `searchIndex.dropSchema()` and `initializeSchema()`.
   *
   * With a graph store it also deletes every graph element that records document provenance, as ingest's graph
   * extraction writes them (#2980); elements written without provenance are kept.
   */
  def clear(): Result[Unit] =
    config.searchIndex match {
      case Some(_) =>
        Left(
          ConfigurationError(
            "clear is not available on a RAG built with .withSearchIndex: it would delete every collection's " +
              "documents, bypassing the permission API. Use searchIndex.clearCollection(collectionPath) for one " +
              "collection, deleteDocument(docId) for one document, or searchIndex.dropSchema() then " +
              "initializeSchema() to reset the whole index."
          )
        )
      // the registry first, as refresh does: left behind, it makes the next sync find every document unchanged (#3914)
      case None => registry.clear().flatMap(_ => clearStores())
    }

  private def clearStores(): Result[Unit] =
    for {
      _ <- hybridSearcher.vectorStore.clear()
      _ <- hybridSearcher.keywordIndex.clear()
      _ <- clearGraph()
    } yield ()

  /**
   * Close resources: the stores this pipeline built from its storage settings, and the reranker's HTTP client. A store
   * passed to `RAGConfig.withVectorStore` or `withKeywordIndex` is the caller's, and stays open (#3023); so does
   * every loader, the caller's too.
   */
  override def close(): Unit = {
    closeOwnedStores()
    // the reranker holds an HTTP client too (#3008)
    reranker.foreach(r => scala.util.Try(r.close()))
  }

  // ========== Private Implementation ==========

  /**
   * Apply configured query transforms sequentially.
   * Returns the original query unchanged if no transforms are configured.
   */
  private def applyQueryTransforms(query: String, meter: QueryMeter): Result[String] =
    if (queryTransformers.isEmpty) Right(query)
    else meter.rewrite(QueryTransformer.applyChain(query, queryTransformers))

  private def indexChunks(
    docId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String]
  ): Result[Seq[IndexedChunk]] = {
    // Replace, don't merge (#1318): the stores upsert by chunk id, so a document that now has fewer
    // chunks would otherwise keep its old tail and keep matching queries. Embed, read the previous
    // version, write the new chunks over it, then remove its tail. Nothing is deleted before the write,
    // and the two stores share no transaction, so a write that fails part way is rolled back to the
    // previous version. An empty chunk list still replaces: a document that became empty must not
    // leave its old chunks behind.
    val newIds = chunks.map(chunk => chunkId(docId, chunk.index))

    for {
      _          <- plainIngestAllowed("ingest")
      embeddings <- if (chunks.isEmpty) Right(Seq.empty[Array[Float]]) else embedBatch(chunks.map(_.content))
      previous   <- storedVersion(docId)
      recordMetadata = chunks.map { chunk =>
        metadata ++ ChunkMetadata.toRecordMetadata(chunk.metadata) + ("docId" -> docId) +
          ("chunkIndex"                                                       -> chunk.index.toString)
      }
      vectorRecords = chunks.zip(embeddings).zip(recordMetadata).map { case ((chunk, embedding), meta) =>
        VectorRecord(
          id = chunkId(docId, chunk.index),
          embedding = embedding,
          content = Some(chunk.content),
          metadata = meta
        )
      }
      keywordDocs = chunks.zip(recordMetadata).map { case (chunk, meta) =>
        KeywordDocument(id = chunkId(docId, chunk.index), content = chunk.content, metadata = meta)
      }
      _ <- replaceVersion(docId, previous, vectorRecords, keywordDocs, newIds)
    } yield chunks.zip(newIds).map { case (chunk, id) => IndexedChunk(id, chunk.index, chunk.content) }
  }

  /**
   * What the stores hold for `docId` before it is re-ingested, kept so a failed write can be undone.
   *
   * A document is stored exactly when its chunk 0 is: one lookup by id is all a document that was never
   * indexed costs, rather than a scan of the store by prefix. Only a document that is stored has its ids
   * listed, by `docId`, and read back.
   */
  private def storedVersion(docId: String): Result[RAG.StoredVersion] =
    storedChunkIds(docId).flatMap { ids =>
      if (ids.isEmpty) Right(RAG.StoredVersion.empty)
      else
        for {
          vectors  <- hybridSearcher.vectorStore.getBatch(ids)
          keywords <- org.llm4s.types.Result.traverse(ids.toList)(hybridSearcher.keywordIndex.get)
        } yield RAG.StoredVersion(vectors, keywords.flatten)
    }

  /**
   * Write a document's new chunks over `previous`, then remove the previous version's tail, in both
   * stores. Each step comes with the one that undoes it. When a step fails, its own undo runs first,
   * then the undos of the steps before it, newest first, so both stores go back to `previous` rather
   * than describing different versions.
   *
   * The failing step is undone too because a failure does not mean nothing was written: an
   * HTTP-backed store (Qdrant's `wait=true` upsert, say) can commit a batch and lose the response,
   * and a store without transactions can apply part of one. Every undo is therefore idempotent and
   * correct whatever its step did - nothing, part or all of it: it deletes the ids the step could
   * have added and rewrites the `previous` entries the step could have overwritten or deleted.
   *
   * The guarantee is best-effort: undoing writes to the same stores. If an undo fails as well - the
   * stores are likely still failing - the document may mix versions until it is next ingested; that
   * is logged at ERROR and the returned error names both the original failure and the undo failures.
   * Otherwise the step's own error is returned unchanged.
   */
  private def replaceVersion(
    docId: String,
    previous: RAG.StoredVersion,
    vectorRecords: Seq[VectorRecord],
    keywordDocs: Seq[KeywordDocument],
    newIds: Seq[String]
  ): Result[Unit] = {
    val vectors  = hybridSearcher.vectorStore
    val keywords = hybridSearcher.keywordIndex
    val added    = newIds.filterNot(previous.ids.contains)
    val stale    = (previous.ids -- newIds).toSeq

    def unless(skip: Boolean)(op: => Result[Unit]): Result[Unit] = if (skip) Right(()) else op

    val steps: List[(() => Result[Unit], () => Result[Unit])] = List(
      (
        () => unless(vectorRecords.isEmpty)(vectors.upsertBatch(vectorRecords)),
        () =>
          unless(added.isEmpty)(vectors.deleteBatch(added))
            .flatMap(_ => unless(previous.vectors.isEmpty)(vectors.upsertBatch(previous.vectors)))
      ),
      (
        () => unless(keywordDocs.isEmpty)(keywords.indexBatch(keywordDocs)),
        () =>
          unless(added.isEmpty)(keywords.deleteBatch(added))
            .flatMap(_ => unless(previous.keywords.isEmpty)(keywords.indexBatch(previous.keywords)))
      ),
      (
        () => unless(stale.isEmpty)(keywords.deleteBatch(stale)),
        () => {
          val tail = previous.keywords.filter(doc => stale.contains(doc.id))
          unless(tail.isEmpty)(keywords.indexBatch(tail))
        }
      ),
      (
        () => unless(stale.isEmpty)(vectors.deleteBatch(stale)),
        () => {
          val tail = previous.vectors.filter(record => stale.contains(record.id))
          unless(tail.isEmpty)(vectors.upsertBatch(tail))
        }
      )
    )

    @scala.annotation.tailrec
    def run(remaining: List[(() => Result[Unit], () => Result[Unit])], undos: List[() => Result[Unit]]): Result[Unit] =
      remaining match {
        case Nil => Right(())
        case (step, undo) :: rest =>
          step() match {
            case Right(_)    => run(rest, undo :: undos)
            case Left(error) =>
              // The failing step may have applied (a lost response) or partly applied, so its own undo
              // runs first, then the earlier steps', newest first. Each runs even if one before it fails.
              val undoFailures = (undo :: undos).flatMap(undo => undo().left.toOption)
              if (undoFailures.isEmpty) Left(error)
              else {
                val detail =
                  s"re-ingesting '$docId' failed (${error.message}) and its previous version could not be restored " +
                    s"(${undoFailures.map(_.message).mkString("; ")}); its chunks may mix versions until it is ingested again"
                RAG.logger.error(detail.capitalize)
                Left(ProcessingError("ingest", detail))
              }
          }
      }

    run(steps, Nil)
  }

  private def embedQuery(query: String, meter: QueryMeter): Result[Array[Float]] = {
    // A query, not a document: models that embed the two differently need to be told which this is.
    val request = EmbeddingRequest(Seq(query), embeddingModelConfig, InputPurpose.Query)
    meter
      .embedding(tracedEmbeddingClient.embed(request))
      .flatMap { response =>
        response.usage.foreach(u => meter.addEmbeddingTokens(u.totalTokens))
        response.embeddings.headOption
          .toRight(
            EmbeddingError(
              None,
              "Embedding provider returned empty embeddings list",
              ProviderId(embeddingModelConfig.name.asString)
            )
          )
          .map(_.map(_.toFloat).toArray)
      }
  }

  /**
   * Embeds `texts` in requests within `config.embeddingBatching`'s bounds (#3001): a document of thousands of chunks
   * is no longer one request a provider refuses. A request of one text that fails names its chunk.
   */
  private def embedBatch(texts: Seq[String]): Result[Seq[Array[Float]]] =
    config.embeddingBatching.embedAll(texts)(embedRequest) { (error, from, size) =>
      error match {
        case e: EmbeddingError if size == 1 => EmbeddingError(e.code, s"chunk $from: ${e.message}", e.provider)
        case other                          => other
      }
    }

  private def embedRequest(texts: Seq[String]): Result[Seq[Array[Float]]] = {
    val request = EmbeddingRequest(texts, embeddingModelConfig)
    tracedEmbeddingClient.embed(request).flatMap { response =>
      if (response.embeddings.isEmpty) {
        Left(
          EmbeddingError(
            None,
            "Embedding provider returned empty embeddings list",
            ProviderId(embeddingModelConfig.name.asString)
          )
        )
      } else if (response.embeddings.length != texts.length) {
        Left(
          EmbeddingError(
            None,
            s"Embedding provider returned ${response.embeddings.length} ${
                if (response.embeddings.length == 1) "embedding" else "embeddings"
              } for batch of ${texts.length} texts",
            ProviderId(embeddingModelConfig.name.asString)
          )
        )
      } else {
        Right(response.embeddings.map(_.map(_.toFloat).toArray))
      }
    }
  }

  private def searchWithStrategy(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    filter: Option[MetadataFilter],
    minScore: Option[Double],
    meter: QueryMeter
  ): Result[Seq[HybridSearchResult]] =
    // Every public caller checks first, with its own message; this keeps a new caller from searching unfiltered
    plainQueryAllowed("search", "queryWithPermissions").flatMap(_ =>
      plainSearch(queryEmbedding, queryText, topK, filter, minScore, meter)
    )

  /**
   * As `HybridSearcher.searchWithReranking`, in two timed steps: with a reranker, `rerankTopK` candidates, reranked
   * to `topK`; without one, `topK` results. `filter` is applied inside both channels' searches, `minScore` to the
   * fused candidates before the reranker (#3022).
   */
  private def plainSearch(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    filter: Option[MetadataFilter],
    minScore: Option[Double],
    meter: QueryMeter
  ): Result[Seq[HybridSearchResult]] = {
    // the results are picked from `pool`: topK, or the more that diversification picks from (#4643)
    val pool = Diversify.pool(config.diversification, topK)
    // never fewer candidates than the caller asked for: a topK above rerankTopK returned at most rerankTopK (#3003)
    val candidates = if (reranker.isDefined) math.max(config.rerankTopK, pool) else pool
    meter
      .search(hybridSearcher.search(queryEmbedding, queryText, candidates, config.fusionStrategy, filter))
      .flatMap(rerankOrTake(queryText, _, pool, minScore, meter))
      .flatMap(diversified(_, topK))
  }

  /** `topK` of `ranked`, as the configured [[Diversification]] picks them, reading the embeddings it needs once. */
  private def diversified(ranked: Seq[HybridSearchResult], topK: Int): Result[Seq[HybridSearchResult]] =
    Diversify.select(ranked, topK, config.diversification) { ids =>
      hybridSearcher.vectorStore.getBatch(ids).map(_.map(record => record.id -> record.embedding).toMap)
    }

  private def toSearchResult(hsr: HybridSearchResult): RAGSearchResult =
    RAGSearchResult(
      id = hsr.id,
      content = hsr.content,
      score = hsr.score,
      metadata = hsr.metadata,
      vectorScore = hsr.vectorScore,
      keywordScore = hsr.keywordScore
    )

  /**
   * The answer from `contexts`; with none, `queryOptions.noContextAnswer` without calling the model (#3022), rather
   * than ask it to answer from an empty context. The contexts are deduplicated and budgeted first (#3024).
   */
  private def generateAnswer(
    client: LLMClient,
    question: String,
    history: Seq[Message],
    contexts: Seq[RAGSearchResult],
    options: CompletionOptions,
    queryOptions: RAGQueryOptions,
    meter: QueryMeter
  ): Result[RAGAnswerResult] =
    if (contexts.isEmpty) Right(noContextResult(question, queryOptions, meter))
    else
      for {
        selection  <- answerSelection(client, question, history, contexts, options, queryOptions.filter)
        completion <- meter.answering(client.complete(selection.conversation, options))
      } yield answerResult(question, selection, meter)(completion)

  /**
   * The contexts to `onContexts`, then the answer streamed to `onChunk`, then the whole answer. With no contexts,
   * `queryOptions.noContextAnswer` is the one chunk, and the model is not called (#3022). `onContexts` gets the
   * contexts the prompt holds, after deduplication and budgeting (#3024), numbered as the answer cites them.
   */
  private def streamAnswer(
    client: LLMClient,
    question: String,
    history: Seq[Message],
    contexts: Seq[RAGSearchResult],
    options: CompletionOptions,
    queryOptions: RAGQueryOptions,
    onContexts: Seq[RAGSearchResult] => Unit,
    onChunk: StreamedChunk => Unit,
    meter: QueryMeter
  ): Result[RAGAnswerResult] =
    if (contexts.isEmpty)
      for {
        _ <- Safety.safely(onContexts(contexts))
        _ <- Safety.safely(
          onChunk(StreamedChunk("rag-no-context", Some(queryOptions.noContextAnswer), None, Some(FinishReason.Stop)))
        )
      } yield noContextResult(question, queryOptions, meter)
    else
      for {
        selection  <- answerSelection(client, question, history, contexts, options, queryOptions.filter)
        _          <- Safety.safely(onContexts(selection.sent))
        completion <- meter.answering(client.streamComplete(selection.conversation, options)(onChunk))
      } yield answerResult(question, selection, meter)(completion)

  /** The answer given when nothing was retrieved: no contexts, no usage, no model call. */
  private def noContextResult(question: String, queryOptions: RAGQueryOptions, meter: QueryMeter): RAGAnswerResult = {
    val metrics = meter.metrics(0)
    RAGTracing.emit(tracer, metrics.toTraceEvent("answer"))
    RAGAnswerResult(
      answer = queryOptions.noContextAnswer,
      question = question,
      contexts = Seq.empty,
      usage = None,
      metrics = Some(metrics)
    )
  }

  /** The answer with its metrics, which a traced RAG also emits as one `RAGOperationCompleted` (`answer`). */
  private def answerResult(question: String, selection: AnswerContexts.Selection, meter: QueryMeter)(
    completion: Completion
  ): RAGAnswerResult = {
    val metrics = meter.metrics(selection.sent.size)
    RAGTracing.emit(tracer, metrics.toTraceEvent("answer"))
    RAGAnswerResult(
      answer = completion.content,
      question = question,
      contexts = selection.sent,
      usage = completion.usage,
      metrics = Some(metrics),
      citations = AnswerContexts.citations(completion.content, selection.sent.size),
      droppedForBudget = selection.overBudget,
      droppedAsDuplicates = selection.duplicates
    )
  }

  /**
   * The system prompt, the conversation so far, and the question with the numbered, fenced contexts that an answer is
   * generated from: widened to their neighbours when [[RAGAnswerContext.expansion]] is on (#4641), read with the
   * query's `filter`, then with repeats dropped, and the lowest-ranked dropped until the prompt fits its budget (#3024).
   * Expansion never fails an answer: when the neighbours cannot be read, or the widened passages leave not even the
   * first inside the budget, the chunks as found are used, with a warning.
   */
  private def answerSelection(
    client: LLMClient,
    question: String,
    history: Seq[Message],
    contexts: Seq[RAGSearchResult],
    options: CompletionOptions,
    filter: Option[MetadataFilter]
  ): Result[AnswerContexts.Selection] = {
    def selectFrom(candidates: Seq[RAGSearchResult]) =
      AnswerContexts.select(
        config.answerContext,
        config.systemPrompt.getOrElse(AnswerContexts.DefaultSystemPrompt),
        history,
        question,
        candidates,
        client,
        options
      )
    val widened = ContextWindows
      .expand(contexts, config.answerContext.expansion, filter, hybridSearcher.vectorStore)
      .fold(
        error => {
          RAG.logger
            .warn(s"context expansion: the neighbours could not be read; using the chunks as found: ${error.message}")
          contexts
        },
        identity
      )
    selectFrom(widened) match {
      // a budget the widened passages overrun, but the chunks as found may fit
      case Left(_: ContextError) if widened != contexts =>
        RAG.logger.warn("context expansion: the widened passages exceed the token budget; using the chunks as found")
        selectFrom(contexts)
      case other => other
    }
  }

  /**
   * The question to search with: `question` itself, or, with a non-empty history and a question condenser configured,
   * the standalone question the condenser builds from both. A history holding a `SystemMessage` is refused first.
   */
  private def searchQuestion(question: String, history: Seq[Message]): Result[String] =
    if (history.exists(_.isInstanceOf[SystemMessage]))
      Left(
        ValidationError(
          "history",
          "must not contain a SystemMessage: the RAG pipeline sends its own system prompt (RAGConfig.withSystemPrompt)"
        )
      )
    else
      questionCondenser match {
        case Some(condenser) if history.nonEmpty => condenser.condense(question, history)
        case _                                   => Right(question)
      }
}

object RAG {

  private val logger = LoggerFactory.getLogger(classOf[RAG])

  /** The nodes read per page while `RAG.clear` looks for the graph elements that record provenance (#2980). */
  private val GraphScanPageSize: Int = 1000

  /** A sync failure, logged at WARN as it is recorded (#3002). */
  private def syncFailure(operation: String, documentId: Option[String], error: LLMError): SyncFailure = {
    logger.warn(s"$operation: ${documentId.fold("the deletion pass")(id => s"document $id")} failed: ${error.message}")
    SyncFailure(documentId, error)
  }

  /** `topK`, or a `ValidationError` for one below 1, which used to reach the stores (#3003). */
  // What this pipeline writes on every chunk record (indexChunks): a document's id, and the chunk's index in it.
  // A document is stored exactly when its chunk 0 is, so counting chunk 0s counts documents on any backend.
  private val ChunkRecords: MetadataFilter = MetadataFilter.HasKey("docId")
  private val FirstChunkRecords: MetadataFilter =
    MetadataFilter.And(ChunkRecords, MetadataFilter.Equals("chunkIndex", "0"))

  private def clampToInt(n: Long): Int = math.min(n, Int.MaxValue.toLong).toInt

  private[rag] def validTopK(topK: Int): Result[Int] =
    if (topK >= 1) Right(topK) else Left(ValidationError("topK", s"topK must be at least 1, got $topK"))

  private def syncStats(added: Int, updated: Int, deleted: Int, unchanged: Int, failures: Seq[SyncFailure]) =
    SyncStats(added, updated, deleted, unchanged, failed = failures.size, failures = failures)

  /** The most chunk ids read in one `list`: Elasticsearch and OpenSearch refuse a larger page by default. */
  private val MaxListedChunks: Int = 10000

  /** A document's chunks as both stores held them before a re-ingest. */
  final private case class StoredVersion(vectors: Seq[VectorRecord], keywords: Seq[KeywordDocument]) {
    val ids: Set[String] = vectors.map(_.id).toSet ++ keywords.map(_.id)
  }

  private object StoredVersion {
    val empty: StoredVersion = StoredVersion(Seq.empty, Seq.empty)
  }

  /** The first few failures, as `source: message`, for a log line. */
  private def describeFailures(failures: Seq[LoadResult.Failure]): String = {
    val shown = failures.take(5).map(f => s"${f.source}: ${f.error.message}")
    val more  = if (failures.size > 5) Seq(s"... and ${failures.size - 5} more") else Seq.empty
    (shown ++ more).mkString("; ")
  }

  private val missingEmbeddingProviderConfig: String => Result[EmbeddingProviderConfig] = provider =>
    Left(
      ConfigurationError(
        s"Missing embedding provider config for '$provider'. Inject a resolver that returns EmbeddingProviderConfig for the selected provider."
      )
    )

  /**
   * Create a RAG builder with default configuration.
   *
   * The result is a [[RAGConfig]], not a RAG: turn it into one with `.build`, which is an extension
   * supplied by [[RAGConfigOps]] and is not found unless `import org.llm4s.rag.RAG.RAGConfigOps` is in scope.
   * `build` also needs a `ModelRegistryService` given (`ProviderRegistry.default` is a given already), and it
   * takes only a `using` clause, so it is written `.build`, not `.build()`.
   */
  def builder(): RAGConfig = RAGConfig.default

  /**
   * Build a RAG pipeline from configuration.
   *
   * `config.embeddingProvider` is resolved through the given [[org.llm4s.llmconnect.spi.ProviderRegistry]] -
   * by default every provider on the classpath - so an embedding provider that
   * ships in its own module is usable here with nothing in `llm4s-rag` edited,
   * and one that is absent fails with the registry's "not registered" error.
   *
   * @param resolveEmbeddingProvider supplies the provider config for the resolved, canonical
   *                                 embedding provider id - typically from `Llm4sConfig.embeddings()`.
   */
  def build(
    config: RAGConfig,
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig] = missingEmbeddingProviderConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]] = () => Right(None)
  )(using ModelRegistryService, ProviderRegistry): Result[RAG] =
    build(config, None, resolveEmbeddingProvider, resolveRerankerConfig, None)

  /**
   * Package-private build method for testing with injected embedding client.
   * This allows tests to use mock embedding providers without needing real HTTP services,
   * and - with `hybridSearcher` - stores of their own instead of the ones `config` describes.
   */
  private[rag] def buildWithClient(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]] = () => Right(None),
    hybridSearcher: Option[HybridSearcher] = None
  )(using ModelRegistryService, ProviderRegistry): Result[RAG] =
    build(
      config,
      Some(embeddingClient),
      // Never consulted: the client is already built.
      provider => Right(EmbeddingProviderConfig(ProviderId(provider), BaseUrl(""), ModelName(""))),
      resolveRerankerConfig,
      hybridSearcher
    )

  /** A `ValidationError` unless the chunks' indices are `0, 1, 2, ...` in order: their ids are built from them. */
  private def sequentialIndices(chunks: Seq[DocumentChunk]): Result[Unit] =
    chunks.iterator.zipWithIndex.collectFirst {
      case (chunk, position) if chunk.index != position => (chunk, position)
    } match {
      case None => Right(())
      case Some((chunk, position)) =>
        Left(
          ValidationError(
            "chunks",
            s"chunk indices must run 0, 1, 2, ... in order, but the chunk at position $position has index ${chunk.index}"
          )
        )
    }

  private def build(
    config: RAGConfig,
    existingClient: Option[EmbeddingClient],
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]],
    existingSearcher: Option[HybridSearcher]
  )(using ModelRegistryService, ProviderRegistry): Result[RAG] =
    createEmbeddings(config, existingClient, resolveEmbeddingProvider).flatMap { (embeddingClient, model) =>
      assemble(config, embeddingClient, model, resolveRerankerConfig, existingSearcher)
    }

  /**
   * Not part of the API: a pipeline over an embedding client and model the caller already has, resolving no provider
   * through a registry. `llm4s-java-rag` builds its pipelines with it, since a Java caller hands it a client of any
   * provider rather than a provider id. Every other setting comes from `config`, as for [[build]];
   * `config.embeddingProvider`, `embeddingModel` and `embeddingDimensions` are not read.
   */
  private[llm4s] def buildWithEmbeddings(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModel: EmbeddingModelConfig
  ): Result[RAG] =
    buildWithEmbeddings(config, embeddingClient, embeddingModel, () => Right(None))

  /** Not part of the API: [[buildWithEmbeddings]] with the reranker's config, for a Cohere reranker (#3021). */
  private[llm4s] def buildWithEmbeddings(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModel: EmbeddingModelConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]]
  ): Result[RAG] =
    assemble(config, embeddingClient, embeddingModel, resolveRerankerConfig, None)

  /** Not part of the API: the above with the Cohere reranker supplied, so a test can watch it close (#3997). */
  private[rag] def buildWithEmbeddings(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModel: EmbeddingModelConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]],
    cohereReranker: RerankProviderConfig => Reranker
  ): Result[RAG] =
    assemble(config, embeddingClient, embeddingModel, resolveRerankerConfig, None, cohereReranker)

  private val defaultCohereReranker: RerankProviderConfig => Reranker = cfg => RerankerFactory.cohere(cfg)

  private def assemble(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]],
    existingSearcher: Option[HybridSearcher],
    cohereReranker: RerankProviderConfig => Reranker = defaultCohereReranker
  ): Result[RAG] = ContextWindows.checked(config).flatMap { _ =>
    val chunker = createChunker(config, embeddingClient, embeddingModelConfig)
    // a test's searcher is the pipeline's to close, as before
    existingSearcher.fold(createBackend(config))(s => Right(Backend(s, () => s.close()))).flatMap { backend =>
      if (existingSearcher.isEmpty) inMemoryKeywordIndexWarning(config, backend.searcher).foreach(logger.warn(_))
      // a later step that fails closes the stores this build opened, rather than leaking its pool (#3003)
      assembleWith(
        config,
        embeddingClient,
        embeddingModelConfig,
        resolveRerankerConfig,
        chunker,
        backend,
        cohereReranker
      ).left
        .map { error =>
          if (existingSearcher.isEmpty) scala.util.Try(backend.closeOwned())
          error
        }
    }
  }

  private def assembleWith(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]],
    chunker: DocumentChunker,
    backend: Backend,
    cohereReranker: RerankProviderConfig => Reranker
  ): Result[RAG] =
    createReranker(config, resolveRerankerConfig, cohereReranker).flatMap { reranker =>
      // a later step that fails closes the reranker's HTTP client too, since no RAG is returned to close it (#3997)
      assembleAround(config, embeddingClient, embeddingModelConfig, chunker, backend, reranker).left.map { error =>
        reranker.foreach(r => scala.util.Try(r.close()))
        error
      }
    }

  private def assembleAround(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    chunker: DocumentChunker,
    backend: Backend,
    reranker: Option[Reranker]
  ): Result[RAG] =
    for {
      _           <- Diversify.checked(config)
      registry    <- createRegistry(config)
      newGraphRAG <- createGraphRAG(config)
      rag = new RAG(
        config = config,
        embeddingClient = embeddingClient,
        embeddingModelConfig = embeddingModelConfig,
        chunker = chunker,
        hybridSearcher = backend.searcher,
        reranker = reranker,
        llmClient = config.llmClient,
        tracer = config.tracer,
        registry = registry,
        newGraphRAG = newGraphRAG,
        closeOwnedStores = backend.closeOwned
      )
      // Process any pre-configured document loaders
      _ <-
        if (config.documentLoaders.nonEmpty) {
          config.documentLoaders.foldLeft[Result[Unit]](Right(())) { (acc, loader) =>
            acc.flatMap(_ => rag.ingest(loader).map(_ => ()))
          }
        } else {
          Right(())
        }
    } yield rag

  /**
   * The keyword index file beside `vectorPath`: its file name's extension replaced by `-fts` plus that extension
   * (`rag.db` -> `rag-fts.db`), or `-fts.db` appended to a name with none, so the two stores never share a file and
   * a `.db` elsewhere in the path is left alone (#3003).
   */
  private[rag] def keywordPathFor(vectorPath: String): String = {
    val file = new File(vectorPath)
    val name = file.getName
    val dot  = name.lastIndexOf('.')
    val keywordName =
      if (dot > 0) s"${name.substring(0, dot)}-fts${name.substring(dot)}" else s"$name-fts.db"
    Option(file.getParentFile).fold(keywordName)(parent => new File(parent, keywordName).getPath)
  }

  private def createRegistry(config: RAGConfig): Result[DocumentRegistry] =
    Right(config.documentRegistry.getOrElse(InMemoryDocumentRegistry()))

  /** How the pipeline builds its GraphRAG engine; it builds a fresh one each time the graph changes (#2980). */
  private def createGraphRAG(config: RAGConfig): Result[Option[() => GraphRAG]] =
    config.graphStore match {
      case None =>
        if (config.graphExtraction.isDefined)
          Left(
            ConfigurationError(
              "Graph extraction needs a graph store to write to. Use .withGraphStore(graphStore) with " +
                ".withGraphExtraction(...)."
            )
          )
        else Right(None)
      case Some(_) if config.graphExtraction.isDefined && config.searchIndex.isDefined =>
        Left(
          ConfigurationError(
            "Graph extraction is not available on a RAG built with .withSearchIndex: GraphRAG does not yet filter " +
              "the graph by collection or principal, so it is refused on a permissioned pipeline (#2980)."
          )
        )
      case Some(store) =>
        config.llmClient match {
          case Some(client) =>
            // An invalid GraphRAGConfig fails the build, not the first query (#2982)
            config.graphRAGConfig.validate.map(graphConfig => Some(() => new GraphRAG(store, client, graphConfig)))
          case None =>
            Left(
              ConfigurationError(
                "GraphRAG requires an LLM client for community summaries. Use .withLLM(client) when GraphStore is configured."
              )
            )
        }
    }

  /**
   * Extension method to build from config.
   */
  implicit class RAGConfigOps(private val config: RAGConfig) extends AnyVal {
    def build(using ModelRegistryService, ProviderRegistry): Result[RAG] =
      RAG.build(config)

    def build(
      resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
      resolveRerankerConfig: () => Result[Option[RerankProviderConfig]] = () => Right(None)
    )(using ModelRegistryService, ProviderRegistry): Result[RAG] =
      RAG.build(config, resolveEmbeddingProvider, resolveRerankerConfig)
  }

  // ========== Private Builders ==========

  /**
   * Resolves `config.embeddingProvider` through the registry and produces the
   * embedding client together with the model it embeds with.
   *
   * The model is the one the config names, else the one in the resolved provider
   * config, else the provider's own default. Dimensions likewise come from the
   * config, else from the provider's descriptor.
   *
   * @param existingClient an already-built client, used instead of building one; the
   *                       provider is still resolved, since it supplies the model's defaults.
   */
  private def createEmbeddings(
    config: RAGConfig,
    existingClient: Option[EmbeddingClient],
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig]
  )(using ModelRegistryService, ProviderRegistry): Result[(EmbeddingClient, EmbeddingModelConfig)] = {
    val registry = summon[ProviderRegistry]
    val id       = registry.canonicalEmbeddingId(config.embeddingProvider.asString)

    for {
      descriptor <- registry.resolveEmbedding(id).left.map(withDefaultProviderHint(id, _))
      clientAndModel <- existingClient match {
        case Some(client) =>
          embeddingModel(config, descriptor, None).map(model => (client, model))
        case None =>
          for {
            providerConfig <- resolveEmbeddingProvider(id.asString)
            model          <- embeddingModel(config, descriptor, Some(providerConfig.model.asString))
            provider       <- descriptor.build(providerConfig.withModel(model), EmbeddingBuildContext())
          } yield (EmbeddingClient(provider).withProviderId(id), model)
      }
      (client, model) = clientAndModel
    } yield (client, createEmbeddingModelConfig(config, descriptor, model))
  }

  /**
   * Names the module to add when the missing provider is RAG's default.
   *
   * `RAGConfig.default` embeds with OpenAI, which ships in `llm4s-openai` rather than
   * `llm4s-rag`. The registry's own error can only say "add the dependency that
   * supplies it"; a pipeline built from the default config would otherwise fail
   * without saying which one.
   */
  private def withDefaultProviderHint(id: ProviderId, error: LLMError): LLMError =
    error match
      case e: ConfigurationError if id == RAGConfig.DefaultEmbeddingProvider =>
        ConfigurationError(
          e.message + s" '${id.asString}' is RAGConfig's default embedding provider and ships in " +
            "llm4s-openai: add \"org.llm4s\" %% \"llm4s-openai\" to your dependencies, or choose a " +
            "registered provider with .withEmbeddings(\"<provider>\", \"<model>\").",
          e.missingKeys
        )
      case other => other

  private def embeddingModel(
    config: RAGConfig,
    descriptor: EmbeddingProviderDescriptor,
    resolvedModel: Option[String]
  ): Result[ModelName] =
    config.embeddingModel
      .orElse(resolvedModel.filter(_.trim.nonEmpty))
      .map(ModelName(_))
      .orElse(descriptor.configSpec.defaultModel)
      .toRight(
        ConfigurationError(
          s"No embedding model for provider '${descriptor.id.asString}'. " +
            s"Name one with .withEmbeddings(\"${descriptor.id.asString}\", \"<model>\") " +
            "or supply it in the resolved EmbeddingProviderConfig."
        )
      )

  private def createEmbeddingModelConfig(
    config: RAGConfig,
    descriptor: EmbeddingProviderDescriptor,
    model: ModelName
  ): EmbeddingModelConfig = {
    // A model the provider does not declare still embeds; 1536 (OpenAI's small model) is the
    // historical fallback for a dimension nothing states.
    val dims = config.embeddingDimensions.orElse(descriptor.dimensionsOf(model)).getOrElse(1536)
    EmbeddingModelConfig(model, dims)
  }

  private def createChunker(
    config: RAGConfig,
    embeddingClient: EmbeddingClient,
    modelConfig: EmbeddingModelConfig
  ): DocumentChunker =
    config.chunkingStrategy match {
      case ChunkerFactory.Strategy.Semantic =>
        ChunkerFactory.semantic(embeddingClient, modelConfig)
      case other =>
        ChunkerFactory.create(other)
    }

  /**
   * The warning a build logs when its keyword index lives only in this process's memory beside a vector store that
   * outlives it (#4419): pgvector without `withPgHybrid` or `keywordIndexPath`, or a store passed to `withVectorStore`
   * with no keyword index beside it. After a restart, or in a second process over the same store, keyword search then
   * finds none of the documents already indexed: hybrid search quietly ranks them by vectors alone, and keyword-only
   * search finds nothing.
   *
   * `None` when the caller supplied the keyword index, the keyword index is on disk or in PostgreSQL, the vector store
   * is in memory too, the fusion searches no keywords, or the pipeline searches a `SearchIndex`.
   */
  private[rag] def inMemoryKeywordIndexWarning(config: RAGConfig, searcher: HybridSearcher): Option[String] = {
    val keywordsInMemory = config.keywordIndex.isEmpty && (searcher.keywordIndex match {
      case index: SQLiteKeywordIndex => index.isInMemory
      case _                         => false
    })
    val vectorsInMemory = searcher.vectorStore match {
      case store: SQLiteVectorStore => store.dbPath == ":memory:"
      case _                        => false
    }
    val searchesKeywords = config.fusionStrategy != FusionStrategy.VectorOnly
    Option.when(config.searchIndex.isEmpty && keywordsInMemory && !vectorsInMemory && searchesKeywords) {
      // the full name: an anonymous store's simple name is empty
      val store = searcher.vectorStore.getClass.getName
      s"RAG: the keyword index is in memory beside $store, which outlives this process. After a restart, or in " +
        "another process over the same store, the keyword index starts empty, so keyword search finds none of the " +
        "documents already indexed: hybrid search ranks them by vectors alone, and keyword-only search finds " +
        "nothing. Keep the keyword index beside the vectors with withKeywordIndex(...) (withPgHybrid for pgvector) " +
        "or keywordIndexPath, rebuild it before serving with rag.rebuildKeywordIndex(), or search with vectorOnly."
    }
  }

  /** How many chunks [[RAG.rebuildKeywordIndex]] reads from the vector store and indexes at a time. */
  private[rag] val RebuildPageSize = 500

  /**
   * Index every record of `vectors` that has content into `keywords`, `pageSize` at a time by
   * `VectorStore.foreachPage`, and return how many `keywords` now holds (#4419). A record whose entry is already
   * identical is not written again. A failure stops it and is returned, saying how many were indexed before it.
   */
  private[rag] def copyToKeywordIndex(vectors: VectorStore, keywords: KeywordIndex, pageSize: Int): Result[Long] = {
    var indexed = 0L
    vectors
      .foreachPage(pageSize) { records =>
        val docs = records.flatMap(record => record.content.map(KeywordDocument(record.id, _, record.metadata)))
        Result
          .traverse(docs)(doc => keywords.get(doc.id).map(stored => Option.when(!stored.contains(doc))(doc)))
          .flatMap { changed =>
            val written = changed.flatten
            if (written.isEmpty) Right(()) else keywords.indexBatch(written)
          }
          .map(_ => indexed += docs.size)
      }
      .left
      .map[LLMError](error =>
        ProcessingError(
          "rag-rebuild-keyword-index",
          s"rebuildKeywordIndex stopped after indexing $indexed chunks: ${error.message}. Running it again starts " +
            "over and skips the chunks already indexed. A vector store that cannot list all of its records needs " +
            "the keyword index kept beside the vectors instead: withKeywordIndex(...) (withPgHybrid for pgvector) " +
            "or keywordIndexPath."
        )
      )
      .map(_ => indexed)
  }

  /** The configured backends' searcher, under the configured `LegFailurePolicy` whichever backends they are. */
  private[rag] def createHybridSearcher(config: RAGConfig): Result[HybridSearcher] =
    createBackend(config).map(_.searcher)

  /** A pipeline's searcher, and how to close the stores the pipeline owns: those it built, not the caller's (#3023). */
  final private case class Backend(searcher: HybridSearcher, closeOwned: () => Unit)

  private def createBackend(config: RAGConfig): Result[Backend] =
    (config.vectorStore, config.keywordIndex) match {
      case (None, None) =>
        createBackendSearcher(config).map { searcher =>
          val policed = searcher.withLegFailurePolicy(config.legFailurePolicy)
          Backend(policed, () => policed.close())
        }
      case (supplied, suppliedIndex) =>
        createWithSupplied(config, supplied, suppliedIndex).map { case (searcher, close) =>
          Backend(searcher.withLegFailurePolicy(config.legFailurePolicy), close)
        }
    }

  /**
   * The searcher over a caller's vector store or keyword index (#3023), with the other built from the storage settings
   * as [[createBackendSearcher]] would build it; the close function closes only what was built here.
   */
  private def createWithSupplied(
    config: RAGConfig,
    suppliedStore: Option[VectorStore],
    suppliedIndex: Option[KeywordIndex]
  ): Result[(HybridSearcher, () => Unit)] =
    if (config.pgKeywordTableName.isDefined)
      // withVectorStore and withKeywordIndex clear it; only a copy(...) can leave it beside a supplied store
      Left(
        ConfigurationError(
          "pgKeywordTableName (withPgHybrid) cannot be combined with a supplied vector store or keyword index: " +
            "the Postgres keyword index is built only beside the pgvector store over the same pool. Supply a " +
            "PgKeywordIndex with withKeywordIndex instead."
        )
      )
    else
      for {
        vector <- suppliedStore.fold(builtVectorStore(config).map(v => (v, true)))(v => Right((v, false)))
        (vectorStore, ownsVector) = vector
        keyword <- suppliedIndex.fold(builtKeywordIndex(config).map(k => (k, true)))(k => Right((k, false))).left.map {
          error =>
            if (ownsVector) scala.util.Try(vectorStore.close())
            error
        }
        (keywordIndex, ownsKeyword) = keyword
      } yield {
        val close = () => {
          if (ownsVector) vectorStore.close()
          if (ownsKeyword) keywordIndex.close()
        }
        (HybridSearcher(vectorStore, keywordIndex, config.fusionStrategy), close)
      }

  /** The vector store the storage settings name: pgvector, SQLite, or in memory. */
  private def builtVectorStore(config: RAGConfig): Result[VectorStore] =
    (config.pgVectorConnectionString, config.vectorStorePath) match {
      case (Some(connStr), _) =>
        PgVectorStore(
          connStr,
          config.pgVectorUser.getOrElse("postgres"),
          config.pgVectorPassword.getOrElse(Secret("")),
          config.pgVectorTableName.getOrElse("vectors")
        )
      case (None, Some(path)) => VectorStoreFactory.sqlite(path)
      case (None, None)       => VectorStoreFactory.inMemory()
    }

  /** The keyword index the storage settings name: SQLite at `keywordIndexPath` (or beside a SQLite vector store), else in memory. */
  private def builtKeywordIndex(config: RAGConfig): Result[KeywordIndex] =
    config.keywordIndexPath
      .orElse(
        config.vectorStorePath.filter(_ => config.pgVectorConnectionString.isEmpty).map(RAG.keywordPathFor)
      ) match {
      case Some(path) => SQLiteKeywordIndex(path)
      case None       => KeywordIndex.inMemory()
    }

  /**
   * `built`, with `store` closed when it failed: a build that fails after it opened the store returns no `RAG`
   * to close it, so its connection pool and threads would stay open (#4101). A close that throws does not hide
   * the build's error.
   */
  private[rag] def closingOnFailure[A](store: VectorStore, built: Result[A]): Result[A] =
    built.left.map { error =>
      scala.util.Try(store.close())
      error
    }

  /**
   * Opens the keyword index for a pgvector build and joins it with `vectorStore`. `vectorStore` is closed when the
   * keyword index fails to open (#4101).
   */
  private[rag] def hybridSearcherWithKeywordIndex(
    vectorStore: VectorStore,
    config: RAGConfig
  ): Result[HybridSearcher] =
    closingOnFailure(
      vectorStore,
      config.keywordIndexPath match {
        case Some(path) => SQLiteKeywordIndex(path)
        case None       => KeywordIndex.inMemory()
      }
    ).map(keywordIndex => HybridSearcher(vectorStore, keywordIndex, config.fusionStrategy))

  private def createBackendSearcher(config: RAGConfig): Result[HybridSearcher] =
    config.pgVectorConnectionString match {
      case Some(connStr) =>
        val user        = config.pgVectorUser.getOrElse("postgres")
        val password    = config.pgVectorPassword.getOrElse(Secret(""))
        val vectorTable = config.pgVectorTableName.getOrElse("vectors")

        config.pgKeywordTableName match {
          case Some(keywordTable) =>
            // Full PostgreSQL hybrid: pgvector + PostgreSQL FTS
            HybridSearcher.pgvectorShared(
              connStr,
              user,
              password,
              vectorTable,
              keywordTable,
              config.fusionStrategy
            )
          case None =>
            // pgvector + SQLite keyword index (existing behavior)
            PgVectorStore(connStr, user, password, vectorTable).flatMap { vectorStore =>
              hybridSearcherWithKeywordIndex(vectorStore, config)
            }
        }
      case None =>
        (config.vectorStorePath, config.keywordIndexPath) match {
          case (Some(vectorPath), Some(keywordPath)) =>
            HybridSearcher.sqlite(vectorPath, keywordPath)
          case (Some(vectorPath), None) =>
            HybridSearcher.sqlite(vectorPath, RAG.keywordPathFor(vectorPath))
          case _ =>
            HybridSearcher.inMemory()
        }
    }

  private def createReranker(
    config: RAGConfig,
    resolveRerankerConfig: () => Result[Option[RerankProviderConfig]],
    cohereReranker: RerankProviderConfig => Reranker
  ): Result[Option[Reranker]] =
    config.rerankingStrategy match {
      case RerankingStrategy.None =>
        Right(None)
      case RerankingStrategy.Cohere(model) =>
        resolveRerankerConfig().flatMap {
          case Some(cfg) =>
            // the strategy's model, as withCohereReranking(model) asked, not the resolved config's (#3003)
            Right(Some(cohereReranker(cfg.withModel(model))))
          case None =>
            Left(
              ConfigurationError(
                "Cohere reranking selected but no reranker provider config was supplied. Provide a RerankProviderConfig via resolveRerankerConfig."
              )
            )
        }
      case RerankingStrategy.LLM =>
        config.llmClient match {
          case Some(client) =>
            // With a tracer, the reranker's calls are traced and tagged `rag.rerank` (#2734)
            Right(
              Some(RerankerFactory.llm(config.tracer.fold(client)(t => RAGTracing.llm(client, t, RAGTracing.Rerank))))
            )
          case None =>
            Left(
              ConfigurationError(
                "LLM reranking requires an LLM client. Use .withLLM(client) when building RAG."
              )
            )
        }
    }
}
