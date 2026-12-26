# AG-UI protocol support: a mapping module over `StreamEvent`, sliced

Issue #2451. Deferred by Stage 5's Decision 11 (`2026-10-20-stage-5-production-design.md`), whose Decision 2 puts
the HTTP server product in a separate project. Nothing here is built yet: this document settles the issue's three
open questions (placement, event mapping, content) and slices the work.

## Settled with the maintainer (review of #3449, 2026-12-01)

The first draft put six open questions here. The maintainer answered them; each is now a decision the rest of the
document follows.

1. **Runs execute in the process that holds the connection.** Live events never cross runtimes
   (`docs/guide/agents/streaming.md`, "Subscriptions across runtimes"), and the example service's SSE endpoint reads
   only durable events through `RunSubmitter.follow` (`AgentRoutes.scala:48-68`, `:138-149`). An AG-UI request runs
   the agent in the receiving process (`Agent.stream` / `Agent.streamResume`). A queued run can be followed at
   durable fidelity only: lifecycle, a messages snapshot at its end, no text deltas. A cross-instance relay of live
   events is its own issue (#3458).
2. **The 1.0 interrupt outcome only**: `RUN_FINISHED` with `outcome: {type: "interrupt", interrupts: [...]}`,
   answered by `RunAgentInput.resume`. The legacy `CUSTOM` `on_interrupt` event that `ag-ui-langgraph` still sends
   by default (`agent.py`, `enable_legacy_on_interrupt_event=True`, `emit_interrupt_outcome=False`) can be a mapper
   flag later; its payload shape is not in the protocol docs.
3. **The thread owns the history.** Only the trailing user message is taken. Seeding a new thread from the client's
   earlier messages is off by default (`AguiOptions.seedHistory`), because llm4s admits only imported user messages
   (`ToolLoop.scala:717-729`): an imported assistant or tool message is trusted as the client wrote it. When seeding,
   system and developer messages are refused (decision 7).
4. **Frontend tools are ignored and counted** (`llm4s.agui.ignored{field="tools"}`). Mapping them onto a tool whose
   call suspends and whose answer is the client's result is its own issue (#3457).
5. **Incomplete runs**: `AguiOptions.onIncomplete`, `Refuse` by default or `Abandon`; the example route uses
   `Abandon`. A reload during a suspension gets the pending interrupt outcome again (decision 7).
6. **An RFC is required before U0 merges.** `docs/rfcs/README.md` requires one for any change to a Frozen module's
   public API, `@Experimental` included (`:25-26`), and for a module's tier (`:27`). U0's new `Agent` members and
   `Suspension.taskCalls`, and U1's new Experimental module, trigger both; one short RFC covers them, and it must be accepted
   before U0 merges.

## Intent

Let a front end that speaks AG-UI (CopilotKit or any `@ag-ui/client`) drive an llm4s agent: send a message, watch
text, reasoning and tool calls stream, see the run's messages and an application-chosen view of its state, and answer
approvals and questions, all through AG-UI events and `RunAgentInput`, with no llm4s-specific client code.

### Goals

1. Every event the mapper writes validates against the AG-UI 1.0 schema and follows its ordering rules. One
   contract rule is departed from by default, on purpose: input on a suspended thread gets its interrupts again, not
   the `RunError` of the interrupts page's rule 4 (decision 4); `AguiOptions.strictInterrupts` restores the rule.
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
- **Reconnecting to a run in progress.** AG-UI defines none (open item P3 below). A reload during a suspension is
  covered (decision 7); a reload during a running turn is not.
- **Events the mapper never sends**: `ACTIVITY_SNAPSHOT` and `ACTIVITY_DELTA`, `REASONING_ENCRYPTED_VALUE` (llm4s
  keeps a thinking block's signature in the thread, not on the stream), `STEP_STARTED` and `STEP_FINISHED` (decision
  2, Rejected), and `RUN_STARTED`'s `parentRunId` and `input`.

### Anti-goals

- A durable event, a log line or a metric label that carries content because AG-UI wanted it.
- A text delta for an answer an output guardrail later blocks. (Reasoning and tool calls are not held by
  guardrails, `streaming.md:170` for thinking and `ToolLoop.scala:2506` for tool calls: a blocked turn's
  `ThinkingDelta`s and tool calls are streamed as they happen, and this design does not change that.)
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
  `result?`, `outcome?`, `usage?`), `RUN_ERROR` (`message`, `code?`), `TEXT_MESSAGE_START` / `_CONTENT` / `_END`,
  `REASONING_START`, `REASONING_MESSAGE_START` / `_CONTENT` / `_END`, `REASONING_END`,
  `TOOL_CALL_START` (`toolCallId`, `toolCallName`, `parentMessageId?`), `TOOL_CALL_ARGS` (`delta`, may be empty),
  `TOOL_CALL_END`, `TOOL_CALL_RESULT` (`messageId`, `toolCallId`, `content`, `role?`), `STATE_SNAPSHOT`,
  `STATE_DELTA` (RFC 6902 patch), `MESSAGES_SNAPSHOT`, `CUSTOM` (`name`, `value`), `RAW` (`event`, `source?`).
- **Outcomes**: `success` (with `pendingToolCallIds?`), `interrupt` (`interrupts`, at least one), `cancelled`.
  `Interrupt` is `id`, `reason` (open string; documented values `tool_call`, `input_required`, `confirmation`;
  custom ones namespaced `<framework>:<name>`), `message?`, `toolCallId?`, `responseSchema?`, `expiresAt?`,
  `metadata?`, `subagentRunId?` (the subagent that raised it).
- **Resume rules** (interrupts page): a resume must address every open interrupt, else `RUN_ERROR`; input on a thread
  with open interrupts and no `resume` is a `RUN_ERROR`; a replayed resume must be safe.
- **Tool-bound interrupts** (interrupts page, "Tool-bound interrupts"): the resumed run does not re-emit
  `TOOL_CALL_START`/`_ARGS`/`_END`, only `TOOL_CALL_RESULT` against the original `toolCallId`. A server-run tool's
  interrupt may carry `metadata: {"ag-ui:tool-execution": "server"}`, and the recommended answer schema is
  `{approved: boolean, editedArgs?: object}`, `editedArgs` a full replacement ("Approve with edits").

Where the sources disagree or are silent (P1 to P5 are checked again in slice U1 against the release then current):

- **P1.** The events page lists `RUN_FINISHED` as `outcome?`, `result?` only; the JS events page lists `threadId`,
  `runId`, `result?`, `usage?` and no `outcome`. The generated schema has all five; this design follows the schema.
- **P2.** `TEXT_MESSAGE_CHUNK` and `TOOL_CALL_CHUNK` are in the schema's enum but not in the JS events page's. The
  mapper never sends chunk events, so either reading is safe.
- **P3.** Nothing says how a client rejoins a run after its connection drops; the SSE frames carry no `id`.
- **P4.** The events page requires a non-empty `delta` for `TEXT_MESSAGE_CONTENT` and `REASONING_MESSAGE_CONTENT`;
  the schema allows an empty one. The mapper never sends an empty delta, so either reading is safe.
- **P5.** Neither the docs nor the schema say whether `REASONING_START` and `REASONING_MESSAGE_START` share a
  `messageId`. The mapper uses one id for both, as `ag-ui-langgraph` does (`agent.py`, `ReasoningStartEvent` and
  `ReasoningMessageStartEvent` built with the same `message_id`).

## What exists today (checked against the code, 2026-12-01)

