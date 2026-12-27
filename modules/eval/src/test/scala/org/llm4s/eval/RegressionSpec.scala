package org.llm4s.eval

import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.UsageSummary
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * `Regression.check` (docs/design/llm4s-eval.md, "Baselines and CI"). Every run here is built by hand, and its metric
 * summaries are computed by this spec's own arithmetic, so the expected verdicts follow from the design's rules alone.
 */
class RegressionSpec extends AnyFlatSpec with Matchers with EitherValues {

  import RegressionSpec._

  // ---- the runs compared ----

  "Regression.check" should "pass two runs with the same results" in {
    val r = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> F, "judge" -> G(0.4))))
    val v = Regression.check(r, r, Seq(Threshold.MaxDrop("judge", 0.0), Threshold.NoNewFailures("exact")))
    v.passed shouldBe true
    v.partial shouldBe None
    v.failures shouldBe empty
    v.incomparable shouldBe empty
    v.added shouldBe empty
    v.removed shouldBe empty
    v.promptChanged shouldBe empty
    v.modelsChanged shouldBe None
  }

  // Two empty runs compare nothing; "What cannot be gamed" (and the guide: a run cannot pass by doing less) says such a
  // check cannot pass (final gate F1). Under the baseline rule an empty baseline is one update would not write.
  it should "fail two empty runs with no thresholds: the baseline has no case" in {
    val empty = record(Seq.empty, scorers = Seq.empty)
    val v     = Regression.check(empty, empty, Seq.empty)
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("", None))
    v.failures.head.reason should include("not one update would write: no case; no scorer")
  }

  it should "fail a threshold on two empty runs, since neither has the metric" in {
    val empty = record(Seq.empty, scorers = Seq.empty)
    val v     = Regression.check(empty, empty, Seq(Threshold.MinMean("judge", 0.5)))
    v.passed shouldBe false
    v.failures.map(_.metric) shouldBe Vector("", "judge") // the baseline rule, then the threshold
    v.failures.last.reason should include("judge")
  }

  it should "list every baseline case as removed when the current run has none, and fail a drop it cannot compute" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq.empty)
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.1)))
    v.removed shouldBe Set(ExampleId("a"), ExampleId("b"))
    v.added shouldBe empty
    v.passed shouldBe false
    // every baseline case is gone, so each is bad now for every metric (the baseline is healthy, so no baseline-rule
    // failure; the earlier "no case compared" failure is subsumed by this)
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(
      ("exact", None, Vector(ExampleId("a"), ExampleId("b"))),
      ("judge", None, Vector(ExampleId("a"), ExampleId("b"))),
      ("judge", Some(Threshold.MaxDrop("judge", 0.1)), Vector.empty)
    )
  }

  // ---- what cannot be gamed ----

  it should "fail a partial current run whatever the thresholds say, and say why" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current =
      record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))), outcome = RunOutcome.Partial("maxCalls 2 reached"))
    val v = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe false
    v.partial shouldBe Some("maxCalls 2 reached")
    v.failures shouldBe empty
  }

  it should "fail when a metric's errors over the shared cases grow, naming the cases" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.2))))
    // the judge errs on exactly the bad answer, which would raise its mean
    val current = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> E("timeout"))))
    val v       = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.0)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(("judge", None, Vector(ExampleId("b"))))
  }

  it should "count a case with no output as missing for every metric" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), missing("b")))
    val v        = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)).sortBy(_._1) shouldBe Vector(
      ("exact", None, Vector(ExampleId("b"))),
      ("judge", None, Vector(ExampleId("b")))
    )
  }

  // The design's "what cannot be gamed": the rule closes the route of a judge that errs on exactly the bad answers. An
  // error that moves from the bad answer (b) to a good one (a) keeps the total at 1 and each run's mean at 0.75, so it
  // is counted per case: a is newly bad.
  it should "fail when an error moves to another case, though the total does not grow, naming that case" in {
    val baseline = record(
      Seq(ok("a", "judge" -> G(1.0)), ok("b", "judge" -> E("timeout")), ok("c", "judge" -> G(0.5))),
      judgeOnly
    )
    val current = record(
      Seq(ok("a", "judge" -> E("timeout")), ok("b", "judge" -> G(1.0)), ok("c", "judge" -> G(0.5))),
      judgeOnly
    )
    val t = Threshold.MaxErrors("judge", 0)
    val v = Regression.check(current, baseline, Seq(t, Threshold.MaxDrop("judge", 0.0)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(("judge", Some(t), Vector(ExampleId("a"))))
    v.failures.head.reason should endWith(": a")
    // the same without a MaxErrors: the rule every metric keeps
    Regression.check(current, baseline, Seq.empty).failures.map(f => (f.threshold, f.cases)) shouldBe
      Vector((None, Vector(ExampleId("a"))))
  }

  it should "not count a case that errs in both runs" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> E("x")), ok("b", "exact" -> P, "judge" -> G(0.5))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> E("y")), ok("b", "exact" -> P, "judge" -> G(0.5))))
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("judge", 0))).passed shouldBe true
  }

  "Threshold.MaxErrors" should "allow `extra` newly erring or missing cases for its metric only" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), missing("b")))
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxErrors("judge", 1)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("exact", None))
    Regression
      .check(current, baseline, Seq(Threshold.MaxErrors("judge", 1), Threshold.MaxErrors("exact", 1)))
      .passed shouldBe true
  }

  it should "fail, as itself, when the errors exceed the baseline's by more than `extra`" in {
    // c is scored in both runs, so the judge still compared something and only MaxErrors is in question
    val baseline = record(
      Seq(
        ok("a", "exact" -> P, "judge" -> G(0.8)),
        ok("b", "exact" -> P, "judge" -> G(0.8)),
        ok("c", "exact" -> P, "judge" -> G(0.5))
      )
    )
    val current = record(
      Seq(
        ok("a", "exact" -> P, "judge" -> E("x")),
        ok("b", "exact" -> P, "judge" -> E("y")),
        ok("c", "exact" -> P, "judge" -> G(0.5))
      )
    )
    val v = Regression.check(current, baseline, Seq(Threshold.MaxErrors("judge", 1)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe
      Vector(("judge", Some(Threshold.MaxErrors("judge", 1)), Vector(ExampleId("a"), ExampleId("b"))))
  }

  it should "fail when it names a metric the run lacks" in {
    val r = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    Regression.check(r, r, Seq(Threshold.MaxErrors("absent", 1))).failures.map(_.metric) shouldBe Vector("absent")
  }

  // ---- incomparable metrics and model changes ----

  it should "make a metric whose scorer fingerprint changed incomparable, and fail until the baseline is refreshed" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val newJudge = ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("judge-2"), "rubric")))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.2))), scorers = Seq(fp("exact"), newJudge))
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.0)))
    v.passed shouldBe false
    v.incomparable.map(i => (i.metric, i.baseline, i.current)) shouldBe Vector(("judge", fp("judge"), newJudge))
    // a drop against an incomparable baseline means nothing, so it is not reported a second time
    v.failures shouldBe empty
  }

  it should "still check an absolute threshold on an incomparable metric" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.2))), scorers = Seq(fp("exact"), fp("judge", "2")))
    val v        = Regression.check(current, baseline, Seq(Threshold.MinMean("judge", 0.5)))
    v.incomparable.map(_.metric) shouldBe Vector("judge")
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("judge", Some(Threshold.MinMean("judge", 0.5))))
  }

  // A renamed scorer is a new metric, not an incomparable one; the old name is a metric only the baseline has, which
  // fails until the baseline is refreshed, so dropping a scorer cannot turn the check green (re-gate F2).
  it should "treat a renamed scorer as a new metric, and its old name as a removed one" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge2" -> G(0.8))), scorers = Seq(fp("exact"), fp("judge2")))
    val v        = Regression.check(current, baseline, Seq.empty)
    v.incomparable shouldBe empty
    v.removedMetrics shouldBe Vector("judge")
    v.passed shouldBe false
  }

  it should "fail a metric only the baseline has, when its scorer was dropped" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P)), scorers = Seq(fp("exact")))
    val v        = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.removedMetrics shouldBe Vector("judge")
    v.failures shouldBe empty
  }

  it should "show a changed target model without failing on it" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))), models = Vector(ModelName("m1")))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))), models = Vector(ModelName("m2")))
    val v        = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe true
    v.modelsChanged shouldBe Some(ModelChange(Vector(ModelName("m1")), Vector(ModelName("m2"))))
  }

  // ---- shared, added and removed cases ----

  it should "compare means over the shared cases only, listing added and removed cases apart" in {
    // over all cases the mean falls from 0.7333 to 0.6; over the shared cases b and c it stays at 0.6
    val baseline =
      record(Seq(ok("a", "judge" -> G(1.0)), ok("b", "judge" -> G(0.6)), ok("c", "judge" -> G(0.6))), judgeOnly)
    val current =
      record(Seq(ok("b", "judge" -> G(0.6)), ok("c", "judge" -> G(0.6)), ok("d", "judge" -> G(0.6))), judgeOnly)
    // the removed case a counts as missing; MaxErrors allows it, so only the means are in question
    val v = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.05), Threshold.MaxErrors("judge", 1)))
    v.passed shouldBe true
    v.added shouldBe Set(ExampleId("d"))
    v.removed shouldBe Set(ExampleId("a"))
  }

  it should "list the shared cases whose prompt hash changed, without failing on it" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.5)), ok("b", "judge" -> G(0.5))), judgeOnly)
    val current = record(
      Seq(ok("a", "judge" -> G(0.5)), ok("b", "judge" -> G(0.5)).withPromptHash("edited")),
      judgeOnly
    )
    val v = Regression.check(current, baseline, Seq.empty)
    v.promptChanged shouldBe Set(ExampleId("b"))
    v.passed shouldBe true
  }

  it should "not call a case's prompt changed when one run has no prompt hash for it" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.5))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.5)).withPromptHash(None)), judgeOnly)
    Regression.check(current, baseline, Seq.empty).promptChanged shouldBe empty
  }

  // ---- MaxDrop ----

  "Threshold.MaxDrop" should "pass a drop of exactly the allowed amount and fail a larger one" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.75)), ok("b", "judge" -> G(0.75))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.5)), ok("b", "judge" -> G(0.5))), judgeOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.25))).passed shouldBe true
    val v = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.24)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("judge", Some(Threshold.MaxDrop("judge", 0.24))))
  }

  it should "pass a drop of 0.05 from 0.8 to 0.75, which floating point makes 0.05000000000000004" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.8))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.75))), judgeOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.05))).passed shouldBe true
    Regression
      .check(record(Seq(ok("a", "judge" -> G(0.7))), judgeOnly), baseline, Seq(Threshold.MaxDrop("judge", 0.05)))
      .passed shouldBe false
  }

  it should "pass an improvement" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.2))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.9))), judgeOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.0))).passed shouldBe true
  }

  it should "fail when the baseline has no such metric" in {
    val baseline = record(Seq(ok("a", "exact" -> P)), scorers = Seq(fp("exact")))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.5))))
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.1)))
    v.passed shouldBe false
    v.failures.head.reason should include("baseline")
  }

  it should "fail when the current run has no score on the shared cases" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.5))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> E("x"))), judgeOnly)
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.1)))
    v.failures.map(_.threshold) should contain(Some(Threshold.MaxDrop("judge", 0.1)))
  }

  it should "not let a case the baseline has no score for hide a drop" in {
    // b and c both fell by 0.1; a has a score only now
    val baseline =
      record(Seq(ok("a", "judge" -> E("x")), ok("b", "judge" -> G(0.9)), ok("c", "judge" -> G(0.9))), judgeOnly)
    val current =
      record(Seq(ok("a", "judge" -> G(1.0)), ok("b", "judge" -> G(0.8)), ok("c", "judge" -> G(0.8))), judgeOnly)
    val t = Threshold.MaxDrop("judge", 0.05)
    val v = Regression.check(current, baseline, Seq(t))
    v.failures.map(_.threshold) shouldBe Vector(Some(t))
    v.failures.head.reason should include("from 0.9000 to 0.8000")
  }

  it should "not fail over a low score of a case the baseline has no score for" in {
    val baseline = record(Seq(ok("a", "judge" -> E("x")), ok("b", "judge" -> G(0.9))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.2)), ok("b", "judge" -> G(0.9))), judgeOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxDrop("judge", 0.05))).passed shouldBe true
  }

  it should "not let a case that errs now hide a drop, when MaxErrors allows the error" in {
    // b and c both fell by 0.15; a, the worst answer of the baseline, has no score now
    val baseline =
      record(Seq(ok("a", "judge" -> G(0.2)), ok("b", "judge" -> G(0.9)), ok("c", "judge" -> G(0.9))), judgeOnly)
    val current =
      record(Seq(ok("a", "judge" -> E("x")), ok("b", "judge" -> G(0.75)), ok("c", "judge" -> G(0.75))), judgeOnly)
    val t = Threshold.MaxDrop("judge", 0.1)
    val v = Regression.check(current, baseline, Seq(t, Threshold.MaxErrors("judge", 1)))
    v.failures.map(_.threshold) shouldBe Vector(Some(t))
  }

  it should "leave a case with an erring repeat out of both means" in {
    def repeats(id: String, scores: Either[String, Double]*): CaseResult =
      ok(id)
        .withOutputs(Vector.fill(scores.size)(ujson.Str("o")))
        .withCached(Vector.fill(scores.size)(false))
        .withScores(Map("judge" -> scores.toVector.map(_.flatMap(v => Score.of(v).left.map(_.message)))))
    val baseline =
      record(Seq(repeats("a", Right(0.2), Right(0.2)), repeats("b", Right(1.0), Right(1.0))), judgeOnly)
    val current =
      record(Seq(repeats("a", Right(0.2), Left("x")), repeats("b", Right(0.8), Right(0.8))), judgeOnly)
    val t = Threshold.MaxDrop("judge", 0.05)
    val v = Regression.check(current, baseline, Seq(t, Threshold.MaxErrors("judge", 1)))
    v.failures.map(_.threshold) shouldBe Vector(Some(t))
  }

  // ---- MinMean and MinPassRate ----

  "Threshold.MinMean" should "pass a mean equal to the minimum and fail one below" in {
    val current = record(Seq(ok("a", "judge" -> G(0.6)), ok("b", "judge" -> G(0.6))), judgeOnly)
    Regression.check(current, current, Seq(Threshold.MinMean("judge", 0.6))).passed shouldBe true
    Regression.check(current, current, Seq(Threshold.MinMean("judge", 0.61))).passed shouldBe false
  }

  it should "fail a metric with no mean" in {
    val current = record(Seq(ok("a", "judge" -> E("x"))), judgeOnly)
    val v       = Regression.check(current, current, Seq(Threshold.MinMean("judge", 0.0)))
    // the baseline (this same run) scored no case on judge, so it is not one update would write; the error itself is a
    // non-judge scorer's on a case with an output in both runs, so the errors rule does not count it
    v.failures.map(f => (f.metric, f.threshold)) shouldBe
      Vector(("", None), ("judge", Some(Threshold.MinMean("judge", 0.0))))
  }

  it should "fail a threshold whose value is not a finite number, rather than pass it" in {
    val current = record(Seq(ok("a", "judge" -> G(0.6))), judgeOnly)
    Seq(Threshold.MinMean("judge", Double.NaN), Threshold.MaxDrop("judge", Double.NaN)).foreach { t =>
      withClue(t) {
        val v = Regression.check(current, current, Seq(t))
        v.passed shouldBe false
        v.failures.map(_.threshold) shouldBe Vector(Some(t))
      }
    }
  }

  "Threshold.MinPassRate" should "pass a pass rate equal to the minimum and fail one below" in {
    val current = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> F)), scorers = Seq(fp("exact")))
    Regression.check(current, current, Seq(Threshold.MinPassRate("exact", 0.5))).passed shouldBe true
    Regression.check(current, current, Seq(Threshold.MinPassRate("exact", 0.75))).passed shouldBe false
  }

  it should "fail on a graded metric, saying it has no pass/fail" in {
    val current = record(Seq(ok("a", "judge" -> G(0.9))), judgeOnly)
    val v       = Regression.check(current, current, Seq(Threshold.MinPassRate("judge", 0.5)))
    v.passed shouldBe false
    v.failures.head.reason should include("graded")
  }

  // ---- NoNewFailures ----

  "Threshold.NoNewFailures" should "fail a case that passed in the baseline and fails now, and only that one" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P), ok("c", "exact" -> F)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> F), ok("b", "exact" -> P), ok("c", "exact" -> P)), exactOnly)
    val v         = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe
      Vector(("exact", Some(Threshold.NoNewFailures("exact")), Vector(ExampleId("a"))))
  }

  it should "leave a case that now errs to the errors rule" in {
    val exactOnly = Seq(fp("exact"))
    // b is scored in both runs, so only a's new error is in question
    val baseline = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), exactOnly)
    val current  = record(Seq(ok("a", "exact" -> E("x")), ok("b", "exact" -> P)), exactOnly)
    val v        = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("exact", None))
  }

  it should "fail on a graded metric, saying it has no pass/fail" in {
    val current = record(Seq(ok("a", "judge" -> G(0.9))), judgeOnly)
    val v       = Regression.check(current, current, Seq(Threshold.NoNewFailures("judge")))
    v.passed shouldBe false
    v.failures.head.reason should include("graded")
  }

  it should "fail a case that passes in one repeat and fails in another, if it passed in the baseline" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P)), exactOnly)
    val current = record(
      Seq(
        ok("a", "exact" -> P)
          .withOutputs(Vector(ujson.Str("x"), ujson.Str("y")))
          .withCached(Vector(false, false))
          .withScores(Map("exact" -> Vector(Right(Score.pass()), Right(Score.fail()))))
      ),
      exactOnly
    )
    Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact"))).failures.flatMap(_.cases) shouldBe
      Vector(ExampleId("a"))
  }

  // ---- follow-ups from the gate review of slice (d) ----

  "Regression.check" should "fail a threshold value that is not a finite number, for every kind" in {
    val current = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.6))))
    Seq(
      Threshold.MinPassRate("exact", Double.NaN),
      Threshold.MinPassRate("exact", Double.PositiveInfinity),
      Threshold.MinMean("judge", Double.NegativeInfinity),
      Threshold.MaxDrop("judge", Double.PositiveInfinity)
    ).foreach { t =>
      withClue(t) {
        val v = Regression.check(current, current, Seq(t))
        v.passed shouldBe false
        v.failures.map(_.threshold) shouldBe Vector(Some(t))
        v.failures.head.reason should include("finite")
      }
    }
  }

  it should "fail a negative threshold value rather than read it as a looser one" in {
    val current = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.6))))
    Seq(
      Threshold.MaxErrors("judge", -1),
      Threshold.MaxDrop("judge", -0.1),
      Threshold.MinMean("judge", -0.5),
      Threshold.MinPassRate("exact", -0.5)
    ).foreach { t =>
      withClue(t) {
        val v = Regression.check(current, current, Seq(t))
        v.passed shouldBe false
        v.failures.map(_.threshold) shouldBe Vector(Some(t))
        v.failures.head.reason should include("negative")
      }
    }
  }

  it should "report NoNewFailures and MaxErrors on an incomparable metric only as incomparable" in {
    val baseline = record(Seq(ok("a", "exact" -> P)), Seq(fp("exact")))
    val current  = record(Seq(ok("a", "exact" -> F)), Seq(fp("exact", "2")))
    val v = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact"), Threshold.MaxErrors("exact", 0)))
    v.passed shouldBe false
    v.incomparable.map(_.metric) shouldBe Vector("exact")
    v.failures shouldBe empty
  }

  it should "fail NoNewFailures and MaxErrors on a metric the baseline lacks, saying so" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.5))), judgeOnly)
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.5))))
    val ts       = Seq(Threshold.NoNewFailures("exact"), Threshold.MaxErrors("exact", 1))
    val v        = Regression.check(current, baseline, ts)
    v.failures.map(_.threshold) shouldBe ts.map(Some(_)).toVector
    v.failures.foreach(_.reason should include("baseline"))
  }

  it should "check a threshold listed twice once" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> F)), exactOnly)
    val t         = Threshold.NoNewFailures("exact")
    Regression.check(current, baseline, Seq(t, t)).failures.map(_.threshold) shouldBe Vector(Some(t))
  }

  "Incomparable.change" should "name the fields of the fingerprint that changed" in {
    val judge1   = ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("judge-1"), "r1")))
    val baseline = record(Seq(ok("a", "judge" -> G(0.5))), Seq(judge1))
    def changeTo(f: ScorerFingerprint): String =
      Regression.check(record(Seq(ok("a", "judge" -> G(0.5))), Seq(f)), baseline, Seq.empty).incomparable.head.change
    changeTo(ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("judge-2"), "r1")))) shouldBe
      "judge model judge-1 to judge-2"
    changeTo(ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("judge-1"), "r2")))) shouldBe
      "rubric hash r1 to r2"
    changeTo(ScorerFingerprint("judge", "2", Some(JudgeRecord(ModelName("judge-1"), "r1")))) shouldBe "version 1 to 2"
    changeTo(
      ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("judge-1"), "r1", ujson.Obj("temperature" -> 0))))
    ) shouldBe
      "judge options {} to {\"temperature\":0}"
    changeTo(
      ScorerFingerprint("judge", "1")
    ) shouldBe "judge model judge-1 to none, rubric hash r1 to none, judge options {} to none"
  }

  // ---- re-gate F1: a run that compares nothing ----

  it should "fail a run that shares no case with its baseline, unless MaxErrors allows every case" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), exactOnly)
    val v         = Regression.check(record(Seq.empty, exactOnly), baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.removed shouldBe Set(ExampleId("a"), ExampleId("b"))
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe
      Vector(("exact", None, Vector(ExampleId("a"), ExampleId("b"))))
  }

  it should "fail a run whose case ids were all renamed" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a2", "exact" -> P), ok("b2", "exact" -> P)), exactOnly)
    val v         = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.added shouldBe Set(ExampleId("a2"), ExampleId("b2"))
    v.failures.flatMap(_.cases) shouldBe Vector(ExampleId("a"), ExampleId("b"))
  }

  // Under the baseline rule a removed case is bad now whatever the baseline held: c's excused error (a non-judge scorer
  // on a case with an output) excuses it only while c is still there, erring the same way. So both b and c count,
  // and MaxErrors(1), which passed before this rule, fails.
  it should "count every removed case, an excused one included, against MaxErrors" in {
    val exactOnly = Seq(fp("exact"))
    val baseline =
      record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P), ok("c", "exact" -> E("no reference"))), exactOnly)
    val current = record(Seq(ok("a", "exact" -> P)), exactOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 2))).passed shouldBe true
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 1))).failures.flatMap(_.cases) shouldBe
      Vector(ExampleId("b"), ExampleId("c"))
  }

  // ---- re-gate F6 ----

  "Threshold.describe" should "write a value at full precision, so two thresholds that differ read apart" in {
    Threshold.MaxDrop("judge", 0.05).describe should not be Threshold.MaxDrop("judge", 0.05001).describe
    Threshold.MaxDrop("judge", 0.05001).describe should include("0.05001")
    Threshold.MinMean("judge", 0.123456789).describe should include("0.123456789")
  }

  // ---- the baseline rule (chat decision 2026-12-09): one rule, one test per input shape. A baseline is one update
  // would write: a case, a scorer, an output for every case, no judge error, and a scored case per metric. A check
  // against any other baseline fails. Against a good one, every baseline case bad now (gone, no output, a bad or
  // erring score) counts, unless it is a non-judge scorer's error on a case with an output in both runs; MaxErrors
  // allows up to `extra`. ----

  "The baseline rule" should "fail an empty baseline against a run with cases" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq.empty, exactOnly)
    val current   = record(Seq(ok("a", "exact" -> F), ok("b", "exact" -> F)), exactOnly)
    val v         = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("", None))
    v.failures.head.reason should include("not one update would write: no case")
  }

  // was "fail a baseline that scored no case on a metric": same verdict, now the baseline rule names both problems
  it should "fail a baseline whose target failed on every case" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(missing("a"), missing("b")), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> F), ok("b", "exact" -> F)), exactOnly)
    val v         = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact")))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold)) shouldBe Vector(("", None))
    v.failures.head.reason should include("no output (the target failed) for a, b; no case was scored on exact")
  }

  // The rule changes this verdict: a current run that scored no case is bad on every baseline case, which MaxErrors
  // allows up to `extra`; it used to fail whatever MaxErrors said.
  it should "fail a current run that scored no case, unless MaxErrors allows that many cases" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> E("x")), ok("b", "exact" -> E("x"))), exactOnly)
    Regression.check(current, baseline, Seq.empty).failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe
      Vector(("exact", None, Vector(ExampleId("a"), ExampleId("b"))))
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 1))).passed shouldBe false
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 2))).passed shouldBe true
  }

  it should "fail when both runs scored no case on a metric" in {
    val exactOnly = Seq(fp("exact"))
    val bad       = record(Seq(ok("a", "exact" -> E("x"))), exactOnly)
    val v         = Regression.check(bad, bad, Seq.empty)
    v.passed shouldBe false
    v.failures.map(_.reason) shouldBe
      Vector("the baseline is not one update would write: no case was scored on exact; refresh it")
  }

  it should "fail a baseline with no scorer, though the runs share cases" in {
    val none = record(Seq(ok("a")), scorers = Seq.empty)
    val v    = Regression.check(none, none, Seq.empty)
    v.passed shouldBe false
    v.failures.head.reason should include("no scorer")
  }

  it should "pass a metric only the current run has, which compares no less than the baseline holds" in {
    val baseline = record(Seq(ok("a", "exact" -> P)), Seq(fp("exact")))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.4))))
    Regression.check(current, baseline, Seq.empty).passed shouldBe true
  }

  it should "count a case whose every repeat errs as bad now" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), exactOnly)
    val twoErrors = ok("a", "exact" -> P)
      .withOutputs(Vector(ujson.Str("x"), ujson.Str("y")))
      .withCached(Vector(false, false))
      .withScores(Map("exact" -> Vector(Left("x"), Left("y"))))
    val current = record(Seq(twoErrors, ok("b", "exact" -> P)), exactOnly)
    Regression.check(current, baseline, Seq.empty).failures.map(f => (f.threshold, f.cases)) shouldBe
      Vector((None, Vector(ExampleId("a"))))
  }

  // The rule changes this verdict: a hand-committed baseline with missing cases is not one update would write, so the
  // check fails even under MaxErrors(9), which used to pass it.
  it should "fail a hand-committed baseline whose target failed on most cases, whatever MaxErrors allows" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(ok("a", "exact" -> P) +: (1 to 9).map(i => missing(s"m$i")), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> P)), exactOnly)
    Seq(Seq.empty, Seq(Threshold.NoNewFailures("exact")), Seq(Threshold.MaxErrors("exact", 9))).foreach { ts =>
      withClue(ts) {
        val v = Regression.check(current, baseline, ts)
        v.passed shouldBe false
        v.failures.head.reason should include("no output (the target failed) for m1, m2")
      }
    }
  }

  it should "fail a hand-committed baseline whose missing cases stay missing" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(missing("a"), ok("b", "exact" -> P)), exactOnly)
    val current   = record(Seq(missing("a"), ok("b", "exact" -> P)), exactOnly)
    val v         = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.cases)) shouldBe Vector(("", Vector.empty), ("exact", Vector(ExampleId("a"))))
  }

  it should "pass MaxErrors(exact, 9) and fail MaxErrors(exact, 8) when 9 of 10 healthy baseline cases are gone" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(ok("a", "exact" -> P) +: (1 to 9).map(i => ok(s"m$i", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> P)), exactOnly)
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 9))).passed shouldBe true
    val v = Regression.check(current, baseline, Seq(Threshold.MaxErrors("exact", 8)))
    v.passed shouldBe false
    v.failures.flatMap(_.cases) shouldBe (1 to 9).map(i => ExampleId(s"m$i")).toVector
  }

  it should "fail a hand-committed baseline in which a judge erred, though the current run is fine" in {
    val baseline = record(Seq(ok("a", "judge" -> E("429")), ok("b", "judge" -> G(0.9))), Seq(judgeFp))
    val current  = record(Seq(ok("a", "judge" -> G(0.9)), ok("b", "judge" -> G(0.9))), Seq(judgeFp))
    val v        = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe false
    v.failures.map(_.reason) shouldBe
      Vector("the baseline is not one update would write: the judge judge erred on a; refresh it")
  }

  it should "count a judge error now on a case the baseline's judge scored" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.9)), ok("b", "judge" -> G(0.9))), Seq(judgeFp))
    val current  = record(Seq(ok("a", "judge" -> E("429")), ok("b", "judge" -> G(0.9))), Seq(judgeFp))
    Regression.check(current, baseline, Seq.empty).failures.map(f => (f.metric, f.cases)) shouldBe
      Vector(("judge", Vector(ExampleId("a"))))
  }

  it should "count a case whose output is gone now, though the baseline's non-judge scorer erred on it" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> E("no reference")), ok("b", "exact" -> P)), exactOnly)
    val current   = record(Seq(missing("a"), ok("b", "exact" -> P)), exactOnly)
    Regression.check(current, baseline, Seq.empty).failures.map(f => (f.metric, f.cases)) shouldBe
      Vector(("exact", Vector(ExampleId("a"))))
  }

  it should "pass a non-judge scorer's error on a case with an output in both runs" in {
    val exactOnly = Seq(fp("exact"))
    val r         = record(Seq(ok("a", "exact" -> E("no reference")), ok("b", "exact" -> P)), exactOnly)
    Regression.check(r, r, Seq(Threshold.NoNewFailures("exact"))).passed shouldBe true
  }

  "Regression.baselineProblems" should "be empty for a healthy run and list every problem otherwise" in {
    Regression.baselineProblems(record(Seq(ok("a", "exact" -> P)), Seq(fp("exact")))) shouldBe empty
    Regression.baselineProblems(
      record(Seq(missing("a"), ok("b", "judge" -> E("x")), ok("c", "exact" -> P)), Seq(fp("exact"), judgeFp))
    ) shouldBe Vector(
      "no output (the target failed) for a",
      "the judge judge erred on b",
      "no case was scored on judge"
    )
  }

  // gate on 5363c9102: an added case is left out of every mean, so a judge error on it must not pass silently
  it should "fail a judge error on a case only the current run has, naming the judge and the case" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.9))), Seq(judgeFp))
    val erred    = record(Seq(ok("a", "judge" -> G(0.9)), ok("z", "judge" -> E("429"))), Seq(judgeFp))
    val v        = Regression.check(erred, baseline, Seq(Threshold.MinMean("judge", 0.85)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(("judge", None, Vector(ExampleId("z"))))
    // the same case scored 0.0 fails the mean, as it should: the error no longer does better than a bad answer
    val scored = record(Seq(ok("a", "judge" -> G(0.9)), ok("z", "judge" -> G(0.0))), Seq(judgeFp))
    Regression.check(scored, baseline, Seq(Threshold.MinMean("judge", 0.85))).failures.map(_.threshold) shouldBe
      Vector(Some(Threshold.MinMean("judge", 0.85)))
  }

  it should "pass a non-judge scorer's error on a case only the current run has" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> P), ok("z", "exact" -> E("no reference"))), exactOnly)
    Regression.check(current, baseline, Seq.empty).passed shouldBe true
  }

  // #3729 review, point 1: an added case with no output is left out of every mean, so a target failing on exactly the
  // new cases passed any threshold. It fails, per metric, naming the cases, whatever MaxErrors allows.
  it should "fail added cases the target gave no output for, naming them, whatever the thresholds" in {
    val baseline = record((0 until 10).map(i => ok(s"b$i", "exact" -> P, "judge" -> G(0.9))))
    val current = record(
      (0 until 10).map(i => ok(s"b$i", "exact" -> P, "judge" -> G(0.9))) ++ (0 until 10).map(i => missing(s"n$i"))
    )
    val ts =
      Seq(Threshold.MinMean("judge", 0.85), Threshold.MinPassRate("exact", 1.0), Threshold.MaxErrors("exact", 50))
    val v = Regression.check(current, baseline, ts)
    v.passed shouldBe false
    val added = (0 until 10).map(i => ExampleId(s"n$i")).toVector
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(
      ("exact", None, added),
      ("judge", None, added)
    )
    v.failures.head.reason should include("no output for cases the baseline lacks: n0, n1")
  }

  it should "fail against a partial baseline, as update refuses one" in {
    val exactOnly = Seq(fp("exact"))
    val partial   = record(Seq(ok("a", "exact" -> P)), exactOnly, outcome = RunOutcome.Partial("maxCalls 1 reached"))
    Regression.baselineProblems(partial) shouldBe Vector("the run is partial (maxCalls 1 reached)")
    val v = Regression.check(record(Seq(ok("a", "exact" -> P)), exactOnly), partial, Seq.empty)
    v.passed shouldBe false
    v.failures.head.reason should include("the run is partial (maxCalls 1 reached)")
  }

  it should "fail a judge error on an added case whatever MaxErrors allows" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.9))), Seq(judgeFp))
    val current  = record(Seq(ok("a", "judge" -> G(0.9)), ok("z", "judge" -> E("429"))), Seq(judgeFp))
    val v        = Regression.check(current, baseline, Seq(Threshold.MaxErrors("judge", 5)))
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.threshold, f.cases)) shouldBe Vector(("judge", None, Vector(ExampleId("z"))))
  }
}

