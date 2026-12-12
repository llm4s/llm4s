package org.llm4s.samples.cookbook

import org.llm4s.agent.Agent
import org.llm4s.eval.agent.{ AgentTarget, OutcomeStatus, ToolOrder, Trajectory }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.eval.{ ConsoleReport, Eval, EvalRun, Scorers }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, MessageRole, ToolCall, ToolCallId }
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.types.Result

import java.time.Instant

/** Recipe: run the tool-calling agent over a golden set, and check its answers and the tools it called. */
object AgentEvalRecipe extends RecipeApp {

  val info: RecipeInfo = RecipeInfo(
    id = "agent-eval",
    title = "Evaluate an agent's tool use",
    summary = "Run an agent over a golden set and check its answers, the tools it called, and its steps.",
    mainClass = "org.llm4s.samples.cookbook.AgentEvalRecipe"
  )

  /** Each case: a question, and the answer it must contain. */
  val golden: Dataset[String, String] = Dataset[String, String](
    id = DatasetId("currency"),
    name = "currency",
    description = "Currency questions the agent answers with its tools",
    examples = List(
      Example(ExampleId("usd-eur"), "How much is 120 US dollars in euros?", Some("110.4")),
      Example(ExampleId("eur-usd"), "How much is 50 euros in US dollars?", Some("54.5"))
    ),
    createdAt = Instant.EPOCH
  )

  /** The checks: the rate first and then the calculator, at most four model turns, a completed turn, the answer. */
  val scorers = Seq(
    Trajectory.calledTools[String, String](Seq("exchange_rate", "calculator"), ToolOrder.InOrder),
    Trajectory.maxSteps[String, String](4),
    Trajectory.status[String, String](OutcomeStatus.Completed),
    Trajectory.onAnswer(Scorers.containsReference[String])
  )

  /** The agent of the tool-calling recipe, run once per case on a thread of its own. */
  def evaluate(client: LLMClient): Result[EvalRun] =
    for {
      rateTool   <- ToolCallingRecipe.exchangeRate
      calculator <- org.llm4s.toolapi.builtin.core.CalculatorTool.toolSafe
      registry   <- ToolRegistry.of(Seq(rateTool, calculator))
      agent      <- Agent.builder("currency-agent", client).withTools(registry).build()
      run        <- Eval.run(golden, AgentTarget("currency-agent", "1", agent), scorers)
    } yield run

  /** Asks for the rate of the pair in the question, then the calculator, then answers with its result. */
  def script: ScriptedClient = new ScriptedClient((conversation, _) => {
    val question           = conversation.messages.find(_.role == MessageRole.User).map(_.content).getOrElse("")
    val (from, to, amount) = if (question.contains("US dollars in euros")) ("USD", "EUR", 120) else ("EUR", "USD", 50)
    val outputs            = conversation.messages.filter(_.role == MessageRole.Tool).map(m => ujson.read(m.content))
    def call(name: String, args: ujson.Obj) =
      AssistantMessage(None, Seq(ToolCall(ToolCallId(s"call-$name"), name, args)))
    Right(outputs.size match {
      case 0 => call("exchange_rate", ujson.Obj("from" -> from, "to" -> to))
      case 1 => call("calculator", ujson.Obj("operation" -> "multiply", "a" -> amount, "b" -> outputs(0)("rate").num))
      case _ => AssistantMessage(s"That is ${outputs(1)("formatted").str} at today's rate.")
    })
  })

  def demo(client: LLMClient): Result[String] = evaluate(client).map(ConsoleReport.render)
}
