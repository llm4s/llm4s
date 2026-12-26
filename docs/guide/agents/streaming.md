---
layout: page
title: Streaming Events
description: "Watch an LLM4S agent turn as it happens: answer tokens, tool calls and model calls as StreamEvents, with replay and the live-versus-durable rule."
search_title: "Stream agent events in Scala: tokens and tool calls"
nav_order: 4
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# Streaming Events
{: .no_toc }

Watch an agent's turn as it happens: the answer token by token, each tool call, each model call.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The streaming API on this page (`withStreaming`, `Agent.stream`, `AgentRun.subscribe`, `StreamEvent` and the event types) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Streaming a turn

`AgentBuilder.withStreaming()` makes every model call of the agent stream its answer (the default
is off: the agent calls `complete`). `agent.stream(threadId, query)(listener)` runs a turn and hands
every event of it to `listener`, which receives the runtime's `StreamEvent`. Match the agent's events
with the extractors in `AgentEvents`; they need no `ujson`:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId

for
  agent <- Agent.builder("assistant", client).withSystemPrompt("You are concise.").withStreaming().build()
  run <- agent.stream(ThreadId("t1"), "Explain monads in three sentences.") {
    case AgentEvents.TextDelta(d)          => print(d.text)
    case AgentEvents.ToolCallStarted(c)    => println(s"\n[${c.tool}]")
    case AgentEvents.ModelCallCompleted(m) => println(s"\n(${m.usage})")
    case _                                 => ()
  }
  result <- run.await()
yield result
```

`stream` returns the `AgentRun` at once; `await()` gives the `AgentResult` as for `run`, and returns
only once the listener has returned from the run's last event - so everything the listener collected
is there when `await` returns. It waits at most 5 seconds for a listener that is
still busy, then logs a WARN and returns.
`streamResume(threadId, answers)` and `streamRecover(threadId)` are the streaming siblings of
`startResume` and `startRecover`. A listener runs on its own dispatcher thread, so a slow listener
never slows the run. Runnable version: `StreamingAgentExample` in `modules/samples`.

## The events

Every event is an `EventType` in `org.llm4s.agent.events.AgentEvents`, named `agent.<snake_case>`,
version 1.

**Durable** events are committed with the task that emits them, so they are stored, replayed, and
never duplicated by a retry or a `recover`. They carry no message content, with one exception (#3278): `TaskFailed`
and `RunFailed` record the failing error's `message` as it is. llm4s's own errors keep content out of their message
(a guardrail block names only the guardrail), but a provider's or a tool's error message is stored as that provider or
tool wrote it, and may quote text; seal events with `EncryptingCheckpointer` where that matters.

| Event | Fields | Sent |
|---|---|---|
| `ModelCallCompleted` | `agent`, `model`, `attempts`, `toolCalls`, `usage`, `estimatedCost`, `provider`, `adjustments`, `finishReason`, `servedTier`, `duration` | after each provider call returns a completion - every attempt a retrying wrapper makes, numbered in `attempts`, and (`attempts` 0) each call a hook makes through `ModelContext.accounted` |
| `ToolExecuted` | `agent`, `toolCallId`, `tool`, `duration`, `outcome` (`Succeeded`, `Errored`, `Denied`, `Rejected`, `NeedsApproval`, `Asked`) | when a tool call's outcome is recorded |
| `HandedOff` | `from`, `to` | when the model routes a handoff |
| `GuardrailBlocked` | `guardrail`, `phase` (`Input`, `Output`) | when a guardrail blocks a turn |

`adjustments` is the call's `Completion.adjustments` ([RFC 0008](../../rfcs/0008-generation-controls)): each
requested option the provider or model did not send as asked. An agent run returns no `Completion`, so this is
where an agent caller finds them, one call at a time. An empty list means nothing was reported, not that every
option was sent: some omissions are not reported yet. Like every durable event, a call's `ModelCallCompleted` is
stored only when its task commits, so the adjustments of a task that fails are not seen.

```scala
import org.llm4s.llmconnect.model.RequestAdjustment

agent
  .stream(ThreadId("t1"), "Summarise the report") {
    case AgentEvents.ModelCallCompleted(m) =>
      m.adjustments.foreach {
        case RequestAdjustment.Dropped(option, reason) => println(s"${m.model} did not send $option: $reason")
        case _                                         => ()
      }
    case _ => ()
  }
  .flatMap(_.await())
```

`finishReason` is the call's `Completion.finishReason` ([RFC 0009](../../rfcs/0009-model-call-contract)): why the
model's turn ended, `Stop`, `ToolCalls`, `Length` or `Other(raw)`. `Length` means the reply was cut at an output limit;
a final answer cut that way ends the run `AgentStatus.Truncated(partialAnswer)`, not `Completed`. It is `None` for usage
a hook records without a call (`ModelContext.recordUsage`) and in an event stored before the field existed. Tracing
reports it on the call's span as `gen_ai.response.finish_reasons`.

`duration` is how long the provider call took, measured around the client: the length of the call's `chat` span in a
trace. It is zero for usage a hook records without a call and in an event stored before the field existed.

```scala
import org.llm4s.llmconnect.model.FinishReason

