# AG-UI frontend tools: client-declared tools whose calls suspend for the client's result, sliced

Issue #3457. Follows from the AG-UI design (`2026-12-01-agui-protocol-design.md`, settled point 4 and decision 7) and
RFC 0012 (`docs/rfcs/0012-agui-protocol.md`), which ignore `RunAgentInput.tools` and count it; the maintainer asked on
#3449 for "the suspend-as-client-tool follow-up". Nothing here is built yet: this document settles the issue's open
points (per-run tools, shadowing, middleware) and slices the work.

## Open questions for the maintainer

Each has a recommendation, and the rest of the document assumes it. None could be settled from the code.

1. **A runtime change, so an RFC.** Tools are compiled into an agent's graph at `build()`: each asking tool gets its
   own resume node (`ToolLoop.scala:1056-1059`), and a call to a name outside the set is an `Unknown tool` error
   (`:1622-1624`). Per-run tools therefore need `llm4s-agent` to resolve a call against a run's own table at every
   site listed in "What exists today" and to route its question to a shared node. That changes a Frozen module's
   public API (`RunConfig`, which is `@Stable`, `AgentBuilder`, `Suspension`), so `docs/rfcs/README.md:25-26` requires
   an RFC. Recommended: one short RFC, accepted before slice C1 merges. The alternative that needs none (one static
   `client_tool` meta-tool, decision 1, Rejected) costs tool-calling quality.
2. **Off by default, and on per agent.** Recommended: an agent offers client tools only when built
   `withClientTools()`, and `AguiRun` passes them only when `AguiOptions.clientTools` is set to a `ClientToolPolicy`
   (`ClientToolPolicy.none` by default). A client's tool descriptions reach the model's prompt without passing the
   input guardrails, so a server opts in knowingly, and can allow-list names.
3. **New input on a thread whose client calls are unanswered.** AG-UI calls such a run completed: "whether the
   application continues the thread is its own decision" (generated schema, `RunFinishedSuccessOutcome`). llm4s's
   thread is suspended. Refusing (`RUN_ERROR` `llm4s:client_result_missing`) can lock the thread: a reloaded client
   that no longer has the tool's handler, or another client on the same thread, gets the error on every input, and
   only a server-side `Agent.resume` frees it. Recommended: `AguiOptions.onUnanswered = Decline` by default, applied
   only when the input brings a new user message and no result: each missing call is answered with an error result
   ("the client returned no result for this call"), the resumed turn runs (one more model call) as this AG-UI run,
   and the new message is not taken (`CUSTOM` `llm4s.message_not_taken`): the client sends it again, to a thread no
   longer suspended. The risk is in the UX: a client that ignores `CUSTOM` events, as CopilotKit-style clients probably
   do, never resends it, so the user's message is lost without a word. `Refuse` stays a setting for servers that
   would rather fail loudly. Input with neither results
   nor a new message is never declined (decision 5).
4. **Schemas the validator cannot check.** `ToolSet.of` refuses a schema keyword `ToolArgumentValidator` does not
   support (`ToolSet.scala:86-91`). Boolean `additionalProperties` is supported and checked, and `$schema`, `$id`,
   `title`, `default` and the other annotation keywords are accepted and ignored since #3300
   (`graph/tool/ToolArgumentValidator.scala:12-16, 54-82`), so those pass as they are. What front-end schemas can
   still carry that it refuses includes `oneOf`, `$ref`, `allOf`, `const`, `format` and an object-valued
   `additionalProperties`. Recommended: refuse
   those with `RUN_ERROR` `llm4s:invalid_client_tool` naming the keyword (`ClientToolPolicy.strict`, the default); a
   `lenient` policy keeps what the validator checks and leaves the rest unchecked. The client validates its own arguments in either case.
