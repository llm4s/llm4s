package org.llm4s.rag.permissions.pg

/** What answers [[PgSearchIndex.keywordQuery]]; choose one with [[PgSearchIndex.withKeywordEngine]]. */
sealed trait PgKeywordEngine

object PgKeywordEngine {

  /** Stock PostgreSQL full-text search, as the index's `PgKeywordSearchOptions` say. The default. */
  case object FullText extends PgKeywordEngine

  /**
   * BM25 ranking through the pg_textsearch extension, 1.6.1 or later: PostgreSQL 17 or later, with the library in
   * `shared_preload_libraries`. A query means what it means to `KeywordMatch.AnyTerm`: a chunk holding any wanted
   * word or phrase matches, and an excluded one never does. The index's `PgKeywordSearchOptions` do not apply.
   * A word's rarity is counted over all chunks, including those the caller may not read.
   *
   * Start from `Bm25()` and change it with `withK1` and `withB`.
   *
   * @param k1 term frequency saturation, 0.1 to 10
   * @param b length normalisation, 0 to 1
   */
  final class Bm25 private (val k1: Double, val b: Double) extends PgKeywordEngine {

    def withK1(value: Double): Bm25 = new Bm25(value, b)
    def withB(value: Double): Bm25  = new Bm25(k1, value)

    override def equals(other: Any): Boolean = other match {
      case o: Bm25 => k1 == o.k1 && b == o.b
      case _       => false
    }

    override def hashCode: Int    = (k1, b).##
    override def toString: String = s"Bm25(k1=$k1, b=$b)"
  }

  object Bm25 {

    /** k1 of 1.2 and b of 0.75, the usual BM25 values. */
    val default: Bm25 = new Bm25(1.2, 0.75)

    def apply(): Bm25 = default
  }
}
