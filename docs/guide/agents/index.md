---
layout: page
title: Agents
description: "Build AI agents in Scala with LLM4S: tools, multi-turn conversations, guardrails, handoffs, memory, streaming and multi-agent coordination."
search_title: "Build AI agents in Scala with LLM4S"
nav_order: 200
parent: User Guide
has_children: true
type: guide
module: llm4s-agent
---

# Agent Framework
{: .no_toc }

Build sophisticated AI agents with tools, guardrails, memory, and multi-agent coordination.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

The LLM4S Agent Framework provides a production-ready foundation for building LLM-powered agents with:

- **Tool Calling** - Type-safe tools with automatic schema generation ([agent tools](agent-tools))
- **Guardrails** - Input/output validation for safety and quality
- **Memory** - Short and long-term context with semantic search
- **Handoffs** - Pass the conversation to a specialist agent ([handoffs guide](handoffs))
- **Subagents** - Delegate a self-contained task to a typed subagent on a child thread, in parallel and within bounds ([delegation guide](delegation))
- **Human review** - Pause a turn for approvals, questions and breakpoints, and resume it ([human review guide](human-review))
- **Streaming** - Real-time events for responsive UIs (`agent.stream`, [streaming guide](streaming))
- **Durable threads** - Keep threads in SQLite or PostgreSQL, recover a run after a crash, share threads between machines ([durable checkpointers](durable-checkpointers), [several machines](multiple-machines))
- **Graphs** - Your own workflow on {% include api.html t="org.llm4s.agent.graph.GraphBuilder" %}: fan-out, joins, routing, interrupts and checkpoints ([graphs guide](graphs), [recipe](../../examples/cookbook/multi-agent-graph.html))
- **Harness** - Files, a sandboxed workspace, a todo list, skills and instructions for a long-running agent ([harness](harness))

Use an agent when the model should decide which tools to call, in a loop, until it has an answer. For a single model
call, use the client directly ([Basic Usage](../basic-usage)); for a workflow whose steps you decide yourself, build a
[graph](graphs).

## Quick Start

The agent runtime is the `llm4s-agent` module, alongside `llm4s-core` and a provider module:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent" % llm4sVersion
```

### Basic Agent

An agent is built once - tools, guardrails, handoffs and middleware belong to it - and run by thread.

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.agent.Agent
import org.llm4s.model.ModelRegistryService

// Create an agent and run a query
val result = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
  agent <- Agent.builder("assistant", client).build()
  result <- agent.run("What is the capital of France?")
} yield result

result match {
  case Right(r) => println(r.answer.getOrElse(s"Run ended: ${r.status}"))
  case Left(error) => println(s"Error: $error")
}
```

`Agent.builder(id, client)` takes the agent's id (letters, digits, `_` and `-`, up to 52) and an
{% include api.html t="org.llm4s.llmconnect.LLMClient" %}. `build()` returns a `Result[Agent]` and refuses an invalid agent: clashing tool names,
a bad or duplicate handoff id, or `withMaxSteps` below 1.

The shorter examples below assume the `client` built here and, where they use them, an `agent` already built and a
`threadId` (a `ThreadId`).

### Agent with Tools

```scala
import org.llm4s.agent.Agent
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService
import org.llm4s.toolapi.{ SafeParameterExtractor, Schema, ToolBuilder, ToolHandlerError, ToolRegistry }

// Define a tool
def getWeather(params: SafeParameterExtractor): Either[ToolHandlerError, String] =
  params.getString("location").map(location => s"The weather in $location is sunny, 72F")

val weatherSchema = Schema
  .`object`[Map[String, Any]]("Weather query")
  .withProperty(Schema.property("location", Schema.string("The city to get the weather for")))

// Give the agent its tools when you build it
val result = for {
  weatherTool <- ToolBuilder[String](
    "get_weather",
    "Get current weather for a location",
    weatherSchema
  ).withHandler(getWeather).build()
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
  toolRegistry <- ToolRegistry.of(Seq(weatherTool))
  agent <- Agent.builder("assistant", client)
    .withTools(toolRegistry)
    .build()
  result <- agent.run("What's the weather in Paris?")
} yield result
```

