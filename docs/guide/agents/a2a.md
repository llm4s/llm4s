---
layout: page
title: A2A (Agent2Agent)
description: "Serve an LLM4S agent over the A2A (Agent2Agent) protocol and call a remote one: the agent card, tasks, streamed answers, input-required, cancel."
search_title: "Serve a Scala agent over A2A (Agent2Agent)"
nav_order: 18
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent-a2a
since: 1.2.0
cites_open_issues: [2450]
---

# A2A (Agent2Agent)
{: .no_toc }

Let any [A2A](https://a2a-protocol.org) client call your agent: another agent, an orchestrator, the A2A inspector.
`llm4s-agent-a2a` (Experimental) speaks A2A 1.0 over its JSON-RPC binding; your HTTP server passes it request bodies
and writes back what it returns.

1. TOC
{:toc}

---

## Add the module

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-a2a" % llm4sVersion
```

It depends on `llm4s-agent` only, and on no HTTP library.

## Serve an agent

Describe the agent in an `A2aAgentCard`, build an `A2aServer` over it, and route two things to it: `GET
/.well-known/agent-card.json` answers `card.toJson`, and `POST` on the card's `url` answers `handle`.

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.a2a._
import org.llm4s.agent.graph.{ Principal, TenantId }
import org.llm4s.types.Result

def a2aServer(agent: Agent): Result[A2aServer] =
  A2aServer(
    agent,
    A2aAgentCard("Orders", "Answers questions about orders", "https://agents.example.com/a2a")
      .withSkills(Vector(A2aSkill("status", "Order status", "Looks up an order's status", tags = Vector("orders"))))
  )

/** What your HTTP framework gives a route to write with. */
trait Response:
  def json(body: String): Unit         // 200, application/json
  def noContent(): Unit                // 204, no body
  def openEvents(): Unit               // 200, text/event-stream
  def write(frame: String): Unit       // one SSE frame, flushed

// POST /a2a, after your server has authenticated the caller; `version` is the request's A2A-Version header
def route(
  server: A2aServer,
  body: String,
  version: Option[String],
  tenant: String,
  user: String,
  response: Response
): Unit =
  server.handle(body, A2aScope.Tenant(TenantId(tenant), Principal(user)), version) match
    case A2aReply.Single(json) => response.json(json)
    case A2aReply.Events(write) =>
      response.openEvents()
      write(json => response.write(A2aSse.frame(json)))
    case A2aReply.NoReply => response.noContent() // a JSON-RPC notification: nothing ran
```

`A2aServer` validates the card (absolute http(s) URLs, no blank field, unique skill ids, declared security schemes).
The card advertises one interface, the card's `url` over `JSONRPC` at protocol version `1.0`, with streaming and
without push notifications.

The `url` is what clients connect to, and a valid card does not prove that they can. A host name with an underscore is
accepted, because a Docker Compose service may have one (`http://agent_service:8080/a2a`), but keep it to plain HTTP
inside a network whose clients take it: Java's own `java.net.http.HttpClient`, for one, refuses such a URL. Over TLS,
or for clients you do not control, use a DNS host name of letters, digits and hyphens
(`https://agents.example.com/a2a`).

**Authentication is the server's.** The adapter reads no credential. Pass the caller's tenant and principal as
`A2aScope.Tenant` (each run gets them in its `RunConfig`, so the agent's tenant checks apply), or `A2aScope.Unscoped`
for a single-tenant server. A task and a context belong to the scope that created them, tenant and principal both:
another principal of the same tenant gets `TaskNotFound` for the task, and the same `contextId` from them is a
different thread. Every `Unscoped` request is the same caller, so use it only where each caller may see the others'
tasks.

**Say on the card how clients authenticate.** `withSecuritySchemes` names the ways, `withSecurityRequirements` the
alternatives a client has: it satisfies one of them, with every scheme that one names.

```scala
import org.llm4s.agent.a2a._

val orders = A2aAgentCard("Orders", "Answers questions about orders", "https://agents.example.com/a2a")
  .withSecuritySchemes(
    Map(
      "oauth" -> A2aSecurityScheme.OAuth2(
        A2aOAuthFlow.ClientCredentials("https://auth.example.com/token", Map("orders:read" -> "Read orders"))
      ),
      "key" -> A2aSecurityScheme.ApiKey(A2aApiKeyLocation.Header, "X-API-Key")
    )
  )
  // a token with this scope, or the API key; `.and(...)` would ask for both
  .withSecurityRequirements(
    Vector(A2aSecurityRequirement("oauth", Vector("orders:read")), A2aSecurityRequirement("key"))
  )
```

The other schemes are `HttpAuth` (`HttpAuth("Bearer")`), `OpenIdConnect` and `MutualTls`. The card only tells clients
what to send: your server checks it on every request, answers 401 without it, and calls `handle` after that. Anyone can
read the card, so put no credential on it. `A2aServer` refuses a card whose requirement names a scheme it does not
declare, or an OAuth scope that the scheme's flow does not list.

**Pass on the client's `A2A-Version`.** `handle` answers `VersionNotSupported` to any version but 1.0 and runs
nothing. As A2A has it, a missing or empty version means 0.3, and a patch number is ignored. A client may also send the
version as a request parameter of the same name. A caller in the same process passes
`Some(A2aAgentCard.ProtocolVersion)`.

**Cap the request body in your server.** `handle` refuses a body longer than `A2aOptions.maxRequestChars` (1,048,576
characters) or nested deeper than 64 levels, with `InvalidRequest` and before parsing it, but by then your server has
read it.

## How A2A maps onto an agent

| A2A | LLM4S |
|---|---|
| context (`contextId`) | a thread, `scope.threadId(contextId)`: `a2a/<contextId>`, or `a2a/<digest of tenant and principal>/<contextId>`; a message without a `contextId`, or with an empty one, starts a new one |
| task | one turn on the thread, from the user's message to its answer, across the runs that answer its interrupts |
| `SendMessage` | runs the turn here and answers the task when it ends or needs input; with `returnImmediately: true` it answers the working task at once, the turn goes on in this process, and `GetTask` and `CancelTask` follow it; input guardrails run before that answer, so a slow one delays it |
| `SendStreamingMessage` | the task, then the answer's text as artifact updates, then the final status; it ignores `returnImmediately`, as A2A 3.2.2 has it |
| `SubscribeToTask` | for a task that has not finished: the task, then, if it is working, its whole answer and final status when the turn ends (no text deltas); a task waiting for input is sent and the stream ends; a finished one is refused (`UnsupportedOperation`), so read it with `GetTask`; a client that leaves does not cancel the run. A lost `SendStreamingMessage` stream cancels its run, so this is mainly for `returnImmediately`. A subscriber gets no text deltas, so it does not yet receive the same events as the other streams of a task (specification 3.5.2) |
| `TASK_STATE_INPUT_REQUIRED` | the turn is `Suspended`: approvals, questions, breakpoints, a subagent's interrupts |
| a message with the task's `taskId` | `Agent.resume` with the answers it carries; an empty `taskId` counts as none, and starts a new task |
| `CancelTask` | `AgentRun.cancel`, then the turn is abandoned so the context takes its next message; on a task waiting for input, [see below](#answering-approvals-and-questions) |
| `GetTask` | the task as this server remembers it; the history stays in the thread, so `historyLength` has nothing to limit |
| `ListTasks` | the caller's tasks this server remembers, [see below](#listing-tasks) |

A message's text parts, and its data parts as JSON, joined by newlines, are the turn's query. File parts (`raw`,
`url`) are refused with `ContentTypeNotSupported`.

How a turn ends:

| Turn | Task state | Artifact `answer` |
|---|---|---|
| completed | `TASK_STATE_COMPLETED` | the answer |
| truncated at the output limit | `TASK_STATE_COMPLETED`, the status message says so | the partial answer |
| blocked by a guardrail | `TASK_STATE_REJECTED`, the status message names the guardrail | none |
| step or token limit reached | `TASK_STATE_FAILED` | none |
| suspended | `TASK_STATE_INPUT_REQUIRED` | none |
| canceled | `TASK_STATE_CANCELED` | none |
| failed | `TASK_STATE_FAILED`, "The task failed." | none |

An error's own message is shown only with `A2aOptions(exposeErrors = true)`, because it can name internals.

## Streaming

A streamed task writes the `task` (working), then an `artifactUpdate` per chunk of the answer on the artifact
`<taskId>-answer`, then the whole answer once more (`append: false`, `lastChunk: true`), then the final
`statusUpdate`. When the agent calls the model again (after a tool call, or on a retry), the next chunk replaces the
artifact (`append: false`), so a client that follows A2A's append rules always shows the current answer. Build the
agent `.withStreaming()` for chunks; without it the answer comes once, at the end. With an output guardrail the
answer is held until it passes, as for [any listener](streaming#guarded-answers).

If the client goes away (your `write` throws), the turn is cancelled.

## Answering approvals and questions

A suspended turn's task is input-required. Its status message has a data part listing what it waits on:

```json
{"interrupts": [
  {"id": "...", "kind": "approval", "toolCallId": "c1", "tool": "refund", "arguments": {"order": "42"}, "reason": "..."},
  {"id": "...", "kind": "question", "toolCallId": "c2", "tool": "confirm", "question": {"prompt": "Which card?"},
   "answerSchema": {"type": "object", "properties": {"card": {"type": "string"}}, "required": ["card"]}}
]}
```

A tool's question has an `answerSchema`, the JSON Schema of its answer, when the tool
[declares one](agent-tools#give-the-answer-a-schema). Declare it where a client you do not write has to answer.

The message's text part repeats a question that is a text or has a text `prompt`, for a client that shows only text.

Answer with a message on the task (its `taskId`) carrying a data part:

```json
{"answers": {
  "<approval id>": {"decision": "approve"},
  "<question id>": {"card": "visa"}
}}
```

| `kind` | Answer |
|---|---|
| `approval` | `{"decision": "approve"}`, `{"decision": "reject", "reason": "..."}` or `{"decision": "edit", "arguments": {...}}` |
| `question` | the value the tool's answer type reads |
| `breakpoint` | anything: an agent's breakpoint only proceeds |
| `delegated` (a subagent's) | the answer its `request.kind` takes |

A subagent's interrupt names the subagent and what it waits on, described as that kind is above:
`{"id": "...", "kind": "delegated", "agent": "researcher", "request": {"kind": "approval", "tool": "refund", ...}}`.

A task that waits on a single question also takes a plain text reply as its answer. Answering some interrupts leaves
the rest pending, and the task input-required again. An unknown id or a bad decision is refused (`InvalidParams`)
before anything runs, and the task keeps waiting. An answer to a tool's question that the tool cannot read is taken,
and the model sees the error as the call's result. See [Human Review](human-review) for where interrupts come from.

`CancelTask` on a task waiting for input cancels the task, and so does waiting longer than
`A2aOptions.inputTimeout` (a day). Either way the thread stays suspended, because only an answer continues a suspended
turn, so that context takes no further message (`UnsupportedOperation`) and the client starts another. To decline and
keep the conversation, answer with a rejection.

## Listing tasks

`ListTasks` answers the tasks the server remembers for the request's scope, tenant and principal both, the latest
updated first. `contextId`, `status` and `statusTimestampAfter` filter them; `pageSize` is 1 to 100, 50 by default.
`totalSize` counts every task that matches. While there are more, `nextPageToken` is not empty: send it back as
`pageToken`, with the same filters, for the next page.

```json
{"jsonrpc": "2.0", "id": 1, "method": "ListTasks",
 "params": {"status": "TASK_STATE_INPUT_REQUIRED", "pageSize": 20}}
```

A listed task has no `artifacts` unless the request sets `includeArtifacts`. A task whose status changes while a
client pages moves to the front: no page repeats an unchanged task or skips one, and a new first page shows what
changed. A filter the server cannot read is refused with `InvalidParams`.

## What the server remembers

Tasks are held in the `A2aServer`, up to `A2aOptions.maxTasks` (10,000): past that the task that finished longest ago
is forgotten. A task working or waiting for input is never forgotten: when all 10,000 are, a message that would start
another is refused (`InternalError`) until one finishes, is canceled or times out waiting for input.

One tenant may have up to `A2aOptions.maxTasksPerTenant` (1,000) of them, its principals together, so that it cannot take
every place. Past that its own oldest finished task is forgotten, and when none has finished only that tenant's message
is refused. When the server is full, a tenant's own finished task is forgotten before another tenant's. `Unscoped`
requests have `maxTasks` alone.

A message with `returnImmediately` holds no server thread while its run goes on, so the server also bounds those:
`A2aOptions.maxImmediateTasks` (100) may run at once, and a message past that is refused (`InternalError`) before its
run starts, until one of them ends. The limit is one for the whole server, shared by every tenant and principal. A task started that way lives in this process: stopping the server cuts it short,
and a restart forgets it.

A restart forgets the tasks; the threads, in the agent's checkpointer, remain. A context that was at rest takes its
next message as before. One whose turn was waiting for input or cut short takes none: its task id answers
`TaskNotFound` and a message on the context `UnsupportedOperation`, telling the client to start a new context. A
durable task store is a later slice.

## Try it: the example service

`modules/deploy-service` serves the card and the endpoint, over a demo model that needs no provider or key:

```bash
sbt deployService/run    # LLM4S_SERVICE_APPROVAL=true asks before each tool call

curl localhost:8080/.well-known/agent-card.json
curl -N localhost:8080/a2a -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' -d '{
  "jsonrpc": "2.0", "id": 1, "method": "SendStreamingMessage",
  "params": {"message": {"role": "ROLE_USER", "messageId": "m1", "parts": [{"text": "hello"}]}}}'
```

An A2A 1.0 client pointed at `http://localhost:8080` works the same way: it reads the card and follows its `url`. Set
`LLM4S_SERVICE_A2A_URL` when clients reach the service at another address. `X-Tenant-Id` names the tenant. It is
**not authentication**, and every caller of a tenant is the same principal, so each can read the others' tasks: the
example shows the wiring, not a production server. Tasks live in one process, so with several instances a client's
requests must reach the one that holds its task.

A streamed reply sends a keep-alive comment every 3 seconds (`llm4s.deploy-service.a2a.keepAlive`), which finds a client
that left and cancels its turn (for `SubscribeToTask` it only ends the stream). It also keeps a client from giving up while a tool works quietly: the official Python
client (`a2a-sdk`) stops after 5 seconds without data unless its HTTP client is given a longer timeout. Send one in your
own server too, more often than your clients' read timeout. A call that is not streamed sends nothing until the turn is
over, so for a slow tool that client needs streaming or a longer timeout.

## Call a remote agent

`A2aClient` is the other direction: it calls an A2A 1.0 agent, an llm4s one or not, over core's `Llm4sHttpClient`.

```scala
import org.llm4s.agent.a2a._
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result

def orderStatus(http: Llm4sHttpClient, token: String): Result[A2aAnswer] =
  for
    client <- A2aClient.connect(
      "https://agents.example.com",
      http,
      A2aClientOptions(headers = Map("Authorization" -> s"Bearer $token"))
    )
    answer <- client.send("Where is order 17?")
  yield answer // answer.text, or a question when answer.state is InputRequired
```

`connect` reads the card at `/.well-known/agent-card.json` under the URL and checks it before anything else is sent. The
card is another party's text, and your headers go where it points, so its endpoint must be `https` (or a loopback host)
and on the card's own origin. `withAllowedOrigins` allows another, `withAllowInsecureHttp` plain `http`. The value of a
header with a credential's name, such as `Authorization`, is masked in the errors the client returns.

`http` must not follow redirects: one would take your headers past these checks. The client of `Llm4sHttpClient.create()`
and `SttpLlm4sHttpClient` follow none. An sttp backend built over an HTTP client that follows redirects itself still
would, so leave that client's redirect policy at `NEVER`.

`client.stream(text)(onUpdate)` tells you what the agent does meanwhile: first `Started` with the task's id, when the
agent streams, then text and statuses. Pass an answer's `contextId` with the next message to go on with the
conversation.

| The remote task | What `send` and `stream` return |
|---|---|
| completes, or the agent replies with a plain message | `A2aAnswer`, its `text` the artifacts' text; parts that are not text are named in `otherParts` |
| asks for input | `A2aAnswer` in the state `InputRequired`, with the `question` |
| waits for a sign-in | `Left(A2aError.SignInRequired)`, with the agent's instructions |
| fails, is canceled or refused | `Left(A2aError.NotCompleted)`, with the state and the agent's reason |
| breaks off, or is silent for `idleTimeout` | the client asks once with `GetTask`: the answer if there is one, else `Left(A2aError.NoAnswer)` |

### Answer a question

```scala
import org.llm4s.agent.a2a._
import org.llm4s.types.Result

def myOrder(client: A2aClient): Result[A2aAnswer] =
  client.send("Where is my order?").flatMap { reply =>
    reply.question match
      case Some(question) => client.answer(question, A2aInput.Text("17"), messageId = Some("order-question-1"))
      case None           => Right(reply)
  }
```

`answer` returns what `send` does, so the agent may ask again. `A2aInput.Data` sends JSON, which an llm4s agent needs for
an approval: its question lists what it waits for in `data`. An `A2aQuestion` has a `ReadWriter`: store it, and answer it
later, from another process too. It holds no credential.

- **The same answer twice.** The client looks at the task first, and sends the answer only when that question is still the
  open one; otherwise it returns the task's next question or its result. Give the same `messageId` each time, and the
  agent can drop a repeat too. This is best effort, not "exactly once": two calls at the same moment can both send.
- **The task is gone.** `Left(A2aError.TaskUnavailable)`: the agent has forgotten the task, or does not show it to you. The
  client does not start it again. A2A has no time limit for a waiting task; to give up on one, call `client.cancel(taskId)`.
- **Who may answer** is your application's to check. The answer goes out with this client's headers, whoever gave it, and
  only to the agent that asked.

A sign-in is not a question. Show the person the instructions and whose they are, since another party wrote them; they
sign in there, not through llm4s. Then `client.signedIn(signIn)` waits for the task. It sends no message, takes no
credential, and returns `SignInRequired` again when the agent has not seen the sign-in within `requestTimeout`.

`client.await(taskId)` waits for a task you know, after a `NoAnswer` for instance. One `GetTask` that fails, on a reset
connection for example, ends `await` and `signedIn` with that error. Nothing is lost: the remote task goes on, and you
can call `await` again.

A call blocks its thread. To give up, interrupt that thread: the client cancels the remote task once it knows its id.
`client.cancel(taskId)` does the same from any thread. An agent without streaming names its task only at the end, so
giving up on it drops the connection and no more.

| `A2aClientOptions` | Default | Limits |
|---|---|---|
| `requestTimeout` | 10 seconds | the card, `GetTask` and `CancelTask`; how long `signedIn` waits for the agent to see the sign-in |
| `idleTimeout` | 1 minute | the silence in a stream; keep it above the server's keep-alive, 15 seconds for many |
| `callTimeout` | 10 minutes | one message in all; one wait for a task |
| `maxCardBytes`, `maxResponseBytes` | 1 MiB, 16 MiB | what is read of the card, and of one response |

## Use a remote agent as a tool

`A2aTool` offers a remote agent to your agent's model: the model writes a message, and reads the answer's text.

```scala
import org.llm4s.agent.a2a._
import org.llm4s.agent.graph.tool.AgentTool
import scala.concurrent.duration._

def orders(client: A2aClient): AgentTool[A2aTool.Args] =
  A2aTool(
    client,
    name = "ask_orders",
    description = "Asks the order service's agent about an order. Give the order number.",
    timeout = Some(2.minutes)
  )
```

You write the name and the description. The card has both, but another party wrote them, and a model reads a tool's
description as instructions. The answer is another party's text too: treat it as you would a web page a tool fetched.

| The remote task | What the model reads |
|---|---|
| completes | the answer's text, and the names of parts that are not text |
| fails, is refused, or cannot be reached | an error with the reason, and the run goes on |
| breaks off, or waits for a sign-in | an error; the remote task is cancelled |
| asks for input | an error with what it asked; the tool asks to cancel the remote task, and the model can call again with the answer |

Cancelling the run cancels the remote task, and so does the tool's `timeout`, once the client knows its id. Each call starts a new conversation.

One run of the tool sends the message once. The runtime can run the same call again, though: `recover` after a crash, a
failure or a cancellation, or a retrying wrapper. The message is then sent again with the same `messageId`, which is the
call's `idempotencyKey`. Only a remote agent that checks the id notices the repeat, and A2A does not require it to. Keep
that in mind for an agent that does something which must not happen twice, such as a refund.

## Not yet supported

This is the first slice of [#2450](https://github.com/llm4s/llm4s/issues/2450). Push notifications, the extended card,
security requirements of a single skill, file parts and the REST and gRPC bindings are not supported; and answering a
remote agent's questions through `A2aTool` is a later slice, as is a remote agent as a subagent. The
[design](https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-05-a2a-protocol-design.md) has the
plan.