object RegressionSpec {

  /** A score as a case's spec gives it: pass, fail, graded, or an error. */
  sealed trait S
  case object P                   extends S
  case object F                   extends S
  final case class G(v: Double)   extends S
  final case class E(msg: String) extends S

  def fp(name: String, version: String = "1"): ScorerFingerprint = ScorerFingerprint(name, version)

  val judgeOnly: Seq[ScorerFingerprint] = Seq(fp("judge"))

  /** A judge's fingerprint: its errors are never excused in a baseline. */
  val judgeFp: ScorerFingerprint = ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("j"), "r")))

  private def entry(s: S): Either[String, Score] = s match {
    case P    => Right(Score.pass())
    case F    => Right(Score.fail())
    case G(v) => Score.of(v).left.map(_.message)
    case E(m) => Left(m)
  }

  /** A case with one output and one score per named metric. */
  def ok(id: String, scores: (String, S)*): CaseResult =
    CaseResult(
      ExampleId(id),
      Some(s"prompt-$id"),
      Vector(ujson.Str(s"output of $id")),
      Vector(false),
      scores.map { case (name, s) => name -> Vector(entry(s)) }.toMap,
      None
    )

  /** A case whose target failed: no output, no score. */
  def missing(id: String): CaseResult =
    CaseResult(ExampleId(id), Some(s"prompt-$id"), Vector.empty, Vector.empty, Map.empty, Some("target failed"))

  /** A metric's summary by plain arithmetic, as the design defines `n`, `errors`, `missing`, mean and pass rate. */
  private def summary(name: String, cases: Seq[CaseResult]): MetricSummary = {
    val withOutput = cases.filter(_.outputs.nonEmpty)
    val entries    = withOutput.map(_.scores.getOrElse(name, Vector.empty))
    val values     = entries.flatMap(_.collect { case Right(s) => s.value })
    val flagged =
      entries.filter(e => e.nonEmpty && e.forall(_.exists(_.passed.isDefined))).map(_.forall(_.exists(_.passed.get)))
    MetricSummary(
      name,
      n = entries.count(e => e.nonEmpty && e.forall(_.isRight)),
      errors = entries.count(_.exists(_.isLeft)),
      missing = cases.size - withOutput.size,
      mean = if (values.isEmpty) None else Some(values.sum / values.size),
      passRate = if (flagged.isEmpty) None else Some(flagged.count(identity).toDouble / flagged.size)
    )
  }

  def record(
    cases: Seq[CaseResult],
    scorers: Seq[ScorerFingerprint] = Seq(fp("exact"), fp("judge")),
    outcome: RunOutcome = RunOutcome.Complete,
    models: Vector[ModelName] = Vector(ModelName("m1"))
  ): EvalRun =
    EvalRun(
      RunHeader(
        llm4sVersion = "test",
        dataset = DatasetRef("set", DatasetVersion("v"), cases.size),
        target = TargetFingerprint("t", "1"),
        models = models,
        scorers = scorers.toVector.sortBy(_.name),
        seed = 0L,
        repeats = 1,
        outcome = outcome,
        cacheHits = 0,
        labels = Map.empty
      ),
      scorers.map(_.name).sorted.map(summary(_, cases)).toVector,
      cases.toVector.sortBy(_.exampleId.value),
      RunCost(
        Instant.EPOCH,
        Instant.EPOCH,
        UsageSummary(),
        0L,
        0L,
        0L,
        cases.toVector.map(c => CaseCost(c.exampleId, 0L, UsageSummary(), 0L, Vector.empty))
      )
    )
}
