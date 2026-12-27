package org.llm4s.chunking

/**
 * Metadata about a chunk's origin and structure.
 *
 * Every chunker sets `startOffset` and `endOffset` (#3010): the chunk was cut from `text.substring(startOffset,
 * endOffset)` of the text given to `chunk`, its overlap with the chunk before included. The content is that span's
 * text where a chunker keeps it as written (always for [[SimpleChunker]]); where it does not (a sentence or line
 * force-split at whitespace, the sentence chunker's overlap, a Markdown code block fenced again) the span is still
 * where it came from.
 *
 * @param sourceFile Original file name
 * @param startOffset Where the chunk starts in the chunked text (a UTF-16 index), its overlap included
 * @param endOffset Where the chunk ends in the chunked text (exclusive)
 * @param headings Heading hierarchy (e.g., Seq("Chapter 1", "Section 2")): for a chunk holding sections under
 *                 different headings, the hierarchy common to all of them, which holds the whole chunk
 * @param isCodeBlock Whether chunk is from a code block
 * @param language Code language if applicable
 * @param sectionHeadings The heading hierarchy of each section a chunk holds, in order, when they differ (a Markdown
 *                        chunk that merged sections under `Install` and `Usage`); empty when the chunk has one
 *                        hierarchy, `headings` (#3010). [[allHeadings]] reads either
 */
final case class ChunkMetadata(
  sourceFile: Option[String] = None,
  startOffset: Option[Int] = None,
  endOffset: Option[Int] = None,
  headings: Seq[String] = Seq.empty,
  isCodeBlock: Boolean = false,
  language: Option[String] = None,
  sectionHeadings: Seq[Seq[String]] = Seq.empty
) {

  /**
   * The heading hierarchy of every section the chunk holds: [[sectionHeadings]] when it is set, else `headings` alone
   * (none when that is empty).
   */
  def allHeadings: Seq[Seq[String]] =
    if (sectionHeadings.nonEmpty) sectionHeadings else if (headings.nonEmpty) Seq(headings) else Seq.empty

  /**
   * The chunk's sections' heading hierarchies, in order: `headings` becomes their common hierarchy, and
   * [[sectionHeadings]] holds them when there is more than one.
   */
  def withSectionHeadings(paths: Seq[Seq[String]]): ChunkMetadata = {
    val distinct =
      paths.foldLeft(Vector.empty[Seq[String]])((acc, p) => if (acc.lastOption.contains(p)) acc else acc :+ p)
    distinct match {
      case Seq()     => copy(headings = Seq.empty, sectionHeadings = Seq.empty)
      case Seq(only) => copy(headings = only, sectionHeadings = Seq.empty)
      case many =>
        val common = many.reduce((a, b) => a.zip(b).takeWhile { case (x, y) => x == y }.map(_._1))
        copy(headings = common, sectionHeadings = many)
    }
  }

  /**
   * Add a heading to the hierarchy.
   */
  def withHeading(heading: String): ChunkMetadata =
    copy(headings = headings :+ heading)

  /**
   * Set the source file.
   */
  def withSource(file: String): ChunkMetadata =
    copy(sourceFile = Some(file))

  /**
   * Set the character offsets.
   */
  def withOffsets(start: Int, end: Int): ChunkMetadata =
    copy(startOffset = Some(start), endOffset = Some(end))

  /**
   * Mark as a code block.
   */
  def asCodeBlock(lang: Option[String] = None): ChunkMetadata =
    copy(isCodeBlock = true, language = lang)
}

object ChunkMetadata {
  val empty: ChunkMetadata = ChunkMetadata()

  /** The record metadata key of [[ChunkMetadata.sourceFile]]. */
  val SourceFileKey: String = "chunk.sourceFile"

  /** The record metadata key of [[ChunkMetadata.startOffset]]. */
  val StartOffsetKey: String = "chunk.startOffset"

  /** The record metadata key of [[ChunkMetadata.endOffset]]. */
  val EndOffsetKey: String = "chunk.endOffset"

  /**
   * The prefix of the record metadata keys of [[ChunkMetadata.headings]]: one key per heading, `chunk.heading.0` for
   * the outermost, then `chunk.heading.1`, and so on, so each value is a plain heading that a metadata filter matches.
   */
  val HeadingKeyPrefix: String = "chunk.heading."

