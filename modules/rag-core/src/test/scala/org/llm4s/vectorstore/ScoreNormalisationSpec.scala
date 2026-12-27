package org.llm4s.vectorstore

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

/**
 * The invariants of [[ScoreNormalisation]], which [[FusionStrategy.WeightedScore]] relies on (#1318, #3006): vector
 * scores keep their shared scale, keyword scores are saturated against the channel's median, a genuine hit never
 * scores like a miss, and a lone or tied keyword hit no longer counts as a perfect match.
 */
class ScoreNormalisationSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 200)

  private val Tolerance = 1e-9

  private val genPositive: Gen[Double]      = Gen.choose(1e-3, 1000.0)
  private val genChannel: Gen[List[Double]] = Gen.choose(1, 20).flatMap(n => Gen.listOfN(n, genPositive))

  "ScoreNormalisation.vector" should "keep a vector score as it is, clamped to [0, 1], and score NaN 0" in {
    ScoreNormalisation.vector(0.8) shouldBe 0.8
    ScoreNormalisation.vector(1.2) shouldBe 1.0
    ScoreNormalisation.vector(Double.NaN) shouldBe 0.0
  }

  "ScoreNormalisation.keyword" should "score a hit at the channel's median 0.5" in {
    ScoreNormalisation.keyword(Seq(1.0, 4.0, 9.0))(4.0) shouldBe 0.5 +- Tolerance
  }

  it should "score a lone hit, or hits that all tie, 0.5 rather than 1.0" in {
    ScoreNormalisation.keyword(Seq(0.42))(0.42) shouldBe 0.5 +- Tolerance
    ScoreNormalisation.keyword(Seq(3.0, 3.0, 3.0))(3.0) shouldBe 0.5 +- Tolerance
  }

  it should "never score a genuine hit like a miss, and never reach 1" in {
    forAll(genChannel) { scores =>
      val normalise = ScoreNormalisation.keyword(scores)
      scores.foreach { s =>
        normalise(s) should be > 0.0
        normalise(s) should be < 1.0
      }
    }
  }

  it should "keep the channel's own ordering" in {
    forAll(genChannel) { scores =>
      val normalise = ScoreNormalisation.keyword(scores)
      val sorted    = scores.sorted
      sorted.zip(sorted.drop(1)).foreach { case (lower, higher) =>
        if (higher - lower > 1e-6) normalise(lower) should be < normalise(higher)
      }
    }
  }

  it should "not depend on the scale of the channel's raw scores" in {
    forAll(genChannel, Gen.choose(0.001, 1000.0)) { (scores, scale) =>
      val plain  = ScoreNormalisation.keyword(scores)
      val scaled = ScoreNormalisation.keyword(scores.map(_ * scale))
      scores.foreach(s => scaled(s * scale) shouldBe plain(s) +- 1e-6)
    }
  }

  it should "give an empty channel, or one with no positive score, a normaliser that scores 0" in {
    ScoreNormalisation.keyword(Seq.empty)(0.7) shouldBe 0.0
    ScoreNormalisation.keyword(Seq(0.0, -1.0))(0.0) shouldBe 0.0
  }

  it should "produce the same normaliser for every ordering of the observed scores" in {
    Seq(2.0, 4.0, 10.0).permutations.foreach { scores =>
      ScoreNormalisation.keyword(scores)(4.0) shouldBe 0.5 +- Tolerance
    }
  }
}
