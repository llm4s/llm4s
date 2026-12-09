package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import org.scalatest.events.{ Event, TestFailed, TestSucceeded }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.{ Args, ConfigMap, EitherValues, Reporter }

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer

/**
 * `EvalSuite` (docs/design/llm4s-eval.md, "Baselines and CI"): `evaluate` registers one test that runs the evaluation,
 * writes the record and JUnit file under the output directory, and fails on a failed verdict; with
 * `-Dllm4s.eval.update=true` in ScalaTest's config map it overwrites the baseline instead.
 */
class EvalSuiteSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val capitals = Dataset[String, String](
    id = DatasetId("capitals"),
    name = "capitals",
    description = "",
    examples = List(
      Example(ExampleId("fr"), "Paris", Some("Paris")),
      Example(ExampleId("it"), "Rome", Some("Rome"))
    ),
    createdAt = Instant.EPOCH
  )

  private def echo(calls: AtomicInteger = new AtomicInteger) =
    Target.fn[String, String]("echo", "1") { s =>
      calls.incrementAndGet(); Right(s)
    }

  private val wrong = Target.fn[String, String]("echo", "1")(_ => Right("Milan"))

  /** A suite as a user writes one, with its output directory moved to a temp dir. */
  final private class Probe(
    out: Path,
    baseline: Path,
    target: Target[String, String],
    data: => Result[Dataset[String, String]] = Right(capitals),
    scorers: Seq[Scorer[String, String, String]] = Seq(Scorers.exactMatch[String]),
    options: EvalOptions = EvalOptions()
  ) extends AnyFunSuite
      with EvalSuite {
    override protected def evalOutputDir: Path = out
    evaluate("capitals check")(
      dataset = data,
      target = target,
      scorers = scorers,
      baseline = baseline,
      thresholds = Seq(Threshold.NoNewFailures("exact_match")),
      options = options
    )
  }

  /** Runs the suite with `config` and returns its events. */
  private def runSuite(suite: AnyFunSuite, config: Map[String, Any] = Map.empty): Vector[Event] = {
    val events = ListBuffer.empty[Event]
    val reporter = new Reporter {
      def apply(event: Event): Unit = synchronized(events += event)
    }
    suite.run(None, Args(reporter, configMap = ConfigMap(config.toSeq*)))
    events.toVector
  }

  private def failures(events: Vector[Event]): Vector[String] = events.collect { case f: TestFailed => f.message }
  private def successes(events: Vector[Event]): Int           = events.count(_.isInstanceOf[TestSucceeded])

  private val update = Map("llm4s.eval.update" -> "true")

  /**
   * The files of `Probe`'s test: the suite's class name lowercased (other characters `_`), the first 8 hex digits of
   * the sha-256 of `org.llm4s.eval.EvalSuiteSpec$Probe` (computed with Python's hashlib), and the test's name.
   */
  private val probeFile = "org.llm4s.eval.evalsuitespec_probe+bac64594+capitals_check"

  /** Two tests whose names make the same file name. */
  final private class Clashing(out: Path, root: Path) extends AnyFunSuite with EvalSuite {
    override protected def evalOutputDir: Path = out
    Seq("Support Bot", "support_bot").foreach { name =>
      evaluate(name)(
        dataset = Right(capitals),
        target = Target.fn[String, String]("echo", "1")(s => Right(s)),
        scorers = Seq(Scorers.exactMatch[String]),
        baseline = root.resolve(s"$name.json"),
        thresholds = Seq.empty
      )
    }
  }

  /** Another suite with a test of the same name as `Probe`'s. */
  final private class OtherProbe(out: Path, baseline: Path) extends AnyFunSuite with EvalSuite {
    override protected def evalOutputDir: Path = out
    evaluate("capitals check")(
      dataset = Right(capitals),
      target = Target.fn[String, String]("echo", "1")(s => Right(s)),
      scorers = Seq(Scorers.exactMatch[String]),
      baseline = baseline,
      thresholds = Seq.empty
    )
  }

  private def dirs: (Path, Path) = {
    val root = Files.createTempDirectory("eval-suite")
    (root.resolve("target/eval"), root.resolve("src/test/resources/eval/baselines/capitals.json"))
  }

  "EvalSuite.evaluate" should "fail with no baseline, saying how to create one" in {
    val (out, baseline) = dirs
    val events          = runSuite(new Probe(out, baseline, echo()))
    val messages        = failures(events)
    messages.size shouldBe 1
    messages.head should include("llm4s.eval.update=true")
    messages.head should include(baseline.toString)
    Files.exists(baseline) shouldBe false
    Files.exists(out.resolve(s"$probeFile.json")) shouldBe true
  }

  it should "write the baseline when the config map asks for an update, and pass" in {
    val (out, baseline) = dirs
    val events          = runSuite(new Probe(out, baseline, echo()), update)
    failures(events) shouldBe empty
    successes(events) shouldBe 1
    EvalRun.read(baseline).value.cases.map(_.exampleId.value) shouldBe Vector("fr", "it")
  }

  it should "pass against its own baseline, writing the record and the JUnit file" in {
    val (out, baseline) = dirs
    runSuite(new Probe(out, baseline, echo()), update)
    val events = runSuite(new Probe(out, baseline, echo()))
    failures(events) shouldBe empty
    successes(events) shouldBe 1
    EvalRun.read(out.resolve(s"$probeFile.json")).isRight shouldBe true
    new String(Files.readAllBytes(out.resolve(s"$probeFile.junit.xml")), StandardCharsets.UTF_8) should
      include("<testsuite")
  }

  it should "fail on a regression with the console report, and keep the baseline" in {
    val (out, baseline) = dirs
    runSuite(new Probe(out, baseline, echo()), update)
    val before   = Files.readAllBytes(baseline)
    val messages = failures(runSuite(new Probe(out, baseline, wrong)))
    messages.size shouldBe 1
    messages.head should include("exact_match")
    messages.head should include("fr")
    messages.head should include("it")
    Files.readAllBytes(baseline) shouldBe before
    new String(Files.readAllBytes(out.resolve(s"$probeFile.junit.xml")), StandardCharsets.UTF_8) should
      include("<failure")
  }

  it should "not update the baseline unless the flag is true" in {
    val (out, baseline) = dirs
    failures(runSuite(new Probe(out, baseline, echo()), Map("llm4s.eval.update" -> "false"))).size shouldBe 1
    Files.exists(baseline) shouldBe false
    failures(runSuite(new Probe(out, baseline, echo()), Map("llm4s.eval.update" -> "TRUE"))) shouldBe empty
    Files.exists(baseline) shouldBe true
  }

  it should "fail when the dataset does not load, without running the target" in {
    val (out, baseline) = dirs
    val calls           = new AtomicInteger
    val messages =
      failures(runSuite(new Probe(out, baseline, echo(calls), data = Left(ValidationError("file", "line 3 is bad")))))
    messages.size shouldBe 1
    messages.head should include("line 3 is bad")
    calls.get shouldBe 0
  }

  it should "fail when the run cannot start" in {
    val (out, baseline) = dirs
    val twice           = Seq(Scorers.exactMatch[String], Scorers.exactMatch[String])
    val messages        = failures(runSuite(new Probe(out, baseline, echo(), scorers = twice), update))
    messages.size shouldBe 1
    messages.head should include("exact_match")
    Files.exists(baseline) shouldBe false
  }

  it should "refuse to write a partial run as the baseline" in {
    val (out, baseline) = dirs
    val messages =
      failures(runSuite(new Probe(out, baseline, echo(), options = EvalOptions().withMaxCalls(0L)), update))
    messages.size shouldBe 1
    messages.head should include("partial")
    Files.exists(baseline) shouldBe false
  }

  it should "fail, naming the file, when the baseline cannot be read" in {
    val (out, baseline) = dirs
    Files.createDirectories(baseline.getParent)
    Files.write(baseline, "not json".getBytes(StandardCharsets.UTF_8))
    val messages = failures(runSuite(new Probe(out, baseline, echo())))
    messages.size shouldBe 1
    messages.head should include(baseline.toString)
  }

  it should "fail the second of two tests in one suite whose names make the same file name" in {
    val (out, _) = dirs
    val events   = runSuite(new Clashing(out, Files.createTempDirectory("eval-clash")), update)
    successes(events) shouldBe 1
    val messages = failures(events)
    messages.size shouldBe 1
    messages.head should include("Support Bot")
    messages.head should include("rename one")
  }

  it should "keep the files of two suites with a test of the same name apart" in {
    val (out, baseline) = dirs
    failures(runSuite(new Probe(out, baseline, echo()), update)) shouldBe empty
    failures(runSuite(new OtherProbe(out, baseline))) shouldBe empty
    Files.exists(out.resolve(s"$probeFile.json")) shouldBe true
    Files.exists(out.resolve("org.llm4s.eval.evalsuitespec_otherprobe+bddfa494+capitals_check.json")) shouldBe true
  }

  it should "remove a JUnit report of an earlier comparison when it updates the baseline" in {
    val (out, baseline) = dirs
    runSuite(new Probe(out, baseline, echo()), update)
    runSuite(new Probe(out, baseline, echo()))
    Files.exists(out.resolve(s"$probeFile.junit.xml")) shouldBe true
    failures(runSuite(new Probe(out, baseline, echo()), update)) shouldBe empty
    Files.exists(out.resolve(s"$probeFile.junit.xml")) shouldBe false
  }

  // re-gate F3: no file of an earlier run is left to describe a run that failed before writing its own
  it should "remove the files of an earlier run when this one fails before writing them" in {
    val (out, baseline) = dirs
    runSuite(new Probe(out, baseline, echo()), update)
    failures(runSuite(new Probe(out, baseline, echo()))) shouldBe empty
    Files.exists(out.resolve(s"$probeFile.junit.xml")) shouldBe true
    failures(runSuite(new Probe(out, baseline, echo(), data = Left(ValidationError("file", "gone"))))).size shouldBe 1
    Files.exists(out.resolve(s"$probeFile.junit.xml")) shouldBe false
    Files.exists(out.resolve(s"$probeFile.json")) shouldBe false
  }

  it should "remove an earlier JUnit report when the baseline is missing now" in {
    val (out, baseline) = dirs
    runSuite(new Probe(out, baseline, echo()), update)
    runSuite(new Probe(out, baseline, echo()))
    Files.delete(baseline)
    failures(runSuite(new Probe(out, baseline, echo()))).size shouldBe 1
    Files.exists(out.resolve(s"$probeFile.junit.xml")) shouldBe false
  }

  // re-gate F4
  "EvalSuite.filesOf" should "keep suite a with test b.c apart from suite a.b with test c" in {
    EvalSuite.filesOf("a", "b.c") should not be EvalSuite.filesOf("a.b", "c")
    EvalSuite.filesOf("a", "b c") should (startWith("a+").and(endWith("+b_c")))
  }

  // final gate F3: suite ids that map to the same name keep apart by the hash of the raw id
  it should "keep apart suite ids that map alike: a nested class and a name with `_`, or a change of case" in {
    EvalSuite.filesOf("pkg.Foo$Bar", "t") shouldBe "pkg.foo_bar+3bbfc92c+t"
    EvalSuite.filesOf("pkg.Foo_Bar", "t") shouldBe "pkg.foo_bar+bbd10af6+t"
    EvalSuite.filesOf("pkg.Foo", "t") should not be EvalSuite.filesOf("pkg.foo", "t")
  }

  // final gate F1 and F2: a baseline that scored nothing would gate nothing
  "EvalSuite.evaluate with an update" should "refuse a run with no case" in {
    val (out, baseline) = dirs
    val empty           = capitals.copy(examples = List.empty[Example[String, String]])
    val messages        = failures(runSuite(new Probe(out, baseline, echo(), data = Right(empty)), update))
    messages.size shouldBe 1
    // the message names the baseline rule's problem (it said "the run has no case" before the one rule)
    messages.head.linesIterator.next() should endWith("not written as a baseline: no case")
    Files.exists(baseline) shouldBe false
  }

  it should "refuse a run that scored no case on a metric, naming it" in {
    val (out, baseline) = dirs
    // every judge call fails, as with a missing API key: each case has an output, but no score
    val judge = new Scorer[String, String, String] {
      def name: String                                     = "judge.down"
      def kind: ScorerKind                                 = ScorerKind.Judge
      def fingerprint: ScorerFingerprint                   = ScorerFingerprint(name, "1")
      def named(n: String): Scorer[String, String, String] = this
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        Left(ValidationError("apiKey", "missing"))
    }
    val messages =
      failures(runSuite(new Probe(out, baseline, echo(), scorers = Seq(Scorers.exactMatch[String], judge)), update))
    messages.size shouldBe 1
    messages.head should include("judge.down")
    messages.head should include("no case was scored")
    Files.exists(baseline) shouldBe false
  }

  // gate F1(a): a case the target failed on is never part of a healthy baseline
  it should "refuse a run where the target gave no output for some case, naming it" in {
    val (out, baseline) = dirs
    val flaky = Target.fn[String, String]("echo", "1")(s =>
      if (s == "Rome") Left(ValidationError("apiKey", "missing")) else Right(s)
    )
    val messages = failures(runSuite(new Probe(out, baseline, flaky), update))
    messages.size shouldBe 1
    val first = messages.head.linesIterator.next()
    first should endWith("not written as a baseline: no output (the target failed) for it")
    (first should not).include("fr")
    Files.exists(baseline) shouldBe false
  }

  it should "write a baseline whose scorer errs on some case but scores others" in {
    val (out, baseline) = dirs
    val partial = new Scorer[String, String, String] {
      def name: String                                     = "needs_ref"
      def kind: ScorerKind                                 = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint                   = ScorerFingerprint(name, "1")
      def named(n: String): Scorer[String, String, String] = this
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        if (example.id.value == "it") Left(ValidationError("referenceOutput", "none")) else Right(Score.pass())
    }
    failures(runSuite(new Probe(out, baseline, echo(), scorers = Seq(partial)), update)) shouldBe empty
    Files.exists(baseline) shouldBe true
  }

  // the baseline rule at update time: a judge outage on some cases must not become the reference
  it should "refuse a run in which a judge erred on some case, naming the judge and the case" in {
    val (out, baseline) = dirs
    val flaky = new Scorer[String, String, String] {
      def name: String     = "judge.flaky"
      def kind: ScorerKind = ScorerKind.Judge
      def fingerprint: ScorerFingerprint =
        ScorerFingerprint(name, "1", Some(JudgeRecord(org.llm4s.types.ProviderModelTypes.ModelName("j"), "r")))
      def named(n: String): Scorer[String, String, String] = this
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        if (example.id.value == "it") Left(ValidationError("judge", "429")) else Right(Score.pass())
    }
    val messages = failures(runSuite(new Probe(out, baseline, echo(), scorers = Seq(flaky)), update))
    messages.size shouldBe 1
    messages.head.linesIterator.next() should endWith("not written as a baseline: the judge judge.flaky erred on it")
    Files.exists(baseline) shouldBe false
  }

  it should "write and then pass a baseline in which exactMatch errs on a case with no reference" in {
    val (out, baseline) = dirs
    val noRef           = capitals.copy(examples = capitals.examples :+ Example(ExampleId("jp"), "Tokyo", None))
    failures(runSuite(new Probe(out, baseline, echo(), data = Right(noRef)), update)) shouldBe empty
    failures(runSuite(new Probe(out, baseline, echo(), data = Right(noRef)))) shouldBe empty
  }

  // #3729 review: a JUnit write that fails on a failed verdict must not hide the regression
  "EvalSuite.compare" should "report both the regression and a JUnit write that failed" in {
    import RegressionSpec._
    val exactOnly = Seq(fp("exact"))
    val dir       = Files.createTempDirectory("eval-compare")
    val baseline  = dir.resolve("baseline.json")
    EvalRun.write(record(Seq(ok("a", "exact" -> P)), exactOnly), baseline).isRight shouldBe true
    val current = record(Seq(ok("a", "exact" -> F)), exactOnly)
    val junit   = Files.createTempFile("not-a-dir", ".txt").resolve("x.junit.xml")
    val message =
      EvalSuite.compare("capitals", current, baseline, Seq(Threshold.NoNewFailures("exact")), junit).left.toOption.get
    message should include("the evaluation regressed")
    message should include("the JUnit report was not written")
    message should include(s"cannot write $junit")
    message should include("verdict: failed")
  }
}