- **`StreamEvent`** (`graph/RunEvent.scala:372`): `Durable(EventRecord)`, `Live(LiveEvent)`, `LiveGap(dropped)`,
  `Nested(child, event)`, `Disconnected(lastSeq, reason)`. `LiveEvent` (`:412`) has `runId`, `taskId`, `nodeId`,
  `name`, `version`, `payload`; `EventRecord` (`:274`) has `seq`, `runId`, `checkpointId: Option[String]`,
  `taskId`, `event: RunEvent`. All in `llm4s-agent`; paths below are under
  `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.
- **Agent events** (`events/AgentEvents.scala:18-37`): durable, no content: `ModelCallCompleted`, `ToolExecuted`,
  `HandedOff`, `GuardrailBlocked`. Live: `ModelCallStarted(agent, attempt)`, which carries no content, and, with
  content, `TextDelta(attempt, text)`, `ThinkingDelta(attempt, text)`, `ToolCallStarted(toolCallId, tool,
  arguments)` (sent after the arguments validate, `events/AgentEventPayloads.scala:307-309`),
  `ToolCallResult(toolCallId, content, isError)` (`:322`).
- **`ToolCallStarted` is sent again when a suspended call resumes.** `timed` sends it before the tool's middleware
  chain runs (`graph/toolloop/ToolLoop.scala:2500-2507`), and the chain is what raises `NeedsApproval`
  (`:3034-3039`), so a call that suspends for approval has sent it once. An approved or edited call runs through
  `rerun` and `execute` to `timed` again (`:2558-2572`, `:2835-2836`), and an answered question resumes through
  `timed` too (`:2616`).
- **Kernel events** (`graph/RunEvent.scala:23-63`): `RunStarted`, `RunResumed`, `CheckpointCommitted(superstep)`,
  `RunCompleted`, `RunSuspended(interrupts)` (ids only), `RunFailed`, `RunCancelled`, `RunTimedOut`, `Custom(name,
  version, payload)` and others.
- **Streaming a turn**: `Agent.stream(threadId, query: String, config, history, nested)(listener)`
  (`Agent.scala:412-420`); the `UserMessage` overload takes no history and passes `Nil` (`:393-397`). A `history`
  given for a thread that exists is a `ValidationError` (`:104-106`); `GraphRuntime.history` answers an empty vector
  for a new thread (`GraphRuntime.scala:1577`).
  `Agent.streamResume(threadId, answers, config, nested)` (`:425`); `AgentRun.subscribe` (`AgentRun.scala:112`);
  `AgentRun.await` gives the `AgentResult`. A higher `attempt` in one task discards the text sent so far for it.
- **Guarded answers**: with an output guardrail, the answer's text is held and sent once as one `TextDelta` after
  the guardrails pass it; a blocked answer sends none (`streaming.md`, "Guarded answers").
- **Suspension** (`AgentResult.scala:114`): `approvals` (`ApprovalRequest`: `call`, `reason`, `source`,
  `toolloop/ToolLoop.scala:70`), `questions` (`ToolQuestionRequest`: `call`, `question: ujson.Value`, `:170`),
  `middlewareQuestions`, `breakpoints`, `delegated` (`DelegatedRequest(child: ChildRef, request)`,
  `delegation/DelegatedSuspension.scala:75`; composite ids `p~c`, the separator at `:124-128`). `ChildRef` names
  the child's `threadId`, `runId` and `agent` (`delegation/TaskOutcome.scala:42-46`).
- **Answers**: `Agent.resume(threadId, answers: Map[InterruptId, ujson.Value])` (`Agent.scala:323`); an approval's
  answer is `writeJs(ApprovalDecision)` (`Approve` | `Edit(arguments)` | `Reject(reason)`, `ToolLoop.scala:104`), a
  question's is its value, a breakpoint's `ujson.Null` (`AgentResult.scala:186-209`). Partial resume is allowed;
  unknown ids are `GraphError.InvalidResume`. **No call closes a suspended turn**: `Agent.abandon` closes only an
  incomplete run and refuses a suspended thread with `GraphError.PendingInterrupts` (`Agent.scala:279-280`).
- **Statuses and errors of `await`** (`AgentResult.scala:45-97`, `AgentRun.scala:152`): `Completed`, `Truncated`,
  `Blocked`, `StepLimitReached` and `TokenLimitReached` (both completed turns, `:78-88`), `Suspended`; a cancel is
  `Left(GraphError.Cancelled)` and an expired deadline `Left(GraphError.DeadlineExceeded)`
  (`graph/GraphError.scala:99-109`), each leaving the thread's checkpoint `Running` for `recover`.
- **No public read of a thread's pending interrupts.** `Agent.delegatedPending` is `private` (`Agent.scala:362`) and
  `GraphRuntime.suspendedResult` is `private[agent]` (`GraphRuntime.scala:925`): the new module, in
  `org.llm4s.agent.agui`, could reach the second, but MiMa does not guard it, so a change to it would break the module
  silently. A suspension is otherwise only seen in the `AgentResult` of the run that suspended.
- **A delegated interrupt does not name the root thread's `task` call when nested.** `delegatedOf` reads each root
  `task` call's question (`AgentRun.scala:363-374`) and flattens it; a grandchild's `DelegatedRequest` passes through
  unchanged (`delegation/DelegatedSuspension.scala:97-104`), so for `p~c~g` the request's `ChildRef.toolCallId` is the
  `task` call inside the child's thread (`DelegatedSuspensionSpec.scala:156-189`: `c1` at the root, `g1` in the child,
  and the request names the grandchild). The root's `task` call id is `request.call.id` before flattening, and
  `Suspension` does not keep it (slice U0 adds `Suspension.taskCalls`, decision 4).
- **Messages carry no id.** `UserMessage`, `AssistantMessage`, `ToolMessage` (`core/.../model/Message.scala:349`,
  `:469`, `:625`) have no id field; an AG-UI message requires one.
- **State**: a checkpoint's `snapshot.state` maps key ids to versioned JSON, messages included (the example service
  reads `"messages"` from it, `AgentService.scala:95-116`); `GraphRuntime.checkpoint(threadId, id)` reads one
  (`GraphRuntime.scala:1604`). Checkpoints hold content; events do not (`streaming.md`, Limits).
- **Precedent for a bridge module**: `llm4s-effect` and `llm4s-zio` depend on `llm4s-agent` and wrap
  `AgentRun.subscribe` (`build.sbt:931-955`). `llm4s-agent` is frozen (`mimaFrozen("llm4s-agent")`, `:2542` on
  `main` at `af3431e9c`).

## Placement

| What | Where |
|---|---|
| `Agent.pending` (a read of the pending `Suspension`) and a new field `Suspension.taskCalls` | `llm4s-agent`, `org.llm4s.agent`, `@Experimental` member and field (`Suspension` is `@Experimental` already) |
| `AguiEvent`, `AguiInput`, `AguiMapper`, `AguiStateView`, `AguiOptions`, `AguiScope`, `AguiRun`, `AguiSse`, `JsonPatch` | new `llm4s-agent-agui`, `org.llm4s.agent.agui`, Experimental tier |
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

**Decision.** The mapper is a per-run state machine: the open text or reasoning message, the id of the last assistant
text message of the run, the tool calls seen, and, in a resumed run, the tool call ids of the interrupts it answers.

| llm4s | AG-UI |
|---|---|
| (request accepted) | `RUN_STARTED` (`threadId`, `runId`, `protocolVersion: "1.0"`), then `STATE_SNAPSHOT` (decision 5) |
| Live `TextDelta(attempt, text)`, non-empty | `TEXT_MESSAGE_START` (`role: "assistant"`) once per task and attempt, then `TEXT_MESSAGE_CONTENT` |
| Live `ThinkingDelta`, non-empty | `REASONING_START` and `REASONING_MESSAGE_START` (`role: "reasoning"`), one id for both (P5), then `REASONING_MESSAGE_CONTENT`, closed by `REASONING_MESSAGE_END` and `REASONING_END` |
| Live `TextDelta` or `ThinkingDelta` with empty text | nothing |
| Live `ModelCallStarted` | nothing, but it clears the remembered parent text message |
| Live `ToolCallStarted(id, tool, arguments)`, `id` not in `answering` | `TOOL_CALL_START` (`parentMessageId`: the text message of the current model call, omitted if it wrote none), one `TOOL_CALL_ARGS` with the arguments rendered as JSON, `TOOL_CALL_END` |
| Live `ToolCallStarted`, `id` in `answering` | nothing: the client has the call from the run that suspended |
| Live `ToolCallResult(id, content, isError)` | `TOOL_CALL_RESULT` (`role: "tool"`, `messageId` decision 3); `isError` in `metadata` |
| Live `ToolCallResult`, `id` in `answering` | `TOOL_CALL_RESULT` only, whether or not the call ran again (a reject, an edit refused, edited arguments that fail validation all record a result with no `ToolCallStarted`) |
| Live `ToolCallResult`, `id` not in `answering`, no `ToolCallStarted` before it | `TOOL_CALL_START` (`toolCallName: "<unknown>"`), empty `TOOL_CALL_ARGS`, `TOOL_CALL_END`, then the result |
| Live `ModelCallStarted` with a higher `attempt` in a task | `TEXT_MESSAGE_END` for the old attempt if still open, then `CUSTOM` `llm4s.attempt_discarded` (`messageId`), one per text message the earlier attempts wrote, each said once. AG-UI has no event that retracts text: a client shows the discarded attempt's text until it acts on this event or the closing `MESSAGES_SNAPSHOT` replaces it |
| Live `TextDelta` or `ThinkingDelta` whose `attempt` is above the highest seen for its task (its `ModelCallStarted` was lost in a `LiveGap`) | as a `ModelCallStarted` of that attempt first (the row above), then the delta (U1) |
| Live `TextDelta` or `ThinkingDelta` whose `attempt` is below the highest seen for its task | nothing: a later attempt replaced it, as the runtime discards it (U1) |
| Live `ModelCallStarted`, `TextDelta` or `ThinkingDelta` of a task that another llm4s run of the followed entry was at (the entry's next attempt, over a relay) | `CUSTOM` `llm4s.attempt_discarded` for each text message that run wrote for the task, then as for a task not seen before (RFC 0015, slice R4) |
| Any other live event (a node's `RunContext.progress`) | `CUSTOM` (`name`, `value`: the payload) |
| Durable `Custom(name, version, payload)`, any name but `agent.handed_off` | `CUSTOM` (`name`, `value`: `{version, payload}`) |
| Durable `Custom` named `agent.handed_off` (`HandedOff(from, to)`, `events/AgentEvents.scala:27`, emitted at `ToolLoop.scala:1750`); replaces the row above for that name | `CUSTOM` `llm4s.handed_off` (`{from, to}`, agent ids, no content), so a change of active agent shows |
| Durable `CheckpointCommitted` | `STATE_DELTA` when a state view is set and the view changed (decision 5) |
| Other durable events | nothing; with `AguiOptions.raw`, `RAW` (`source: "llm4s"`, `event`: the `EventRecord` JSON), in which the error message of `TaskFailed` and `RunFailed` is replaced by `the run failed` unless `AguiOptions.exposeErrors` is set (decision 7) |
| `LiveGap(dropped)` | `CUSTOM` `llm4s.live_gap` (`{dropped, lagging: false}`), and the remembered parent text message is cleared, since the gap may have lost a `ModelCallStarted`; the closing `MESSAGES_SNAPSHOT` repairs the text |
| `Nested(child, event)` | nothing (subscriptions are made with `nested = false`) |
| `Disconnected(_, Lagging)` | `CUSTOM` `llm4s.live_gap` (`{dropped: null, lagging: true}`: how many were lost is unknown), the remembered parent cleared, then `AguiRun` resubscribes from `lastSeq`; see "Buffers" below |
| `Disconnected(_, ListenerFailed)` (a bug in the mapper) | `RUN_ERROR` `llm4s:stream_failed`, the last event written; the turn is then cancelled and the thread freed as when the client goes away (below) |
| `Disconnected` for `ReplayFailed`, `ThreadDeleted`, `TenantMismatch` (`graph/RunEvent.scala:447-470`) | nothing; the terminal event comes from `await` |

Before any event of another kind the mapper closes the open text or reasoning message, so every sequence is
Start, Content, End with nothing interleaved. The terminal events come from `AgentRun.await`'s result, not from the
kernel's terminal event (`RunCompleted`, `RunCancelled`, `RunTimedOut` and the rest map to nothing), because only the
result carries the suspension and the answer (decisions 4 and 6).

**Buffers and a slow client.** Events wait in three places, so that a slow reader loses live detail, never the turn:

1. The subscription's queue, `Agent.StreamCapacity` (1024 events, `Agent.scala:828`), between the runtime and the
   listener. A live event that does not fit is a `LiveGap`; a durable one ends the subscription `Lagging`.
2. The listener, on the subscription's dispatcher thread, only maps: it does no I/O. It appends frames to
   `AguiRun`'s outbound buffer (`AguiOptions.outboundBytes`, 4 MiB by default) and, on `CheckpointCommitted`, only
   records the newest checkpoint id. It waits for room when the buffer is full, which backs up into the queue above.
3. A writer, one virtual thread per request, drains the outbound buffer to the response. Before each batch, if a
   state view is set and a newer checkpoint was recorded, it reads that checkpoint once and passes it to
   `AguiMapper.stateDelta`, which answers the `STATE_DELTA` (or nothing when the view did not change): checkpoint
   reads are coalesced to one per batch and never happen on the listener thread. `AguiMapper.onEvent` takes no
   checkpoint reader, so it cannot do I/O.

A client slower than the model for longer than these hold makes the subscription lag. `AguiRun` does not cancel the
turn: it writes `CUSTOM` `llm4s.live_gap`, resubscribes with `GraphRuntime.subscribe(threadId, afterSeq = lastSeq,
config = <the scope's RunConfig>)` (`GraphRuntime.scala:399-406`), which continues the durable events without a gap.
The config carries the run's tenant: `subscribe` compares it with the thread's exactly (`checkTenant`,
`GraphRuntime.scala:2533-2539`), so a resubscription without it is `TenantMismatch` for every tenant's thread. The
runtime is the agent's own (`Agent.runtime`, `private[agent]`, `Agent.scala:50`, reachable from
`org.llm4s.agent.agui`), because live events reach a subscription only from runs of its own runtime. Text missed in
the gap is repaired by the closing `MESSAGES_SNAPSHOT`.

