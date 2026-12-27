package org.llm4s.vectorstore

/**
 * The one score scale every [[VectorStore]] returns from `search` (#3006): cosine similarity `cos` in `[-1, 1]`
 * mapped to `(1 + cos) / 2` in `[0, 1]`, so identical vectors score 1, orthogonal ones 0.5 and opposite ones 0, on
 * SQLite, Postgres, Qdrant, Elasticsearch, OpenSearch and Redis alike. A score threshold, or a weight in hybrid
 * fusion, then means the same on every backend.
 *
 * A non-finite similarity (a zero vector has no direction, and pgvector's cosine distance to it is `NaN`) scores 0:
 * it matches nothing, rather than failing the whole search.
 */
private[llm4s] object VectorScores {

  /** `(1 + cosine) / 2`, clamped to `[0, 1]`; 0 for a non-finite `cosine`. */
  def fromCosine(cosine: Double): Double =
    if (cosine.isNaN || cosine.isInfinite) 0.0 else clamp((1.0 + cosine) / 2.0)

  /** `(1 + cosine) / 2` from a cosine distance `1 - cosine` in `[0, 2]` (pgvector's `<=>`, Redis's `COSINE`). */
  def fromCosineDistance(distance: Double): Double =
    if (distance.isNaN || distance.isInfinite) 0.0 else clamp(1.0 - distance / 2.0)

  /** `score` clamped to `[0, 1]`, 0 when it is not finite. */
  def clamp(score: Double): Double =
    if (score.isNaN || score.isInfinite) 0.0 else math.max(0.0, math.min(1.0, score))
}
