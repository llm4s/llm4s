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
    Files.exists(out.resolve("capitals_check.json")) shouldBe true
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
    EvalRun.read(out.resolve("capitals_check.json")).isRight shouldBe true
    new String(Files.readAllBytes(out.resolve("capitals_check.junit.xml")), StandardCharsets.UTF_8) should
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
    new String(Files.readAllBytes(out.resolve("capitals_check.junit.xml")), StandardCharsets.UTF_8) should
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
}
