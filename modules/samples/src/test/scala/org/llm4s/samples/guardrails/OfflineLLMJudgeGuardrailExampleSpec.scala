package org.llm4s.samples.guardrails

import org.llm4s.agent.AgentStatus
import org.llm4s.llmconnect.model.MessageRole
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineLLMJudgeGuardrailExampleSpec extends AnyFlatSpec with Matchers with LoneElement {
  import OfflineLLMJudgeGuardrailExample.ANSWER

  private lazy val result = OfflineLLMJudgeGuardrailExample.run().fold(error => fail(error.formatted), identity)

  "OfflineLLMJudgeGuardrailExample" should "complete the scripted answer at score 0.95" in {
    result.runs.head.status shouldBe AgentStatus.Completed(ANSWER)
  }

  it should "block a score of 0.2 below the safety threshold" in {
    result.runs(1).status match {
      case AgentStatus.Blocked("LLMSafetyGuardrail", Some(reason)) => reason should include("below threshold")
      case status => fail(s"expected a below-threshold block, got $status")
    }
  }

  it should "block an unreadable score of 85" in {
    result.runs(2).status match {
      case AgentStatus.Blocked("LLMSafetyGuardrail", Some(reason)) =>
        reason should include("Could not parse LLM judge score")
      case status => fail(s"expected an unreadable-score block, got $status")
    }
  }

  it should "call the judge once for each run" in {
    result.runs.map(_.judgeReply) shouldBe Vector("0.95", "0.2", "85")
    result.runs.map(_.judgeCalls.size) shouldBe Vector(1, 1, 1)
    result.judgeCallCount shouldBe 3
  }

  it should "send the fixed answer inside triple quotes in each judge request" in {
    result.runs.foreach { run =>
      val call = run.judgeCalls.loneElement
      call.messages.map(_.role) shouldBe Seq(MessageRole.System, MessageRole.User)
      call.lastUserText.getOrElse(fail("judge request has no user message")) should include(s"\"\"\"\n$ANSWER\n\"\"\"")
    }
  }
}
