package org.llm4s.vectorstore

import org.llm4s.error.{ CancelledError, ProcessingError }
import org.llm4s.reranker.{ RerankRequest, Reranker }
import org.llm4s.types.{ AsyncResult, Result }

import scala.concurrent.{ ExecutionContext, Future }
import scala.util.control.NonFatal

/**
 * Asynchronous Hybrid Searcher.
 *
 * Provides unified, non-blocking search over both vector embeddings (semantic similarity)
 * and keyword indexes (BM25 term matching). Features complete architectural
 * concurrency—vector search and keyword search execute in parallel across independent
 * blocking thread configurations, optimizing latency during RRF/Weighted queries.
 */
final class AsyncHybridSearcher private (
  val vectorStore: AsyncVectorStore,
  val keywordIndex: AsyncKeywordIndex,
  val defaultStrategy: FusionStrategy,
  val legFailurePolicy: LegFailurePolicy = LegFailurePolicy.Degrade
) {

  /** This searcher with `policy` for a fused search one of whose legs fails, as `HybridSearcher.withLegFailurePolicy`. */
  def withLegFailurePolicy(policy: LegFailurePolicy): AsyncHybridSearcher =
    new AsyncHybridSearcher(vectorStore, keywordIndex, defaultStrategy, policy)

  def search(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int = 10,
    strategy: FusionStrategy = defaultStrategy,
    filter: Option[MetadataFilter] = None
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] =
    strategy match {
      case FusionStrategy.VectorOnly =>
        searchVectorOnly(queryEmbedding, topK, filter)

      case FusionStrategy.KeywordOnly =>
        searchKeywordOnly(queryText, topK, filter)

      case rrf: FusionStrategy.RRF =>
        searchWithRRF(queryEmbedding, queryText, topK, rrf.k, filter)

      case ws: FusionStrategy.WeightedScore =>
        searchWithWeightedScore(queryEmbedding, queryText, topK, ws.vectorWeight, ws.keywordWeight, filter)
    }

  def searchWithReranking(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int = 10,
    rerankTopK: Int = 50,
    strategy: FusionStrategy = defaultStrategy,
    filter: Option[MetadataFilter] = None,
    reranker: Option[Reranker] = None
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] =
    // 1. Await concurrent candidates
    search(queryEmbedding, queryText, HybridSearcher.candidateCount(topK, rerankTopK, reranker), strategy, filter)
      .flatMap {
        case Left(err)         => Future.successful(Left(err))
        case Right(candidates) =>
          // 2. Apply reranking if provided
          reranker match {
            case Some(r) =>
              val request = RerankRequest(
                query = queryText,
                documents = candidates.map(_.content),
                topK = Some(topK)
              )
              // Assuming r.rerank returns Future-wrapped Result (AsyncResult) in an async architecture
              // but if it is synchronous Result, wrap it:
              Future(r.rerank(request))
                .recover { case ex: Throwable =>
                  Left(
                    CancelledError
                      .fromThrowable(ex, "reranking")
                      .getOrElse(ProcessingError("reranking", s"Reranking failed: ${ex.getMessage}"))
                  )
                }
                .map {
                  case Left(err)       => Left(err)
                  case Right(response) => RerankMapping.applyRerank(candidates, response.results)
                }
            case None =>
              Future.successful(Right(candidates.take(topK)))
          }
      }

  def searchVectorOnly(
    queryEmbedding: Array[Float],
    topK: Int = 10,
    filter: Option[MetadataFilter] = None
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] =
    vectorStore.search(queryEmbedding, topK, filter).map { result =>
      result.map { scoredList =>
        scoredList.map { scored =>
          HybridSearchResult(
            id = scored.record.id,
            content = scored.record.content.getOrElse(""),
            score = scored.score,
            vectorScore = Some(scored.score),
            keywordScore = None,
            metadata = scored.record.metadata
          )
        }
      }
    }

  def searchKeywordOnly(
    queryText: String,
    topK: Int = 10,
    filter: Option[MetadataFilter] = None
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] =
    keywordIndex.searchWithHighlights(queryText, topK, filter = filter).map { result =>
      result.map { keywordList =>
        keywordList.map { ksr =>
          HybridSearchResult(
            id = ksr.id,
            content = ksr.content,
            score = ksr.score,
            vectorScore = None,
            keywordScore = Some(ksr.score),
            metadata = ksr.metadata,
            highlights = ksr.highlights
          )
        }
      }
    }

  private def searchWithRRF(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    k: Int,
    filter: Option[MetadataFilter]
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] = {

    // FIRE CONCURRENTLY: The JVM dispatches these to independent threads immediately
    val vectorFuture = leg("vector-search")(vectorStore.search(queryEmbedding, HybridFusion.candidates(topK), filter))
    val keywordFuture =
      leg("keyword-search")(
        keywordIndex.searchWithHighlights(queryText, HybridFusion.candidates(topK), filter = filter)
      )

    // Await both futures (non-blocking yield)
    for {
      vEither <- vectorFuture
      kEither <- keywordFuture
    } yield HybridLegs.combine(vEither, kEither, legFailurePolicy).map { case (vectorResults, keywordResults) =>
      // the same arithmetic as HybridSearcher, ties included (#3006)
      HybridFusion.rrf(vectorResults, keywordResults, topK, k)
    }
  }

  private def searchWithWeightedScore(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    vectorWeight: Double,
    keywordWeight: Double,
    filter: Option[MetadataFilter]
  )(implicit ec: ExecutionContext): AsyncResult[Seq[HybridSearchResult]] = {

    // FIRE CONCURRENTLY
    val vectorFuture = leg("vector-search")(vectorStore.search(queryEmbedding, HybridFusion.candidates(topK), filter))
    val keywordFuture =
      leg("keyword-search")(
        keywordIndex.searchWithHighlights(queryText, HybridFusion.candidates(topK), filter = filter)
      )

    for {
      vEither <- vectorFuture
      kEither <- keywordFuture
    } yield HybridLegs.combine(vEither, kEither, legFailurePolicy).map { case (vectorResults, keywordResults) =>
      // the same normalisation and tie order as HybridSearcher (#3006)
      HybridFusion.weighted(vectorResults, keywordResults, topK, vectorWeight, keywordWeight)
    }
  }

  /**
   * One leg of a fused search. A leg that throws, or whose `Future` fails, becomes a `Left`, so that
   * `legFailurePolicy` applies to it as to a returned error. A cancellation is not a failed leg: it stays a
   * failed `Future`.
   */
  private def leg[A](operation: String)(search: => AsyncResult[A])(implicit ec: ExecutionContext): AsyncResult[A] =
    Future.delegate(search).recover {
      case NonFatal(ex) if !CancelledError.isCancellation(ex) =>
        val failed: Result[A] = Left(ProcessingError(operation, ex.getMessage, Some(ex)))
        failed
    }

  def close(): Unit = {
    vectorStore.close()
    keywordIndex.close()
  }
}

object AsyncHybridSearcher {
  def apply(
    vectorStore: AsyncVectorStore,
    keywordIndex: AsyncKeywordIndex,
    defaultStrategy: FusionStrategy = FusionStrategy.default
  ): AsyncHybridSearcher = new AsyncHybridSearcher(vectorStore, keywordIndex, defaultStrategy)

  def apply(syncSearcher: HybridSearcher): AsyncHybridSearcher =
    new AsyncHybridSearcher(
      AsyncVectorStore(syncSearcher.vectorStore),
      AsyncKeywordIndex(syncSearcher.keywordIndex),
      syncSearcher.defaultStrategy,
      syncSearcher.legFailurePolicy
    )
}
