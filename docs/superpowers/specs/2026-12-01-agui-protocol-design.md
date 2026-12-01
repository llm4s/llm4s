# AG-UI protocol support: a mapping module over `StreamEvent`, sliced

Issue #2451. Deferred by Stage 5's Decision 11 (`2026-10-20-stage-5-production-design.md`), whose Decision 2 puts
the HTTP server product in a separate project. Nothing here is built yet: this document settles the issue's three
open questions (placement, event mapping, content) and slices the work.

## Open questions for the maintainer

Each has a recommendation, and the rest of the document assumes it. None could be settled from the code alone.

1. **Live content needs the run in the process that holds the connection.** Live events never cross runtimes
   (`docs/guide/agents/streaming.md`, "Subscriptions across runtimes"), and the example service's SSE endpoint reads
   only durable events through `RunSubmitter.follow` (`AgentRoutes.scala:48-68`, `:138-149`). Recommended: an AG-UI
   request runs the agent in the receiving process (`Agent.stream` / `Agent.streamResume`), which is the shape the
   protocol assumes (one `POST`, one streamed answer). A run that goes through the queue can still be followed, at
   durable fidelity only: lifecycle, a messages snapshot at its end, no text deltas. The alternative, a cross-instance
   relay of live events (a broker, or PostgreSQL `LISTEN`), is a runtime feature and would need its own issue.
2. **How an interrupt is signalled.** Recommended: the 1.0 way only, `RUN_FINISHED` with
   `outcome: {type: "interrupt", interrupts: [...]}`, answered by `RunAgentInput.resume`. The LangGraph adapter
   still defaults to a legacy `CUSTOM` event named `on_interrupt` plus a bare `RUN_FINISHED`, with the outcome
   opt-in (`ag_ui_langgraph/agent.py`, `enable_legacy_on_interrupt_event=True`, `emit_interrupt_outcome=False`), so
   older clients may expect the legacy event. Its payload shape is not in the protocol docs; adding it later is an
   option on the mapper, not a design change.
