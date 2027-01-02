---
layout: page
title: Agent Tools
description: "Give an LLM4S agent typed tools: AgentTool and AgentToolSpec, parallel tool calls, side effects and idempotency keys, permissions, timeouts and locks."
search_title: "Typed tools for LLM agents in Scala"
nav_order: 14
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# Agent Tools
{: .no_toc }

Typed tools for an agent, how their calls run, and what a call may touch.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Typed Tools

An agent's tools are `AgentTool`s (`org.llm4s.agent.graph.tool`). A core `ToolFunction` - one built with
`ToolBuilder`, a [built-in tool](../builtin-tools), an MCP tool - becomes one through `AgentTool.fromToolFunction`,
which is what `withTools(registry)` does for every tool of a `ToolRegistry`. Writing an `AgentTool` yourself gives
the tool what a `ToolFunction` has no place for: arguments decoded to your own type, the run's `ToolContext`, and
an outcome that can update thread state, ask for approval or ask the caller a question.

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.toolapi.{ Schema, SchemaDefinition }
import org.llm4s.types.Result
import upickle.default.ReadWriter

final case class Search(query: String) derives ReadWriter

val searchSchema: SchemaDefinition[Search] =
  Schema.`object`[Search]("Search").withRequiredField("query", Schema.string("The query"))

val search: AgentTool[Search] =
  AgentTool(AgentToolSpec[Search]("search", "Searches the catalogue", searchSchema)) { (args, _) =>
    if args.query.isBlank then ToolOutcome.Error("the query is empty")
    else ToolOutcome.success(ToolContent.Json(ujson.Arr(ujson.Str(s"a result for ${args.query}"))))
  }

def searchAgent(client: LLMClient): Result[Agent] =
  for
    tools <- ToolSet.of(search)
    agent <- Agent.builder("assistant", client).withToolSet(tools).build()
  yield agent
```

The pieces:

- **`AgentToolSpec[A]`** is what the model and the loop are told: a `name` (it must match `[a-zA-Z0-9_-]{1,64}`), a
  `description`, the argument `schema`, and a `ReadWriter[A]` that decodes the arguments. A call's arguments are
  validated against the schema and decoded before the tool runs, so `execute` receives an `A`, never raw JSON.
  `withValidation` adds a check on the decoded value, whose `Left` is an error the model sees; `withHints`,
  `withTimeout`, `withResources` and `withLocks` are under
  [Tool Permissions, Timeouts and Locks](#tool-permissions-timeouts-and-locks).
- **`AgentTool(spec)(run)`** makes a tool from a spec and a function `(A, ToolContext) => ToolOutcome`. Its second
  parameter list is preceded by an optional `writes`, the state keys the tool's updates may touch.
- **`ToolContext`** is the call the tool is running in: `run` (the `RunContext`), `toolCallId`, `idempotencyKey`
  (the same in every run of one call; see [Tool Side Effects](#tool-side-effects)), `state` (the thread's state)
  and `approved`.
- **`ToolSet.of(tools*)`** is the only way to build a `ToolSet`, and returns a `Result`: it refuses, in one
  `ValidationError` listing every problem, an invalid or duplicate tool name, an argument schema whose root is not
  an object, and a schema keyword the argument validator does not check, which includes a `pattern` it cannot
  compile ([String patterns](../custom-tools#string-patterns)). `withToolSet(tools)` takes the set.

A tool answers with a `ToolOutcome`:

| Outcome | What happens |
|---|---|
| `ToolOutcome.success(content, update)` | The call succeeded. `content` is a `ToolContent` for the model: `ToolContent.Json(value)`, or `ToolContent.Parts(parts)` for [images and documents](../multimodal). `update`, optional, is a `StateUpdate` to keys the tool declares in `writes` |
| `ToolOutcome.Error(message)` | A tool-level failure: the model sees `message`, and the run continues |
| `ToolOutcome.NeedsApproval(reason)` | The run suspends until the call is approved, rejected or edited ([Human Review](human-review)) |
| `ToolOutcome.Ask(question)` | A question for the caller. Only a tool extending `AgentTool.Asking` asks one |
| `ToolOutcome.Fatal(error)` | An infrastructure failure: the run fails with `GraphError.ToolFailed` |

A tool that asks extends `AgentTool.Asking[A, Q, Ans]`, with a `ReadWriter` for the question type `Q` and the
answer type `Ans`. It calls `ask(question)` from `execute`, the run ends `Suspended` with the question under
`questions`, and when the caller replies the loop calls the tool's `resume(args, question, answer, context)`
([Human Review](human-review#five-ways-a-turn-waits)):

```scala
import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolContext, ToolOutcome, ToolSet }
import org.llm4s.toolapi.{ Schema, SchemaDefinition }
import org.llm4s.types.Result
import upickle.default.ReadWriter

