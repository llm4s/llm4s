package org.llm4s.samples.agent

import org.llm4s.agent.graph.{ GraphError, ToolName }
import org.llm4s.llmconnect.model.ToolCallId
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class OfflineRecoverExampleSpec extends AnyFunSuite with Matchers {
  private lazy val result = OfflineRecoverExample.run().fold(error => fail(error.formatted), identity)

  test("the first run fails with the deploy tool's ToolFailed") {
    result.failure match {
      case failed: GraphError.ToolFailed =>
        failed.tool shouldBe ToolName("deploy")
        failed.toolCallId shouldBe ToolCallId("deploy-call")
        failed.cause.message should include("target unreachable")
      case other => fail(s"expected ToolFailed, got $other")
    }
  }

  test("recover finishes the thread without running read_config or the model's tool-call turn again") {
    result.answer shouldBe OfflineRecoverExample.Answer
    result.readRuns shouldBe 1
    result.deployRuns shouldBe 2
    result.modelCalls shouldBe 2
  }
}
