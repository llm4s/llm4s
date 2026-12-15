package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.events.{ Event, TestFailed, TestSucceeded }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.{ Args, ConfigMap, EitherValues, Reporter }

import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration._

/**
 * Baselines and thresholds with repeats (docs/design/llm4s-eval.md, "What cannot be gamed", "Choices made in slice
 * (d)" and "(g)"): a case is bad on a metric when any repeat erred, passes only when every repeat passed, and one erring
 * repeat of a judge is enough to keep a run from being a baseline. Slice (g) keeps that rule; these runs pin it.
 */
class RepeatsRegressionSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val data = Dataset[String, String](
    id = DatasetId("d"),
    name = "set",
    description = "",
    examples = List("a", "b", "c").map(id => Example[String, String](ExampleId(id), id, Some(id))),
    createdAt = Instant.EPOCH
  )

  /** A target that answers its input, or `wrong` on the (case, repeat) pairs listed. */
  private def target(wrong: Set[(String, Int)] = Set.empty): Target[String, String] = new Target[String, String] {
    val fingerprint: TargetFingerprint            = TargetFingerprint("t", "1")
    def cacheKey(input: String): String           = input
    def promptHash(input: String): Option[String] = None
    def run(input: String, context: CaseContext): Result[TargetOutput[String]] =
      Right(TargetOutput(if (wrong((input, context.repeat))) "wrong" else input, Duration.Zero))
  }

  /** A judge (its fingerprint names one) that passes every output, and errs on the (case, repeat) pairs listed. */
  private def judge(errs: Set[(String, Int)]): Scorer[String, String, String] =
    new Scorer[String, String, String] {
      def name: String                   = "judge.ok"
      def kind: ScorerKind               = ScorerKind.Judge
      def fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1", Some(JudgeRecord(ModelName("j"), "r")))
      def named(n: String): Scorer[String, String, String] = this
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        if (errs((example.input, context.repeat))) Left(ValidationError("judge", "rate limited"))
        else Right(Score.pass())
    }

  private val exact = Scorers.exactMatch[String]

  private def run(
    wrong: Set[(String, Int)] = Set.empty,
    errs: Set[(String, Int)] = Set.empty,
    repeats: Int = 3
  ): EvalRun =
    Eval.run(data, target(wrong), Seq(exact, judge(errs)), EvalOptions().withRepeats(repeats)).value

  // ---- an EvalSuite ----

  final private class Suite(out: Path, baseline: Path, errs: Set[(String, Int)]) extends AnyFunSuite with EvalSuite {
    override protected def evalOutputDir: Path = out
    evaluate("with repeats")(
      dataset = Right(data),
      target = target(),
      scorers = Seq(exact, judge(errs)),
      baseline = baseline,
      thresholds = Seq(Threshold.NoNewFailures("exact_match")),
      options = EvalOptions().withRepeats(3)
    )
  }

  private def runSuite(suite: AnyFunSuite, config: Map[String, Any] = Map.empty): Vector[Event] = {
    val events = ListBuffer.empty[Event]
    val reporter = new Reporter {
      def apply(event: Event): Unit = synchronized(events += event)
    }
    suite.run(None, Args(reporter, configMap = ConfigMap(config.toSeq*)))
    events.toVector
  }

  private val update = Map("llm4s.eval.update" -> "true")

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)

  "Regression.baselineProblems" should "refuse a run with repeats whose judge erred on one repeat of one case" in {
    run().pipe(Regression.baselineProblems) shouldBe empty
    Regression.baselineProblems(run(errs = Set(("b", 2)))) shouldBe Vector("the judge judge.ok erred on b")
  }

  it should "refuse a run with repeats where one repeat of a case had no output" in {
    val failing = new Target[String, String] {
      val fingerprint: TargetFingerprint            = TargetFingerprint("t", "1")
      def cacheKey(input: String): String           = input
      def promptHash(input: String): Option[String] = None
      def run(input: String, context: CaseContext): Result[TargetOutput[String]] =
        if (input == "c" && context.repeat == 2) Left(ValidationError("t", "down"))
        else Right(TargetOutput(input, Duration.Zero))
    }
    val r = Eval.run(data, failing, Seq(exact), EvalOptions().withRepeats(3)).value
    Regression.baselineProblems(r) shouldBe Vector("no output (the target failed) for c")
  }

  "Regression.check" should "pass a run with repeats against itself" in {
    val r = run()
    Regression
      .check(r, r, Seq(Threshold.NoNewFailures("exact_match"), Threshold.MaxDrop("judge.ok", 0.0)))
      .passed shouldBe
      true
  }

  it should "count a shared case whose judge erred on one repeat as bad now, unless MaxErrors allows it" in {
    val baseline = run()
    val current  = run(errs = Set(("a", 1)))
    val v        = Regression.check(current, baseline, Seq.empty)
    v.passed shouldBe false
    v.failures.map(f => (f.metric, f.cases)) shouldBe Vector(("judge.ok", Vector(ExampleId("a"))))
    Regression.check(current, baseline, Seq(Threshold.MaxErrors("judge.ok", 1))).passed shouldBe true
  }

  it should "list a case that passed every repeat in the baseline and fails one now as a new failure" in {
    val baseline = run(wrong = Set(("c", 0)))           // c fails repeat 0: a failing case
    val current  = run(wrong = Set(("a", 2), ("c", 1))) // a fails repeat 2 now; c still fails, on another repeat
    val v        = Regression.check(current, baseline, Seq(Threshold.NoNewFailures("exact_match")))
    v.failures.map(f => (f.metric, f.cases)) shouldBe Vector(("exact_match", Vector(ExampleId("a"))))
  }

  it should "read a pass rate over cases, a case passing only if every repeat passed" in {
    val current = run(wrong = Set(("a", 2)))
    current.metric("exact_match").get.passRate.get shouldBe (2.0 / 3.0 +- 1e-12)
    Regression.check(current, run(), Seq(Threshold.MinPassRate("exact_match", 0.7))).failures.map(_.threshold) shouldBe
      Vector(Some(Threshold.MinPassRate("exact_match", 0.7)))
    Regression.check(current, run(), Seq(Threshold.MinPassRate("exact_match", 0.6))).failures shouldBe empty
  }

  // ---- EvalSuite ----

  "EvalSuite with repeats" should "refuse to write a baseline whose judge erred on one repeat, and write a clean one" in {
    val root     = Files.createTempDirectory("eval-repeats-suite")
    val out      = root.resolve("out")
    val baseline = root.resolve("baseline.json")
    val refused  = runSuite(new Suite(out, baseline, Set(("b", 1))), update).collect { case f: TestFailed => f.message }
    refused.size shouldBe 1
    refused.head should include("the judge judge.ok erred on b")
    Files.exists(baseline) shouldBe false

    runSuite(new Suite(out, baseline, Set.empty), update).count(_.isInstanceOf[TestSucceeded]) shouldBe 1
    EvalRun.read(baseline).value.header.repeats shouldBe 3
    runSuite(new Suite(out, baseline, Set.empty)).count(_.isInstanceOf[TestSucceeded]) shouldBe 1
    runSuite(new Suite(out, baseline, Set(("c", 2)))).collect { case f: TestFailed => f.message }.head should
      include("c")
  }

}
