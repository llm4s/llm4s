package org.llm4s.samples.eval

import org.llm4s.eval.{ ConsoleReport, RunOutcome }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineEvalExampleSpec extends AnyFlatSpec with Matchers {

  private val run = OfflineEvalExample.run().fold(error => fail(error.formatted), identity)

  "OfflineEvalExample" should "run every case and score two of three as passed" in {
    run.header.outcome shouldBe RunOutcome.Complete
    run.cases.map(_.exampleId.value) shouldBe Vector("fr", "it", "jp")
    val metric = run.metric("exact_match").getOrElse(fail("no exact_match metric"))
    (metric.n, metric.errors, metric.missing) shouldBe ((3, 0, 0))
    metric.passRate shouldBe Some(2.0 / 3)
  }

  it should "count the three calls through the run meter" in {
    run.cost.calls shouldBe 3
    run.cost.usage.inputTokens shouldBe 60
  }

  it should "report the wrong answer" in {
    ConsoleReport.render(run) should include("it exact_match: fail: does not match the reference")
  }
}
