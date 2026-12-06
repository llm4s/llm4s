package org.llm4s.samples.basic

import org.llm4s.trace.TraceEvent.RunStatus
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineAgentTracingExampleSpec extends AnyFlatSpec with Matchers {
  import OfflineAgentTracingExample.{ RunEnd, Usage }

  private val result = OfflineAgentTracingExample.run().fold(error => fail(error.formatted), identity)

  "OfflineAgentTracingExample" should "record exactly one AgentRunEnded per run" in {
    result.runEnds.size shouldBe 2
  }

  it should "end the first run Completed" in {
    result.runEnds.headOption shouldBe Some(RunEnd(RunStatus.Completed, None))
  }

  it should "end the second run Blocked, naming the guardrail" in {
    result.runEnds.lift(1) shouldBe Some(RunEnd(RunStatus.Blocked, Some("LengthCheck")))
  }

  it should "record the scripted token usage for the one model call" in {
    result.usages shouldBe Vector(Usage)
  }

  it should "record the model call and the run end" in {
    (result.eventTypes should contain).allOf("token_usage_recorded", "agent_run_ended")
  }
}
