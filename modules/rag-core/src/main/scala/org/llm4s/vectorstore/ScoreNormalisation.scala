package org.llm4s.vectorstore

/**
 * Maps one channel's raw scores into `[0, 1]` for [[FusionStrategy.WeightedScore]] (#3006).
 *
 *  - Vector scores are already on one scale on every store, `(1 + cos) / 2` ([[VectorScores]]), and are kept as they
 *    are: a weak match stays weak, rather than being stretched to fill the range.
 *  - Keyword scores (BM25 on SQLite, `ts_rank` on Postgres) have no fixed scale, so each is saturated against the
 *    channel's median: `s / (s + median)`. A hit at the median scores 0.5, better hits approach 1 and weaker ones
 *    approach 0, whatever the backend's units. A channel's only hit, or hits that all score the same, score 0.5 -
 *    not the full 1.0 that min-max gave them, which let one marginal keyword hit count as much as a perfect match.
 *
 * A chunk a channel did not find scores 0 there; any hit with a positive score scores above 0 (#1318).
 */
private[vectorstore] object ScoreNormalisation {

  /** Vector scores, kept on their shared scale (clamped to `[0, 1]`). */
  def vector: Double => Double = VectorScores.clamp

  /** A saturating normaliser for the keyword scores `scores`. */
  def keyword(scores: Seq[Double]): Double => Double = {
    val positive = scores.filter(s => s > 0 && !s.isNaN && !s.isInfinite).sorted
    if (positive.isEmpty) _ => 0.0
    else {
      val median = positive(positive.size / 2)
      s => if (s <= 0 || s.isNaN) 0.0 else if (s.isInfinite) 1.0 else s / (s + median)
    }
  }
}
