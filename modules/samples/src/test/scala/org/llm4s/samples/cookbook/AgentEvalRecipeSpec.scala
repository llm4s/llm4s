package org.llm4s.samples.cookbook

import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.{ AssistantMessage, MessageRole, ToolCall, ToolCallId }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Runs the agent evaluation recipe against its scripted client, with no network and no key. */
class AgentEvalRecipeSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def passRates(run: org.llm4s.eval.EvalRun): Map[String, Option[Double]] =
    run.metrics.map(m => m.name -> m.passRate).toMap

  "AgentEvalRecipe.evaluate" should "pass every check on every case when the agent calls both tools and answers" in {
    val run = AgentEvalRecipe.evaluate(AgentEvalRecipe.script).value
    run.cases.map(_.exampleId) shouldBe Vector(ExampleId("eur-usd"), ExampleId("usd-eur"))
    run.cases.foreach(_.error shouldBe None)
    passRates(run) shouldBe Map(
      "called_tools.in_order.exchange_rate.calculator" -> Some(1.0),
      "contains_reference"                             -> Some(1.0),
      "max_steps.4"                                    -> Some(1.0),
      "status.completed"                               -> Some(1.0)
    )
  }

  it should "fail the tool check, and the answer, of an agent that answers from memory without its tools" in {
    val guesser = new ScriptedClient((_, _) => Right(AssistantMessage("About 100.")))
    val run     = AgentEvalRecipe.evaluate(guesser).value
    passRates(run)("called_tools.in_order.exchange_rate.calculator") shouldBe Some(0.0)
    passRates(run)("contains_reference") shouldBe Some(0.0)
    passRates(run)("status.completed") shouldBe Some(1.0) // it did complete: only the other checks catch it
  }

  it should "fail the order check of an agent that calls the calculator before it has the rate" in {
    val backwards = new ScriptedClient((conversation, _) => {
      val done = conversation.messages.count(_.role == MessageRole.Tool)
      def call(name: String, args: ujson.Obj) =
        AssistantMessage(None, Seq(ToolCall(ToolCallId(s"c-$name"), name, args)))
      Right(done match {
        case 0 => call("calculator", ujson.Obj("operation" -> "multiply", "a" -> 120, "b" -> 0.9))
        case 1 => call("exchange_rate", ujson.Obj("from" -> "USD", "to" -> "EUR"))
        case _ => AssistantMessage("That is 108 at today's rate.")
      })
    })
    passRates(AgentEvalRecipe.evaluate(backwards).value)("called_tools.in_order.exchange_rate.calculator") shouldBe
      Some(0.0)
  }

  "AgentEvalRecipe.demo" should "print the report, one line per metric" in {
    val report = AgentEvalRecipe.demo(AgentEvalRecipe.script).value
    report should include("called_tools.in_order.exchange_rate.calculator")
    report should include("status.completed")
  }
}
