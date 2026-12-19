---
layout: page
title: Durable Checkpointers
description: "Share an LLM4S checkpoint store between runtimes, recover a run whose process died, fork and prune thread history, and test a store against the contract."
search_title: "Durable agent checkpointers in Scala: recover and fork runs"
nav_order: 11
parent: Agents
grand_parent: User Guide
has_children: true
type: guide
module: [llm4s-agent-checkpoint-postgres, llm4s-agent-checkpoint-sqlite]
---

# Durable Checkpointers
{: .no_toc }

Share one checkpoint store between runtimes and processes, recover a run whose process died, inspect, fork and
correct a thread's checkpoint history, prune it, and test a store of your own against the contract every store
must meet.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## What a checkpointer holds

Every agent turn and every graph run executes on a `GraphRuntime`, which stores its threads in a
`Checkpointer` (`org.llm4s.agent.graph`). For each thread the store keeps:

- its checkpoint history, as versioned JSON: each checkpoint is the graph's state and what was left to run at
  one superstep boundary, and the latest says what happens next;
- the pending writes of tasks that finished in the latest checkpoint's superstep, so `recover` does not run them
  again;
- the durable event log, numbered `1, 2, 3, ...` per thread;
- the **claim** of the run that holds the thread, if one does.

Three stores ship with LLM4S:

- `InMemoryCheckpointer`, the one `GraphRuntime.inMemory()` and `Agent.builder` use. Its threads live as long as
  its instance.
- `SqliteCheckpointer`, in `llm4s-agent-checkpoint-sqlite`: one SQLite file that survives a restart and that
  processes on one host can share. See [The SQLite store](sqlite-checkpointer).
- `PostgresCheckpointer`, in `llm4s-agent-checkpoint-postgres`: a PostgreSQL schema that machines share. See
  [The PostgreSQL store](postgres-checkpointer).

All three meet the same contract, described in [Claims, Recovery and Fencing](checkpointer-claims). What else each has:

