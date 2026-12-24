---
layout: page
title: Runs, Results and Threads
description: "What an LLM4S agent run returns: AgentResult and its status, typed answers with withOutput, threads, suspended turns from Java and Kotlin, and the turn lifecycle."
nav_order: 13
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# Runs, Results and Threads
{: .no_toc }

What a run returns, how to ask for a typed answer, and how a turn moves through its thread.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Handling the Result

`run` returns `Result[AgentResult]`. `Left` is a failure: a provider, tool or middleware error is a
`GraphError`, and a thread that is busy or still has pending work is refused. A run that ended in a
defined way is `Right`, with a status:

```scala
import org.llm4s.agent.AgentStatus

agent.run("Deploy the release").map { r =>
  r.status match {
    case AgentStatus.Completed(answer)         => println(answer)
    case AgentStatus.Truncated(partial)        => println(s"Cut off at the output limit: $partial")
    case AgentStatus.Blocked(guardrail, why)   => println(s"Blocked by $guardrail: $why")
    case AgentStatus.StepLimitReached          => println("Hit the step limit")
    case AgentStatus.TokenLimitReached         => println("Hit the run's token budget")
    case AgentStatus.Suspended(suspension) => println("Waiting for a person")
  }
}
```

An answer the model's output limit cut off - its reply ended `FinishReason.Length`, at `maxTokens` or the model's own
cap - is `Truncated(partialAnswer)`, never `Completed`: `r.answer` is `None`, and the partial text stays in the
thread, so `agent.continueConversation(r, "Please go on")` lets the model finish it. Raise `maxTokens`
(`withCompletionOptions`) if it happens often. When the model was cut off before it wrote any text - a model that
thinks can spend its whole output allowance on thinking - `partialAnswer` is empty and nothing is stored for the
reply: raise `maxTokens` or lower the reasoning effort. Each cut-off answer is logged at WARN with the output and
thinking token counts the provider reported.

{% include api.html t="org.llm4s.agent.AgentResult" %} also carries `threadId`, `runId`, `activeAgent`, `messages` (the thread's full
history, never a system prompt), `usage` and `runUsage`. `r.answer` is the `Completed` answer, and `None` for every other status.

`usage` is the thread's total: every run the thread has had, this one included. `runUsage` is what this run added to
it - its model calls, tokens and cost, per model - so an application that meters or budgets per request reads it
directly and keeps no previous total to subtract. It is the run's own on a thread seeded with `history`, after
`continueConversation`, for a streamed run, and for `resume` and `recover`, where it is that run's alone, not the
earlier runs of the same turn:

```scala
agent.run(threadId, query).foreach { r =>
  println(s"turn: ${r.runUsage.requestCount} calls, ${r.runUsage.inputTokens} in, ${r.runUsage.outputTokens} out")
  println(s"thread so far: ${r.usage.totalCost} USD")
}
```

## A Typed Answer

`withOutput(schema)` gives the agent a response format: a `SchemaDefinition[O]`, with a uPickle
`ReadWriter[O]` in scope. Write the schema by hand, or derive it with `llm4s-schema-derivation`:
`withOutput(SchemaOf[Invoice].definition)`. The system prompt states the schema on every model call,
and a call that offers no tools also carries it as its `responseFormat`. A call that offers tools carries
no format, because several providers cannot combine one with tool calls. `decodeOutput[O]` reads the answer:

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.ObjectSchema
import upickle.default.ReadWriter

case class Invoice(customer: String, total: Double) derives ReadWriter
val invoiceSchema: ObjectSchema[Invoice] = ??? // or SchemaOf[Invoice].definition