  /**
   * The prefix of the record metadata keys of [[ChunkMetadata.sectionHeadings]], written only when a chunk holds
   * sections under different headings (#3010): `chunk.section.0.heading.0` is the first section's outermost heading,
   * `chunk.section.1.heading.0` the second's, and so on. A chunk of one hierarchy stores only `chunk.heading.*`.
   */
  val SectionHeadingKeyPrefix: String = "chunk.section."

  /** The record metadata key of [[ChunkMetadata.isCodeBlock]], present (as `"true"`) only for a code block. */
  val IsCodeBlockKey: String = "chunk.isCodeBlock"

  /** The record metadata key of [[ChunkMetadata.language]]. */
  val LanguageKey: String = "chunk.language"

  /**
   * The chunk metadata as the string entries `RAG` stores in each chunk's record metadata: only the fields that are
   * set, under the `chunk.`-prefixed keys of this object, so they never collide with a document's own metadata.
   * [[fromRecordMetadata]] reads them back.
   */
  def toRecordMetadata(metadata: ChunkMetadata): Map[String, String] =
    metadata.sourceFile.map(SourceFileKey -> _).toMap ++
      metadata.startOffset.map(o => StartOffsetKey -> o.toString) ++
      metadata.endOffset.map(o => EndOffsetKey -> o.toString) ++
      metadata.headings.zipWithIndex.map { case (heading, i) =>
        s"$HeadingKeyPrefix$i" -> heading
      } ++
      (if (metadata.isCodeBlock) Map(IsCodeBlockKey -> "true") else Map.empty) ++
      metadata.language.map(LanguageKey -> _) ++
      metadata.sectionHeadings.zipWithIndex.flatMap { case (path, s) =>
        path.zipWithIndex.map { case (heading, i) => s"$SectionHeadingKeyPrefix$s.heading.$i" -> heading }
      }

  /**
   * The chunk metadata [[toRecordMetadata]] stored in a record's metadata, for example a search result's. A key that
   * is absent, or a value that does not parse, leaves that field at its default; other keys are ignored.
   */
  def fromRecordMetadata(metadata: Map[String, String]): ChunkMetadata =
    ChunkMetadata(
      sourceFile = metadata.get(SourceFileKey),
      startOffset = metadata.get(StartOffsetKey).flatMap(_.toIntOption),
      endOffset = metadata.get(EndOffsetKey).flatMap(_.toIntOption),
      headings = metadata.toSeq
        .flatMap { case (key, heading) =>
          if (key.startsWith(HeadingKeyPrefix)) key.drop(HeadingKeyPrefix.length).toIntOption.map(_ -> heading)
          else None
        }
        .sortBy(_._1)
        .map(_._2),
      isCodeBlock = metadata.get(IsCodeBlockKey).contains("true"),
      language = metadata.get(LanguageKey),
      sectionHeadings = readSectionHeadings(metadata)
    )

  private val SectionHeadingKey = """chunk\.section\.(\d+)\.heading\.(\d+)""".r

  private def readSectionHeadings(metadata: Map[String, String]): Seq[Seq[String]] =
    metadata.toSeq
      .flatMap { case (key, heading) =>
        key match {
          case SectionHeadingKey(s, i) => s.toIntOption.zip(i.toIntOption).map { case (si, hi) => (si, hi, heading) }
          case _                       => None
        }
      }
      .groupBy(_._1)
      .toSeq
      .sortBy(_._1)
      .map(_._2.sortBy(_._2).map(_._3))
}

/**
 * A chunk of a document with metadata.
 *
 * @param content The chunk text
 * @param index Position in original document (0-indexed)
 * @param metadata Preserved structure information
 */
final case class DocumentChunk(
  content: String,
  index: Int,
  metadata: ChunkMetadata = ChunkMetadata.empty
) {

  /**
   * The length of the chunk content in characters.
   */
  def length: Int = content.length

  /**
   * Check if this chunk is empty.
   */
  def isEmpty: Boolean = content.isEmpty

  /**
   * Check if this chunk is non-empty.
   */
  def nonEmpty: Boolean = content.nonEmpty
}

object DocumentChunk {

  /**
   * Chunks with no metadata from texts already split, indexed `0, 1, 2, ...` in order: what `RAG.ingestChunks` takes
   * for text that carries no chunk metadata.
   */
  def fromTexts(texts: Seq[String]): Seq[DocumentChunk] =
    texts.zipWithIndex.map { case (content, index) => DocumentChunk(content, index) }
}

