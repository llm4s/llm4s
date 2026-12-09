package org.llm4s.eval

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The intervals of a metric (docs/design/llm4s-eval.md, "Intervals where they are cheap"): a 95% Wilson interval for a
 * pass rate, and a 95% percentile bootstrap of 1,000 resamples for a mean, drawn from a seed.
 *
 * Expected values were computed with an independent Python script (the closed form for Wilson; SplitMix64, an index
 * drawn as the unsigned remainder by the number of cases, a left-to-right sum, and the 26th and 975th of the 1,000
 * sorted means for the bootstrap), not by running this code.
 */
class IntervalSpec extends AnyFlatSpec with Matchers {

  "Interval.wilson" should "give the closed-form 95% interval" in {
    Interval.wilson(5, 10) shouldBe Some(Interval(0.236593090512564, 0.7634069094874361))
    Interval.wilson(8, 10) shouldBe Some(Interval(0.4901624715366418, 0.9433178485456248))
    Interval.wilson(1, 2) shouldBe Some(Interval(0.09453120573423074, 0.9054687942657693))
  }

  it should "stay sound at 0% and 100%, with the end at exactly 0 or 1" in {
    Interval.wilson(0, 10) shouldBe Some(Interval(0.0, 0.2775327998628892))
    Interval.wilson(10, 10) shouldBe Some(Interval(0.7224672001371107, 1.0))
    Interval.wilson(0, 1) shouldBe Some(Interval(0.0, 0.7934506856227626))
    Interval.wilson(1, 1) shouldBe Some(Interval(0.20654931437723745, 1.0))
  }

  it should "give nothing for no cases" in {
    Interval.wilson(0, 0) shouldBe None
  }

  "Interval.bootstrap" should "give the 2.5th and 97.5th percentiles of 1,000 resampled means" in {
    Interval.bootstrap(Vector.tabulate(10)(i => Vector(i / 10.0)), 42L) shouldBe Some(Interval(0.29, 0.62))
  }

  it should "resample whole cases, so a case's repeats stay together" in {
    Interval.bootstrap(Vector(Vector(1.0, 0.0), Vector(1.0, 1.0), Vector(0.0, 0.0)), 7L) shouldBe
      Some(Interval(0.0, 1.0))
  }

  it should "give a point for scores that are all equal, and nothing for no scores" in {
    Interval.bootstrap(Vector(Vector(0.5), Vector(0.5), Vector(0.5)), 0L) shouldBe Some(Interval(0.5, 0.5))
    Interval.bootstrap(Vector(Vector(0.25)), 3L) shouldBe Some(Interval(0.25, 0.25))
    Interval.bootstrap(Vector.empty, 0L) shouldBe None
  }

  it should "be the same for the same seed and differ for another" in {
    val cases = Vector.tabulate(10)(i => Vector(i / 10.0))
    Interval.bootstrap(cases, 42L) shouldBe Interval.bootstrap(cases, 42L)
    Interval.bootstrap(cases, 42L) should not be Interval.bootstrap(cases, 43L)
  }

  "Interval.splitMix" should "match SplitMix64's published first output for seed 0" in {
    // 0xE220A8397B1DCDAF, the first value of SplitMix64 seeded with 0
    Interval.splitMix(0L)._2 shouldBe -2152535657050944081L
  }

  "Interval.of" should "refuse an interval the record reader would refuse" in {
    Interval.of(0.2, 0.8) shouldBe Right(Interval(0.2, 0.8))
    Interval.of(0.5, 0.5) shouldBe Right(Interval(0.5, 0.5))
    Interval.of(0.8, 0.2).isLeft shouldBe true
    Interval.of(Double.NaN, 0.2).isLeft shouldBe true
    Interval.of(0.0, Double.PositiveInfinity).isLeft shouldBe true
  }
}