for {
  agent   <- Agent.builder("extractor", client).withOutput(invoiceSchema).build()
  result  <- agent.run("Bill Acme 12.50")
  invoice <- result.decodeOutput[Invoice]
} yield invoice
```

A final answer must be JSON that matches the schema and reads as `O`; it is stored as that JSON alone.
An invalid answer is sent back to the model once, with its problems, in the same step; neither is stored.
A second invalid answer ends the turn with `Left(GraphError.OutputInvalid(errors))`: the turn is removed
from the thread, as an output guardrail's block removes it, both calls stay in `usage`, `recover` has
nothing to continue, and the next turn runs from before it. The format is the agent's own: a handoff
target answers in its own format, or freely.

An answer cut off at the output limit (`FinishReason.Length`) is incomplete, not invalid: it is not checked against
the schema, no retry is spent on it - the same limit would cut the second answer too - and the turn ends
`AgentStatus.Truncated(partialAnswer)` as any agent's does, never `OutputInvalid`. `decodeOutput` on such a result is
a `Left` saying the output limit cut the answer off. The same holds for `withOutputCheck` and `withOutputJsonCheck`.

A string's format belongs in the schema: `Schema.string("the location's id").withPattern("^[a-z0-9_-]+$")` is
shown to the model as JSON Schema `pattern` and checked like any other keyword, so an answer with `"Crypt Door"`
is sent back with `$.id: "Crypt Door" does not match the pattern ^[a-z0-9_-]+$`. See
[String patterns](../custom-tools#string-patterns) for how a pattern is matched.

A rule the schema cannot express - an id that must name another element of the same document, a total that must
match its lines - is an application check, `withOutputCheck`. It runs on the decoded answer once the schema accepts
it and returns the answer's problems, worded for the model; an empty result accepts the answer:

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.ObjectSchema
import upickle.default.ReadWriter

case class Order(customer: String, total: Double) derives ReadWriter
val orderSchema: ObjectSchema[Order] = ??? // or SchemaOf[Order].definition
val knownCustomers: Set[String]      = Set("Acme", "Beta")

Agent.builder("extractor", client)
  .withOutput(orderSchema)
  .withOutputCheck[Order] { order =>
    if (knownCustomers.contains(order.customer)) Nil
    else Seq(s"customer '${order.customer}' is not a known customer: use one of ${knownCustomers.mkString(", ")}")
  }
  .build()
```

The problems go back to the model exactly as schema errors do, in the same single retry: a schema error and a
check's problem share it, and a second answer with problems ends the turn with `Left(GraphError.OutputInvalid(errors))`
carrying them. Several checks all run, and the model is told every problem at once. `withOutputJsonCheck` takes the
answer as `ujson.Value` instead. An answer that does not read as the check's type is a problem too. `build()` refuses
a check on an agent with no `withOutput`. A check has only the answer: one that depends on application state closes
over it, and there is no variant that takes the run's context. Keep it fast and free of side effects, since `recover`
may run it again; it must not throw.

### A union as the answer

The schema's root is an object, or a union of objects: an `anyOf` whose alternatives are all object schemas. That is
what `SchemaOf` derives for a sealed trait or an enum whose cases all have fields, so an agent can answer with one
of several shapes, each with its own required fields:

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.SchemaDefinition
import upickle.default.ReadWriter

sealed trait Turn derives ReadWriter
case class Scene(location: String, exits: List[String]) extends Turn
case class Reply(text: String)                         extends Turn
val turnSchema: SchemaDefinition[Turn] = ??? // SchemaOf[Turn].definition, or Schema.anyOf of two ObjectSchemas

for {
  agent  <- Agent.builder("dungeon-master", client).withOutput(turnSchema).build()
  result <- agent.run("look around")
  turn   <- result.decodeOutput[Turn]
} yield turn match {
  case Scene(location, exits) => s"$location, exits ${exits.mkString(", ")}"
  case Reply(text)            => text
}
```

A strict response format needs an object at its root, so the agent asks the model for the union inside an envelope
object, `{"answer": <one alternative>}`, with every alternative as strict as you wrote it. The system prompt and
the `responseFormat` both carry that envelope schema, for every provider. The envelope is removed when the answer is
checked, so you never handle it:

- `result.answer`, the stored message, a later turn's history, `withOutputCheck`, `withOutputJsonCheck`, the output
  guardrails and `decodeOutput` all have the alternative's JSON alone.
- An answer that is one of the alternatives without the envelope is accepted as it is. A model that is not held to
  the format, on a call that offers tools or with a provider that only states the schema, may leave it out.
- An answer that matches no alternative goes back to the model once, like any invalid answer, with the problems of
  the closest alternative at the paths of the text the model wrote (`$.answer.exits: ...`).
- What is never stored shows the model's own text, envelope included: the live `TextDelta`s of `withStreaming()`,
  and the partial answer of a turn cut off at the output limit (`AgentStatus.Truncated`). Show a streamed union from
  the result, not from its deltas.

The envelope's property is `answer`; if an alternative has a property of that name, it is `final_answer` instead, so
an envelope is never mistaken for an alternative.

`build()` refuses any other root with a `Left` that says what to do: a string, a number, an array, or an `anyOf` with
an alternative that is not an object, such as a sealed trait with a `case object`. Make that value a property of an
object schema - a case class with the one field, `case class Decision(action: Action)` - and read the property from
the decoded answer.

**Reading an answer yourself.** Code that judges an answer before the agent accepts it, a `wrapModelCall`
middleware say, should find its JSON exactly as the agent will. `JsonReply` (`llm4s-core`) is the routine the agent,
`completeStructured` and `decodeOutput` use: it strips a code fence, skips prose, and takes the first balanced block
that parses. One difference: an agent built with `withOutput` always answers with an object, so it also passes over an
array in the prose before it, such as the citation `[1]`, which `JsonReply` returns.

```scala
import org.llm4s.llmconnect.JsonReply