The resubscription is thread-scoped, not one of the run's own scopes, so `await` does not wait for it (it waits only for
the run's own listeners, `AgentRun.scala:101-103`), and `Subscription.cancel` stops its dispatcher without delivering
what is still queued (`graph/RunEvent.scala:491-498`). So after `await` returns, `AguiRun` drains the resubscription
until it has delivered the run's own terminal durable event (`RunCompleted`, `RunSuspended`, `RunFailed`, `RunCancelled`
or `RunTimedOut` with the run's id), bounded by `AguiOptions.drainTimeout` (5 seconds, as `AgentRun.Drain`; a crashed
run commits no terminal event), and only then cancels it and calls `finished()`. The last `CheckpointCommitted` and any
durable `CUSTOM` are therefore written before the terminal event. A resubscription can lag again; the loop repeats, at
most `AguiOptions.maxResubscribes` times (3), after which `AguiRun` writes a last `llm4s.live_gap`, stops following, and
still writes the closing snapshots and terminal event from `await`.

**When the client goes away**, a write fails. `AguiRun` then cancels the turn, as the http4s example does, and frees
the thread the way `Agent.run` does: `cancelAndAwaitEnd()` (`AgentRun.scala:70`), then `awaitEnded()` (`:86`), which
clears the interrupt flag while it waits (`:287-289`). Both are `private[llm4s]`, reachable from
`org.llm4s.agent.agui`; the compatibility section notes the tie. The cancelled turn leaves the thread incomplete,
which `AguiOptions.onIncomplete` handles on the next input (decision 7). The same route serves an interrupted
`await`, which answers `Left(CancelledError)` while the turn keeps running, and returns at once if called again with
the flag still set (`:137-139`, `:152`). There the client may still be connected, so `AguiRun` writes one terminal
event: `finished(awaitEnded())`, which is `RUN_FINISHED` `outcome: cancelled` for a cancelled turn or the turn's own
outcome when it began committing before the cancel reached it, and `RUN_ERROR` `llm4s:cancel_timeout` when
`cancelAndAwaitEnd` returns `false`.

