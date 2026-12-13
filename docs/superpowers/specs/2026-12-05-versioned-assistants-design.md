# Versioned assistants: configuration versions over a fixed graph

Issue #2448. Deferred by Stage 5's Decision 11 (`2026-10-20-stage-5-production-design.md`); the parity row is
"Versioned assistants" in `docs/reference/agent-platform-parity.md`. This document settles the issue's four open
questions and slices the work. Slice A1 is built with it.

## Intent

An assistant is a named configuration of an agent graph - prompt, model, tool selection, settings - where every
update is a new version and any version can be made the active one, a rollback included, without a deploy. LangGraph
Platform's [assistants](https://docs.langchain.com/langsmith/assistants) are the prior art.

### Goals

1. Create, update, stage, activate and roll back an assistant by a call, with every version kept.
2. Every instance that opens the same store runs the same active version, from its next call after an activation.
3. A thread is never continued by a graph that cannot restore it: versions compose with the graph-version checks
   the runtime and the Stage 5 workers already make.
4. No new dependency, no core change.

### Non-goals

- Versioning the graph. An agent's graph is Scala code; a new graph is a deploy.
- An HTTP API for assistants: the server project (Stage 5 Decision 2).
- Deleting assistants or versions (see decision 2).

## What exists today (checked against the code, 2026-12-05)

- An agent is code named by its `AgentId`, which is also its graph's id; a thread's checkpoints record the graph id
  and version (`GraphSnapshot.graphId`, `graphVersion`).
- The graph version (`AgentBuilder.fingerprint`) covers the agent's id, system prompt, max steps, tools, middleware,
  handoffs and response format. It does **not** cover completion options, streaming, breakpoints or the client: those
  are rebound when a thread is restored.
- A thread in flight (suspended, or `Running` after a crash) restores only into the same graph version; a thread at
  rest into a changed graph too, unless a node it was built with or a key it holds is gone (design 4.29;
  `CompiledGraph.canContinue`). Anything else is `GraphError.RestoreRejected`.
- A Stage 5 worker takes only entries whose agent it has at a graph version that can restore them (W2), so a rolling
  upgrade leaves in-flight runs to old workers. A worker holds one `Agent` per `AgentId` (`AgentWorker.apply`).

## Decisions

### 1. Configuration only, over a fixed graph

**Decision.** A version is data: `AssistantConfig(systemPrompt, model, tools, settings)`, every field optional, with
`settings` a string map for anything else. The graph is an `AssistantTemplate(agentId)(config => Result[Agent])`:
code that builds the agent from a configuration - choosing a client by `model`, tools by name from its own catalog,
reading `settings`. `Assistants` builds a version's agent before storing it, so a configuration the template refuses
(an unknown model or tool) never becomes a version, and refuses a template that builds another agent id or builds
versions on different `GraphRuntime`s (their threads would not be shared).

**Reasoning.** The issue's own suggestion: graphs are Scala code. Keeping `model` and `tools` as names the template
resolves keeps clients, credentials and tool handlers out of the store.

**Rejected.** *Versioning `CompletionOptions` and a provider config directly*: the store would hold types that grow
with core, and credentials. A template reads `settings` for them.

### 2. Versions in a store; one active per assistant; read on every call

**Decision.** An `AssistantStore` SPI (`create`, `addVersion(activate)`, `activate`, `assistant`, `version`,
`versions`, `assistants`) with an in-memory reference store and `AssistantStoreContract` in `llm4s-agent-testkit`.
Versions are numbered 1, 2, 3 in the order added, each add taking the next number atomically, and are never changed
or removed, but for `activatedAt`: the store sets it, by its clock, the first time a version becomes the active one
(created or added active, or activated) and keeps it from then on, so `None` is a version that was staged and has
never been active (decision 3 reads it). `Assistants` reads the active version from the store on every `agent` / `agentFor` call and keeps each
version's built agent (versions are immutable), so an activation on one instance is what every instance runs from its
next call. `update(id, config)` activates the new version; `update(..., activate = false)` stages one for a later
`activate`. Assistants are not tenant-scoped: like agents, they are deployment configuration.