3. **The thread, not the client, owns the history.** An AG-UI client sends the whole conversation on every run.
   Recommended: on a thread with history, only the trailing user message is taken and the rest is ignored; on a new
   thread, the earlier messages seed it (`Agent.stream`'s `history`). The alternative, replacing the thread's history
   with the client's, lets a client forge assistant and tool messages and bring back a turn a guardrail removed.
4. **Frontend tools** (`RunAgentInput.tools`, run by the client). Recommended: ignored in these slices and counted
   (`llm4s.agui.ignored{field="tools"}`); a later issue can map them onto a tool whose call suspends and whose answer
   is the client's result. Refusing them instead would break clients that always send their tool list.

## Intent

Let a front end that speaks AG-UI (CopilotKit or any `@ag-ui/client`) drive an llm4s agent: send a message, watch
text, reasoning and tool calls stream, see the run's messages and an application-chosen view of its state, and answer
approvals and questions, all through AG-UI events and `RunAgentInput`, with no llm4s-specific client code.

### Goals

1. Every event the mapper writes validates against the AG-UI 1.0 schema and follows its ordering rules.
2. Approvals, tool questions, middleware questions and breakpoints reach the client as 1.0 interrupts, and a
   `resume` answers them through `Agent.resume`.
3. The content rule holds: no durable event gains content, and nothing the mapper writes is stored.
4. `llm4s-agent` gains no HTTP dependency and no AG-UI type; the new module depends on `llm4s-agent` only.
5. The mapping is pure (a value in, events out), so it is tested without a server, a model or a clock.

### Non-goals

- **The HTTP server product**: routes, authentication, CORS, rate limits. The server project (Stage 5 Decision 2).
  This repository ships the mapping, the input decoding and an example route.
- **Writing client state into the thread.** `RunAgentInput.state` is ignored; state flows server to client only.
- **Frontend tools, `context`, and the protobuf transport** (`application/vnd.ag-ui.event+proto`). SSE only.
- **Subagent events** (`SUBAGENT_STARTED` and siblings). Delegated interrupts are listed flat (decision 4).
- **Reconnecting to a run in progress.** AG-UI defines none (open item P3 below).

### Anti-goals

- A durable event, a log line or a metric label that carries content because AG-UI wanted it.
- A text delta for an answer an output guardrail later blocks.
- An AG-UI type in a public signature of `llm4s-agent`.

## The protocol as read (2026-12-01)

Read from the AG-UI repository at tag `release/2026-12-01`: the generated schema types
(`sdks/typescript/packages/core/src/generated/types.ts`, from `https://ag-ui.com/spec/1.0/schema.json`,
`PROTOCOL_VERSION = "1.0"`, `@ag-ui/core` 1.0.5), the SSE encoder (`packages/encoder/src/encoder.ts`), and the pages
`docs.ag-ui.com/concepts/events`, `/concepts/interrupts` and `/sdk/js/core/types`. What this design relies on:

- **Transport**: `POST` with a `RunAgentInput` body; the answer is `text/event-stream`, each event one
  `data: <json>\n\n` frame, with no `event:` or `id:` line (`EventEncoder.encodeSSE`).
- **`RunAgentInput`**: `threadId`, `runId`, `messages` required; `protocolVersion`, `parentRunId`, `state`, `tools`,
  `context`, `forwardedProps`, `resume` optional. `ResumeEntry` is `interruptId`, `status` (`resolved` |
  `cancelled`), `payload?`, `metadata?`.
- **Events used**: `RUN_STARTED` (`threadId`, `runId`, `protocolVersion?`), `RUN_FINISHED` (`threadId`, `runId`,
  `result?`, `outcome?`, `usage?`), `RUN_ERROR` (`message`, `code?`), `TEXT_MESSAGE_START` / `_CONTENT` (non-empty
  `delta`) / `_END`, `REASONING_START`, `REASONING_MESSAGE_START` / `_CONTENT` / `_END`, `REASONING_END`,
  `TOOL_CALL_START` (`toolCallId`, `toolCallName`, `parentMessageId?`), `TOOL_CALL_ARGS` (`delta`, may be empty),
  `TOOL_CALL_END`, `TOOL_CALL_RESULT` (`messageId`, `toolCallId`, `content`, `role?`), `STATE_SNAPSHOT`,
  `STATE_DELTA` (RFC 6902 patch), `MESSAGES_SNAPSHOT`, `CUSTOM` (`name`, `value`), `RAW` (`event`, `source?`).
- **Outcomes**: `success` (with `pendingToolCallIds?`), `interrupt` (`interrupts`, at least one), `cancelled`.
  `Interrupt` is `id`, `reason` (open string; documented values `tool_call`, `input_required`, `confirmation`;
  custom ones namespaced `<framework>:<name>`), `message?`, `toolCallId?`, `responseSchema?`, `expiresAt?`,
  `metadata?`.
- **Resume rules** (interrupts page): a resume must address every open interrupt, else `RUN_ERROR`; input on a thread
  with open interrupts and no `resume` is a `RUN_ERROR`; a replayed resume must be safe.

Where the sources disagree or are silent (P1 to P3 are checked again in slice U1 against the release then current):

- **P1.** The events page lists `RUN_FINISHED` as `outcome?`, `result?` only; the JS events page lists `threadId`,
  `runId`, `result?`, `usage?` and no `outcome`. The generated schema has all five; this design follows the schema.
- **P2.** `TEXT_MESSAGE_CHUNK` and `TOOL_CALL_CHUNK` are in the schema's enum but not in the JS events page's. The
  mapper never sends chunk events, so either reading is safe.
- **P3.** Nothing says how a client rejoins a run after its connection drops; the SSE frames carry no `id`.

## What exists today (checked against the code, 2026-12-01)

- **`StreamEvent`** (`graph/RunEvent.scala:372`): `Durable(EventRecord)`, `Live(LiveEvent)`, `LiveGap(dropped)`,
  `Nested(child, event)`, `Disconnected(lastSeq, reason)`. `LiveEvent` (`:412`) has `runId`, `taskId`, `nodeId`,
  `name`, `version`, `payload`; `EventRecord` (`:274`) has `seq`, `runId`, `checkpointId: Option[String]`,
  `taskId`, `event: RunEvent`. All in `llm4s-agent`; paths below are under
  `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.
- **Agent events** (`events/AgentEvents.scala:18-37`): durable, no content: `ModelCallCompleted`, `ToolExecuted`,
  `HandedOff`, `GuardrailBlocked`. Live, with content: `ModelCallStarted(agent, attempt)`, `TextDelta(attempt,
  text)`, `ThinkingDelta(attempt, text)`, `ToolCallStarted(toolCallId, tool, arguments)` (sent after the arguments
  validate, `events/AgentEventPayloads.scala:307-309`), `ToolCallResult(toolCallId, content, isError)` (`:322`).
- **Kernel events** (`graph/RunEvent.scala:23-63`): `RunStarted`, `RunResumed`, `CheckpointCommitted(superstep)`,
  `RunCompleted`, `RunSuspended(interrupts)` (ids only), `RunFailed`, `RunCancelled`, `RunTimedOut`, `Custom(name,
  version, payload)` and others.
- **Streaming a turn**: `Agent.stream(threadId, query, config, history, nested)(listener)` (`Agent.scala:412`),
  `Agent.streamResume(threadId, answers, config, nested)` (`:425`); `AgentRun.subscribe` (`AgentRun.scala:112`);
  `AgentRun.await` gives the `AgentResult`. A higher `attempt` in one task discards the text sent so far for it.
- **Guarded answers**: with an output guardrail, the answer's text is held and sent once as one `TextDelta` after
  the guardrails pass it; a blocked answer sends none (`streaming.md`, "Guarded answers").
- **Suspension** (`AgentResult.scala:114`): `approvals` (`ApprovalRequest`: `call`, `reason`, `source`,
  `toolloop/ToolLoop.scala:70`), `questions` (`ToolQuestionRequest`: `call`, `question: ujson.Value`, `:170`),
  `middlewareQuestions`, `breakpoints`, `delegated` (composite ids `p~c`, `delegation/DelegatedSuspension.scala:75`).
- **Answers**: `Agent.resume(threadId, answers: Map[InterruptId, ujson.Value])` (`Agent.scala:323`); an approval's
  answer is `writeJs(ApprovalDecision)` (`Approve` | `Edit(arguments)` | `Reject(reason)`, `ToolLoop.scala:104`), a
  question's is its value, a breakpoint's `ujson.Null` (`AgentResult.scala:186-209`). Partial resume is allowed;
  unknown ids are `GraphError.InvalidResume`. `Agent.abandon(threadId, reason)` closes a suspended turn (`:295`).
- **No public read of a thread's pending interrupts.** `Agent.delegatedPending` and
  `GraphRuntime.suspendedResult` (`GraphRuntime.scala:925`) are private; a suspension is only seen in the
  `AgentResult` of the run that suspended.
- **Messages carry no id.** `UserMessage`, `AssistantMessage`, `ToolMessage` (`core/.../model/Message.scala:349`,
  `:469`, `:625`) have no id field; an AG-UI message requires one.
- **State**: a checkpoint's `snapshot.state` maps key ids to versioned JSON, messages included (the example service
  reads `"messages"` from it, `AgentService.scala:95-116`); `GraphRuntime.checkpoint(threadId, id)` reads one
  (`GraphRuntime.scala:1604`). Checkpoints hold content; events do not (`streaming.md`, Limits).
- **Precedent for a bridge module**: `llm4s-effect` and `llm4s-zio` depend on `llm4s-agent` and wrap
  `AgentRun.subscribe` (`build.sbt:931-955`). `llm4s-agent` is frozen (`mimaFrozen("llm4s-agent")`, `:2540`).

## Placement

| What | Where |
|---|---|
| `Agent.pending` (a read of the pending `Suspension`) | `llm4s-agent`, `org.llm4s.agent`, `@Experimental` member |
| `AguiEvent`, `AguiInput`, `AguiMapper`, `AguiStateView`, `AguiRun`, `AguiSse`, `JsonPatch` | new `llm4s-agent-agui`, `org.llm4s.agent.agui`, Experimental tier |
| Example route `POST /agui/threads/{threadId}` | `modules/deploy-service` (unpublished) |
| HTTP transport for production, auth, CORS | the HTTP server project |

`llm4s-agent-agui` depends on `llm4s-agent` and nothing else (ujson arrives through it). Core changes: none.

## Decisions

### 1. A module of its own, transport-free; the route lives elsewhere

**Decision.** `llm4s-agent-agui` holds the protocol: the event model and its JSON, `RunAgentInput` decoding, the
mapping from `StreamEvent` and `AgentResult`, and `AguiSse.frame(event): String`. It writes strings and `ujson`
values to a callback; it opens no socket and depends on no HTTP library. A server (the example route, the server
project, an http4s or Pekko app) passes the frames to its own response stream.

**Reasoning.** AG-UI's repository tagged six releases between 2026-11-12 and 2026-12-01; a frozen module should not
move at that pace. A separate Experimental module can follow the protocol in minor releases, as the Beta and
Experimental tiers allow (`docs/reference/compatibility-policy.md`). Keeping HTTP out lets every server use it.

**Rejected.** *A package inside `llm4s-agent`*: ties the frozen module's release to the protocol's. *Only in the
server project*: the mapping is a library concern that every llm4s server would repeat, and it needs `llm4s-agent`'s
types, which the server project would then have to track. *A dependency on a web framework*: every server would carry
it.

### 2. Live events become content events; durable events stay structure

**Decision.** The mapper is a per-run state machine (open text message, open reasoning message, the tool calls seen).

| llm4s | AG-UI |
|---|---|
| (request accepted) | `RUN_STARTED` (`threadId`, `runId`, `protocolVersion: "1.0"`), then `STATE_SNAPSHOT` (decision 5) |
| Live `TextDelta(attempt, text)`, non-empty | `TEXT_MESSAGE_START` (`role: "assistant"`) once per task and attempt, then `TEXT_MESSAGE_CONTENT` |
| Live `ThinkingDelta` | `REASONING_START`, `REASONING_MESSAGE_START`, `REASONING_MESSAGE_CONTENT`, closed by `_END`s |
| Live `ToolCallStarted(id, tool, arguments)` | `TOOL_CALL_START` (`parentMessageId`: the task's open text message), one `TOOL_CALL_ARGS` with the arguments rendered as JSON, `TOOL_CALL_END` |
| Live `ToolCallResult(id, content, isError)` | `TOOL_CALL_RESULT` (`role: "tool"`, `messageId` decision 3); `isError` in `metadata` |
| Live `ToolCallResult` with no `ToolCallStarted` before it | `TOOL_CALL_START` (`toolCallName: "<unknown>"`), empty `TOOL_CALL_ARGS`, `TOOL_CALL_END`, then the result |
| Live `ModelCallStarted` with a higher `attempt` in a task | `TEXT_MESSAGE_END` for the old attempt, then `CUSTOM` `llm4s.attempt_discarded` (`messageId`) |
| Any other live event (a node's `RunContext.progress`) | `CUSTOM` (`name`, `value`: the payload) |
| Durable `Custom(name, version, payload)` | `CUSTOM` (`name`, `value`: `{version, payload}`) |
| Durable `CheckpointCommitted` | `STATE_DELTA` when a state view is set and the view changed (decision 5) |
| Other durable events | nothing; with `AguiOptions.raw`, `RAW` (`source: "llm4s"`, `event`: the `EventRecord` JSON) |
| `LiveGap(dropped)` | `CUSTOM` `llm4s.live_gap` (`dropped`); the closing `MESSAGES_SNAPSHOT` repairs the text |
| `Nested(child, event)` | nothing (subscriptions are made with `nested = false`) |
| `Disconnected(_, Lagging)` or `ListenerFailed` | `RUN_ERROR` (`code: "llm4s:stream_lagging"`; the run itself goes on) |

Before any event of another kind the mapper closes the open text or reasoning message, so every sequence is
Start, Content, End with nothing interleaved. The terminal events come from `AgentRun.await`'s result, not from the
kernel's terminal event, because only the result carries the suspension and the answer (decision 4).

**Reasoning.** The live events already are the protocol's content events in all but name, and they are sent after
guardrails decide (`Guarded answers`), so a blocked answer is never streamed. Tool arguments arrive whole, after
validation, so a single `TOOL_CALL_ARGS` is exact; AG-UI allows one delta.

**Rejected.** *`TEXT_MESSAGE_CHUNK`*: P2 leaves it unclear whether every client accepts it, and explicit events cost
nothing. *`STEP_STARTED`/`STEP_FINISHED` per model call or task*: there is no live end of a step (the matching
`ModelCallCompleted` is durable and lands at the commit, after later live events), so the steps would overlap.
*Tool calls from the durable `ToolExecuted`*: it carries no arguments or result, and arrives after the live events.

### 3. Ids: derived, stable within a run, repaired by a snapshot

**Decision.** A live text message's id is `<runId>.<taskId>.<attempt>`, its reasoning `...r`, a tool result's
`<runId>.<toolCallId>.result`. `MESSAGES_SNAPSHOT` ids are `<threadId>.<index>` over the thread's message list,
and tool calls keep their own ids. A snapshot replaces the client's list, so the two schemes need not agree.

**Reasoning.** Core messages have no id, and giving them one changes stored JSON, which is a separate decision.
Positions are stable while the thread appends; when middleware rewrites history (a removed turn, summarisation), the
next snapshot replaces the list anyway.

**Rejected.** *Adding an id to core `Message`*: a stored-format change to a frozen type for one integration.

### 4. Suspensions are 1.0 interrupts; a resume is checked against the pending set

**Decision.** A run whose result is `AgentStatus.Suspended(s)` ends `MESSAGES_SNAPSHOT`, then `RUN_FINISHED` with
`outcome: {type: "interrupt"}`, one `Interrupt` per pending interrupt, `id` the `InterruptId` as it is:

| `Suspension` field | `reason` | `toolCallId` | `message` | `responseSchema` | `metadata.llm4s` |
|---|---|---|---|---|---|
| `approvals` | `tool_call` | the call's | the request's `reason` | `{decision: approve, reject (reason), edit (arguments)}` | tool name, arguments |
| `questions` | `input_required` | the call's | none | none | `question` (the tool's JSON) |
| `middlewareQuestions` | `llm4s:middleware_question` | none | none | none | the middleware id, `question` |
| `breakpoints` | `llm4s:breakpoint` | the call's, if any | none | none | node, phase |
| `delegated` | the child request's reason | the child call's | as above | as above | the child `ChildRef` |

A `RunAgentInput` with `resume` is answered with `Agent.streamResume`, after `Agent.pending` (new, slice U0) reads
the thread's `Suspension`: every pending id must be addressed and no other, else `RUN_ERROR`
(`llm4s:resume_incomplete`, `llm4s:interrupt_not_pending`); input with no `resume` on a suspended thread is
`RUN_ERROR` `llm4s:resume_required`. A `resolved` entry's `payload` becomes the answer: for an approval,
`{"decision": "approve"}`, `{"decision": "reject", "reason": ...}` or `{"decision": "edit", "arguments": {...}}`
encoded as `ApprovalDecision`; for a question, the payload as it is; for a breakpoint, `null`. A `cancelled` approval
is a reject with the reason `cancelled by the user`. A `cancelled` question or breakpoint cannot be expressed as an
answer: if every entry is `cancelled`, the turn is closed with `Agent.abandon` and the run finishes
`outcome: cancelled`; otherwise `RUN_ERROR` `llm4s:cancel_unsupported`.

**Reasoning.** The 1.0 outcome is the protocol's own mechanism and needs no client knowledge of llm4s. The pending
set must be read before resuming, because llm4s accepts a partial resume and AG-UI forbids one; doing it with a
public `Agent.pending` keeps the new module off `private[agent]` internals, which MiMa does not guard. A replayed
resume finds its interrupts no longer pending and is refused before anything runs, which is "safe to replay".

**Rejected.** *Following llm4s's partial resume*: an AG-UI client never sends one, and accepting one silently leaves
interrupts it believes answered. *The legacy `on_interrupt` custom event*: open question 2. *Reading the suspension
through `GraphRuntime.suspendedResult`*: private, and the module would break on any internal change.

### 5. State: an opt-in view, snapshot then deltas; messages from the checkpoint

**Decision.** `AguiStateView` is a function from the thread's latest `Checkpoint` to `Result[Option[ujson.Value]]`,
`AguiStateView.none` by default. With a view, the mapper sends `STATE_SNAPSHOT` after `RUN_STARTED` and, on each
durable `CheckpointCommitted` whose record names a checkpoint, reads it (`GraphRuntime.checkpoint`) and sends a
`STATE_DELTA`: an RFC 6902 diff (`add`, `remove`, `replace` only) written here, or a new `STATE_SNAPSHOT` when the
patch is larger than the value. `MESSAGES_SNAPSHOT` is sent once, before the terminal event, from the run's closing
checkpoint, mapping `UserMessage`, `AssistantMessage` (text, `toolCalls` with arguments as a JSON string) and
`ToolMessage` to their AG-UI roles; system messages are left out.

**Reasoning.** An agent's state is its messages plus whatever its middleware keeps (todos, files, memory); which of it
a front end may see is the application's choice, and the safe default is none. A view over the checkpoint puts the
content read where content is already stored. Messages are sent only at the end so that no snapshot can show a turn
that an output guardrail later removes.

**Rejected.** *All state keys by default*: shows the client everything, messages and files included. *A JSON Patch
dependency*: the three operations needed fit in about 100 lines, and the module stays dependency-free.
*`MESSAGES_SNAPSHOT` at every checkpoint*: the guardrail case above, and a full history per superstep.

### 6. Content: what each kind of event gives AG-UI

**Decision.**

- **Live events** give every content-bearing AG-UI event: text, reasoning, tool arguments, tool results.
- **Durable events** give structure only: `RUN_*` timing, `CUSTOM` for a node's own durable events, `RAW` when asked.
  None is enriched with content, and the mapper adds nothing to the log.
- **Checkpoints and the `AgentResult`** give the rest: messages, interrupts' questions and arguments, the answer
  (`RUN_FINISHED.result`: the answer text, or the typed output's JSON with `withOutput`), and `usage` from
  `AgentResult.runUsage`, per model, mapped to `TokenUsage`.
- **Failures**: `RunFailed` gives `RUN_ERROR` with the error's message, which the caller would see from `await`
  anyway. `AgentStatus.Blocked(guardrail, _)` gives `MESSAGES_SNAPSHOT` (the turn removed), then `RUN_ERROR`
  `llm4s:blocked` naming the guardrail only, as the log does. `RunTimedOut` gives `RUN_ERROR` `llm4s:timed_out`;
  `RunCancelled` gives `RUN_FINISHED` `outcome: cancelled`. `Truncated` is a success with
  `result: {status: "truncated", partialAnswer}`.
- **A followed queued run** (open question 1) has durable events only: `RUN_STARTED`, `CUSTOM` and state deltas,
  then the closing snapshot and terminal event, read from the closing checkpoint.

**Reasoning.** The content rule is about what is stored; an AG-UI response is a live channel to the caller who asked,
under the run's tenant, which is what live events already are. Nothing in the mapping needs the log to hold more.

**Rejected.** *Content in durable events so a queued run streams fully*: reverses the content rule and the
guardrail Block guarantee (`streaming.md`, "Durable vs live").

### 7. Input: what a `RunAgentInput` becomes

**Decision.** `AguiInput.parse(json): Result[AguiInput]` checks the required fields and takes:

- `threadId` as the `ThreadId`; `runId` through `RunConfig.withRunId`; tenant and principal from the server, never
  from the body.
- `messages` per open question 3. The taken message must be a `user` message with text or content parts that
  `UserMessage` holds; otherwise `RUN_ERROR` `llm4s:no_user_message`.
- `resume` per decision 4. `state`, `tools`, `context` and `forwardedProps` are ignored and counted.
- A `protocolVersion` whose major is not `1` is refused with `RUN_ERROR` `llm4s:unsupported_version`.

A refusal before the run starts is `RUN_STARTED` then `RUN_ERROR`, so a client always sees a run open and close.

### 8. Limits, metrics, tests against the protocol

- **Metrics** (`MetricsCollector`, labelled by agent only): `llm4s.agui.runs` (`outcome`), `llm4s.agui.errors`
  (`code`), `llm4s.agui.ignored` (`field`). No thread, run or interrupt id as a label.
- **Conformance**: the module's tests check every sequence the mapper writes with an ordering checker written from
  the rules above, and validate fixture JSON against the published 1.0 schema in a test-only step. The schema file
  is copied into test resources with its release tag, so a protocol change is a deliberate update.

## Public API

All in `org.llm4s.agent.agui`, all `@Experimental`, except `Agent.pending`.

```scala
// llm4s-agent, on Agent: None when the thread is not suspended
@Experimental def pending(threadId: ThreadId, config: RunConfig = RunConfig()): Result[Option[Suspension]]

enum AguiEvent:                       // the events decision 2 to 6 send; each has a toJson
  case RunStarted(threadId: String, runId: String)
  case RunFinished(threadId: String, runId: String, result: Option[ujson.Value], outcome: AguiOutcome,
                   usage: Vector[ujson.Obj])
  case RunError(message: String, code: Option[String])
  case TextMessageStart(messageId: String)
  case TextMessageContent(messageId: String, delta: String)
  case TextMessageEnd(messageId: String)
  case ReasoningStart(messageId: String)
  case ReasoningMessageStart(messageId: String)
  case ReasoningMessageContent(messageId: String, delta: String)
  case ReasoningMessageEnd(messageId: String)
  case ReasoningEnd(messageId: String)
  case ToolCallStart(toolCallId: String, toolCallName: String, parentMessageId: Option[String])
  case ToolCallArgs(toolCallId: String, delta: String)
  case ToolCallEnd(toolCallId: String)
  case ToolCallResult(messageId: String, toolCallId: String, content: String, isError: Boolean)
  case StateSnapshot(snapshot: ujson.Value)
  case StateDelta(patch: Vector[ujson.Obj])
  case MessagesSnapshot(messages: Vector[ujson.Obj])
  case Custom(name: String, value: ujson.Value)
  case Raw(event: ujson.Value)
  def toJson: ujson.Obj

enum AguiOutcome:
  case Success
  case Interrupt(interrupts: Vector[AguiInterrupt])
  case Cancelled

final case class AguiInterrupt private (id: String, reason: String, message: Option[String],
  toolCallId: Option[String], responseSchema: Option[ujson.Obj], metadata: ujson.Obj)      // growth-prone

final case class AguiInput private (threadId: ThreadId, runId: RunId, message: Option[UserMessage],
  seed: Vector[Message], resume: Vector[AguiResume], ignored: Set[String])                  // growth-prone
object AguiInput:
  def parse(json: ujson.Value): Result[AguiInput]

trait AguiStateView:
  def view(checkpoint: Checkpoint): Result[Option[ujson.Value]]
object AguiStateView:
  val none: AguiStateView
  def keys(ids: String*): AguiStateView      // the named state keys' stored JSON, as one object

final case class AguiOptions private (raw: Boolean, stateView: AguiStateView)               // growth-prone

final class AguiMapper(threadId: ThreadId, runId: RunId, options: AguiOptions):  // one run; not thread-safe
  def started(state: Option[ujson.Value]): Vector[AguiEvent]
  def onEvent(event: StreamEvent, checkpoint: String => Result[Checkpoint]): Vector[AguiEvent]
  def finished(result: Result[AgentResult], closing: Option[Checkpoint]): Vector[AguiEvent]

object AguiRun:                              // the in-process glue a route calls
  def stream(agent: Agent, runtime: GraphRuntime, input: AguiInput, config: RunConfig,
             options: AguiOptions = AguiOptions.default)(emit: AguiEvent => Unit): Unit

object AguiSse:
  val ContentType: String                    // "text/event-stream"
  def frame(event: AguiEvent): String        // "data: <json>\n\n"
```

`AguiRun.stream` returns once the terminal event has been emitted; a failed `emit` (the client went away) cancels
the run, as the http4s example does (`examples-http/.../ChatEvents.scala`).

## Slice plan

Each slice is one PR. U0 and U1 are independent; U2 needs both; U3 needs U2; U4 needs U3.

| Slice | Delivers | Tested by |
|---|---|---|
| **U0** `Agent.pending` | The public read of a suspended thread's `Suspension`, sharing `delegatedPending`'s path. | `None` on idle, running, completed and new threads; each `Suspension` field for a thread suspended on it; delegated composite ids; another tenant's thread is `TenantMismatch`. |
| **U1** module and output | `llm4s-agent-agui` with the "Adding a module" checklist (coverage floor, codecov flag, CHANGELOG, `docs` project, `hooks/pre-commit`); `AguiEvent`, `AguiOutcome`, `AguiInterrupt`, `AguiSse`, `AguiMapper` for live and durable events (decisions 2, 3, 6). P1 to P3 rechecked. | A table test per row of decision 2; the ordering checker over generated sequences (text, then a tool call, then text; two attempts; a `LiveGap`; reasoning between texts); fixtures validated against the 1.0 schema; a durable event never yields a content field. |
| **U2** input and interrupts | `AguiInput`, `AguiRun`, interrupts and resume (decisions 4, 7). | A scripted model (`FixtureChatProvider`): a plain answer; an approval approved, rejected, edited and cancelled; a tool question resolved; a breakpoint; a delegated approval by composite id; incomplete, unknown, replayed and missing resumes each a `RUN_ERROR` with no run started; history seeded on a new thread and ignored on an old one; a guarded answer blocked: no text event, `RUN_ERROR` naming the guardrail only. |
| **U3** state and messages | `AguiStateView`, `JsonPatch`, `STATE_SNAPSHOT`/`STATE_DELTA`, `MESSAGES_SNAPSHOT` (decision 5). | `JsonPatch.diff` applied to its input gives its target (a property test over random JSON); no state events without a view; snapshot ids and roles; a blocked turn absent from the snapshot. |
| **U4** example and docs | `POST /agui/threads/{threadId}` in `modules/deploy-service`; the queued-run follow mode; a guide page; the parity row. | A route test that posts a `RunAgentInput` and reads the SSE frames to `RUN_FINISHED`; an approval round trip over two requests; a run followed from another instance yields no text events and a closing `MESSAGES_SNAPSHOT`. |

## Prior art

- **`ag-ui-langgraph`** (AG-UI repository, `integrations/langgraph/python`): maps LangGraph interrupts to AG-UI
  `Interrupt`s with reason `langgraph:interrupt` unless the graph names one (`interrupts.py`), keeps the legacy
  `on_interrupt` custom event on by default and the 1.0 outcome opt-in, accepts the deprecated
  `forwardedProps.command.resume` beside `resume`, and re-emits each native event as `RAW` unless told not to.
- **Others**: the AG-UI repository has adapters for CrewAI, Mastra, LlamaIndex, Pydantic AI, the OpenAI Agents SDK
  and more (`integrations/`); LangGraph Platform's own server lists MCP and A2A endpoints but no AG-UI
  (`agent-platform-parity.md`). These were not read beyond their directory listing.

llm4s differs by: the 1.0 outcome by default; a resume checked against the pending set before anything runs; the
thread owning its history; no state shown unless the application picks it; a text stream that never shows a blocked
answer, because llm4s holds guarded answers before any listener sees them.

## Breaking changes

None. `Agent.pending` is a new `@Experimental` member of `Agent`, a binary-compatible addition. `llm4s-agent-agui` is
a new Experimental module, so it may change with the protocol in a minor release, with a CHANGELOG line.
