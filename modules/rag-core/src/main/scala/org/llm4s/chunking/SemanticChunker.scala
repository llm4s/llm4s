package org.llm4s.chunking

import org.llm4s.chunking.ForceSplit.Part
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.utils.SimilarityUtils

/**
 * Semantic document chunker using embeddings.
 *
 * Splits text at topic boundaries by:
 * 1. Breaking text into sentences
 * 2. Computing embeddings for each sentence
 * 3. Calculating cosine similarity between consecutive sentences
 * 4. Splitting where similarity drops below threshold
 *
 * This produces the highest quality chunks because it understands
 * semantic meaning, but requires an embedding provider.
 *
 * Usage:
 * {{{
 * val (provider, embeddingProviderCfg) = /* load embedding provider config */
 * val result = for {
 *   embeddingClient <- EmbeddingClient.from(embeddingProviderCfg)
 * } yield {
 *   val modelConfig = EmbeddingModelConfig("text-embedding-3-small", 1536)
 *   val chunker = SemanticChunker(embeddingClient, modelConfig, similarityThreshold = 0.5)
 *   chunker.chunk(documentText, ChunkingConfig(targetSize = 800))
 * }
 *
 * result match {
 *   case Right(chunks) =>
 *     chunks.foreach { c =>
 *       println(s"[$${c.index}] $${c.content.take(50)}...")
 *     }
 *   case Left(error) =>
 *     println(s"Error: $${error.message}")
 * }
 * }}}
 *
 * @param embeddingClient Client for generating embeddings
 * @param modelConfig Model configuration for embeddings
 * @param similarityThreshold Minimum similarity to stay in same chunk (0.0-1.0)
 * @param batchSize Number of sentences to embed at once
 */
