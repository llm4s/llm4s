package org.llm4s.samples.agent

import org.llm4s.agent.graph.CheckpointStatus
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineSubagentExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private lazy val outcome = OfflineSubagentExample.run().value

  "OfflineSubagentExample" should "offer the lead the task tool" in {
    outcome.leadTools should contain("task")
  }

  it should "give the summariser the task call's description as its query" in {
    outcome.childQuery shouldBe Some(OfflineSubagentExample.Description)
  }

  it should "report the summariser's answer to the lead as the tool result" in {
    outcome.report shouldBe Some(OfflineSubagentExample.Summary)
  }

  it should "complete with the scripted answer built on the summary" in {
    outcome.answer shouldBe Some(s"Brief: ${OfflineSubagentExample.Summary}")
  }

  it should "list one completed child thread, run by the summariser" in {
    outcome.children shouldBe Vector("summariser" -> CheckpointStatus.Completed)
  }
}