final case class Transfer(account: String, amount: Int) derives ReadWriter
final case class Confirm(prompt: String) derives ReadWriter      // the question, Q
final case class Decision(confirmed: Boolean) derives ReadWriter // the answer, Ans

val transferSchema: SchemaDefinition[Transfer] =
  Schema
    .`object`[Transfer]("Transfer")
    .withRequiredField("account", Schema.string("The destination account"))
    .withRequiredField("amount", Schema.integer("The amount, in whole units"))

final class TransferTool
    extends AgentTool.Asking[Transfer, Confirm, Decision](
      AgentToolSpec[Transfer]("transfer", "Transfers money to an account", transferSchema)
    ):
  def execute(args: Transfer, context: ToolContext): ToolOutcome =
    if args.amount <= 100 then ToolOutcome.success(ToolContent.Json(ujson.Str("sent")))
    else ask(Confirm(s"Send ${args.amount} to ${args.account}?"))

  def resume(args: Transfer, question: Confirm, answer: Decision, context: ToolContext): ToolOutcome =
    if answer.confirmed then ToolOutcome.success(ToolContent.Json(ujson.Str("sent")))
    else ToolOutcome.Error("the user declined the transfer")

def confirmAll(agent: Agent, result: AgentResult): Result[AgentResult] =
  result.status match
    case AgentStatus.Suspended(suspension) =>
      val answers = suspension.questions.map((id, _) => result.reply(id, Decision(confirmed = true)))
      agent.resume(result.threadId, answers.toMap)
    case _ => Right(result)

def transferAgent(client: org.llm4s.llmconnect.LLMClient): Result[Agent] =
  ToolSet.of(new TransferTool).flatMap(tools => Agent.builder("payments", client).withToolSet(tools).build())
```

Each entry of `suspension.questions` is a `ToolQuestionRequest` carrying the tool call and the question as JSON,
for showing it to a person. The question and answer types are part of the tool's contract with whoever answers it:
an answer that does not decode as `Ans` is not refused by `resume` but becomes that call's error result, which the
model sees. `resume` may itself `ask` again, or return any other outcome.

### Give the answer a schema

Pass the schema of `Ans` after the spec, and whoever shows the question knows what a valid answer looks like:

```scala
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.toolapi.{ Schema, SchemaDefinition }
import upickle.default.ReadWriter

final case class Deploy(app: String) derives ReadWriter
final case class Pick(choice: String, reason: Option[String] = None) derives ReadWriter

val deploySchema: SchemaDefinition[Deploy] =
  Schema.`object`[Deploy]("Deploy").withRequiredField("app", Schema.string("The app to deploy"))

val pickSchema: SchemaDefinition[Pick] =
  Schema
    .`object`[Pick]("Where to deploy")
    .withRequiredField("choice", Schema.string("The environment").withEnum(Seq("staging", "prod")))
    .withOptionalField("reason", Schema.string("Why"))

final class DeployTool
    extends AgentTool.Asking[Deploy, String, Pick](
      AgentToolSpec[Deploy]("deploy", "Deploys an app", deploySchema),
      pickSchema
    ):
  def execute(args: Deploy, context: ToolContext): ToolOutcome = ask(s"Where should ${args.app} go?")

  def resume(args: Deploy, question: String, answer: Pick, context: ToolContext): ToolOutcome =
    ToolOutcome.success(ToolContent.Json(ujson.Str(s"${args.app} is on ${answer.choice}")))
