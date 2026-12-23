---
layout: page
title: Evaluate an agent's tool use
description: "Run an agent over a golden set with llm4s-eval and check its answers, the tools it called in order, its steps and how its turn ended."
search_title: "Evaluate a Scala agent's tool calls with llm4s-eval"
parent: Cookbook
grand_parent: Examples
nav_order: 14
type: recipe
---

# Evaluate an agent's tool use
{: .no_toc }

Run an agent over a golden set and check its answers, the tools it called, and its steps.
{: .fs-6 .fw-300 }

## The problem

An agent can give the right answer for the wrong reason: it guessed instead of looking the rate up, or it called the
calculator before it had the rate. Checking the answer alone misses that. `llm4s-eval` runs the agent once per case
on a thread of its own and keeps, beside the answer, how its turn ended, the tools it called in order, its steps and
its tokens, so you can check the path as well as the result, and see what moved when you change a prompt or a model.

## The program

The whole program, [`AgentEvalRecipe.scala`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/cookbook/AgentEvalRecipe.scala). It evaluates the agent of the
[tool-calling recipe](tool-calling). `script` is the stand-in for a model that answers without a network or a key;
`demo` runs the evaluation and returns the report to print.

```scala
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
```

`AgentTarget` runs the agent on each case's input. Each `Trajectory` check is pass/fail: `calledTools` with
`ToolOrder.InOrder` passes when the rate tool comes before the calculator (other calls may come between them),
`maxSteps` bounds the model turns, `status` wants a completed turn, and `onAnswer` scores the answer with any string
scorer, here that it contains the reference. The report has one line per check, with its pass rate.

## Run it

```bash
sbt "samples/runMain org.llm4s.samples.cookbook.AgentEvalRecipe"          # scripted client, no API key
sbt "samples/runMain org.llm4s.samples.cookbook.AgentEvalRecipe --live"   # the provider your configuration names
```

The first command needs nothing but sbt. The second uses the section `llm4s.defaultProvider` names; see
[running the samples](../../getting-started/configuration#running-the-samples). CI runs every recipe against its scripted client, and checks
that the program on this page is the source file, so what you read here compiles and works.

## Use a real provider

Run with `--live`. Then keep the run: `EvalRun.write(run, path)` stores a diffable record, and `Regression.check`
against a committed baseline, or `EvalSuite` in ScalaTest, fails CI when a check gets worse; see
[evaluation](../../guide/evaluation). Wrap the agent's client with `Eval.meter` and pass the meter in `EvalOptions` to
bound a run with `maxCalls` or `maxCost`. To grade the answer with a judge model, pass `JudgeScorer.graded(...)` to
`Trajectory.onAnswer`.

## Pitfalls

- Always pair the trajectory checks with `status(OutcomeStatus.Completed)`, as this program does. A check other than
  `status` never passes a run that did not complete: one that ran out of steps or tokens, was cut off, or waits for an
  approval fails. One a guardrail blocked is an error, since a block removes the tool calls it would check, and an
  error is left out of the metric's mean and pass rate: only `status` shows the block as a fail.
- `calledTools` reads the agent's own calls; a subagent's calls are listed too, at depth 1 or more, and `neverCalled`
  checks them. A call whose tool failed still counts as called, unless you pass `succeeded = true`. A case is an error,
  never a pass, when a subagent that delegated to a subagent of its own then fails (its settling run is read back,
  and a read-back run with a child is an error), and when the stream loses events of a run it followed.
- `ToolOrder.Exact` fails any extra call, a retry included; `InOrder` and `AnyOrder` allow them. Calls the model makes
  in one step come in the provider's order, so expect an order only between steps.
- Tool calls are compared by name, not by arguments. Check arguments with a scorer of your own on `AgentOutcome`.
- A fresh thread per case does not isolate memory: long-term or semantic memory recalls across threads. Evaluate an
  agent with no memory, or a store per case.
- The agent's prompt and model are invisible to llm4s, so its outputs are not cached unless you set
  `EvalOptions.cacheOpaqueTargets`; then bump the target's version whenever the agent changes.

[Back to the cookbook](../cookbook)