**Reasoning.** "Every instance seeing a change" needs a shared row, as schedules did (scheduled-runs decision 1);
reading the active pointer per call needs no notification channel. Never removing versions keeps decision 3 total:
every thread an assistant ran has a version that can finish it.

**Rejected.** *Assistants in `application.conf`*: a change is a deploy, and instances disagree mid-roll. *A
compare-and-set on update*: two concurrent edits each make a version and neither is lost; the last activation wins
and the other remains one `activate` away. *Delete*: a later slice, with what it means for threads still in flight.

### 3. Threads in flight: pinned to their graph version, moved at their next turn

**Decision.** `agentFor(id, threadId)` answers the agent to run, resume or recover a thread with: the active
version's when its graph can take the thread on (a new thread, a thread at rest, or one in flight at the same graph
version), otherwise the newest version that has been active and whose graph can take the thread, otherwise the active
version's `RestoreRejected`. So a thread at rest moves to the active version at its next turn; a suspended thread
finishes its turn on a version at its own graph version - the version it started on when the prompt or tools changed,
the active one at once when only the model or settings did.

A staged version (`update(..., activate = false)`, never activated) serves no thread until it is activated: it has no
`activatedAt`, so the fallback passes over it even when its graph matches the thread's, and it runs only through
`agent(id, version)`. Otherwise, with v1 active and a thread suspended on it, v2 activated with another prompt and v3
staged with v1's prompt and an untried model, the thread would resume on v3. The accepted limit: a version that was
activated and then rolled back has been active, so it can still finish threads in flight on its graph. A store
failure, or a version its template no longer builds, met during the fallback is returned as it is: `RestoreRejected`
means every candidate was reached and none can take the thread.

**Reasoning.** It is the runtime's own rule (decision 3 adds no per-thread state): an in-flight thread restores only
into its graph version, and its stored state already names it. The one thing the graph version cannot say is whether
a version was ever meant to serve threads, which is what `activatedAt` records; it is in slice A1 so that A2's
SQLite and PostgreSQL schemas have it from their first step. Pinning a thread for life would need a per-thread record and
would leave long threads on a rolled-back prompt forever; moving everything at once is not possible for a thread in
flight.

**Rejected.** *Recording the version in thread metadata*: a top-level start replaces a thread's metadata, so it would
clobber the caller's; and the graph version already answers the question. Stamping metadata for listing an
assistant's threads is a later slice.

### 4. Graph-version routing (W2) and the busy-thread policies

**Decision.** Unchanged in slice A1. An activation is not a deploy: every instance holds every version's agent, so W2's
"leave it for a worker that can" never applies between versions of one assistant. Busy-thread policies apply to the
thread, whichever version runs it. Queued runs of an assistant (slice A3) resolve the agent through `agentFor` when an
entry is taken, not when it is submitted, so a queued entry runs on the version active when it starts.

## Slices

| Slice | What | Status |
|---|---|---|
| A1 | `AssistantId`, `AssistantConfig`, `Assistant`, `AssistantVersion`, `AssistantStore`, `InMemoryAssistantStore`, `AssistantTemplate`, `Assistants`, `AssistantStoreContract` | This change |
| A2 | SQLite and PostgreSQL assistant stores, one schema step each, passing the contract | Later |
| A3 | Queued runs of an assistant: entries naming an assistant, resolved by `agentFor` when taken | Later |
| A4 | Thread metadata naming the assistant and version; listing an assistant's threads; delete | Later |

## Stability

Every new type is `@Experimental`. `AssistantConfig`, `Assistant` and `AssistantVersion` are growth-safe (private
constructors, `apply`, `with*`).