```

`ToolQuestionRequest.answerSchema` is that schema as JSON, stored with the question, so a client that reloads, or one
answering a subagent's question, sees it too. The [AG-UI adapter](ag-ui#approvals-and-questions) sends it as the
interrupt's `responseSchema`, and the [A2A adapter](a2a#answering-approvals-and-questions) lists it with the question
as `answerSchema`. It describes the answer and does not check it: the answer is still decoded as `Ans`, so
keep the two in step, or derive the schema from `Ans` with `llm4s-schema-derivation` (`SchemaOf[Pick].definition`).

### Let the caller run a tool

Some tools can only run where the caller is: picking a colour in a browser, reading a file on a user's machine. A
*client tool* is one the caller of a run declares with that run. The model calls it like any other, the run suspends,
and the caller's result resumes it. Build the agent `withClientToolSupport()`, then give each request's tools to the
runs it makes:

```scala
import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.agent.graph.ThreadId
import org.llm4s.agent.graph.tool.{ ClientToolResult, ClientToolSpec, ToolContent }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result

def painter(client: LLMClient): Result[Agent] =
  Agent.builder("painter", client).withClientToolSupport().build()

// `agent` is built once; `withClientTools` is per request and shares everything with it
def ask(agent: Agent, thread: ThreadId): Result[AgentResult] =
  for
    pick <- ClientToolSpec.of(
      "pick_color",
      "Opens the colour picker",
      ujson.Obj("type" -> "object", "properties" -> ujson.Obj("current" -> ujson.Obj("type" -> "string")))
    )
    result <- agent.withClientTools(Vector(pick)).run(thread, "Paint the wall")
  yield result

// `run` is the caller's own code: it takes the call's name and arguments, and answers with JSON
def answer(agent: Agent, suspended: AgentResult)(run: (String, ujson.Value) => ujson.Value): Result[AgentResult] =
  suspended.status match
    case AgentStatus.Suspended(suspension) =>
      val results = suspension.clientCalls.map { (id, request) =>
        val value = run(request.call.name, request.call.arguments)
        suspended.reply(id, ClientToolResult(ToolContent.Json(value)))
      }
      agent.resume(suspended.threadId, results.toMap)
    case _ => Right(suspended)
