# AG-UI frontend tools: client-declared tools whose calls suspend for the client's result, sliced

Issue #3457. Follows from the AG-UI design (`2026-12-01-agui-protocol-design.md`, settled point 4 and decision 7) and
RFC 0012 (`docs/rfcs/0012-agui-protocol.md`), which ignore `RunAgentInput.tools` and count it; the maintainer asked on
#3449 for "the suspend-as-client-tool follow-up". Nothing here is built yet: this document settles the issue's open
points (per-run tools, shadowing, middleware) and slices the work.

## Open questions for the maintainer

Each has a recommendation, and the rest of the document assumes it. None could be settled from the code.

1. **A runtime change, so an RFC.** Tools are compiled into an agent's graph at `build()`: each asking tool gets its
   own resume node (`ToolLoop.scala:1056-1059`), and a call to a name outside the set is an `Unknown tool` error
   (`:1622-1624`). Per-run tools therefore need `llm4s-agent` to resolve a call against a run's own table and to
   route its question to a shared node. That is a change to a Frozen module's public API (`RunConfig`,
   `AgentBuilder`, `Suspension`), so `docs/rfcs/README.md:25-26` requires an RFC, `@Experimental` included.
   Recommended: one short RFC, accepted before slice C1 merges. The alternative that needs none (one static
   `client_tool` meta-tool, decision 1, Rejected) costs tool-calling quality.
2. **Off by default, and on per agent.** Recommended: an agent offers client tools only when built
   `withClientTools()`, and `AguiRun` passes them only when `AguiOptions.clientTools` is set to a `ClientToolPolicy`
   (`ClientToolPolicy.none` by default). A client's tool descriptions reach the model's prompt without passing the
   input guardrails, so a server opts in knowingly, and can allow-list names.
3. **New input on a thread whose client calls are unanswered.** AG-UI calls such a run completed: "whether the
   application continues the thread is its own decision" (generated schema, `RunFinishedSuccessOutcome`). llm4s's
   thread is suspended. Recommended: answer a `RunAgentInput` that has no result for a pending client call with
   `RUN_ERROR` `llm4s:client_result_missing`, naming the ids. The alternative, `AguiOptions.onUnanswered = Decline`,
   answers each with an error result ("not run by the client"), lets the resumed turn finish (one more model call)
   and then takes the new message, which costs a model call the user did not ask for.
4. **Schemas the validator cannot check.** `ToolSet.of` refuses a schema keyword `ToolArgumentValidator` does not
   support (`ToolSet.scala:86-91`), and front-end schemas often carry `$schema` or `additionalProperties`.
   Recommended: drop `$schema` and `description`-only annotations, then refuse the rest with `RUN_ERROR`
   `llm4s:invalid_client_tool` naming the keyword (`ClientToolPolicy.strict`, the default); a `lenient` policy keeps
   what the validator checks and leaves the rest unchecked. The client validates its own arguments in either case.

## Intent

A front end that declares tools in `RunAgentInput.tools` (a CopilotKit `useCopilotAction`, an `@ag-ui/client` tool)
lets an llm4s agent's model call them. The call streams to the client as an AG-UI tool call, the run ends, the client
runs the tool, and its result in the next input becomes the call's result, through the same suspension and resume
path a server tool's question takes.

### Goals

1. A client tool call is streamed as `TOOL_CALL_START`, `TOOL_CALL_ARGS`, `TOOL_CALL_END`, and the run ends
   `RUN_FINISHED` `outcome: success` with `pendingToolCallIds`, as the generated schema describes.
2. The next input's `tool` message for a pending call resumes it through `Agent.resume`; the model reads the client's
   content, or its `error` as a tool error.
3. A client tool never shadows a server tool, a middleware tool or a handoff stand-in, and is never run on the server.
4. The client's result passes through the agent's `wrapToolCall` middleware like any tool result.
5. Nothing a client declares is stored beyond what any tool call stores: the call's name and arguments in the thread.

### Non-goals

- **Client tools for queued runs.** A run's client tools ride on its `RunConfig` and are not stored; a queued run, a
  `recover`, and a worker's retry have none. Queued AG-UI runs stay as the AG-UI design follows them.
- **Streaming the client's partial result**, or the client running a tool while the run continues. AG-UI ends the run.
- **Server tools declared by the client.** `RunAgentInput.tools` "is only for these client-provided tools" (AG-UI
  tools page); a client cannot ask the server to run anything.
