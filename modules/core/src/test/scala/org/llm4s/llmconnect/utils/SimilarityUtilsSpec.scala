package org.llm4s.llmconnect.utils

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class SimilarityUtilsSpec extends AnyFunSuite with Matchers {

  test("cosine similarity of identical vectors should be 1.0") {
    val vec = Seq(1.0, 2.0, 3.0)
    SimilarityUtils.cosineSimilarity(vec, vec) shouldBe 1.0
  }

  test("cosine similarity of orthogonal vectors should be 0.0") {
    val vec1 = Seq(1.0, 0.0)
    val vec2 = Seq(0.0, 1.0)
    SimilarityUtils.cosineSimilarity(vec1, vec2) shouldBe 0.0
  }

  test("cosine similarity of opposite vectors should be -1.0") {
    val vec1 = Seq(1.0, 2.0, 3.0)
    val vec2 = Seq(-1.0, -2.0, -3.0)
    SimilarityUtils.cosineSimilarity(vec1, vec2) shouldBe -1.0
  }

  test("cosine similarity of similar vectors should be positive") {
    val vec1 = Seq(1.0, 2.0, 3.0)
    val vec2 = Seq(2.0, 4.0, 6.0) // Parallel to vec1
    SimilarityUtils.cosineSimilarity(vec1, vec2) shouldBe 1.0 // Same direction
  }

  test("cosine similarity handles different magnitude vectors") {
    val vec1 = Seq(1.0, 0.0, 0.0)
    val vec2 = Seq(100.0, 0.0, 0.0)
    SimilarityUtils.cosineSimilarity(vec1, vec2) shouldBe 1.0 // Same direction
  }

  test("cosine similarity with unit vectors") {
    val sqrt2 = math.sqrt(2) / 2
    val vec1  = Seq(1.0, 0.0)
    val vec2  = Seq(sqrt2, sqrt2)
    // 45 degree angle, cosine should be ~0.707
    SimilarityUtils.cosineSimilarity(vec1, vec2) shouldBe (sqrt2 +- 0.001)
  }

  test("a vector's cosine similarity with itself is exactly 1.0, whatever its components") {
    // sqrt(2) * sqrt(2) is 2.0000000000000004, so dividing by the product of the two norms gave 0.9999999999999998
    SimilarityUtils.cosineSimilarity(Seq(1.0, 1.0), Seq(1.0, 1.0)) shouldBe 1.0
    val random  = new scala.util.Random(7)
    val vectors = Seq.fill(200)(Seq.fill(64)(random.nextGaussian()))
    vectors.filter(v => SimilarityUtils.cosineSimilarity(v, v) != 1.0) shouldBe empty
  }

  test("the cosine similarity of parallel vectors never exceeds 1.0 nor falls below -1.0") {
    val random  = new scala.util.Random(11)
    val vectors = Seq.fill(200)(Seq.fill(64)(random.nextGaussian()))
    all(vectors.map(v => SimilarityUtils.cosineSimilarity(v, v.map(_ * 3.0)))) should be <= 1.0
    all(vectors.map(v => SimilarityUtils.cosineSimilarity(v, v.map(_ * -3.0)))) should be >= -1.0
  }

  test("vectors whose squared norms multiply past a Double's range still score about 1.0 against themselves") {
    // 1e100 squared and summed is 2e200, and 2e200 * 2e200 overflows; 1e-100 underflows to 0.0 the same way
    Seq(Seq(1e100, 1e100), Seq(1e-100, 1e-100)).foreach { v =>
      SimilarityUtils.cosineSimilarity(v, v) shouldBe (1.0 +- 1e-12)
      SimilarityUtils.cosineSimilarity(v, v.map(-_)) shouldBe (-1.0 +- 1e-12)
    }
  }

  test("a zero vector still has no cosine similarity: NaN, which callers treat as no match") {
    SimilarityUtils.cosineSimilarity(Seq(0.0, 0.0), Seq(1.0, 0.0)).isNaN shouldBe true
  }
}