`withTools` takes a {% include api.html t="org.llm4s.toolapi.ToolRegistry" %} (an `MCPToolRegistry` too), and `withToolSet` a `ToolSet` of `AgentTool`s.

### Multi-Turn Conversations

A conversation is carried by its thread. `continueConversation` runs the next turn on the thread
of a previous result:

```scala
val result = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
  agent <- Agent.builder("assistant", client).build()

  // First turn
  result1 <- agent.run("Tell me about Scala")

  // Follow-up (preserves context)
  result2 <- agent.continueConversation(result1, "How does it compare to Java?")

  // Another follow-up
  result3 <- agent.continueConversation(result2, "What about performance?")
} yield result3
```

To name the thread yourself, use `agent.run(threadId, query)`; `agent.runMultiTurn(first, followUps)`
runs several turns on one thread and stops at the first result that is not `Completed` (a `Truncated` one included). A `Left` carries no
thread id, so when a turn of `run(query)` or `runMultiTurn` fails or is cancelled, its thread is forgotten once
the turn has ended; name the thread to recover such a turn.

### Results and typed answers

`run` returns `Result[AgentResult]`: `Left` for a failure, and `Right` with a status for a run that ended in a
defined way. `withOutput(schema)` asks for a typed answer instead of text. Both are on
[Runs, Results and Threads](runs-and-results).

