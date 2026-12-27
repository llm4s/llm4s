package org.llm4s.vectorstore

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result

/**
 * Which documents a PostgreSQL keyword query finds (#4291), by how many of its terms they hold. A term is a word of
 * the query, or a `"quoted phrase"`; words the text search configuration drops (stop words) are none. In each mode a
 * document holding a word or phrase written with `-` before it is left out.
 */
enum KeywordMatch {

  /** At least one term. Documents are ranked by the terms they hold, a rare one counting more than a common one. */
  case AnyTerm

  /**
   * Every term, unless the query says `or`: `websearch_to_tsquery`, ranked with `ts_rank_cd`. The default. Precise for a
   * few chosen words; a question asked in full often finds nothing.
   */
  case AllTerms

  /** At least `terms` of the terms, or all of them when the query has fewer. Ranked as [[AnyTerm]] is. */
  case AtLeast(terms: Int)
}

/**
 * How [[PgKeywordIndex]] and `PgSearchIndex.keywordQuery` match and rank (#4291). It is read by each search and stored
 * nowhere: changing it needs no new index and no indexing again.
 *
 * @param matching which documents a query finds
 * @param maxCandidates the most documents a search ranks, which bounds its time on a table of any size. The query's
 *                      rarest terms choose them; more common ones do when those find fewer than `topK`. When a query
 *                      of only common words matches more than this, the best of the first `maxCandidates` are returned.
 *                      A `topK` above it raises it. Not used by [[KeywordMatch.AllTerms]].
 * @param lengthNormalization how much a long document's score is lowered, from 0 (not at all) to 1; BM25's `b`. Not
 *                            used by [[KeywordMatch.AllTerms]].
 */
final class PgKeywordSearchOptions private (
  val matching: KeywordMatch,
  val maxCandidates: Int,
  val lengthNormalization: Double
) {
  private def copy(
    matching: KeywordMatch = matching,
    maxCandidates: Int = maxCandidates,
    lengthNormalization: Double = lengthNormalization
  ) = new PgKeywordSearchOptions(matching, maxCandidates, lengthNormalization)

  def withMatching(value: KeywordMatch): PgKeywordSearchOptions      = copy(matching = value)
  def withMaxCandidates(value: Int): PgKeywordSearchOptions          = copy(maxCandidates = value)
  def withLengthNormalization(value: Double): PgKeywordSearchOptions = copy(lengthNormalization = value)

  /** These options, or a `Left` naming the value that is out of range; checked when an index is created with them. */
  private[llm4s] def validated(operation: String): Result[PgKeywordSearchOptions] = {
    val problem = matching match {
      case KeywordMatch.AtLeast(n) if n < 1 => Some(s"KeywordMatch.AtLeast needs at least 1 term, not $n")
      case _ if maxCandidates < 1           => Some(s"maxCandidates must be at least 1, not $maxCandidates")
      case _ if !(lengthNormalization >= 0 && lengthNormalization <= 1) =>
        Some(s"lengthNormalization must be between 0 and 1, not $lengthNormalization")
      case _ => None
    }
    problem.map(ProcessingError(operation, _)).toLeft(this)
  }

  override def equals(other: Any): Boolean = other match {
    case o: PgKeywordSearchOptions =>
      matching == o.matching && maxCandidates == o.maxCandidates && lengthNormalization == o.lengthNormalization
    case _ => false
  }

  override def hashCode: Int = (matching, maxCandidates, lengthNormalization).##

  override def toString: String =
    s"PgKeywordSearchOptions(matching=$matching, maxCandidates=$maxCandidates, lengthNormalization=$lengthNormalization)"
}

object PgKeywordSearchOptions {

  /**
   * The defaults: every term must match. The other modes rank at most 2,000 documents, with BM25's usual length
   * normalisation, 0.75.
   */
  val default: PgKeywordSearchOptions = new PgKeywordSearchOptions(KeywordMatch.AllTerms, 2000, 0.75)

  def apply(): PgKeywordSearchOptions = default
}
