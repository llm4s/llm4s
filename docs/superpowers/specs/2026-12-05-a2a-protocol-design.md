# A2A protocol support: an agent as an A2A agent, sliced

Issue #2450. Deferred by Stage 5's Decision 11 (`2026-10-20-stage-5-production-design.md`), whose Decision 2 puts the
HTTP server product in a separate project. This document settles the issue's open questions (placement, mapping,
client side, authentication and tenancy), slices the work, and records what slice A1 built. RFC 0014 decides the new
module's tier.

## Intent

Let any A2A client (another agent, an orchestrator, the A2A inspector) call an llm4s agent over the A2A protocol:
read its agent card, send it a message, watch the answer stream, answer its approvals and questions, cancel a running
task, all through A2A's JSON-RPC binding with no llm4s-specific client code. Later, let an llm4s agent call a remote
A2A agent the same way it calls a tool or a subagent.

### Goals (slice A1)

1. Every request and response follows the A2A 1.0 JSON-RPC binding: method names, ProtoJSON enum values
   (`ROLE_USER`, `TASK_STATE_COMPLETED`), parts discriminated by their one content field, the error codes of section 9.5.
2. Approvals, tool and middleware questions, breakpoints and a subagent's interrupts reach the client as an
   input-required task, and a message on that task answers them through `Agent.resume`.
3. `llm4s-agent` gains nothing: no member, no HTTP dependency, no A2A type. The new module depends on `llm4s-agent`
   only, and uses only its public API.
4. The adapter is transport-free and its tests are offline: a request body in, a reply out, a scripted model behind.

### Non-goals (this slice)

- **The HTTP server product**: routes, authentication, CORS, rate limits. The server project (Stage 5 Decision 2). A
  server passes bodies to the adapter and writes its replies.
- **The client side** (a remote A2A agent as a tool or subagent), **push notifications**, `SubscribeToTask`,
  `returnImmediately`, file parts, the REST and gRPC bindings: later slices (below).

## The protocol as read (A2A specification 1.0.0, a2a-protocol.org, 2026-12-05)

- **Binding**: JSON-RPC 2.0. Methods `SendMessage`, `SendStreamingMessage`, `GetTask`, `ListTasks`, `CancelTask`,
  `SubscribeToTask`, `GetExtendedAgentCard`, and four push-notification config methods. Streaming is SSE: each `data:`
  line is a JSON-RPC response whose `result` is a `StreamResponse` with exactly one of `task`, `message`,
  `statusUpdate`, `artifactUpdate`.
- **Message**: `messageId`, `role` (`ROLE_USER` | `ROLE_AGENT`), `parts`, optional `contextId`, `taskId`,
  `referenceTaskIds`, `extensions`, `metadata`. A **Part** has exactly one of `text`, `raw` (base64), `url`, `data`,
  plus optional `mediaType`, `filename`, `metadata`; the 0.3 `kind` discriminator is gone.
- **Task**: `id`, `contextId`, `status` (`state`, optional `message`, `timestamp`), `artifacts`, `history`,
  `metadata`. States `TASK_STATE_SUBMITTED`, `_WORKING`, `_INPUT_REQUIRED`, `_AUTH_REQUIRED`, and the terminal
  `_COMPLETED`, `_FAILED`, `_CANCELED`, `_REJECTED`.
- **Artifact**: `artifactId`, `parts`, optional `name`, `description`. `TaskArtifactUpdateEvent` adds `append`
  (append to the artifact of the same id, else replace it) and `lastChunk`.
- **Agent card** at `/.well-known/agent-card.json`: required `name`, `description`, `supportedInterfaces` (each `url`,
  `protocolBinding`, `protocolVersion`), `version`, `capabilities` (`streaming`, `pushNotifications`,
  `extendedAgentCard`), `defaultInputModes`, `defaultOutputModes`, `skills` (each `id`, `name`, `description`, `tags`).
- **SendMessage configuration**: `acceptedOutputModes`, `historyLength`, `returnImmediately` (default false: block
  until a terminal or interrupted state), `taskPushNotificationConfig`.