val reply = "Here you are: {\"location\": \"cellar\"} - enjoy the game"

JsonReply.extract(reply) // the JSON text: {"location": "cellar"}
JsonReply.parse(reply)   // Right(the ujson value); a reply with no JSON is a Left(ValidationError) whose one
                         // violation is the problem as the agent reports it: "$: the answer is not JSON: ..."
```

## Threads and Results

A conversation lives in a thread on a `GraphRuntime` (in memory unless you call `withRuntime`). The
thread holds the messages, the active agent and the usage; it holds no tools, guardrails or agents,
which belong to the {% include api.html t="org.llm4s.agent.Agent" %}. `AgentResult` is a value to read, not something to pass back in.

- `agent.start(threadId, query)` returns an {% include api.html t="org.llm4s.agent.AgentRun" %} at once, with `await()` and `cancel()`;
  `run` is `start` followed by `await`.
- A run that failed or was cancelled leaves its thread recoverable: `agent.recover(threadId)`
  re-runs only the work that did not finish. `agent.abandon(threadId)` closes the run instead, running
  nothing again (see "A call cut short" in [Tool Side Effects](agent-tools#tool-side-effects)).
- A run that suspended for a person (`AgentStatus.Suspended`) - an approval, a tool's or a middleware's
  question, or a static breakpoint - continues with `agent.resume(threadId, answers)`, building each
  answer with `result.approve(id)`, `result.reject(id, reason)`, `result.edit(id, arguments)`,
  `result.reply(id, value)` or `result.proceed(id)`; see [Human Review](human-review).
- A thread stays in the runtime until `agent.forget(threadId)` removes it - one-shot
  `agent.run(query)` threads too, which on the default in-memory runtime means they stay in memory.
  Forget a conversation you will not continue: `agent.run(query).flatMap(r => agent.forget(r.threadId).map(_ => r))`.
  `forget` refuses a thread that a run still holds - in this runtime, or by a live claim in any runtime sharing
  the store (`ThreadBusy`) - or that belongs to another tenant (`TenantMismatch`); an unknown thread is `Right(())`.

## Suspended turns from Java and Kotlin

The Java facade (`llm4s-java-api`) returns every turn as a `JAgentResult`, read without Scala types:
`answer()` is an `Optional<String>`, `messages()` a `java.util.List<JMessage>`, `usage()` (the thread's total)
and `runUsage()` (this run's own) each a `JUsageSummary`, and `status()` a `JAgentStatus` whose `kind()` is the Java enum `AgentStatusKind` -
`COMPLETED`, `TRUNCATED`, `BLOCKED`, `STEP_LIMIT_REACHED`, `TOKEN_LIMIT_REACHED` or `SUSPENDED` - with `answer()`,
`partialAnswer()`, `guardrail()` and
`reason()` as `Optional<String>`s (see the [Java guide](../java#an-agent-turn)). A `SUSPENDED`
status's `pending()` is a `java.util.List<PendingInterrupt>`: the turn's approvals, then its tool
questions, middleware questions and breakpoints, then its subagents' interrupts (each under its composite id, with
the kind it has in the child); it is empty for any other status, and
`JAgent.pending(result)` is a shortcut for it. Each `PendingInterrupt` has `id()` and `kind()` (the Java
enum `InterruptKind`: `APPROVAL`, `QUESTION`, `MIDDLEWARE_QUESTION` or `BREAKPOINT`). The rest are
`Optional`s, present only for the kinds they belong to: `toolName()` and `argumentsJson()` when a tool
call waits (always for an approval or a tool question), `reason()` for an approval, `questionJson()` -
the question as JSON - for a tool's or a middleware's question, `middleware()` for a middleware
question, and `node()` and `phase()` (the Java enum `BreakpointPhase`) for a breakpoint. Answer each
pending item with `Answer.approve(id)`, `reject(id, reason)`, `edit(id, argumentsJson)`,
`reply(id, json)` or `proceed(id)`, then call `agent.resume(threadId, answers)`, which blocks like `run`
and returns an `LlmResult<JAgentResult>`.
You can answer only some of them: the result is `SUSPENDED` again, with the rest still pending.

```java
LlmResult<JAgentResult> turn = agent.run("Deploy the release");
while (turn.get().status().kind() == AgentStatusKind.SUSPENDED) {
    List<Answer> answers = new ArrayList<>();
    for (PendingInterrupt p : turn.get().status().pending()) {
        switch (p.kind()) {
            case APPROVAL -> answers.add(Answer.approve(p.id()));        // or reject / edit
            case QUESTION, MIDDLEWARE_QUESTION -> answers.add(Answer.reply(p.id(), "{\"ok\":true}"));
            case BREAKPOINT -> answers.add(Answer.proceed(p.id()));
        }
    }
    turn = agent.resume(turn.get().threadId(), answers);
}
System.out.println(turn.get().answer().orElse("(" + turn.get().status().kind() + ")"));
```

`agent.recover(threadId)` continues a turn that failed or was cancelled, and also returns an
`LlmResult<JAgentResult>`. A failed result means one of these: a malformed answer, an empty answers
list (`InvalidResume`), an answer to an id the thread is not waiting for, a thread that is not suspended (`resume`), or a thread with nothing to
recover. `resume` and `recover` handle an interrupt the way `run` and `continueConversation` do: interrupting the
thread blocked in the call cancels the turn, and the call returns a `CancelledError` with the interrupt flag still
set once the turn has ended, leaving the thread for `recover` (see
[Java Threading and Cancellation](../java-threading-and-cancellation#interrupting-the-caller-cancels-an-agent-turn)).
To cancel a turn without interrupting a thread, use `streamResume` or `streamRecover` and cancel the stream (see
[Streaming Events](streaming#java-and-kotlin)).

The Kotlin API reuses these types: every `AgentKt` turn returns a `JAgentResult`, and `when` over
`status().kind()` covers it. `AgentKt.pending(result)` is the same `List<PendingInterrupt>`.
`agent.resume(threadId, answers)` and `agent.recover(threadId)` are `suspend` functions that return
the `JAgentResult` or throw `LLMException`. Every `AgentKt` suspend function that runs a turn - `run`,
`continueConversation`, `resume` and `recover` - runs it as the matching flow does (`stream`,
`streamResume`, `streamRecover`), so cancelling the caller - a cancelled scope, `withTimeout` -
cancels the turn. The call throws `CancellationException` once the turn has ended, and the
conversation thread is no longer busy: it is left for `recover`, which finishes the cancelled turn.
If the turn had already completed when the cancellation arrived, the call still throws
`CancellationException`, but the turn's result is committed to the thread: `recover` then has nothing to
recover and throws `LLMException` ("no incomplete execution"), and the next turn continues from that result.
The one-shot `run(query)` is the exception, as in Java and Scala: nothing it throws carries its random thread
id, so once a failed or cancelled turn has ended it forgets the thread. A conversation you named for `stream` is
yours to forget: `agent.forget(threadId)` needs no result, succeeds for an unknown thread and throws
`LLMException` for one whose turn is still running. A cancelled call waits up to 5 seconds
for the turn to end; a provider that ignores the interrupt for longer is left to finish on its own, and the
thread stays busy (`ThreadBusy`) until it does.

```kotlin
var turn = agent.run("Deploy the release")
while (turn.status().kind() == AgentStatusKind.SUSPENDED) {
    val answers = turn.status().pending().map { p ->
        when (p.kind()) {
            InterruptKind.APPROVAL -> Answer.approve(p.id())
            InterruptKind.QUESTION, InterruptKind.MIDDLEWARE_QUESTION -> Answer.reply(p.id(), """{"ok":true}""")
            InterruptKind.BREAKPOINT -> Answer.proceed(p.id())
        }
    }
    turn = agent.resume(turn.threadId(), answers)
}
```

## Agent Lifecycle

```
Query
  |
  v
input node (input guardrails) ---> Blocked (nothing stored)
  |
  v
model <---------- tool results
  |
  +-- tool calls --> call-tool (parallel, bounded) --> collect --> model
  +-- handoff -----> the target agent's model
  |
  v
finish node (output guardrails) ---> Completed | Blocked (turn removed)
```