agent
  .stream(ThreadId("t1"), "Summarise the report") {
    case AgentEvents.ModelCallCompleted(m) if m.finishReason.contains(FinishReason.Length) =>
      println(s"${m.model} stopped at its output limit: raise maxTokens")
    case _ => ()
  }
  .flatMap(_.await())
```

**Live** events are for watching. They carry content, have no `seq`, and are never stored or replayed.

| Event | Fields | Sent |
|---|---|---|
| `ModelCallStarted` | `agent`, `attempt` | before each attempt of a model call |
| `TextDelta` | `attempt`, `text` | per chunk of the answer as the model writes it (needs `withStreaming()`); with `withOutput` that is the raw JSON, including the `{"answer": ...}` envelope of a [union answer](runs-and-results#a-union-as-the-answer). With output guardrails, the answer once, after they pass it ([Guarded answers](#guarded-answers)) |
| `ThinkingDelta` | `attempt`, `text` | per chunk of the model's reasoning (needs `withStreaming()`) |
| `ToolCallStarted` | `toolCallId`, `tool`, `arguments` | after the arguments validate, before middleware runs |
| `ToolCallResult` | `toolCallId`, `content`, `isError` | when the call's result is recorded |

Notes on the durable events:

- `attempts` is 0 when a model middleware answered without calling the model.
- `ToolExecuted.tool` names the tool only when the agent has it; a call to a name the model invented
  is recorded as `"<unknown>"` (the live `ToolCallResult` still carries the call). Each non-handoff
  call of a batch that mixes a handoff with other calls runs nothing and is reported as `Errored`.
- A tool call that is approved or edited produces two `agent.tool_executed` events for one call id,
  across two runs: `NeedsApproval` when it suspends, then the final outcome after `resume`.
- `agent.guardrail_blocked` fires only for a guardrail's block. Other middleware refusals (a blank
  query or answer, a custom `Left`) emit none.
- The kernel's own events (`RunStarted`, `RunCompleted`, `RunFailed`, ...) arrive in the same
  stream, as `StreamEvent.Durable`.

## Durable vs live, and the content rule

Durable events hold identifiers, names, usage, durations and outcomes, never message content:
no assistant text, thinking, tool arguments, tool results or guardrail reasons. Content travels
only in live events, and in `AgentRunEnded.messages` at the end of a traced run.

The reason is the guardrail Block guarantee. When an output guardrail blocks a turn, the runtime
removes the blocked turn from the thread. If the log held the content, a Block would also have to
redact the log. Replaying a run therefore shows its structure (which model calls, which tools, how
long, with what usage), and a blocked answer is in no stored event.

A guardrail's reason can quote what it refused, so it follows the same rule: the events of a blocked
run (`agent.guardrail_blocked`, `graph.task_failed`, `graph.run_failed`) name the guardrail and
nothing else - the failure message is `Guardrail '<name>' blocked` - and so does a trace of the run.
The reason is on the `AgentStatus.Blocked` of the run that was blocked, for the caller, and in no store: the
run's closing checkpoint names the guardrail too, and nothing else. For everything else the rule is about events,
not checkpoints: see [Limits](#limits) for what the checkpoint store holds.

## Guarded answers

A middleware whose `afterAgent` can block or rewrite the final answer - an agent's output guardrails
(`withOutputGuardrails`, `GuardrailMiddleware` or `GuardrailReviewMiddleware` with output guardrails), or one of your
own that overrides `AgentMiddleware.guardsAnswer` to `true` - holds the answer back from listeners (#3231). The
text of a model call is held while the model writes it. If the call makes a tool call, the held text is sent when the
call returns. If it is the turn's answer, it is dropped, and once every `afterAgent` has passed the answer it is sent
as one `TextDelta`, as the thread stores it, on the finish task. A blocked answer sends no `TextDelta` at all, and a
masked one is sent only masked. Thinking (`ThinkingDelta`) is not held. An agent without such a middleware streams
its answer live, as before.

A custom `ModelStep` that sends text through `ModelCall.textDelta` overrides `streams` to `true`, so the held answer
is sent at the end; `ModelStep.fromClient` does it for `withStreaming()`.

## Attempts

`attempt` counts the calls of the innermost model function within one task, from 1. A model
wrapper that retries or falls back (`wrapModelCall`) calls it again, so a higher `attempt` on the
same task means the text streamed so far for that task is discarded: clear what you have shown and
start again. A task that `recover` runs again starts at attempt 1 under a new task id.

### A field of a structured answer as it streams

With `withOutput`, `TextDelta` carries the answer's raw JSON. To show one string field as the model writes it, a
`narration` say, feed the deltas to a `StreamedField` (`llm4s-schema-derivation`, `@Experimental`). It returns what
the field gained with each delta, unescaped, never half an escape, and nothing before the field starts or after it
closes. Reset it on every `ModelCallStarted` (a retry, the step after a tool call, the next turn), since each model call
streams an answer of its own and counts its `attempt`s from 1 again:

```scala
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.schema.StreamedField