- **`context` and `forwardedProps`.** Still ignored and counted.
- **Answer schemas on `ToolQuestion`** (#3456) and the live relay (#3458): separate issues.

### Anti-goals

- A client tool named like a server tool, so that a model call meant for one reaches the other.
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
- **Not said**: what a client does with frontend tool calls when the run ends with an `interrupt` outcome (the mixed
  case, decision 5). Rechecked in slice C3 against the release then current.

## What exists today (checked against the code, 2026-12-03)

Paths are under `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.

- **Asking tools**: `ToolOutcome.Ask(question)` (`graph/tool/AgentTool.scala:343`; the issue cites the loop's
  handling, `graph/toolloop/ToolLoop.scala:3044-3070`). Only `AgentTool.Asking` declares a question, with
  `ToolQuestion(questionCodec, answerCodec)` (`AgentTool.scala:227`, `:485-501`), and its `resume` continues the call.
- **One resume node per asking tool, fixed at build**: `declare` makes `<agent>/ask/<tool>` for each tool whose spec
  has a question (`ToolLoop.scala:1056-1059`), implemented at `:1655-1662`. An `Ask` from a tool with no node fails
  the run (`:3070`).
- **Calls resolve against the build-time set**: `call-tool` reads `tools.get(task.call.name)` and records
  `Unknown tool '<name>'` otherwise (`:1622-1624`, `:2570-2571`); events name an unknown tool `<unknown>` (`:2497`).
  `Prepared` holds `tools` and `offered` (`tools` plus handoff stand-ins, `:884`, `:923`).
- **Names**: `ToolSet.of` refuses a name outside `[a-zA-Z0-9_-]{1,64}`, a duplicate, a non-object schema and an
  unsupported keyword (`graph/tool/ToolSet.scala:58-92`). Middleware tools join the set (`AgentMiddleware.tools`,
  `graph/middleware/AgentMiddleware.scala:328`); handoffs are offered as `handoff_to_<target>`.
- **Per model call, the offered tools can change**: `ModelRequest.withTools` (`AgentMiddleware.scala:124-126`), but a
  call to a tool added there is still `Unknown tool` at execution.
- **Answered questions run through middleware**: `answered` (`ToolLoop.scala:2579-2640`) calls `timed`, which sends
  `ToolCallStarted` again and wraps the resume in `stack.wrapToolCall` (`:2504-2514`).
- **Suspension**: `questions` are the pending `ToolQuestionRequest`s at ask nodes that are not delegation nodes
  (`ToolLoop.scala:625-626`; `AgentResult.scala:114-120`). A `ToolQuestionRequest` stores the call, its arguments and
  the question in the thread (`ToolLoop.scala:170-178`): checkpoints hold content, as `EncryptingCheckpointer` assumes.
- **The AG-UI design**: a resumed run's `answering` set drops a resumed call's `ToolCallStarted` (decision 2); input
  takes only the trailing user message, and client-written tool messages are never imported (settled point 3).

## Placement

| What | Where |
|---|---|
| `ClientToolSpec`, `ClientToolResult`, `RunConfig.clientTools`, `AgentBuilder.withClientTools`, `Suspension.clientCalls`, the loop's resolution | `llm4s-agent`, `@Experimental` (RFC, open question 1) |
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

**Reasoning.** It reuses the whole question path: suspension, `Agent.resume`, idempotency phases, the middleware chain
and the `ToolCallResult` event. Only resolution and routing are new. A shared node keeps the graph's shape fixed
whatever tools a client sends, so a thread suspended under one tool list resumes under another.

**Rejected.** *Rebuilding the agent per request with the client's tools as `Asking` tools*: a graph compiled per
request, and a resume node per tool name, so a client that renames or drops a tool cannot resume its own pending call
(the node is gone from the shape). *A static `client_tool(name, arguments)` meta-tool*, its description rewritten per
call by a middleware: needs no runtime change and no RFC, but the model must nest every call inside one generic tool,
which tool-calling models handle worse, and the mapper must unwrap every call. *Adding to `ModelRequest.tools`
only*: execution still says `Unknown tool`.

### 2. No shadowing: refuse, do not rename

**Decision.** `AguiInput` refuses a `tools` entry whose name is invalid, repeated, or equal to any name the agent
offers (its tools, its middleware's tools, `handoff_to_*` stand-ins, and `<unknown>`), with `RUN_ERROR`
`llm4s:invalid_client_tool` naming it; nothing runs. The loop checks again when it builds the run's offered set, and a
run whose client tool collides fails before its first model call (`ValidationError`). Names reach the model as the
client declared them.

**Reasoning.** The client finds its tool by `toolCallName`. A prefix (`client_<name>`) would have to be stripped on
the way out and could still collide with a server tool named `client_x`. A refusal is visible at once, to the
developer who chose the names.

**Rejected.** *Server tool wins silently*: the client's tool would never be called, with no error. *Prefixing*: as
above.

### 3. Limits on what a client declares

**Decision.** `ClientToolPolicy` (in `llm4s-agent-agui`) carries an optional allow-list of names and limits: at most
32 tools, a description of at most 2 KiB, a schema of at most 16 KiB serialized and depth 16, and a result of at most
256 KiB. A schema is the `parameters` object; an absent or empty one is `{type: object}`. Keywords per open
question 4. Over a limit is `RUN_ERROR` `llm4s:invalid_client_tool`; a result over its limit is
`llm4s:client_result_too_large`, with nothing resumed.

**Reasoning.** Descriptions and schemas go into every model call's prompt and cost tokens on every turn; a hostile or
buggy client can otherwise make each call expensive. The allow-list lets a server accept only the actions its UI ships.

### 4. A client call suspends; its result resumes it

**Decision.**

- **Execution.** `ClientTool.execute` validates nothing beyond what the loop validates (the client's schema through
  `ToolArgumentValidator`) and returns `Ask`. `wrapToolCall` middleware runs around it, so an `ApprovalMiddleware`
  can still hold a client call for approval before the client sees it.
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
- **Streaming.** A client call's `ToolCallStarted` is mapped as any call's: `TOOL_CALL_START`, one `TOOL_CALL_ARGS`,
  `TOOL_CALL_END` (AG-UI design, decision 2). No `TOOL_CALL_RESULT` follows in that run.
- **Ending.** A suspension with only `clientCalls` ends `MESSAGES_SNAPSHOT`, then `RUN_FINISHED` `outcome: success`,
  `pendingToolCallIds` in call order. A suspension that also holds interrupts ends with the interrupt outcome (a
  success carries none) for the interrupts only, and names the client calls in `metadata.llm4s.pendingToolCallIds` on
  `RUN_FINISHED`; the client has their `TOOL_CALL_*` events already.
- **Next input.** `tool` messages whose `toolCallId` is a pending client call are taken as results, wherever they sit
  in `messages`, the last one per id winning. Every pending client call must have one, else open question 3. A tool
  message for any other id (a server tool's call, a call the thread is not waiting on) is ignored and counted
  (`llm4s.agui.ignored{field="tool_message"}`), never imported, so a client cannot write a server tool's result.
  `resume` entries for interrupts are taken in the same input; all answers go to one `Agent.streamResume`. A user
  message after the results is refused in this version (`RUN_ERROR` `llm4s:unsupported_input`): the common client,
  CopilotKit, sends the results alone and runs the agent again.
- **The resumed run.** Each answered client call's id joins `answering`. The mapper drops its `ToolCallStarted` (as
  for any resumed call) and also its `ToolCallResult`: the client wrote that tool message, and a `TOOL_CALL_RESULT`
  would add a second copy to its list. The closing `MESSAGES_SNAPSHOT` carries the stored result.
- **Reload.** Input with no results on a thread with pending client calls is open question 3; the AG-UI design's
  "interrupts again" rule (decision 4 there) applies to interrupts only.

**Reasoning.** It follows the generated schema's own description of a frontend tool ending, and keeps settled point 3
(the thread owns its history): the client's tool message is an answer to a call the thread is waiting on, checked
by id, not an imported message.

**Rejected.** *An interrupt per client call* (`reason: "tool_call"`, no server marker): the client would answer in
`resume`, which AG-UI clients do not do for frontend tools. *Importing the tool message as history*: trusts client
content for any call id.

### 6. Security and tenancy

- **Scope.** Unchanged: `AguiScope` sets the run's tenant and principal, and `Agent.resume` refuses another tenant's
  thread (`TenantMismatch`). Whether a principal within the tenant may answer is the server's ownership check, as the
  AG-UI design says for `threadId`.
- **Prompt input.** Client descriptions and schemas are user input to the model, outside the input guardrails. The
  guide says so, and open question 2 keeps the feature off until a server allows it.
- **What is stored.** A client tool's name in durable events (`ToolExecuted`, a `[a-zA-Z0-9_-]{1,64}` identifier),
  and the call's arguments and result in the thread's checkpoints, as for any tool. Descriptions and schemas are not
  stored: they live on `RunConfig` for the run.
- **Metrics.** `llm4s.agui.client_tools` (`outcome`: `offered`, `called`, `answered`, `refused`), labelled by agent
  only; no tool name as a label, since the client chooses it.

## Public API

All `@Experimental`.

```scala
// llm4s-agent, org.llm4s.agent.graph.tool
final case class ClientToolSpec private (name: String, description: String, parameters: ujson.Obj) // growth-prone
object ClientToolSpec:
  def of(name: String, description: String, parameters: ujson.Obj): Result[ClientToolSpec]   // name and object checks
final case class ClientToolResult private (content: ToolContent, error: Option[String]) derives ReadWriter

// llm4s-agent, on RunConfig (growth-prone): the run's client tools, Vector.empty by default
def withClientTools(tools: Vector[ClientToolSpec]): RunConfig
// llm4s-agent, on AgentBuilder: declares the shared ask-client node; without it, client tools are a ValidationError
def withClientTools(): AgentBuilder
// llm4s-agent, a new field of Suspension (growth-prone), Vector.empty in apply, withClientCalls
clientCalls: Vector[(InterruptId, ToolQuestionRequest)]

// llm4s-agent-agui
final case class ClientToolPolicy private (allow: Option[Set[String]], maxTools: Int, maxDescriptionBytes: Int,
  maxSchemaBytes: Int, maxSchemaDepth: Int, maxResultBytes: Int, lenientSchemas: Boolean)  // growth-prone
object ClientToolPolicy:
  val none: ClientToolPolicy                         // the AguiOptions default: tools ignored and counted
  val strict: ClientToolPolicy                       // any name, the limits of decision 3, unknown keywords refused
// AguiOptions gains clientTools: ClientToolPolicy; AguiInput gains clientTools and clientResults
```

## Slice plan

Each slice is one PR. C1 needs the RFC; C2 needs C1 and the AG-UI design's U2; C3 needs C2.

| Slice | Delivers | Tested by |
|---|---|---|
| **C0** RFC | The RFC (open question 1): `RunConfig.clientTools`, `AgentBuilder.withClientTools`, `Suspension.clientCalls`, `ClientToolSpec`, `ClientToolResult`. | Review only. |
| **C1** runtime | The shared node, resolution and offering, `Suspension.clientCalls`, the answer rule; a `changelog.d/agent-runtime/3457.md` fragment, a migration note and a `PositionalPatternsGainFields` entry for `Suspension`. | A scripted model (`FixtureChatProvider`) calls a client tool: the run suspends with it in `clientCalls`, not `questions`; `Agent.resume` with a result completes the turn and the model reads the content; with `error`, a tool error with error then content; resumed with no tool in `RunConfig`; a client tool named like a server tool, a middleware tool or `handoff_to_x` fails before the first model call; without `withClientTools()`, a `ValidationError`; the client tool is offered after the agent's tools; arguments that fail the client's schema are a tool error and nothing suspends; an `ApprovalMiddleware` holds a client call for approval first; a `wrapToolCall` middleware sees the result; two client calls in one batch, answered in two resumes (partial resume); an agent without client tools has an unchanged `GraphShape`. |
| **C2** AG-UI | `ClientToolPolicy`, decoding of `tools` and `tool` messages, the ending and resume rules of decision 5, metrics. | One request calls a client tool: `TOOL_CALL_START/ARGS/END`, no result, `MESSAGES_SNAPSHOT`, `RUN_FINISHED` success with `pendingToolCallIds`; the next input's tool message resumes it, the resumed run has no `TOOL_CALL_START` and no `TOOL_CALL_RESULT` for it; a tool message for an unknown id and for a server tool's call ignored and counted; a missing result `llm4s:client_result_missing`; a user message after results `llm4s:unsupported_input`; mixed approval and client call: interrupt outcome with `metadata.llm4s.pendingToolCallIds`, one input with `resume` and the tool message answers both; each limit and the allow-list refused; `strict` refuses `additionalProperties`, `lenient` keeps it unchecked, `$schema` dropped in both; `ClientToolPolicy.none` ignores `tools` as today; another tenant's thread `TenantMismatch`. |
| **C3** example and docs | The example route allows `ClientToolPolicy.strict`; a guide section; the protocol rechecked. | A route test: two requests, a client tool answered; the guide's code compiled. |

## Prior art

- **`ag-ui-langgraph`** passes `RunAgentInput.tools` to the graph's state for the model to bind, and treats a tool
  message for a frontend call as the next turn's history (read from its directory and README, not its code; unverified
  in detail).
- **CopilotKit** runs a `useCopilotAction` handler when its tool call ends and, by default, calls the agent again with
  the result (its frontend actions guide).
- **OpenAI's Responses API and Agents SDK** treat a function call as the model's turn ending and the caller's
  `function_call_output` as the next input, which is the same shape: the server never runs the client's function.

llm4s differs by keeping the call as a suspension the thread waits on, so a result is checked against the call it
answers, and by refusing a client tool that would shadow a server tool.

## Breaking changes

One, to an `@Experimental` type. `Suspension` gains `clientCalls`, so a positional pattern on `Suspension` stops
compiling; a minor release may make the change with a migration note, a `PositionalPatternsGainFields` entry and a
CHANGELOG *Breaking changes* line (slice C1), as RFC 0012 did for `taskCalls`. `RunConfig.withClientTools`,
`AgentBuilder.withClientTools` and the new types are additions to the frozen `llm4s-agent`, all `@Experimental`, made
under the RFC of open question 1. An agent not built `withClientTools()` behaves exactly as before.
