package org.llm4s.samples.guardrails

import org.llm4s.agent.guardrails.builtin.PIIMasker
import org.llm4s.agent.{ Agent, AgentResult }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, MessageRole }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.samples.util.AgentResults
import org.llm4s.types.Result

/**
 * Shows the built-in [[org.llm4s.agent.guardrails.builtin.PIIMasker PIIMasker]], a guardrail that replaces personal
 * data with `[REDACTED_*]` placeholders. It matches regular expressions, so it needs no model call, and unlike a
 * validator it never refuses a text: `validate` always succeeds, with the masked text.
 *
 * It runs four steps and prints what each one masked:
 *  1. the default masker (SSN, credit card, email, phone) on a few messages, with `containsPII` and `summarizePII`;
 *  2. the presets `contactInfo`, `financial`, `identity` and `all` on one message, each masking only its own types;
 *  3. the masker on a model's reply, as an output guardrail would apply it;
 *  4. the masker on an agent whose model is scripted: the model is sent the masked question, never the original.
 *
 * A guardrail is set on the agent's builder, for what the user sends, what the model answers, or both:
 * {{{
 * Agent.builder("support", client)
 *   .withInputGuardrails(PIIMasker())
 *   .withOutputGuardrails(PIIMasker())
 *   .build()
 * }}}
 *
 * The patterns match shapes, not meaning: a number shaped like a card is masked whether or not it is one, and a name
 * or a street address is not detected at all. The bank-account pattern of `financial` is any run of 8 to 17 digits,
 * so in step 2 it also masks the digits of the passport number.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.guardrails.PIIMaskerExample"`
 */
object PIIMaskerExample {

  /** A message with nothing to mask. */
  val CleanMessage: String = "My order arrived damaged. What are my options?"

  /** Messages a support desk might receive; every person and number in them is made up. */
  val Messages: Seq[String] = Seq(
    CleanMessage,
    "Please email the invoice to jane.doe@example.com or call me on 415-555-0132.",
    "My SSN is 123-45-6789 and I paid with card 4111 1111 1111 1111.",
    "Reach me at j.smith@example.org, j.smith@example.net or +44 20 7946 0958."
  )

  /** One message holding a type from each preset, so the presets can be told apart. */
  val MixedMessage: String =
    "Jane Doe, born 04/12/1988, passport X12345678, SSN 123-45-6789, account 000123456789, " +
      "jane.doe@example.com, 415-555-0132, signed in from 203.0.113.42."

  /** The presets by name, in the order they are printed. */
  val Presets: Seq[(String, PIIMasker)] = Seq(
    "contactInfo" -> PIIMasker.contactInfo,
    "financial"   -> PIIMasker.financial,
    "identity"    -> PIIMasker.identity,
    "all"         -> PIIMasker.all
  )

  /** What a model might answer after looking a customer up. */
  val ModelReply: String =
    "I found your record: the card on file is 4111-1111-1111-1111 and we will write to jane.doe@example.com."

  val Question: String = "I am locked out. My email is jane.doe@example.com and my phone is 415-555-0132."

  /** `text` as the guardrail passes it on. `validate` is never a `Left` for this guardrail. */
  def mask(masker: PIIMasker, text: String): String =
    masker.validate(text).fold(error => s"failed: ${error.message}", identity)

  /** How many matches of each type `text` holds, by type name in alphabetical order, or `none`. */
  def summary(masker: PIIMasker, text: String): String = {
    val counts = masker.summarizePII(text).toSeq.sortBy(_._1)
    if (counts.isEmpty) "none" else counts.map { case (name, count) => s"$name x$count" }.mkString(", ")
  }

  /** An agent that masks PII in every question before the model sees it. */
  def maskingAgent(client: LLMClient): Result[Agent] =
    Agent
      .builder("pii-masker-example", client)
      .withInputGuardrails(PIIMasker())
      .build()

  def ask(client: LLMClient, query: String): Result[AgentResult] =
    maskingAgent(client).flatMap(_.run(query))

  /** A model that answers every question the same way, so the sample needs no API key. */
  def script: ScriptedClient =
    new ScriptedClient((_, _) => Right(AssistantMessage("I have sent a reset link to the address on file.")))

  /** The user messages `client` was sent, oldest first. */
  def questionsSent(client: ScriptedClient): Seq[String] =
    client.calls.flatMap(_._1.filterByRole(MessageRole.User)).map(_.content)

  def main(args: Array[String]): Unit = {
    val masker = PIIMasker()

    println("1. The default masker")
    Messages.foreach { message =>
      println(s"  $message")
      println(s"    -> ${mask(masker, message)}")
      println(s"    contains PII: ${masker.containsPII(message)}; found: ${summary(masker, message)}")
    }

    println("2. Presets")
    println(s"  $MixedMessage")
    Presets.foreach { case (name, preset) =>
      println(s"    $name (${preset.piiTypes.map(_.name).mkString(", ")}):")
      println(s"      ${preset.transform(MixedMessage)}")
    }

    println("3. On a model's reply")
    println(s"  $ModelReply")
    println(s"    -> ${masker.transform(ModelReply)}")

    println("4. On an agent")
    val client  = script
    val outcome = ask(client, Question).fold(error => s"failed: ${error.formatted}", AgentResults.answerOrStatus)
    println(s"  $Question")
    questionsSent(client).foreach(sent => println(s"    the model was sent: $sent"))
    println(s"    -> $outcome")
  }
}
