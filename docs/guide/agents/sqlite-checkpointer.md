---
layout: page
title: SQLite Checkpointer
description: "SqliteCheckpointer keeps LLM4S agent threads in one SQLite file: restart and recovery, sharing the file between processes, clocks, schema and permissions."
search_title: "SQLite checkpointer for Scala LLM agents"
nav_order: 2
parent: Durable Checkpointers
grand_parent: Agents
cites_issues: [3087]
type: guide
module: llm4s-agent-checkpoint-sqlite
---

# SQLite Checkpointer
{: .no_toc }

One SQLite file that keeps every thread, survives a restart and is shared by the processes on one host.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-checkpoint-sqlite" % llm4sVersion // same version as llm4s-agent
```

`SqliteCheckpointer` keeps every thread - its latest checkpoint, pending writes, event log and claim - in one
SQLite database file. Open it with a path, hand it to a `GraphRuntime` (or to `Agent.builder` through
`withRuntime`), and close it when the process is done with it:

```scala
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.sqlite.SqliteCheckpointer
import java.nio.file.Path

for
  store   <- SqliteCheckpointer.open(Path.of("/var/lib/my-app/runs.db"))
  runtime  = GraphRuntime(store)
  handle  <- runtime.start(threadId, graph, input)
  result  <- handle.await()
