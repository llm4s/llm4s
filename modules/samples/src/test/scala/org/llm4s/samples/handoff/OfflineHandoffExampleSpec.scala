package org.llm4s.samples.handoff

import org.llm4s.llmconnect.model.{ MessageRole, ToolMessage }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Runs the offline handoff sample's turns and checks which scripted model each one reached. */
class OfflineHandoffExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  import OfflineHandoffExample.*

  "A general question" should "be answered by triage and never reach the billing model" in {
    val d = desk().value

    val result = d.agent.run(GeneralQuestion).value

    result.answer shouldBe Some(TriageAnswer)
    result.activeAgent.value shouldBe "triage"
    d.triage.calls should have size 1
    d.billing.calls shouldBe empty
  }

  "The triage model" should "be offered the handoff as a tool named handoff_to_billing" in {
    val d = desk().value

    d.agent.run(GeneralQuestion).value

    d.triage.calls.head._2.tools.map(_.name) shouldBe Seq("handoff_to_billing")
  }

  "A billing question" should "be handed off and answered by the billing model" in {
    val d = desk().value

    val result = d.agent.run(BillingQuestion).value

    result.answer shouldBe Some(BillingAnswer)
    result.activeAgent.value shouldBe "billing"
    d.triage.calls should have size 1
    d.billing.calls should have size 1
    result.messages.collect { case t: ToolMessage => t.content } shouldBe Seq("Transferred to billing")
  }

  it should "reach billing with billing's own system prompt and no handoff tool" in {
    val d = desk().value

    d.agent.run(BillingQuestion).value

    val (conversation, options) = d.billing.calls.head
    conversation.filterByRole(MessageRole.System).map(_.content) shouldBe Seq(
      "You are a billing specialist. Answer questions about invoices and payments."
    )
    options.tools shouldBe empty
  }

  "A follow-up on the thread" should "go to the billing model, not back through triage" in {
    val d     = desk().value
    val first = d.agent.run(BillingQuestion).value

    val next = d.agent.continueConversation(first, FollowUpQuestion).value

    next.answer shouldBe Some(FollowUpAnswer)
    next.activeAgent.value shouldBe "billing"
    next.threadId shouldBe first.threadId
    d.triage.calls should have size 1
    d.billing.calls should have size 2
  }

  "preserveContext" should "decide whether billing is sent the turn before the handoff" in {
    val kept    = handoffAfterAnEarlierTurn(preserveContext = true).value
    val dropped = handoffAfterAnEarlierTurn(preserveContext = false).value

    firstCallQuestions(kept.billing) shouldBe Seq(GeneralQuestion, BillingQuestion)
    firstCallQuestions(dropped.billing) shouldBe Seq(BillingQuestion)
  }
}
