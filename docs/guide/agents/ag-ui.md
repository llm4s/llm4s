---
layout: page
title: AG-UI front ends
description: "Drive an LLM4S agent from an AG-UI front end such as CopilotKit: stream a turn as AG-UI events, answer approvals, and follow queued runs."
search_title: "AG-UI for Scala agents: CopilotKit and @ag-ui/client"
nav_order: 17
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent-agui
since: 1.1.0
---

# AG-UI front ends
{: .no_toc }

Let a front end that speaks [AG-UI](https://docs.ag-ui.com) drive an llm4s agent: send a message, watch the answer
and tool calls stream, and answer approvals, with no llm4s-specific client code.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental.** `llm4s-agent-agui` is an Experimental module: it follows the AG-UI protocol, which still moves
> often, so its API can change in a minor release, with a migration note. The design is
> [`2026-12-01-agui-protocol-design.md`](https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-01-agui-protocol-design.md)
> and [RFC 0012](../../rfcs/0012-agui-protocol); the issue is [#2451](https://github.com/llm4s/llm4s/issues/2451).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## What you get

`llm4s-agent-agui` turns an agent's turn into AG-UI 1.0 events and writes them as Server-Sent Events. It opens no
socket and depends on no HTTP library: your server reads the request, calls one function, and writes each event to
its response.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-agent-agui" % llm4sVersion // same version as llm4s-agent
```

A turn becomes `RUN_STARTED`, then text, reasoning and tool-call events as they happen, then a `MESSAGES_SNAPSHOT` of
the thread and exactly one `RUN_FINISHED` or `RUN_ERROR`. A blocked answer is never streamed: llm4s holds a guarded
answer until its output guardrails pass it.

There are two ways to serve a request:

| | `AguiRun.stream` | `AguiRun.follow` |
|---|---|---|
| Where the run executes | in the process that holds the connection | wherever a queue worker takes it |
| Input | the client's `RunAgentInput` | a queue entry you submitted |
| Text and tool-call events | yes, as they happen | as they happen with a [live relay](#text-as-it-is-written), otherwise no: they are never stored |
| Ends with | the closing snapshot and terminal event | the same, read from the stored run |

## Serve a turn in your process

Parse the body, check the caller may use the thread, then stream:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.agui.*
import org.llm4s.agent.graph.{ Principal, TenantId }

import java.io.OutputStream
import java.nio.charset.StandardCharsets

/** One AG-UI request. `Left` is a 400; after `Right` the response is `text/event-stream`. */
def serve(
  agent: Agent,
  tenant: TenantId,
  user: Principal,
  owns: String => Boolean,
  body: String,
  out: OutputStream
): Either[String, Unit] =
  AguiInput.parse(body) match
    case Left(error) => Left(error.message)
    case Right(input) if !owns(input.threadId.value) => Left("not your thread")
    case Right(input) =>
      val options = AguiOptions.default.withOnIncomplete(AguiIncomplete.Abandon)
      AguiRun.stream(agent, input, AguiScope.Tenant(tenant, user), options) { event =>
        out.write(AguiSse.frame(event).getBytes(StandardCharsets.UTF_8))
        out.flush()
      }
      Right(())
```

`AguiRun.stream` returns once the terminal event is written. A write that throws means the client left: the run is
cancelled and its thread freed.

{: .warning }
> **The server picks the tenant and checks ownership.** `AguiScope` has no default: name a tenant, or
> `AguiScope.Unscoped` for a server that has none. Nothing in the body chooses the tenant, the principal or the llm4s
> run id. llm4s refuses another tenant's thread, but it does not know which user within a tenant owns a thread: the
> `threadId` is the client's, so your server must check that the caller owns it before calling `AguiRun`.

Some more server duties:

- **Give writes a timeout.** `emit` must not block forever; a client that stops reading should make a write fail.
- **Find a client that left during a long tool call.** No event is due while a tool runs, so a dead connection is
  found only at the next write. Write an SSE comment (`: keep-alive`) on a timer and interrupt the request's thread when
  one fails: `AguiRun` then cancels the run as for a failed write. The same holds for `AguiRun.follow`: while an
  entry waits in the queue nothing is written, so without a keep-alive a client that left is never noticed until the
  entry runs. There an interrupt stops only the following, not the run.
- **Error messages stay on the server.** A failed run is `RUN_ERROR` `llm4s:failed` with the fixed text `the run
  failed`, because a stored error can quote content. `AguiOptions.withExposeErrors(true)` sends the real message.
- **Image, audio and document URLs** in a user message, or in the result of a browser tool (below), are passed to the provider as they are. A server that cannot
  trust its clients should filter them first.

## Approvals and questions

A run that suspends ends with `RUN_FINISHED` and `outcome: {type: "interrupt", interrupts: [...]}`, one interrupt per
pending approval, question or breakpoint ([Human Review](human-review)). The client answers with `resume` in its next
`RunAgentInput`, every pending interrupt and no other:

```json
{
  "threadId": "t1",
  "runId": "r2",
  "messages": [],
  "resume": [
    { "interruptId": "c1", "status": "resolved", "payload": { "approved": true } }
  ]
}
```

An approval takes `{approved: true}`, `{approved: true, editedArgs: {...}}` or `{approved: false, reason?: "..."}`.
A tool question takes the tool's answer as JSON. A tool that declares the schema of its answer
([agent tools](agent-tools#give-the-answer-a-schema)) has it sent as the interrupt's `responseSchema`, so the front end
can build a form; without one the client sees only the question, in `metadata.llm4s.question`. The resumed run sends the approved call's `TOOL_CALL_RESULT` against
its original id, never a second `TOOL_CALL_START`.

A client that reloads during a suspension has lost the interrupts. Input with no `resume` on a suspended thread
runs nothing and does not take the new message: it gets the same interrupts again, so the client can render and
answer them. This departs from the protocol's interrupt rule 4 on purpose; `AguiOptions.withStrictInterrupts(true)`
answers `RUN_ERROR` `llm4s:resume_required` instead.

For a moment after a `resume` starts, until its first checkpoint is committed, the thread still reads as suspended. A
client that reloads then gets the same interrupts again, though they were just answered. Answering them again is safe: a
second `resume` is `llm4s:thread_busy` until that commit and `llm4s:interrupt_not_pending` after it, also while the
approved call runs. If the commit lands while it is being checked, it can also be `llm4s:failed`. The first answer
stands.

## Tools that run in the browser

A front end can declare tools it runs itself in `RunAgentInput.tools`: a CopilotKit action, an `@ag-ui/client` tool.
They are ignored until you allow them twice, on the agent and on the request:

```scala
import org.llm4s.agent.{ Agent, AgentBuilder }
import org.llm4s.agent.agui.*
import org.llm4s.types.Result

def buildWithBrowserTools(builder: AgentBuilder): Result[Agent] = builder.withClientToolSupport().build()

val browserTools: AguiOptions =
  AguiOptions.default.withClientTools(ClientToolPolicy.strict.withAllow(Set("pick_color", "open_map")))
```

When the model calls one, the run ends `RUN_FINISHED` `success` with the call's id in `pendingToolCallIds`. The client
runs the tool and sends its next input with a `tool` message for that id, and the agent goes on with the result. The id is
llm4s's own, one per call, because some providers repeat theirs; the model still sees the id it gave.

{: .warning }
> **What a client declares goes to your model.** Names, descriptions and schemas reach the prompt without passing your
> input guardrails, on every model call. `withAllow` checks names only: a client can still send any description and schema
> under an allowed name. `ClientToolPolicy.strict` bounds how many and how large they are.

- **The client gets a call only when the server is done with it.** A call that an approval holds is an interrupt with
  the tool and its arguments in `metadata.llm4s`, not a tool call. Approved, it is sent with the approved arguments;
  rejected, or refused by a middleware, it is never sent.
- **Approvals beside it.** A run that waits on both ends with the `interrupt` outcome, and the calls' ids are in the
  event's `metadata.llm4s.pendingToolCallIds`. The client can send its results and its `resume` together or apart.
- **A new message while calls wait** runs after them, in the same request. The results that came with it are used, a
  call without one is answered with an error, the agent takes those, and then your user's message is the next turn. Both
  answers stream. A front end does this all the time: CopilotKit sends a tool's result with the next message when the
  tool threw or is marked `followUp: false`.
  `AguiOptions.withOnUnanswered(AguiUnanswered.Refuse)` refuses a message with a result missing instead, with `RUN_ERROR`
  `llm4s:client_result_missing`.
- **When the message was not taken**, a `CUSTOM` `llm4s.message_not_taken` event says so: the thread still waits after the
  results, on an approval or on another call, or the run that took them failed, was blocked or was cancelled, or the
  thread could not be read, or another run took it, before the message's turn. Send it again,
  with the next answers if the thread waits. Beside a `resume` with no tool result, a trailing user message is read as the
  list as it was.
- **A result that is too large**, or holds content llm4s does not, reaches the model as an error. `maxResultBytes` is
  checked once the request has been read and parsed, so give your route its own limit on the request body too.
- **A reload** gets the waiting calls again, with nothing run.
- **A result sent twice** is taken once, also when the request is retried after the agent has gone on to another call. When
  nothing waits for it any more, input that brings only that result is `RUN_ERROR` `llm4s:no_user_message`. A thread you
  delete and make again under the same id starts its call ids over, so give it a new id.
- **Names and schemas.** A tool named like one of the agent's own, or with a schema keyword llm4s cannot check (`oneOf`,
  `$ref`), is refused with `llm4s:invalid_client_tool`. `withLenientSchemas(true)` keeps such a keyword unchecked.
- **Not for queued runs.** A queued run has no client to offer tools for, and neither has a subagent.

## State

No state is sent unless you choose a view: `AguiOptions.withStateView(AguiStateView.keys("todos"))` sends the named
state keys as `STATE_SNAPSHOT`, then `STATE_DELTA` patches as the run commits. `RunAgentInput.state` is ignored:
state flows from server to client only.

{: .important }
> **An interrupt resets the client's state.** The protocol needs a `STATE_SNAPSHOT` before an interrupt ending. With
> no view that snapshot is `{}`, and a snapshot replaces whatever state the client holds, local state included. Keep
> client-only state out of the agent's AG-UI state, or set a view, whose value is sent there instead.

## Runs cut off, and new messages after them

A client that leaves mid-run leaves the thread's run incomplete. `AguiOptions.onIncomplete` decides what the next
input does: `Refuse` (the default) answers `RUN_ERROR` `llm4s:incomplete_run`, so your application can still
`recover` the thread; `Abandon` closes the cut-off run and runs the new turn, so a reload just works. A run stopped
before its answer passed the output guardrails is recovered first instead, so the guardrails run again.

While a run still holds the thread, input on the instance running it is `llm4s:thread_busy`, and the client tries
again. Another instance reads the thread before it checks who holds it, so under `Refuse` it answers
`llm4s:incomplete_run` for a live run too. `recover` is safe to call then: it fails with `ThreadBusy` while a run holds
the thread, which a crashed one does until its claim lapses, and otherwise continues the cut-off run. `Abandon` never
closes a run that holds the thread: the input is `llm4s:thread_busy` on every instance.

`Abandon` on threads a run queue also runs has a cost. If a worker dies mid-run and an AG-UI input arrives after its
claim lapses but before another worker takes the entry, that run is abandoned, and the entry closes
`Failed(Abandoned)` where the queue would have recovered it (`Agent.abandon`'s Scaladoc). Use `Refuse` there if that
matters to you.

## Follow a queued run

A run submitted to the run queue ([Running agents on several machines](multiple-machines)) executes on whichever
worker takes it, so no load balancer can send the client there. `AguiRun.follow` follows its queue entry from any
instance over the same store:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.agui.*
import org.llm4s.agent.service.{ EntryId, RunSubmitter }
import org.llm4s.types.Result

def followQueued(
  agent: Agent,
  submitter: RunSubmitter,
  entry: EntryId,
  scope: AguiScope,
  emit: AguiEvent => Unit
): Result[Unit] =
  AguiRun.follow(agent, submitter, entry, scope)(emit)
```

Without a relay it reads the stored events alone, so it has no text, reasoning or tool-call events (but for calls that
wait on the client's own tools): `RUN_STARTED`, `CUSTOM` and state events, then the closing `MESSAGES_SNAPSHOT`, which has the answer, and the terminal event. The run belongs to the
queue: a client that leaves stops the following, never the run. `runId` in its events is the entry id. `Left` means the
entry is unknown or another tenant's, and nothing was written.

A thread's event log can lose its start: `Checkpointer.prune` under a `RetentionPolicy`, or `compactEvents`, raises
its replay floor. `follow` then goes on from the floor, before the client connects or while it follows. What a client
gets depends on what was pruned:

- **Events only** (the entry's closing checkpoint is kept): the skipped events send nothing, not even a gap
  marker, so the client sees fewer `CUSTOM` and state events. The closing `MESSAGES_SNAPSHOT` and the terminal event
  come from the entry's outcome and closing checkpoint, so they are what the whole log would give.
- **The closing checkpoint too** (a newer turn kept the thread going and `maxCheckpoints` or `maxAge` removed it): a
  completed entry ends `RUN_FINISHED` `success` with no `result` and no `MESSAGES_SNAPSHOT`, because the answer can
  no longer be read and an empty snapshot would clear the client's list. A suspended entry ends `RUN_ERROR`
  `llm4s:history_pruned` (`the run's history was pruned`): its interrupts cannot be offered without the checkpoint,
  and the run did not fail. A failed entry is `RUN_ERROR` as it would be anyway.
- **The entry's own terminal event**: a timed-out run, known only from that event, is reported as `llm4s:failed`
  rather than `llm4s:timed_out`.

A suspended entry whose thread a later turn has since resumed, with nothing pruned, ends `RUN_ERROR`
`llm4s:superseded` (`a later turn answered some or all of its interrupts`), and the run did not fail. Follow the later
turn for what happened next. A state update that keeps the interrupts does not count: they are still offered. If the
thread cannot be read to check, the entry ends `llm4s:failed`.

A partial resume by a non-AG-UI caller (`Agent.resume` answering some of the interrupts) reads as superseded, though
the rest are still pending. AG-UI's own resume refuses partial answers.

Unlike `GET /runs/{entryId}/events`, `follow` takes no start position: it always starts at the thread's beginning or
the floor, whichever is later.

### Text as it is written

Give the worker's runtime and the following agent's the same `LiveRelay`
([live events across runtimes](streaming#live-events-across-runtimes)), and `follow` sends the run's text, reasoning and
tool calls while it runs, wherever that is. Between machines that share a PostgreSQL store it is a
[`PostgresLiveRelay`](streaming#a-relay-over-postgresql). There is nothing to change in the call to `follow`; the
worker's agent must stream (`AgentBuilder.withStreaming`), as one that does not has no text to send before its answer.

- **The closing is the same.** `MESSAGES_SNAPSHOT` has the whole answer and is read from the store, so a relay that is
  down or loses events costs live detail, never the answer.
- **What was missed is told**: a `CUSTOM` `llm4s.live_gap` with the number of events, for those a relay lost and those
  another process sent before the client connected; what this process's own worker sent before is not counted. One with
  `lagging: true` and no number says that the client fell too far behind, or that reading the run failed. Following
  goes on from where it was, trying again `AguiOptions.maxResubscribes` times (3), and after that without live detail. A number that comes
  after it can count events the client had already. It ends the message that is open, so the text after it comes as another message
  until the closing snapshot. The next live event is what shows it: a client that connects so late that the run ends
  before one arrives gets the closing alone.
- **With a state view, one text can come as two messages.** Each commit closes the message that is open, and a relayed
  event can arrive after a commit that was made after it. Its text then starts a second message, behind the state. No
  text is lost, and the closing snapshot has it as one.
- **A run done again starts its text again.** When a worker dies part-way, another goes on from the last checkpoint and
  makes the unfinished model call once more. A `CUSTOM` `llm4s.attempt_discarded` names the message to drop
  (`messageId`), as for a model call that is retried within a run.
- **The end can wait** for the run's last events, `RelaySettings.holdFor` (2 seconds) at most when they do not come.

## Try it: the example service

`modules/deploy-service` serves both on top of its run queue and worker:

- `POST /agui/threads/{threadId}`: a `RunAgentInput` whose `threadId` is the path's, run in-process with
  `Abandon`; `400` for a body that is not one, `413` for one longer than `maxBodyBytes` (10 MiB by default).
- `GET /agui/runs/{entryId}`: a run queued through `POST /threads/{threadId}/runs`, followed; `404` for an id
  never issued, `410` for an entry reclaimed or another tenant's, as the run queue answers both.

`LLM4S_SERVICE_RELAY` turns on the relay between its instances (`llm4s.deploy-service.relay.mode`), so the second route
brings a queued run's text as it is written: `sealed`, with the same `LLM4S_SERVICE_RELAY_KEY` for every instance
(`openssl rand -base64 32`), or `plaintext`. It needs the `postgres` store, or `memory` for a single instance.

`X-Tenant-Id` names the tenant. It is **not authentication**, and the example checks no ownership within a tenant:
it shows the wiring, not a production server. Every response sends a keep-alive comment (`agui.keepAlive`, 15
seconds), which finds a client that left, and the server has a 30-second write timeout. Undertow ends a connection
at the first write after a silence longer than that, not only on a write that blocks, so the service refuses an
`agui.keepAlive`, `a2a.keepAlive` or `events.wait` above half of it (15 seconds): a keep-alive comes after a wait, a
store read and a write.

```bash
sbt deployService/run    # the demo model needs no provider or key; LLM4S_SERVICE_APPROVAL=true asks before each tool call

curl -N -X POST localhost:8080/agui/threads/t1 -H 'Content-Type: application/json' \
  -d '{"threadId": "t1", "runId": "r1", "messages": [{"id": "m1", "role": "user", "content": "hello"}]}'
```

An `@ag-ui/client` `HttpAgent` pointed at `http://localhost:8080/agui/threads/<threadId>` works the same way.

The route offers the tools a request declares, under `ClientToolPolicy.strict`. The demo model calls the first one with
the least its schema takes. It fills in types, `enum` and `minimum` only: a schema that asks more of a required value (a
union, a length, another bound) has its call refused, and the answer says why. Declare one, and the run ends with its call
in `pendingToolCallIds`:

```bash
curl -N -X POST localhost:8080/agui/threads/t2 -H 'Content-Type: application/json' -d '{
  "threadId": "t2", "runId": "r1",
  "messages": [{"id": "m1", "role": "user", "content": "paint it"}],
  "tools": [{"name": "pick_color", "description": "Lets the user pick a colour", "parameters": {
    "type": "object", "properties": {"current": {"type": "string"}}, "required": ["current"]}}]}'
```

Then be the browser: send what the tool returned, for the id you got.

```bash
CALL=call_...    # the id in pendingToolCallIds
curl -N -X POST localhost:8080/agui/threads/t2 -H 'Content-Type: application/json' -d '{
  "threadId": "t2", "runId": "r2",
  "messages": [{"id": "m2", "role": "tool", "toolCallId": "'$CALL'", "content": "blue"}]}'
```

The answer is `Echo: paint it (pick_color: blue)`. With `LLM4S_SERVICE_APPROVAL=true` the first request ends on an
approval instead, and the call comes once you approve it.

With CopilotKit, declare the tool as you always do. This is the whole client, checked with `@copilotkit/core` 1.93.1. It
runs in Node. A web page needs a proxy on its own origin, such as a CopilotRuntime, as the service sends no CORS headers:

```ts
import { HttpAgent } from "@ag-ui/client";
import { CopilotKitCore } from "@copilotkit/core";
import { z } from "zod";

const agent = new HttpAgent({ url: "http://localhost:8080/agui/threads/t3", threadId: "t3", agentId: "default" });
const core = new CopilotKitCore({
  agents__unsafe_dev_only: { default: agent }, // production goes through a CopilotRuntime
  tools: [{
    name: "pick_color",
    description: "Lets the user pick a colour",
    parameters: z.object({ current: z.string() }),
    handler: async ({ current }) => "blue",
  }],
});
agent.addMessage({ id: crypto.randomUUID(), role: "user", content: "paint it" });
await core.runAgent({ agent }); // runs the handler, sends its result, and ends with the answer
```

## Limits

- **`context` and `forwardedProps`** are ignored and counted (`llm4s.agui.ignored`), and so is `tools` until you allow it
  (above).
- **A user message has no such id.** An input whose last message is the user's is a new turn, also when it is a retry of
  one that got through, and browser calls that wait then are answered with an error, as above. Do not retry one blindly.
- **A server tool's call id starts once per request.** With a provider that repeats ids, a server call in the message's
  turn that has the id of one in the results' turn gets its `TOOL_CALL_RESULT` but no second `TOOL_CALL_START`, as two
  such calls in one run do. The closing `MESSAGES_SNAPSHOT` lists both.
- **A middleware question has no answer schema** in its interrupt; a tool question has the one its tool declares (above).
- **No reconnect to a running turn**: AG-UI defines none. A reload during a suspension is covered (above); a reload
  while a turn runs gets `llm4s:thread_busy` until it ends, or `llm4s:incomplete_run` on another instance under
  `Refuse`, except just after a `resume` starts (above).
- **A followed run's `RUN_FINISHED` has no `usage`.**
- **SSE only**: no protobuf transport.

Metrics, with `AguiOptions.withMetrics`: `llm4s.agui.runs` (by outcome), `llm4s.agui.errors` (by code),
`llm4s.agui.ignored` (by field) and `llm4s.agui.client.tools` (by outcome), labelled by agent, never by thread, run or
tool.
