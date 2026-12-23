package org.llm4s.rag.loader

import org.llm4s.error.LLMError

/**
 * Abstraction for loading documents from any source into the RAG pipeline.
 *
 * DocumentLoader provides a unified interface for various document sources:
 * - Files and directories
 * - URLs and web content
 * - Cloud storage (S3, GCS, Azure Blob)
 * - Databases and APIs
 * - Custom sources
 *
 * Key design principles:
 * - Streaming support via Iterator for large document sets
 * - Graceful error handling with LoadResult for partial failures
 * - Optional hints for processing optimization
 * - Composability through the ++ operator
 *
 * Usage:
 * {{{
 * import org.llm4s.config.Llm4sConfig
 * import org.llm4s.model.ModelRegistryService
 * import org.llm4s.rag.RAG
 * import org.llm4s.rag.RAG.RAGConfigOps
 *
 * // ProviderRegistry.default is a given already.
 * given ModelRegistryService = Llm4sConfig.modelRegistryService().toOption.get
 *
 * // At build time - pre-ingest documents
 * val rag = RAG.builder()
 *   .withDocuments(DirectoryLoader("./docs"))
 *   .build.toOption.get
 *
 * // At ingest time - add documents later
 * rag.ingest(UrlLoader(urls))
 *
 * // Combine loaders
 * val combined = DirectoryLoader("./docs") ++ UrlLoader(urls)
 * }}}
 */
trait DocumentLoader extends AutoCloseable {

  /**
   * Load documents from this source.
   *
   * Returns an iterator of LoadResult for streaming large document sets.
   * Each result is either a successfully loaded document or a loading error.
   * This allows processing to continue even when some documents fail.
   *
   * @return Iterator of load results (successes and failures)
   */
  def load(): Iterator[LoadResult]

  /**
   * [[load]] for a sync, which already holds a version of some documents (#3027): `isCurrent(id, version)` is true
   * when the document indexed as `id` is at `version`. A loader that can tell a document's version without reading
   * it - an S3 object's ETag, from the listing - reports each one that is current as [[LoadResult.Unchanged]] and
   * never reads it; every other document is loaded as [[load]] loads it.
   *
   * The default is [[load]]: a loader that must read a document to know its version (a file's content hash) loses
   * nothing. `RAG.sync` and `RAG.syncAsync` call this; `ingest` and `refresh` call [[load]].
   *
   * A wrapper that rewrites documents (`DocumentLoaders.map`, `filter`, `take`) keeps the default, since it cannot
   * apply itself to a document that is never read; `DocumentLoaders.combine` and `defer` pass this through.
   *
   * @param isCurrent whether the document indexed as `id` is already at `version`
   */
  def loadChanged(@scala.annotation.unused isCurrent: (String, DocumentVersion) => Boolean): Iterator[LoadResult] =
    load()

  /**
   * Releases what this loader holds, such as an S3 client (#3027). The default does nothing. The caller that built
   * the loader closes it, after its last `ingest` or `sync`: the RAG pipeline never closes a loader it is given,
   * including one passed to `RAGConfig.withDocuments`.
   */
  override def close(): Unit = ()

  /**
   * Estimated number of documents (if known).
   *
   * Used for progress reporting and resource allocation.
   * Returns None if count is unknown or expensive to compute.
   */
  def estimatedCount: Option[Int] = None

  /**
   * Human-readable description of this loader.
   *
   * Used for logging and debugging.
   */
  def description: String

  /**
   * Combine this loader with another.
   *
   * Creates a composite loader that loads from both sources.
   */
  def ++(other: DocumentLoader): DocumentLoader =
    DocumentLoaders.combine(Seq(this, other))
}

/**
 * Result of loading a single document.
 *
 * Represents either a successfully loaded document, a loading error,
 * or an intentionally skipped document.
 */
sealed trait LoadResult {
  def isSuccess: Boolean
  def isFailure: Boolean = !isSuccess && !isSkipped
  def isSkipped: Boolean = false

  /** Get document if successful */
  def toOption: Option[Document] = this match {
    case LoadResult.Success(doc) => Some(doc)
    case _                       => None
  }
}

object LoadResult {

  /**
   * Successfully loaded document.
   */
  final case class Success(document: Document) extends LoadResult {
    def isSuccess: Boolean = true
  }

  /**
   * Failed to load document.
   *
   * `documentId` tells `RAG.sync` which indexed document the failure is about, since `source`
   * is a path or key and not the id [[Document]]s are indexed under. A loader sets it when the
   * failure concerns exactly one document that the source still lists - an S3 object whose read
   * or extraction failed - and `sync` then keeps that document as indexed: not deleted, not
   * counted as changed. It leaves it `None` when it cannot name the document, or when the failure
   * may hide others (a crawled page whose links were never followed); `sync` then cannot tell
   * which unlisted documents are really gone, and skips its deletion pass for that run.
   *
   * @param source Identifier for the failed source (path, URL, etc.)
   * @param error The error that occurred
   * @param recoverable Whether the error is potentially recoverable (e.g., timeout)
   * @param documentId The id the document is (or would be) indexed under, when the loader knows it
   */
  final case class Failure(
    source: String,
    error: LLMError,
    recoverable: Boolean = false,
    documentId: Option[String] = None
  ) extends LoadResult {
    def isSuccess: Boolean = false
  }