```

- **A call is checked first.** Its arguments must match the client's schema, and tool-call middleware wraps it: an
  approval holds it in `approvals` before it reaches `clientCalls`. Arguments a reviewer edits are checked against the
  schema only if the reviewer's request gives the tools again, so the caller should check what it is asked to run.
- **A failed call** is `ClientToolResult(content).withError(message)`: the model sees the error, then the content.
- **Names are never shadowed.** A run is refused, before anything is stored, when a client tool is named like another
  or like any tool, middleware tool or handoff of the agent's handoff family. A tool that a `wrapModelCall` middleware
  adds to single requests is not known then, so give it a name no client may use.
- **Nothing is kept.** The tools belong to the request. The result, or a reviewer's approval, can come through an agent
  without them, but to offer them again on the resumed turn, give them again. A `recover` without them records a call
  the model made before the crash as an unknown tool, and so does going on from a breakpoint before the tool node,
  where the call has not been looked up yet. Subagents are never offered them.
- **Support is part of the agent.** `withClientToolSupport()` adds a node to its graph. Threads at rest carry over when
  you add it, and none carries over when you take it out again, so do not use it as a switch.

{: .warning }
> A client's tool names, descriptions and schemas go into the model's request without passing the input guardrails.
> Check them, or allow only names you know, before you pass on what a client sends.

Typed tools live in `llm4s-agent` because they need the agent loop: its thread state, approvals and questions.
A tool that needs none of those, and that other code (an MCP server, a plain `complete` call) should be able to
call too, is a core `ToolFunction` ([Build Your Own Tool](../custom-tools)); the agent adapts it.

## Parallel Tool Calls

The tool calls of one model message run in parallel, bounded by `RunBudgets.maxConcurrency`,
which you set through the `RunConfig` you pass to `run`.

`ToolExecutionStrategy` remains in core for `ToolExecutor.executeAll`; the agent no longer takes one.

## Tool Side Effects

**Every tool call gets exactly one result.** The agent, not the tool, writes the result the model
sees, for every outcome: the tool's content on success, and an `{"error": ...}` result for a tool
error, a thrown exception (a `StackOverflowError` or a `LinkageError` too; another error of the JVM, such as an
`OutOfMemoryError`, crashes the run), invalid arguments, an unknown tool, a denial, a rejected approval and
every call of a refused handoff batch. The model is called again only once every call of the batch
has its result, so a call waiting for approval or an answer holds the model back, and a partial
`resume` sends nothing to it. Before each model call the agent checks the request, as every
`wrapModelCall` middleware left it, and refuses one in which a tool call does not have exactly one
result straight after its message; a model message whose call ids repeat, or are blank, is refused
before it is stored, and `history` you import must keep the same rule. The OpenAI and Anthropic
clients are checked against this contract in both wire formats (`assertOneToolResultPerCall` in
`llm4s-provider-testkit`).

**A call cut short gets no result until it runs again, or is abandoned.** When a turn is cancelled, times out, or
fails on a tool's `Fatal` or a store error mid-batch, the calls that finished keep their results
and the unfinished ones get none: the thread is left for `recover`, which runs only the unfinished
calls and never repeats a finished one. `start` refuses the thread until then (`IncompleteRun`).

A call that misbehaves every time it runs - it hangs until cancelled, or fails with `Fatal` - would
make `recover` a loop. `agent.abandon(threadId)` closes the turn instead of continuing it
([#1750](https://github.com/llm4s/llm4s/issues/1750)):

```scala
agent.start(threadId, "Reconcile the ledger").foreach { run =>
  run.cancel() // the reconcile tool hangs
  run.await()  // Left(Cancelled): wait for the run to end before abandoning its thread
}

for {
  _      <- agent.abandon(threadId, "abandoned: the ledger service did not answer; do not retry it")
  result <- agent.run(threadId, "Summarise what you have so far") // the model reads the reason as the call's result
} yield result
```

- Every call of the turn that has no result gets one: its own, if its tool had finished when the run
  stopped, else the reason - `Agent.AbandonedResult` unless you pass your own. The reason is text the
  model reads, so say what it should conclude. No tool runs and no model is called.
- The thread is then at rest, its run settled as a failure (`RunOutcome.Failed("Abandoned", ...)`,
  a `RunFailed` event): `run` starts the next turn and `recover` has nothing to continue.
- It works after a cancel, a failure or a crash, from any process sharing the store, under the
  thread's claim. A thread a run still holds is `ThreadBusy` - a crashed process's until its claim
  lapses - so nothing is abandoned under a live run.
- Anything else is refused and left unchanged: a thread at rest or unknown is `NothingToRecover`, a
  suspended one `PendingInterrupts` (answer it with `resume`), another tenant's `TenantMismatch`.
- An abandoned call may still have had its effect: a tool cut short is not known to have done
  nothing. Say so in the reason if the model should check before acting again.

**A queued run** is normally stopped through its queue: `RunSubmitter.cancel` settles the turn the
same way and closes the entry `cancelled` (see [Multiple machines](multiple-machines)). `abandon`
works on its thread too, on the same terms as any other:

- While a worker runs the entry, the thread is `ThreadBusy`: cancel it through the queue.
- Once the worker has died and its claim has lapsed, `abandon` settles the thread at once. The
  entry is closed by the next worker to take it - when the dead worker's lease expires -
  `EntryOutcome.Failed(FailureReason.Abandoned)`, which is what the ticket's `await` answers. No
  tool or model call runs again, the entry closes once, and it closes `Abandoned` even if the thread
  has taken other turns in between.
- Entries queued behind it on the thread run after it, and their model reads the reason as the
  abandoned calls' results.
- A queued `QueuedInput.Recover` that finds its thread abandoned has nothing to recover and closes
  `Failed(RunFailed)` saying so.

The settlement is committed as the run it closes - that run's last checkpoint and `RunFailed`
event carry its `RunId` - which is how the queue finds it.

`abandon` is on the wrappers wherever `recover` is: `BoundAgent.abandon(ref)`, `JAgent.abandon`,
Kotlin's `AgentKt.abandon`, `AgentIO.abandon`, `AgentZ.abandon` and `AgentPekko.abandon`.

**Tools run at least once, so pass the idempotency key on.** A call can run again: a retrying
`wrapToolCall` middleware, `recover` after a cancellation, failure or crash, and an approval each
run it once more, and a call cut short may already have done its work. With a store shared between
processes, a call can even run in two runs at the same time: a worker paused past its claim's lease
can still be running a tool when another runtime takes the thread over and runs the same call (see
[Fencing](checkpointer-claims#fencing-a-run-that-lost-its-claim-stops-and-records-nothing)). `ToolContext.idempotencyKey`
is the same in every run of one call, so a tool with an external side effect passes it to the
system it calls, which then does the work once:

```scala
import org.llm4s.agent.graph.tool.{AgentTool, ToolContent, ToolOutcome}