Moved: <a id="handling-the-result"></a>[Handling the Result](runs-and-results#handling-the-result), <a id="a-typed-answer"></a>[A Typed Answer](runs-and-results#a-typed-answer), <a id="a-union-as-the-answer"></a>[A union as the answer](runs-and-results#a-union-as-the-answer).

---

## Safety Defaults

- **Agent step limit**: an agent makes at most `maxSteps` model calls per turn, `Agent.DefaultMaxSteps` (50) unless you call `withMaxSteps(n)`. The count is shared by every agent a turn hands off to; at the limit the result is `AgentStatus.StepLimitReached`. The limit means the same through `run`, `start`, `stream`, `continueConversation` and `runMultiTurn`: each turn gets its own `maxSteps` model calls.
- **Run token budget**: off by default. `RunConfig().withBudgets(RunBudgets.default.withMaxTokens(n))` bounds the input and output tokens one run (`run`, `recover` or `resume`) may use, counted from the thread's usage when the run started. Before each model call - the loop's own, and every call a middleware makes through `next` or `ModelContext.accounted` - the run's tokens are compared with it, and at the budget the turn ends `AgentStatus.TokenLimitReached` without calling the model. A call in flight is never interrupted, so a run can overshoot the budget by one model call. A completion that reports no usage is charged an estimate of the whole request (messages, tool definitions and response schema) and the whole answer, never zero. A retrying client ({% include api.html t="org.llm4s.reliability.ReliableClient" %}) is one call: its failed attempts carry no usage and are not counted, so set `maxTokens` with retries in mind. Each run brings its own budget, like its `timeout`; a task reads the run's deadline as `RunContext.deadline`.
- **Untrusted text in a query**: an agent sends its query as written. Build it with `prompt"..."` from `llm4s-prompt` and wrap a document, email or tool result in `Untrusted`, so it reaches the model fenced and marked as data; see [Typed Prompts](../prompts). Fencing reduces prompt injection, it does not prevent it.
- **HTTPTool methods**: `HttpConfig()` defaults to `GET` and `HEAD` only. Use `HttpConfig.withWriteMethods()` or `HttpConfig().withAllMethods` to allow write methods.

---

## Core Concepts

- [Runs, Results and Threads](runs-and-results): what a run returns, a typed answer, threads, suspended
  turns from Java and Kotlin, and the lifecycle of a turn.
- [Agent Tools](agent-tools): typed tools, parallel tool calls, side effects and idempotency keys, and a tool's
  permissions, timeouts and locks.
- [The Agent Harness](harness): file backends and file tools, the workspace sandbox, todos, skills, instruction
  memory and the harness profile.

Moved: <a id="threads-and-results"></a>[Threads and Results](runs-and-results#threads-and-results), <a id="suspended-turns-from-java-and-kotlin"></a>[Suspended turns from Java and Kotlin](runs-and-results#suspended-turns-from-java-and-kotlin), <a id="agent-lifecycle"></a>[Agent Lifecycle](runs-and-results#agent-lifecycle), <a id="typed-tools"></a>[Typed Tools](agent-tools#typed-tools), <a id="parallel-tool-calls"></a>[Parallel Tool Calls](agent-tools#parallel-tool-calls), <a id="tool-side-effects"></a>[Tool Side Effects](agent-tools#tool-side-effects), <a id="harness-file-backends"></a>[Harness File Backends](harness#harness-file-backends), <a id="harness-file-tools"></a>[Harness File Tools](harness#harness-file-tools), <a id="workspace-sandbox"></a>[Workspace Sandbox](harness#workspace-sandbox), <a id="tool-permissions-timeouts-and-locks"></a>[Tool Permissions, Timeouts and Locks](agent-tools#tool-permissions-timeouts-and-locks), <a id="todos"></a>[Todos](harness#todos), <a id="skills"></a>[Skills](harness#skills), <a id="instruction-memory"></a>[Instruction Memory](harness#instruction-memory), <a id="harness-profile"></a>[Harness Profile](harness#harness-profile).

---

## Features

### [Guardrails](guardrails)

Validate inputs and outputs for safety. Guardrails are set on the agent:

```scala
import org.llm4s.agent.guardrails.builtin._

val agent = Agent.builder("assistant", client)
  .withInputGuardrails(LengthCheck(1, 10000), ProfanityFilter())
  .withOutputGuardrails(JSONValidator())
  .build()
```

A blocked run ends `AgentStatus.Blocked(guardrail, reason)`, the blocked turn removed from the thread, which stays
usable. The reason is given to the caller of the run that was blocked and is never stored.

[Learn more about guardrails →](guardrails)

### [Memory System](memory)

Persistent context across conversations:

```scala
import org.llm4s.agent.memory._

val result = for {
  m1      <- SimpleMemoryManager.empty.recordUserFact("Prefers Scala", Some("user-1"), Some(0.9))
  context <- m1.getRelevantContext("programming preferences")
} yield context
```

`SemanticMemoryMiddleware`, in `llm4s-agent-memory`, recalls a tenant's memories before each turn
and records the turn after it, safely across `recover`:
[Semantic Memory Middleware](memory#semantic-memory-middleware).

[Learn more about memory →](memory)

### [Handoffs](handoffs)

Delegate to specialist agents:

```scala
import org.llm4s.agent.Handoff

val physics = Agent.builder("physics", client)
  .withSystemPrompt("You are a physicist")

val agent = Agent.builder("triage", client)
  .withHandoffs(Handoff.to("physics", physics, "Physics expertise required"))
  .build()
```

[Learn more about handoffs →](handoffs)

### [Subagents](delegation)

Give an agent typed subagents: each is offered as a tool, runs on a child thread of its own - several in parallel,
within the bounds you set - and returns a typed result. A child's approvals and questions suspend the parent, and its
events can be followed in the parent's stream:

```scala
import org.llm4s.agent.delegation.TypedAgent

val general = TypedAgent.text("general-purpose", "Any self-contained task")

val lead = Agent.builder("lead", client)
  .withSubagents(general)
  .build()
```

Use a handoff to pass the conversation on, a subagent to get one task done and carry on.

[Learn more about subagents →](delegation)

### [Human Review](human-review)

Pause a turn for a person: tool approvals, questions from tools and from middleware - to review or edit
an answer, or for missing information - and static breakpoints before or after an agent's model calls,
tool calls and final answer. Answer any subset of what a turn waits for; the rest stays pending.

[Learn more about human review →](human-review)

### [Streaming Events](streaming)

`Agent.builder(...).withStreaming()` streams the model's answer, and
`agent.stream(threadId, query)(listener)` delivers every event of the turn - text deltas, tool
calls, model calls, handoffs, guardrail blocks - as a `StreamEvent`, matched with `AgentEvents`.
Durable events carry no message content; content is live-only. `AgentIO.stream` and `AgentZ.stream`
give the same events as fs2 and ZIO streams.

[Learn more about streaming →](streaming)

### [Durable Checkpointers](durable-checkpointers)

Every run claims its thread in the `Checkpointer` before it starts, renews the claim while it runs, and fences
every commit with the claim's token. Runtimes sharing one store - in one process or many - are refused a live
run's thread with `ThreadBusy`, can `recover` a run whose process died once its claim has expired, and a run that
lost its claim records nothing more. `SqliteCheckpointer` (`llm4s-agent-checkpoint-sqlite`) keeps threads in a
SQLite file, so a run survives a restart and `recover` continues it in the next process. `CheckpointerContract` in
`llm4s-agent-testkit` tests a store of your own.

[Learn more about durable checkpointers →](durable-checkpointers)

### [Running agents on several machines](multiple-machines)

Several instances of one agent service share threads through one PostgreSQL database: runs are submitted to a durable
queue and executed by whichever instance's `AgentWorker` takes them, a run whose machine dies is recovered by
another, any instance can follow or cancel any run, and a message for a busy thread is rejected, queued or
interrupts the running turn, as the caller chooses.

[Learn more about running on several machines →](multiple-machines)

### [Writing Middleware](middleware)

Add your own cross-cutting concern - logging, redaction, a tool-call policy, context in the prompt - with hooks around each turn, model call and tool call: what each hook may return, state keys, prompt sections, ordering, errors, and replay on a durable thread.

[Learn more about writing middleware →](middleware)

---

## Built-in Tools

The `llm4s-agent-tools` module ships ready-made tools - a calculator, the date and time, UUIDs, JSON, files, HTTP, a
shell and web search - in bundles you register with an agent. They work with plain tool calling through
`ToolRegistry` too, without an `Agent`. The [Built-in Tools guide](/guide/builtin-tools) lists every tool and its
parameters, and says what each bundle lets a model do: read its safety section before you give a model files, the
network or a shell. For the module itself, see
[installation](/getting-started/installation#for-built-in-tools-web-search-http-filesystem-shell).

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.toolapi.builtin.BuiltinTools

val result = for {
  tools <- BuiltinTools.coreSafe // date/time, calculator, UUID, JSON: no files, network or processes
  toolRegistry <- ToolRegistry.of(tools)
  agent <- Agent.builder("assistant", client).withTools(toolRegistry).build()
  result <- agent.run("What is 15% of 850?")
} yield result
```

The bundles, smallest to largest: `coreSafe`, `withHttpSafe()` (adds read-only HTTP), `withFilesSafe()` (adds
read-only files) and `developmentSafe()` (adds file writing and a shell). `customSafe(...)` builds exactly the tools
whose configuration you pass.

---

## Context and conversation history

`ContextWindowMiddleware` prunes what is sent to the model on each call, while the thread keeps its full history;
to keep a conversation across processes, save a result's messages and import them as the `history` of a new
thread. Both are on [Context and Conversation History](context-and-history).

Moved: <a id="context-window-management"></a>[Context Window Management](context-and-history#context-window-management), <a id="summarisation"></a>[Summarisation](context-and-history#summarisation), <a id="large-tool-results"></a>[Large tool results](context-and-history#large-tool-results), <a id="conversation-persistence"></a>[Conversation Persistence](context-and-history#conversation-persistence).

---

## Reasoning Modes

Enable extended thinking for complex problems:

```scala
import org.llm4s.llmconnect.model.{CompletionOptions, ReasoningEffort}

val options = CompletionOptions()
  .withReasoning(ReasoningEffort.High)  // None, Low, Medium, High
  .withMaxTokens(4096)

// Use with agent
Agent.builder("assistant", client).withCompletionOptions(options).build()
```

Which models honour it, and what each provider sends, is in the [Providers guide](../providers): OpenAI's
[reasoning models](../../reference/providers/openai#reasoning-models) and Anthropic's [thinking](../../reference/providers/anthropic#sampling-parameters-thinking-and-output-length), for example.

---

## Examples

| Example | Description |
|---------|-------------|
| [SingleStepAgentExample](/examples/#single-step) | A run with one tool call |
| [MultiStepAgentExample](/examples/#multi-step) | Complete execution flow |
| [MultiTurnConversationExample](/examples/#multi-turn) | Functional multi-turn API |
| [LongConversationExample](/examples/#long-conversation) | Context window pruning |
| [ConversationPersistenceExample](/examples/#persistence) | Save and resume |
| [BuiltinToolsAgentExample](/examples/#agent-examples) | Built-in tools |
| [DeepResearchExample](/examples/#deep-research) | The harness on state files: plan, offload, summary, memory, recover after a stop |
| [CodingWorkspaceExample](/examples/#coding-workspace) | The harness in a workspace: permissions, approval of `execute`, resume |
| [ScalaFixerOfflineExample](coding-agent) | A coding agent that fixes a Scala project: compile, edit on approval, test; scripted or on a real model |
| [ParallelDeepResearchExample](/examples/#parallel-deep-research) | Typed subagents in parallel: bounds, a child's approval through the lead, nested streams, recover after a stop |
| [PermissionRulesExample](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/PermissionRulesExample.scala) | Allow, deny and ask permission rules on a file tool, with a scripted model |
| [TodoPlanOfflineExample](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/TodoPlanOfflineExample.scala) | A plan written with `write_todos`, carried to the next turn, and a list over `maxTodos` refused, with a scripted model |
| [SqliteRestartRecoveryExample](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/durable/SqliteRestartRecoveryExample.scala) | A run stopped part-way and recovered by a new process from the SQLite file |
| [AdaptiveWindowingExample](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/AdaptiveWindowingExample.scala) | A context window sized from the model's capabilities and pricing |
| [ResearcherAgentExample](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/ResearcherAgentExample.scala) | An agent researching with the Brave Search tools (needs a Brave API key) |

[Browse all examples →](/examples/)

---

## Design Documents

For in-depth technical details:

- [Typed Agent Runtime](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime-design.md) - The model of the graph runtime the agent runs on, and the index of its design records
- [Typed Agent Runtime §4.13](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.13-stage-1-slice-2-the-agent-loop-on-the-graph-runtime.md) - How `Agent` runs on the graph runtime
- [Agent Framework Roadmap](https://github.com/llm4s/llm4s/blob/main/docs/design/agent-framework-roadmap.md) - Strategic direction

The earlier phase documents (conversations, guardrails, handoffs, memory, streaming) describe the agent API before
the graph runtime and are kept in `docs/design` as history.

---

## Next Steps

1. **[Guardrails Guide](guardrails)** - Input/output validation
2. **[Memory Guide](memory)** - Persistent context
3. **[Handoffs Guide](handoffs)** - Passing the conversation to a specialist
4. **[Subagents](delegation)** - Typed subagents on child threads
5. **[Human Review](human-review)** - Approvals, questions and breakpoints
6. **[Streaming Guide](streaming)** - Real-time events
7. **[Durable Checkpointers](durable-checkpointers)** - Shared stores, claims and recovery
8. **[Running agents on several machines](multiple-machines)** - One service, several instances, one Postgres
9. **[Runs, Results and Threads](runs-and-results)** - What a run returns, typed answers and the turn lifecycle
10. **[Agent Tools](agent-tools)** - Typed tools, side effects, permissions, timeouts and locks
11. **[The Agent Harness](harness)** - Files, workspace sandbox, todos, skills and instruction memory
12. **[Context and Conversation History](context-and-history)** - Context window management and saved conversations
13. **[Examples Gallery](/examples/)** - Working code samples
