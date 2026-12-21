---
layout: page
title: Context Management
description: "Fit a long conversation into a token budget with ContextManager: four stages from tool compaction to a final trim, the config for each, and an offline run."
search_title: "Fit a conversation into a token budget in Scala"
parent: Calling Models
nav_order: 115
grand_parent: User Guide
type: guide
module: llm4s-core
---

# Context Management
{: .no_toc }

`ContextManager` takes a conversation and a token budget and returns a conversation that fits the budget. It works in
four stages, cheapest first, and the later stages are skipped as soon as the conversation fits: it shrinks tool
output, replaces old turns with short digests, optionally asks a model to shrink the digests further, and finally
drops the oldest turns that still do not fit.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## When to use it

`ContextManager` is a standalone utility in `llm4s-core`: you give it a `Conversation` and a budget, and it gives you
back a `Conversation` to send. Nothing in the agent runtime calls it for you, and the API is marked experimental.

It is not the same thing as [context window pruning](context-window-pruning), which is how an agent decides what to
send to the model on each turn. Pruning drops whole messages by a strategy you choose. `ContextManager` keeps more of
what the old turns said, by compacting tool output and turning old history into digests before it drops anything.

Use it when you manage the conversation yourself (a chat service, a batch job, a custom loop) and the history can
outgrow the model's window, especially when tools return large JSON or logs.

## A first run

This program builds a conversation of twelve long turns, fits it into a budget of 1000 tokens and prints what each
stage did. It needs no API key and makes no model call.

```scala
import org.llm4s.context.{ ContextManager, ConversationTokenCounter, ManagedConversation }
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, Message, SystemMessage, UserMessage }
import org.llm4s.types.Result

object ContextManagerExample {

  private def turn(n: Int): Seq[Message] = Seq(
    UserMessage(s"Question $n: " + "Please explain how the order service retries a failed payment. " * 20),
    AssistantMessage(s"Answer $n: " + "It retries with a backoff and records each attempt. " * 20)
  )

  val conversation: Conversation =
    Conversation(SystemMessage("You answer questions about the order service.") +: (1 to 12).flatMap(turn))

  def run(): Result[ManagedConversation] =
    for {
      counter <- ConversationTokenCounter.cl100k()
      manager <- ContextManager.create(counter)
      managed <- manager.manageContext(conversation, budget = 1000)
    } yield managed

  def main(args: Array[String]): Unit =
    run() match {
      case Right(managed) =>
        println(managed.summary)
        managed.steps.foreach(step => println(step.summary))
      case Left(error) =>
        println(s"Context management failed: ${error.formatted}")
    }
}
```

It prints one line for the whole run, then one line for each stage:

```text
Context management: 5518 → 706 tokens (12% remaining, 2 steps applied)
ToolDeterministicCompaction: skipped (5518 tokens)
HistoryCompression: 5518 → 2767 tokens (2751 saved)
LLMHistorySqueeze: skipped (2767 tokens)
FinalTokenTrim: 2767 → 706 tokens (2061 saved)
```

`ContextManager.create(counter)` uses `ContextConfig.default` and no model, so stage 3 is skipped here. There is no
tool output to shrink, so stage 1 is skipped too. Stage 2 replaces the older turns with digests (5518 to 2767 tokens),
and the final trim drops whole turns until the conversation fits: the budget is 1000, and with the default 8% headroom
the trim aims at 920 tokens, so it ends at 706. The counts depend on the tokenizer, so they will differ with another
one.

Three things to know:

- **The counter** estimates tokens for a tokenizer. `cl100k()` and `o200k()` are built in, and
  `ConversationTokenCounter.create(tokenizerId)` takes a `TokenizerId` for any other tokenizer it supports. Pick the one that matches your model: the budget is
  only as accurate as the count.
- **The budget** is the number of tokens the returned conversation may use. Leave room for the model's reply when you
  choose it.
- **Every call returns a `Result`.** A bad config, a failed model call and a conversation that cannot fit are all a
  `Left`, never an exception.

## The four stages

