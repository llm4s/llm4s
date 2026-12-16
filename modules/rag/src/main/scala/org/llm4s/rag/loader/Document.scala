package org.llm4s.rag.loader

import org.llm4s.chunking.{ ChunkerFactory, ChunkingConfig }

/**
 * A document ready for RAG ingestion.
 *
 * Documents represent content from any source (files, URLs, databases, APIs)
 * in a normalized form ready for chunking and embedding.
 *
 * @param id Unique identifier for this document
 * @param content The text content of the document
 * @param metadata Key-value metadata (source, author, timestamp, etc.)
 * @param hints Optional processing hints suggested by the loader
 * @param version Optional version for change detection
 */
final case class Document(
  id: String,
  content: String,
  metadata: Map[String, String] = Map.empty,
  hints: Option[DocumentHints] = None,
  version: Option[DocumentVersion] = None
) {

  /** Check if document is empty (including only Unicode whitespace) */
  def isEmpty: Boolean = Document.isBlankText(content)

  /** Check if document is non-empty */
  def nonEmpty: Boolean = !isEmpty

  /** Content length in characters */
  def length: Int = content.length

  /** Add metadata entry */
  def withMetadata(key: String, value: String): Document =
    copy(metadata = metadata + (key -> value))

  /** Add multiple metadata entries */
  def withMetadata(entries: Map[String, String]): Document =
    copy(metadata = metadata ++ entries)

  /** Set processing hints */
  def withHints(hints: DocumentHints): Document =
    copy(hints = Some(hints))

  /** Set version */
  def withVersion(version: DocumentVersion): Document =
    copy(version = Some(version))

  /**
   * Compute version from content if not already set. The timestamp is the `lastModified` metadata as epoch
   * milliseconds, or as an HTTP date (`Last-Modified`, what `WebCrawlerLoader` records); any other value is ignored,
   * never thrown (#3027).
   */
  def ensureVersion: Document =
    if (version.isDefined) this
    else withVersion(DocumentVersion.fromContent(content, metadata.get("lastModified").flatMap(Document.epochMillis)))
}

object Document {

  /**
   * Whether `text` holds only blank characters, Unicode's included: `String.trim` strips only up to U+0020,
   * and `Character.isWhitespace` leaves out the no-break spaces U+00A0, U+2007 and U+202F.
   */
  private[rag] def isBlankText(text: String): Boolean = text.forall(isBlankChar)

  private[rag] def isBlankChar(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

  /** `value` as epoch milliseconds: a number, or an RFC 1123 HTTP date; `None` for anything else. */
  private[loader] def epochMillis(value: String): Option[Long] = {
    val trimmed = value.trim
    trimmed.toLongOption.orElse(
      scala.util
        .Try(
          java.time.ZonedDateTime
            .parse(trimmed, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant
            .toEpochMilli
        )
        .toOption
    )
  }

  /**
   * Create a document with auto-generated ID.
   */
  def create(content: String, metadata: Map[String, String] = Map.empty): Document =
    Document(
      id = java.util.UUID.randomUUID().toString,
      content = content,
      metadata = metadata
    )

  /**
   * Create a document from text with source metadata.
   */
  def fromText(content: String, source: String): Document =
    Document(
      id = java.util.UUID.randomUUID().toString,
      content = content,
      metadata = Map("source" -> source)
    )
}

/**
 * Version information for change detection.
 *
 * Used by sync operations to determine if a document has changed
 * since it was last indexed.
 *
 * @param contentHash SHA-256 hash of the content
 * @param timestamp Optional last modified timestamp (epoch ms)
 * @param etag Optional HTTP ETag for URL sources
 */
final case class DocumentVersion(
  contentHash: String,
  timestamp: Option[Long] = None,
  etag: Option[String] = None
) {

  /** Check if this version differs from another */
  def isDifferentFrom(other: DocumentVersion): Boolean =
    contentHash != other.contentHash
}

object DocumentVersion {

  /**
   * Compute version from content.
   */
  def fromContent(content: String, timestamp: Option[Long] = None): DocumentVersion = {
    val hash = org.llm4s.util.Hex.sha256(content)

    DocumentVersion(contentHash = hash, timestamp = timestamp)
  }
}

/**
 * Processing hints that loaders can suggest to the RAG pipeline.
 *
 * Hints are optional suggestions - the pipeline may ignore them based on
 * global configuration or other factors. They allow loaders to provide
 * domain-specific optimization recommendations.
 *
 * @param chunkingStrategy Suggested chunking strategy for this document type
 * @param chunkingConfig Suggested chunking configuration
 * @param batchSize Suggested batch size for embedding (for rate limiting)
 * @param priority Processing priority (higher = process first)
 * @param skipReason If set, suggests this document should be skipped with reason
 * @param customHints Additional loader-specific hints
 */
final case class DocumentHints(
  chunkingStrategy: Option[ChunkerFactory.Strategy] = None,
  chunkingConfig: Option[ChunkingConfig] = None,
  batchSize: Option[Int] = None,
  priority: Int = 0,
  skipReason: Option[String] = None,
  customHints: Map[String, String] = Map.empty
) {

  /** Check if this document should be skipped */
  def shouldSkip: Boolean = skipReason.isDefined

  /** Merge with another hints, preferring this instance's values */
  def merge(other: DocumentHints): DocumentHints = DocumentHints(
    chunkingStrategy = chunkingStrategy.orElse(other.chunkingStrategy),
    chunkingConfig = chunkingConfig.orElse(other.chunkingConfig),
    batchSize = batchSize.orElse(other.batchSize),
    priority = math.max(priority, other.priority),
    skipReason = skipReason.orElse(other.skipReason),
    customHints = other.customHints ++ customHints
  )
}

object DocumentHints {

  val empty: DocumentHints = DocumentHints()

  /** Hint to use markdown chunking */
  def markdown: DocumentHints = DocumentHints(
    chunkingStrategy = Some(ChunkerFactory.Strategy.Markdown)
  )

  /** Hint to use sentence chunking (good for prose) */
  def prose: DocumentHints = DocumentHints(
    chunkingStrategy = Some(ChunkerFactory.Strategy.Sentence)
  )

  /**
   * Hint for source code: the simple size-based chunker, since the Markdown chunker read every `#` comment of a
   * Python or shell file as a heading (#3010).
   */
  def code: DocumentHints = DocumentHints(
    chunkingStrategy = Some(ChunkerFactory.Strategy.Simple),
    chunkingConfig = Some(ChunkingConfig.large)
  )

  /** Hint to skip this document */
  def skip(reason: String): DocumentHints = DocumentHints(
    skipReason = Some(reason)
  )

  /** Hint for rate-limited sources */
  def rateLimited(batchSize: Int): DocumentHints = DocumentHints(
    batchSize = Some(batchSize)
  )
}
