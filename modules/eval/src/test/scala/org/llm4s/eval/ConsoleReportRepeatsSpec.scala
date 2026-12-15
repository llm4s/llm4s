package org.llm4s.eval

import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration._

/**
 * `ConsoleReport.render` of a run with repeats: the header says how many, a problem that differs between repeats names
 * its repeat, and one that is the same on every repeat (a case scorer's, written into each slot) is listed once.
 */
class ConsoleReportRepeatsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val data = Dataset[String, String](
    id = DatasetId("d"),
    name = "capitals",
    description = "",
    examples = List(Example(ExampleId("fr"), "Paris", Some("Paris"))),
    createdAt = Instant.EPOCH
  )

  private val target = new Target[String, String] {
    val fingerprint: TargetFingerprint            = TargetFingerprint("t", "1")
    def cacheKey(input: String): String           = input
    def promptHash(input: String): Option[String] = None
    def run(input: String, context: CaseContext): Result[TargetOutput[String]] =
      Right(TargetOutput(if (context.repeat == 1) "Lyon" else input, Duration.Zero))
  }

  private lazy val report = ConsoleReport.render(
    Eval
      .run(
        data,
        target,
        Seq(Scorers.exactMatch[String], SelfConsistency.jaccard[String, String](passAt = Some(0.9))),
        EvalOptions().withRepeats(3)
      )
      .value
  )

  "ConsoleReport.render" should "say how many repeats each case ran" in {
    report.linesIterator.next() should include("3 repeats")
  }

  it should "name the repeat of a problem that differs between repeats" in {
    report should include("fr exact_match repeat 1: fail: does not match the reference")
    (report should not).include("exact_match repeat 0")
  }

  it should "list a problem every repeat shares once" in {
    report.linesIterator.count(_.contains("consistency.jaccard")) shouldBe 3 // table row, intervals, one problem
    report should include("fr consistency.jaccard: fail (every repeat)")
  }

  it should "leave a run with one repeat as it was" in {
    val one = ConsoleReport.render(Eval.run(data, target, Seq(Scorers.exactMatch[String])).value)
    (one.linesIterator.next() should not).include("repeat")
  }
}