5. **Two llm4s turns in one AG-UI run?** Results followed by a new user message could run the resumed turn and then
   the new message's, as one AG-UI run. The merged AG-UI design is one llm4s run per AG-UI run, so slice U2 would
   change: `AguiRun` would drive a second `AguiMapper` or carry its state (open messages, `answering`) across turns;
   `RUN_STARTED`'s `metadata.llm4s.runId` names one run, so it would need a list; an admission refusal of the second
   turn (an input guardrail's `RUN_ERROR` `llm4s:blocked`) would follow a first turn already streamed as completed;
   and another request can claim the thread between the turns (`ThreadBusy`). Recommended: not now. The default
   refuses that input (`RUN_ERROR` `llm4s:unsupported_input`); CopilotKit sends results alone and runs the agent
   again. *Decided the other way when built: see "As built (slice C2)".*

## Intent

A front end that declares tools in `RunAgentInput.tools` (a CopilotKit `useCopilotAction`, an `@ag-ui/client` tool)
lets an llm4s agent's model call them. The call reaches the client as an AG-UI tool call once the server has nothing
left to decide about it, the run ends, the client runs the tool, and its result in the next input becomes the call's
result, through the same suspension and resume path a server tool's question takes.

### Goals

1. A client tool call reaches the client as `TOOL_CALL_START`, `TOOL_CALL_ARGS`, `TOOL_CALL_END` only once it waits
   for the client, never while server middleware (an approval) may still stop it, and the run ends `RUN_FINISHED`
   `outcome: success` with `pendingToolCallIds`, as the generated schema describes.
2. The next input's `tool` message for a pending call resumes it through `Agent.resume`; the model reads the client's
   content, or its `error` as a tool error.
3. A client tool never shadows a server tool, a middleware tool or a handoff stand-in in any agent of the family, and
   is never run on the server.
4. The client's result passes through the agent's `wrapToolCall` middleware like any tool result.
5. Nothing a client declares is stored beyond what any tool call stores: the call's name and arguments in the thread.

### Non-goals

- **Client tools for queued runs.** A run's client tools ride on its `RunConfig` and are not stored; a queued run, a
  `recover`, and a worker's retry have none. Queued AG-UI runs stay as the AG-UI design follows them.
- **Client tools in subagents.** A delegated child's `RunConfig` is built fresh (`childConfig`,
  `delegation/DelegationMiddleware.scala:212-221`), so a subagent never sees them, and `clientCalls` never appears
  inside `Suspension.delegated`.
- **Streaming the client's partial result**, or the client running a tool while the run continues. AG-UI ends the run.
- **Server tools declared by the client.** `RunAgentInput.tools` "is only for these client-provided tools" (AG-UI
  tools page); a client cannot ask the server to run anything.