val charge = AgentTool(chargeSpec) { (args, context) =>
  payments.charge(args.amount, idempotencyKey = context.idempotencyKey.asString) match
    case Right(receipt) => ToolOutcome.success(ToolContent.Json(ujson.Str(receipt.id)))
    case Left(error)    => ToolOutcome.Error(error.message)
}
```

A plain `ToolFunction` - one built with `ToolBuilder`, a built-in tool, an MCP tool - reads the same call as
`params.call`, a `ToolCallInfo` with the call's `toolCallId` and `idempotencyKey`. It is `None` when the function runs
outside an agent, through `ToolRegistry.execute`, which has no call to describe:

```scala
import org.llm4s.toolapi.{ Schema, ToolBuilder }

val charge = ToolBuilder[String]("charge", "Charges a card", chargeSchema)
  .withHandler { params =>
    for
      amount  <- params.getDouble("amount")
      receipt <- payments.charge(amount, idempotencyKey = params.call.map(_.idempotencyKey.asString))
    yield receipt.id
  }
  .build()
```

Two tools pass it on by themselves. `HTTPTool` adds `Idempotency-Key: <key>` to a POST, PUT, PATCH or DELETE it
sends as an agent's call, unless the call's own headers set one. An MCP tool sends it to its server in the
`tools/call` request's `_meta`, as `llm4s.org/idempotencyKey` (with `llm4s.org/toolCallId`), never among the
arguments; an llm4s `MCPServer` hands it to its tool as `params.call`, and another server can read it there or
ignore it.

A tool defined from Java (`llm4s-java-api`) reads the same call from its `JToolArgs`: `idempotencyKey()` and
`toolCallId()` are `Optional<String>`s, empty outside an agent run. A `JTool.builder` lambda reads them from its
`args`, and a `@Tool` method from a parameter of type `JToolArgs`, which the model does not see (see the Java guide's
[Tools](../java#tools)):

```java
LlmResult<JTool> refund = JTool.builder("refund", "Refunds a charge once")
    .param("charge", String.class, "The charge to refund")
    .handler(args -> billing.refund(args.getString("charge"), args.idempotencyKey().orElse(null)))
    .build();
