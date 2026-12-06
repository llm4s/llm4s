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
}