| | In-memory | SQLite | PostgreSQL |
|---|---|---|---|
| Checkpointer | `InMemoryCheckpointer` | `SqliteCheckpointer` | `PostgresCheckpointer` |
| Run queue | `.runQueue` | `.runQueue` | `.runQueue` |
| Long-term store | `InMemoryLongTermStore` (separate) | none | `.longTermStore(limits)` |
| Told of other stores' commits | n/a: one instance | no: polls every `pollInterval` | yes: `LISTEN`/`NOTIFY` |
| Clock claims expire by | the store's `Clock` | the store's `Clock` (each host's) | the database server's |
| Shared by | one process | processes on one host | any number of machines |

## Claims, recovery and fencing

A thread runs one run at a time: before it does anything, a run claims the thread from the store, and a run that
loses its claim stops and records nothing. `recover` continues a run whose process died. How claims, recovery,
fencing, a hung store and subscriptions across runtimes work is on [Claims, Recovery and Fencing](checkpointer-claims).

Moved: <a id="runs-claim-their-thread"></a>[Runs claim their thread](checkpointer-claims#runs-claim-their-thread), <a id="recovering-a-run-whose-process-died"></a>[Recovering a run whose process died](checkpointer-claims#recovering-a-run-whose-process-died), <a id="fencing-a-run-that-lost-its-claim-stops-and-records-nothing"></a>[Fencing: a run that lost its claim stops and records nothing](checkpointer-claims#fencing-a-run-that-lost-its-claim-stops-and-records-nothing), <a id="limits"></a>[Limits](checkpointer-claims#limits), <a id="when-the-store-hangs"></a>[When the store hangs](checkpointer-claims#when-the-store-hangs), <a id="deleting-a-thread"></a>[Deleting a thread](checkpoint-history#deleting-a-thread), <a id="limits-1"></a>[Limits](checkpoint-history#limits), <a id="subscriptions-across-runtimes"></a>[Subscriptions across runtimes](checkpointer-claims#subscriptions-across-runtimes).


## The SQLite store

`SqliteCheckpointer` (`llm4s-agent-checkpoint-sqlite`) keeps every thread in one SQLite file that survives a
restart and that processes on one host can share: [SQLite Checkpointer](sqlite-checkpointer).

Moved: <a id="restart-and-recovery"></a>[Restart and recovery](sqlite-checkpointer#restart-and-recovery), <a id="sharing-one-file-between-processes"></a>[Sharing one file between processes](sqlite-checkpointer#sharing-one-file-between-processes), <a id="watching-the-file"></a>[Watching the file](sqlite-checkpointer#watching-the-file), <a id="clocks"></a>[Clocks](sqlite-checkpointer#clocks), <a id="schema-versions"></a>[Schema versions](sqlite-checkpointer#schema-versions), <a id="what-it-stores"></a>[What it stores](sqlite-checkpointer#what-it-stores), <a id="file-permissions"></a>[File permissions](sqlite-checkpointer#file-permissions).


## The PostgreSQL store

`PostgresCheckpointer` (`llm4s-agent-checkpoint-postgres`) keeps threads in a PostgreSQL schema that any number of
machines share, with a run queue and a long-term store on the same database:
[PostgreSQL Checkpointer](postgres-checkpointer).

Moved: <a id="upgrades"></a>[Upgrades](postgres-checkpointer#upgrades), <a id="long-term-memory-on-the-same-database"></a>[Long-term memory on the same database](postgres-checkpointer#long-term-memory-on-the-same-database), <a id="semantic-search-over-the-long-term-store"></a>[Semantic search over the long-term store](postgres-checkpointer#semantic-search-over-the-long-term-store).


## Choosing the store in application.conf

`CheckpointerConfigLoader.open()` (`org.llm4s.config`, in `llm4s-agent`) opens the store `llm4s.agent.checkpointer.kind`
names, and `RuntimeConfigLoader.runtime(checkpointer)` builds a `GraphRuntime` over it with the `ClaimPolicy` and
`WatchPolicy` from `llm4s.agent.runtime`. Changing store is then a dependency and a setting, with no code:

```hocon
llm4s.agent {
  checkpointer {
    kind = "postgres"                 # memory (the default) | sqlite | postgres; or LLM4S_CHECKPOINTER
    postgres {
      url    = "jdbc:postgresql://db:5432/app"   # or LLM4S_CHECKPOINTER_POSTGRES_URL
      user   = "agents"                          # or LLM4S_CHECKPOINTER_POSTGRES_USER
      # password: LLM4S_CHECKPOINTER_POSTGRES_PASSWORD
      schema = "agents"
      callTimeout = 5 seconds
      connectionTimeout = 5 seconds
      maxPoolSize = 10
      migrationTimeout = 10 minutes             # bounds the open's migration instead of callTimeout
    }
    sqlite {
      path = "/var/lib/app/threads.db"           # or LLM4S_CHECKPOINTER_SQLITE_PATH
      busyTimeout = 5 seconds
    }
  }
  runtime {
    claims { ttl = 30 seconds, renewEvery = 10 seconds }   # label: LLM4S_RUNTIME_LABEL
    watch  { enabled = true, pollInterval = 250 milliseconds }
  }
}
```

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.service.RunSubmitter
import org.llm4s.config.{ CheckpointerConfigLoader, RunQueueConfigLoader, RuntimeConfigLoader }

for
  store     <- CheckpointerConfigLoader.open()          // a CheckpointStore: close it when the application stops
  runtime   <- RuntimeConfigLoader.runtime(store.checkpointer)
  agent     <- Agent.builder("assistant", client).withRuntime(runtime).build()
  queue     <- store.runQueue                           // the store's own run queue, on the same connection or pool
  settings  <- RunQueueConfigLoader.load()              // llm4s.agent.queue
  submitter  = new RunSubmitter(queue, store.checkpointer, settings)
yield (store, agent, submitter)
```

- **`memory`** is built into `llm4s-agent` and is the default; **`sqlite`** needs `llm4s-agent-checkpoint-sqlite` and
  **`postgres`** `llm4s-agent-checkpoint-postgres`. Each store module ships its block's defaults in its own
  `reference.conf`. A kind whose module is not on the classpath fails only `open`, with an error naming the module.
- **The store's run queue comes with it.** `store.runQueue` (a `Result[RunQueue]`) is the queue in the same database
  as the checkpoints, on the checkpointer's own connection or pool, so `llm4s.agent.queue` holds only the queue's own
  settings, as above. All three built-in kinds have one; a store whose backend gave it none answers a
  `ConfigurationError`.
- **A busy thread is the submission's choice** (`policy` on `submitter.submit`): `BusyThreadPolicy.Reject`, the
  default, refuses it with `ThreadBusy` while the thread has an open entry or a run of the submitter's tenant holds
  it (another tenant's are never reported); `Enqueue` waits behind
  them; `Interrupt` stops the thread's running queued run at its next superstep boundary - its model call cut, tool
  calls already started finished and kept, the rest answered "interrupted" - and runs next, ahead of the queue.
- **Cancel from any machine** with `submitter.cancel(tenant, CancelTarget.Entry(ticket.entryId))` (or
  `CancelTarget.Thread(threadId)`): an entry not yet started closes at once; a running one is stopped by its worker at
  the worker's next lease renewal, its thread settled so the next entry starts normally, and its ticket closes
  `Cancelled` - or with the run's own outcome if it finished first. `submitter.deleteThread(runtime, tenant, threadId,
  timeout)` cancels the thread's entries, waits for them to close, then deletes it.
- **Only the selected kind's block is read**, so a half-written `postgres` block does not matter while `kind = sqlite`.
- **Credentials stay out of logs.** No secret - the password, a URL that may carry credentials - reaches a log line
  or an error. Other settings may: an error that refuses a timeout, a pool size or a schema name names its value, and
  the SQLite store's errors name its file. Set the password through its variable rather than in a checked-in file.
- **A key the store does not read is refused**, naming the nearest it does, so a misspelt `calltimeout` fails the
  load rather than leaving the default in place. A backend of your own declares its keys with
  `CheckpointerBackend.keys`. The PostgreSQL pool is at most 1000 connections (`maxPoolSize`).
- **A store of your own** registers a `CheckpointerBackend` (`org.llm4s.agent.graph.spi`): a `class` with a public
  no-arg constructor, listed in `META-INF/services/org.llm4s.agent.graph.spi.CheckpointerBackend`, that opens its store
  from its block `llm4s.agent.checkpointer.<kind>`, handed to it as a `CheckpointerSettings`.
  `CheckpointerBackends.of(...)` registers backends explicitly, for a shaded jar whose services files were lost.

## History, retention and deletion

A store keeps every checkpoint a thread's runs commit. Listing, forking and correcting that history, pruning it,
finding threads and deleting one are on [Checkpoint History and Retention](checkpoint-history).

Moved: <a id="checkpoint-history-fork-and-updatestate"></a>[Checkpoint history, fork and updateState](checkpoint-history#checkpoint-history-fork-and-updatestate), <a id="a-guardrail-block-leaves-no-trace-in-the-history"></a>[A guardrail Block leaves no trace in the history](checkpoint-history#a-guardrail-block-leaves-no-trace-in-the-history), <a id="retention"></a>[Retention](checkpoint-history#retention), <a id="sweeping-the-whole-store"></a>[Sweeping the whole store](checkpoint-history#sweeping-the-whole-store), <a id="finding-threads"></a>[Finding threads](checkpoint-history#finding-threads).


## Encrypting what the store holds

`EncryptingCheckpointer`, `EncryptingRunQueue` and `EncryptingLongTermStore` wrap any store so that what users
said and what tools returned is stored encrypted, with keys your application holds:
[Checkpoint Encryption](checkpoint-encryption). The sample `org.llm4s.samples.durable.EncryptedCheckpointsExample`
shows it offline, with a key rotation:
`sbt "samples/runMain org.llm4s.samples.durable.EncryptedCheckpointsExample"`.

Moved: <a id="encrypting-the-long-term-store"></a>[Encrypting the long-term store](checkpoint-encryption#encrypting-the-long-term-store).


## Writing a store

A store of your own implements `Checkpointer` and is tested with the contract suite in `llm4s-agent-testkit`:
[Writing a Checkpointer](writing-a-checkpointer).

Moved: <a id="testing-it-with-the-contract-suite"></a>[Testing it with the contract suite](writing-a-checkpointer#testing-it-with-the-contract-suite).


## See also

- [Running agents on several machines](multiple-machines): one agent service on several instances over the
  PostgreSQL store - the run queue, workers, cancel, busy-thread policy, tracing, metrics, retention and upgrades.
- [Streaming events](streaming): subscribing to a thread's events, which a store numbers and replays.
- The design records: [§4.16](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.16-stage-2-slice-1-the-durable-checkpointer-contract.md), the
  design of claims and fencing; [§4.19](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.19-stage-2-slice-3-checkpoint-history-fork-and-retention.md), history,
  fork, `updateState` and retention; and [§4.21](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.21-stage-2-slice-6-live-subscriptions-across-runtimes.md),
  subscriptions across runtimes.
- [Migration guide](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#stage-2-migration-durable-execution): what changed for code that
  implemented `Checkpointer` or built a `Commit`.
