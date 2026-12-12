---
layout: page
title: "0.4.1 to 0.5.0 in detail: agents"
description: "The per-change notes for the 0.5.0 agent runtime: durable execution, the Deep Agents harness, middleware, tools and cancellation."
search_title: "LLM4S 0.5.0 agent runtime migration notes"
parent: Migrations
nav_order: 61
cites_issues: all
type: upgrade
---

# 0.4.1 to 0.5.0 in detail: agents
{: .no_toc }

The per-change detail behind [Upgrading from 0.4.1 to 0.5.0](0-4-1-to-0-5-0), for the agent runtime. Start from that
page: it is grouped by what you use and links here.
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Agents](#group-agents)
  - [Stage 3 migration: the Deep Agents harness](#stage-3-migration-the-deep-agents-harness)
  - [Stage 2 migration: durable execution](#stage-2-migration-durable-execution)
  - [Stage 1 migration: agent runtime](#stage-1-migration-agent-runtime)
  - [Agent middleware](#agent-middleware)
  - [Agent tool contract and handoff ids](#agent-tool-contract-and-handoff-ids)
  - [Run API for graph runs](#run-api-for-graph-runs)
  - [Cancellation by interrupt](#cancellation-by-interrupt)
  - [Slice 7: `llm4s-agent` - the agent runtime leaves core](#slice-7-llm4s-agent---the-agent-runtime-leaves-core)
  - [Slice 7: `llm4s-agent-tools` - the built-in tools leave core](#slice-7-llm4s-agent-tools---the-built-in-tools-leave-core)

## Agents {#group-agents}

### Stage 3 migration: the Deep Agents harness {#stage-3-migration-the-deep-agents-harness}

In 0.5.0, except the slices for #1904, #1905, #1908, #1909, #1910, #1913 and #1915, which are in 0.5.1. Stage 3
([#1901](https://github.com/llm4s/llm4s/issues/1901)) builds the harness as middleware
and tools on `AgentBuilder`. Each slice adds its part here as it lands:

- [#1902](https://github.com/llm4s/llm4s/issues/1902), kernel hooks for the harness - state-writing hooks, prompt
  sections, accounted model calls, and a Block that restores the whole turn: [below](#kernel-hooks-for-the-harness-1902).
- [#1934](https://github.com/llm4s/llm4s/issues/1934), restoring a checkpoint after the graph gains a key - which
  shape changes keep a thread restorable: [below](#restoring-after-the-graph-changes-1934).
- [#1903](https://github.com/llm4s/llm4s/issues/1903), tool permissions, timeouts and batch locks:
  [below](#tool-permissions-timeouts-and-batch-locks-1903).
- [#1907](https://github.com/llm4s/llm4s/issues/1907), todos: [below](#todos-1907).
- [#1908](https://github.com/llm4s/llm4s/issues/1908), context management - summarisation and large tool-output
  offload: [below](#context-management-1908).
- [#1911](https://github.com/llm4s/llm4s/issues/1911), semantic memory - the new `llm4s-agent-memory` module and
  `TransactionalMemoryStore`: [below](#semantic-memory-1911).
- [#1914](https://github.com/llm4s/llm4s/issues/1914), typed custom streams: [below](#typed-custom-streams-1914).
- [#1915](https://github.com/llm4s/llm4s/issues/1915), the harness profile and middleware placement checks:
  [below](#harness-profile-and-middleware-placement-1915).
- [#1921](https://github.com/llm4s/llm4s/issues/1921), replay of external effects - `ReplayGuard`, `Checkpointer.effect`
  and `Commit.effects`: [below](#replay-of-external-effects-1921).
- [#1926](https://github.com/llm4s/llm4s/issues/1926), the tenant on a run claim - `ClaimRequest` and `RunClaim`
  carry it: [below](#the-tenant-on-a-run-claim-1926).

Design: `docs/design/typed-agent-runtime/4.22-stage-3-slice-c1-kernel-hooks.md` (§4.22) onwards.

#### Kernel hooks for the harness {#kernel-hooks-for-the-harness-1902}

Issue: [#1902](https://github.com/llm4s/llm4s/issues/1902).

Code that only builds agents with the built-in middleware needs no change. A middleware of your own that overrides
`beforeAgent`, `afterAgent` or `wrapModelCall` does. Source breaks, with no shims:

- **The boundary hooks take a `ModelContext` and return a `BoundaryResult`.** `context.run` is the `RunContext` they
  took before; `context.state` the committed state the task read. Wrap the text, and add an update to keys the
  middleware declares in `writes` if it has one:

  ```scala
  // before
  override def beforeAgent(input: String, context: RunContext): Result[String] = Right(input.trim)
  // after
  override def beforeAgent(input: String, context: ModelContext): Result[BoundaryResult] =
    Right(BoundaryResult(input.trim))
  ```

  `AgentMiddleware.Asking.answered` takes the `ModelContext` too.
- **`wrapModelCall` takes a `ModelContext` and its `next` returns a `ModelResponse`.** A wrapper that passed `next`
  through needs only the new signature. One that read the completion reads `response.completion`; one that changed it
  uses `response.withCompletion(c)`, which keeps the inner wrappers' updates; one that answered without calling
  `next` returns `ModelResponse(completion)`. A wrapper adds writes with `response.addUpdate(update)`.
- **`writes` covers every hook.** An update from any hook may touch only that middleware's own `writes`; any other
  key fails the run with a `ValidationError`.
- **An output Block restores every key the turn wrote.** Before, only the turn's messages, the active agent and the
  transfer were rolled back, and a key a tool or middleware wrote during a blocked turn kept its new value. Now
  every such key returns to its value before the turn; `usage` is kept. A file, sandbox or memory store outside the
  thread state is not restored.
- **Usage counts provider calls.** A retrying wrapper's discarded calls are now in `AgentResult.usage`, and a
  completion a wrapper returned without calling the model (a cache, a reviewed answer) no longer counts as a request.
  `ModelCallCompleted` is one event per provider call, `attempts` that call's attempt number (0 for a hook's own call
  through `ModelContext.accounted`). A hook that calls a model itself - or hands a client to a library that does -
  wraps the client with `context.accounted(client)`, so its calls are counted.
- **`RunEvent.RunFailed` gains `usage`; `RunCancelled` and `RunTimedOut` become case classes with `usage`**: the
  calls of the attempts that committed nothing - a task that failed, or one the cancel or deadline cut short. Match
  them as `RunFailed(message, _)`, `RunCancelled(_)` and `RunTimedOut(_)`; build them as `RunCancelled()`. Events
  stored before decode with `None`.
- **Guardrails take the hook's context.** `Guardrail` gains `validate(value, context: ModelContext)`, defaulting to
  `validate(value)`; `GuardrailMiddleware` calls it. A guardrail of your own that calls a model overrides it to call
  through `context.accounted(client)`; one that combines guardrails passes `context` on. A subclass of
  `LLMGuardrail` that called `evaluateWithLLM(content)` passes the client too: `evaluateWithLLM(content, llmClient)`.
- **An output Block keeps edits made by others.** A key `updateState` changed while the turn waited for review keeps
  the edit; only keys still holding the turn's writes are restored.
- **New hook `promptSections`** adds system-prompt content per request, never stored; together the sections are
  capped by `AgentBuilder.withMaxPromptSectionTokens` (default 8192, four characters a token, measured on the
  rendered prompt, separators included) and to 64 per request, over which the run fails. `LoopAgent` gains `maxPromptSectionTokens` and `TurnState` gains `priorValues`; a stored `TurnState` without
  it decodes.

#### Restoring after the graph changes {#restoring-after-the-graph-changes-1934}

Issue: [#1934](https://github.com/llm4s/llm4s/issues/1934).

Each checkpoint now records its graph's shape (`GraphSnapshot.shape`, `CompiledGraph.shape`), and a restore accepts the
changes the restored run cannot observe (design §4.29). No code change is needed; what is refused changes:

- **Now restored:** a thread at rest (`Completed`, or `Failed` after a Block) into a graph of another `version`, with
  other edges or joins, or more nodes or keys - for an agent, a family with another prompt, or with a tool, middleware
  or handoff added. Any thread into a graph that only gained keys (each reads its initial value) or gained nodes no
  stored node has a static edge or join to.
- **Still refused:** a node removed; a key removed while the thread holds a value for it (finish with the old graph,
  `Remove` the entry, or `forget` the thread); and, for a thread in flight (suspended, or `Running` after a crash),
  another version, a stored node's changed out-edges, or a changed join over stored nodes. Resume or recover such a
  thread with the graph it was written by before changing it.
- **Snapshots written before this change** carry no shape. They restore into their own version when the graph only
  gained keys, and are refused for anything else until they run once more.
- `RestoreRejected` problems name the change; "snapshot's graph structure differs from this graph's" is gone.
- **Effect records (#1921) stay valid.** A thread restored in flight keeps its task ids, so a task `recover` runs again
  replays its recorded effects; a refused restore commits nothing and leaves them in place.
- A harness key that should stay removable `Remove`s its entry when it is empty again: removal is judged by the stored
  entry, which cannot be decoded once its key is gone.
#### Tool permissions, timeouts and batch locks {#tool-permissions-timeouts-and-batch-locks-1903}

Issue: [#1903](https://github.com/llm4s/llm4s/issues/1903).

Design §4.23. Additive, bar one reserved key: an agent without `PermissionMiddleware`, `withTimeout` or `withLocks` behaves as before.

- **`tool-queue` is a key the loop owns.** A tool or middleware that declares a `StateKey` with id `tool-queue` is refused at build, as `tool-results` is. Rename it.
- **`ToolCallRequest` carries `resources`.** `ToolCallRequest(spec, call)` still compiles and gives the tool's `defaultResource`, `(Invoke, <name>)`; the loop builds every request with the call's own resources. A wrapper that builds one for a tool with `withResources` passes them: `ToolCallRequest(spec, call, resources)`.
- **`PermissionMiddleware` denies what no rule allows**, a tool without `withResources` included: add `PermissionRule.allow(Operation.Invoke, "<name>")` (or `"*"`) for each tool the agent may call. See [Tool Permissions, Timeouts and Locks](/guide/agents/agent-tools#tool-permissions-timeouts-and-locks).
- **Adopting locks adds the `tool-queue` key.** The loop registers `tool-queue` only for an agent with a tool that declares `withLocks`. Since #1934 an added key keeps old checkpoints restorable, so threads checkpointed before the first tool adopted locks continue, at rest or suspended. Dropping every lock while a suspended thread still has calls queued in `tool-queue` is refused with `RestoreRejected` rather than stranding them: resume such a thread with its locks first. Once an agent has the key, changing lock functions is safe for threads in flight: a batch keeps the lock schedule it was made with. Agents without locks, timeouts and resources included, restore their existing threads unchanged.
- **Locked calls cost supersteps.** Each further round of a batch whose calls hold conflicting locks costs two supersteps; raise `RunBudgets.maxSupersteps` if a long batch of conflicting calls reaches it.

#### Todos {#todos-1907}

Issue: [#1907](https://github.com/llm4s/llm4s/issues/1907).

Design §4.30. Additive: `TodoMiddleware` (`org.llm4s.agent.harness`) gives an agent a `write_todos` tool and a plan prompt section.

- **Adding `TodoMiddleware` to an existing agent** registers the `todos` key, and its tool's lock registers `tool-queue`. Since #1934 a thread at rest continues, its plan starting empty. A thread in flight (suspended, or `Running` after a crash) is refused with `RestoreRejected`: resume or recover it with the old agent first. So is a thread last checkpointed before #1934, until it has run once under the agent it was written by. Removing `TodoMiddleware` refuses a thread whose plan holds items. Agents without it are unchanged.
- **`todos` is a key id the middleware owns.** A `StateKey` of your own with id `todos` in a family that also uses `TodoMiddleware` is refused at build, as two keys with one id are. Rename it.
- **With `PermissionMiddleware`, allow the tool**: `PermissionRule.allow(Operation.Invoke, "write_todos")`.

#### Context management {#context-management-1908}

Issue: [#1908](https://github.com/llm4s/llm4s/issues/1908).

Design §4.34. Additive: `SummarizationMiddleware` and `ToolOutputOffload` (`org.llm4s.agent.harness`).

- **Adding either to an existing agent** registers its key (`summary`, `offloads`), which changes the agent's version as any middleware key does (§4.29): a thread at rest continues, starting with no summary or offloads; a thread in flight is refused until it is resumed or recovered with the old agent. Agents without them are unchanged.
- **`summary` and `offloads` are key ids the middleware own.** A `StateKey` of your own with either id in a family that uses the middleware is refused at build. Rename it.
- **Use `SummarizationMiddleware` or `ContextWindowMiddleware`, not both.** `ContextWindowMiddleware` is unchanged, the pruning-only option.

#### Semantic memory {#semantic-memory-1911}

Issue: [#1911](https://github.com/llm4s/llm4s/issues/1911).

Design §4.31. `SemanticMemoryMiddleware` is in a new module, `llm4s-agent-memory` (package `org.llm4s.agent.harness.memory`); add the dependency to use it. In `llm4s-memory`:

- **`InMemoryStore`, `SQLiteMemoryStore` and `PostgresMemoryStore` are `TransactionalMemoryStore`s.** Nothing changes for code that only stores and recalls. `InMemoryStore` carries its applied writes and fencing tokens in its value, and `clear()` keeps them.
- **`MemoryStore.replace(add, remove)` is new**, with a default that stores, then deletes; the SQL stores override it as one transaction. A store of your own that writes in place should override it too.
- **`LLMMemoryManager.consolidateMemories` replaces each group with one `store.replace(Seq(summary), groupIds)`** instead of a store followed by one delete per memory. A store of your own that overrides `store` and `delete` but not `replace` gets the same writes as before, in the same order.
- **`PostgresMemoryStore.Config.tableName` is at most 55 characters** (was 63), so the names derived from it (`<table>_applied`, `<table>_fences`, the `idx_<table>_...` indexes) stay distinct within PostgreSQL's 63-byte identifier limit. A longer name is refused when the config is built: give the table a shorter name.
- **SQLite memory files move to schema version 2.** Opening a file creates its two new tables, `memory_applied_writes` and `memory_fences`, and records version 2 beside version 1 in `schema_version`. A Postgres store creates `<table>_applied` and `<table>_fences` beside its table.
- **Adding `SemanticMemoryMiddleware` to an existing agent** registers the `semantic-memory-recalled` key and changes the agent's version (§4.29). A thread at rest restores, with nothing recalled until its next turn, and restores again if the middleware is removed (the key is cleared at the end of each turn). A thread in flight - suspended, or `Running` after a crash - is refused with `RestoreRejected`: resume or recover it with the old agent first. Agents without it are unchanged.

#### Harness profile and middleware placement {#harness-profile-and-middleware-placement-1915}

Issue: [#1915](https://github.com/llm4s/llm4s/issues/1915).

Design §4.37. `HarnessProfile` (`org.llm4s.agent.harness`), `AgentBuilder.withHarness` and `org.llm4s.config.HarnessConfigLoader` are additions; `llm4s-agent` now ships a `reference.conf` with the `llm4s.agent.harness` block. One behaviour changes:

- **`build()` refuses a middleware order that a middleware declares wrong** (`AgentMiddleware.placement`), with a `ValidationError` naming both middleware and the fix. A `SemanticMemoryMiddleware` registered after (inside) a `GuardrailMiddleware` or `GuardrailReviewMiddleware` - which recorded answers the guardrail then blocked - is refused: register it first, or name the guardrail's id in its `runsBefore`. So is one on a handoff target when the root agent has guardrail middleware, since the root's `afterAgent` runs after every agent's own: put both on the same agent. A `SummarizationMiddleware` registered after a `ToolOutputOffload` is refused too: register it first.

#### Typed custom streams {#typed-custom-streams-1914}

Issue: [#1914](https://github.com/llm4s/llm4s/issues/1914).

`EventHandlers` and the effect modules' `events(run, ...)` are additions. One behaviour changes:

- **An fs2, ZIO, Pekko or Java agent stream whose consumer stops draining now fails** once more than `Agent.StreamCapacity` (1024) durable events wait for it, with an error naming the last `seq` it took, as the runtime already disconnects a listener that far behind (`Disconnected(lastSeq, Lagging)`). Before, the stream's buffer kept every durable event without limit. A `stream*` that fails this way cancels its turn, as any failure of those streams does; resume from the thread's log with `GraphRuntime.subscribe(threadId, afterSeq = lastSeq)`. A consumer that keeps up, even slowly, is unaffected: a run's own events stay far below the bound.

#### Replay of external effects {#replay-of-external-effects-1921}

Issue: [#1921](https://github.com/llm4s/llm4s/issues/1921).

Effects outside thread state replay through `ReplayGuard`: an intent and an outcome per `EffectKey`, kept in the thread's own store. Code that only runs agents or graphs compiles and works unchanged. Code that implements `Checkpointer`, or wraps one, changes:

- **`Checkpointer` gains `effect(threadId, key): Result[Option[EffectRecord]]`.** A wrapper forwards it:

  ```scala
  def effect(threadId: ThreadId, key: EffectKey) = underlying.effect(threadId, key)
  ```

- **`Commit` gains `effects: Vector[EffectRecord]`**, defaulted in `apply`, so existing calls compile. A store must do three things with it:
  - Upsert a commit's records by `key`.
  - On every commit that carries a checkpoint, first remove each record for which `commit.releasesEffect(record.taskId, record.lineage)` holds.
  - Remove a thread's records in `deleteThread`. Never remove them in `prune`.

  Persist records with `EffectRecord.toJson` and read them with `EffectRecord.fromJson`. `CheckpointerContract` gains the cases that check all of this.
- **`GraphError` gains `EffectReplayRefused(operation, reason)`.** A `match` on `GraphError` that must be exhaustive gains a case.
- **The SQLite schema moves to version 3** (`llm4s_checkpoint_effects`). A version-2 file is migrated when it is opened. A build from before this change refuses a version-3 file, as it refuses any newer schema.
- **A `Transactional` target fences itself by the claim token.** `AppliedKeys.forget(key, token)` and the effect given to `ReplayGuard.transactional` (`token => ...`) refuse a token older than the newest seen for `key.scope`. A `Verifiable` target's effect is a compare-and-set against the plan's `before`.
- **A store keys release by the record's task and lineage.** `Commit.releasesEffect(taskId, lineage)` replaces `releasesEffect(taskId, writer)`; persist `EffectRecord.lineage` with the record (SQLite: schema 4, `task_lineage`), and `PendingWrite.resultDigest` with the write. A store that persists the write's and the snapshot's JSON whole needs no change; the snapshot gains `PendingTask.resumeDigest` and `ParkedContinuation.questionDigest` / `resumeDigest`. `GraphSnapshot.liveTasks` is a set of `(id, lineage)` pairs. The checkpoint format moves to 7 (`PendingTask.lineage`, `originLineage`); format 6 never shipped (v0.4.1 has no graph checkpoints), so a format-6 checkpoint restores with no legacy keys: each task gets a fresh root lineage at admission, and any effect record it wrote is ignored.
- **A tool call's idempotency key now names the issuing model task and the call itself** (`IdempotencyKey.ofCall`), not the model call's checkpoint: a request asked again that answers with the same call gets the same key. `IdempotencyKey.derive` is removed: the loop no longer uses it, and a test builds a key with `IdempotencyKey("...")`.
- **`ToolQuestionRequest` gains `phase: Option[IdempotencyKey]`** (defaulted; a stored request without it decodes as `None`). An asking tool's `resume` gets effect keys of its own, distinct from `execute`'s.
- **New, opt-in API**: `RunContext.taskKey`, `RunContext.effectKey` and `ToolContext.effectKey`; `ReplayGuard` and its `Plan`; `ReplaySupport`, `StateCheck`, `AppliedKeys` and `EffectRecord`; and, in `llm4s-agent-testkit`, `ReplayContract`, which every external target of the harness passes. See [Tool side effects](../guide/agents/agent-tools#tool-side-effects).

Design: `docs/design/typed-agent-runtime/4.24-stage-3-slice-c4-replay-of-external-effects.md` (§4.24).

#### Harness backend SPIs {#harness-backend-spis-1904}

Issue: [#1904](https://github.com/llm4s/llm4s/issues/1904).

Design §4.25. New, opt-in API in `org.llm4s.agent.harness`; nothing existing changes, except:

- **`llm4s-agent-testkit` depends on `llm4s-testkit`**, whose `ScriptedLLMClient` drives `FileBackendContract`'s agent runs. A build that excludes `llm4s-testkit` from its test classpath adds it back.
- **File tools over a `StateFileBackend` add the `files` key.** Every mutation holds the lock `files/state/<keyId>` (needed: it keeps two edits of one file in a batch from losing one, and the quota exact), so adding file tools over a `StateFileBackend` adds its `files` key and C2's `tool-queue`, and changes the agent's version. Under §4.29 (C5) a thread at rest continues, its files starting empty; a thread in flight (suspended, or `Running` after a crash) is refused with `RestoreRejected` until it is finished or forgotten. Taking the tools out again refuses only a thread whose files hold content: the last file's delete removes the key's entry, so a thread with no files restores.

#### Event records carry their claim's token {#event-records-carry-their-claims-token-1918}

Issue: [#1918](https://github.com/llm4s/llm4s/issues/1918).

A run is told from an earlier run with the same `RunId` by its claim's fencing token. Code that only runs agents or graphs is unaffected.

- **`EventRecord` gains `token: FencingToken`, after `runId`.** A `Checkpointer` builds each record with `EventRecord.committed(threadId, seq, commit.token, draft)` (the token is a new parameter) and returns and replays it as stored. `CheckpointerContract` checks that every record carries the token of the commit that stored it.
- **Persisted logs stay readable.** A store that keeps the record's JSON, as both shipped stores do, needs no schema change: a record written before this change has no `token` key and reads as `FencingToken(0)`, which no store issues. An older build reading a newer record ignores the key.
- **Positional constructions and patterns gain a field.** `EventRecord(threadId, seq, runId, checkpointId, ...)` becomes `EventRecord(threadId, seq, runId, token, checkpointId, ...)`, and `case EventRecord(_, _, _, _, _, _, _, event)` gains a `_`.
- **`StreamEvent.Live` gains `token: FencingToken`, after `runId`**: the claim token of the run that sent the progress. `StreamEvent.Live(threadId, runId, taskId, nodeId, name, version, payload)` becomes `StreamEvent.Live(threadId, runId, token, taskId, nodeId, name, version, payload)`, and a positional pattern gains a `_`. Matching with `EventType` or `EventHandlers`, as `AgentEvents.TextDelta(d)` does, needs no change. A run's observer and its run-scoped streams no longer deliver progress of another claim under their `RunId`, and a run that has lost its claim sends none.

#### The tenant on a run claim {#the-tenant-on-a-run-claim-1926}

Issue: [#1926](https://github.com/llm4s/llm4s/issues/1926).

A claim records the tenant of the run that holds it, so that neither `ThreadBusy` nor `RunRecovered.takenOverFrom`
ever names another tenant's run. Code that only runs agents or graphs needs no change. Code that calls
`Checkpointer.claim` itself, builds a `RunClaim`, or implements `Checkpointer` changes:

- **`ClaimRequest(holder, ttl)` is `ClaimRequest(holder, tenantId, ttl)`**, `tenantId: Option[TenantId]`, also in
  `ClaimRequest.of`; `withTenantId` sets it. Pass the run's `RunConfig.tenantId`, or `None` for a run of no tenant.
  `claim`'s signature is unchanged, so a wrapper that forwards it needs no change.
- **`RunClaim(threadId, holder, token, expiresAt, takenOverFrom)` is `RunClaim(threadId, holder, tenantId, token,
  expiresAt, takenOverFrom)`**: the claim's own tenant, with `withTenantId`.
- **A store records the tenant with each claim, and names a claim's holder only to a claim of the same tenant**: a
  refusal is `ThreadBusy(..., BusyHolder.Run(holder))` only then, and `BusyHolder.Unnamed` otherwise, and a
  takeover's `takenOverFrom` is `None` when the replaced claim was another tenant's. A claim whose tenant the store
  cannot tell - one stored before it recorded tenants - is of no tenant. `CheckpointerContract` checks all of this.
- **`ThreadBusy` from a runtime now names a holder of the caller's own tenant on a thread with no checkpoint yet**:
  before, a holder in another runtime was `Unnamed` until the thread's first checkpoint. A holder of another tenant
  is `Unnamed`, also when the thread's latest checkpoint is the caller's.
- **`RunEvent.RunRecovered.takenOverFrom` is `None` for a takeover of another tenant's claim.**
- **The SQLite schema moves to version 5** (`claim_tenant`, `claim_tenant_token` on `llm4s_checkpoint_threads`). A
  version-4 file is migrated when it is opened; a claim it holds then is of no tenant, so its holder is named to
  nobody until it is released or lapses, at most `ttl` later. A build from before this change refuses a version-5
  file.

Design: `docs/design/typed-agent-runtime/4.16-stage-2-slice-1-the-durable-checkpointer-contract.md` (§4.16).

#### Bounded store calls {#bounded-store-calls-1919}

Issue: [#1919](https://github.com/llm4s/llm4s/issues/1919).

Code that only runs agents needs no change. A graph run may now end with one more error, and a store has one more
duty.

- **New `GraphError.CommitTimedOut(threadId, after)`**, from `RunHandle.await()` of a graph run with
  `Durability.Async` or `OnExit` whose closing commit stayed in the store for twice `ClaimPolicy.ttl`. An `Agent`
  runs `Sync`, so never sees it. An exhaustive `match` on `GraphError` gains a case. After it, read the thread
  before `recover`: the commit may or may not have landed.
- **A `Checkpointer` must return from every call within a bound it documents**, failing a call that reaches it with
  nothing changed. A store whose calls could wait on a lock, another connection or a network with no limit must add
  a timeout. To have `CheckpointerContract` check it, override `boundedStore` with
  `CheckpointerContract.BoundedStore(store, bound, busy)`.
- **`SqliteCheckpointer` calls fail sooner under contention inside one store**: a call waits for the store's own
  earlier calls at most `busyTimeout` (with its turn at the file), then fails with a `ProcessingError`, where it
  used to wait with no limit. Raise `SqliteCheckpointerConfig.busyTimeout` if many threads share one store and its
  calls are slow.

Design: `docs/design/typed-agent-runtime/4.16-stage-2-slice-1-the-durable-checkpointer-contract.md` (§4.16).

### Stage 2 migration: durable execution {#stage-2-migration-durable-execution}

In 0.5.0. Stage 2 ([#1699](https://github.com/llm4s/llm4s/issues/1699)) makes agent and graph threads durable and adds human review. One note covers the whole stage; each slice adds its part here as it lands:

- [#1700](https://github.com/llm4s/llm4s/issues/1700), the durable `Checkpointer` contract - run-claim leases, fencing tokens and a store contract suite: [below](#durable-checkpointer-contract-1700).
- [#1703](https://github.com/llm4s/llm4s/issues/1703), tool side-effect safety - idempotency keys and one result per tool call: [below](#tool-side-effect-safety-1703).
- [#1704](https://github.com/llm4s/llm4s/issues/1704), human-review interrupts - static breakpoints and typed middleware questions: [below](#human-review-interrupts-1704).
- [#1702](https://github.com/llm4s/llm4s/issues/1702), checkpoint history, fork, `updateState` and retention: [below](#checkpoint-history-fork-updatestate-and-retention-1702).
- [#1701](https://github.com/llm4s/llm4s/issues/1701), the SQLite checkpointer - a new module, nothing to change: [below](#sqlite-checkpointer-1701).
- [#1705](https://github.com/llm4s/llm4s/issues/1705), live subscriptions across runtimes - `Checkpointer.awaitEventsAfter` and `WatchPolicy`: [below](#live-subscriptions-across-runtimes-1705).

Design: `docs/design/typed-agent-runtime/4.16-stage-2-slice-1-the-durable-checkpointer-contract.md` (§4.16) onwards. Guide: [Durable Checkpointers](../guide/agents/durable-checkpointers.html).

#### Durable `Checkpointer` contract {#durable-checkpointer-contract-1700}

Issue: [#1700](https://github.com/llm4s/llm4s/issues/1700).

A run now holds a lease on its thread - a `RunClaim` with an expiry and a `FencingToken` - which it renews while it runs and releases when it ends, and every commit carries the token. Code that only runs agents or graphs on `GraphRuntime` or `Agent` needs no change. Code that implements `Checkpointer`, builds a `Commit`, `Checkpoint` or `RunPosition`, or matches `ThreadBusy` does. Source breaks, with no shims:

- **`Checkpointer` gains `claim`, `renew` and `release`.** A store grants at most one live claim per thread, judged by its own clock, with a token greater than every token it issued for that thread before, and refuses every commit whose token is not the current claim's with `GraphError.StaleClaim`. A wrapper that delegates to another store forwards the three methods:

  ```scala
  def claim(threadId: ThreadId, request: ClaimRequest)                      = underlying.claim(threadId, request)
  def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration)   = underlying.renew(threadId, token, ttl)
  def release(threadId: ThreadId, token: FencingToken)                      = underlying.release(threadId, token)
  ```

  Test a store with `CheckpointerContract` from the new `llm4s-agent-testkit` (see the guide).
- **`Commit(checkpoint, pendingWrites, events)` is `Commit(token, checkpoint, pendingWrites, events)`**, with a private constructor: build it with `Commit(token, ...)` (all but the token default to empty) and change it with `withCheckpoint`, `withPendingWrites`, `withEvents` and `withToken`. A commit to `InMemoryCheckpointer` - or any store - now needs a claim first: `store.claim(threadId, ClaimRequest(runId, tenantId, ttl))` (the tenant since [#1926](#the-tenant-on-a-run-claim-1926)) returns the `RunClaim` whose `token` it carries.
- **`Checkpoint` and `RunPosition` have private constructors and gain `fencingToken: Option[FencingToken]`.** Build them with `Checkpoint(...)` and `RunPosition(...)` as before (the new field defaults to `None`) and change them with `with*` setters; `checkpoint.copy(parent = p)` is `checkpoint.withParent(p)`. A run's position carries its claim's token; `None` outside a runtime.
- **`Checkpoint.CurrentFormat` is 5.** Format 4 and earlier checkpoints still read (as written by no claim, `fencingToken = None`); a build before this change refuses format 5.
- **`GraphError.ThreadBusy(threadId, latestCheckpoint)` gains `holder: GraphError.BusyHolder`** (default `BusyHolder.Unnamed`): `BusyHolder.Run(runId)` names the holding run when the caller may see it; `Unnamed` is another run that cannot be named; `Lapsed` is a `fork`, `updateState` or `deleteThread` whose own claim lapsed before its write was known to land, with no other run known to hold the thread - a write it had already sent may still land, so read the thread before retrying. A pattern `case GraphError.ThreadBusy(t, c)` becomes `case GraphError.ThreadBusy(t, c, _)`, and one on a named holder `case GraphError.ThreadBusy(_, _, GraphError.BusyHolder.Run(runId))`. `ThreadBusy` is now also returned when another runtime or process holds a live claim on the thread, and by `updateState` and a `fork` onto a held target.
- **`GraphError.ThreadBusy` is a `RecoverableError`** (it was a `NonRecoverableError`): a retry may get past it once the thread is free, so generic retry code - `LLMError.isRecoverable`, `RetryPolicy`, `ErrorRecovery`, and a node given an explicit `RetryPolicy` (the default node policy retries nothing) - now retries it. Code that treated every `GraphError` but `DeadlineExceeded` as final should let `ThreadBusy` through to its retry. A call wrapped in `ErrorRecovery.recoverWithBackoff` that is still `ThreadBusy` after its last attempt now ends with an `ExecutionError` naming the attempts and the last error, not with the `ThreadBusy` itself; match on that, and beware that `ExecutionError` is itself recoverable, so nested retry layers multiply attempts.
- **`GraphError.StaleClaim(threadId, token: FencingToken, current: Option[FencingToken])` is new**: a commit, renewal or release made with a token that is not the thread's current claim. Build it, or compare with it, with `FencingToken(n)`, not a bare `Long`. It is the store's refusal. No runtime call returns it, wrapped or not: a run that loses its claim, or a `start`, `recover` or `resume` whose claim's commit is refused as stale, ends with `ClaimLost` (below), and a `fork`, `updateState` or `deleteThread` whose claim lapsed or was taken over mid-operation returns `ThreadBusy` - nothing was applied, so retry.
- **A run that lost its claim ends with `GraphError.ClaimLost(threadId, token, current)`, not `CheckpointWriteFailed(StaleClaim)`.** It is new: the run's lease passed with no renewal landing (the run judges it by its own monotonic clock), or a renewal or commit was refused as stale - the claim's own commit at admission included, so `start`, `recover` and `resume` return it too. The run stops at once, its tasks interrupted, and commits nothing more. A pattern `case GraphError.CheckpointWriteFailed(_, _: GraphError.StaleClaim, _)` becomes `case _: GraphError.ClaimLost`. Unlike `CheckpointWriteFailed`, it is not a store outage. `recover` may be attempted once the thread is free: it is refused with `ThreadBusy` while a successor holds it, a successor that finished leaves the thread's state showing it, and a lease that lapsed with no successor leaves the run for `recover` to continue.
- **`RunEvent.RunRecovered` gains `takenOverFrom: Option[String]`**, the run id whose expired claim the recovery took over, and **`RunClaim` gains `takenOverFrom: Option[RunId]`**, which a store sets when a claim replaces an expired, unreleased one. Both default to `None`, so a log written before still reads; a pattern `case RunEvent.RunRecovered(c, t, p)` becomes `case RunEvent.RunRecovered(c, t, p, _)`. A store reports the replaced holder from `claim` (`CheckpointerContract` checks it).
- **`InMemoryCheckpointer` takes an optional `Clock`** (default the system clock), by which its claims expire, and **`GraphRuntime` an optional `ClaimPolicy`** (`ttl` 30 seconds, `renewEvery` 10 seconds). Java and Kotlin keep `new InMemoryCheckpointer()`, `new GraphRuntime(store)` and `new GraphRuntime(store, clock)`. **`GraphRuntime.inMemory(clock, claims)`** gives its store the same clock - before, the store used the system clock whatever `clock` was - so a test that moves `clock` now moves claim expiry and `prune`'s ages too.
- **`GraphRuntime.deleteThread` claims the thread before deleting it**, so it is refused with `ThreadBusy` while a run holds the thread in any runtime, not only in its own.
- **`Checkpointer.deleteThread(threadId)` is `deleteThread(threadId, token: FencingToken)`**, fenced like a commit: a store deletes only while `token` is the thread's current claim, checked atomically with the delete, and otherwise returns `GraphError.StaleClaim` and deletes nothing. A thread with no claim - an unknown one included - is therefore refused too; claim it first (`GraphRuntime.deleteThread` does). A wrapper that delegates to another store forwards the token:

  ```scala
  def deleteThread(threadId: ThreadId, token: FencingToken) = underlying.deleteThread(threadId, token)
  ```

  A store implementation checks the token as its `commit` does, in the same lock or transaction as the delete. `GraphRuntime.deleteThread` passes its own claim's token, and reports a delete whose claim another runtime took over as `ThreadBusy` (or `TenantMismatch`, for another tenant's run), with nothing deleted.
- **A new thread under a deleted thread's id numbers its events on past the deleted thread's**, not from 1 again: one past the deleted thread's next number, which is never used. A store keeps a tombstone of that number (no data) for each deleted thread that numbered an event, refuses a read of the log after one of the deleted thread's numbers with the new **`GraphError.ThreadDeleted(threadId, afterSeq, firstSeq)`** (`Checkpointer.deleted(afterSeq, firstSeq)` is the rule), and reads from `afterSeq = 0` from the current thread's first event. Code that assumed a thread's first event is `1` should read from `0`.
- **`DisconnectReason` gains `ThreadDeleted`.** A subscription to a deleted thread - in the deleting runtime, or in another runtime sharing the store, at its next read of the store - ends with `Disconnected(lastSeq, ThreadDeleted)` and never delivers a new thread of the same id as a continuation of the old one; subscribe again from `0` to follow that one. (A subscription in another runtime that has delivered no event yet cannot be told from a new one, and follows the new thread.) A `match` on `DisconnectReason` needs the new case. Before, a subscription in another runtime went on delivering the new thread's events as if they continued the old log, so the old advice to cancel subscriptions before deleting a thread is no longer needed.
- **`GraphRuntime.subscribe` takes the caller's `RunConfig`, and refuses another tenant's thread.** `subscribe(threadId, afterSeq, capacity)(listener)` is `subscribe(threadId, afterSeq, capacity, config)(listener)`, and `TracingSubscriber.attach(runtime, threadId, tracing, afterSeq)` gains `config` too; both default to `RunConfig()`. A thread whose latest checkpoint is another tenant's - or, with no checkpoint yet, whose run admitting or executing in this runtime is - is refused with `GraphError.TenantMismatch` before the subscription joins, as `history` and `checkpoint` refuse it; a failed read of the thread is returned. Before, any caller could replay and follow any tenant's thread. Pass the `config` your runs use: a multi-tenant caller that subscribed with no `config` is now refused. `RunHandle.subscribe` and `AgentRun.subscribe` use their run's tenant and are unchanged.
- **`DisconnectReason` gains `TenantMismatch`.** A subscription screens each event against its tenant, so that a thread created under its id by another tenant after it subscribed - or deleted and created again by another tenant through another runtime - is never delivered: it ends with `Disconnected(lastSeq, TenantMismatch)` before that thread's first event. A `match` on `DisconnectReason` needs the new case.
- **A `ThreadBusy` whose re-read fails names nothing.** When a claim is refused, or a run's claim commit conflicts, the runtime re-reads the thread to check its tenant before naming its checkpoint. If that re-read failed, the error named the store's own, unchecked checkpoint id - another tenant's, possibly, with that tenant's run id in it. It is now `ThreadBusy(threadId, None, BusyHolder.Unnamed)`.
- **`CheckpointerContract` no longer requires a store to delete regardless of claims.** It checks a delete with the current token, a stale token and another holder's live token, a runtime delete whose claim was taken over, the numbering of a recreated thread, `ThreadDeleted` from `eventsAfter` and `awaitEventsAfter`, and a subscription in another runtime ending with `ThreadDeleted`.
- **The SQLite schema is version 2** (`first_seq` on `llm4s_checkpoint_threads`). Opening a version-1 file upgrades it in one transaction; a build that knows only version 1 refuses a version-2 file. Stop every process on the older build first: one that already has the file open is not refused, and its deletes are unfenced and drop tombstones.
- **There is no unfenced `deleteThread`.** To delete a thread outside a runtime, claim it and delete with the claim's token. A deleted id that numbered events keeps a small tombstone (its next event number) for good.

#### Tool side-effect safety {#tool-side-effect-safety-1703}

Issue: [#1703](https://github.com/llm4s/llm4s/issues/1703).

Design §4.17. Tools see an idempotency key, and the agent holds every model request to one result per tool call.

```scala
// before
val context = ToolContext(run, ToolCallId("call-1"), state)
ApprovalRequest(messageId, call, reason, ApprovalSource.Tool)
ToolQuestionRequest(messageId, call, question)

// after
val context = ToolContext(run, ToolCallId("call-1"), IdempotencyKey("key-1"), state)
ApprovalRequest(messageId, call, reason, ApprovalSource.Tool, IdempotencyKey("key-1"))
ToolQuestionRequest(messageId, call, question, IdempotencyKey("key-1"))
```

- **`ToolContext` takes the call's key**, after `toolCallId`: `ToolContext(run, toolCallId, idempotencyKey, state,
  approved)`, with `withIdempotencyKey`. You build one only to unit-test a tool; any key will do there
  (`IdempotencyKey("test")`).
- **`ToolTask`, `ApprovalRequest` and `ToolQuestionRequest` gain `idempotencyKey`** - last in `ApprovalRequest` and
  `ToolTask`, before the defaulted `approved` in `ToolQuestionRequest`. Code that only reads them (`AgentResult`'s
  `Suspended`, `ToolLoop.requests`/`questions`, the Java and Kotlin `PendingInterrupt`) is unchanged.
- **Pass the key to the systems your tools change.** The runtime runs a tool at least once: a retrying
  `wrapToolCall`, approval, an answered question and `recover` after a cancellation, `Fatal` or crash run a call
  again, with the same `context.idempotencyKey`. Send it as the external API's idempotency key (or store it in a
  unique column), and keep a tool's first run, before approval or an answer, free of side effects. See
  [Tool Side Effects](/guide/agents/agent-tools#tool-side-effects).
- **A model request with a dangling tool call fails instead of being sent.** A `wrapModelCall` middleware that
  removes a `ToolMessage` but keeps its call (or the reverse) now fails the model call with a `ValidationError`
  naming the call; prune whole turns, as `ContextWindowMiddleware` does. The check is positional: each call's result
  must be in the run of tool messages straight after its assistant message.
- **A model message with repeated or blank tool-call ids is refused**, before it is stored, as a blank answer is:
  the run fails with `NodeFailed(ValidationError)`, and `recover` asks the model again. Before, a repeated id left
  the thread unable to advance.
- **Imported `history` must pair positionally too.** History that `Message.validateConversation` accepted only
  because an earlier turn's result shared a reused id is refused with a `ValidationError`.
- **No synthetic result for a call cut short.** Unchanged, and now stated: a cancelled, `Fatal` or crashed call
  records no result, and the thread waits for `recover` (`start` returns `IncompleteRun`), which runs only the
  unfinished calls with their keys.
- **Provider authors:** a chat provider that takes tools can run
  `ProviderModuleChecks.assertOneToolResultPerCall(format, response, path)(baseUrl => client)` from
  `llm4s-provider-testkit`; see [Writing a provider](/guide/writing-a-provider#tool-results).

#### Human-review interrupts {#human-review-interrupts-1704}

Issue: [#1704](https://github.com/llm4s/llm4s/issues/1704).

A turn can now wait for a person in two new ways: at a static breakpoint, before or after a node runs, and on a
typed question from middleware. Both are interrupts like approvals and tool questions, answered through the same
`resume`, any subset at a time. See [Human Review](../guide/agents/human-review.html).

- **`AgentStatus.Suspended` has four lists.** `Suspended(approvals, questions)` is
  `Suspended(approvals, questions, middlewareQuestions, breakpoints)`. The new fields default to empty, so
  constructing one still compiles, but a pattern must name all four: `case AgentStatus.Suspended(approvals, _)`
  becomes `case AgentStatus.Suspended(approvals, _, _, _)`, or match the type, `case _: AgentStatus.Suspended`.
- **`PendingInterrupt` (graph kernel) has `breakpoint: Option[BreakpointPhase]`**, `None` for a task that suspended
  itself. For a held task `resumeNode` is the held node and `question` its input (before) or `null` (after).
- **`RunConfig` has `interruptBefore` and `interruptAfter`** (`Set[NodeId]`, empty by default), with
  `withInterruptBefore` / `withInterruptAfter`. Admission refuses a node the graph does not have with a
  `ValidationError`, before the thread is read. `AgentBuilder.withInterruptBefore(AgentNode*)` and
  `withInterruptAfter(AgentNode*)` add breakpoints to every run of an agent; they are not part of its version.
- **`CompiledGraph.resume` refuses a breakpoint answer that is not JSON `null`** (`Breakpoint.proceed`,
  `AgentResult.proceed(id)`, Java `Answer.proceed(id)`) with `InvalidResume`.
- **Middleware can ask.** `AgentMiddleware.Asking[Q, Ans]` declares a question; a hook asks with `ask(q)` (from
  `beforeAgent`, `afterAgent`, `wrapModelCall`) or `askAbout(q)` (from `wrapToolCall`). A middleware that is not
  `Asking` and returns `ToolOutcome.Ask` from `wrapToolCall` now fails the run with `ToolFailed` ("asked a question it
  does not declare"); before, the question was attributed to the tool. A wrapper that retries on `Left` should pass a
  `Left(MiddlewareAsked)` through, as it passes a cancellation.
- **`ApprovalRequest` and `ToolQuestionRequest` gain `answered: Vector[GivenAnswer]`** (default empty), the
  middleware answers a call carries through an approval or a tool question. Both now have a private constructor, as
  the new `MiddlewareQuestionRequest`, `BreakpointRequest`, `GivenAnswer` and `GuardrailReview` do: `apply` still
  builds them and a pattern still matches them, but `copy` is private - `request.copy(approved = true)` becomes
  `request.withApproved(true)`.
- **Java and Kotlin: `PendingInterrupt.toolName()` and `argumentsJson()` return `Optional<String>`.** They were
  `String`s; a breakpoint on a model call, or a middleware question about an answer, has no tool call. They are present
  for every `APPROVAL` and `QUESTION`, so `p.toolName()` becomes `p.toolName().get()` (or `orElse`) there.
  `InterruptKind` gains `MIDDLEWARE_QUESTION` and `BREAKPOINT`: a Kotlin `when` over it that is used as an expression
  must cover them, and a Java `switch` expression too. `PendingInterrupt` gains `middleware()`, `node()` and `phase()`
  (the Java enum `BreakpointPhase`); `Answer` gains `proceed(id)`.
- **`Checkpoint.CurrentFormat` is 6**, with an identity migration from 5: a build that predates breakpoints refuses a
  format-6 checkpoint rather than run a held task's continuation as an ordinary task.

#### Checkpoint history, fork, updateState and retention {#checkpoint-history-fork-updatestate-and-retention-1702}

Issue: [#1702](https://github.com/llm4s/llm4s/issues/1702).

A store now keeps every checkpoint of a thread, and `GraphRuntime` gains `history`, `checkpoint`, `fork`,
`updateState` and `prune`. Code that only runs agents or graphs needs no change. Code that implements
`Checkpointer`, matches `GraphError` or `RunEvent` exhaustively, or relies on checkpoint ids does. Source breaks,
with no shims:

- **`Checkpointer` gains `history`, `checkpoint` and `prune`**, and its contract grows: keep every checkpoint a
  commit supersedes (pending writes still for the latest only), refuse a checkpoint id already in the history with
  `InvalidCommit`, and honour `Commit.retractTurn` by removing every checkpoint after the newest `Completed` or
  `Failed` one before adding the commit's. `CheckpointerContract` checks all of it. A delegating store forwards them:

  ```scala
  def history(threadId: ThreadId, before: Option[String], limit: Int) = underlying.history(threadId, before, limit)
  def checkpoint(threadId: ThreadId, checkpointId: String)            = underlying.checkpoint(threadId, checkpointId)
  def prune(threadId: ThreadId, policy: RetentionPolicy)              = underlying.prune(threadId, policy)
  ```
- **`Commit` gains `retractTurn: Boolean`**, defaulted to `false` in `Commit(...)`, with `withRetractTurn`. The
  runtime sets it on the `Failed` checkpoint that closes a run a node blocked.
- **`GraphError` gains `CheckpointNotFound(threadId, checkpointId)` and `ThreadExists(threadId)`; `RunEvent` gains
  `StateUpdated` and `ThreadForked`.** An exhaustive `match` needs the new cases.
- **Checkpoint ids count along the thread.** They are still `<runId>/<n>`, but `n` is one more than the parent's,
  so the first run on a thread writes `<runId>/1`, `<runId>/2`, ... as before, and a later run continues the count
  rather than starting again at 1. Code that built an id such as `s"$runId/1"` for a later run reads it from
  `history` (or `latest`) instead.
- **A Block retracts its turn from the history.** The thread's latest checkpoint after a Block is its `Failed`
  checkpoint, as before; the earlier checkpoints of the blocked turn are gone from `history`, `checkpoint` and
  `fork`.

`Checkpoint.CurrentFormat` stays 6: nothing changes in a checkpoint's JSON.

#### SQLite checkpointer {#sqlite-checkpointer-1701}

Issue: [#1701](https://github.com/llm4s/llm4s/issues/1701).

Nothing changes for existing code: the durable store is a new module, `llm4s-agent-checkpoint-sqlite`, and `llm4s-agent` is unchanged by it. To keep threads across restarts, add the dependency and replace the in-memory store:

```scala
// before: threads live as long as the process
val runtime = GraphRuntime.inMemory()

// after: threads live in a file, and `recover` continues a stopped run in the next process
val runtime = SqliteCheckpointer.open(Path.of("runs.db")).map(store => GraphRuntime(store))
```

`SqliteCheckpointer` is in `org.llm4s.agent.graph.sqlite`. It brings the SQLite JDBC driver, at the version `llm4s-memory` already uses. Close it with `close()` when the process is done with it. See [Durable Checkpointers](../guide/agents/sqlite-checkpointer).

#### Live subscriptions across runtimes {#live-subscriptions-across-runtimes-1705}

Issue: [#1705](https://github.com/llm4s/llm4s/issues/1705).

A subscription now delivers the durable events of commits made through any runtime or process sharing its store, not only through its own runtime. Code that runs agents or graphs, or that implements `Checkpointer`, compiles and works unchanged. What changes:

- **`Checkpointer` gains `awaitEventsAfter(threadId, afterSeq, limit, timeout)`**, with a default that polls `eventsAfter`, so existing stores need no change. A store that can be told of commits may override it to return as soon as one lands; `InMemoryCheckpointer` does. A wrapper that delegates to another store should forward it, so that the wrapped store's notification is used:

  ```scala
  override def awaitEventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int, timeout: FiniteDuration) =
    underlying.awaitEventsAfter(threadId, afterSeq, limit, timeout)
  ```

- **`GraphRuntime` takes an optional `WatchPolicy`** after `ClaimPolicy` (default: enabled, `pollInterval` 250 ms). Java and Kotlin get `new GraphRuntime(store, clock, claims)`. `GraphRuntime(store, watch = WatchPolicy.disabled)` gives the old behaviour, where other runtimes' commits are seen only by subscribing again.
- **A live subscription holds a second virtual thread**, `llm4s-watch-<threadId>`, which polls a store that has no change notification (SQLite) once per `pollInterval`. `cancel()` stops it, as before for the dispatcher.
- **A subscription can now end with `Disconnected(lastSeq, ReplayFailed(error))` after its replay**, when a read of the store fails, for instance because the store was closed under it. Before, only a failed replay ended this way. Resubscribe with `afterSeq = lastSeq`.
- **Other runtimes' durable events arrive; their live events do not.** A listener that assumed every durable event came from its own runtime's runs should check `record.runId`.
- **`CheckpointerContract` gains change-notification cases and a `sibling(store, clock)` hook.** A durable store's spec overrides `sibling` to open another store over the same storage, so that the cases run between connections.

### Stage 1 migration: agent runtime {#stage-1-migration-agent-runtime}

In 0.5.0 ([#1328](https://github.com/llm4s/llm4s/issues/1328), with [#1329](https://github.com/llm4s/llm4s/issues/1329)'s events and tracing, which restore the agent event stream #1328 removed). `Agent` now runs on `GraphRuntime`: the graph is the only agent loop, `AgentState` and the legacy loop are deleted, and nothing runs the old loop beside the new one. Tools, guardrails, handoffs and context pruning belong to the agent, set when you build it, and a conversation is carried by its `ThreadId` instead of by a value you pass back in. Design: `docs/design/typed-agent-runtime/4.13-stage-1-slice-2-the-agent-loop-on-the-graph-runtime.md` (§4.13). This note covers the whole of Stage 1 ([#1326](https://github.com/llm4s/llm4s/issues/1326)), five slices:

- [#1327](https://github.com/llm4s/llm4s/issues/1327), kernel completion: [below](#kernel-completion-1327).
- [#1328](https://github.com/llm4s/llm4s/issues/1328), the agent loop on `GraphRuntime`: this section.
- [#1329](https://github.com/llm4s/llm4s/issues/1329), events and tracing: the bullets this section marks #1329.
- [#1330](https://github.com/llm4s/llm4s/issues/1330), orchestration removed: [below](#orchestration-removed-1330).
- [#1331](https://github.com/llm4s/llm4s/issues/1331), cancellation for non-chat clients: [below](#cancellation-for-non-chat-clients-and-mcp-tool-hints-1331).

```scala
// before
val agent = new Agent(client)
val state = agent.run("query", tools, inputGuardrails = in, outputGuardrails = out, maxSteps = Some(10))

// after
val result = for {
  agent  <- Agent.builder("assistant", client)
              .withTools(tools)
              .withMiddleware(new GuardrailMiddleware(in, out))
              .withMaxSteps(10)
              .build()
  result <- agent.run("query")
} yield result
```

- **`new Agent(client).run(q, tools, ...)` is `Agent.builder(id, client)...build()` then `run(q)`.** `tools`, `systemMessage`, `completionOptions`, `maxSteps` and `handoffs` move to `withTools` (a `ToolRegistry`, `MCPToolRegistry` included, or a `ToolSet`), `withSystemPrompt`, `withCompletionOptions`, `withMaxSteps` and `withHandoffs`. `build()` returns `Result[Agent]` and refuses clashing tool names, an invalid or duplicate handoff id, and `maxSteps < 1`. `run` has the overloads `run(query, config)`, `run(threadId, query)`, `run(threadId, query, config)` and `run(threadId, query, config, history)`; `config` is a `RunConfig` (budgets, deadline).
- **Per-run guardrails are middleware.** `inputGuardrails`/`outputGuardrails` arguments become `.withMiddleware(new GuardrailMiddleware(input, output))` on the builder. A block is no longer an error: the run returns `Right` with `AgentStatus.Blocked(guardrail, reason)` and the thread stays usable (its checkpoint is `Failed`, which `recover` has nothing to continue and the next `run` accepts). An input block stores nothing of that turn's query (a new thread still keeps its imported `history`); an output block removes the whole turn - query, tool calls and results, answer, and any handoff made in it - so `result.messages` is the history from before the turn; `usage` keeps the turn's model calls. Another middleware's `beforeAgent`/`afterAgent` `Left` ends the run the same way but is returned as that `Left`, and a blank query - given, or produced by a `beforeAgent` - is a `ValidationError` with nothing stored. A guardrail that transforms (`PIIMasker`) now applies its transformation. Guardrails - and any run-boundary middleware (`beforeAgent`, `afterAgent`) - on the root agent guard the whole handoff family: they apply to every turn's query and final answer, whichever agent is active, outside the active agent's own. Give them to the root only; model and tool wrappers stay per agent.
- **`continueConversation(state, ...)` is `continueConversation(result, ...)`.** It reads only `result.threadId`; `run(threadId, query)` is the same call by thread. A turn on a `Suspended` result is refused, not layered on parked work.
- **Threads are kept until forgotten.** An `AgentState` was garbage once dropped; a thread lives in the agent's runtime, and one-shot `run` threads stay in the runtime until `forget`. Call `agent.forget(threadId)` (or `GraphRuntime.deleteThread(threadId, config)`) for a conversation you will not continue. `Checkpointer` implementations gain `deleteThread(threadId, token)` (fenced by the claim's token since the [#1700](#durable-checkpointer-contract-1700) follow-up).
- **`runMultiTurn` with `contextWindowConfig` is `runMultiTurn(first, followUps, config)` on an agent built with `new ContextWindowMiddleware(config)`.** Pruning trims what is sent to the model and never what the thread stores; the current turn (latest user message onward) is never pruned - the strategy, `Custom` included, runs only on the history before it, with the budget the turn leaves - the request always starts with a user message (so it may exceed the budget), and the system prompt is outside the budget. `runMultiTurn` stops at the first status that is not `Completed`.
- **`AgentState` fields move to `AgentResult`.**

  | `AgentState` | Now |
  |---|---|
  | `conversation` | `result.messages` (the thread's full history, never a system prompt) |
  | `status` | `result.status` (below) |
  | `logs` | removed; use `withTracing` and the `graph.*` events |
  | `usageSummary` | `result.usage` (accumulated over the thread) |
  | `tools`, `systemMessage`, `completionOptions`, `availableHandoffs`, `initialQuery` | the builder; `activeAgent` is on the result |

- **`AgentStatus` cases are replaced.** `Complete` is `Completed(answer)`; `Failed(error)` is `Left(GraphError...)` (provider errors as `GraphError.NodeFailed(cause)`; the thread stays recoverable with `recover`); `InProgress` and `WaitingForTools` are not exposed; `HandoffRequested` is gone, because a handoff runs inside the same run. New: `Blocked(guardrail, reason)`, `StepLimitReached` and `Suspended(approvals, questions)`, continued with `resume(threadId, answers)` and `result.approve`/`reject`/`edit`/`reply`.
- **`AgentContext` is removed.** `tracing` becomes `Agent.builder(...).withTracing(tracing)`, which emits the runtime's `graph.*` custom events for each run; `debug` and `traceLogPath` are gone. `TraceEvent.AgentStateUpdated` is no longer emitted by the agent; #1329 then replaced it with `TraceEvent.AgentRunEnded`.
- **`Handoff(agent)` is `Handoff(id, builder)`, and `transferSystemMessage` is removed.** The target is an `AgentBuilder`, not a built agent, and its id must equal the handoff id: `Handoff.to("physics", physicsBuilder, "reason")`. A target that must hand back to an agent already in the graph is named by id, `Handoff.toId("triage", "reason")`, so cycles compile. Each agent sends its own system prompt, which is never stored. A self-handoff is refused at build, and a handoff mixed with other tool calls in one message is refused at run time with an error result for every call. `preserveContext = false` (a parameter of `Handoff.to`, `Handoff.of` and `Handoff.toId`) sends the target the last user message before the transfer, then the transfer onwards.
- **`runStep`, `initializeSafe`, `runWithStrategy` and `ToolExecutionStrategy` (on the agent) are removed.** `agent.start(threadId, query)` returns an `AgentRun` (`threadId`, `runId`, `status`, `await()`, `cancel()`) at once; `run` is `start` then `await`; `startRecover` and `startResume` are the same for `recover` and `resume`. The parallel tool calls of one message are bounded by `RunBudgets.maxConcurrency`. `ToolExecutionStrategy` stays in core as a `ToolRegistry` feature; only the agent's use of it is gone. Step-by-step observation is `Agent.stream` or `AgentRun.subscribe` (#1329, below).
- **`runWithEvents`, `continueConversationWithEvents`, `runCollectingEvents`, `AgentEvent` and `AgentStreamingExecutor` are removed** (#1329 replaces them with `Agent.stream`, below). `TraceEvent.AgentStateUpdated` is replaced by `TraceEvent.AgentRunEnded`, and `AgentState#toTraceEvent` is gone.

  | Before | After |
  |---|---|
  | `agent.runWithEvents(query)(onEvent)` | `agent.stream(threadId, query)(listener).flatMap(_.await())` |
  | `runCollectingEvents` | collect in the listener, or replay with `GraphRuntime.subscribe(threadId, afterSeq = 0)` |
  | `AgentEvent.TextDelta(delta)` | `AgentEvents.TextDelta(d)` (`d.text`, `d.attempt`) with `withStreaming()` |
  | `ToolCallStarted`/`ToolCallCompleted`/`ToolCallFailed` | `AgentEvents.ToolCallStarted`, `ToolCallResult` (live), `ToolExecuted` (durable, with outcome) |
  | `HandoffStarted`/`HandoffCompleted` | `AgentEvents.HandedOff` |
  | `InputGuardrail*`/`OutputGuardrail*` | `AgentEvents.GuardrailBlocked` (on a block); the outcome on `AgentStatus.Blocked` |
  | `AgentStarted`/`AgentCompleted`/`AgentFailed`, `StepStarted`/`StepCompleted` | kernel events: `RunStarted`, `RunCompleted`, `RunFailed`; `ModelCallStarted`/`ModelCallCompleted` |
  | `TraceEvent.AgentStateUpdated` | `TraceEvent.AgentRunEnded` |
  | `context.progress(payload)` | `context.progress(name, version, payload)`, or an `EventType` |
  | `ModelStep.next(messages, tools)` | `next(messages, tools, call)` |

  Also: `AgentBuilder.withStreaming()`, `AgentRun.subscribe`, `AgentIO.stream*` and `AgentZ.stream*` are new. Langfuse traces now use the run id as the trace id and the thread id as the session id. `await()` returns once the listener has returned from the run's last event, so whatever it collected is complete. `AgentRunEnded.usage` is the run's own usage, not the thread's: a dashboard that summed the old cumulative figure per run double counted. A slow `AgentIO.stream`/`AgentZ.stream` consumer loses live events and gets a `StreamEvent.LiveGap` with their count; it no longer cancels the run. See the [streaming guide](../guide/agents/streaming.html).
- **Session files: `AgentState.saveToFile`/`loadFromFile` become saved messages plus `history`.** Save `result.messages` (a `Vector[Message]` has a `ReadWriter`) from a completed run, and later `agent.run(newThreadId, query, RunConfig(), history = saved)` on a thread that does not exist. `history` is refused on an existing thread, with a system message in it (prompts belong to the agents), or if it ends mid tool call. `ConversationPersistenceExample` shows it. Old session JSON files are not read.
- **`AgentIO` and `AgentZ` wrap the new `Agent`.** `LLMClientIO.agent(id)(configure)` and `LLMClientZ.agent(id)(configure)` take a function over the `AgentBuilder` (tools now belong to the agent); `run`, `continueConversation`, `recover` and `resume` take a `RunConfig` and return the `AgentResult`. Cancelling the fiber cancels the run. A thrown exception arrives as `GraphError.NodeFailed` carrying the original.
- **`CodeWorker`.** `executeTask` loses `traceLogPath` and returns `Result[AgentResult]`; `WorkspaceSettings.traceLogPath` and `WORKSPACE_TRACE_LOG` are removed. `AssistantAgent` builds its agent once and keeps a thread id; `SessionState` holds the thread id and the last result, and its `consoleConfig` parameter is gone.
- **Graph loop API.** `ToolLoop.build(id, version, root, agents: Vector[LoopAgent])` builds a family of agents (the earlier `ToolLoop.build(id, version, model, tools, middleware)` is gone; `LoopAgent(id, model, tools)` with `withSystemPrompt`, `withMaxSteps`, `withMiddleware` and `withHandoffs` replaces its arguments), and `ModelStep.next` returns a `Completion`, so a `wrapModelCall` middleware's `next` returns `Result[Completion]`.
- **Errors.** Provider, tool and middleware failures are `Left(GraphError...)`; the error content a tool failure gives the model is `{"error": ...}`. A guardrail block, the step limit and a suspension are `Right`.
- **Samples.** `AsyncToolAgentExample` is deleted; `StreamingAgentExample`, `StreamingWithToolsExample` and `EventCollectionExample` are rewritten on `Agent.stream` (#1329); the other agent samples use the builder.

#### Kernel completion {#kernel-completion-1327}

Issue: [#1327](https://github.com/llm4s/llm4s/issues/1327).

`GraphBuilder.implement`, `node` and `resumeNode` take `retry: RetryPolicy` and `cache: Option[CachePolicy]`. Both default to off, so a graph that sets neither runs as before. `CompiledGraph.toMermaid` is new. These are source breaks, with no shims:

- **`ToolContext`, `GraphError.ToolFailed`, `ModelRequest` and `ToolCallRequest` have a private constructor and no public `copy`.** Build them with `X(...)` and change them with `withY(...)`.
- **Tool call ids and names are typed.** `ToolContext.toolCallId`, `GraphError.ToolFailed.tool` and `.toolCallId` are the opaque `ToolCallId` and `ToolName` types: read the string with `.value`, and make an id with `ToolCallId(call.id)`. `ToolCallRequest` gains `toolCallId` and `toolName`.
- **`recover` re-runs a failed task under the node's full retry policy.** It used to give the task one more try.

#### Cancellation for non-chat clients and MCP tool hints {#cancellation-for-non-chat-clients-and-mcp-tool-hints-1331}

Issue: [#1331](https://github.com/llm4s/llm4s/issues/1331).

Embedding, reranker, MCP, image clients and the Whisper and Tacotron2 speech engines now return `Left(CancelledError)` when interrupted, as the cloud speech clients already did, with the thread's interrupt flag still set, and never retry it. Before, they reported an error of their own, and some reported a cancelled call as a success. Match `CancelledError` where you matched those errors: an embedding provider's `embed` can now return `Left(CancelledError)` where it returned only an `EmbeddingError`, so a match that narrows its `Left` to `EmbeddingError` needs a case for it. The CHANGELOG entry for #1331 lists every client's change. Source breaks, with no shims:

- **Image generation errors** are `LLMError`s, with renamed cases: see [Image generation errors are `LLMError`s](0-4-1-to-0-5-0-api-cleanup#image-generation-errors-are-llmerrors).
- **`MCPTransportImpl.sendRequest`, `sendNotification`, `MCPClient.initialize` and `getTools` return `Result`** instead of `Either[String, _]`: read the old string as `error.message`.
- **`ToolHints` moves to `llm4s-core`**: import `org.llm4s.toolapi.ToolHints`, not `org.llm4s.agent.graph.tool.ToolHints`.

`llm4s-mcp` also reads `ToolHints` from a server's tool annotations (`MCPClient.getToolHints`, `MCPToolRegistry.toolHints(name)`), but only for a server configured with `trustAnnotations = true` on its `MCPServerConfig` (default `false`). Any other server reports no hints, so `ToolHints.default` (approval required) applies.

#### Orchestration removed {#orchestration-removed-1330}

Issue: [#1330](https://github.com/llm4s/llm4s/issues/1330).

`org.llm4s.agent.orchestration` is deleted: `PlanRunner`, `Plan`, `Node`, `Edge`, `TypedAgent`, `Policies`, `OrchestrationError` and `CancellationToken`, with `org.llm4s.types.PlanId` and `org.llm4s.types.AgentId` from `llm4s-core` (the agent's id is `org.llm4s.agent.AgentId`). `PlanRunner` passed `Map[String, Any]` between nodes and cast each node to `TypedAgent[Any, Any]`. A typed graph does the same job with checked handles, checkpoints and recovery. The [multi-agent graph recipe](../examples/cookbook/multi-agent-graph) is a worked replacement.

| Removed | Use instead |
|---|---|
| `TypedAgent[I, O]`, `TypedAgent.fromFunction` and the other factories | a `GraphNode[I]` given to `GraphBuilder.node`; call an `Agent` inside the node for an LLM step |
| `Node`, `Edge`, `Plan`, `Plan.builder` | `GraphBuilder.node` / `edge` / `staticJoin` / `dynamicJoin`, then `compile(entry)(output)` |
| `PlanRunner.execute(plan, inputs, token)` | `GraphRuntime.start(threadId, graph, input).flatMap(_.await())` |
| `PlanRunner(maxConcurrentNodes)` | `RunConfig` with `RunBudgets(maxConcurrency = n)` |
| `Policies.withRetry` | `retry = RetryPolicy(...)` on `GraphBuilder.node` / `implement` |
| `Policies.withTimeout` | `RunBudgets.withTimeout` (the whole run); a node bounds its own calls |
| `Policies.withFallback` | ordinary `Result` code in the node (`primary.orElse(fallback)`) |
| `OrchestrationError` | `GraphError` |
| `CancellationToken` | `RunHandle.cancel()` / `AgentRun.cancel()`, or interrupting the calling thread |
| `org.llm4s.types.PlanId` | `RunId` |
| `org.llm4s.types.AgentId` | `org.llm4s.agent.AgentId` |

```scala
// before
val plan   = Plan.builder.addNode(research).addNode(summary).addEdge(Edge("e", research, summary)).build
val result = PlanRunner().execute(plan, Map("research" -> question), token)   // Future[Result[Map[String, Any]]]

// after
val b        = GraphBuilder("research", "v1")
val findings = StateKey.replace[String]("findings", "")
val digest   = StateKey.replace[String]("digest", "")
val summary = b.node[Unit]("summary", writes = Set(digest)) { (_, state, _) =>
  NodeResult.fromResult(for {
    f    <- state.get(findings)
    turn <- summariser.run(s"Summarise: $f")
    text <- turn.answer.toRight(ValidationError("summary", "no answer"))
  } yield Command.empty.update(digest, text))
}
val research = b.node[String]("research", writes = Set(findings)) { (q, _, _) =>
  NodeResult.fromResult(
    researcher.run(q)
      .flatMap(_.answer.toRight(ValidationError("research", "no answer")))
      .map(f => Command.empty.update(findings, f).goto(summary))
  )
}
val handle = b.compile(research)(_.get(digest)).flatMap(GraphRuntime.inMemory().start(ThreadId("t-1"), _, question))
handle.foreach(_.cancel())   // instead of token.cancel()
```

`Agent.run`, `continueConversation`, `runMultiTurn`, `recover` and `resume` now cancel their turn when the calling thread is interrupted, and return once it has ended (waiting up to 5 seconds for the turn to end), so `recover` can follow at once; a caller already interrupted starts no turn. Cancelling a graph run therefore also cancels the agent turns its nodes are waiting on. Before, the turn kept running after `run` returned `Left(CancelledError)`. A caller that wants the turn to outlive an interrupt uses `start`, `startRecover` or `startResume`, and awaits the `AgentRun` itself. With tracing, the cancelled turn's trace is complete when the call returns. A turn that had already begun committing its outcome when the interrupt came cannot be cancelled: the call returns that outcome (`Right`, `Completed` or `Suspended`), with the interrupt flag still set - test the flag, not only the result, if an interrupt must stop your own code. `run(query)`, whose random thread id a `Left` does not carry, forgets the thread of a turn that failed or was cancelled once it has ended; name the thread (`run(threadId, query)`) to recover such a turn. The Java facade's `JAgent.run`, `continueConversation`, `resume` and `recover` go through these calls, so an interrupted Java caller cancels its turn too; they used to stop only the wait.

### Agent middleware {#agent-middleware}

In 0.5.0 ([#1279](https://github.com/llm4s/llm4s/issues/1279)). The graph tool loop
takes a stack of `AgentMiddleware` in place of a `ToolCallPolicy`: one ordered extension point with
`beforeAgent`, `afterAgent`, `wrapModelCall` and `wrapToolCall` hooks, for approval, guardrails,
logging, retry and rate limits. The graph runtime is Experimental, so these are source breaks with
no shims. Design: `docs/design/typed-agent-runtime/4.08-stage-0-prototype-agent-middleware.md` (§4.8). (The `ToolLoop.build` signature shown below was generalised by #1328: see [Stage 1 migration](#stage-1-migration-agent-runtime).)

- **`ToolCallPolicy` and `PolicyDecision` are removed, and `ToolLoop.build` loses `policy`.** It
  takes `middleware: Seq[AgentMiddleware] = Nil` instead. A policy becomes an `AgentMiddleware`
  overriding `wrapToolCall`: `Allow` is `next()`, `Deny(reason)` is
  `ToolOutcome.Error(s"Denied: $reason")`, and `RequireApproval(reason)` is
  `if context.approved then next() else ToolOutcome.NeedsApproval(reason)` - or use
  `ApprovalMiddleware`:

  ```scala
  // before
  val policy: ToolCallPolicy = call =>
    call.name match
      case "drop_table" => PolicyDecision.Deny("never allowed")
      case "deploy"     => PolicyDecision.RequireApproval("deploys are irreversible")
      case _            => PolicyDecision.Allow
  ToolLoop.build("assistant", "v1", model, tools, policy)

  // after
  val guard = new AgentMiddleware:
    val id = MiddlewareId("guard")
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
      request.call.name match
        case "drop_table"                  => ToolOutcome.Error("Denied: never allowed")
        case "deploy" if !context.approved => ToolOutcome.NeedsApproval("deploys are irreversible")
        case _                             => next()
  ToolLoop.build("assistant", "v1", model, tools, Seq(guard))

  // or, for approval alone
  ToolLoop.build("assistant", "v1", model, tools, Seq(ApprovalMiddleware.unlessReadOnly))
  ```

- **`ApprovalSource.Policy` becomes `ApprovalSource.Middleware(id)`**, naming the middleware that
  asked; a tool's own request is still `ApprovalSource.Tool`.
- **`Approve` now re-runs the chain.** It used to skip the policy and run the tool; it now runs the
  whole middleware chain again, from the outermost wrapper, with `ToolContext.approved = true`, as
  `Edit` does with the new arguments. A deny rule that depends only on the call refuses the same
  calls as before; a wrapper that asks for approval must pass when `context.approved` is set, or
  the call becomes an error result (`asked for approval again`).
- **Guardrails in the graph loop apply their transformations.** `GuardrailMiddleware(input, output)`
  runs input guardrails in `beforeAgent` and output guardrails in `afterAgent`, each on the value the
  previous one returned, so a guardrail that rewrites its input (`PIIMasker`, say) changes what the
  model sees and what the run answers. The legacy `Agent` validates every guardrail against the
  original value and keeps it, so it never applied a transformation; it is unchanged. A `Block`
  fails the run with the error `CompositeGuardrail.all` reports.

### Agent tool contract and handoff ids {#agent-tool-contract-and-handoff-ids}

In 0.5.0 ([#1278](https://github.com/llm4s/llm4s/issues/1278)). The graph tool loop
runs `AgentTool`s, whose arguments are validated against their schema (rendered non-strict, so
optional fields may be omitted) before any middleware or the tool runs, and legacy handoffs take an explicit id. The graph runtime is
Experimental, so these are source breaks with no shims. Design:
`docs/design/typed-agent-runtime/4.07-stage-0-prototype-agent-tool-contract.md` (§4.7).

(Since #1328, `Handoff` targets are builders and `ToolLoop.build` takes a family of `LoopAgent`s: see
[Stage 1 migration](#stage-1-migration-agent-runtime).)

- **`LoopTool` is `AgentTool[A]`.** A tool now has an `AgentToolSpec[A]` - name, description and
  a core `SchemaDefinition[A]`, with a `ReadWriter[A]` for the arguments - and receives them
  decoded, with a `ToolContext` (run, call id, thread state, `approved`):

  ```scala
  // before
  val search = LoopTool("search")((call, approved) => ToolOutcome.Completed(run(call.arguments)))

  // after
  final case class SearchArgs(query: String) derives ReadWriter
  val schema = Schema.`object`[SearchArgs]("Search arguments").withRequiredField("query", Schema.string("Query"))
  val spec   = AgentToolSpec[SearchArgs]("search", "Search the index", schema)
  val search = AgentTool(spec)((args, context) => ToolOutcome.success(ToolContent.Json(ujson.Str(run(args.query)))))
  ```

  `LoopTool.fromToolFunction(f)` becomes `AgentTool.fromToolFunction(f)`; its arguments are now
  validated against the function's schema too.
- **`toolloop.ToolOutcome` is `tool.ToolOutcome`.** `Completed(content: String)` becomes
  `Success(content: ujson.Value, update)` (a `ujson.Str` is recorded as the string itself);
  `Failed(message)` becomes `Error(message)`; `NeedsApproval` is unchanged. `Ask` and `Fatal` are
  new: `Fatal(error)` fails the run with `GraphError.ToolFailed`, reported inside
  `GraphError.NodeFailed`, and the run is recoverable. A thrown exception is still an error result.
- **Approval now arrives in the context.** `LoopTool`'s `approved` parameter is
  `context.approved`.
- **State updates are declared.** A tool's `Success` update may touch only the keys in its
  `writes`; anything else fails the run. `ToolLoop.build` refuses a tool that declares
  `ToolLoop.results` or `Messages.key`.
- **`ToolLoop.build` takes a `ToolSet`.** Build it with `ToolSet.of(tools*)`, which returns
  `Left(ValidationError)` for an invalid name (`[a-zA-Z0-9_-]{1,64}`), a duplicate name, an
  argument schema that is not an object, or a schema keyword the validator cannot check. `AgentToolSpec.apply` throws
  `IllegalArgumentException` for an invalid name.
- **`ModelStep.next` takes the tool set.** `next(messages)` becomes `next(messages, tools)`, and
  `ModelStep.fromClient(client, options)` replaces `options.tools` with `tools.toolFunctions`, so
  pass the tools to `ToolLoop.build`, not in `CompletionOptions`.
- **Invalid arguments never reach the tool.** Arguments that break the schema, fail to decode or
  fail `withValidation` become the error result `Invalid arguments for '<tool>': ...`. Edited
  approval arguments are checked again, and a middleware's tool wrapper can still deny them.
- **Handoffs take an id.** `Handoff(agent, ...)` becomes `Handoff(id, agent, ...)`, and
  `Handoff.to(agent)` / `Handoff.to(agent, reason)` become `Handoff.to(id, agent)` /
  `Handoff.to(id, agent, reason)`, which throw `IllegalArgumentException` for an invalid id;
  `Handoff.of(id, agent, reason)` returns a `Result`. An id matches `[a-zA-Z0-9_-]{1,52}` and is
  unique within one run's handoffs; an agent run given an invalid or duplicate id fails with
  `ValidationError` before any model call. The handoff tool is `handoff_to_<id>` rather than
  `handoff_to_agent_<hash>`, so a conversation stored with the old name does not match a handoff.

  ```scala
  // before
  agent.run(query, tools, handoffs = Seq(Handoff.to(physicsAgent, "Physics expertise required")))

  // after
  agent.run(query, tools, handoffs = Seq(Handoff.to("physics", physicsAgent, "Physics expertise required")))
  ```

### Run API for graph runs {#run-api-for-graph-runs}

In 0.5.0 ([#1277](https://github.com/llm4s/llm4s/issues/1277)). `GraphRuntime.start`,
`recover` and `resume` return a `RunHandle` once the thread is claimed, and the run executes on a
thread the runtime owns. The graph runtime is Experimental, so these are source breaks with no
shims. Design: `docs/design/typed-agent-runtime/4.06-stage-0-prototype-run-api-and-event-dispatch.md` (§4.6).

- **`NodeContext` is `RunContext`.** `context.taskId`, `context.nodeId` and `context.superstep`
  become `context.position.taskId`, `.nodeId` and `.superstep`; `emit` and `progress` are
  unchanged, and `isCancelled` is new. Clients and tools stay captured by node closures; resolve
  per-tenant or per-thread resources from `context.config.tenantId` or `context.position`.
- **Limits are per run.** `compile(entry, maxSupersteps)` becomes `compile(entry)`, and
  `ToolLoop.build` drops `maxSupersteps`. Pass
  `RunConfig(budgets = RunBudgets(maxSupersteps = ..., timeout = ..., maxConcurrency = ...))` to
  each run; `RunBudgets.of` validates untrusted values as a `Result`, while `apply` and the
  `with*` setters throw `IllegalArgumentException` for a non-positive value.
- **`CompiledGraph.run(input)` is removed.** Use
  `GraphRuntime.inMemory().start(threadId, graph, input).flatMap(_.await())`.
- **`step(execution)` is `step(threadId, execution, config)`.** It runs at most
  `config.budgets.maxConcurrency` tasks at a time and checks no superstep limit.
- **`start`/`recover`/`resume(..., runId, durability)` become `(..., config, durability)`** and return
  `Result[RunHandle[O]]`; the run id is `config.runId`. Call `handle.await()` for the
  `RunResult`. Cancel with `handle.cancel()`: interrupting the caller no longer cancels the run,
  and interrupting a thread blocked in `await` returns `Left(CancelledError)` while the run
  continues. A cancel that arrives once the run has begun committing its outcome - completed,
  suspended or failed - is ignored, and the run ends with that outcome.
- **`recover` and `resume` take the thread first, as `start` does.** `recover(graph, threadId, ...)`
  becomes `recover(threadId, graph, ...)`, and `resume(graph, threadId, answers, ...)` becomes
  `resume(threadId, graph, answers, ...)`. Both arguments have different types, so the compiler
  flags every call to swap.
- **Subscribers have their own thread.** `subscribe` gains `capacity` (default 1024, at least 2).
  Listeners run on the subscription's dispatcher thread, not a task or committing thread. A
  listener that falls behind by more than `capacity` durable events is disconnected; a listener
  that throws is disconnected rather than ignored. `StreamEvent` gains `LiveGap(dropped)` and
  `Disconnected(lastSeq, reason)`; resubscribe with `afterSeq = lastSeq` to continue without a gap
  (`TracingSubscriber.attach` included: a lagging tracer is not re-attached for you). A
  subscription belongs to the thread, not one run, and keeps a parked dispatcher thread until
  `cancel()`; cancel subscriptions you no longer need.
- **Tenants are checked.** A run whose `RunConfig.tenantId` differs from the one on the thread's
  latest checkpoint is refused with `GraphError.TenantMismatch(threadId, requested)`, which names
  only the caller's tenant, never the owner's; `None` and `Some` differ. The check
  comes first: a wrong-tenant call gets `TenantMismatch` rather than `IncompleteRun`,
  `PendingInterrupts`, `NothingToRecover`, `NotSuspended` or `ThreadBusy`.
  Checkpoints move to format 3, and earlier checkpoints read as having no tenant.
- **`GraphError` is classified per case.** It extends `LLMError` rather than
  `NonRecoverableError`; every case is still a `NonRecoverableError` except the new
  `DeadlineExceeded`, which is a `RecoverableError` - `recover` it with a new budget. Code that
  relied on `GraphError <: NonRecoverableError` should match the case.
- **New cases break exhaustive matches.** `GraphError.DeadlineExceeded`, `TenantMismatch` and
  `RunCrashed`, `RunEvent.RunTimedOut`, and `StreamEvent.LiveGap` and `Disconnected` are new.
  `RunStarted` is now a case class, and it, `RunRecovered` and `RunResumed` gain `tenantId` and
  `principal`; events in the old encoding still read.

### Cancellation by interrupt {#cancellation-by-interrupt}

In 0.5.0 ([#1270](https://github.com/llm4s/llm4s/issues/1270)). An interrupted call
now returns `Left(CancelledError)` with the thread's interrupt flag still set. Code that matched
`ExecutionError`, `TimeoutError` or `SimpleError` to detect an interrupted call should match
`CancelledError` instead, and `ToolCallError.Cancelled` for a tool call. `CancelledError` is
non-recoverable and is never retried. Chat clients no longer throw `InterruptedException` or report
`UnknownError` for an interrupt.

- **New cases break exhaustive matches.** `ErrorKind.Cancelled` (metric label `cancelled`),
  `RunEvent.RunCancelled` and `ToolCallError.Cancelled` are new; a `match` over `ErrorKind`,
  `RunEvent` or `ToolCallError` needs a case for each.
- **Mid-stream, `NetworkError` becomes `CancelledError`.** A stream read cut off by an interrupt
  used to be a recoverable `NetworkError`; code that retried it should stop on `CancelledError`.
- **`DefaultErrorMapper` and `Try(...).toResult` classify cancellations.** An exception mapped while
  the thread is interrupted, or caused by `InterruptedException` or `ClosedByInterruptException`,
  becomes `CancelledError` rather than `UnknownError` or `NetworkError`. A bare
  `InterruptedIOException` - OkHttp's call timeout is one - stays a timeout. Mapping never sets the
  interrupt flag; code that catches an `InterruptedException` itself must restore it.
- **`ReliableClient`** returns `CancelledError`, not the local `RateLimitError`, when interrupted
  while waiting for a local rate-limit token.
- **Graph supersteps run concurrently.** The default executor ran a superstep's tasks one after
  another; it now runs them concurrently on virtual threads, at most 16 at a time. Node code must be
  thread-safe, a task does not inherit the caller's `ThreadLocal` or MDC context, and in `Sync`
  durability, durable events and live progress are delivered on the task threads, not the caller's.
  Since [#1277](https://github.com/llm4s/llm4s/issues/1277) they are delivered on each
  subscription's dispatcher thread instead (see above).

### Slice 7: `llm4s-agent` - the agent runtime leaves core {#slice-7-llm4s-agent---the-agent-runtime-leaves-core}

The second slice 7 carve ([#1242](https://github.com/llm4s/llm4s/issues/1242), decision D4)
moves the agent runtime into a new module, **`llm4s-agent`**. Package names are unchanged, so no
import changes; code that uses the agent adds one dependency:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent" % "<version>"
```

| Moved to `llm4s-agent` | Package |
|---|---|
| `Agent`, `AgentState`, `AgentStatus`, `AgentContext`, `Handoff`, `ContextWindowConfig`, `AgentTraceFormatter` | `org.llm4s.agent` |
| Guardrails - the traits, `CompositeGuardrail`, the built-in validators, the LLM-as-judge and RAG guardrails, PII patterns | `org.llm4s.agent.guardrails.*` |
| DAG orchestration | `org.llm4s.agent.orchestration` |
| Streaming events (`AgentEvent` and its cases) | `org.llm4s.agent.streaming` |
| The console assistant: `AssistantAgent`, `SessionManager`, `ConsoleInterface` (Beta) | `org.llm4s.assistant` |

**Not moved:** agent memory (`org.llm4s.agent.memory`) is already `llm4s-memory`, which does not
depend on `llm4s-agent`. `UsageSummary` and `ModelUsage` moved to `org.llm4s.llmconnect.model` in
`llm4s-core` just before this (see below). The ready-made tools are `llm4s-agent-tools`.

**What stays in `llm4s-core`** is what the agent is built on: `LLMClient` and `LLMConnect`, the
tool API (`ToolFunction`, `ToolRegistry`), and the tracing contract. An agent run is traced through
`TraceEvent.AgentStateUpdated`, built by `AgentState#toTraceEvent`, so tracing backends need
nothing from the agent module.

Other modules: `llm4s-workspace-client` now depends on `llm4s-agent`, for its `codegen` package.
`fansi` leaves `llm4s-core` with the assistant, its only user.

### Slice 7: `llm4s-agent-tools` - the built-in tools leave core {#slice-7-llm4s-agent-tools---the-built-in-tools-leave-core}

The first slice 7 carve ([#1242](https://github.com/llm4s/llm4s/issues/1242), decisions D2 and D3)
moves the ready-made tools into a new module, **`llm4s-agent-tools`**. Package names are unchanged,
so no import changes; code that uses any of them adds one dependency:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-tools" % "<version>"
```

| Moved to `llm4s-agent-tools` | Package |
|---|---|
| `BuiltinTools` and every tool under it: `core` (DateTime, Calculator, UUID, JSON), `filesystem`, `http`, `shell`, `search` (Brave, DuckDuckGo, Exa) | `org.llm4s.toolapi.builtin.*` |
| `WeatherTool` | `org.llm4s.toolapi.tools` |
| `ToolsConfigLoader` (was `private[config]`, now public), `BraveSearchToolConfig`, `DuckDuckGoSearchToolConfig`, `ExaSearchToolConfig` | `org.llm4s.config` |
| `ToolsConfigKeys` (new) | `org.llm4s.config` |

**What stays in `llm4s-core`** is the tool API: `ToolFunction`, `ToolRegistry`, `ToolBuilder`,
`Schema`, the execution strategies and `SafeParameterExtractor`. Your own tools need nothing new.
`llm4s-agent-tools` depends on `llm4s-core` only - not on the agent runtime - so the tools work
with plain tool calling through `ToolRegistry` as well as with `Agent`.

#### Configuration is unchanged {#configuration-is-unchanged}

The `llm4s.tools.brave`, `.duckduckgo` and `.exa` keys, their defaults, and the
`BRAVE_SEARCH_API_KEY`, `BRAVE_SEARCH_COUNT`, `BRAVE_SEARCH_API_URL`, `BRAVE_SAFE_SEARCH`,
`DUCK_DUCK_GO_SEARCH_API_URL` and `EXA_*` variables are the same. The block moved from core's
`reference.conf` to the module's, beside the code that reads it.

#### Source breaks {#source-breaks}

1. **The tools need `llm4s-agent-tools`** (table above).
2. **`Llm4sConfig.loadBraveSearchTool()`, `loadDuckDuckGoSearchTool()` and `loadExaSearchTool()`
   are removed.** They returned config types that left core. The same methods are on
   `ToolsConfigLoader`:

   ```scala
   import org.llm4s.config.ToolsConfigLoader

   // before
   val braveConfig = Llm4sConfig.loadBraveSearchTool()

   // after
   val braveConfig = ToolsConfigLoader.loadBraveSearchTool()
   ```

   Each also takes a `ConfigSource`, to read from one of your own.
3. **`ConfigKeys.BRAVE_SEARCH_API_KEY` is `ToolsConfigKeys.BRAVE_SEARCH_API_KEY`**, with
   `ToolsConfigKeys.EXA_API_KEY` beside it.