class SemanticChunker(
  embeddingClient: EmbeddingClient,
  modelConfig: EmbeddingModelConfig,
  similarityThreshold: Double = 0.5,
  batchSize: Int = 50
) extends DocumentChunker {

  require(similarityThreshold >= 0.0 && similarityThreshold <= 1.0, "similarityThreshold must be between 0.0 and 1.0")
  require(batchSize > 0, "batchSize must be positive")

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  override def chunk(text: String, config: ChunkingConfig): Seq[DocumentChunk] = {
    if (text.isEmpty) {
      return Seq.empty
    }

    // Split into sentences
    val sentences = splitIntoSentences(text)

    if (sentences.length <= 1) {
      // Single sentence or unsplittable - return as is or force split
      return if (text.length <= config.maxSize) {
        val lead = math.max(0, text.indexWhere(_ > ' '))
        Seq(chunkOf(Part(text.trim, lead, lead + text.trim.length), 0))
      } else {
        forceChunkText(text, config.maxSize).zipWithIndex.map { case (part, idx) => chunkOf(part, idx) }
      }
    }

    // Get embeddings for all sentences. When the embedding call fails there is no similarity to split on: the
    // failure is logged and SentenceChunker cuts the text to targetSize, without the overlap this chunker never adds,
    // rather than silently (#3010)
    getEmbeddings(sentences.map(_.text)) match {
      case Left(error) =>
        logger.warn(s"SemanticChunker: embedding the sentences failed, chunking by size alone: ${error.message}")
        SentenceChunker().chunk(text, config.copy(overlap = 0))
      case Right(embeddings) =>
        groupSentencesIntoChunks(sentences, findSplitPoints(embeddings, config), config).zipWithIndex
          .map { case (part, idx) => chunkOf(part, idx) }
    }
  }

  /** A chunk of `part`, with the span of the input it was cut from (#3010). */
  private def chunkOf(part: Part, index: Int): DocumentChunk =
    DocumentChunk(
      content = part.text.trim,
      index = index,
      metadata = ChunkMetadata.empty.withOffsets(part.start, part.end)
    )

  /**
   * Split text into sentences with [[SentenceChunker]]'s splitter, so the two agree: this copy had no word boundary
   * on its abbreviations, and words ending in -ed, -st, -no or -co hid the full stop (#3010).
   */
  private def splitIntoSentences(text: String): Seq[SentenceChunker.Sentence] =
    SentenceChunker().splitIntoSentences(text)

  /**
   * Get embeddings for sentences, batching requests.
   */
  private def getEmbeddings(sentences: Seq[String]): org.llm4s.types.Result[Seq[Seq[Double]]] =
    sentences
      .grouped(batchSize)
      .foldLeft[org.llm4s.types.Result[Vector[Seq[Double]]]](Right(Vector.empty)) { (acc, batch) =>
        acc.flatMap(done => embeddingClient.embed(EmbeddingRequest(batch, modelConfig)).map(done ++ _.embeddings))
      }

  /**
   * Find split points based on similarity drops.
   */
  private def findSplitPoints(
    embeddings: Seq[Seq[Double]],
    @scala.annotation.unused config: ChunkingConfig // Kept for future use (adaptive thresholding)
  ): Set[Int] = {
    if (embeddings.length <= 1) {
      return Set.empty
    }

    val splitPoints = new scala.collection.mutable.HashSet[Int]()

    // Calculate similarities between consecutive sentences
    for (i <- 0 until embeddings.length - 1) {
      val similarity = SimilarityUtils.cosineSimilarity(embeddings(i), embeddings(i + 1))

      // Split if similarity is below threshold
      if (similarity < similarityThreshold) {
        splitPoints += (i + 1)
      }
    }

    splitPoints.toSet
  }

  /**
   * Group sentences into chunks based on split points. Sentences in a chunk keep the whitespace that separated them
   * in the input: a paragraph break, or nothing between two Chinese or Japanese sentences.
   */
  private def groupSentencesIntoChunks(
    sentences: Seq[SentenceChunker.Sentence],
    splitPoints: Set[Int],
    config: ChunkingConfig
  ): Seq[Part] = {
    val chunks       = new scala.collection.mutable.ArrayBuffer[Part]()
    var currentChunk = new StringBuilder()
    var start        = 0
    var end          = 0
    def emit(): Unit = {
      chunks += Part(currentChunk.toString, start, end)
      currentChunk = new StringBuilder()
    }

    for ((sentence, idx) <- sentences.zipWithIndex) {
      // Check if this is a split point
      if (splitPoints.contains(idx) && currentChunk.nonEmpty) {
        // Check if current chunk meets minimum size
        if (currentChunk.length >= config.minChunkSize) emit()
      }

      // Check if adding this sentence would exceed max size
      if (
        currentChunk.nonEmpty &&
        currentChunk.length + sentence.separator.length + sentence.text.length > config.maxSize
      ) {
        emit()
      }

      if (sentence.text.length > config.maxSize) {
        // a sentence over maxSize is force-split wherever it comes (#3009)
        val parts = forceChunkText(sentence.text, config.maxSize).map(_.shift(sentence.start))
        chunks ++= parts.init
        currentChunk = new StringBuilder(parts.last.text)
        start = parts.last.start
        end = parts.last.end
      } else {
        // Add sentence to current chunk
        if (currentChunk.nonEmpty) currentChunk.append(sentence.separator)
        else start = sentence.start
        currentChunk.append(sentence.text)
        end = sentence.end
      }

      // Check if we've reached target size and this is a natural split point
      if (currentChunk.length >= config.targetSize && splitPoints.contains(idx + 1)) emit()
    }

    // Add remaining content
    if (currentChunk.nonEmpty) emit()

    chunks.toSeq
  }

  /**
   * Force split text into chunks.
   */
  private def forceChunkText(text: String, maxSize: Int): Seq[Part] =
    ForceSplit.parts(text, maxSize)

}

object SemanticChunker {

  /**
   * Create a new semantic chunker.
   *
   * @param embeddingClient Client for generating embeddings
   * @param modelConfig Model configuration for embeddings
   * @param similarityThreshold Minimum similarity to stay in same chunk (default: 0.5)
   * @param batchSize Number of sentences to embed at once (default: 50)
   */
  def apply(
    embeddingClient: EmbeddingClient,
    modelConfig: EmbeddingModelConfig,
    similarityThreshold: Double = DEFAULT_SIMILARITY_THRESHOLD,
    batchSize: Int = DEFAULT_BATCH_SIZE
  ): SemanticChunker = new SemanticChunker(embeddingClient, modelConfig, similarityThreshold, batchSize)

  /**
   * Default similarity threshold for topic detection.
   */
  val DEFAULT_SIMILARITY_THRESHOLD: Double = 0.5

  /**
   * Default batch size for embedding requests.
   */
  val DEFAULT_BATCH_SIZE: Int = 50
}
