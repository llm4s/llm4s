package org.llm4s.samples.context

import org.llm4s.context.ContextStage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineContextPipelineExampleSpec extends AnyFlatSpec with Matchers {
  import OfflineContextPipelineExample.*

  private val comparison = OfflineContextPipelineExample.run().fold(error => fail(error.formatted), identity)

  private def stepOf(run: PipelineRun, stage: ContextStage): StageFigures =
    run.steps.find(_.stage == stage).getOrElse(fail(s"no $stage step in the run \"${run.label}\""))

  "OfflineContextPipelineExample" should "report the four stages in the order they run" in {
    val stages = Vector(
      ContextStage.ToolDeterministicCompaction,
      ContextStage.HistoryCompression,
      ContextStage.LLMHistorySqueeze,
      ContextStage.FinalTokenTrim
    )

    comparison.on.steps.map(_.stage) shouldBe stages
    comparison.off.steps.map(_.stage) shouldBe stages
  }

  it should "start both runs from the same conversation" in {
    comparison.on.originalTokens shouldBe comparison.off.originalTokens
    comparison.on.originalTokens should be > Budget
  }

  it should "apply the history squeeze, calling the scripted model, when LLM compression is on" in {
    val squeeze = stepOf(comparison.on, ContextStage.LLMHistorySqueeze)

    squeeze.applied shouldBe true
    squeeze.tokensAfter should be < squeeze.tokensBefore
    comparison.on.squeezeCalls should be > 0
  }

  it should "skip the history squeeze, never calling the scripted model, when LLM compression is off" in {
    stepOf(comparison.off, ContextStage.LLMHistorySqueeze).applied shouldBe false
    comparison.off.squeezeCalls shouldBe 0
  }

  it should "fit the conversation in the budget in both runs" in {
    comparison.on.finalTokens should be <= Budget
    comparison.off.finalTokens should be <= Budget
  }
}
