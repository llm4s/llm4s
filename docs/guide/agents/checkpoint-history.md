---
layout: page
title: Checkpoint History and Retention
description: "Inspect, fork and correct an LLM4S thread's checkpoint history with updateState, prune it with retention, find threads, and delete a thread."
search_title: "Agent checkpoint history, fork and retention in Scala"
nav_order: 4
parent: Durable Checkpointers
grand_parent: Agents
cites_closed_issues: [1739]
type: guide
module: llm4s-agent
---

# Checkpoint History and Retention
{: .no_toc }

Read, fork and correct a thread's checkpoints, keep the store from growing, find threads and delete one.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Checkpoint history, fork and updateState

A store keeps every checkpoint a thread's runs commit, not only the latest. `history` lists them newest first, a
page at a time, and `checkpoint` reads one by id. Each is data; restore one with the graph to read its typed
state:

```scala
val latestPage = runtime.history(threadId)                         // up to 100, newest first
val nextPage   = runtime.history(threadId, before = Some(latestPage.toOption.get.last.id))
val state      = runtime.checkpoint(threadId, id).flatMap(c => graph.restore(c.snapshot)).map(_.state)
```

Checkpoint ids are `<runId>/<n>`, where `n` counts along the thread, so an id never repeats on a thread even
when one `RunId` serves several runs.

**`fork`** starts a new thread from any checkpoint of the history. The new thread's first checkpoint carries
that checkpoint's state, scheduled work, parked interrupts and status, and its event log begins with a
`RunEvent.ThreadForked`. Continue it as its status says: `start` after `Completed` or `Failed`, `resume` after
`Suspended`, `recover` after `Running`. The source thread is only read and is left unchanged.

```scala
runtime.fork(threadId, checkpointId, ThreadId("what-if")).flatMap { _ =>
  runtime.start(ThreadId("what-if"), graph, "a different question")
}
```

A fork never copies pending writes, so `recover` on a fork of a `Running` checkpoint runs that checkpoint's tasks
again, in the new thread. The target must be a new thread id (`ThreadExists` otherwise).

**`updateState`** applies a typed `StateUpdate` to the thread's latest checkpoint and commits the result as a new
checkpoint, recorded with a `RunEvent.StateUpdated`. Use it to correct a thread's state, for example before
`resume`. It is optimistic: you name the checkpoint you read, and it is refused with `CheckpointConflict` if the
thread has moved on since. Only the state changes - the status, scheduled tasks and parked interrupts stay - so
the same `start`, `recover` or `resume` continues the thread afterwards.

```scala
for
  latest  <- runtime.history(threadId, limit = 1).flatMap(_.headOption.toRight(ValidationError("thread", "no checkpoint yet")))
  updated <- runtime.updateState(threadId, graph, latest.id, StateUpdate.update(notes, "corrected"), asNode = Some(writer))
  handle  <- runtime.resume(threadId, graph, answers)
yield handle
```