/**
 * Configuration for document chunking.
 *
 * An invalid combination (a non-positive size, a `maxSize` below `targetSize`, an `overlap` that is negative or not
 * smaller than `targetSize`) is a programming error: the constructor throws `IllegalArgumentException`, as
 * `RAGConfig.withChunking` is a chainable builder and cannot return a `Left`. Code that chunks with sizes from
 * user input should call `ChunkingUtils.chunkTextValidated`, which reports them as a `Left` (#1318, item 4).
 *
 * @param targetSize Target chunk size in characters (soft limit)
 * @param maxSize Maximum chunk size: a longer sentence or section is force-split at whitespace or line breaks, and a
 *                single word longer than it is cut at it (#3009, #3010), so the sentence, Markdown and semantic
 *                chunkers never emit a chunk over `maxSize` (the sentence chunker's overlap is budgeted inside it);
 *                [[SimpleChunker]] uses `targetSize` only. Sizes are UTF-16 units, and no chunker cuts inside a
 *                surrogate pair (#1711): a limit smaller than one pair keeps the pair whole.
 * @param overlap Characters to overlap between chunks
 * @param minChunkSize Minimum size for a chunk (smaller chunks are merged)
 * @param preserveCodeBlocks Keep code blocks intact if possible
 * @param preserveHeadings Include heading context in metadata
 */
final case class ChunkingConfig(
  targetSize: Int = 800,
  maxSize: Int = 1200,
  overlap: Int = 150,
  minChunkSize: Int = 100,
  preserveCodeBlocks: Boolean = true,
  preserveHeadings: Boolean = true
) {
  require(targetSize > 0, "targetSize must be positive")
  require(maxSize >= targetSize, "maxSize must be >= targetSize")
  require(overlap >= 0 && overlap < targetSize, "overlap must be >= 0 and < targetSize")
  require(minChunkSize >= 0, "minChunkSize must be non-negative")
}

object ChunkingConfig {

  /** Default configuration: 800 char target, 150 overlap */
  val default: ChunkingConfig = ChunkingConfig()

  /** Small chunks for detailed retrieval: 400 char target, 75 overlap */
  val small: ChunkingConfig = ChunkingConfig(
    targetSize = 400,
    maxSize = 600,
    overlap = 75,
    minChunkSize = 50
  )

  /** Large chunks for broader context: 1500 char target, 250 overlap */
  val large: ChunkingConfig = ChunkingConfig(
    targetSize = 1500,
    maxSize = 2000,
    overlap = 250,
    minChunkSize = 200
  )

  /** No overlap configuration */
  val noOverlap: ChunkingConfig = ChunkingConfig(overlap = 0)
}

/**
 * Document chunking strategy.
 *
 * Implementations split text into manageable chunks for embedding and retrieval.
 * Different strategies optimize for different content types:
 * - SimpleChunker: Basic character-based splitting
 * - SentenceChunker: Respects sentence boundaries
 * - MarkdownChunker: Preserves markdown structure
 * - SemanticChunker: Splits at topic boundaries using embeddings
 *
 * Usage:
 * {{{
 * val chunker = ChunkerFactory.sentence()
 * val config = ChunkingConfig(targetSize = 800, overlap = 150)
 * val chunks = chunker.chunk(documentText, config)
 *
 * chunks.foreach { chunk =>
 *   println(s"Chunk $${chunk.index}: $${chunk.content.take(50)}...")
 * }
 * }}}
 */
trait DocumentChunker {

  /**
   * Split text into chunks.
   *
   * @param text Input text to chunk
   * @param config Chunking configuration
   * @return Sequence of document chunks
   */
  def chunk(text: String, config: ChunkingConfig = ChunkingConfig.default): Seq[DocumentChunk]

  /**
   * Split text into chunks with source file metadata.
   *
   * @param text Input text to chunk
   * @param sourceFile Source file name for metadata
   * @param config Chunking configuration
   * @return Sequence of document chunks with source metadata
   */
  def chunkWithSource(
    text: String,
    sourceFile: String,
    config: ChunkingConfig = ChunkingConfig.default
  ): Seq[DocumentChunk] =
    chunk(text, config).map(c => c.copy(metadata = c.metadata.withSource(sourceFile)))
}
