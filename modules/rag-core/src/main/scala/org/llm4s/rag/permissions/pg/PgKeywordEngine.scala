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
   * @param k1 term frequency saturation, 0.1 to 10
   * @param b length normalisation, 0 to 1
   */
  final case class Bm25(k1: Double = 1.2, b: Double = 0.75) extends PgKeywordEngine
}