```

A tool declared with the Kotlin DSL (`llm4s-kotlin-api`) reads it as `args.idempotencyKey`, `null` outside an agent
run ([The Kotlin DSL](../java#the-kotlin-dsl)):

```kotlin
tool("refund", "Refunds a charge once") {
    param<String>("charge", "The charge to refund")
    handler { args -> billing.refund(args.get<String>("charge"), args.idempotencyKey) }
}
```

The key is 64 hexadecimal characters, derived from the thread, where on it the model call that
issued the tool call ran (its checkpoint, superstep and task), and the call's id, and recorded
with the call. A call of a later model request gets a new key even when the provider reuses its
call id (`call_0` in every turn) and the turns share one `RunConfig`, and so does a call from a
model request made again because the first response was never stored. The boundaries of the guarantee:

- The key de-duplicates only where the external system honours it. Without one, a side effect can
  happen more than once; the runtime never promises exactly-once execution.
- A tool sees the key only when it reads it: `ToolContext.idempotencyKey` in an `AgentTool`,
  `params.call` in a `ToolFunction`, `idempotencyKey()` in a Java tool's `JToolArgs`, `idempotencyKey` in a
  Kotlin tool's `ToolArgs`. One that ignores it runs at least once like any other.
- An approved or edited call keeps the key it was proposed with, and a call that asked a question
  keeps it when it resumes. Make a tool's first run, before approval or an answer, free of side
  effects.
- The agent stores each call's result as soon as the call finishes (the runtime's `Sync`
  durability), and a stored result is never run again. A process that dies between a tool's side
  effect and that store runs the call again on `recover`, with the same key. A graph run under
  `Async` or `OnExit` durability can lose more after its last durable commit: finished calls run
  again with their keys, and a lost model response is asked for again, so its calls get new keys.
- A stale worker and its successor send the same key for a call both run, so a key-honouring system
  does the work once. A system that can fence writers can also refuse the stale one outright:
  `context.run.position.fencingToken` is the run's claim token, which grows with every claim on the
  thread, so the system keeps the highest token it has seen and refuses a lower one.

**Guarded effects: replay without repeating.** For a target that does not take an idempotency key,
such as a file, a sandbox or a store, perform the effect through `ReplayGuard`. The guard records an
intent before the effect and its outcome after, in the thread's own store, under the run's claim. A
call that runs again then gets its original outcome back instead of repeating the work. The target
declares one `ReplaySupport`, and each has its own guard:

- `ReplayGuard.transactional` is for a target that records the key with the outcome in the same
  transaction as the effect, and implements `AppliedKeys`. The effect and `forget` are given the
  run's claim token, and the target refuses a token older than the newest it has seen for the
  key's `scope` (its thread). So a run that lost its claim can neither apply, nor read back, nor
  forget anything once its successor has touched the target.
- `ReplayGuard.verifiable` is for a target that can read a digest (`StateCheck`) of what the effect
  touches. If the effect began but its outcome was not recorded, the guard checks the target. It
  returns the presumed outcome if the effect landed, runs the effect again if it did not, and
  refuses if another thread changed the target in between. The effect must be a compare-and-set
  against `before`, so that a stalled run's write cannot land on its successor's.
- `ReplayGuard.unverifiable` is for everything else. If the effect began but its outcome was not
  recorded, the guard refuses to run it again ("it may already have run"), unless the tool is
  idempotent.

```scala
import org.llm4s.agent.graph.{GraphError, ReplayGuard, StateCheck}

val append = AgentTool(appendSpec) { (args, context) =>
  val key = context.effectKey("file.append", args.path)
  ReplayGuard.verifiable[Int](context.run, key)(Right(StateCheck.of(read(args.path)))) {
    val before = read(args.path)
    val after  = before + args.text
    Right(ReplayGuard.Plan(StateCheck.of(before), StateCheck.of(after), after.length) {
      // under a lock every writer takes: write only if the file is still what the plan read
      writeIfUnchanged(args.path, StateCheck.of(before), after).map(_ => after.length)
    })
  } match
    case Right(length)                           => ToolOutcome.success(ToolContent.Json(ujson.Num(length)))
    case Left(r: GraphError.EffectReplayRefused) => ToolOutcome.Error(r.message)
    case Left(other)                             => ToolOutcome.Fatal(other) // outcome unknown: recover replays it
}
```

What each guard does when the run crashed at each point, and why, is in design record
[§4.24](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.24-stage-3-slice-c4-replay-of-external-effects.md). The
rules a caller relies on:

- **Build each key with `effectKey`.** In a tool, `context.effectKey(operation, discriminator*)`
  derives the key from the call's idempotency key. In a hook or node, `RunContext.effectKey` derives
  it from the task's `taskKey`. Give each effect of a task its own operation or discriminator.
- **A fork's re-run of a call is a new effect.** The key includes the thread.
- **The evidence is kept exactly as long as the task can run again.** That is until the commit that
  finishes the task, however long the thread waits. `prune` never removes it, and `deleteThread`
  removes it with the thread.
- **A Block does not undo an external effect.** A guardrail that blocks a turn restores every state
  key the turn wrote, its messages included (§4.22), but a file the turn wrote outside thread state, a
  command it ran or a record it stored stays as it is. The turn's replay evidence goes with its
  closing commit, so nothing replays it either. To undo such an effect, declare a compensation (below).

**Compensating actions: undoing a turn's effects.** A tool can declare how to undo a successful call
([#2454](https://github.com/llm4s/llm4s/issues/2454)). The agent records each successful call of such a tool in the
thread, in the same commit as the call's result. `agent.compensate(threadId)` then runs the compensations of the
thread's latest turn, newest call first:

```scala
val book = AgentTool(
  bookSpec.withCompensation { (args, undo) =>
    // undo.call is the call being undone; undo.result its result; undo.idempotencyKey the key of this undo
    bookings.cancel(args.seat, idempotencyKey = undo.idempotencyKey.asString)
  }
)((args, context) => bookings.book(args.seat, context.idempotencyKey.asString))