val narration = StreamedField("narration") // a nested field: StreamedField("scene", "description")

agent
  .stream(ThreadId("t1"), "Look around") {
    case AgentEvents.ModelCallStarted(_) => narration.reset()
    case AgentEvents.TextDelta(d)        => print(narration.feed(d.text))
    case _                               => ()
  }
  .flatMap(_.await())
```

It reads the text so far from its first `{` or `[`, so a code fence before the JSON is skipped; a union answer's
field is under its `answer` envelope. Each delta parses the answer so far again, which is fine for answers of a few
tens of kilobytes. `PartialJson.parse` (same module) gives the whole partial object instead.

## Subagents' events

An agent with subagents sends `SubagentEvents.TaskStarted` (live) as each child starts and `SubagentEvents.TaskEnded`
(durable, no content) when its task ends. With `nested = true` on `stream*` or `AgentRun.subscribe`, the listener also
receives each child's events as `StreamEvent.Nested(child, event)`, matched with `EventHandlers.onChild`; see
[Delegation: following children](delegation#following-children).

## `stream*` vs `subscribe`

- `Agent.stream`, `streamResume` and `streamRecover` subscribe your listener during admission,
  before the run thread starts, so it sees every durable and every live event of the run, from the
  claim on.
- `AgentRun.subscribe(capacity = 1024)(listener)` attaches later, to a run you started with
  `start`. It replays the run's durable events from its start, then delivers new ones, but it
  misses live events sent before it attached. Live events sent after it returns are not lost
  while it replays: they are held and delivered in their place among the durable events. Up to
  `capacity` are held; beyond that they are dropped and counted, as for a full queue, and the
  listener gets a `LiveGap(dropped)` where they would have been.

Both are run-scoped: a listener sees only this run's events, even when other runs share the thread,
and ends after the run's terminal event (`RunCompleted`, `RunSuspended`, `RunFailed`,
`RunCancelled`, `RunTimedOut`), or after a `Disconnected` (`Lagging`, `ListenerFailed`, or - for
`subscribe`, which replays - `ReplayFailed`). A run that crashes without a terminal event (or whose
terminal commit fails) ends its stream as soon as the listener has returned from the run's last
event: as the run ends, a marker is queued behind its last event, and reaching it ends
the subscription - also for a `subscribe` made after the run ended, once its replay is done. There
is no fixed delay. Either way, `await` waits for the listener as described above.

## Falling behind

Each listener has a bounded buffer (1024 events for `stream*`) for durable events and another of the
same size for live ones, so a burst of live events never costs it a durable one:

- If the live buffer is full, live events are dropped, and the listener gets
  `StreamEvent.LiveGap(n)` with the number lost, so a UI can note that text is missing. The final
  answer is still in the `AgentResult`.
- If the durable buffer is full - the listener is that many durable events behind - it is
  disconnected with
  `StreamEvent.Disconnected(lastSeq, DisconnectReason.Lagging)`. Durable events are in the log, so
  you can resubscribe from where you were with `GraphRuntime.subscribe(threadId, afterSeq = lastSeq)`.
  That needs the agent's runtime: build the agent `withRuntime(runtime)` and subscribe on that
  `runtime`. The subscription is thread-scoped, not run-scoped - it delivers every later run on the
  thread too - and does not end itself: cancel it when you are done.

A listener that throws is disconnected with `ListenerFailed`; the run is unaffected.

## Replay

Durable events outlive the run. `GraphRuntime.subscribe(threadId, afterSeq = 0)` replays a thread's
events from the start, which gives the structure of every run without any content. See
`EventCollectionExample`.

### Tenants

A subscription reads the thread, so it is checked like `history`: pass the caller's `RunConfig`, and a
thread of another tenant is refused with `GraphError.TenantMismatch` before anything is delivered.
`TracingSubscriber.attach` takes the same `config`. The default, `RunConfig()`, is the caller with no
tenant, which is right only for threads whose runs set none.

```scala
runtime.subscribe(threadId, config = RunConfig().withTenantId(TenantId("acme")))(listener)
```

A thread can change hands under its id after you subscribe: one that does not exist yet is created by
whichever tenant runs on it first, and one deleted through another runtime can be created again before
your subscription learns of the delete. So a subscription screens each event against your tenant, and
ends with `Disconnected(lastSeq, TenantMismatch)` - before the first event of another tenant's thread,
delivering none of it. `RunHandle.subscribe` and `AgentRun.subscribe` belong to a run, and use its
tenant.

## Subscriptions across runtimes

Several `GraphRuntime`s, in one process or several, can share one checkpoint store
([Durable Checkpointers](durable-checkpointers)). A `GraphRuntime.subscribe` on any of them delivers
the durable events of every commit on the thread, whichever runtime made it, with the same
durable guarantees: in `seq` order, without gap or duplicate, and only after the commit. How those
events interleave with live ones is the exception: see [Ordering across runtimes](#ordering-across-runtimes).

- The subscription's own runtime hands it that runtime's commits as they land. Other runtimes' commits
  it reads from the store, on a second virtual thread (`llm4s-watch-<threadId>`) that runs while the
  subscription is live. A store that is told of commits delivers them at once: `InMemoryCheckpointer`,
  shared between runtimes in one process. A store that is not is read every `pollInterval`, 250 ms by
  default; the SQLite store is read this way.
- Only durable events cross runtimes through the store. Live progress is never stored, so another runtime's
  `TextDelta`s and other live events arrive only through a relay: see [Live events across runtimes](#live-events-across-runtimes).
- Another runtime's events wait in the store until the listener has room for them, so they never
  make a subscriber lag. The subscription's own runtime's commits are still delivered in their place.
  A commit that finds other runtimes' events not yet read reads them first. If they do not fit, the
  subscriber lags as usual, and you resubscribe from `lastSeq`.
- If a read of the store fails, the subscription delivers what it has queued and then ends with
  `Disconnected(lastSeq, ReplayFailed(error))`. Closing the store under it ends it this way too.
  Resubscribe with `afterSeq = lastSeq`, for example after a restart.
- If the thread is deleted (`GraphRuntime.deleteThread`, `Agent.forget`), through this runtime or another,
  the subscription delivers what it has queued and then ends with `Disconnected(lastSeq, ThreadDeleted)`:
  at once in the deleting runtime, and in another runtime at its next read of the store (its next poll, or,
  with the watch disabled, its runtime's next commit on the thread). It never delivers a new thread created
  under the same id as a continuation of the deleted one; subscribe again from `afterSeq = 0` to follow
  that one. A subscription in another runtime that has delivered no event yet cannot be told from a new
  one, and follows the new thread instead of ending - if it is your tenant's; one of another tenant ends
  the subscription with `TenantMismatch` (see [Tenants](#tenants)). A subscription that falls behind while its thread is
  deleted ends with `ThreadDeleted`, not `Lagging`: resubscribing from `lastSeq` would find the log gone.

```scala
import org.llm4s.agent.graph.*
import scala.concurrent.duration.*

// a process that only watches threads whose runs execute elsewhere, over the same SQLite file
val watcher = GraphRuntime(store, watch = WatchPolicy(pollInterval = 100.millis))
watcher.subscribe(threadId) {
  case StreamEvent.Durable(record) => println(s"${record.seq} ${record.event}")
  case _                           => ()
}
```

`WatchPolicy.disabled` turns the watch off, for a runtime that knows it is the store's only user. Its
subscriptions then see other runtimes' commits only by subscribing again, which replays the log.

`Agent.stream*` and `AgentRun.subscribe`, and the fs2, ZIO, Java and Kotlin streams built on them, follow
a run that their own runtime started, so they work as before. To follow a thread whose runs execute in
another process, subscribe with `GraphRuntime.subscribe` on a runtime over the same store.


### Live events across runtimes

A run queued for a worker executes wherever a worker takes it, so the process that holds the client's connection is
often not the one running the turn. Give every runtime the same `LiveRelay` and a subscription on any of them gets the
run's live events too: its text, reasoning and tool calls. Nothing is stored: the relay carries them from runtime to
runtime as they are sent ([RFC 0015](../../rfcs/0015-live-event-relay)).

```scala
import org.llm4s.agent.graph.*

// runtimes of one process (a worker and the routes, say): one store and one InMemoryLiveRelay for all of them
val store  = InMemoryCheckpointer()
val relay  = new InMemoryLiveRelay()
val worker = GraphRuntime(store, relay = relay)
val routes = GraphRuntime(store, relay = relay)
```

A relay needs the store watch, which brings the other runtimes' durable events: a `GraphRuntime` given a relay and a
`WatchPolicy` that is not enabled throws `IllegalArgumentException`, and `RuntimeConfigLoader.runtime(checkpointer, relay)`
returns a `ConfigurationError` naming `llm4s.agent.runtime.watch.enabled`. Between processes the relay is a transport:
[`PostgresLiveRelay`](#a-relay-over-postgresql) needs only the database the processes share already, and any other is a
`LiveRelay` of your own, checked with `LiveRelayContract` from `llm4s-agent-testkit`.

A frame's envelope is plain JSON with the message content and the thread and tenant ids in it, so anyone who can read
the channel can read them, and anyone who can write to it can send your users text. Wrap a relay whose channel you do not
trust in `EncryptingLiveRelay`, with the keys of the store's `EncryptingCheckpointer`
([live events on the wire](checkpoint-encryption#live-events-on-the-wire)):

```scala
import org.llm4s.agent.encryption.*

val relay = EncryptingLiveRelay(yourTransport, keys)
```

What a subscription gets:

- **Each relayed event after the durable events committed before it was sent.** It can come after a durable event
  committed after it, when that commit arrives first: late, in order, never dropped. That is weaker than for a local
  run, whose live events also come before the commits after them.
- **The run's terminal event last.** Once a subscription has some of a run's live events, it holds the run's terminal
  event until the rest arrive, at most `RelaySettings.holdFor` (2 seconds). Nothing of a run is delivered after its
  terminal event: what comes later is dropped and counted. The answer is in the run's result and the thread either way.
- **Lost events as a `LiveGap`** of their count: events dropped on the way, and those a subscription joined too late for.
  A late local subscription misses earlier events without a word; a relayed run counts its events, so you are told, by
  the first of them that arrives. If the run ends before one does, its terminal event comes with no gap.
- **Only the thread's current run.** A frame from a run that lost the thread, of another tenant, sent twice, or sent
  more than `RelaySettings.maxAge` (30 seconds) away from the receiver's clock is refused. Hosts' clocks must agree
  within that. So is one whose durable event has not come within `maxAge`, not counting the time your listener takes.
- **Nothing from its own runtime twice.** A runtime knows its own frames and drops them; its subscriptions have those
  events already.

`Agent.stream*` and `AgentRun.subscribe` follow a run of their own runtime, so a relay changes nothing for them.
`AguiRun.follow` uses the relay of its agent's runtime ([AG-UI](ag-ui#text-as-it-is-written)). The counts are in the relay's `MetricsCollector`: `llm4s.relay.published`, `llm4s.relay.received`, `llm4s.relay.dropped`
and `llm4s.relay.rejected` by reason, `llm4s.relay.outbound.frames` by queue, and `llm4s.relay.silent`.

#### A relay over PostgreSQL

`PostgresLiveRelay` (`llm4s-agent-checkpoint-postgres`, experimental) carries the frames over PostgreSQL's
`LISTEN`/`NOTIFY`, so processes that share a [`PostgresCheckpointer`](postgres-checkpointer) need no other service:

```scala
import org.llm4s.agent.encryption.*
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.postgres.*

val runtime = for {
  store <- PostgresCheckpointer.open(jdbcUrl, user, password)
  relay <- PostgresLiveRelay.open(jdbcUrl, user, password, RelayProtection.Sealed(keys))
} yield GraphRuntime(EncryptingCheckpointer(store, keys), relay = relay)
```

For a store opened from the configuration, `PostgresLiveRelay.open(settings, protection, metrics)` takes the
`CheckpointerSettings` of `CheckpointerConfigLoader.settings`, so the URL and the login are written once.

- **Say how the frames are protected.** Every role that can connect to the database can listen on the channel and send
  on it, whatever it may read of the store's tables. `RelayProtection.Sealed(keys)` encrypts each frame;
  `RelayProtection.Plaintext` sends message content as it is. There is no default.
- **Two connections a relay**, outside the store's pool: one listens, one sends. Count them for `max_connections`. Each
  is opened on first use and again, after a backoff, when it is lost. A database that cannot be reached is no error:
  frames are dropped and counted (`send_failed`) and a warning logged until it can be.
- **Connect to the primary, and not through a transaction pooler.** A hot standby refuses both commands. Behind
  PgBouncer's transaction mode `LISTEN` succeeds and nothing ever arrives; a relay that has sent for
  `PostgresRelaySettings.silenceWarn` (1 minute) and heard none of its own frames logs a warning and counts
  `llm4s.relay.silent`.
- **The store comes first.** PostgreSQL has one notification queue for the whole server, and a commit of the store fails
  if it is full. Above `PostgresRelaySettings.queueGuard` (a quarter full) the relay drops its frames (`queue_guard`)
  until the queue has emptied. A session that listens and stays in a transaction is what fills it.
- **What it was measured with.** At the frame rate of 200 runs streaming at once, beside 60 commits a second, every frame
  arrived, and the median commit stayed within the range measured without the relay. That was on one machine, with PostgreSQL 17 and
  commits made to take 9 and 15 ms to flush (`modules/it/POSTGRES-RELAY-BASELINE.md`). Beyond what your server takes, frames are dropped and counted
  (`outbound_full`), and subscribers get a `LiveGap`; commits go on.
- **Give each process one relay, and close it** with the store. The runtime does not close it.

### Ordering across runtimes

Concurrently active subscriptions to a thread that stay caught up see one interleaving of durable and live events within one runtime: every event handed to several of them has the same relative placement for each. That guarantee does not cover a subscription that attaches later, which misses earlier live events, or a slower one, which can lose live events (`LiveGap`) or be disconnected as `Lagging`. Durable `seq` order is preserved for every subscription. The guarantee holds when nothing outside this runtime commits to the thread. A commit made by another runtime or process reaches each subscription through its own store watch, through a hand-over's gap read, or, for a subscription still in
its initial replay, directly from that replay, so two subscriptions can place it differently; an external commit allows that, but does not necessarily make them differ.

Relayed live events do not change this: they have no `seq` either.

If you need one order across runtimes, order only `StreamEvent.Durable(record)` by `record.seq` (or
collect those events and sort by `seq`). There is no durable-only subscription option, so filter in the
listener. Ignore `StreamEvent.Live` and `StreamEvent.LiveGap`: live events have no `seq` and are not
stored, so they cannot be placed in a cross-runtime order. Treat `StreamEvent.Disconnected` as the end
of the subscription, not as a record: it carries `lastSeq` and a reason, not an `EventRecord`. The structural fix, one ordered per-thread log shared by all subscriptions, is recorded as future
work in the design record ([#1920](https://github.com/llm4s/llm4s/issues/1920)).

## fs2, ZIO and Pekko Streams

`llm4s-effect`, `llm4s-zio` and `llm4s-pekko` expose the same stream as a value:

```scala
// cats-effect / fs2: Stream[IO, AgentStreamItem]
agentIO.stream(threadId, "Explain monads").evalMap {
  case AgentStreamItem.Event(AgentEvents.TextDelta(d)) => IO.print(d.text)
  case AgentStreamItem.Event(_)                       => IO.unit
  case AgentStreamItem.Done(result)                   => IO.println(s"\n${result.status}")
}.compile.drain

// ZIO: ZStream[Any, LLMError, AgentStreamItem]
agentZ.stream(threadId, "Explain monads").runForeach { /* same cases */ }

// Apache Pekko Streams: Source[AgentStreamItem, NotUsed]
agentPekko.stream(threadId, "Explain monads").runForeach { /* same cases */ }
```

`AgentStreamItem` is `Event(StreamEvent)` or `Done(AgentResult)`, one enum per module. The stream
ends after `Done`; a `Left` from admission or from the run fails the stream with that error.
A run that ends without a terminal event (a crash) still ends the stream, as soon as the run's last
event has been delivered, and the stream then fails with the run's error. `streamResume` and `streamRecover` exist on all three. A Pekko stream fails with an `LLMException` carrying the error; see [Apache Pekko Integration](../pekko).
Interrupting the stream or stopping early (`take(n)`, `head`) cancels the turn.

A slow consumer does not: the stream's buffer never holds up the run's subscription. Durable events
are kept; live events beyond the buffer's 256 are dropped, and the consumer receives one
`StreamEvent.LiveGap(n)` with their count where they were dropped, then the rest of the run and
`Done`. A `Disconnected` from the runtime fails the stream, and so does a consumer that has stopped
draining altogether: once more than `Agent.StreamCapacity` (1024) durable events wait for it, as the
runtime would disconnect a listener that far behind. Samples: `AgentStreamIOExample`,
`AgentStreamZIOExample`.

### Typed streams of one run

`events(run, eventType)` on `AgentIO`, `AgentZ` and `AgentPekko` is a stream of one event type's
decoded payloads, for a run you already hold (from `agent.start`); `events(run, handlers)` turns
several types into one ADT of yours:

```scala
enum Progress:
  case Text(delta: String)
  case Checked(path: String)
  case Gap(lost: Int)

val handlers = EventHandlers
  .on(AgentEvents.TextDelta)(d => Progress.Text(d.text))
  .on(Checked)(c => Progress.Checked(c.path))
  .otherwise { case StreamEvent.LiveGap(n) => Progress.Gap(n); case _ => Progress.Gap(0) }

agentIO.events(run, Checked)          // Stream[IO, Checked]
agentIO.events(run, handlers)         // Stream[IO, Progress]
agentZ.events(run, handlers)          // ZStream[Any, LLMError, Progress]
agentPekko.events(run, handlers)      // Source[Progress, Future[Done]]
```

Merge typed streams with the library's own combinators. Such a stream observes the run, through
`AgentRun.subscribe`: it replays the run's durable events from its start, then follows it live, and
misses live events sent before it started. It ends with the run; it does not raise the run's own
error (await the run for that), and stopping it early cancels its subscription, never the run.
Handlers run on the stream, so a slow or throwing handler slows or fails the stream only.

## Java and Kotlin

The Java facade (`llm4s-java-api`) and the Kotlin API (`modules/kotlin-api`) stream a turn the same
way, with the same buffer and the same rules: a slow consumer loses live events and gets one
`StreamEvent.LiveGap(n)`, never cancels the run; a run that ends without a terminal event still
ends the stream with the run's error; and cancelling the stream cancels the run and returns once it
has ended, so the thread can be recovered at once. Both take the thread id as a `String`, as fs2 and
ZIO take a `ThreadId`; `streamResume` and `streamRecover` exist on both. To read what a suspended
turn waits for (`result.status().pending()`, or `JAgent.pending` and `AgentKt.pending`), or to resume or recover without a stream, see
[Suspended turns from Java and Kotlin](runs-and-results#suspended-turns-from-java-and-kotlin).

**Java.** `JAgent.stream(threadId, query, listener)` returns an `LlmResult<AgentStream>` at once - a
failed result for a refused start, and the listener hears nothing. An `AgentStreamListener` gets
each event through `onEvent`, then exactly one of `onComplete(JAgentResult)` or
`onError(LlmException)`, all on the stream's own thread. Only `onEvent` is abstract, so a lambda is
a listener; `StreamEvents.decode` reads an event as an `Optional`:

```java
// streaming = true: the agent's model calls stream, so the turn carries text deltas
JAgent agent = Llm4s.createAgent(client, ToolRegistry.empty(), true);
LlmResult<AgentStream> started = agent.stream(threadId, "Explain monads", event -> {
    StreamEvents.decode(AgentEvents.TextDelta(), event).ifPresent(d -> System.out.print(d.text()));
    if (event instanceof StreamEvent.LiveGap) System.out.print("[...]");
});
LlmResult<JAgentResult> result = started.get().await();   // or started.get().cancel()
```

`AgentStream.await()` returns once the listener has returned from its last call, with the same
outcome. `cancel()` cancels the turn and returns once it has ended, or after 5 seconds with a WARN if it
has not (see [Threading and cancellation](../java-threading-and-cancellation)); the listener receives at most
the event already being delivered, then `onError` with the cancellation - or `onComplete`, when the
turn had already ended; an interrupt of the thread calling `cancel()` does not cut that wait short,
and is kept. A listener that throws from `onEvent` - or sets its own thread's interrupt flag -
cancels the turn, and `onError` receives what it threw, or a `CancelledError`. `Llm4s.createAgent(client)` and `createAgent(client, tools)` build an agent
that calls the model's `complete`, so its stream carries no text deltas; pass `streaming = true`
for them, or `streaming(true)` to `Llm4s.agentBuilder`, which also sets a system prompt, guardrails and a context
window. `Llm4s.wrapAgent(agent)` takes an agent built with `Agent.builder`, for other middleware or a runtime. `streamResume` takes a `List<Answer>`, built with `Answer.approve(id)`,
`reject(id, reason)`, `edit(id, argumentsJson)` or `reply(id, json)`. The Java sample in
`modules/samples/gradle-java` streams a turn's text.

**Kotlin.** `AgentKt.stream(threadId, query)` is a cold `Flow<AgentStreamItem>`: each collection
runs the turn, emitting `AgentStreamItem.Event(event)` for each event, then
`AgentStreamItem.Done(result)`, a `JAgentResult`. A refused start or a failed run throws `LLMException`. Cancelling
the collection - its scope, `take(n)`, `withTimeout` - cancels the turn; starting and cancelling it
run on `Dispatchers.IO`. A turn cancelled by anything but the collection fails it with
`LLMException`, as in fs2 and ZIO. So does a delivery that dies of a fatal error (an
`OutOfMemoryError`, a `LinkageError`): the Java listener then hears no terminal callback, and the flow -
or `run`, `continueConversation`, `resume` or `recover` - ends with the facade's report of it instead of
suspending. An agent from the [`agent { ... }` block](../java#an-agent-block) streams text deltas when the block
calls `streaming()`.

```kotlin
val agent = Llm4s.createAgent(client, ToolRegistry.empty(), streaming = true)
agent.stream(threadId, "Explain monads").collect { item ->
    when (item) {
        is AgentStreamItem.Event -> StreamEvents.decode(AgentEvents.TextDelta(), item.event).ifPresent { print(it.text()) }
        is AgentStreamItem.Done  -> println("\n${item.result.status().kind()}")
    }
}
```

The flow's channel holds 64 items; past that, the stream's 256-event buffer fills and live events
are dropped.

## Your own graphs

The same machinery serves graphs that are not agents. An `EventType[A]` names a payload once:

```scala
val Checked = EventType[Checked]("myapp.checked", 1)   // name matches [a-z0-9_.]{1,64}

Checked.emit(context, value)       // durable: stored with the task's commit
Checked.progress(context, value)   // live: sent now, never stored

listener { case Checked(v) => ... } // None for another name, version or an undecodable payload
```

`RunContext.progress(name, version, payload)` is the untyped form. A tool emits through its
context's run: `Checked.progress(context.run, value)`.

Progress is sent only while the task's run holds the thread. A node that keeps its `RunContext`, or
a thread of its own, past the end of its run sends nothing: once the run has released the thread, or
found its claim lost, `progress` is a no-op, so it never reaches a later run's subscribers.

### Typed handlers

`EventHandlers` packages typed handlers with their event types, so a selection of mixed types is a
value, and each handler gets its own payload type:

```scala
val handlers = EventHandlers
  .on(AgentEvents.TextDelta)(d => print(d.text))
  .on(Checked)(c => println(s"checked ${c.path}"))
  .otherwise {
    case StreamEvent.LiveGap(n) => println(s"[$n live events lost]")
    case _                      => ()
  }

agent.stream(threadId, query)(handlers)   // also run.subscribe()(handlers), runtime.subscribe(...)(handlers)
```

An event is looked up once by name and version and its payload decoded once. Events no handler
takes - kernel events, `LiveGap`, `Disconnected`, other names or versions, a payload that does not
decode - go to `otherwise`, or are skipped without it. A second `on` for the same name and version
replaces the first. `handlers.dispatch(event)` returns a handler's result, for use in your own code.

Live events are at least once across recovery: a tool that `recover` runs again sends its progress
again, to the recovered run's stream. Durable events are not repeated in the log - a failed attempt's
are discarded with its task - but a handler with an effect of its own should key it by something
stable carried in the payload, such as the tool call's `IdempotencyKey`, never by run id.

## Limits

- **Kernel failure messages.** `TaskFailed` and `RunFailed` store an error message. A guardrail
  block's names only the guardrail. Any other error's message is stored as it is: if a provider's
  error, a middleware's `Left` or a custom node's `Block` quotes content, that text reaches the log
  through the kernel event, not through an `agent.*` event. The events that begin a run
  (`graph.run_started` and those of a `recover` or `resume`) also record the run's `tenantId` and
  `principal`: identifiers, not message content, but personal data if you put a person's name there.
- **Checkpoints hold content.** The content rule is about events: a thread's state is its messages.
  A run's outcome is on its closing checkpoint, so that the turn's status can be rebuilt from the
  thread (a parent agent reads a delegated child's refusal this way). A blocked run's is
  `RunOutcome.Blocked(guardrail)`, the name only: a status rebuilt from it has no reason. A failed
  run's holds its error's message and an invalid typed answer's its schema errors, which
  `EncryptingCheckpointer` seals.
- **A `beforeAgent` hook does not keep the submitted query out of the store; `admit` does.** A turn's
  first checkpoint holds its query, and `beforeAgent` runs after that checkpoint is committed: what the
  hook returns is what joins the conversation, but the query it was given stays in checkpoint history
  until it is pruned. To keep text out of the store, rewrite or refuse it in `admit`, which runs before
  the turn is stored and is where input guardrails run; see [Admission](middleware#admission). To protect
  what is stored, wrap the store in `EncryptingCheckpointer` (see [durable checkpointers](durable-checkpointers)).
- **Live events are not replayed**, and a late `subscribe` misses earlier ones. A subscription
  receives every live event sent after `subscribe` returns, so `GraphRuntime.subscribe` followed by
  `start` sees all of the run's - unless more arrive than its `capacity` holds, while it replays or
  before its listener drains them: those are dropped and reported as a `LiveGap` with their count.
- **Live events stay in their runtime without a relay.** A subscription receives another runtime's durable events, but
  its live ones only through a `LiveRelay` ([above](#live-events-across-runtimes)). With a polled store, such as SQLite,
  another runtime's commits arrive up to `WatchPolicy.pollInterval` after they land, and a relayed run's live events
  wait for them. `InMemoryLiveRelay` connects runtimes of one process, and `PostgresLiveRelay` those that share a database.
- **A relayed run's last events can be lost** without a gap when the frame that carries them never arrives: nothing
  comes after it to count them. (One that finds the queue of a slow subscription full, `inbox_full`, is counted: a
  `LiveGap` comes before the run's terminal event, unless another runtime has taken the run over since.) A subscription
  holds a run's terminal event for them only once it has some of the run's live events, so it can get the terminal
  event first and lose them (counted as `hold_expired`): when a run's live events all come in its last step, when a
  subscription joins in that step, and when its replay reaches the run's end before it has taken any of them. In that
  last case it loses all of the run's live events, even if it was made before the run began. The answer is in the run's
  result and the thread.

See also the [observability guide](../observability/), the
[migration note](../../reference/migration.html), and
[Typed Agent Runtime §4.14](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.14-stage-1-slice-3-events-and-tracing.md).
