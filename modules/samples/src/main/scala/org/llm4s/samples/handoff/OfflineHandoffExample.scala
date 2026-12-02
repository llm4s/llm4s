package org.llm4s.samples.handoff

import org.llm4s.agent.{ Agent, AgentResult, Handoff }
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, MessageRole, ToolCall, ToolCallId }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.samples.util.AgentResults
import org.llm4s.types.Result

/**
 * A handoff between two agents whose models are scripted, so it runs with no API key and no network, and prints the
 * same output every time.
 *
 * A `triage` agent answers general questions itself and hands billing questions to a `billing` specialist. The
 * model is offered each handoff as a tool named `handoff_to_<id>` with a `reason` argument. When it calls that tool
 * (the call must be the only tool call in its message) the conversation moves to the target agent, which answers
 * with its own system prompt and stays active for the thread's next turns.
 *
 * Each agent has its own [[org.llm4s.samples.cookbook.ScriptedClient ScriptedClient]], which records every call, so
 * the sample can print which model each turn reached:
 *  1. a general question: triage answers and the billing model is never called;
 *  2. a billing question: the triage model calls `handoff_to_billing`, and the billing model answers;
 *  3. a follow-up on the same thread with `continueConversation`: it goes straight to billing, not through triage;
 *  4. the same handoff after an earlier turn, with `preserveContext` `true` (the default) and `false`: the billing
 *     model is sent the whole conversation, or only the user's last question and the transfer.
 *
 * With a real provider the model decides when to hand off, from the handoff's reason and the triage agent's system
 * prompt: see `SimpleTriageHandoffExample`.
 *
 * Run with: `sbt "samples/runMain org.llm4s.samples.handoff.OfflineHandoffExample"`
 */
object OfflineHandoffExample {

  val GeneralQuestion: String  = "What are your opening hours?"
  val BillingQuestion: String  = "I was charged twice for invoice 1042."
  val FollowUpQuestion: String = "How long will the refund take?"

  val TriageAnswer: String   = "We are open 9am to 5pm, Monday to Friday."
  val BillingAnswer: String  = "I can see the duplicate charge on invoice 1042 and have refunded it."
  val FollowUpAnswer: String = "Refunds reach your account within 5 working days."

  /** The last thing the user said in `conversation`. */
  private def lastQuestion(conversation: Conversation): String =
    conversation.filterByRole(MessageRole.User).lastOption.fold("")(_.content)

  /**
   * The triage model: a question about an invoice is handed to billing, anything else answered directly. The
   * handoff is the only tool call in its message; the runtime refuses a message that mixes a handoff with another call.
   */
  def triageScript: ScriptedClient = new ScriptedClient((conversation, _) =>
    Right(
      if (lastQuestion(conversation).contains("invoice"))
        AssistantMessage(
          None,
          Seq(
            ToolCall(
              ToolCallId("call_1"),
              "handoff_to_billing",
              ujson.Obj("reason" -> "The customer asks about an invoice")
            )
          )
        )
      else AssistantMessage(TriageAnswer)
    )
  )

  /** The billing model: one answer for a question about a refund, another for anything else. */
  def billingScript: ScriptedClient = new ScriptedClient((conversation, _) =>
    Right(AssistantMessage(if (lastQuestion(conversation).contains("refund")) FollowUpAnswer else BillingAnswer))
  )

  /** A triage agent, the two scripted models behind it and its billing specialist. */
  final case class Desk(agent: Agent, triage: ScriptedClient, billing: ScriptedClient)

  /**
   * Builds the triage agent. The handoff's id must equal the id of the builder it targets, `billing`.
   *
   * @param preserveContext `true` sends billing the conversation so far; `false` only the user's last question and
   *                        the transfer, for a specialist that should not see what was said before
   */
  def desk(preserveContext: Boolean = true): Result[Desk] = {
    val triage  = triageScript
    val billing = billingScript
    val billingBuilder = Agent
      .builder("billing", billing)
      .withSystemPrompt("You are a billing specialist. Answer questions about invoices and payments.")
    Agent
      .builder("triage", triage)
      .withSystemPrompt("You are a support triage agent. Hand billing questions to the billing specialist.")
      .withHandoffs(Handoff.to("billing", billingBuilder, "Questions about invoices and payments", preserveContext))
      .build()
      .map(Desk(_, triage, billing))
  }

  /** The user messages a model was sent in its first call, oldest first. */
  def firstCallQuestions(client: ScriptedClient): Seq[String] =
    client.calls.headOption.toSeq.flatMap(_._1.filterByRole(MessageRole.User)).map(_.content)

  /** A general question, then the billing question on the same thread: billing is handed a two-turn conversation. */
  def handoffAfterAnEarlierTurn(preserveContext: Boolean): Result[Desk] =
    for {
      d     <- desk(preserveContext)
      first <- d.agent.run(GeneralQuestion)
      _     <- d.agent.continueConversation(first, BillingQuestion)
    } yield d

  /** Prints a turn: its answer, the agent the thread is now with, and how often each model has been called. */
  private def report(question: String, result: AgentResult, d: Desk): Unit = {
    println(s"  user:   $question")
    println(s"  answer: ${AgentResults.answerOrStatus(result)}")
    println(s"  active agent: ${result.activeAgent.value}")
    println(s"  model calls so far: triage ${d.triage.calls.size}, billing ${d.billing.calls.size}")
  }

  def main(args: Array[String]): Unit = {
    val outcome = for {
      general       <- desk()
      generalResult <- general.agent.run(GeneralQuestion)
      _ = {
        println("1. A general question: triage answers")
        println(
          s"  tools offered to the triage model: ${general.triage.calls.head._2.tools.map(_.name).mkString(", ")}"
        )
        report(GeneralQuestion, generalResult, general)
      }

      support       <- desk()
      billingResult <- support.agent.run(BillingQuestion)
      _ = {
        println("2. A billing question: triage hands off, billing answers")
        report(BillingQuestion, billingResult, support)
      }

      followUp <- support.agent.continueConversation(billingResult, FollowUpQuestion)
      _ = {
        println("3. A follow-up on the same thread: it stays with billing")
        report(FollowUpQuestion, followUp, support)
      }

      kept    <- handoffAfterAnEarlierTurn(preserveContext = true)
      dropped <- handoffAfterAnEarlierTurn(preserveContext = false)
      _ = {
        println("4. What billing is sent when the handoff follows an earlier turn")
        println(s"  preserveContext = true:  ${firstCallQuestions(kept.billing).mkString(" | ")}")
        println(s"  preserveContext = false: ${firstCallQuestions(dropped.billing).mkString(" | ")}")
      }
    } yield ()

    outcome.left.foreach(error => println(s"failed: ${error.formatted}"))
  }
}
