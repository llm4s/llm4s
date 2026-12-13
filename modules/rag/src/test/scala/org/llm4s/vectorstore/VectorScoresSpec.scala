package org.llm4s.vectorstore

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class VectorScoresSpec extends AnyFlatSpec with Matchers {

  private val Tolerance = 1e-9

  private val cosineGrid: Seq[Double] = (-10 to 10).map(_ / 10.0)

  // =========================================================================
  // fromCosine
  // =========================================================================

  "VectorScores.fromCosine" should "map identical, orthogonal and opposite vectors to 1, 0.5 and 0" in {
    VectorScores.fromCosine(1.0) shouldBe 1.0
    VectorScores.fromCosine(0.0) shouldBe 0.5
    VectorScores.fromCosine(-1.0) shouldBe 0.0
  }

  it should "clamp a cosine outside [-1, 1]" in {
    VectorScores.fromCosine(1.5) shouldBe 1.0
    VectorScores.fromCosine(-3.0) shouldBe 0.0
  }

  it should "score NaN and both infinities 0, positive infinity included" in {
    VectorScores.fromCosine(Double.NaN) shouldBe 0.0
    VectorScores.fromCosine(Double.PositiveInfinity) shouldBe 0.0
    VectorScores.fromCosine(Double.NegativeInfinity) shouldBe 0.0
  }

  // =========================================================================
  // fromCosineDistance
  // =========================================================================

  "VectorScores.fromCosineDistance" should "map distances 0, 1 and 2 to 1, 0.5 and 0" in {
    VectorScores.fromCosineDistance(0.0) shouldBe 1.0
    VectorScores.fromCosineDistance(1.0) shouldBe 0.5
    VectorScores.fromCosineDistance(2.0) shouldBe 0.0
  }

  it should "clamp a distance outside [0, 2]" in {
    VectorScores.fromCosineDistance(3.0) shouldBe 0.0
    VectorScores.fromCosineDistance(-1.0) shouldBe 1.0
  }

  it should "score a non-finite distance 0" in {
    VectorScores.fromCosineDistance(Double.NaN) shouldBe 0.0
    VectorScores.fromCosineDistance(Double.PositiveInfinity) shouldBe 0.0
    VectorScores.fromCosineDistance(Double.NegativeInfinity) shouldBe 0.0
  }

  // =========================================================================
  // clamp
  // =========================================================================

  "VectorScores.clamp" should "leave a score inside [0, 1] unchanged" in {
    VectorScores.clamp(0.0) shouldBe 0.0
    VectorScores.clamp(0.42) shouldBe 0.42
    VectorScores.clamp(1.0) shouldBe 1.0
  }

  it should "clamp a score outside [0, 1]" in {
    VectorScores.clamp(-0.1) shouldBe 0.0
    VectorScores.clamp(1.7) shouldBe 1.0
  }

  it should "score a non-finite value 0" in {
    VectorScores.clamp(Double.NaN) shouldBe 0.0
    VectorScores.clamp(Double.PositiveInfinity) shouldBe 0.0
    VectorScores.clamp(Double.NegativeInfinity) shouldBe 0.0
  }

  // =========================================================================
  // Consistency
  // =========================================================================

  "VectorScores" should "agree with core's SearchScores.fromCosine over [-1, 1]" in {
    cosineGrid.foreach { c =>
      withClue(s"cosine $c: ") {
        VectorScores.fromCosine(c) shouldBe SearchScores.fromCosine(c).get
      }
    }
  }

  it should "give a cosine distance the score of the cosine it comes from" in {
    cosineGrid.foreach { c =>
      withClue(s"cosine $c: ") {
        VectorScores.fromCosineDistance(1.0 - c) shouldBe VectorScores.fromCosine(c) +- Tolerance
      }
    }
  }
}
