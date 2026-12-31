package org.llm4s.rag

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ HybridSearchResult, SearchScores }

/**
 * Whether [[RAG]] picks its `topK` results for variety as well as relevance (#4643). Without it the top `topK` are the
 * `topK` most relevant, which in a corpus with repeats (the same paragraph in several versions of a document, a FAQ
 * answered on three pages) can be one passage several times over, leaving no room for a second source.
 *
 * {{{
 * RAGConfig.default.withDiversification(Diversification.mmr(lambda = 0.5, candidates = 20))
 * }}}
 *
 * It applies to `query`, `queryWithAnswer` and their streaming forms. A pipeline with a `SearchIndex` refuses it when
 * it is built, since the candidates' embeddings would be read without the user's authorization.
 */
@Experimental
enum Diversification {

  /** The `topK` most relevant results, in order. */
  case Off

  /**
   * Maximal marginal relevance (Carbonell and Goldstein, 1998). The search fetches `candidates` results (at least
   * `topK`; with a reranker, at least its `rerankTopK`, reranked to `candidates`), and `topK` are picked from them one
   * at a time: the most relevant first, then each time the candidate with the highest
   * `lambda * relevance - (1 - lambda) * similarity`, where relevance is the candidate's score scaled so that the
   * candidates span 0 to 1, and similarity is the highest cosine similarity of its embedding to one already picked.
   * `lambda` 1 is plain relevance order, 0 the most varied. The results come in the order they were picked, with the
   * scores the search gave them.
   *
   * The embeddings are read from the vector store in one `getBatch`; a candidate the store does not return counts as
   * similar to none. `lambda` must be from 0 to 1, `candidates` from 1 to [[Diversification.MaxCandidates]], or the
   * pipeline's build fails.
   */
  case Mmr(lambda: Double, candidates: Int)
}

@Experimental
object Diversification {

  /** Maximal marginal relevance, by default balancing relevance and variety evenly over 20 candidates. */
  def mmr(lambda: Double = 0.5, candidates: Int = 20): Diversification = Mmr(lambda, candidates)

  /** The most candidates maximal marginal relevance picks from. */
  val MaxCandidates: Int = 200
}

/** Picks results by [[Diversification]] (#4643). Pure but for the one read of the candidates' embeddings. */
private[rag] object Diversify {

  /** A refused setting, when the pipeline is built: out of range, or on a pipeline with a `SearchIndex`. */
  def checked(config: RAGConfig): Result[Unit] =
    config.diversification match {
      case Diversification.Off => Right(())
      case Diversification.Mmr(lambda, candidates) =>
        if (!(lambda >= 0.0 && lambda <= 1.0))
          Left(ValidationError("diversification.lambda", s"must be from 0 to 1, got $lambda"))
        else if (candidates < 1 || candidates > Diversification.MaxCandidates)
          Left(
            ValidationError(
              "diversification.candidates",
              s"must be from 1 to ${Diversification.MaxCandidates}, got $candidates"
            )
          )
        else if (config.searchIndex.isDefined)
          Left(
            ConfigurationError(
              "Diversification is not available on a RAG built with .withSearchIndex: the candidates' embeddings " +
                "would be read without the user's authorization (#4643)."
            )
          )
        else Right(())
    }

  /** How many results the search ranks before `topK` are picked from them. */
  def pool(diversification: Diversification, topK: Int): Int =
    diversification match {
      case Diversification.Off                => topK
      case Diversification.Mmr(_, candidates) => math.max(candidates, topK)
    }

  /**
   * `topK` of `ranked` (best first), as `diversification` picks them; `embeddings` reads the candidates' vectors, by
   * id, once, and only when there is a choice to make.
   */
  def select(ranked: Seq[HybridSearchResult], topK: Int, diversification: Diversification)(
    embeddings: Seq[String] => Result[Map[String, Array[Float]]]
  ): Result[Seq[HybridSearchResult]] =
    diversification match {
      case Diversification.Mmr(lambda, _) if ranked.size > topK && topK > 0 && lambda < 1.0 =>
        embeddings(ranked.map(_.id).distinct).map(vectors =>
          mmr(ranked, topK, lambda, ranked.map(r => vectors.get(r.id)))
        )
      case _ => Right(ranked.take(topK))
    }

  /** Maximal marginal relevance over `ranked`, whose embeddings are `vectors`, in the same order. */
  def mmr(
    ranked: Seq[HybridSearchResult],
    topK: Int,
    lambda: Double,
    vectors: Seq[Option[Array[Float]]]
  ): Seq[HybridSearchResult] = {
    val n         = ranked.size
    val scores    = ranked.map(_.score).toArray
    val (lo, hi)  = (scores.min, scores.max)
    val relevance = scores.map(s => if (hi > lo) (s - lo) / (hi - lo) else 1.0)
    // the highest similarity of each candidate to one already picked; 0 until one is
    val nearest = Array.fill(n)(0.0)
    val picked  = Array.fill(n)(false)
    def similarity(a: Int, b: Int): Double =
      (for {
        x <- vectors(a)
        y <- vectors(b)
        c <- SearchScores.cosine(x, y)
      } yield math.max(0.0, c)).getOrElse(0.0)

    val order = Vector.newBuilder[Int]
    (0 until math.min(topK, n)).foreach { round =>
      // the most relevant first; then the best trade, ties going to the higher-ranked
      val next =
        if (round == 0) relevance.indices.filterNot(picked).maxBy(relevance)
        else
          (0 until n).filterNot(picked).maxBy(j => (lambda * relevance(j) - (1.0 - lambda) * nearest(j), -j))
      picked(next) = true
      order += next
      (0 until n).filterNot(picked).foreach(j => nearest(j) = math.max(nearest(j), similarity(j, next)))
    }
    order.result().map(ranked)
  }
}