- **`context` and `forwardedProps`.** Still ignored and counted.
- **Answer schemas on `ToolQuestion`** (#3456) and the live relay (#3458): separate issues.

### Anti-goals

- A client tool named like a server tool, so that a model call meant for one reaches the other.
- A client tool call the client can act on before an approval the server requires.
- A client-written `tool` message trusted for a call the client does not own: a server tool's result, or a call the
  thread is not waiting on.
- A client tool that runs `execute` on the server for anything but asking.

## The protocol as read (2026-12-03)

From `docs.ag-ui.com/concepts/tools` and `/concepts/interrupts`, and the generated types on the AG-UI repository's
`main` (`sdks/typescript/packages/core/src/generated/types.ts`):

- **`Tool`**: `name`, `description`, `parameters?` ("Carried opaquely: the protocol does not constrain or validate
  it"; absent and empty mean the same), `metadata?`.
- **Lifecycle**: the agent emits `TOOL_CALL_START` / `_ARGS` / `_END`; "the frontend can execute the tool and provide
  results back to the agent" as a `tool` message: `id`, `role: "tool"`, `content` (a string or content parts),
  `toolCallId`, `error?` ("Why the tool failed ... Present alongside content rather than instead of it").
- **Ending**: `RunFinishedSuccessOutcome.pendingToolCallIds?` names the tool calls the run started and left with no
  `TOOL_CALL_RESULT`, "for the application to answer in the next input's messages". A success outcome carries no
  interrupts.
- **Ownership**: an interrupt marked `"ag-ui:tool-execution": "server"` tells the client not to synthesise a tool
  result, and "servers must still validate decisions and reject client-supplied results for server-owned tools".
- **Not said**: when a client runs a frontend tool (CopilotKit's handler runs when the call's `TOOL_CALL_END`
  arrives, per its frontend actions guide), whether any client acts on a call it sees only in `MESSAGES_SNAPSHOT`,
  and what a client does with frontend calls when the run ends with an `interrupt` outcome. Rechecked in slice C3.

## What exists today (checked against the code, 2026-12-03)

Paths are under `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.

- **Asking tools**: `ToolOutcome.Ask(question)` (`graph/tool/AgentTool.scala:343`; the issue cites the loop's
  handling, `graph/toolloop/ToolLoop.scala:3044-3070`). Only `AgentTool.Asking` declares a question, with
  `ToolQuestion(questionCodec, answerCodec)` (`AgentTool.scala:227`, `:485-501`), and its `resume` continues the call.
- **One resume node per asking tool, fixed at build**: `declare` makes `<agent>/ask/<tool>` for each tool whose spec
  has a question (`ToolLoop.scala:1056-1059`), implemented at `:1655-1662`. An `Ask` from a tool with no node fails
  the run (`:3070`).
- **Every name lookup is against the build-time set**, `tools.get` on `Prepared.tools` (`:884`, `:923`): the handoff
  check (`:941`), `call-tool` (`:1622-1624`, `Unknown tool '<name>'` otherwise), declared writes (`:1671`), a mixed
  handoff batch's errors (`:1792`), recorded results (`:2407`), the tool name events carry (`:2497`, `<unknown>`
  otherwise, so `ToolExecuted` would name a client call `<unknown>`), the call before execution (`:2570-2571`), lock
  scheduling (`:2724`, `:2728`, `:2739`), and the ask node for an `Ask` (`askRefs.get`, `:3047`). Each must also see
  the run's client tools.
- **Names**: `ToolSet.of` refuses a name outside `[a-zA-Z0-9_-]{1,64}`, a duplicate, a non-object schema and an
  unsupported keyword (`graph/tool/ToolSet.scala:58-92`). Middleware tools join the set (`AgentMiddleware.tools`,
  `graph/middleware/AgentMiddleware.scala:328`); handoffs are offered as `handoff_to_<target>`.
- **Per model call, the offered tools can change**: `ModelRequest.withTools` (`AgentMiddleware.scala:124-126`), but a
  call to a tool added there is still `Unknown tool` at execution.
- **`ToolCallStarted` comes before middleware**: `timed` sends it, then runs `stack.wrapToolCall`
  (`ToolLoop.scala:2504-2514`). `ApprovalMiddleware` is a `wrapToolCall` that returns `NeedsApproval`
  (`graph/middleware/ApprovalMiddleware.scala:17-19`). The AG-UI design maps a live `ToolCallStarted` to
  `TOOL_CALL_START`/`_ARGS`/`_END` (its decision 2), so a call held for approval has already reached the client.
- **Answered questions run through middleware**: `answered` (`ToolLoop.scala:2579-2640`) calls `timed`, which sends
  `ToolCallStarted` again and wraps the resume in `stack.wrapToolCall`.
- **Suspension**: `questions` are the pending `ToolQuestionRequest`s at ask nodes that are not delegation nodes
  (`ToolLoop.scala:625-626`; `AgentResult.scala:114-120`). A `ToolQuestionRequest` stores the call, its arguments and
  the question in the thread (`ToolLoop.scala:170-178`): checkpoints hold content, as `EncryptingCheckpointer` assumes.
- **`RunConfig` is `@Stable`** (`graph/RunConfig.scala:102-113`), a growth-prone type of ten fields, listed in
  `PositionalPatternsGainFields` as `8 -> 10`
  (`modules/scalafix-rules/rules/.../PositionalPatternsGainFields.scala:112`).
- **The AG-UI design**: a resumed run's `answering` set drops a resumed call's `ToolCallStarted` (decision 2); input
  takes only the trailing user message, and client-written tool messages are never imported (settled point 3).

## Placement

| What | Where |
|---|---|
| `ClientToolSpec`, `ClientToolResult`, `RunConfig.clientTools`, `AgentBuilder.withClientTools`, `Suspension.clientCalls`, the loop's resolution | `llm4s-agent`, new members `@Experimental` (RFC, open question 1) |
| `ClientToolPolicy`, input decoding of `tools` and `tool` messages, the mapping | `llm4s-agent-agui` (Experimental) |
| Example route support | `modules/deploy-service` |

Core changes: none.

## Decisions

### 1. Per-run tools resolved by the loop, one shared resume node

**Decision.** An agent built `withClientTools()` declares one more resume node, `<agent>/ask-client`. A run's
`RunConfig.clientTools` lists `ClientToolSpec`s (name, description, parameters). For each model call the loop offers
them after the agent's own tools, as stand-ins that never run on the server. A call whose name is a client tool of the
run resolves to a `ClientTool` built from its spec: its `execute` asks (`ToolOutcome.Ask`) with the call's name, and
the question is routed to `ask-client`. On resume, that node rebuilds the `ClientTool` from the stored call's name
alone, so a resumed call needs no schema and the next input need not repeat the tool.

Every lookup site listed in "What exists today" goes through one resolver, `tools.get(name)` then the run's client
tools; without the event site (`:2497`), `ToolExecuted` would record `<unknown>`. A run without client tools in its
`RunConfig` (a `recover`, a worker retry) resolves a client call the model made before the crash to nothing, and the
call is recorded as an `Unknown tool` error, which the model reads.

**Reasoning.** It reuses the whole question path: suspension, `Agent.resume`, idempotency phases, the middleware chain
and the `ToolCallResult` event. A shared node keeps the graph's shape fixed whatever tools a client sends, so a thread
suspended under one tool list resumes under another. The resolver is new at eleven sites, which is the RFC's scope.

**Rejected.** *Rebuilding the agent per request with the client's tools as `Asking` tools*: a graph compiled per
request, and a resume node per tool name, so a client that renames or drops a tool cannot resume its own pending call
(the node is gone from the shape). *A static `client_tool(name, arguments)` meta-tool*, its description rewritten per
call by a middleware: needs no runtime change and no RFC, but the model must nest every call inside one generic tool,
which tool-calling models handle worse, and the mapper must unwrap every call. *Adding to `ModelRequest.tools`
only*: execution still says `Unknown tool`.

### 2. No shadowing, across the family: refuse, do not rename

**Decision.** `AguiInput` refuses a `tools` entry whose name is invalid, repeated, or equal to any name offered by any
agent of the family (each agent's tools, its middleware's tools, its `handoff_to_*` stand-ins), with `RUN_ERROR`
`llm4s:invalid_client_tool` naming it; nothing runs. The loop checks the same union again at admission, and a run
whose client tool collides fails before its first model call (`ValidationError`). Client tools are offered only by
agents of the family built `withClientTools()`; after a handoff to one built without it, the model is not offered
them, and a call to one there is an `Unknown tool` error. Names reach the model as the client declared them.

**Reasoning.** The client finds its tool by `toolCallName`. A prefix (`client_<name>`) would have to be stripped on
the way out and could still collide with a server tool named `client_x`. Checking the union, not one agent, closes a
collision that would appear only after a handoff.

**Rejected.** *Server tool wins silently*: the client's tool would never be called, with no error. *Prefixing*: as
above. *Checking only the root agent*: a handoff target's tool of the same name would be shadowed there.

### 3. Limits on what a client declares

**Decision.** `ClientToolPolicy` (in `llm4s-agent-agui`) carries an optional allow-list of names and limits: at most
32 tools, a description of at most 2 KiB, a schema of at most 16 KiB serialized and depth 16, all declarations together
at most 64 KiB (every model call carries them; 32 tools at their own limits would be 576 KiB), and a result of at most
256 KiB. A schema is the `parameters` object; an absent or empty one is `{type: object}`. Keywords per open question 4.
Over a limit is `RUN_ERROR` `llm4s:invalid_client_tool`; a result over its limit is `llm4s:client_result_too_large`,
with nothing resumed.

**Reasoning.** Descriptions and schemas go into every model call's prompt and cost tokens on every turn; a hostile or
buggy client can otherwise make each call expensive. The allow-list lets a server accept only the actions its UI ships.

### 4. A client call suspends; its result resumes it

**Decision.**

- **Execution.** `ClientTool.execute` validates nothing beyond what the loop validates (the client's schema through
  `ToolArgumentValidator`) and returns `Ask`. `wrapToolCall` middleware runs around it, so an `ApprovalMiddleware`
  can hold a client call for approval; decision 5 keeps that call away from the client until it is approved.
- **Suspension.** `AgentRun.status` lists pending questions at `ask-client` nodes in a new `Suspension.clientCalls`,
  not in `questions`, as delegation nodes are kept out of `questions` today (`ToolLoop.scala:626`).
- **Answer.** `ClientToolResult(content: ToolContent, error: Option[String])`, its own `ReadWriter`. Through
  `Agent.resume`, `content` becomes the call's `Success`, or, with `error`, a `ToolOutcome.Error` carrying the error
  then the content's text, so the model reads why it failed and what partial result there was. It passes through
  `wrapToolCall` (`timed`, `:2504-2514`).
- **Outside AG-UI**, any caller answers a client call with `Agent.resume(threadId, Map(id -> writeJs(result)))`.

**Reasoning.** A separate field tells a client call from a server tool's question without parsing question JSON, and
it lets `AguiRun` end the run as AG-UI expects. The error rule follows the tool message's `error` ("alongside content
rather than instead of it").

### 5. What AG-UI sends and takes

**Decision.**

- **Input.** `tools` becomes `RunConfig.clientTools` when the policy allows (else ignored and counted, as today).
- **A client call reaches the client only from `clientCalls`.** The mapper knows the run's client tool names. It
  never maps a live `ToolCallStarted` or `ToolCallResult` of a client tool. Before the closing snapshot of a run that
  suspends, it sends `TOOL_CALL_START`, one `TOOL_CALL_ARGS` and `TOOL_CALL_END` for each call in `clientCalls`, from
  the stored call (so edited arguments are the approved ones). A client call held for approval is therefore not sent:
  its approval interrupt carries no `toolCallId` and no server marker, with the tool name and arguments in
  `metadata.llm4s`, as the AG-UI design does for a call the client has not seen (its decision 4, delegated approvals).
  The closing `MESSAGES_SNAPSHOT` leaves that call out of its assistant message's `toolCalls` until it is approved, in
  case a client acts on calls it finds there. A rejected client call is never sent for the client to run; a later
  `MESSAGES_SNAPSHOT` shows it with its error result.
- **Ending.** A suspension with only `clientCalls` ends with those `TOOL_CALL_*` events, `MESSAGES_SNAPSHOT`, then
  `RUN_FINISHED` `outcome: success`, `pendingToolCallIds` in call order. A suspension that also holds interrupts ends
  with the interrupt outcome (a success carries none) for the interrupts only, after the same `TOOL_CALL_*` events,
  and names the client calls in `metadata.llm4s.pendingToolCallIds` on `RUN_FINISHED`.
- **Next input, results.** `tool` messages whose `toolCallId` is a pending client call are taken as results, wherever
  they sit in `messages`, the last one per id winning. A tool message whose id the thread already holds a result for
  is history the client resent (CopilotKit sends its whole list) and is skipped silently; one for any other id (a
  server tool's call, a call the thread never made) is ignored and counted (`llm4s.agui.ignored{field="tool_message"}`),
  never imported, so a client cannot write a server tool's result.
- **Mixed suspensions.** Results for client calls with no `resume` entry for the pending interrupts (an
  auto-continuing client, the usual case) are a partial resume: the client calls are answered through
  `Agent.streamResume`, llm4s allows the partial resume, and the run ends with the interrupts still pending, sent
  again as the AG-UI design does for input on a suspended thread (with `strictInterrupts`, `RUN_ERROR`
  `llm4s:resume_required` and nothing resumed). With `resume` entries too, all answers go to one `Agent.streamResume`,
  and the AG-UI design's rule that a `resume` covers every interrupt applies to the interrupts.
- **One llm4s run per AG-UI run**, as the merged design has it (*superseded for results with a new user message,
  which run as two llm4s runs: see "As built (slice C2)"*). Per input on a thread with pending client calls:
  - results and no new user message: resumed, as above; with results for only some calls, a partial resume, and
    the rest are sent again at the run's end;
  - results and a new user message: `RUN_ERROR` `llm4s:unsupported_input`, nothing resumed (open question 5);
  - a new user message and no result: `onUnanswered` (open question 3). `Decline` answers each missing call with an
    error result and resumes; the message is not taken (`CUSTOM` `llm4s.message_not_taken`). `Refuse` answers
    `RUN_ERROR` `llm4s:client_result_missing`. Results for only some calls with a new message are the same, the
    rest declined;
  - neither results nor a new message (a reconnect, resent history): nothing runs; the run is answered with
    `RUN_STARTED`, the pending calls' `TOOL_CALL_*` again, the snapshots and the same ending (`pendingToolCallIds`,
    or the interrupt outcome when interrupts are also pending), as the merged design's "interrupts again" rule does
    for interrupts, and with `strictInterrupts` its `RUN_ERROR` `llm4s:resume_required`.
- **The resumed run.** Each answered client call's id joins `answering`. The mapper drops its `ToolCallStarted` and
  its `ToolCallResult`: the client wrote that tool message, and a `TOOL_CALL_RESULT` would add a second copy to its
  list. The closing `MESSAGES_SNAPSHOT` carries the stored result.

**Reasoning.** CopilotKit runs a frontend action's handler when its `TOOL_CALL_END` arrives. Sent from the live
`ToolCallStarted`, which `timed` emits before middleware, a `delete_row` held for approval would run before the user
approved it, and a reject would come too late. Sending client calls only from `clientCalls` keeps every server
decision ahead of the client, for approvals and any other `wrapToolCall` middleware, at the cost of not streaming a
client call's arguments, which matters little since the run ends right after. The partial resume follows llm4s's own
rule and the AG-UI design's "interrupts again" rule, so an auto-continuing client neither errors nor loses its result.

**Rejected.** *Refusing an approval that covers a client tool*: makes servers choose between their approval policy
and client tools. *Mapping client calls from the live event*: the approval case above. *An interrupt per client call*
(`reason: "tool_call"`): the client would answer in `resume`, which AG-UI clients do not do for frontend tools.
*Refusing results without `resume` entries in the mixed case*: the usual client would get an error after doing its
part. *Importing the tool message as history*: trusts client content for any call id.

**As built (slice C2).** Where the code departs from the above, or settles what it left open:

- A call is a client tool's when the family can offer client tools and no agent of it offers a tool of that name. So a
  request that approves or rejects one need not repeat the client's tools for the mapper to know it.
- A run that waits on the client ends `AguiOutcome.ClientTools(pendingToolCallIds, interrupts)`, a new case, so
  `Success` and `Interrupt` keep their shape.
- A new message while an interrupt is pending beside the client calls declines nothing: the message could not run after
  the calls either, so both are sent again, with `llm4s.message_not_taken`.
- `ClientToolPolicy.none` still takes the result of a call that already waits, so turning client tools off strands no
  thread.
- **A new message with results runs, in the same AG-UI run** (open question 5, decided the other way): the thread is
  resumed with the results, then the message is its next turn, and both stream. The design called this input rare. It is
  not: CopilotKit 1.93 runs a tool after the run has ended, and when the tool throws, or is marked `followUp: false`, it
  sends the result only with the user's next message. Leaving that message out lost it: the closing snapshot replaces
  the client's list, so it went from the user's screen unanswered. `RUN_STARTED` names the turn's run. Under `Decline` a
  missing result is an error the model reads and the message still runs; `Refuse` refuses only an input with one missing.
  `llm4s.message_not_taken` is left for a thread that waits again after its results, and for results whose run fails, is
  blocked by a guardrail or is cancelled: the request then ends with that and the message does not run. The terminal
  event's `usage` is both runs'. `RunConfig`'s budgets hold for each run.
- **When a client runs a frontend tool** (left open above, and wrong in the reasoning): CopilotKit 1.93 runs it once the
  run has ended, from the messages the run added, also when the run ended on an interrupt. So a held call must stay out
  of the events and of the snapshot, as built. With an interrupt pending it keeps the results and sends them with the
  `resume`. The first was run against the example service (slice C3); what it does on an interrupt was read in its source.
- A front end sends its whole list each time, so a refusal for what the list holds would repeat for every later input:
  a result over its limit is an error the model reads, not `llm4s:client_result_too_large`.
- **A client call has an id of its own on the wire**, in the events, the snapshots and `pendingToolCallIds`: a digest of the
  thread, the id of the stored message that made the call, and the model's call id. llm4s holds the model's ids unique
  within one message only, and the OpenAI-compatible client makes `call_0` in every step for a server that sends none, so
  a request sent again after the thread had moved on answered a later call with the old result. A message's id is never
  used again in its thread, not even once a guardrail's block takes a turn back, which counting the calls would miss.
  Nothing more is stored: a waiting call names its message. The model keeps its own ids. The id is at most 40 characters
  of `[a-zA-Z0-9_-]`, since a client's list may seed another thread and providers bound theirs. So a `tool` message counts
  only by its id, wherever in the list it is. The interrupt of a call still held has the model's id in `metadata.llm4s`,
  as a delegated one does: the client has not been sent that call. A call to a tool nobody has gets such an id too, in its
  events as in the snapshots: by its name it may be a client tool's of an earlier request. Deleting a thread and making it again under its id starts the ids over.
- When the closing checkpoint cannot be read, a run whose messages hold a client call ends with no `MESSAGES_SNAPSHOT`:
  the result's own messages have no ids to tell the calls' from.
- A call refused before it starts (invalid arguments) has a live result and no live start. Its result is kept until the
  durable `ToolExecuted` names the tool, and is not sent when it is the client's.
- A result whose content llm4s does not hold (a video part) is an error the model reads, not a missing result.
- A lenient schema's `pattern` that Java cannot compile, or `type` JSON Schema does not have, is left unchecked: the
  validator would refuse every value.
- The snapshot leaves out a client call answered in part of a batch until the batch is whole, since its result is not a
  message of the thread yet.
- The metric is `llm4s.agui.client.tools`: a metric's name takes no underscore.

**As built (slice C3).** The example service's AG-UI route offers a request's tools under `ClientToolPolicy.strict`,
and its demo model calls the first one with the least its schema takes (types, `enum` and `minimum`; no unions,
lengths or other bounds). `LLM4S_SERVICE_APPROVAL` now holds every tool call, so a front end's own can be approved
too. Both of the service's agents are built `withClientToolSupport()`, since that is part of the graph's version and
they share threads: a service on a durable store refuses to resume or recover a thread the version before left
suspended or running, so let such runs end before an upgrade. A rollback is harder: the version before refuses every
thread this one wrote, a finished one included, as the builder's Scaladoc says of taking `withClientToolSupport()` out
again. Those threads go on only once it is rolled forward again. While an upgrade rolls, the pods still on the version
before refuse them the same way, and so does the deploy script's automatic `kubectl rollout undo`, on a shared store.
On the memory store the script's own overlays use, a pod's threads go with it, so nothing is refused.

The protocol was read again at AG-UI's `release/2026-12-20` and CopilotKit 1.93.1. The 1.0 schema is the one the module is
tested against, unchanged. The spec's rules for frontend tools hold: no `TOOL_CALL_RESULT` for one, a success outcome,
and `pendingToolCallIds` naming exactly the calls left open. `@copilotkit/core` and `@ag-ui/client` were run against the
service: a call and its result, a second turn, a tool that throws, one that returns nothing, one marked `followUp: false`,
an approval and a rejection. That showed the two things "As built (slice C2)" says of CopilotKit, and one more: for a
server's call the user approves, it also appends a `tool` message with the decision as its content. It is not taken,
and beside the `resume` it is not counted as ignored either.

### 6. Security and tenancy

- **Scope.** Unchanged: `AguiScope` sets the run's tenant and principal, and `Agent.resume` refuses another tenant's
  thread (`TenantMismatch`). Whether a principal within the tenant may answer is the server's ownership check, as the
  AG-UI design says for `threadId`.
- **Prompt input.** Client descriptions and schemas are user input to the model, outside the input guardrails. The
  guide says so, and open question 2 keeps the feature off until a server allows it.
- **What is stored.** A client tool's name in durable events (`ToolExecuted`, a `[a-zA-Z0-9_-]{1,64}` identifier),
  and the call's arguments and result in the thread's checkpoints, as for any tool. Descriptions and schemas are not
  stored: they live on `RunConfig` for the run.
- **Metrics.** `llm4s.agui.client_tools` (`outcome`: `offered`, `called`, `answered`, `declined`, `refused`),
  labelled by agent only; no tool name as a label, since the client chooses it.

## Public API

New members are `@Experimental`; `RunConfig` itself stays `@Stable`.

```scala
// llm4s-agent, org.llm4s.agent.graph.tool
final case class ClientToolSpec private (name: String, description: String, parameters: ujson.Obj) // growth-prone
object ClientToolSpec:
  def of(name: String, description: String, parameters: ujson.Obj): Result[ClientToolSpec]   // name and object checks
final case class ClientToolResult private (content: ToolContent, error: Option[String]) derives ReadWriter

// llm4s-agent, RunConfig (@Stable, growth-prone): an eleventh constructor parameter, itself @Experimental,
// Vector.empty in apply; the ten-field apply kept as a forwarding overload; PositionalPatternsGainFields 10 -> 11
final case class RunConfig private (/* the ten existing fields */,
  @Experimental clientTools: Vector[ClientToolSpec])
@Experimental def withClientTools(tools: Vector[ClientToolSpec]): RunConfig
// llm4s-agent, on AgentBuilder: declares the shared ask-client node; without it, client tools are a ValidationError
@Experimental def withClientTools(): AgentBuilder
// llm4s-agent, a new field of Suspension (@Experimental, growth-prone), Vector.empty in apply, withClientCalls
clientCalls: Vector[(InterruptId, ToolQuestionRequest)]

// llm4s-agent-agui
final case class ClientToolPolicy private (allow: Option[Set[String]], maxTools: Int, maxDescriptionBytes: Int,
  maxSchemaBytes: Int, maxSchemaDepth: Int, maxTotalBytes: Int, maxResultBytes: Int,
  lenientSchemas: Boolean)                                                                   // growth-prone
object ClientToolPolicy:
  val none: ClientToolPolicy                         // the AguiOptions default: tools ignored and counted
  val strict: ClientToolPolicy                       // any name, the limits of decision 3, unknown keywords refused
enum AguiUnanswered:
  case Decline                                       // the default: error results; the new message not taken
  case Refuse                                        // RUN_ERROR llm4s:client_result_missing
// AguiOptions gains clientTools: ClientToolPolicy and onUnanswered: AguiUnanswered;
// AguiInput gains clientTools and clientResults
```

## Slice plan

Each slice is one PR. C1 needs the RFC and U0; C2 needs C1 and the AG-UI design's U2; C3 needs C2.

| Slice | Delivers | Tested by |
|---|---|---|
| **C0** RFC | The RFC (open question 1): `RunConfig.clientTools` on a `@Stable` type, `AgentBuilder.withClientTools`, `Suspension.clientCalls`, `ClientToolSpec`, `ClientToolResult`, and the eleven lookup sites. | Review only. |
| **C1** runtime | The shared node, the resolver at every lookup site, offering, `Suspension.clientCalls`, the answer rule; `RunConfig`'s eleventh field with the forwarding `apply` and the arity table at `10 -> 11`; a `changelog.d/agent-runtime/3457.md` fragment, migration notes and `PositionalPatternsGainFields` entries for `RunConfig` and `Suspension` (`6 -> 7`, after U0's `taskCalls`). Depends on U0 (#3545). | A scripted model (`FixtureChatProvider`) calls a client tool: the run suspends with it in `clientCalls`, not `questions`; `ToolExecuted` names the client tool, not `<unknown>`; `Agent.resume` with a result completes the turn and the model reads the content; with `error`, a tool error with error then content; resumed with no tool in `RunConfig`; `recover` of a run that crashed before the call suspended records `Unknown tool`; a client tool named like a server tool, a middleware tool or `handoff_to_x` of any family agent fails before the first model call; after a handoff to an agent without `withClientTools()`, no client tool is offered; a delegated child is offered none; without `withClientTools()`, a `ValidationError`; arguments that fail the client's schema are a tool error and nothing suspends; an `ApprovalMiddleware` holds a client call, and after approval it lands in `clientCalls` with the approved arguments; two client calls in one batch answered in two resumes; an agent without client tools has an unchanged `GraphShape`; a ten-field `RunConfig.apply` call still compiles. |
| **C2** AG-UI | `ClientToolPolicy`, `AguiUnanswered`, decoding of `tools` and `tool` messages, decision 5's sending, ending and resume rules, metrics. | One request calls a client tool: `TOOL_CALL_START/ARGS/END` before `MESSAGES_SNAPSHOT`, no result, `RUN_FINISHED` success with `pendingToolCallIds`; **an approval on a client call gives no `TOOL_CALL_*` for it before approval**, an interrupt with no `toolCallId` and the arguments in metadata, and no such call in the snapshot's `toolCalls`; approved, the resumed run sends its `TOOL_CALL_*` and ends with it pending; rejected, the client never gets the call; the next input's tool message resumes it, with no `TOOL_CALL_START` or `TOOL_CALL_RESULT` for it in the resumed run; resent history skipped without counting; a tool message for a server tool's call ignored and counted; mixed approval and client call: a tool message alone resumes the client call and sends the approval interrupt again, `strictInterrupts` refuses it, and one input with both answers resumes both; a new message with no result: with `Decline` an error result, the resumed turn only, and `llm4s.message_not_taken`, then the resent message runs on a thread no longer suspended; with `Refuse` `llm4s:client_result_missing`; results and a user message `llm4s:unsupported_input` with nothing resumed (as built: resumed, then the message runs); neither results nor a message: nothing runs, the `TOOL_CALL_*` and `pendingToolCallIds` sent again (the interrupt outcome when interrupts are also pending), and `strictInterrupts` gives `llm4s:resume_required`; a rejected client call never sent as a call, shown with its error result in a later snapshot; each limit, the total size and the allow-list refused; `strict` refuses `oneOf`, `$ref` and an object-valued `additionalProperties` naming the keyword, `lenient` keeps them unchecked, and a boolean `additionalProperties` (checked) and `$schema` and `title` (ignored) pass under both, as on `main`; `ClientToolPolicy.none` ignores `tools` as today; another tenant's thread `TenantMismatch`. |
| **C3** example and docs | The example route allows `ClientToolPolicy.strict`; a guide section; the protocol and CopilotKit's behaviour rechecked. | A route test: two requests, a client tool answered; an approval round trip for a client tool; the guide's code compiled. |

## Prior art

- **`ag-ui-langgraph`** passes `RunAgentInput.tools` to the graph's state for the model to bind, and treats a tool
  message for a frontend call as the next turn's history (read from its directory and README, not its code; unverified
  in detail).
- **CopilotKit** runs a `useCopilotAction` handler when its tool call ends and, by default, calls the agent again with
  the result (its frontend actions guide).
- **OpenAI's Responses API and Agents SDK** treat a function call as the model's turn ending and the caller's
  `function_call_output` as the next input, which is the same shape: the server never runs the client's function.

llm4s differs by keeping the call as a suspension the thread waits on, so a result is checked against the call it
answers, by sending a client call only after server middleware has decided on it, and by refusing a client tool that
would shadow a server tool.

## Breaking changes

- **`RunConfig` (`@Stable`, growth-prone) gains a field**, added as CLAUDE.md's rule for growth-prone types says: a
  default in `apply`, the ten-field `apply` kept as a forwarding overload so the binary signature stays, the new
  constructor parameter and its setter `@Experimental`, and `PositionalPatternsGainFields` moved from `10` to `11`.
  A positional pattern on `RunConfig` (`case RunConfig(a, b, ...)`) stops compiling; the Scalafix rule rewrites it.
  Whether that is within 1.x's promise for a `@Stable` growth-prone type, as the arity table's `8 -> 10` suggests, is
  for the RFC to confirm.
- **`Suspension` (`@Experimental`) gains `clientCalls`**: a positional pattern stops compiling; a minor release may
  make the change with a migration note, a `PositionalPatternsGainFields` entry and a CHANGELOG *Breaking changes*
  line, as RFC 0012 did for `taskCalls`. `Suspension` has five fields on `main` (`AgentResult.scala:114-120`); AG-UI
  slice U0 (#3545) adds `taskCalls`. C1 lands after U0, so `clientCalls` takes it from six fields to seven and the
  arity entry moves `6 -> 7`.
- `AgentBuilder.withClientTools` and the new types are `@Experimental` additions. All are made under the RFC of open
  question 1. An agent not built `withClientTools()` behaves exactly as before.