- **Errors**: JSON-RPC's -32700 to -32603, and -32001 `TaskNotFound`, -32002 `TaskNotCancelable`, -32003
  `PushNotificationNotSupported`, -32004 `UnsupportedOperation`, -32005 `ContentTypeNotSupported`, -32006
  `InvalidAgentResponse`, -32007 `ExtendedAgentCardNotConfigured`, -32008 `ExtensionSupportRequired`, -32009
  `VersionNotSupported`.

## What exists today

- `Agent.start` / `Agent.stream(threadId, query, config)` start a turn on a thread; `Agent.startResume` /
  `Agent.streamResume(threadId, answers, config)` answer a suspended one; `AgentRun.cancel` and `AgentRun.await`;
  `Agent.abandon` closes a turn a cancel or failure left incomplete, and refuses a suspended one.
- `AgentResult.status`: `Completed`, `Truncated`, `Blocked`, `StepLimitReached`, `TokenLimitReached`,
  `Suspended(Suspension)`; a cancel is `Left(GraphError.Cancelled)`.
- `AgentRun.await` with a listener returns only once the listener has returned from the turn's last event, so a
  caller that writes the final status after `await` writes it after every streamed chunk.
- Live `AgentEvents.ModelCallStarted` and `TextDelta(attempt, text)`; with an output guardrail the answer's text is
  held and sent once, after the guardrail passes it.
- `RunConfig` carries `tenantId` and `principal`; a thread of another tenant is refused with
  `GraphError.TenantMismatch`.
