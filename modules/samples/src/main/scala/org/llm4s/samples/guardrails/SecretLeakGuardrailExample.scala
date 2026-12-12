package org.llm4s.samples.guardrails

import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.graph.middleware.GuardrailMiddleware
import org.llm4s.agent.guardrails.builtin.SecretLeakGuardrail
import org.llm4s.llmconnect.model.AssistantMessage
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * `SecretLeakGuardrail` on both sides of an agent, with a scripted model.
 *
 * As an input guardrail in `masking` mode it replaces a pasted API key with a placeholder before anything of the turn
 * is stored, so the key never reaches the model. As an output guardrail in its default `Block` mode it refuses an
 * answer that contains a key, and the run ends `AgentStatus.Blocked`.
 *
 * Both keys below are made up: they only have the shape the guardrail looks for.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.guardrails.SecretLeakGuardrailExample"`
 */
object SecretLeakGuardrailExample {

  /** A made-up OpenAI-style key: `sk-` and 24 letters and digits. */
  val PastedKey: String = "sk-FAKEKEYFORTHEDEMO1234567"

  /** A made-up AWS access key id: `AKIA` and 16 upper-case letters or digits. */
  val LeakedKey: String = "AKIAFAKEFORTHEDEMO00"

  val Question: String = s"My key $PastedKey stopped working. Why might that be?"
  val FirstAnswer: String =
    "A key usually stops working when it is revoked or rotated. Create a new one and never share it."
  val FollowUp: String    = "Can you show me an example AWS access key?"
  val LeakyAnswer: String = s"Sure, here is one: $LeakedKey"

  /**
   * What the two turns did, for `main` to print and for the spec to check.
   *
   * @param requests     every conversation the model received, each as its messages' text
   * @param firstStatus  how turn 1 ended
   * @param secondStatus how turn 2 ended
   * @param secondAnswer turn 2's answer, if the run kept one
   */
  final case class Outcome(
    requests: Vector[Vector[String]],
    firstStatus: AgentStatus,
    secondStatus: AgentStatus,
    secondAnswer: Option[String]
  )

  def run(): Result[Outcome] = {
    val client = new ScriptedClient((_, call) => Right(AssistantMessage(if (call == 1) FirstAnswer else LeakyAnswer)))
    val guardrails = new GuardrailMiddleware(
      input = Seq(SecretLeakGuardrail.masking),
      output = Seq(SecretLeakGuardrail())
    )
    for {
      agent  <- Agent.builder("support", client).withMiddleware(guardrails).build()
      first  <- agent.run(Question)
      second <- agent.continueConversation(first, FollowUp)
    } yield Outcome(
      requests = client.calls.map { case (conversation, _) => conversation.messages.map(_.content).toVector },
      firstStatus = first.status,
      secondStatus = second.status,
      secondAnswer = second.answer
    )
  }

  private def describe(status: AgentStatus): String = status match {
    case AgentStatus.Completed(answer)          => s"Completed: $answer"
    case AgentStatus.Blocked(guardrail, reason) => s"Blocked by $guardrail: ${reason.getOrElse("no reason given")}"
    case other                                  => other.toString
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(outcome) =>
        println("Turn 1: the user pasted a key")
        println(s"  the model received: ${outcome.requests.headOption.flatMap(_.lastOption).getOrElse("")}")
        println(s"  ${describe(outcome.firstStatus)}")
        println()
        println("Turn 2: the model's answer held an AWS access key id")
        println(s"  ${describe(outcome.secondStatus)}")
        println(s"  answer kept: ${outcome.secondAnswer.getOrElse("(none)")}")
      case Left(error) =>
        println(s"Secret leak guardrail example failed: ${error.formatted}")
        sys.exit(1)
    }
}