yield result
```

`open` creates the file if it does not exist (its directory must), and brings it to the current schema version.
Any number of stores may open one file at the same moment, also a new one: each waits up to `busyTimeout` for the
others. The path may hold any character the file system allows, `?` and spaces included. It must be on a local
disk: a Windows UNC path (`\\server\share\runs.db`) becomes a `file://server/share/runs.db` URI, which the
native libraries bundled with sqlite-jdbc refuse (they are built without `SQLITE_ALLOW_URI_AUTHORITY`), and WAL
does not work on a network file system anyway (see [Sharing one file between processes](#sharing-one-file-between-processes)).
An open interrupted while it waits for a busy file returns a `CancelledError` and closes its connection.
`SqliteCheckpointer.open(path, clock)` and `open(path, clock, config)` take the clock claims expire by and a
`SqliteCheckpointerConfig`.

## Restart and recovery

Everything a run commits is in the file, so a process that stops - crashes, is killed, or is redeployed - loses
only the work in flight. A new process opens the same file and continues:

```scala
// after a restart: the same file, a new store, a new runtime, the same graph
for
  store  <- SqliteCheckpointer.open(Path.of("/var/lib/my-app/runs.db"))
  events <- store.eventsAfter(threadId, 0L, 100)     // the stopped run's event log, as it was committed
  handle <- GraphRuntime(store).recover(threadId, graph)
  result <- handle.await()
yield result
```

`recover` reuses the pending writes of the tasks that had completed, so they are not run again; only the tasks
that were running or not yet started run. A run that was killed still holds its claim until the claim expires
(`ttl`, 30 seconds by default), so `recover` is refused with `ThreadBusy` until then; retry it. A run that
failed - a node returned `NodeResult.Fail` - released its claim as it ended, and `recover` is admitted at once.
Event numbers continue where the stopped run's log ended: none is reused, and a subscriber that had seen events
`1..n` resubscribes with `afterSeq = n`.

The sample `org.llm4s.samples.durable.SqliteRestartRecoveryExample` shows the whole sequence:
`sbt "samples/runMain org.llm4s.samples.durable.SqliteRestartRecoveryExample"`.

## Sharing one file between processes

Several stores - in one process or in several on the same host - can open one file, each with its own connection,
and the runtimes over them exclude each other through claims exactly as runtimes over one store do. Every write is
one `BEGIN IMMEDIATE` transaction, in which the claim's token and the thread's version are checked and the commit
applied, so two stores cannot both pass the checks.

- **WAL mode.** The store switches the file to SQLite's write-ahead log. Readers - `latest`, `eventsAfter`, a
  subscriber's replay - never wait for a writer, and a writer never waits for readers. WAL needs memory shared
  between the processes that open the file, so keep the file on a local disk, not on a network file system.
- **One writer at a time.** SQLite admits one writing transaction per file. The store's writes are short, so a
  write that finds another in progress waits for it - up to `SqliteCheckpointerConfig.busyTimeout`, 5 seconds by
  default - and only then fails, with a `ProcessingError` and nothing changed. Raise it if many processes write to
  one file at once: `SqliteCheckpointer.open(path, clock, SqliteCheckpointerConfig(busyTimeout = 15.seconds))`.
- **Writes take turns within a process.** SQLite does not queue a waiting writer. It sleeps and tries again, and
  gets the lock only if it wakes between two of the other connection's transactions. A store beside one that
  commits back to back could therefore wait out its whole `busyTimeout`, even though each write was short. The
  stores in one JVM that open the same file take turns through a fair lock for the file, first come, first served,
  before each write. A write waits for the writes queued ahead of it, up to `busyTimeout`, and then up to
  `busyTimeout` again for SQLite's lock if another process holds it. Writes from different processes are still
  ordered by SQLite's polling, so a process that writes steadily can starve another process's write. Raise
  `busyTimeout` there. A write interrupted while it waits for its turn returns a `CancelledError`.
- **Every call is bounded.** A call waits for the store's own earlier calls, and a write then for its turn at the
  file, up to `busyTimeout` from the call's start, and a write then up to `busyTimeout` again for SQLite's lock: so
  every call returns within `2 × busyTimeout`, plus the time its own SQL takes, failing with a `ProcessingError` and
  nothing changed once it reaches a limit. That SQL itself cannot be timed out: sqlite-jdbc's native calls ignore
  interrupts, so a disk that stalls inside a write holds that call, and the store's later calls fail once they have
  waited `busyTimeout` for it. With the default 5 seconds and the default `ttl` of 30 seconds, the bound is well
  inside `ttl - renewEvery`; keep it so if you raise either (see [When the store hangs](checkpointer-claims#when-the-store-hangs)).
- **Durable commits.** `synchronous = FULL`, with `fullfsync` on macOS (where a plain `fsync` leaves the commit in
  the disk's cache): a commit that returned survives a crash or a power loss.
- **Calls within one store are serialised.** A store is one connection; it is safe to share between threads, and
  a busy runtime gains from a store of its own rather than from sharing another runtime's.
- **Virtual threads.** sqlite-jdbc makes its native calls inside `synchronized` methods, so on JDK 21 a call from
  a virtual thread - as the runtime's tasks are - pins its carrier thread for as long as the call lasts: up to
  `busyTimeout` while it waits for another connection's write. Calls within one store are serialised, so each store
  pins at most one carrier at a time; keep `busyTimeout` short if many stores in one process write to busy files.

## Watching the file

SQLite cannot tell one connection that another has committed, so a subscription over a `SqliteCheckpointer` sees the
commits of other stores on the file by reading the event log, once per `WatchPolicy.pollInterval`. Each read is a
short indexed query, and in WAL mode it never waits for another connection's writer. It can wait for its own store,
though: the calls on one `SqliteCheckpointer` share its one connection and are serialised behind its lock, so a
watch's read waits while that store is committing - including a commit that is itself waiting, up to
`busyTimeout`, for another connection's write. A process's own runtime still delivers its own commits at once. Each live subscription reads once per interval, so where many subscriptions watch one file, raise
the interval. A subscription whose store is closed under it ends with `Disconnected(lastSeq, ReplayFailed(...))`,
from which the next process resubscribes.

## Clocks

A claim's expiry is judged by the clock of the store that grants or renews it - `Clock.systemUTC()` unless you pass
one. Stores on one host share that host's clock. Processes on different hosts cannot share one SQLite file safely
anyway (see WAL above), but if host clocks still differ - containers with skewed clocks, a clock step - a claim
lasts longer or shorter than `ttl` as other processes see it. Fencing keeps every write safe regardless. A store
clock running ahead lets another process take over a live run early; that run then finds its commits or renewals
refused and stops, but tasks it was already running can repeat side effects (see
[Limits](checkpointer-claims#limits)). A store clock running behind holds a dead run's thread longer. A run's own lease, judged by its
monotonic clock, does not protect against a store clock that runs ahead: the run learns of the takeover only from its
next refused renewal or commit.

## Schema versions

The file records its schema version: 2 since the fenced delete (which added `first_seq`, where a deleted thread's id
continues its event numbering), 3 and 4 for effect records, and 5 since claims record their tenant (`claim_tenant`,
with `claim_tenant_token`, the token of the claim the tenant belongs to), 6 for child threads, and 7 since each
checkpoint and event records when the store committed it, which retention judges age by (rows from before 7 are judged
by their producer's timestamps), and 8 for the thread registry (see [Finding threads](checkpoint-history#finding-threads)), filled from
each thread's latest checkpoint when a version-7 file is opened, and 9 for tombstone reclamation (see
[Sweeping the whole store](checkpoint-history#sweeping-the-whole-store)), which dates the tombstones a version-8 file holds from the
upgrade, 10 for the run queue, 11 for its stop requests, and 12 for the counter new child threads take their place from
(seeded from the file's highest place). A claim a version-4 file holds when it is
upgraded has no tenant recorded, so it matches no tenant: its holder is named to nobody, not even its own tenant,
and a recovery that takes it over records no `takenOverFrom`. Such a claim is no older than its `ttl`, so this lasts
at most that long. Stop every process running an older build before opening its file with this one. An older
process that already has the file open is refused from its next write (`GraphError.UnsupportedStoreSchema`: each write
checks the file's version first), so it stops writing, but it is not stopped by it. Opening a file at an older version
upgrades it in one transaction, and opening a file written by a newer build is refused with
`GraphError.UnsupportedStoreSchema`, as the PostgreSQL store refuses a newer schema, so an older process never misreads
it. Checkpoints inside keep their own format version, as with every store, and are migrated when read.

## What it stores

Only data: checkpoints, pending writes and events as JSON, never closures or class names, so a file can be read by
any build that knows the graph. Its tables are prefixed `llm4s_checkpoint_`, so the file can hold other tables
too. It keeps every checkpoint of a thread's history, as the next section describes: `history` pages through it
newest first by an index, so a long history costs a page, not a scan, and `prune` and `deleteThread` remove from it
in one transaction each, safely beside other stores writing the file. `prune` reads the thread's whole history and
event log inside its transaction, so on a very long log it holds the file for a while and other stores' writes wait,
up to `busyTimeout`; prune regularly, or off-peak, rather than once after months.

## File permissions

The file holds what users said and what tools returned in plain text, so only its owner should read it. On Linux
and macOS `open` creates a new file with mode `0600` before SQLite opens it, and SQLite gives the `-wal`, `-shm`
and `-journal` files beside it the same mode. An existing file keeps its mode: when it, or one of those files, is
readable or writable by its group or others, `open` logs a WARN naming it and opens it anyway; `chmod 600` the
files while no store has them open. The store creates no directory: give the one it is in mode `0700` too, as
`Files.createTempDirectory` does. Windows has no POSIX permissions and the store sets none: a new file inherits its
directory's ACL, so keep it in a directory only the service account can read (one under its user profile is, by
default). The memory (`SQLiteMemoryStore`, `VectorMemoryStore`) and RAG SQLite stores create their files the same
way ([#3087](https://github.com/llm4s/llm4s/issues/3087)).
