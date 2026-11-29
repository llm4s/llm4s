package org.llm4s.rag

import org.llm4s.llmconnect.model.TokenUsage

/**
 * Reranking strategy for RAG pipeline.
 */
sealed trait RerankingStrategy

object RerankingStrategy {

  /** No reranking - use fusion scores directly */
  case object None extends RerankingStrategy

  /** Use Cohere's cross-encoder reranking API */
  final case class Cohere(model: String = "rerank-english-v3.0") extends RerankingStrategy

  /** Use LLM as judge for reranking */
  case object LLM extends RerankingStrategy
}

/**
 * Result from RAG search operation.
 *
 * @param id Chunk identifier
 * @param content The text content of the chunk
 * @param score Combined relevance score
 * @param metadata Additional metadata (source, docId, etc.)
 * @param vectorScore Optional vector similarity score
 * @param keywordScore Optional keyword match score
 */
final case class RAGSearchResult(
  id: String,
  content: String,
  score: Double,
  metadata: Map[String, String] = Map.empty,
  vectorScore: Option[Double] = None,
  keywordScore: Option[Double] = None
)

/**
 * Result from RAG answer generation.
 *
 * @param answer The generated answer text
 * @param question The original question
 * @param contexts The chunks used as context for generation
 * @param usage Optional token usage statistics
 * @param metrics The query's stage durations, candidate and chunk counts, tokens and cost (#2734); `RAG` always sets it
 * @param citations the numbers of the contexts the answer cites as `[n]` (from 1, `contexts(n - 1)`), each once, in
 *                  the order the answer first cites them; a number with no context is left out (#3024)
 * @param droppedForBudget the retrieved contexts left out, lowest-ranked first, so the prompt fits its token budget
 *                         (`RAGAnswerContext.tokenBudget`), in rank order (#3024)
 * @param droppedAsDuplicates the retrieved contexts left out as repeats of a higher-ranked one
 *                            (`RAGAnswerContext.deduplication`), in rank order (#3024)
 */
final case class RAGAnswerResult(
  answer: String,
  question: String,
  contexts: Seq[RAGSearchResult],
  usage: Option[TokenUsage] = None,
  metrics: Option[RAGQueryMetrics] = None,
  citations: Seq[Int] = Seq.empty,
  droppedForBudget: Seq[RAGSearchResult] = Seq.empty,
  droppedAsDuplicates: Seq[RAGSearchResult] = Seq.empty
) {

  /** The contexts the answer cites, in the order of [[citations]]. */
  def citedContexts: Seq[RAGSearchResult] = citations.flatMap(n => contexts.lift(n - 1))
}

/**
 * RAG pipeline statistics.
 *
 * @param documentCount Number of documents indexed
 * @param chunkCount Number of chunks indexed
 * @param vectorCount Number of vectors in store
 */
final case class RAGStats(
  documentCount: Int,
  chunkCount: Int,
  vectorCount: Long
)

/**
 * A chunk as `RAG` indexed it: the id its records are stored under, which is the `id` a search result for it carries.
 *
 * @param id      the stored id: `<documentId>-chunk-<index>`, or, in a collection of a permission-aware `SearchIndex`,
 *                the id that index gives it (`coll-<collectionId>-<documentId>-chunk-<index>` for `PgSearchIndex`)
 * @param index   the chunk's position in its document, from 0
 * @param content the chunk's text
 */
final case class IndexedChunk(
  id: String,
  index: Int,
  content: String
)