**A resumed run** is given `answering`: from `Agent.pending` before the resume, the tool call id of every pending
interrupt that names one: approvals, tool questions, middleware questions raised around a tool call
(`MiddlewareQuestionRequest.call`, `ToolLoop.scala:252`), before-call breakpoints (`BreakpointRequest.call`,
`:644-650`), and for a delegated interrupt the root thread's `task` call it goes through, from
`Suspension.taskCalls` (U0; not `ChildRef.toolCallId`, which names the child's own `task` call when nested). The
protocol's tool-bound rule says the resumed run sends only `TOOL_CALL_RESULT` against the original id, and for an id
in `answering` that holds whatever the call does next:

- approved, edited, or a question answered: the call runs again and `ToolCallStarted` is sent again (see "What exists
  today"; a wrap-tool-call middleware question resumes through `reasked` to `rerun`, `:1498-1505`, `:2549-2556`); the
  mapper drops it and sends the result.
- rejected, an edit refused for its locks, edited arguments that fail validation: the loop records a result with no
  `ToolCallStarted` (`rejected` and `record` to `announce`, `:1638`, `:2378-2380`, `:2406`, `:2429`; `EditTakesLocks`,
  `:1641-1643`; `checked`, `:2648-2649`); the mapper sends that `TOOL_CALL_RESULT` and never makes up a start.

A before-call breakpoint's call was never streamed in the suspending run (the task had not started); the client has
it from that run's closing `MESSAGES_SNAPSHOT`, as an assistant message's `toolCalls`.

**Reasoning.** The live events already are the protocol's content events in all but name, and answer text is sent
after guardrails decide (`Guarded answers`), so a blocked answer is never streamed. Reasoning and tool calls are not
held (`streaming.md:170`; `ToolCallStarted` is sent before the tool runs, `ToolLoop.scala:2506`): a blocked
turn's `ThinkingDelta`s and tool calls reach the client as they happen, as they reach any llm4s listener today.
Holding them is a runtime change, not the mapper's. Tool arguments arrive whole, after validation, so a single
`TOOL_CALL_ARGS` is exact; AG-UI allows one delta.

**Rejected.** *`TEXT_MESSAGE_CHUNK`*: P2 leaves it unclear whether every client accepts it, and explicit events cost
nothing. *`STEP_STARTED`/`STEP_FINISHED` per model call or task*: there is no live end of a step (the matching
`ModelCallCompleted` is durable and lands at the commit, after later live events), so the steps would overlap.
*Tool calls from the durable `ToolExecuted`*: it carries no arguments or result, and arrives after the live events.

### 3. Ids: derived, stable within a run, repaired by a snapshot

**Decision.** A live text message's id is `<runId>.<taskId>.<attempt>`, its reasoning `...r`, a tool result's
`<runId>.<toolCallId>.result`, `<runId>` the llm4s run of the live event. When reasoning or a tool call interrupts one
model call's text, its text continues in a new message `<runId>.<taskId>.<attempt>.<n>` for the n-th (n from 2), and
likewise its reasoning `<runId>.<taskId>.<attempt>r.<n>`, so no id is started twice (U1). A second result for one tool
call in a run (a tool task run again) mints another tool message, `<runId>.<toolCallId>.result.<n>` (U1). `MESSAGES_SNAPSHOT` ids are `<threadId>.<index>` over the thread's message list,
and tool calls keep their own ids. A snapshot replaces the client's list, so the two schemes need not agree.

**Reasoning.** Core messages have no id, and giving them one changes stored JSON, which is a separate decision.
Positions are stable while the thread appends; when middleware rewrites history (a removed turn, summarisation), the
next snapshot replaces the list anyway.

**Rejected.** *Adding an id to core `Message`*: a stored-format change to a frozen type for one integration.

### 4. Suspensions are 1.0 interrupts; a resume is checked against the pending set

**Decision.** A run whose result is `AgentStatus.Suspended(s)` ends `STATE_SNAPSHOT`, `MESSAGES_SNAPSHOT`, then
`RUN_FINISHED` with `outcome: {type: "interrupt"}`, one `Interrupt` per pending interrupt, `id` the `InterruptId` as
it is. The interrupts page requires both snapshots before an interrupt `RUN_FINISHED` ("State at the interrupt
boundary"), so the state snapshot is sent here even with no state view: the view's value, or `{}`.

| `Suspension` field | `reason` | `toolCallId` | `message` | `responseSchema` | `metadata` |
|---|---|---|---|---|---|
| `approvals` | `tool_call` | the call's | the request's `reason` | `{approved: boolean, editedArgs?: object, reason?: string}`, `approved` required | `"ag-ui:tool-execution": "server"`; `llm4s`: tool name |
| `questions` | `input_required` | the call's | none | the tool's answer schema when it declares one (`AgentTool.Asking(spec, schema)`, #3456, [RFC 0016](../../rfcs/0016-tool-question-answer-schema.md)), else none; the same for a delegated question | `llm4s`: `question` (the tool's JSON) |
| `middlewareQuestions` | `llm4s:middleware_question` | the call's, for one raised around a tool call | none | none | `llm4s`: the middleware id, `question` |
| `breakpoints` | `llm4s:breakpoint` | the call's, for a before-call breakpoint | none | none | `llm4s`: node, phase |
| `delegated` approval | `llm4s:delegated_approval` | none | the child request's `reason` | as for `approvals` | `llm4s`: the child call's id, tool name and arguments, the child's thread and agent, the root `task` call id (`Suspension.taskCalls`); no `ag-ui:tool-execution` marker |
| other `delegated` | as for the child request's kind, without its `toolCallId` | none | as above | as above | as above, plus `llm4s`: the child's thread and agent, the root `task` call id |

A delegated interrupt's `subagentRunId` is its `ChildRef.runId`. A root approval's arguments are not repeated in its
metadata: the client has them from that call's `TOOL_CALL_ARGS`. A delegated one names a call in the child's thread,
which this subscription never streams (`nested = false`), so its arguments go in `metadata.llm4s`, it is not bound
with `toolCallId`, and it carries no server-execution marker: that marker promises a `TOOL_CALL_RESULT` against the
call's id (interrupts page, "Server-owned tool execution"), and the child's result never reaches this stream. What
the client does see after the resume is the root `task` call's `TOOL_CALL_RESULT`: that call is what the root thread
reruns (`answered` to `timed`, `ToolLoop.scala:1656-1660`, `:2616`, `:2507`), and it is the id in `answering`, at any
depth.

A `RunAgentInput` with `resume` is answered with `Agent.streamResume`, after `Agent.pending` (new, slice U0) reads
the thread's pending `Suspension`, whose `taskCalls` (new, slice U0) names for each delegated interrupt the root `task`
call it goes through: every pending id must be addressed and no other, else `RUN_ERROR`
(`llm4s:resume_incomplete`, `llm4s:interrupt_not_pending`). Input with no `resume` on a suspended thread (a client
that reloaded during a suspension has lost the interrupts) runs nothing and does not take the new message: it is
answered with `RUN_STARTED`, the snapshots and the pending interrupt outcome, built again from `Agent.pending`, so the
client can render and answer them. This breaks a MUST: the interrupts page's contract rule 4 ("Pending interrupts
block new input") says agents receiving such input must emit `RunError`. It is done at the maintainer's request on
#3449, because a bare error leaves a reloaded client with nothing to answer. `AguiOptions.strictInterrupts` (off by
default) restores the rule, answering `RUN_STARTED` then `RUN_ERROR` `llm4s:resume_required`, for strict clients and
for conformance tests. A `resolved` entry's `payload` becomes the answer:

- an approval, root or delegated: `{approved: true}` is `ApprovalDecision.Approve`, `{approved: true, editedArgs}` is
  `Edit(editedArgs)`, `{approved: false, reason?}` is `Reject(reason)`, with `rejected by the user` when no reason is
  given. `reason` is llm4s's addition to the protocol's recommended schema, so a client that knows only `approved` and
  `editedArgs` still works. Any other payload is `RUN_ERROR` `llm4s:invalid_payload`.
- a question: the payload as it is, checked by the tool's answer codec when the call resumes.
- a breakpoint: `null`, whatever the payload.

A `cancelled` approval is `Reject("cancelled by the user")`. A `cancelled` question or breakpoint is `RUN_ERROR`
`llm4s:cancel_unsupported`, with nothing resumed: a question's answer is the tool's typed value, and no llm4s call
closes a suspended turn (`Agent.abandon` refuses it with `PendingInterrupts`). The client can still answer it.

**Reasoning.** The 1.0 outcome is the protocol's own mechanism and needs no client knowledge of llm4s. The pending
set must be read before resuming, because llm4s accepts a partial resume and AG-UI forbids one; doing it with a
public `Agent.pending` keeps the new module off `private[agent]` internals, which MiMa does not guard. A replayed
resume finds its interrupts no longer pending and is refused before anything runs, which is "safe to replay".

**Rejected.** *Following llm4s's partial resume*: an AG-UI client never sends one, and accepting one silently leaves
interrupts it believes answered. *The legacy `on_interrupt` custom event*: settled point 2. *Reading the suspension
through `GraphRuntime.suspendedResult`*: `private[agent]`, so reachable, but MiMa does not guard it and the module
would break on any internal change. *A new call that
closes a suspended turn, so an all-`cancelled` resume could end it*: it would decide what the model reads for every
unanswered question and breakpoint, which is runtime design beyond this issue; a later issue can add it, and the
mapping then turns `cancelled` into it. *LangGraph-style `{decision: ...}` payloads or llm4s's `ApprovalDecision`
JSON*: the protocol recommends `approved` / `editedArgs`, and clients build their forms from it.

### 5. State: an opt-in view, snapshot then deltas; messages from the checkpoint

**Decision.** `AguiStateView` is a function from the thread's latest `Checkpoint` to `Result[Option[ujson.Value]]`,
`AguiStateView.none` by default. Without a view no state event is sent, except the `{}` snapshot an interrupt ending
requires (decision 4). Because `RunAgentInput.state` is ignored, that `{}` replaces whatever state the client kept
locally; the guide says so. With a view, the mapper sends `STATE_SNAPSHOT` after `RUN_STARTED` (when the thread has
a checkpoint before the turn; see "As built" below) and, on each
durable `CheckpointCommitted` whose record names a checkpoint, has the writer read the newest such checkpoint
(`GraphRuntime.checkpoint`, coalesced as decision 2's "Buffers" says) and passes it to `AguiMapper.stateDelta`, which sends a
`STATE_DELTA`: an RFC 6902 diff (`add`, `remove`, `replace` only) written here, or a new `STATE_SNAPSHOT` when the
patch is larger than the value. `MESSAGES_SNAPSHOT` is sent once, before the terminal event, from the run's closing
checkpoint, mapping `UserMessage`, `AssistantMessage` (text, `toolCalls` with arguments as a JSON string) and
`ToolMessage` to their AG-UI roles; system messages are left out.

As built (U3): a run's last commit is its terminal event (`RunCompleted`, `RunSuspended`, `RunFailed`, or
`RunCancelled`/`RunTimedOut` against the checkpoint it stopped at), which names the closing checkpoint, not a
`CheckpointCommitted`; both kinds of commit count, and the closing marks the checkpoint it read too, so the last
state precedes the closing snapshot even when following stopped. The state at a checkpoint is the view of the newest
checkpoint, from it back through the thread's history, that the view shows: the writer reads a batch's newest mark and
goes further back only when that one holds an unpassed answer or the view shows nothing for it, as far as the state it
settled last or the start of the turn. The history, not the parent's id: a hook that refuses an answer retracts its
turn and deletes the turn's checkpoints, so what comes before its closing is the turn before. So where a client ends depends on the thread and not on how far it lagged, though a slow one skips states
on the way. An interrupt ending's `STATE_SNAPSHOT`, which replaces the client's state, is resolved by the writer when it
reaches it, after every mark before it; a reload of a suspended thread and the opening snapshot of its resume find the
same state the same way, unless the checkpoints that showed it were pruned. When the run sent states and its turn was
then retracted, and the thread it leaves shows none, the client is sent the newest state of the last turn that was not
retracted, or `{}` when that cannot be read. A
read for the state that fails is tried once more. No trailing answer the `afterAgent` hooks (output
guardrails, a review that asks) have not passed reaches a client event. That is decided from the content, not from
where the graph is held: a turn's answer is the thread's trailing assistant message with no tool call, and the tool
loop's `turn` key records whether it passed, since the turn's input resets its outcome to none with the user message
and the finish, once every hook passed, sets it to `Completed` or `Truncated` with the answer, each in one commit. A
checkpoint whose trailing answer has neither outcome (and is not the closing of a run a guardrail blocked, which on a
top-level thread alone writes `RunOutcome.Blocked` or `OutputInvalid` and retracts the turn, so the trailing answer
is an earlier turn's; a delegated child's settlement can write `OutputInvalid` too, on the child's thread, which this
stream never reads) is never given to the view; every other `Failed` closing (an abandon, a queue worker's stop or exhausted
entry, a delegated child's settlement) keeps the answer and is not taken as a pass, and a `MESSAGES_SNAPSHOT` read
from it leaves out that answer only, the user's message and the turn's tool calls kept. The same holds for the
result's messages when the closing checkpoint cannot be read: a trailing answer is kept only for `Completed`,
`Truncated` or `Blocked`. This covers every place a run can stop before the hooks passed: a cancel or a deadline
while they run (also after a resumed `afterAgent` question), an `afterAgent` or wrapper question, a breakpoint after
the model step or before the finish; a breakpoint after the finish shows the answer, which passed. A delegated
subagent's answer stays in the child's thread, which this stream never reads. With `AguiIncomplete.Abandon`, a thread
whose last run stopped with an unpassed answer is recovered first (`Agent.recover` runs the hooks again, which pass
or block it), since `Agent.abandon` would keep that answer as the turn's history; if the recovery suspends its
interrupts are sent (with `strictInterrupts`, `llm4s:resume_required`), the input's message not taken; if it is
cancelled by an interrupt of the caller (or interrupted though it ended as its own outcome) the request ends
`cancelled`, and if the client went away nothing more is written; and if it fails the input is refused with
`llm4s:incomplete_run`. `RUN_STARTED` is written before the recovery, and the view of the state it left is the turn's
opening `STATE_SNAPSHOT`. So a reload after a dropped connection still runs. Not enforced: an
unpassed answer a later turn has buried (after the application's own `Agent.abandon`, or a queue worker's
settlement, kept it as history) is no longer trailing, and shows as an earlier turn. Every other committed checkpoint is read as it arrives. A new thread has no checkpoint before
the turn, so no `STATE_SNAPSHOT` follows its `RUN_STARTED`; its first view is a `STATE_SNAPSHOT` when the run first
commits. A user or tool message with media is sent as AG-UI content parts.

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
- **The terminal event, from `await`** (every case is preceded by the closing `MESSAGES_SNAPSHOT` when the closing
  checkpoint can be read, except `RUN_ERROR`s written before the run started):

  | `await` result | AG-UI |
  |---|---|
  | `Completed(answer)` | `RUN_FINISHED` `outcome: success`, `result`: the answer, or the typed output's JSON |
  | `Truncated(partialAnswer)` | `RUN_FINISHED` `outcome: success`, `result: {status: "truncated", partialAnswer}` |
  | `StepLimitReached`, `TokenLimitReached` | `RUN_FINISHED` `outcome: success`, `result: {status: "step_limit_reached"}` or `"token_limit_reached"`, no answer: both are completed turns |
  | `Suspended(s)` | `RUN_FINISHED` `outcome: interrupt` (decision 4) |
  | `Blocked(guardrail, _)` | `RUN_ERROR` `llm4s:blocked`, naming the guardrail only, as the log does |
  | `Left(GraphError.Cancelled)` | `RUN_FINISHED` `outcome: cancelled` |
  | `Left(GraphError.DeadlineExceeded)` | `RUN_ERROR` `llm4s:timed_out` |
  | any other `Left(error)` | `RUN_ERROR` `llm4s:failed` with the fixed message `the run failed`; the error's own message only with `AguiOptions.exposeErrors` (off by default), because an error can quote content (`streaming.md`, Limits) |
  | an interrupted `await` whose cancel does not end the turn in time | `RUN_ERROR` `llm4s:cancel_timeout` |

  `usage` is `AgentResult.runUsage` per model, mapped to `TokenUsage`, on every `RUN_FINISHED`. A cancelled or timed
  out run leaves its checkpoint `Running`; the next input meets `AguiOptions.onIncomplete` (decision 7).
- **A followed queued run** (settled point 1) has durable events only: `RUN_STARTED`, `CUSTOM` and state deltas,
  then the closing snapshot and terminal event, read from the closing checkpoint.
  As built (U4): `AguiRun.follow(agent, submitter, entryId, scope)` follows a queue entry through
  `RunSubmitter.follow`, which reads the store and so works from any instance, with no change to `llm4s-agent`. Its
  `runId` label is the entry id and `RUN_STARTED` carries no llm4s run id (an entry can take several attempts). The
  terminal event comes from the entry's outcome and closing checkpoint: a cancelled or interrupted entry is
  `cancelled`, a timed-out run `llm4s:timed_out`, a guardrail block `llm4s:blocked`, other failures `llm4s:failed`,
  and a `Done` entry the status its checkpoint records, or its pending interrupts. The run belongs to the queue: a
  client that leaves stops the following, never the run. `RUN_FINISHED` has no `usage`. A `Done` entry whose closing
  checkpoint was pruned ends without it: completed, `RUN_FINISHED` `success` with no `result` and no
  `MESSAGES_SNAPSHOT` (an empty one would clear the client's list); suspended, `RUN_ERROR` `llm4s:history_pruned`,
  since its interrupts cannot be offered and the run did not fail. A suspended entry whose closing checkpoint is kept
  but is no longer the thread's latest, and whose latest checkpoint no longer holds the same parked interrupts (a
  later turn answered some or all of them), ends `RUN_ERROR` `llm4s:superseded` (follow-up to #3855); one a state
  update kept them on is still offered them, and only the interrupts the entry's checkpoint parked are offered. A
  partial resume by a non-AG-UI caller reads as superseded; AG-UI's own resume refuses partial answers. A store error
  while reading the thread for that check stays `llm4s:failed`.

**Reasoning.** The content rule is about what is stored; an AG-UI response is a live channel to the caller who asked,
under the run's tenant, which is what live events already are. Nothing in the mapping needs the log to hold more.

**Rejected.** *Content in durable events so a queued run streams fully*: reverses the content rule and the
guardrail Block guarantee (`streaming.md`, "Durable vs live").

### 7. Input: what a `RunAgentInput` becomes

**Decision.** `AguiInput.parse(json): Result[AguiInput]` checks the required fields (`threadId`, `runId`, `messages`)
and takes:

- **Scope comes from the server, never the body.** `AguiRun.stream` takes an `AguiScope`, with no default:
  `Tenant(tenantId, principal)`, or `Unscoped`, which a server must name to run without a tenant. It sets the run's
  `RunConfig`, so a forgotten tenant is a compile error, not a run in the shared space.
- **`threadId` comes from the client.** llm4s refuses another tenant's thread (`TenantMismatch`), but it does not know
  which principal within a tenant owns a thread: the server checks that before calling `AguiRun`.
- **`runId` is the client's label, not llm4s's run id.** It must be 1 to 128 characters of `A-Z a-z 0-9 . _ : -`,
  else `RUN_ERROR` `llm4s:invalid_run_id`, and it is echoed in `RUN_STARTED` and `RUN_FINISHED` as the client expects.
  The llm4s run is given `RunId.random()` (`graph/GraphIds.scala:84-86`), sent as `metadata.llm4s.runId` on
  `RUN_STARTED`. `RunId` itself takes any string, and a reused one reads as a takeover (`RunRecoveredDetails`), so a
  client id is never passed to `RunConfig.withRunId`, and the module types it as a `String`, never a `RunId`. When
  no llm4s run starts (a refusal before the run, or input on a suspended thread answered with its interrupts),
  `RUN_STARTED` carries no `metadata.llm4s.runId`.
- **Error messages stay on the server.** A stored error message can quote content (`streaming.md`, Limits):
  `RUN_ERROR` `llm4s:failed` says `the run failed` (decision 6), and with `AguiOptions.raw` the `RAW` copies of the
  kernel's `TaskFailed` and `RunFailed` (`graph/RunEvent.scala:23-63`) carry the same fixed text in place of their
  error message. `AguiOptions.exposeErrors` sends both as stored.
- `messages` per settled point 3. The taken message must be a `user` message with text or content parts that
  `UserMessage` holds; otherwise `RUN_ERROR` `llm4s:no_user_message`.
- `resume` per decision 4. `state`, `tools`, `context` and `forwardedProps` are ignored and counted. Each may be
  absent, `null` or present: some SDK type pages mark `tools`, `context` and `forwardedProps` required, while the
  schema says they are optional on the wire ("Optional on the wire", generated `RunAgentInput`).
- **A new thread or an existing one**: `GraphRuntime.history(threadId, limit = 1)` is empty only for a new thread.
  With `AguiOptions.seedHistory` on, a new thread is seeded from the earlier `messages`, through a new `Agent.stream`
  overload that takes a `UserMessage` and a `history` (slice U0; today's `UserMessage` overload passes `Nil`).
  `user`, `assistant` (text and `toolCalls`) and `tool` messages are seeded; `system` and `developer` are
  `RUN_ERROR` `llm4s:unsupported_role` (an agent's history holds no system message, `Agent.scala:103-104`);
  `reasoning` and `activity` are dropped. An earlier message llm4s cannot hold (a video part, a file with no
  provider, tool-call arguments that are not JSON) is `RUN_ERROR` `llm4s:unsupported_content` when it would seed a new
  thread (slice U2). With it off (the default), or on an existing thread, they are ignored,
  since `history` there is a `ValidationError`. A thread created by another request between the read and the start
  makes that start a `ValidationError`, which is a `RUN_ERROR` `llm4s:failed`; the client sends again.
- **A thread whose last run is incomplete** (cancelled, a client gone, timed out, crashed) meets
  `AguiOptions.onIncomplete`: `Refuse` (the default) answers `RUN_ERROR` `llm4s:incomplete_run`, from the runtime's
  `GraphError.IncompleteRun`; `Abandon` calls `Agent.abandon(threadId)` (`Agent.scala:295-298`; the model reads
  `Agent.AbandonedResult` for any call left without a result) and then starts the turn. `abandon` refuses a thread
  a run still holds with `ThreadBusy` (`Agent.scala:279-283`): after `llm4s:cancel_timeout`, or while a crashed
  process's claim has not lapsed. That is `RUN_ERROR` `llm4s:thread_busy`, and the client tries again later. The
  example route uses
  `Abandon`, so a reload after a dropped connection just works. `Refuse` is the default because abandoning loses the
  option to `recover`, which only the application can judge.
- **A suspended thread** with no `resume`: the pending interrupts again, or with `strictInterrupts` a `RUN_ERROR`
  (decision 4). A resume that has started but not committed its first checkpoint still reads as suspended through
  `Agent.pending`, so input is answered the same way then; a second `resume` is `RUN_ERROR` `llm4s:thread_busy`, and
  `llm4s:interrupt_not_pending` once that checkpoint is committed; if the commit lands while it is being checked, it
  can also be `llm4s:failed` (the runtime's `GraphError.NotSuspended`).
- A `protocolVersion` whose major is not `1` is refused with `RUN_ERROR` `llm4s:unsupported_version`.

A refusal before the run starts is `RUN_STARTED` then `RUN_ERROR`, so a client always sees a run open and close.

### 8. Limits, metrics, tests against the protocol

- **Metrics** (`MetricsCollector`, labelled by agent only): `llm4s.agui.runs` (`outcome`), `llm4s.agui.errors`
  (`code`), `llm4s.agui.ignored` (`field`). No thread, run or interrupt id as a label.
- **Conformance**: the module's tests check every sequence the mapper writes with an ordering checker written from
  the rules above, and validate fixture JSON against the published 1.0 schema in a test-only step. The schema file
  is copied into test resources with its release tag, so a protocol change is a deliberate update.

## Public API

All `@Experimental`. All in `org.llm4s.agent.agui`, except the `Agent` members and `Suspension.taskCalls`, which are in
`org.llm4s.agent`.

```scala
// llm4s-agent, on Agent: None when the thread is not suspended
@Experimental def pending(threadId: ThreadId, config: RunConfig = RunConfig()): Result[Option[Suspension]]
// llm4s-agent, a new field of the @Experimental Suspension (final case class private, growth-prone): `taskCalls` maps
// the first segment of each delegated composite id (the root interrupt) to the root thread's `task` call it goes
// through, read from that call's ToolQuestionRequest before flattening. `Map.empty` by default in `apply`, set with
// `withTaskCalls`; `AgentRun.status` fills it from `delegatedOf` (`AgentRun.scala:336-375`), so the suspending run's
// `AgentResult` carries it too
final case class Suspension private (/* the existing fields */, taskCalls: Map[InterruptId, ToolCallId])
// llm4s-agent, on Agent: the UserMessage turn with a history for a new thread
@Experimental def stream(threadId: ThreadId, message: UserMessage, config: RunConfig, history: Seq[Message],
                         nested: Boolean)(listener: StreamEvent => Unit): Result[AgentRun]

enum AguiEvent:                       // the events decision 2 to 6 send; each has a toJson
  // runId: the client's label; llm4sRunId: None when no llm4s run starts (decision 7)
  case RunStarted(threadId: String, runId: String, llm4sRunId: Option[String])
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
  toolCallId: Option[String], responseSchema: Option[ujson.Obj], subagentRunId: Option[String],
  metadata: ujson.Obj)                                                                       // growth-prone

enum AguiResume:                             // one answer of RunAgentInput.resume
  case Resolved(interruptId: String, payload: Option[ujson.Value])
  case Cancelled(interruptId: String)
  def interruptId: String

// runId: the client's label, validated (decision 7); never an llm4s RunId. unseedable: the roles of earlier
// messages that cannot seed a thread, refused only when a new thread is seeded
final case class AguiInput private (threadId: ThreadId, runId: String, protocolVersion: Option[String],
  message: Option[UserMessage], seed: Vector[Message], unseedable: Vector[String], resume: Vector[AguiResume],
  ignored: Set[String])                                                                      // growth-prone
object AguiInput:
  val IgnoredFields: Vector[String]          // state, tools, context, forwardedProps
  def parse(body: String): Result[AguiInput]
  def parse(json: ujson.Value): Result[AguiInput]

// slice U3: not in the module until then
trait AguiStateView:
  def view(checkpoint: Checkpoint): Result[Option[ujson.Value]]
object AguiStateView:
  val none: AguiStateView
  def keys(ids: String*): AguiStateView      // the named state keys' stored JSON, as one object

enum AguiIncomplete:
  case Refuse                                // RUN_ERROR llm4s:incomplete_run (the default)
  case Abandon                               // Agent.abandon, then the turn

// raw: RAW events for durable events the mapping skips; exposeErrors: error messages as stored, in RUN_ERROR
// llm4s:failed and in the RAW TaskFailed and RunFailed, which otherwise say "the run failed" (decision 7)
// metrics: where AguiRun counts its requests (decision 8). Slice U3 adds `stateView: AguiStateView`
final case class AguiOptions private (raw: Boolean, exposeErrors: Boolean, seedHistory: Boolean,
  onIncomplete: AguiIncomplete, strictInterrupts: Boolean, outboundBytes: Int, drainTimeout: FiniteDuration,
  maxResubscribes: Int, metrics: Option[MetricsCollector])                                   // growth-prone

object AguiMetrics:                          // labelled by agent id and one bounded value, never a thread or run id
  val Runs: Metric.Counter                   // llm4s.agui.runs: agent, outcome
  val Errors: Metric.Counter                 // llm4s.agui.errors: agent, code
  val Ignored: Metric.Counter                // llm4s.agui.ignored: agent, field

enum AguiScope:                              // no default: a server names one
  case Tenant(tenantId: TenantId, principal: Principal)
  case Unscoped

// one run; not thread-safe. `runId`: the client's label; `llm4sRunId`: None when no run starts.
// `answering`: the tool calls whose interrupts this run resumes (decision 2)
final class AguiMapper(threadId: ThreadId, runId: String, llm4sRunId: Option[RunId], options: AguiOptions,
                       answering: Set[ToolCallId]):
  def started(state: Option[ujson.Value]): Vector[AguiEvent]
  def onEvent(event: StreamEvent): Vector[AguiEvent]             // the listener's: pure, no I/O
  def stateDelta(checkpoint: Checkpoint): Vector[AguiEvent]      // slice U3; the writer's, once per batch (decision 2)
  def finished(result: Result[AgentResult], closing: Option[Checkpoint]): Vector[AguiEvent]

object AguiRun:                              // the in-process glue a route calls; the runtime is the agent's own
  def stream(agent: Agent, input: AguiInput, scope: AguiScope, options: AguiOptions = AguiOptions.default,
             config: RunConfig = RunConfig())(emit: AguiEvent => Unit): Unit

object AguiSse:
  val ContentType: String                    // "text/event-stream"
  def frame(event: AguiEvent): String        // "data: <json>\n\n"
```

`AguiRun.stream` returns once the terminal event has been emitted; `emit` is called on its writer thread, and a
failed `emit` (the client went away) cancels the run, as the http4s example does (`examples-http/.../ChatEvents.scala`).
`emit` must not block indefinitely (the transport needs a write timeout): `stream` waits for the writer and would not
return.

## Slice plan

Each slice is one PR. U0 and U1 are independent; U2 needs both; U3 needs U2; U4 needs U3.

| Slice | Delivers | Tested by |
|---|---|---|
| **U0** `Agent` additions | First, the RFC (settled point 6), accepted before this slice merges. Then `Agent.pending`, the public read of a suspended thread's `Suspension`, sharing `delegatedPending`'s path, and `Suspension.taskCalls` (each delegated interrupt's root `task` call, `Map.empty` in `apply`, `withTaskCalls`), filled by `AgentRun.status` from `delegatedOf`; a migration note, a `PositionalPatternsGainFields` entry (`modules/scalafix-rules`) and a *Breaking changes* line in the fragment (see Breaking changes below); `Agent.stream(threadId, message: UserMessage, config, history, nested)`. A `changelog.d/agent-runtime/2451.md` fragment. | `pending`: `None` on idle, running, completed and new threads; each `Suspension` field for a thread suspended on it; delegated composite ids; `taskCalls` names the root `task` call at depth 1 and at `maxDepth = 2` (`p~c~g` maps `p` to `c1`, not the child's `g1`), the same in `pending` and in the suspending run's `AgentResult`, and empty with no delegated interrupt; another tenant's thread is `TenantMismatch`. The overload: history seeded on a new thread, a `ValidationError` on an existing one, media parts kept. |
| **U1** module and output | `llm4s-agent-agui` with the "Adding a module" checklist: coverage floor, codecov flag (`codecov.yml`) and CI upload step (`.github/workflows/ci.yml`), a coverage leg (`.github/coverage-legs.json`, checked by `scripts/check-coverage-legs.sh`), a `project/PomDescriptions.scala` entry and the generated BOM (`bomCheck`), the `docs` project, `hooks/pre-commit`, a `changelog.d` fragment and a migration note. `AguiEvent`, `AguiOutcome`, `AguiInterrupt`, `AguiSse`, `AguiMapper` for live and durable events and its `finished`, which builds the terminal event from an `AgentResult`, interrupt outcomes included (decisions 2, 3, 4's table, 6). P1 to P5 rechecked. | A table test per row of decision 2; the ordering checker over generated sequences (text, then a tool call, then text; two attempts; a `LiveGap`; reasoning between texts; empty deltas dropped); nothing after a `RUN_ERROR`; `parentMessageId` the current model call's text message, absent when that call wrote none (cleared on `ModelCallStarted`); for an id in `answering`, `ToolCallStarted` yields nothing and a `ToolCallResult` without one yields only `TOOL_CALL_RESULT`, never a made-up start; every `Suspension` field to its `Interrupt`, with `subagentRunId` and no marker on a delegated approval; an interrupt ending is `STATE_SNAPSHOT` (`{}` with no view), `MESSAGES_SNAPSHOT`, `RUN_FINISHED`; `HandedOff` to `CUSTOM` `llm4s.handed_off`; `llm4s:failed` without the error's message unless `exposeErrors`, and with `raw` the `RAW` `TaskFailed` and `RunFailed` likewise; each `Disconnected` reason; fixtures validated against the 1.0 schema; a durable event never yields a content field. |
| **U2** input and interrupts | `AguiInput`, `AguiRun`, resume answers, `answering` from `Agent.pending` (decisions 4, 7; the interrupt outcome itself is U1's). | A scripted model (`FixtureChatProvider`): a plain answer; an approval approved (`{approved: true}`), edited (`editedArgs`), rejected with and without `reason`, cancelled, and given an invalid payload; across the two requests, each call's `TOOL_CALL_START` appears once, in the suspending run, and only its `TOOL_CALL_RESULT` in the resumed one, for an approval approved, edited, rejected, an edit refused for its locks, and edited arguments that fail validation; a middleware question raised around a tool call, the same; a before-call breakpoint: no start in either run, its result in the second; a tool question resolved; a cancelled question and a cancelled breakpoint each `RUN_ERROR` `llm4s:cancel_unsupported` with the thread still suspended; a breakpoint; a delegated approval by composite id, at depth 1 and at `maxDepth = 2` (`p~c~g`, the root's `task` call `c1` in `answering`, so its `TOOL_CALL_START` appears once): `subagentRunId` set, no `toolCallId` or marker, the child's arguments in `metadata.llm4s`, and after the resume only the parent `task` call's `TOOL_CALL_RESULT`; incomplete, unknown and replayed resumes each a `RUN_ERROR` with no run started; input with no `resume` on a suspended thread: no run, the new message not taken, the snapshots and the same interrupt outcome again, and with `strictInterrupts` `RUN_ERROR` `llm4s:resume_required`; a client `runId` echoed, an invalid one `llm4s:invalid_run_id`, the llm4s run id never the client's, and no `metadata.llm4s.runId` on a refusal before the run or on a suspended thread's interrupts sent again; `Unscoped` and `Tenant` runs (another tenant's thread `TenantMismatch`, and a `Tenant` run's resubscription after a lag passing its tenant); an incomplete thread: `llm4s:incomplete_run` with `Refuse`, the turn run after `Abandon`, `llm4s:thread_busy` when a run still holds it; `tools`, `context` and `forwardedProps` absent, `null` and present; history ignored by default; with `seedHistory`, seeded on a new thread (user, assistant, tool), `llm4s:unsupported_role` for system and developer, and ignored on an old thread; a cancel, a deadline and a step limit each mapped as decision 6; a client gone mid-run (a failing `emit`): the run cancelled and the thread freed; a lagging subscription (a blocked writer): `CUSTOM` `llm4s.live_gap`, the turn not cancelled, durable events continue from `lastSeq`, a durable `CUSTOM` committed at the end is written before the terminal event (the last `STATE_DELTA` there needs the state view, so U3's row tests it), a second lag resubscribes again up to `maxResubscribes`, and the closing `MESSAGES_SNAPSHOT` has the full text; no checkpoint read on the listener thread; an interrupted `await`: the run cancelled and awaited, then exactly one terminal event (`RUN_FINISHED` `cancelled`, the turn's own outcome, or `RUN_ERROR` `llm4s:cancel_timeout` when `cancelAndAwaitEnd` returns `false`); a listener failure: nothing written after its `RUN_ERROR`, the turn cancelled and the thread freed; a guarded answer blocked: no text event, `RUN_ERROR` naming the guardrail only. |
| **U3** state and messages | `AguiStateView`, `JsonPatch`, `STATE_SNAPSHOT`/`STATE_DELTA`, `MESSAGES_SNAPSHOT` (decision 5). | `JsonPatch.diff` applied to its input gives its target (a property test over random JSON); no state events without a view, except the `{}` snapshot of an interrupt ending; with a view and a burst of commits, one checkpoint read per writer batch, each passed to `stateDelta`, and `STATE_DELTA` only when the view changed; snapshot ids and roles; a blocked turn absent from the snapshot; U2's lagging-subscription case with a view set, its last `STATE_DELTA` (from the checkpoint committed at the end) written before the terminal event, which U2 could not test without a view. |
| **U4** example and docs | `POST /agui/threads/{threadId}` in `modules/deploy-service`, with `onIncomplete = Abandon` and a tenant from `X-Tenant-Id`; the queued-run follow mode; a guide page that says the server must check thread ownership within a tenant and that an interrupt's `{}` state snapshot replaces client-local state; the parity row. | A route test that posts a `RunAgentInput` and reads the SSE frames to `RUN_FINISHED`; an approval round trip over two requests; a reload during a suspension gets the interrupts again; a dropped connection followed by a new message runs (`Abandon`); a run followed from another instance yields no text events and a closing `MESSAGES_SNAPSHOT`. |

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
answer, because llm4s holds guarded answers before any listener sees them; and, by default, a deliberate departure
from the interrupts page's rule 4: input on a suspended thread is answered with its pending interrupts again, not a
`RunError`, so a client that reloaded can still answer them (decision 4). `AguiOptions.strictInterrupts` restores the
protocol's behaviour.

## Breaking changes

One, to an `@Experimental` type. `Suspension` gains `taskCalls`, so a positional pattern on `Suspension` (`case
Suspension(a, q, m, b, d) =>`) stops compiling. `Suspension` is `@Experimental`, so a minor release may make the
change with a migration note, a `PositionalPatternsGainFields` entry and a CHANGELOG *Breaking changes* line
(slice U0). Its constructor is private and `apply` gives `taskCalls` a default, so construction is unchanged.
`Agent.pending` and the `Agent.stream` overload are new `@Experimental` members of `Agent`, binary-compatible
additions. All are made under the RFC that settled point 6 requires. The module calls `AgentRun`'s `private[llm4s]` `cancelAndAwaitEnd` and
`awaitEnded`, so a change to them must keep `llm4s-agent-agui` compiling. `llm4s-agent-agui` is a new Experimental
module, so it may change with the protocol in a minor release, with a CHANGELOG line.
