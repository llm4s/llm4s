package org.llm4s.rag

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ FusionStrategy, MetadataFilter }

/**
 * How one [[RAG]] query retrieves (#3022): taken by the `RAGQueryOptions` overloads of `query`, `queryWithAnswer`,
 * `queryWithAnswerStreaming` and their permission variants, beside the forms that take only a `topK`.
 *
 * {{{
 * import org.llm4s.vectorstore.MetadataFilter
 *
 * val options = RAGQueryOptions()
 *   .withFilter(MetadataFilter.Equals("lang", "en"))
 *   .withMinScore(0.75)
 *   .withTopK(3)
 * rag.queryWithAnswer("How do refunds work?", options)
 * }}}
 *
 * @param topK            how many results to return, at least 1; the config's `topK` when `None`
 * @param filter          a metadata filter every result must match, applied inside the store's search, vector and
 *                        keyword alike (`HybridSearcher.search`'s filter, `SearchIndex.query`'s `additionalFilter`)
 * @param minScore        the lowest vector similarity a result may have, from 0 to 1, on the scale every store scores
 *                        with since #3006: `(1 + cos) / 2`, so 0.5 is an unrelated chunk and 1 the same direction as
 *                        the query. It is compared with a result's `vectorScore`, not its fused `score`, whose scale
 *                        depends on the fusion strategy (RRF's is rank-based) and the reranker: a hit the keyword
 *                        search found and the vector search did not has no vector score and is dropped. It is applied
 *                        to the fused candidates before the reranker, so the reranker never orders a chunk below it.
 *                        A `KeywordOnly` pipeline has no vector scores, so a minimum score there is a
 *                        `ValidationError`.
 * @param noContextAnswer the answer `queryWithAnswer` and its variants return when nothing is retrieved (an empty
 *                        store, a filter nothing matches, a minimum score nothing reaches) instead of asking the model
 *                        with no context: the result has no contexts and no usage, and no model call is made
 */
@Experimental
final case class RAGQueryOptions private (
  topK: Option[Int],
  filter: Option[MetadataFilter],
  minScore: Option[Double],
  noContextAnswer: String
) {

  /** Returns at most `k` results, at least 1. */
  def withTopK(k: Int): RAGQueryOptions = copy(topK = Some(k))

  /** Returns at most `k` results, or the config's `topK` for `None`. */
  def withTopK(k: Option[Int]): RAGQueryOptions = copy(topK = k)

  /** Only results whose metadata matches `filter`. */
  def withFilter(filter: MetadataFilter): RAGQueryOptions = copy(filter = Some(filter))

  /** Only results whose metadata matches `filter`, or every result for `None`. */
  def withFilter(filter: Option[MetadataFilter]): RAGQueryOptions = copy(filter = filter)

  /** Only results with a vector similarity of at least `score`, from 0 to 1 (see the class). */
  def withMinScore(score: Double): RAGQueryOptions = copy(minScore = Some(score))

  /** Only results with a vector similarity of at least `score`, or no minimum for `None`. */
  def withMinScore(score: Option[Double]): RAGQueryOptions = copy(minScore = score)

  /** The answer returned without a model call when nothing is retrieved. */
  def withNoContextAnswer(answer: String): RAGQueryOptions = copy(noContextAnswer = answer)
}

@Experimental
object RAGQueryOptions {

  /** The answer given, without asking the model, when a query retrieves nothing; [[RAGQueryOptions.withNoContextAnswer]] replaces it. */
  val DefaultNoContextAnswer: String = "I could not find anything relevant to the question in the indexed documents."

  /** Every option at its default: the config's `topK`, no filter, no minimum score. */
  val default: RAGQueryOptions = apply()

  def apply(
    topK: Option[Int] = None,
    filter: Option[MetadataFilter] = None,
    minScore: Option[Double] = None,
    noContextAnswer: String = DefaultNoContextAnswer
  ): RAGQueryOptions =
    new RAGQueryOptions(topK, filter, minScore, noContextAnswer)

  /** `options`' minimum score checked: finite, from 0 to 1, and only where there are vector scores to compare. */
  private[rag] def validMinScore(options: RAGQueryOptions, fusion: FusionStrategy): Result[Option[Double]] =
    options.minScore match {
      case None => Right(None)
      case Some(s) if s.isNaN || s < 0.0 || s > 1.0 =>
        Left(ValidationError.invalid("minScore", s"must be from 0 to 1, the (1 + cos) / 2 vector similarity, got $s"))
      case Some(_) if fusion == FusionStrategy.KeywordOnly =>
        Left(
          ValidationError.invalid(
            "minScore",
            "a KeywordOnly pipeline has no vector scores to compare it with: use a fusion strategy with vector search"
          )
        )
      case some => Right(some)
    }

  /** The candidates at or above `minScore`, by vector score; all of them with no minimum. */
  private[rag] def aboveMinimum[A](candidates: Seq[A], minScore: Option[Double])(
    vectorScore: A => Option[Double]
  ): Seq[A] =
    minScore.fold(candidates)(min => candidates.filter(c => vectorScore(c).exists(_ >= min)))
}