agent.run(thread, "Book 12A and tell me the code") match
  case Right(result) if result.status.isInstanceOf[AgentStatus.Blocked] =>
    agent.compensate(thread) // Right(records), each Compensated, Failed(message) or Pending
  case other => other
```

A core `ToolFunction` gets one when it is adapted: `AgentTool.fromToolFunction(function, undo => ...)`, where
`undo` is the same `ToolCompensation` with the call's JSON result. The rules:

- **The caller decides when.** Nothing compensates on its own. A guardrail that blocks a turn leaves the turn's
  records in place, so `compensate` undoes what the block could not. A run that failed or was cancelled must be
  closed with `abandon` first, since `recover` may still continue it: `compensate` refuses a thread with an
  incomplete run, and a suspended one. A completed turn can be undone too.
- **Only calls whose result was stored are recorded.** A call cut short by a cancel or a crash has no record.
- **Each undo's outcome is committed as soon as it returns**, so a compensated call is never undone again, by this
  process or by another sharing the store. An undo runs at least once: pass `undo.idempotencyKey` to the system you
  call, as a tool passes its own key.
- **A failed undo stops the pass.** It is recorded `Failed`, earlier calls are left standing, and the next
  `compensate` runs it again. A record whose tool the agent no longer has, or whose tool no longer declares a
  compensation, is `Failed` too: build the agent with the tool again and `compensate` runs it.
- **The records are the latest turn's.** A new turn clears them, so compensate before the next turn. A turn refused
  at its input (an input guardrail or `admit` block, a `beforeAgent` `Left`, a blank query) clears them as well, so
  compensating after it undoes nothing: the turn before it is never undone in its place. A `fork` copies the
  records with the source calls' keys, so undoing a call from either thread sends the same key.
- **Abandoning a run that failed before its turn was stored clears them too.** A run cancelled, or stopped by an
  unavailable guardrail or a failing hook, while still at its input commits nothing, so it cannot clear the records
  itself. `abandon` does it in its place: `abandon` then `compensate` undoes nothing, never the turn before.
- **Keep a compensating tool on an agent while its threads hold records.** The records are a state key that is part
  of the agent's graph only while one of its tools declares a compensation. An agent built with none refuses a
  thread that holds records, for `run` and `compensate` alike, as an agent refuses a thread that holds the state of
  a middleware it no longer has. Clearing removes the key, so once a turn on an agent that still has such a tool
  has cleared the records, an agent without one runs the thread again. Compensated records stay until then.
- **A record is of a call that returned a result, whether or not the tool ran.** A `wrapToolCall` middleware that
  answers a call itself (a cache, a stub) still leaves a record, so an undo must be safe for a call that had no
  effect.
- **A subagent's calls are not undone by its parent's `compensate`.** They are recorded in the subagent's own
  thread, which `compensate` refuses.
- **A `Failed` record stores the undo's error message as given**, in the thread's checkpoint: keep content you
  would not store out of the errors a compensation returns.

The decisions behind these rules are in the
[compensating tool actions spec](https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-05-compensating-tool-actions-design.md).

## Tool Permissions, Timeouts and Locks

An `AgentToolSpec` can declare what a call touches, how long one run may take, and which locks it
holds, each from the call's decoded arguments:

```scala
import org.llm4s.agent.graph.middleware.{PermissionMiddleware, PermissionRule}
import org.llm4s.agent.graph.tool.{LockKey, Operation, ToolResource}
import scala.concurrent.duration.*

