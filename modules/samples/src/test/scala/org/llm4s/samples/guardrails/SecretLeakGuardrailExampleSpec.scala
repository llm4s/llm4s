package org.llm4s.samples.guardrails

import org.llm4s.agent.AgentStatus
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SecretLeakGuardrailExampleSpec extends AnyFlatSpec with Matchers {
  import SecretLeakGuardrailExample.{ FirstAnswer, LeakedKey, Outcome, PastedKey }

  private val outcome: Outcome = SecretLeakGuardrailExample.run().fold(error => fail(error.formatted), identity)

  "SecretLeakGuardrailExample" should "send the pasted key to the model in no request" in {
    outcome.requests should not be empty
    outcome.requests.flatten.foreach(text => (text should not).include(PastedKey))
  }

  it should "send the masked question to the model on the first call" in {
    outcome.requests.head.last shouldBe "My key [REDACTED_OPENAI_KEY] stopped working. Why might that be?"
  }

  it should "complete turn 1 with the scripted answer" in {
    outcome.firstStatus shouldBe AgentStatus.Completed(FirstAnswer)
  }

  it should "block turn 2, whose answer holds an AWS access key id" in {
    outcome.secondStatus match {
      case AgentStatus.Blocked(guardrail, reason) =>
        guardrail shouldBe "SecretLeakGuardrail"
        reason.getOrElse("") should include("AWS Access Key ID")
        (reason.getOrElse("") should not).include(LeakedKey)
      case other => fail(s"expected turn 2 to be blocked, got $other")
    }
  }

  it should "keep no answer for turn 2, so the leaked key is not returned" in {
    outcome.secondAnswer shouldBe None
  }

  it should "call the model once per turn" in {
    outcome.requests.size shouldBe 2
  }
}
