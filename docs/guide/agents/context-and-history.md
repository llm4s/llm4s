---
layout: page
title: Context and Conversation History
description: "Keep an LLM4S agent's conversation within the model's context window with ContextWindowMiddleware, summarise or offload it, and save and resume it."
nav_order: 16
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# Context and Conversation History
{: .no_toc }

Keep a long conversation within the context window, and carry a conversation across processes.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Context Window Management

Handle long conversations with `ContextWindowMiddleware`. It prunes what is sent to the model on
each call; the thread keeps its full history:

```scala
import org.llm4s.agent.{ContextWindowConfig, PruningStrategy}
import org.llm4s.agent.graph.middleware.ContextWindowMiddleware

val config = ContextWindowConfig(
  maxMessages = Some(20),
  preserveSystemMessage = true,
  minRecentTurns = 2,
  pruningStrategy = PruningStrategy.OldestFirst
)

val agent = Agent.builder("assistant", client)
  .withMiddleware(new ContextWindowMiddleware(config))
  .build()
```

The current turn (the latest user message onward) is never pruned, a tool call is never separated
from its result, and the request always starts with a user message - so a request may exceed the
budget. The system prompt is outside the budget.

**Pruning Strategies:**

| Strategy | Behavior |
|----------|----------|
| `OldestFirst` | Remove oldest messages first (FIFO) |
| `MiddleOut` | Keep first and last messages, remove middle |
| `RecentTurnsOnly(n)` | Keep only the last N conversation turns |
| `Custom(fn)` | User-defined pruning function |

### Summarisation

`SummarizationMiddleware` (`org.llm4s.agent.harness`) replaces the older part of each request with a summary
instead of dropping it. When the outgoing request is over its trigger, every message but the last `keepRecent`
is folded into the summary, which goes into that request and is kept in the thread for the next ones; when it
fires again, the summary is extended, not recomputed. The stored history is never edited.

```scala
import org.llm4s.agent.harness.{SummarizationMiddleware, SummaryCompressor, SummaryTrigger}

val agent = Agent.builder("assistant", client)
  .withMiddleware(
    new SummarizationMiddleware(
      trigger = SummaryTrigger.Tokens(60000),
      keepRecent = 10,
      compressor = SummaryCompressor.model(client), // or a smaller model's client
      maxSummaryTokens = 2000
    )
  )
  .build()
```

`SummaryCompressor.model(client)` asks a model for the summary; its calls are counted in the thread's usage.
`SummaryCompressor.digest(counter)` uses core's `HistoryCompressor`, with no model call. The summary never exceeds
`maxSummaryTokens`, a tool call is never separated from its results, and an output Block discards a blocked turn's
summary. Use summarisation or `ContextWindowMiddleware`, not both.

- **The model compressor fences what it summarises.** The summary so far and the new messages go to the model in
  `<summary>` and `<transcript>` blocks, escaped so nothing inside can close them. Each message starts a line with
  its role and its further lines are indented, so a tool result cannot add a line that passes for a user message.
  The prompt says both blocks are data. The summary itself is sent to the agent's model as a user message, so a
  fenced transcript is what keeps tool output from being recorded as something the user asked.
- **The model compressor refuses a blank or cut-off summary.** A reply with no text, or one cut off at its token
  limit (`maxSummaryTokens`), would replace the summary so far, so it fails the model step instead: nothing is
  committed and `recover` asks again. A model that is cut off every time fails every turn, so give it a
  `maxSummaryTokens` it can meet.
- **The summary replaces only a request that carries everything it covers.** A `preserveContext = false`
  handoff's target is sent its view (the last user question and the transfer onwards), not the root's summary of
  the conversation the view leaves out.

### Large tool results

`ToolOutputOffload` keeps a tool result over `thresholdTokens` out of the conversation: the model sees a header,
the first lines, and a path such as `/large_tool_results/<key>`. The whole result (up to `maxResultBytes`) is kept
in the thread, oldest evicted first beyond `maxTotalBytes` (4 MiB by default). Mount `OffloadBackend` so file tools
can read it:

```scala
import org.llm4s.agent.graph.tool.ToolSet
import org.llm4s.agent.harness.{CompositeBackend, FileTools, OffloadBackend, StateFileBackend, ToolOutputOffload}

for {
  files <- CompositeBackend(StateFileBackend(), ToolOutputOffload.Mount -> OffloadBackend)
  tools <- ToolSet.of(FileTools(files)*)
  agent <- Agent.builder("assistant", client)
             .withToolSet(tools)
             .withMiddleware(new ToolOutputOffload(thresholdTokens = 20000))
             .build()
} yield agent
```

The mount is read-only. Only text is offloaded: images and documents in a result are passed on unchanged. With
summarisation, results the summary covers are dropped; register `SummarizationMiddleware` before
`ToolOutputOffload`. `ToolOutputOffload` also caps every tool result the model is sent at `thresholdTokens`,
including errors and denials that no tool produced.

---

## Conversation Persistence

A thread lives in the runtime. To keep a conversation across processes, save the result's messages
and import them as the `history` of a new thread:

```scala
import java.nio.file.{ Files, Path }
import org.llm4s.agent.{ Agent, AgentResult }
import org.llm4s.agent.graph.{ RunConfig, ThreadId }
import org.llm4s.llmconnect.model.Message
import org.llm4s.types.Result
import upickle.default.{ read, write }

// Save the messages of a completed run
def save(result: AgentResult, path: Path): Unit =
  Files.writeString(path, write(result.messages))

// Later: load them and continue on a new thread
def continueSaved(agent: Agent, path: Path): Result[AgentResult] =
  val saved = read[Vector[Message]](Files.readString(path))
  agent.run(ThreadId(java.util.UUID.randomUUID().toString), "Continue our conversation", RunConfig(), saved)
```

`history` is accepted only on a thread that does not exist yet, and may not contain system messages
(prompts belong to the agents). Save only runs that completed; `history` in which a tool call does
not have exactly one result straight after its message - one that ends mid tool call, say - is
refused.
