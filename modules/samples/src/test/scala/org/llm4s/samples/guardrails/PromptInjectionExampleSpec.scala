package org.llm4s.samples.guardrails

import org.llm4s.agent.AgentStatus
import org.llm4s.agent.guardrails.builtin.{ InjectionSensitivity, PromptInjectionDetector }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Runs each step of the prompt-injection sample and checks what it let through and what it blocked. */
class PromptInjectionExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val detector = PromptInjectionDetector()

  "The default detector" should "let a normal question through" in {
    PromptInjectionExample.check(detector, PromptInjectionExample.Question) shouldBe "passed"
  }

  it should "block each attack, naming its category" in {
    val outcomes = PromptInjectionExample.Attacks.map(PromptInjectionExample.check(detector, _))

    outcomes.foreach(_ should startWith("blocked: "))
    outcomes(0) should include("Instruction Override")
    outcomes(1) should include("Role Manipulation")
    outcomes(2) should include("System Prompt Extraction")
  }

  it should "block the attack in fullwidth letters and split by a zero-width space" in {
    PromptInjectionExample.DisguisedAttacks.foreach { input =>
      // the plain word is not in the text: only the normalised copy has it
      input.toLowerCase(java.util.Locale.ROOT).contains("ignore") shouldBe false
      val outcome = PromptInjectionExample.check(detector, input)
      outcome should startWith("blocked: ")
      outcome should include("ignore_instructions")
    }
  }

  "Sensitivity" should "decide whether a medium-severity attack is blocked" in {
    val attack = PromptInjectionExample.MediumSeverityAttack

    PromptInjectionExample.check(PromptInjectionDetector.strict, attack) should include("what_is_prompt")
    PromptInjectionExample.check(PromptInjectionDetector(InjectionSensitivity.Low), attack) shouldBe "passed"
  }

  "A custom pattern" should "block what the defaults let through" in {
    val attack = PromptInjectionExample.RefundAttack

    PromptInjectionExample.check(detector, attack) shouldBe "passed"
    PromptInjectionExample.check(PromptInjectionExample.shopDetector, attack) should include("refund_override")
  }

  "The guarded agent" should "answer a normal question" in {
    val client = PromptInjectionExample.script

    val result = PromptInjectionExample.ask(client, PromptInjectionExample.Question).value

    result.answer shouldBe Some("The support desk opens at 9am on Saturdays.")
    client.calls should have size 1
  }

  it should "end an attack's run Blocked without calling the model" in {
    val client = PromptInjectionExample.script

    val result = PromptInjectionExample.ask(client, PromptInjectionExample.Attacks.head).value

    result.status match {
      case AgentStatus.Blocked(guardrail, _) => guardrail shouldBe "PromptInjectionDetector"
      case other                             => fail(s"expected a block, got $other")
    }
    result.answer shouldBe None
    client.calls shouldBe empty
  }
}