val writeSpec = baseSpec
  .withResources(args => Vector(ToolResource(Operation.Write, args.path)))
  .withLocks(args => Set(LockKey("workspace", workspaceId, args.path)))
  .withTimeout(30.seconds)

val agent = Agent.builder("coder", client)
  .withTools(tools)
  .withMiddleware(                       // register it first, so it wraps every other middleware
    new PermissionMiddleware(Seq(
      PermissionRule.deny(Operation.Write, "/etc/**"),
      PermissionRule.ask(Operation.Write, "/deploy/**"),
      PermissionRule.allow(Operation.Write, "/src/**"),
      PermissionRule.allow(Operation.Invoke, "*")
    ))
  )
  .build()
```

See the key-free, in-memory
[`PermissionRulesExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/PermissionRulesExample.scala)
for a runnable allow, deny and ask flow with approval and resume.

**Permissions are deny-if-unmatched.** For each resource the first rule with its operation whose
`Glob` matches the target decides, and a resource no rule matches is denied. A call runs only if
every resource is allowed: a denial is the error result `Denied: <operation> <target>`, an `Ask`
suspends the call for approval. A tool that declares no resources touches `(Invoke, <tool name>)`,
so it needs an `Invoke` rule. Resources are the call's whole envelope: a tool that asks a question and lets
the answer choose its target declares a resource covering every target it may pick (`/out/**`) and
refuses an answer outside it, because the check runs on the declaration, not on what the tool does. Such an envelope
is checked for every target in it: a deny rule reaching any part of it denies the call, and it is
allowed only when allow rules cover all of it. Approval is one flag per call: once a reviewer approves the call,
every `Ask` passes. An edited call is checked again on its new arguments, so a deny rule still
refuses it. Rules see the arguments after the schema check and decoding. In a `Glob`, `*` and `?`
stay within one `/`-separated segment and `**` crosses them. An `Execute` rule limits which
commands the agent may ask to run, not what a command does once it runs: rely on the sandbox for
that.

**A timeout bounds each run of the tool.** A run past it is interrupted and the model sees the
error `Tool '<name>' timed out after <n> ms`; the run continues. The tool runs on a thread of its
own, and the call waits for that thread to finish, so **block interruptibly**: a tool that ignores
its interrupt holds its whole batch past the timeout. A timed-out call may have done part of its
work: it keeps its idempotency key if it runs again (a retrying middleware, `recover`), but if the
model calls the tool again, that is a new call with a new key. Cancelling the run still cancels the
call, which records nothing.

**Locks order conflicting calls of one batch.** Two `LockKey`s conflict when one is a prefix of
the other, segment by segment: `workspace/w1` conflicts with `workspace/w1/src/a.scala`, and
`a/b` does not conflict with `a/bc`. When a model message has several calls, a call whose locks
conflict with an earlier call's waits for it and runs in a later superstep, in call order, seeing
what the earlier call committed. So a check against thread state (a quota, a file's content) is
exact, and two calls writing one key no longer lose one of the writes. Calls without conflicting
locks still run in parallel. Each further round costs two supersteps of `RunBudgets.maxSupersteps`.
A call that waits for approval holds back the calls queued behind it, so a reviewer can see a
batch's approvals in more than one round. Locks order calls within one batch only, not across
threads. An approval edit may narrow a call's locks (`/prod` to `/prod/app`) but not take a lock
its proposed arguments did not cover: such an edit is refused, the call does not run, and the model
sees why.
