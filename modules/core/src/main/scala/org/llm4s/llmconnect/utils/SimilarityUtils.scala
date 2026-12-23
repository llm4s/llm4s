package org.llm4s.llmconnect.utils

/** Vector similarity utilities for embedding comparison. */
private[llm4s] object SimilarityUtils {

  /**
   * Compute the cosine similarity between two vectors.
   *
   * @param vec1 first vector
   * @param vec2 second vector (must have the same length as `vec1`)
   * @return similarity score in the range [-1.0, 1.0], where 1.0 indicates identical direction
   */
  def cosineSimilarity(vec1: Seq[Double], vec2: Seq[Double]): Double = {
    val dot  = vec1.zip(vec2).map { case (a, b) => a * b }.sum
    val sumA = vec1.map(x => x * x).sum
    val sumB = vec2.map(x => x * x).sum
    // One square root of the product, not the product of two roots (#4103): sqrt(x * x) is exactly x, so a vector
    // scores exactly 1.0 against itself, where sqrt(2) * sqrt(2) made (1, 1) score 0.9999999999999998 and miss a
    // threshold of 1.0. Two roots only when the product would overflow or underflow. Clamped, as rounding can still
    // put parallel vectors a hair past 1.0; a zero vector still gives NaN.
    val product = sumA * sumB
    val norms =
      if (product.isInfinite || (product == 0.0 && sumA != 0.0 && sumB != 0.0)) math.sqrt(sumA) * math.sqrt(sumB)
      else math.sqrt(product)
    math.max(-1.0, math.min(1.0, dot / norms))
  }
}