With `asNode`, the update must stay within that node's declared write set, as if the node had returned it. The
thread is held, with a claim in the store, while it is updated, so a live run refuses it with `ThreadBusy`. If
that claim lapses, or another runtime takes it over, before the update's commit lands, the store refuses the commit
and `updateState` returns `ThreadBusy` too, with nothing applied: retry it. So does a claim found lost before the
commit begins: the commit is never sent. And if the claim is found lost while the update waits on a store that
hangs, `updateState` returns `ThreadBusy` within `2 × ttl` of the loss rather than waiting (see
[Fencing](checkpointer-claims#fencing-a-run-that-lost-its-claim-stops-and-records-nothing)). `fork` does the same for its target.
Neither is a run, so neither returns `ClaimLost`. Pending
writes of tasks that already completed are carried over, so `recover` still does not run them again. They apply
after your update when the thread is recovered, so a carried write to a key you edited can overwrite your edit on
`recover`. To be sure an edit stands, update a `Running` thread only in keys its completed tasks did not write.

Tool idempotency keys are derived from the thread, the checkpoint id, the superstep, the task and the call id.
`updateState` moves the thread on by one superstep, and checkpoint ids count along the thread, so no later call
reproduces an earlier key, whatever `RunId` you reuse.

A fork copies the checkpoint's snapshot as it is. Once [#1739](https://github.com/llm4s/llm4s/issues/1739) lands,
tool calls already issued at the forked checkpoint record their idempotency keys in the snapshot (in their
`ToolTask`, `ApprovalRequest` or `ToolQuestionRequest`), so in the new thread they keep the source thread's keys;
only model calls the fork makes afterwards derive new keys, since the key includes the thread. This is intended: a
fork that re-runs a call the source already issued - `recover` of a `Running` checkpoint, or `resume` of a parked
approval or question - is de-duplicated against the source's call by its key instead of performing the side effect
a second time.

{: .warning }
> `forget` (`deleteThread`) starts a thread id afresh. Reusing both the thread id and a `RunId` after it repeats
> the earlier checkpoint ids and supersteps, and so the earlier tool idempotency keys. Use a fresh `RunId` (the
> default) for runs on a forgotten thread id.

### A guardrail Block leaves no trace in the history

When a node blocks a run (`NodeResult.Block`, as a guardrail does), the run's closing `Failed` checkpoint
**retracts its turn**: every checkpoint after the thread's last `Completed` or `Failed` one is removed from the
history in the same commit - including the checkpoints of earlier runs of the same turn, such as one that
suspended for review. Nothing of the blocked turn stays readable through those checkpoints with `history`,
`checkpoint` or `fork`. Events carry no message content and stay in the log.

The retraction removes the turn's *earlier* checkpoints. The closing `Failed` checkpoint itself - the thread's
latest, which `history`, `checkpoint`, `fork` and the next `start` read - holds whatever the blocking node's own
`Block` update leaves in the state. `Agent`'s output guardrail commits `MessageUpdate.RemoveTurn` there, and an
input Block blocks before the loop stores the turn, so with `Agent` nothing of the turn remains. **A custom blocking node must remove the content in its `Block` update** the same way, or the closing
checkpoint keeps it.

One window remains before the guard runs. The model step commits the answer, and the output guardrail runs in the
next superstep, so between those two commits `history`, `checkpoint` and `fork` can read the unguarded answer. The
Block retracts it from this thread afterwards, but a fork made in that window is another thread and keeps its copy;
the fork's copy of the open turn is guarded when the fork continues that turn.

## Retention

The history grows with every superstep. `prune` removes what a `RetentionPolicy` does not keep, by age or by
size, alongside `compactEvents`:

```scala
runtime.prune(threadId, RetentionPolicy(maxAge = Some(30.days), maxCheckpoints = Some(50), maxEvents = Some(10000)))
```

- `maxAge` removes checkpoints and events older than it, by the store's clock;
- `maxCheckpoints` keeps the newest checkpoints, and `maxEvents` the newest events.

The latest checkpoint and its pending writes are always kept, so pruning never changes what the thread does next.
Pruning a checkpoint also removes the events recorded before the oldest checkpoint kept; `maxAge` and `maxEvents`
may remove more events than that, including those of checkpoints still kept, the latest checkpoint's among them.
Removing events raises the replay floor (`ReplayUnavailable`) as `compactEvents` does. `prune` needs no claim, so it
can run while a run executes; call it on a schedule that suits you.

`maxAge` compares the store's clock with the time the store committed each checkpoint and event, which it records by
that same clock - never with the `createdAt` and event timestamps the committing runtime stamped by its own, which stay
as the producer's record. So a host whose clock is skewed makes nothing too old or too young. The SQLite and in-memory
stores judge by the clock they were opened with; the PostgreSQL store by the database server's.

### Sweeping the whole store

`prune` works on one thread. `Checkpointer.sweep` applies a policy to every thread the store holds, a bounded page at a
time, and reclaims the tombstones of threads deleted long enough ago (design 4.53):

```scala
val policy = SweepPolicy(
  retention = RetentionPolicy(maxAge = Some(30.days), maxCheckpoints = Some(50)),
  tombstoneAge = Some(7.days),
  batchSize = 100
)
@annotation.tailrec
def sweepAll(after: Option[ThreadId]): Result[Unit] =
  checkpointer.sweep(policy, after, SweepGuard.none) match
    case Right(page) if page.next.isDefined => sweepAll(page.next)
    case other                              => other.map(_ => ())
```

- Each call visits at most `batchSize` threads (1 to 1000), tombstones included, and returns the cursor of the next
  page. The SQLite and PostgreSQL stores prune each thread in transactions of their own, each removing at most 1,000
  checkpoints or events, so live runs' commits go between them and a large backlog never times out. A page that
  reaches the store's bound (`callTimeout`, SQLite's `busyTimeout`) stops early, after its first thread, and returns
  the last thread it finished as its cursor. The next page starts with the thread it stopped in.
- Each thread ends up pruned exactly as `prune(threadId, policy.retention)` would prune it, by the store's commit times.
  A thread whose prune fails is logged at WARN and skipped, and the page still returns its cursor. The next pass tries
  it again.
- A tombstone is reclaimed once the store deleted the thread more than `tombstoneAge` ago, by its clock, and nothing was
  stored under the id since (a claim counts until it has lapsed for `tombstoneAge` too).
- A thread itself is never removed by `retention`: it keeps its latest checkpoint, effect records, metadata and
  registry row. With `threadAge` set, the sweep deletes a settled top-level thread (latest checkpoint `Completed` or
  `Failed`, no child threads, no live claim, not named by the guard) that the store has not updated for that long: it
  claims the thread, reads it again, and deletes it under the claim. Its tombstone is reclaimed later by
  `tombstoneAge`. `ThreadQuery.withUpdatedBefore` and `withOldestFirst` find a tenant's oldest threads.
- A reader of a reclaimed log is still refused with `ThreadDeleted`: reclaiming raises the store's reclamation mark,
  and a new thread of any id without a tombstone numbers its events from it, past every reclaimed thread's. So once a
  store has reclaimed a tombstone, new threads no longer number from `1`. Paging `children` after a reclaimed child
  refuses that cursor.
- A `SweepGuard` names the threads something outside the store still depends on: each keeps its tombstone, and the
  newest checkpoint each of its named `RunId`s committed, whatever the policy. The sweep an `AgentWorker` runs guards its run
  queue's open entries (`RunQueue.openRuns`), so it never removes what a queued run needs; `SweepGuard.none` protects nothing.

A sweep needs no claim. Run one at a time per store, on a schedule: two at once are safe, only wasteful.

## Finding threads

Every store keeps a thread registry (design 4.52): a tenant's root threads can be listed and searched, and the
threads a run left unfinished found, without knowing their ids. A thread's **metadata** is a small map of strings for
finding it again - not for content - set by the `start` that brings it and replaced with `updateMetadata`:

```scala
val config = RunConfig().withTenantId(TenantId("acme")).withMetadata(Map("customer" -> "c-42", "channel" -> "web"))
runtime.start(threadId, graph, input, config)
runtime.updateMetadata(threadId, ThreadMetadata("customer" -> "c-42", "channel" -> "email"), config)

store.threads(
  ThreadQuery(Some(TenantId("acme")))
    .withStatus(ThreadStatus.Suspended)
    .withMetadata(ThreadMetadata("customer" -> "c-42"))
).foreach { page =>
  page.threads.foreach(t => println(s"${t.threadId.value} ${t.status} ${t.updatedAt}"))
  val next = page.next.map(cursor => store.threads(ThreadQuery(Some(TenantId("acme"))).withAfter(cursor)))
}
```

- **Tenant-scoped.** Every query names one tenant (`None` finds only threads of no tenant) and never sees another's.
- **Newest first** by `updatedAt`, when the store last committed a checkpoint or metadata to the thread, by its clock;
  paged by a cursor, at most `ThreadQuery.MaxLimit` (500) a page. A thread changed while you page moves to the front:
  a later page of the same pass does not list it again, and the next pass (or `updatedSince`) finds it.
- **Filters**: status, agent (the graph id; an `Agent`'s is its id), metadata entries (all must match) and
  `updatedSince`.
- **Root threads only.** A child thread is read through `children`; a deleted thread is not listed.
- **Status** is judged when the store is read: `Running` while a live claim holds the thread, wherever its run is;
  otherwise `Idle` (the latest checkpoint is incomplete: a run stopped - crashed, cancelled or drained - and `recover`
  would continue it), `Suspended`, `Completed` or `Failed`; `Deleted` while a cascade delete is under way.

`store.incompleteThreads(tenantId, after, limit)` lists the `Idle` threads oldest first, for an operator to look at.
It is not how a service recovers work: a cancelled run, a drained one and a crashed one all look alike here, and only
a run queue's entry says which should run again.

Metadata is limited to 32 entries, keys of `A-Z a-z 0-9 _ . : / -` up to 64 characters and values up to 256
(`ThreadMetadata.of` returns a `ValidationError` past them). The SQLite and PostgreSQL stores index every query, so a
page costs the same however many threads the store holds.

## Deleting a thread

`GraphRuntime.deleteThread(threadId, config)` (`Agent.forget`) claims the thread, checks its tenant under that
claim, and then has the store delete it with the claim's token, renewing the claim while the store works, as a run
does. The store's delete is fenced like a commit: it
deletes only while the token is the thread's current claim, atomically. So a runtime that stalls past its claim's
`ttl` between the claim and the delete - a long GC pause, a slow store - while another runtime takes the thread over
deletes nothing of that run: the call returns `ThreadBusy` (or `TenantMismatch`, if the run is another tenant's).

A deleted thread's id names a new thread, but the new thread does not reuse the old event numbers: it numbers its
events on past the deleted thread's, one number skipped. A subscription follows a thread, not its id, so a
subscription to the deleted thread ends with `Disconnected(lastSeq, DisconnectReason.ThreadDeleted)` once it has
delivered what it had queued, and never delivers the new thread's events as if they continued the old log:

- in the deleting runtime, every subscription made before `deleteThread` returns - before the delete, or while it
  is in flight - ends at once;
- in another runtime sharing the store, a subscription ends when it next reads the store: when its watch next polls,
  or, with `WatchPolicy.disabled`, only when its own runtime next commits on the thread;
- in another runtime, a subscription that has delivered no event yet - still at `afterSeq = 0`, as one to a thread
  that never numbered an event always is - cannot be told from a new subscription, so it follows the new thread
  from its first event instead of ending - if the new thread is its tenant's; otherwise it ends with
  `TenantMismatch` before that event ([Tenants](streaming#tenants)).

Subscribe again from `afterSeq = 0` to follow the new thread from its first event.

There is no unfenced delete: to delete a thread outside a runtime, claim it and delete with the claim's token.

### Limits

- A deleted thread that numbered any event leaves a small record in the store, a tombstone: its next event number and
  when it was deleted, nothing of its data. It is what lets a reader of the deleted log, in any process, be told that
  the thread was deleted, and a new thread of the id be numbered past it. `prune` never removes it, so a store grows by
  one per deleted thread - `Agent.run(query)` forgets the thread of every failed or cancelled one-shot turn, and child
  retention deletes children - until a [sweep](#sweeping-the-whole-store) with a `tombstoneAge` reclaims the old ones.
  Deleting the same id again, with no event since, adds nothing.