The stages run in this order. A stage is *applied* when it changed the conversation and *skipped* otherwise, and the
result tells you which (see [Reading the result](#reading-the-result)).

| # | `ContextStage` | Cost | What it touches | Runs when |
|---|---|---|---|---|
| 1 | `ToolDeterministicCompaction` | free | tool outputs only | `enableDeterministicCompression` is on, even if the conversation already fits |
| 2 | `HistoryCompression` | free | older history, into digests | the conversation is over budget |
| 3 | `LLMHistorySqueeze` | one model call per digest | the digests only | still over budget, `enableLLMCompression` is on and a client was given |
| 4 | `FinalTokenTrim` | free | older turns, dropped | always: it enforces the budget |

### 1. Tool compaction

Large tool results are usually the cheapest tokens to remove, so this stage goes first. It shrinks big JSON and YAML
outputs, truncates verbose logs and error traces, and, when you pass an `ArtifactStore`, moves large and binary content
out of the conversation and leaves a short pointer in its place.

It never edits user messages. Without an `ArtifactStore` nothing is externalized, because a pointer to content nobody
kept could not be resolved: large output is compressed in place and binary content is kept.

```scala
import org.llm4s.context.{ ArtifactStore, ContextManager, ConversationTokenCounter }
import org.llm4s.types.Result

def withArtifactStore(counter: ConversationTokenCounter): Result[ContextManager] =
  ContextManager.create(counter, artifactStore = Some(ArtifactStore.inMemory()))
```

`ArtifactStore.inMemory()` is meant for tests and single-JVM use. For anything else, implement the `ArtifactStore`
trait (`store`, `retrieve`, `exists`) over your own storage.

### 2. History digests

If the conversation is still over budget, the older part of it is replaced by `[HISTORY_SUMMARY]` digests. The last
`maxSemanticBlocks` blocks (a block is a user message with the assistant answer and tool results that belong to it)
stay verbatim, and everything before them is condensed.

- The leading system messages are your instructions, not history, and are never digested.
- The digest is built by rules, not by a model: it pulls out the things most likely to be referred to later, such as
  identifiers, URLs, constraints, status codes, errors, decisions and outcomes. It costs nothing, and it is
  lossy. It is not a prose summary.
- Digests are capped at `summaryTokenTarget` tokens, and at no more than half of what is left of the budget after
  headroom and the system messages, so there is always room for recent turns.
- A digest is sent as a system message but quotes earlier messages, tool results included, so its text is fenced in a
  `<history>` block with a notice telling the model it is a record and not instructions.
- A conversation that already holds a digest is not compressed again: this stage is skipped for it (see
  [Pitfalls](#pitfalls)).

### 3. LLM squeeze

If the digests are still too big, a model compresses them. This is the only stage that needs a client: pass one to
`ContextManager.create`, or the stage is skipped.

```scala
import org.llm4s.context.{ ContextConfig, ContextManager, ConversationTokenCounter }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result

def withSqueeze(counter: ConversationTokenCounter, client: LLMClient): Result[ContextManager] =
  ContextManager.create(
    counter,
    ContextConfig.default.withEnableLLMCompression(true), // on by default; the client is what switches it on
    llmClient = Some(client)
  )
```

The squeeze makes **one model call per digest**, one after another. Budget for that in cost and latency, and turn it
off (`enableLLMCompression = false`) where a round trip matters.

If a call fails, the squeeze stops at once, makes no call for the digests after it, and `manageContext` returns that
error. The conversation is not passed on uncompressed. Handle the `Left`, or turn the stage off, if you would rather
trim than fail.

### 4. Final trim

The last stage enforces the budget. It applies the headroom to the budget, then keeps the newest turns that fit.

- The leading system messages and every `[HISTORY_SUMMARY]` digest are pinned.
- Older turns are dropped whole: an assistant message with tool calls goes together with the tool results that follow
  it, so the window never starts at a result whose call is gone.
- When the newest turn fits only without the digests, the digests are dropped too, and stages 2 and 3 are reported as
  not applied.
- When even that does not fit, the result is a `ContextError`. The budget is smaller than your system messages and the
  newest turn.

## Configuration

```scala
import org.llm4s.context.ContextConfig
import org.llm4s.types.HeadroomPercent

val config = ContextConfig.default
  .withHeadroomPercent(HeadroomPercent.Conservative)
  .withMaxSemanticBlocks(3)
  .withSummaryTokenTarget(200)
```

| Setting | Default | What it does |
|---|---|---|
| `headroomPercent` | `HeadroomPercent.Standard` (8%) | Share of the budget kept free, as a safety margin for counting error. `Zero`, `Light` (5%), `Standard` (8%) and `Conservative` (15%) are built in; `HeadroomPercent.create(0.1)` takes any value from 0.0 up to, not including, 1.0. |
| `maxSemanticBlocks` | `5` | How many of the newest blocks stage 2 keeps verbatim. Must not be negative. |
| `enableDeterministicCompression` | `true` | Turns stage 1 on or off. |
| `enableLLMCompression` | `true` | Turns stage 3 on or off. It also needs a client. |
| `summaryTokenTarget` | `400` | The size a digest is cut to, and the size the squeeze aims for. Must be positive. |

`ContextManager.create` validates the config and returns a `ValidationError` for a negative `maxSemanticBlocks` or a
`summaryTokenTarget` that is not positive.

## Reading the result

`manageContext` returns a `ManagedConversation`:

| Member | Meaning |
|---|---|
| `conversation` | What to send to the model |
| `originalTokens`, `finalTokens` | The size before and after |
| `totalTokensSaved`, `overallCompressionRatio` | The difference, and `finalTokens` as a share of `originalTokens` |
| `steps` | One `ContextStep` per stage, in order, applied or not |
| `stepsApplied` | The steps that changed the conversation |
| `summary` | A one-line report |

Each `ContextStep` has the `stage`, `tokensBefore`, `tokensAfter`, `applied`, and a `summary` line:

```scala
import org.llm4s.context.ManagedConversation

def report(managed: ManagedConversation): Unit = {
  println(managed.summary)
  managed.steps.foreach(step => println(step.summary))
  println(s"saved ${managed.totalTokensSaved} tokens in ${managed.stepsApplied.length} stages")
}
```

Logging this per request is the quickest way to see which stage does the work for your traffic. If stage 1 alone is
enough, you can leave stages 2 and 3 on and they will cost you nothing.

## Try it with no API key

`OfflineContextPipelineExample` runs all four stages on a large fixture conversation with a scripted model, so it
needs no key and no network. It fits the conversation into a budget of 1000 tokens, which is well below its size, and
runs it twice: with the LLM squeeze on, and with it off.

```bash
sbt "samples/runMain org.llm4s.samples.context.OfflineContextPipelineExample"
```

For each run it prints the conversation size before and after, one line per stage (`applied` or `skipped`, with the
tokens before and after) and how many times the scripted model was called:

```text
LLM compression on (budget 1000 tokens, digest target 30 tokens):
  conversation: 8881 -> 116 tokens
  ToolDeterministicCompaction  skipped  8881 -> 8881
  HistoryCompression           applied  8881 -> 7905
  LLMHistorySqueeze            applied  7905 -> 7882
  FinalTokenTrim               applied  7882 -> 116
  scripted model calls: 1

LLM compression off (budget 1000 tokens, digest target 30 tokens):
  conversation: 8881 -> 139 tokens
  ToolDeterministicCompaction  skipped  8881 -> 8881
  HistoryCompression           applied  8881 -> 7905
  LLMHistorySqueeze            skipped  7905 -> 7905
  FinalTokenTrim               applied  7905 -> 139
  scripted model calls: 0

Final size: 116 tokens with the squeeze, 139 without it.
```

Reading the first run:

- Stage 1 finds nothing to shrink in this fixture, so it is skipped.
- Stage 2 saves about 1,000 tokens, not 8,000: the last five blocks stay verbatim, and they are most of the
  conversation.
- The squeeze takes the digest from 86 to 63 tokens. That 23-token saving is the whole difference between the two
  runs (116 and 139).
- The final trim does the rest: it drops the older turns until only the pinned digest and the newest turn are left.

The digest target is set low (30 tokens) in the sample because the digest of this fixture is small, and the squeeze only
runs on digests above the target. With the default of 400 tokens, this 86-token digest would not be squeezed. In
practice the squeeze matters when digests are large compared with the budget; if the conversation is mostly recent
turns, lower `maxSemanticBlocks` to condense more of it.

The same example is in the [examples gallery](/examples/#offline-context-pipeline). `ContextPipelineExample` runs the
same pipeline against a real provider.

## Pitfalls

- **The budget is only as good as the counter.** A counter for the wrong tokenizer will be wrong by a few percent
  either way. That is what headroom is for; raise it to `Conservative` if you see context-length errors.
- **Digests are lossy.** They keep identifiers, decisions and errors, not the wording. If a task needs the exact text of
  an old turn, keep it in your own store, or raise `maxSemanticBlocks`.
- **A failed squeeze fails the call.** See [LLM squeeze](#3-llm-squeeze).
- **Tool compaction runs even when the conversation fits.** Keep the original messages in your thread if you need the
  full tool output later, and use an `ArtifactStore` to keep what stage 1 moves out.
- **Run it on the full history, not on its own output.** `ContextManager` returns the conversation to send and does not
  change the one you store. If you feed its result back in as the next turn's history, that history already holds a
  digest, stage 2 is skipped for it, and only the final trim can make room for the new turns, which drops them
  instead of condensing them. Keep the full history and call `manageContext` on it each turn.

## See also

- [Context window pruning](context-window-pruning): choosing which messages an agent sends, by strategy
- [Cost controls](cost-controls): the other ways to spend fewer tokens
- [Caching](caching): avoid paying twice for the same call