  /**
   * The loader could not enumerate its documents: an S3 listing that failed (no credentials,
   * missing bucket, access denied), a directory that does not exist.
   *
   * Unlike [[Failure]], this is not about one document. The set of documents the loader would
   * have produced is unknown, so it cannot be counted as one failed document among successes:
   * `RAG.ingest`, `RAG.sync` and `RAG.refresh` (and their async forms) return its error as a
   * `Left`; `sync` deletes nothing, rather than treat every indexed document as gone, and
   * `refresh` leaves the index as it was.
   * A listing that fails part-way through (a later S3 page) is reported the same way, after
   * the documents that were listed before it.
   *
   * @param source The source that could not be listed (e.g. `S3(s3://bucket/prefix)`, a path)
   * @param error The error that occurred
   */
  final case class ListingFailure(
    source: String,
    error: LLMError
  ) extends LoadResult {
    def isSuccess: Boolean = false
  }

  /**
   * A document a sync already holds at its current version, which [[DocumentLoader.loadChanged]] did not read
   * (#3027). `RAG.sync` counts it unchanged and keeps it: it is listed, so not deleted. [[DocumentLoader.load]] never
   * produces it. It counts as skipped (`isSkipped`).
   *
   * @param source Identifier for the document's source (path, key, URL)
   * @param documentId The id the document is indexed under
   */
  final case class Unchanged(
    source: String,
    documentId: String
  ) extends LoadResult {
    def isSuccess: Boolean          = false
    override def isSkipped: Boolean = true
  }

  /**
   * Document was intentionally skipped.
   *
   * @param source Identifier for the skipped source
   * @param reason Why the document was skipped
   */
  final case class Skipped(
    source: String,
    reason: String
  ) extends LoadResult {
    def isSuccess: Boolean          = false
    override def isSkipped: Boolean = true
  }

  // Smart constructors
  def success(doc: Document): LoadResult                   = Success(doc)
  def failure(source: String, error: LLMError): LoadResult = Failure(source, error)
  def skipped(source: String, reason: String): LoadResult  = Skipped(source, reason)

  /** A failed read of the document indexed as `documentId`; see [[Failure]]. */
  def failure(source: String, error: LLMError, documentId: String): LoadResult =
    Failure(source, error, documentId = Some(documentId))

  def listingFailure(source: String, error: LLMError): LoadResult = ListingFailure(source, error)
}

/**
 * Aggregated loading statistics.
 *
 * @param totalAttempted Total documents attempted to load
 * @param successful Number successfully loaded
 * @param failed Number that failed
 * @param skipped Number intentionally skipped
 * @param errors List of error details for debugging
 */
final case class LoadStats(
  totalAttempted: Int,
  successful: Int,
  failed: Int,
  skipped: Int,
  errors: Seq[(String, LLMError)] = Seq.empty
) {

  def successRate: Double =
    if (totalAttempted > 0) successful.toDouble / totalAttempted else 0.0

  def hasErrors: Boolean = failed > 0

  def formattedErrors: String = errors
    .map { case (src, err) =>
      s"  - $src: ${err.message}"
    }
    .mkString("\n")
}

object LoadStats {

  val empty: LoadStats = LoadStats(0, 0, 0, 0)

  /** Create stats from a sequence of load results */
  def fromResults(results: Seq[LoadResult]): LoadStats = {
    var successful = 0
    var failed     = 0
    var skipped    = 0
    val errors     = scala.collection.mutable.ListBuffer[(String, LLMError)]()

    results.foreach {
      case LoadResult.Success(_) =>
        successful += 1
      case LoadResult.Failure(source, error, _, _) =>
        failed += 1
        errors += ((source, error))
      case LoadResult.ListingFailure(source, error) =>
        failed += 1
        errors += ((source, error))
      case LoadResult.Skipped(_, _) | LoadResult.Unchanged(_, _) =>
        skipped += 1
    }

    LoadStats(
      totalAttempted = results.size,
      successful = successful,
      failed = failed,
      skipped = skipped,
      errors = errors.toSeq
    )
  }
}

/**
 * A document a sync could not bring up to date, and why (#3002): an ingest, a registry read or write, or a chunk
 * delete that failed. `documentId` is `None` for a failure that names no document (the deletion pass's registry read).
 */
final case class SyncFailure(documentId: Option[String], error: LLMError)

/**
 * Statistics for sync operations.
 *
 * @param added New documents added
 * @param updated Existing documents updated
 * @param deleted Documents removed
 * @param unchanged Documents with no changes
 * @param failed Documents that failed (#3002). After a sync, their previous version, if any, stays as it was; a refresh
 *               clears the index first, so no previous version is kept
 * @param failures what failed, one entry per failure, each also logged at WARN
 */
final case class SyncStats(
  added: Int,
  updated: Int,
  deleted: Int,
  unchanged: Int,
  failed: Int = 0,
  failures: Seq[SyncFailure] = Seq.empty
) {

  /** Whether anything failed: a sync with failures still returns `Right`, with what it did. */
  def hasFailures: Boolean = failed > 0

  def total: Int   = added + updated + deleted + unchanged
  def changed: Int = added + updated + deleted

  def hasChanges: Boolean = changed > 0
}

object SyncStats {
  val empty: SyncStats = SyncStats(0, 0, 0, 0)
}