- AG-UI (#2451, `2026-12-01-agui-protocol-design.md`) settled the same shape for a protocol adapter: a module of its
  own, transport-free, runs in the process that holds the connection, `@Experimental`.

## Placement

| What | Where |
|---|---|
| `A2aServer`, `A2aReply`, `A2aScope`, `A2aOptions`, `A2aAgentCard`, `A2aSkill`, `A2aProvider`, `A2aSse` | new `llm4s-agent-a2a` (`modules/agent-a2a`), `org.llm4s.agent.a2a`, Experimental tier |
| The A2A wire model (tasks, messages, parts, errors) | the same module, `private[a2a]` until the client slice needs it public |
| Route `POST /a2a` and the card at the well-known path | the example service (`modules/deploy-service`, slice A4) and the HTTP server project |

The module is named `llm4s-agent-a2a`, not the issue's `llm4s-a2a`: every module over the agent runtime is
`llm4s-agent-*` (`agent-tools`, `agent-memory`, `agent-testkit`, AG-UI's `agent-agui`), and the package follows it.

## Decisions

### 1. A module of its own, transport-free

**Decision.** `llm4s-agent-a2a` holds the protocol: JSON-RPC parsing, the A2A objects, the mapping onto the agent,
the agent card, SSE framing. `A2aServer.handle(body, scope, version)` returns `A2aReply.Single(json)` or
`A2aReply.Events(write)`; a server writes the first as `application/json` and runs the second, framing each response
with `A2aSse.frame`. One parse decides which, so a server knows the content type before it writes anything.

**Reasoning.** The protocol is young (0.3 to 1.0 renamed every method and enum value); an Experimental module can
follow it in minor releases while `llm4s-agent` stays frozen. Keeping HTTP out lets every server (the example
service, the server project, an http4s or Pekko application) use it. This is AG-UI's decision 1.

**Rejected.** *A package in `llm4s-agent`*: ties the frozen module to the protocol. *Only in the server project*:
every llm4s server would repeat the mapping. *A dependency on an HTTP library*: every server would carry it.

### 2. A context is a thread; a task is one turn

**Decision.** A context's `ThreadId` is `A2aScope.threadId(contextId)`: `a2a/<contextId>` when unscoped, and
`a2a/<digest>/<contextId>` under a tenant, the digest the first 16 hex characters of the SHA-256 of the tenant id's
length, a colon, the tenant id and the principal, as UTF-16 code units. The client chooses the context id, so it is never the thread id itself: within a tenant one
principal's context cannot name another's thread, and no context names a thread the application created outside A2A
(review of #3554). The derivation needs no stored binding, so it holds across a restart. A message without a
`contextId` starts a new context (a random UUID); a context id must match `[A-Za-z0-9._:-]{1,128}`. A task is one turn on
its context: created by a message without a `taskId`, it runs until the turn completes, fails or is canceled, across
as many runs as it takes to answer its interrupts. The task id is the adapter's own UUID, not an llm4s `RunId`,
because a resumed task runs again under a new run id.

**Reasoning.** A2A's context groups related tasks and messages; an llm4s thread holds a conversation's history and
its checkpoints. A2A's task ends at a terminal state and may pause in input-required; an llm4s turn ends at an answer
and may pause suspended. The two line up, and the thread owns the history, so the adapter keeps none and `GetTask`
answers no `history`.

**Rejected.** *Task id = run id*: a resume starts a new run, so the client's task id would change. *A queue entry per
task* (the issue's "task ↔ queue entry/run"): see decision 3.

### 3. Runs execute in the process that holds the request

**Decision.** `SendMessage` starts the turn (`Agent.start` / `startResume`) and blocks until it ends or suspends,
then answers the task. `SendStreamingMessage` streams it (`Agent.stream` / `streamResume`). `returnImmediately: true`
answers `SendMessage` with the working task at once and settles it on a thread of its own, so `GetTask` and `CancelTask`
follow it; `SendStreamingMessage` ignores it (A2A 3.2.2). It was refused with `UnsupportedOperation` until slice A2's
first step; that step runs the turn in this process, and the queue below takes it over with the durable store.

**Reasoning.** This is AG-UI's settled point 1: live events never cross runtimes, so a streamed answer needs the run
in the receiving process. A queued run (`RunSubmitter`) can be followed only at durable fidelity, which is enough for
`returnImmediately` and `SubscribeToTask`, both slice A2.

### 4. Streaming: the task, the answer as one artifact, the status

**Decision.** A streamed task writes, in order: the `task` (working); one `artifactUpdate` per non-empty `TextDelta`
on the artifact `<taskId>-answer` named `answer`; the whole answer once more (`append: false`, `lastChunk: true`)
when the turn ended with one; the final `statusUpdate`. A delta after a `ModelCallStarted`, or with a new attempt,
replaces the artifact (`append: false`); the rest append. Every response carries the request's id. The run's events
are held until the task has been written, and every write goes through one lock.

**Reasoning.** A turn may call the model several times (text, a tool call, more text), and a retried call discards
its earlier text; A2A's replace-by-id semantics express both with no llm4s-specific event, and the final
`lastChunk` makes the artifact exactly the turn's answer, also when an output guardrail held the text (sent once)
or the answer was truncated. Reasoning, tool calls and kernel events are not sent: A2A has no event for them, and a
client that wants them speaks AG-UI.

**Client gone.** If `write` throws, the run is cancelled and nothing more is written (the task ends canceled).

### 5. Input-required is `Suspended`; a message on the task answers it

**Decision.** A suspended turn is `TASK_STATE_INPUT_REQUIRED`. Its status message, from the agent, has a text part
and a data part `{"interrupts": [...]}`, one entry per pending interrupt with `id` and `kind`:

| `kind` | From | Other fields | Answer |
|---|---|---|---|
| `approval` | `Suspension.approvals` | `toolCallId`, `tool`, `arguments`, `reason` | `{"decision": "approve"}`, `{"decision": "reject", "reason": "..."}` (a default reason when none), `{"decision": "edit", "arguments": {...}}`; mapped to `ApprovalDecision` |
| `question` | `questions`, `middlewareQuestions` | `toolCallId` and `tool` for a tool's, `question`, and `answerSchema` when the tool declares one | the value, as the tool's answer type reads it |
| `breakpoint` | `breakpoints` | `node`, `phase`, the held call's `toolCallId` and `tool` | ignored: an agent's breakpoint only proceeds |
| `delegated` | `delegated` | `agent`, `request` (the child interrupt's `kind` and that kind's fields; nothing of the child run) | the answer `request.kind` takes, by composite id |

A message with the task's `taskId` answers them with a data part `{"answers": {"<id>": <answer>}}`; with no such
part, a task waiting on exactly one question takes the message's text as the answer, so a plain chat client can
reply. A partial answer leaves the rest pending (input-required again). The answers are checked before anything
runs: an unknown id, a bad decision or a missing answers part is `InvalidParams`, and the task stays input-required.
A new message without the `taskId` on that context is refused, naming the waiting task. The claim on the task is
atomic, so two answers racing resume it once.

**Reasoning.** A2A's input-required carries no structure of its own; a data part is the protocol's way to carry it.
The decision vocabulary is plain JSON a remote agent can write, where `ApprovalDecision`'s upickle encoding is an
llm4s detail.

**Rejected.** *Free text for approvals ("yes")*: ambiguous. *Answering only by text*: cannot answer several
interrupts.

### 6. Outcomes

| Turn ended | Task state | Status message | Artifact |
|---|---|---|---|
| `Completed(answer)` | `COMPLETED` | none | the answer |
| `Truncated(partial)` | `COMPLETED` | "cut off at the model's output limit" | the partial answer |
| `Blocked(guardrail, _)` | `REJECTED` | names the guardrail, never its reason | none |
| `StepLimitReached`, `TokenLimitReached` | `FAILED` | which limit | none |
| `Suspended` | `INPUT_REQUIRED` | the interrupts (decision 5) | none |
| `Left(GraphError.Cancelled)` or `CancelledError` | `CANCELED` | "canceled" | none |
| any other `Left` | `FAILED` | "The task failed.", with the error's message only under `A2aOptions.exposeErrors` | none |

A canceled or failed turn is then abandoned (`Agent.abandon`), so the context takes its next message; A2A has no
operation that would recover it. A step or token limit is a completed llm4s turn but leaves no answer, so a remote
caller is told it failed.

### 7. Cancel

**Decision.** `CancelTask` on a working task calls `AgentRun.cancel`, awaits the run, settles the task canceled and
answers it. The task records its outcome once, whichever of the request's own thread and the cancel gets there
first. A `CancelTask` that arrives while a resume is being started waits for its run, then cancels it. A finished
task is not cancelable.

A task that waits for input is canceled in the adapter only: no llm4s call closes a suspended turn (`Agent.abandon`
refuses one), and rejecting every approval would decide on the user's behalf. So the task becomes `CANCELED`, its
thread stays suspended, and the context takes no further message (`UnsupportedOperation`, telling the client to
start another). A task that waits longer than `A2aOptions.inputTimeout` (a day) is canceled the same way, when it is
next looked at. Without that a client that never answers held a task, with its tool arguments, for ever (review of
#3554).

### 8. Errors

A request that cannot be parsed or is not a single JSON-RPC 2.0 request with a string or number `id` is answered with
the JSON-RPC error for it, under the request's id when it has one. An otherwise well-formed request with no `id`
member is a notification:
nothing runs and `handle` returns `A2aReply.NoReply`. A body longer than `A2aOptions.maxRequestChars` (1,048,576) or
nested deeper than 64 levels is refused before it is parsed (`InvalidRequest`): ujson reads 100,000 nested arrays
but overflows the stack writing them back. A refused start maps to an error a client can act
on: `TenantMismatch` is `InvalidParams` "unknown contextId" (nothing about the other tenant), `ThreadBusy` is
`UnsupportedOperation` "busy", a `ValidationError` or `InvalidResume` is `InvalidParams` with its message,
`PendingInterrupts` or `IncompleteRun` (a turn the server holds no task for, after a restart or a cancel while
waiting) is `UnsupportedOperation` telling the client to start a new context; anything
else is `InternalError` with a generic message unless `exposeErrors`. Batches are refused (`InvalidRequest`): A2A
defines none.

### 9. Authentication and tenancy

**Decision.** The adapter authenticates no one. Each request comes with an `A2aScope`, `Tenant(tenantId, principal)`
or `Unscoped`, which the server derives from the request's authentication; it has no default. Each run gets a fresh
`RunConfig` with both, so the agent's own tenant checks apply to the context, and each task remembers the scope
that created it, tenant and principal: in any other `GetTask`, `CancelTask` and a message on the task answer
`TaskNotFound`, and a context's thread is derived from the scope (section 2). `Unscoped` requests are one caller. The card
carries the server's own security schemes and requirements (slice A4), which tell a client what to present; the server
still enforces them.

### 10. What the server remembers

Tasks live in the `A2aServer`, at most `A2aOptions.maxTasks` (10,000 by default): past that the oldest finished task
is forgotten; a task that is working or waits for input never is, and when every task is one of those a new task is
refused (`InternalError`) until one ends or times out (section 7). At most `A2aOptions.maxTasksPerTenant` (1,000) of
them belong to one tenant, its principals together: past that its own oldest finished task is forgotten, and only its
own new task is refused when none has finished. A full server forgets a task of the tenant that adds one first.

A restart forgets every task, while the threads
stay in the agent's checkpointer: a client keeps a context that was at rest, but one whose turn was suspended or cut
short takes no further message (section 8). A durable task store is slice
A2's, with the queue.

## Public API (slice A1)

All `@Experimental`, in `org.llm4s.agent.a2a`.

```scala
final class A2aServer private (agent: Agent, val card: A2aAgentCard, options: A2aOptions):
  def handle(body: String, scope: A2aScope, version: Option[String]): A2aReply                // slice A4
object A2aServer:
  def apply(agent: Agent, card: A2aAgentCard, options: A2aOptions = A2aOptions.default): Result[A2aServer]

enum A2aReply:
  case Single(json: String)
  case Events(write: (String => Unit) => Unit)
  case NoReply

enum A2aScope:
  case Tenant(tenantId: TenantId, principal: Principal)
  case Unscoped
  def threadId(contextId: String): ThreadId

final case class A2aOptions private (exposeErrors: Boolean, maxTasks: Int, inputTimeout: FiniteDuration,
  maxRequestChars: Int, maxImmediateTasks: Int, maxTasksPerTenant: Int)                         // growth-prone
final case class A2aAgentCard private (name: String, description: String, url: String, version: String,
  skills: Vector[A2aSkill], provider: Option[A2aProvider], documentationUrl: Option[String],
  iconUrl: Option[String], securitySchemes: Map[String, A2aSecurityScheme],                   // slice A4
  securityRequirements: Vector[A2aSecurityRequirement]):                                      // growth-prone
  def toJson: ujson.Obj
  def validated: Result[A2aAgentCard]
object A2aAgentCard:
  val WellKnownPath: String     // "/.well-known/agent-card.json"
  val ProtocolVersion: String   // "1.0"
  val ProtocolBinding: String   // "JSONRPC"
final case class A2aSkill private (id: String, name: String, description: String, tags: Vector[String],
  examples: Vector[String])                                                                   // growth-prone
final case class A2aProvider private (organization: String, url: String)

enum A2aSecurityScheme:                                                                       // slice A4
  case ApiKey(location: A2aApiKeyLocation, name: String, description: Option[String])
  case HttpAuth(scheme: String, bearerFormat: Option[String], description: Option[String])
  case OAuth2(flow: A2aOAuthFlow, metadataUrl: Option[String], description: Option[String])
  case OpenIdConnect(url: String, description: Option[String])
  case MutualTls(description: Option[String])
enum A2aApiKeyLocation:
  case Header, Query, Cookie
enum A2aOAuthFlow:                          // the flows A2A 1.0 does not deprecate
  case AuthorizationCode(authorizationUrl: String, tokenUrl: String, scopes: Map[String, String],
    pkceRequired: Boolean, refreshUrl: Option[String])
  case ClientCredentials(tokenUrl: String, scopes: Map[String, String], refreshUrl: Option[String])
  case DeviceCode(deviceAuthorizationUrl: String, tokenUrl: String, scopes: Map[String, String],
    refreshUrl: Option[String])
final case class A2aSecurityRequirement private (schemes: Map[String, Vector[String]]):
  def and(scheme: String, scopes: Vector[String]): A2aSecurityRequirement

object A2aSse:
  val ContentType: String       // "text/event-stream"
  def frame(json: String): String
```

## Slice plan

| Slice | Delivers |
|---|---|
| **A1** (this) | The module and its checklist; the card; JSON-RPC handling; `SendMessage`, `SendStreamingMessage`, `GetTask`, `CancelTask`; input-required and resume; tenancy; offline specs. |
| **A2** queue and durability | `returnImmediately` (in process first, built; the queue later: decision 3) and `SubscribeToTask` (on the in-memory store first, built: the task, then its answer and status; with no text deltas, specification 3.5.2, every stream of a task gets the same events, is not met yet) over `RunSubmitter` (a task as a queue entry, cancel as `RunSubmitter.cancel`, durable-fidelity streaming); a durable task store (task id to thread and entry), which `ListTasks` (built on the in-memory store, paged by the time of a task's last status) then reads; `historyLength` read from the thread. |
| **A3** client side | A remote A2A agent as a tool (`A2aTool`: a message in, the artifact's text out) and as a subagent; its card fetched and validated; its failures as `GraphError`s (unreachable and `FAILED` a tool error the model sees, `REJECTED` a refusal, `INPUT_REQUIRED` a question raised in the calling thread, cancel propagated as `CancelTask`); the wire model made public. |
| **A4** example and auth | `POST /a2a` and the well-known card in `modules/deploy-service` (built); the card's `securitySchemes` and `securityRequirements` (built); the `A2A-Version` header (`VersionNotSupported` for anything but 1.0; built); the parity row moved to *Supported*. |
| **A5** the rest | Push notifications; file parts (`raw`, `url`) as media content parts; extensions; the REST binding. |

## Slice A3, first step: the client

`A2aClient` (built) is what `A2aTool` stands on: card, send, stream, cancel. It also answers a question of the remote
agent (`answer`, only while that question is still open) and waits for a task (`await`). It signs in nowhere:
`AUTH_REQUIRED` is the error `SignInRequired`, and `signedIn` only waits until the agent has seen the sign-in. It refuses
an endpoint for one tenant.

- **The card is untrusted, and credentials follow it.** The endpoint it names must be https (or loopback) and on the
  origin the card came from, unless the application allows another. This is Google ADK's rule; the A2A SDKs use the URL
  as it is.
- **Limits of its own.** Core's client gives up after 10 seconds without a byte, less than the 15 seconds between a
  server's keep-alives. There is a short limit for the card, `GetTask` and `CancelTask`, one for the silence in a stream,
  and one for the call.
- **A lost stream is never an answer.** The client asks for the task once with `GetTask`; an unfinished one is an error
  that names its state and id, not retryable, since the message was received. Following it further needs
  `SubscribeToTask` (A2).
- **An interrupt cancels.** That is how llm4s cancels work. Core's client sends nothing from an interrupted thread, so
  `CancelTask` has a thread of its own and a short limit.
- **The wire model stays `private[a2a]`.** `A2aAnswer`, `A2aUpdate`, `A2aTaskState` and `A2aError` are what a caller
  needs of it.

## Slice A3, second step: the tool

`A2aTool` (built) is a remote agent as an `AgentTool`: a message in, the answer's text out.

- **The application writes the tool's name and description.** The card's would be another party's words in the place
  where a model looks for instructions.
- **A failure is an error the model sees,** a refused task too: the run can go on without the remote agent. `Fatal` is
  only for a cancellation. One run of the tool sends the message once, since the agent may have acted
  on it. A call that runs again (`recover`, a retrying wrapper) sends it again with the same `messageId`, the call's
  `idempotencyKey` (spec 3.3.1), which only an agent that checks the id will notice.
- **No task is left behind.** Cancelling the run or passing the tool's timeout interrupts the call, and the client sends
  `CancelTask`. The tool sends it for a task that broke off, or waits for input or a sign-in, as well.
- **`INPUT_REQUIRED` is an error for now,** with the question in it. Raising it as a question in the calling thread is the
  next step; until then a task that nobody can answer must not wait.
- **Each call is a conversation of its own.** Keeping one across calls needs the `contextId` in the thread's state, and a
  choice of who may continue it.

## Prior art

- **LangGraph Platform** serves A2A at `/a2a/{assistant_id}`
  ([docs](https://docs.langchain.com/langsmith/server-a2a)), one endpoint per assistant on its hosted server. llm4s
  ships the mapping as a library a server embeds, and maps input-required onto its suspensions with a structured
  answer.
- **AG-UI** (#2451) is the sibling adapter for front ends; the two share the placement and the in-process rule, and
  differ in what they send: AG-UI sends reasoning, tool calls and state; A2A sends the answer and the task's status.

## Breaking changes

None. A new Experimental module; no existing module changes.
