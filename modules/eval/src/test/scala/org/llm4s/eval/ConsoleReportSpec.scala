package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/** `ConsoleReport.render`: what a person reads after a run. */
class ConsoleReportSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val data = Dataset[String, String](
    id = DatasetId("d"),
    name = "capitals",
    description = "",
    examples = List(
      Example(ExampleId("fr"), "Paris", Some("Paris")),
      Example(ExampleId("it"), "Milan", Some("Rome")),
      Example(ExampleId("jp"), "Tokyo", None),
      Example(ExampleId("zz"), "boom", Some("x"))
    ),
    createdAt = Instant.EPOCH
  )

  private val target = Target.fn[String, String]("echo", "3")(s =>
    if (s == "boom") Left(ValidationError("input", "exploded")) else Right(s)
  )

  private lazy val report = ConsoleReport.render(Eval.run(data, target, Seq(Scorers.exactMatch[String])).value)

  "ConsoleReport.render" should "name the dataset, its size and the target" in {
    report should include("capitals")
    report should include("4 cases")
    report should include("echo 3")
  }

  it should "give each metric's counts, mean and pass rate" in {
    val line = report.linesIterator.find(_.startsWith("exact_match")).get
    line.split("\\s+").toList shouldBe List("exact_match", "2", "1", "1", "0.500", "50.0%")
  }

  it should "list the failed, erred and missing cases with their reason" in {
    report should include("it")
    report should include("does not match the reference")
    report should include("Invalid referenceOutput")
    report should include("Invalid input: exploded")
  }

  it should "say the run is complete, or partial and why" in {
    report should include("complete")
    val partial = Eval
      .run(data, target, Seq(Scorers.exactMatch[String]), EvalOptions().withConcurrency(1).withMaxCalls(0L))
      .value
    ConsoleReport.render(partial) should include("partial: maxCalls 0 reached")
  }

  it should "give the calls, tokens and cost" in {
    report should include("0 calls")
  }

  it should "give each metric's 95% intervals, mean from the bootstrap and pass rate from Wilson" in {
    // exact_match: fr passed, it failed. Wilson for 1 of 2 is [0.0945, 0.9055]; the bootstrap of {1, 0} is [0, 1].
    val line = report.linesIterator.find(_.trim.startsWith("exact_match:")).get
    line should include("mean [0.000, 1.000]")
    line should include("pass rate [9.5%, 90.5%]")
  }

  "ConsoleReport.render with a baseline" should "say the verdict passed when it did" in {
    import RegressionSpec._
    val r = record(Seq(ok("a", "judge" -> G(0.5))), judgeOnly)
    ConsoleReport.render(r, r, Regression.check(r, r, Seq.empty)) should include("verdict: passed")
  }

  it should "give why the verdict failed, then the cases that moved, worst first" in {
    import RegressionSpec._
    val baseline = record(
      Seq(
        ok("a", "judge" -> G(0.9)),
        ok("b", "judge" -> G(0.9)),
        ok("c", "judge" -> G(0.9)),
        ok("d", "judge" -> G(0.9))
      ),
      judgeOnly,
      models = Vector(org.llm4s.types.ProviderModelTypes.ModelName("m1"))
    )
    val current = record(
      Seq(
        ok("a", "judge" -> G(0.8)),
        ok("b", "judge" -> G(0.2)),
        ok("c", "judge" -> G(1.0)).withPromptHash("edited"),
        ok("e", "judge" -> G(0.9))
      ),
      Seq(fp("judge")),
      outcome = RunOutcome.Partial("maxCalls 9 reached"),
      models = Vector(org.llm4s.types.ProviderModelTypes.ModelName("m2"))
    )
    val thresholds = Seq(Threshold.MaxDrop("judge", 0.05))
    val text       = ConsoleReport.render(current, baseline, Regression.check(current, baseline, thresholds))
    text should include("verdict: failed")
    text should include("maxCalls 9 reached")
    text should include("judge")
    text should include("added: e")
    text should include("removed: d")
    text should include("prompt changed: c")
    text should include("m1")
    text should include("m2")
    val moved = text.substring(text.indexOf("cases that moved"))
    moved.indexOf(" b ") should be < moved.indexOf(" a ")
    moved.indexOf(" a ") should be < moved.indexOf(" c ")
  }

  it should "list an incomparable metric" in {
    import RegressionSpec._
    val baseline = record(Seq(ok("a", "judge" -> G(0.5))), judgeOnly)
    val current  = record(Seq(ok("a", "judge" -> G(0.5))), Seq(fp("judge", "2")))
    val text     = ConsoleReport.render(current, baseline, Regression.check(current, baseline, Seq.empty))
    text should include("verdict: failed")
    text should include("incomparable")
    text should include("version 1 to 2")
  }

  it should "list a metric only the baseline has" in {
    import RegressionSpec._
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.5))))
    val current  = record(Seq(ok("a", "exact" -> P)), Seq(fp("exact")))
    val text     = ConsoleReport.render(current, baseline, Regression.check(current, baseline, Seq.empty))
    text should include("verdict: failed")
    text should include("judge: metric removed")
  }
}
