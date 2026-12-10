---
layout: page
title: Durable Checkpointers
description: "Share an LLM4S checkpoint store between runtimes, recover a run whose process died, fork and prune thread history, and test a store against the contract."
search_title: "Durable agent checkpointers in Scala: recover and fork runs"
nav_order: 11
parent: Agents
grand_parent: User Guide
cites_closed_issues: [1739, 1919]
cites_issues: [3087, 3242, 3262, 3264, 3269, 3338]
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
  processes on one host can share. See [The SQLite store](#the-sqlite-store).
- `PostgresCheckpointer`, in `llm4s-agent-checkpoint-postgres`: a PostgreSQL schema that machines share. See
  [The PostgreSQL store](#the-postgresql-store).

All three meet the same contract, described below. What else each has:

| | In-memory | SQLite | PostgreSQL |
|---|---|---|---|
| Checkpointer | `InMemoryCheckpointer` | `SqliteCheckpointer` | `PostgresCheckpointer` |
| Run queue | `.runQueue` | `.runQueue` | `.runQueue` |
| Long-term store | `InMemoryLongTermStore` (separate) | none | `.longTermStore(limits)` |
| Told of other stores' commits | n/a: one instance | no: polls every `pollInterval` | yes: `LISTEN`/`NOTIFY` |
| Clock claims expire by | the store's `Clock` | the store's `Clock` (each host's) | the database server's |
| Shared by | one process | processes on one host | any number of machines |

## Runs claim their thread

Several `GraphRuntime`s may share one store, in one process or many. A thread may still run only one run at a
time, and the store is what enforces it. Before a run does anything, it asks the store for a **claim**: a lease
on the thread with an expiry and a **fencing token**. While the run executes, it renews the claim, and it
releases the claim when it ends.

```scala
import org.llm4s.agent.graph.*
import scala.concurrent.duration.*

val store = InMemoryCheckpointer()

// two runtimes over one store - in a real deployment, one per process
val a = GraphRuntime(store, claims = ClaimPolicy(ttl = 30.seconds, renewEvery = 10.seconds))
val b = GraphRuntime(store)
```

`ClaimPolicy` sets how long a claim lasts (`ttl`, 30 seconds by default) and how often a running run renews it
(`renewEvery`, 10 seconds by default, counted from the moment the claim is granted; it must be shorter than `ttl`).
The store judges expiry by its own clock, and the run judges its own lease too (see
[Fencing](#fencing-a-run-that-lost-its-claim-stops-and-records-nothing) below).
When the store has a single clock - a database server's, or one process's - the runtimes need not agree on the
time. An embedded store that each process opens itself, such as SQLite on a shared file, judges expiry by the
clock of whichever process grants or renews the claim, so clock skew between hosts shortens or lengthens the
effective `ttl`. Fencing (below) still keeps every write safe; skew costs liveness - a live run taken over early,
a dead one held longer - and can repeat side effects. Keep hosts' clocks synchronised.

`ClaimPolicy` can also carry a `label` naming the runtime to an operator - a host, pod or process name:
`ClaimPolicy.default.withLabel("worker-7")`. The runtime then logs the run id with it, at INFO, whenever it is
granted a claim (`Run 'r1' (runtime 'worker-7') claimed thread 't' with token 1`), and in the WARN lines for a
failed renewal or a lost claim, so the run a `ThreadBusy` names can be traced to the runtime holding it. Without a
label the grant is logged at DEBUG. The label goes nowhere else: not to the store, and never into an error another
caller - another tenant's included - gets.

While one run holds the thread, every other `start`, `recover`, `resume`, `deleteThread` or `updateState` on it,
and every `fork` onto it as the target, from any runtime, is refused with `GraphError.ThreadBusy`, which names the
holding run:

```scala
b.recover(threadId, graph) match
  case Left(GraphError.ThreadBusy(_, latestCheckpoint, GraphError.BusyHolder.Run(holder))) =>
    // run `holder` is live: retry once it has suspended or completed
  case other => ()
```

A refusal up front accepts and discards nothing, so `ThreadBusy` is retryable: the caller retries, and generic retry
code (`RetryPolicy`) does too. `holder` is a `GraphError.BusyHolder`:

- `Run(runId)`, the holding run, when it is of the caller's tenant: a run of the same runtime with the caller's
  tenant, or a claim the store recorded for the caller's tenant - each claim records its run's
  `RunConfig.tenantId` - and the thread's latest checkpoint, if it has one, is the caller's tenant's too;
- `Unnamed`, when another run holds the thread but cannot be named: its claim is another tenant's, or recorded no
  tenant (a claim a SQLite file held when it was upgraded to schema 5), or a change's write was refused as stale
  naming only the claim that replaced it;
- `Lapsed`, when it is the call's own claim that was lost - a `fork`, `updateState` or `deleteThread` whose lease
  passed, or whose store named no current claim, before its write was known to land - and no other run is known
  to hold the thread. A write not yet sent was never applied, but one already in the store when the loss was found
  may still land, fenced by the token: read the thread before retrying. A retry can still be refused, by the
  call's own claim until its release lands or by a run that took the thread over meanwhile.

## Recovering a run whose process died

A process that dies stops renewing its claims. Once a claim has expired, another runtime can take the thread
over: `recover` there continues the run from its last checkpoint, reusing the pending writes of the tasks that
had finished, so they are not run again.

```scala
// process B, after process A died mid-run: refused until A's claim expires, then admitted
b.recover(threadId, graph).flatMap(_.await())
```

So `recover` tells a live run from a dead one by its claim. It does not wait: until the dead run's claim
expires - at most `ttl` after its process stopped renewing - `recover` is refused with `ThreadBusy`, and you
retry. `resume` and `start` are refused the same way while another runtime holds the thread.

A `recover` whose claim replaced another run's expired, unreleased claim records that run's id on its
`RunEvent.RunRecovered` event, as `takenOverFrom`, so the thread's log shows the takeover. That run may have been
paused rather than dead, and still executing. It is recorded even when it is the recovering run's own id - a
`RunId` reused with `RunConfig.withRunId` - since the expired claim was still another, earlier run's;
`takenOverFrom` is `None` when the thread was free. It is `None` too when the claim replaced was another tenant's,
or recorded no tenant: the log belongs to the thread's tenant, and never names another tenant's run. A thread's
id can be claimed by another tenant's run - one admitted before the thread existed, say - and such a claim can lapse
unreleased; the owner's recovery then replaces it without naming it.

So a run of another tenant is never named to the thread's tenant: not by `ThreadBusy`, also in the moment between
its claim and its first checkpoint, not by `takenOverFrom`, and not by `GraphError.ClaimLost`, whose `current` is
only the fencing token of the claim that replaced the run's, a per-thread counter that names no run or tenant.

`recover` reads the dead run's pending writes again once its own claim is granted, so a task that finished in
the last moments before the takeover is reused, not run again.

## Fencing: a run that lost its claim stops and records nothing

A process that was only paused - a long GC, a frozen VM - may wake up after another runtime took its thread over.
Every commit a run makes carries its claim's token, and the store refuses any commit whose token is not the
thread's current claim, with `GraphError.StaleClaim`. Such a run therefore cannot record anything after its
successor started, and the thread's state and event log are its successor's.

A run does not wait for a refused commit to learn that its claim is gone. It judges its own lease: the lease ends
`ttl` after the moment, by the runtime's monotonic clock (`System.nanoTime`), just before it sent the request that
granted or last renewed the claim. The store started its own `ttl` no earlier than that, so the run's lease ends no
later than the store's - provided the store judges expiry by one clock that does not run faster than the runtime's
monotonic clock and is not stepped forward. A constant offset between the two clocks does not matter. A store clock
that runs fast or is stepped forward (an NTP step on `Clock.systemUTC()`), or a store whose processes each judge
expiry by their own skewed clock (SQLite shared between processes), can expire the claim while the run still judges
it live, so another runtime can take the thread over early. The run then learns of it from its next refused renewal
or commit - within `renewEvery` - and stops; fencing keeps every write safe, but tasks it was already running can
repeat side effects (see [Limits](#limits)). A heartbeat that never waits on the store checks the lease,
so a run whose renewals keep failing, or hang - its store unreachable, or partitioned from it - still notices. A
renewal that fails, or a store clock that throws, is retried at the next beat while the lease lasts.

The run finds its claim lost when its lease passes with no renewal landing, when a renewal is refused with
`StaleClaim`, or when a commit is. It then stops at once, in every durability mode:

- its running tasks are interrupted, as `cancel` interrupts them;
- it commits nothing more - not even `RunFailed` - and drops what it had not yet written: the queue of
  `Durability.Async` and the buffer of `Durability.OnExit`. From the moment the loss is found, a commit the run
  has not yet begun is skipped, even one of its outcome while it is finishing. A commit begins, or is skipped, in
  one atomic step with that check, so the only commits of the run that can reach the store after the loss are ones
  that had already begun when it was found. An `Async` commit already in the store is waited for
  at most `ttl`; one still there then is left to finish on its own. It is fenced by the run's token, so it lands
  only if nobody has claimed the thread since. If it lands, it lands after the run has ended: its events are an
  orphan of the run, not part of it. They are in the thread's log, and reach the thread's subscribers in sequence
  and before any later run's events, but never the run's own listeners or its tracing (see [Limits](#limits)).
  The same holds for a commit that has landed but that this runtime has not yet handed to its subscribers, because
  it is still reading, from the store, events committed elsewhere that one of them has not seen yet: a commit
  reaches every subscription of the thread at once, or none, so all of them, and a replay, agree on it;
- it releases its claim, which is a no-op if another run holds the thread. It does not wait for a renewal that
  may still be in the store, and the release runs on a thread of its own, waited for only until `2 × ttl` after
  the loss, so the run's result and the thread's release in this runtime never wait on a store that hangs; a
  release that never lands lets the claim lapse after `ttl`;
- it ends with `GraphError.ClaimLost(threadId, token, current)`, where `current` is the thread's current claim
  when the store named one;
- its end is bounded whatever it was doing: `await()` returns, and the thread is free in this runtime, within
  `2 × ttl` of the loss being found, plus only local work that never calls the store. The loss is found when the
  lease passes - at most `ttl` after the last renewal that landed was sent - or when a renewal or commit is refused,
  so the bound is at most `3 × ttl` after the last renewal that landed. If the run has not begun to end by
  `2 × ttl` after the loss - its thread stuck in a store call that ignores interrupts, such as a `Sync` commit,
  `OnExit`'s exit commit, or the commit of its outcome, which no stop interrupts - it is ended without its thread:
  it fails with `ClaimLost`, its thread is freed in this runtime and its claim released as above. When the stuck
  call does return, it changes nothing: the run has its one result, and its thread is not freed again. A write it
  makes that lands then is an orphan, as above. The same bound holds while the run is admitted: if the commit
  that claims the thread for `start`, `recover` or `resume` hangs in the store and the claim is found lost
  meanwhile, the call returns `ClaimLost` within `2 × ttl` of the loss, with the thread freed and the claim
  released as above. The run never starts. If that commit lands later, it is fenced by the token: once the
  release has landed, or another run has taken the thread over, the store refuses it. But one that lands first -
  the store still holds the claim, since nobody took it over - leaves the admission's `Running` checkpoint and its
  `RunStarted` (or `RunRecovered` or `RunResumed`) event in the thread although the call returned `ClaimLost`, and
  no run continues it: `recover` does, once the claim is released. A claim's commit that the store refuses as stale - the claim lapsed, or another runtime took it over,
  before it landed - is a loss found then: the call returns `ClaimLost`, never `CheckpointWriteFailed`, with the
  claim released and the thread freed. If the heartbeat declared the loss meanwhile, the call still returns one
  `ClaimLost`, naming the current claim the first of the two to find the loss named.
  `fork`, `updateState` and `deleteThread` are bounded the same way while they hold their claim: if it is found
  lost while the change waits on the store - its next call queued behind a hung renewal in a store that serialises
  its calls, say - the call returns `ThreadBusy` naming no checkpoint within `2 × ttl` of the loss, with the thread
  freed in this runtime and the claim released as above. A change is not a run, so it never returns `ClaimLost`:
  retry it once the thread is free. A change's write - its commit, or the store delete - that has not begun when
  the loss is found never reaches the store, and the change returns `ThreadBusy` as for a commit the store refuses
  as stale. A write the store refuses as stale is itself a loss found then, as a run's is: the change returns
  `ThreadBusy` within `2 × ttl` of it, and gives its claim back as above, without waiting on the store. One already
  in the store may still land, fenced by the token. A `deleteThread` that lands after its
  call was given up on ends this runtime's subscriptions to the thread at once only if the call has not yet freed
  the thread; otherwise they learn of the delete from the store, as another runtime's do (see
  [Deleting a thread](#deleting-a-thread)).

`ClaimLost` is not a store outage (`CheckpointWriteFailed`). After it, `recover` may be attempted once the thread
is free:

- while a successor holds the thread, `recover` is refused with `ThreadBusy`: retry later;
- if a successor took over and finished the work, the thread's state shows it, and `recover` reports
  `NothingToRecover` (or the thread is suspended or completed, as the successor left it);
- if the lease merely lapsed - renewals failed until it passed, and nobody took the thread over - the run released
  its claim and its last durable checkpoint is still `Running`, so `recover` continues it as after a crash.

### Limits

- A stale worker can still act until it notices, and while its tasks see their interrupt. The loss is noticed as
  the run's own lease passes, or as soon as a renewal or commit is refused - within `renewEvery` of a takeover that a
  store clock running ahead allowed early. A task already
  running then may finish an external side effect before it checks its interrupt, and a tool that ignores
  interrupts runs to its end. Such a side effect can happen in both the stale run and its successor, concurrently.
  That is the at-least-once boundary every run has: make such tools idempotent. A tool or node that writes to a
  system able to fence can pass the claim's token on: it is `context.position.fencingToken` in a node and
  `context.run.position.fencingToken` in a tool, and it grows with every claim, so the system can refuse a token
  lower than the highest it has seen.
- Until the loss is noticed, such a run's live progress events (`StreamEvent.Live`, which are never stored) still
  reach the subscribers of its own runtime; from then on its tasks send none, even a task that ignores the interrupt
  and outlives the run. Its durable events are refused or dropped with its commits. A live event carries its run's
  claim token (`LiveEvent.token`), so a subscription that has been handed a newer claim's commit drops an
  older claim's progress, and a run's observer and its run-scoped streams never deliver another claim's, even under
  the same `RunId`.
- A `ClaimLost` run's own event stream - `AgentRun.subscribe`, `Agent.stream`, its observer and its tracing - ends
  at the run's end, which never waits on a hung store. An `Async` write the run abandoned may still land after
  that; it is then visible only through the thread's log - a thread subscription (`GraphRuntime.subscribe`) or a
  replay - never as one of the run's events, even to a run-scoped subscription made later that replays the run.
  That holds for the next run on the thread too, even if it reuses the lost run's `RunId`: a run's own events are
  those committed under its claim's fencing token (`EventRecord.token`), so a late write that lands while it is being
  admitted is never delivered to its observer, its stream or its tracing.
- A run that has begun committing its outcome finishes that commit: a loss found during it does not interrupt it.
  The commit is still fenced, so it lands only if nobody has taken the thread over. The run's end does not wait for
  it past `2 × ttl` of the loss: if the commit returns first the run ends with its outcome (or `ClaimLost`, if the
  store refused it), and otherwise with `ClaimLost`.
- Commits on one thread are written one at a time, in this runtime, so that subscribers see them in order. A commit
  hung in the store holds up later commits on its thread - including a new run's claim commit there, until the
  store returns, which the store's own bound on a call limits (see [When the store hangs](#when-the-store-hangs)) -
  but never another thread's. A subscription's read of the store that hangs holds up only that
  subscription, and, for a read of events another runtime committed before this runtime's commit, that thread's
  commits: never another thread's runs, their admission or release, nor a lost run's bounded end.
- A process that dies holds its threads for up to `ttl`; so does a store that fails to release a claim - except to
  its own runtime's `deleteThread`, which tries the release once more first, so `Agent.run(query)` can still forget
  the thread of a failed turn. A run that ends with its claim still held waits up to `ttl` for a renewal still in
  the store, so that none lands after its release; if the renewal is still there then, the run releases on a thread
  of its own without waiting, and its result is set at once. A run whose claim was lost does not wait for its
  renewal at all. `fork`, `updateState` and a `deleteThread` that did not delete release the claim they hold the
  same way, so a renewal hung in a store that serialises its calls cannot keep them from returning.

## When the store hangs

Every store must return from each call within a bound it documents, and fail a call that reaches it, changing
nothing ([#1919](https://github.com/llm4s/llm4s/issues/1919)). `SqliteCheckpointer`'s is twice its `busyTimeout`,
plus the time its own SQL takes (see [The SQLite store](#the-sqlite-store)); `InMemoryCheckpointer` never waits on
anything but its own brief lock. A store's bound should be well inside `ttl - renewEvery`, the time a renewal has
to land, so that a slow call never costs a run its claim. One exception: a PostgreSQL write whose bound passes, or
whose connection breaks, while its commit is in flight may have landed, so it fails `GraphError.CommitOutcomeUnknown`
rather than claim it changed nothing ([#3262](https://github.com/llm4s/llm4s/issues/3262)).

A commit with an id (`Commit.withId(CommitId.random())`) can be sent again as it is. If the thread's last applied
commit had that id and token, and the token is still the thread's claim, the store applies nothing and returns the
event records that commit stored: the answer the first attempt would have had, not duplicate events or a
`CheckpointConflict` against its own checkpoint. If the first attempt did not land, the second is applied. Every
store keeps only the last applied commit per thread (its id, token and event range, durably), so send it again
before any other commit on the thread; a commit with no id is always a new one. A `GraphRuntime` gives every commit
an id and sends a commit whose outcome is unknown again, up to twice, under the thread's commit lock, before the run
fails with `CommitOutcomeUnknown`.

A claim can be sent again the same way ([#3338](https://github.com/llm4s/llm4s/issues/3338)). A `ClaimRequest` with an
id (`ClaimRequest(holder, tenant, ttl, Some(ClaimRequestId.random()))`, or `withId`) whose outcome is unknown is sent
again as it is: if the thread's live claim was granted to a request with that id, holder and tenant, the store renews it
to the request's `ttl` from now and returns it, with its token and its `takenOverFrom` as first granted, rather than
refusing the caller's own claim as `ThreadBusy` until its `ttl` passes. The renewal matters: a run judges its lease from
just before the request that granted it, so the store must never answer with the first grant's expiry. A claim
released, expired or replaced since is not answered so: the request is a new one. A `GraphRuntime` gives every claim
it sends an id and sends one whose outcome is unknown again, up to twice, judging the run's lease from the last
attempt. A claim with no id is always a new request.

Every store fails in kind ([#3264](https://github.com/llm4s/llm4s/issues/3264)): `GraphError.StoreUnavailable` for a
call it could not answer now and that changed nothing (busy for its bound, a timeout, the database unreachable;
`isRetryable` is `true`), `GraphError.StoreClosed` once it is closed, `GraphError.StoreCorrupt` for a stored row that
does not decode (not retryable: the row reads the same next time), and `CommitOutcomeUnknown` as above. Anything else
is a `ProcessingError`. And every store treats a caller's interrupt flag the same way: a call made with the flag
already set behaves as one made without it, and returns with the flag still set; only an interrupt that arrives
while the call waits (for SQLite's write gate, say) ends it, with `CancelledError` and nothing changed.

The runtime bounds two waits itself, both by `2 × ttl`, so that a store that breaks the contract cannot hold a
run's result or its thread:

- **A run that lost its claim** ends within `2 × ttl` of the loss, whatever it was doing, with `ClaimLost` (see
  [Fencing](#fencing-a-run-that-lost-its-claim-stops-and-records-nothing)). So does an admission, with `ClaimLost`,
  and a `fork`, `updateState` or `deleteThread`, with `ThreadBusy`.
- **A run's closing wait while it holds its claim.** An `Async` run waits for its queued commits before it returns,
  and an `OnExit` run makes its one exit commit. If a commit stays in the store for `2 × ttl` with none returning,
  the run ends with `GraphError.CommitTimedOut(threadId, after)`, without waiting for it: `await()` returns, its
  thread is free in this runtime, and its claim is released on a thread of its own, which nothing waits for - a
  store stuck on a commit may serialise the release behind it. A drain that keeps making progress is never cut
  short, however long it takes in all. The commit is an orphan, as a lost run's late write is: it is fenced by the
  run's claim, so once the release lands the store refuses it, but it can land first. Its events then reach the
  thread's subscribers, never the run's own listeners or its tracing. So after `CommitTimedOut`, read the thread:
  its latest checkpoint is either the run's last durable one, still `Running` - `recover` continues the run - or the
  run's outcome.

  The bound is twice `ttl` rather than a setting of its own. A store that keeps claims alive already returns well
  inside `ttl`, since a renewal must land within `ttl - renewEvery` and a store that serialises its calls queues
  renewals behind its commits; the runtime's bound is a backstop for a store that breaks the contract, and the same
  `2 × ttl` that bounds a lost run's end.

Every other call made while the claim holds - an admission's claim commit, a `Sync` run's commits, its outcome's
included, a change's write, and the release of a claim that was not lost - is waited for as long as it takes:
only the store's bound limits it. Nor can the runtime free what a call stuck in the store holds itself. While the
call lasts:

- **its thread stays alive.** A run thread, or the virtual thread on which an admission, `fork`, `updateState` or
  `deleteThread` makes its store calls, stays inside the call after the runtime has given it up - and an `Async`
  run's writer thread with it. Only the run's result, its slot and its claim are freed;
- **it holds up the thread's later commits.** Commits on one thread are written one at a time in a runtime, so a
  commit, or a hand-over's read of events another runtime committed, holds up every later commit on that thread
  in that runtime until it returns - a new run's claim commit included - but never another thread's;
- **it can hold up subscriptions.** A `GraphRuntime.subscribe` made while a run's claim commit is in the store, on
  a thread with nothing of that run handed over yet - an admission given up on after a lost claim included - waits
  for that commit to return, or to be cancelled, before it delivers its replay; a run-scoped subscription
  (`RunHandle.subscribe`, `AgentRun.subscribe`) never does. And with the store watch disabled
  (`WatchPolicy.disabled`), a replay made while a write a run gave up on is still in the store stops at the first
  event another runtime committed after what this runtime has handed over; it gets the rest when this runtime
  next commits on the thread, and a replay made once the write has returned has them all.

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

## Subscriptions across runtimes

A subscription sees every commit on its thread, made through any runtime or process that shares the store, not
only through its own: durable events in `seq` order, without gap or duplicate, as for its own runtime's commits.
(Where another runtime's commit falls among this runtime's live events is not fixed: it depends on whether the
subscription's initial replay, its store watch or a hand-over's gap read delivers it first; see
[Ordering across runtimes](streaming#ordering-across-runtimes).) Each live subscription
watches the store with `Checkpointer.awaitEventsAfter`. A store that is told of commits, such as PostgreSQL's (by
`LISTEN`/`NOTIFY`, [below](#the-postgresql-store)), returns at once. A store that is not, such as SQLite, is polled every `WatchPolicy.pollInterval` (250 ms by default):

```scala
val runtime = GraphRuntime(store, watch = WatchPolicy(pollInterval = 100.millis))
```

Only durable events cross runtimes; live progress is never stored. A thread deleted through any runtime ends its
subscriptions with `ThreadDeleted`, with the exceptions [Deleting a thread](#deleting-a-thread) lists. See
[Subscriptions across runtimes](streaming#subscriptions-across-runtimes) for the delivery and back-pressure rules.

## The SQLite store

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

### Restart and recovery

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

### Sharing one file between processes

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
  inside `ttl - renewEvery`; keep it so if you raise either (see [When the store hangs](#when-the-store-hangs)).
- **Durable commits.** `synchronous = FULL`, with `fullfsync` on macOS (where a plain `fsync` leaves the commit in
  the disk's cache): a commit that returned survives a crash or a power loss.
- **Calls within one store are serialised.** A store is one connection; it is safe to share between threads, and
  a busy runtime gains from a store of its own rather than from sharing another runtime's.
- **Virtual threads.** sqlite-jdbc makes its native calls inside `synchronized` methods, so on JDK 21 a call from
  a virtual thread - as the runtime's tasks are - pins its carrier thread for as long as the call lasts: up to
  `busyTimeout` while it waits for another connection's write. Calls within one store are serialised, so each store
  pins at most one carrier at a time; keep `busyTimeout` short if many stores in one process write to busy files.

### Watching the file

SQLite cannot tell one connection that another has committed, so a subscription over a `SqliteCheckpointer` sees the
commits of other stores on the file by reading the event log, once per `WatchPolicy.pollInterval`. Each read is a
short indexed query, and in WAL mode it never waits for another connection's writer. It can wait for its own store,
though: the calls on one `SqliteCheckpointer` share its one connection and are serialised behind its lock, so a
watch's read waits while that store is committing - including a commit that is itself waiting, up to
`busyTimeout`, for another connection's write. A process's own runtime still delivers its own commits at once. Each live subscription reads once per interval, so where many subscriptions watch one file, raise
the interval. A subscription whose store is closed under it ends with `Disconnected(lastSeq, ReplayFailed(...))`,
from which the next process resubscribes.

### Clocks

A claim's expiry is judged by the clock of the store that grants or renews it - `Clock.systemUTC()` unless you pass
one. Stores on one host share that host's clock. Processes on different hosts cannot share one SQLite file safely
anyway (see WAL above), but if host clocks still differ - containers with skewed clocks, a clock step - a claim
lasts longer or shorter than `ttl` as other processes see it. Fencing keeps every write safe regardless. A store
clock running ahead lets another process take over a live run early; that run then finds its commits or renewals
refused and stops, but tasks it was already running can repeat side effects (see
[Limits](#limits)). A store clock running behind holds a dead run's thread longer. A run's own lease, judged by its
monotonic clock, does not protect against a store clock that runs ahead: the run learns of the takeover only from its
next refused renewal or commit.

### Schema versions

The file records its schema version: 2 since the fenced delete (which added `first_seq`, where a deleted thread's id
continues its event numbering), 3 and 4 for effect records, and 5 since claims record their tenant (`claim_tenant`,
with `claim_tenant_token`, the token of the claim the tenant belongs to), 6 for child threads, and 7 since each
checkpoint and event records when the store committed it, which retention judges age by (rows from before 7 are judged
by their producer's timestamps), and 8 for the thread registry (see [Finding threads](#finding-threads)), filled from
each thread's latest checkpoint when a version-7 file is opened, and 9 for tombstone reclamation (see
[Sweeping the whole store](#sweeping-the-whole-store)), which dates the tombstones a version-8 file holds from the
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

### What it stores

Only data: checkpoints, pending writes and events as JSON, never closures or class names, so a file can be read by
any build that knows the graph. Its tables are prefixed `llm4s_checkpoint_`, so the file can hold other tables
too. It keeps every checkpoint of a thread's history, as the next section describes: `history` pages through it
newest first by an index, so a long history costs a page, not a scan, and `prune` and `deleteThread` remove from it
in one transaction each, safely beside other stores writing the file. `prune` reads the thread's whole history and
event log inside its transaction, so on a very long log it holds the file for a while and other stores' writes wait,
up to `busyTimeout`; prune regularly, or off-peak, rather than once after months.

### File permissions

The file holds what users said and what tools returned in plain text, so only its owner should read it. On Linux
and macOS `open` creates a new file with mode `0600` before SQLite opens it, and SQLite gives the `-wal`, `-shm`
and `-journal` files beside it the same mode. An existing file keeps its mode: when it, or one of those files, is
readable or writable by its group or others, `open` logs a WARN naming it and opens it anyway; `chmod 600` the
files while no store has them open. The store creates no directory: give the one it is in mode `0700` too, as
`Files.createTempDirectory` does. Windows has no POSIX permissions and the store sets none: a new file inherits its
directory's ACL, so keep it in a directory only the service account can read (one under its user profile is, by
default). The memory (`SQLiteMemoryStore`, `VectorMemoryStore`) and RAG SQLite stores create their files the same
way ([#3087](https://github.com/llm4s/llm4s/issues/3087)).

## The PostgreSQL store

`PostgresCheckpointer`, in `llm4s-agent-checkpoint-postgres` (`org.llm4s.agent.graph.postgres`), keeps threads in a
PostgreSQL schema that runtimes on any number of machines share: the store for one agent service on several machines.
It needs PostgreSQL 12 or later (it uses a stored generated column and `hashtextextended`); its integration suite
runs on 16.
[Running agents on several machines](multiple-machines) puts it together with the run queue, workers, cancel,
tracing, metrics and retention into one service.

```scala
import org.llm4s.agent.graph.GraphRuntime
import org.llm4s.agent.graph.postgres.{ PostgresCheckpointer, PostgresCheckpointerConfig }

for
  store <- PostgresCheckpointer.open(
             "jdbc:postgresql://db:5432/app",
             user,
             password,
             PostgresCheckpointerConfig.default.withSchema("agents")
           )
  runtime = GraphRuntime(store)
  // ...
yield store.close()
```

`open` builds a HikariCP pool of its own; `PostgresCheckpointer.create(dataSource, ownsDataSource, config)` uses a
`DataSource` the application already has, and closes it with the store only if `ownsDataSource`.

- **One schema, created and migrated on open.** The tables live in the configured schema (`llm4s` by default), so
  the store can share a database. Opening creates the schema if it is missing and brings it to the current version in
  one transaction under an advisory lock, so instances starting together migrate it once; a schema already current
  is only read, so the application's role needs no `CREATE` once it exists. That transaction, and the wait for
  another instance's migration, are bounded by `migrationTimeout` (10 minutes by default), not `callTimeout`, so a
  step that rewrites a large table is not cut off; raise it for a very large database.
- **The database decides time.** Claim expiry and retention age are judged by the server's clock, never a host's, so
  skew between machines changes nothing.
- **Every write locks the thread's row** (`SELECT ... FOR UPDATE`) and checks the claim, the fence and the parent
  checkpoint before it writes; two rows are always locked in the order of their ids, so fenced commits never
  deadlock. Fencing tokens come from one sequence for the schema.
- **Text is stored exactly.** Stored JSON escapes non-ASCII text, so content holding an unpaired surrogate (a tool
  result cut mid-emoji) or a NUL reads back as written. An id that cannot be stored exactly - a thread, run, tenant,
  checkpoint or effect-key id holding a NUL or an unpaired surrogate - is refused with a `ValidationError`, as every
  store refuses it, and so is any other such text the store would send.
- **Every call returns within `connectionTimeout + callTimeout`** (5 + 5 seconds by default): the call timeout is set
  on the server for each transaction and enforced on the client, which discards a connection whose call overran it.
  A caller-supplied pool's own connection timeout stands in for `connectionTimeout`; set a driver socket timeout on it.
- **Subscriptions are told of commits** by `LISTEN`/`NOTIFY`. A commit that stores events, and a delete, notifies the
  schema's channel (`llm4s_checkpoint_<schema>`) inside its transaction, so only a commit that lands is announced;
  the payload is a hash of the thread id, nothing of its content. Each store opens one more connection, outside its
  pool, on its first watch (`ApplicationName` `llm4s-agent-checkpoint-postgres-listener`), and keeps it until
  `close`: count it when sizing `max_connections`. Over a `DataSource` that is not a HikariCP pool with a JDBC URL,
  that connection is taken from the `DataSource` instead, and held: its connections must unwrap to pgjdbc's
  `PGConnection` and reach the server directly. One that does not unwrap is logged once at WARN and never tried
  again, and the store polls. Behind a transaction-pooling proxy such as PgBouncer, `LISTEN` succeeds but no
  notification arrives, so the store polls too: point the store, or at least its listener, at the server or a
  session-pooled endpoint. A commit through any store over the schema wakes
  a waiting subscription within a second on a healthy database, whatever its `pollInterval`.
- **A lost listening connection degrades to polling.** While it is down - before it first opens, after the server or
  network drops it, or once its heartbeat (a `SELECT 1` whenever `callTimeout` passes quietly) fails - each watch
  reads once per `WatchPolicy.pollInterval`, as with SQLite, and the store reconnects in the background. A failure to
  connect or `LISTEN` is logged at WARN, its cause scrubbed of known secrets, at once and then at most once a minute
  while it lasts; `store.listening` says whether the listener is up, for a health check or a gauge. A
  notification is only a wake-up: the watch always reads the log, so a missed or repeated one loses nothing. Each
  watch still reads once per `pollInterval` while it waits, so where many subscriptions watch one database, a longer
  `pollInterval` cuts reads without slowing delivery.

### Upgrades

A release that changes neither the store's schema nor the checkpoint format can replace instances one at a time. A
release that changes either needs every instance stopped before the first new one starts: an old instance that meets
the newer schema refuses to open with `GraphError.UnsupportedStoreSchema`, and writes nothing, and one that was
already running when the new one migrated fails each write with the same error (every write checks the schema's
version as it begins), so it stops writing, though it keeps running until it is stopped. A migration may take up to
`migrationTimeout`.
[Running agents on several machines](multiple-machines#upgrades) covers the rest of a rolling upgrade: draining,
and runs in flight at an older graph version.

### Long-term memory on the same database

`store.longTermStore(limits)` - on a `PostgresCheckpointer` itself, so a store opened through
`CheckpointerConfigLoader.open()` is reached as `store.checkpointer` matched against `PostgresCheckpointer` - is a
`LongTermStore` (`org.llm4s.agent.harness`) in the same schema, over the same pool: the `/memories/` files an agent writes on one machine are there on every other, and so is anything else an
application keeps by `(Namespace, key)`
([spec](https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-11-22-postgres-long-term-store-design.md)).

```scala
import org.llm4s.agent.harness.{ CompositeBackend, StateFileBackend, StoreFileBackend, StoreLimits, VPath }

for
  memories <- StoreFileBackend(store.longTermStore(StoreLimits.default), Vector("memories"))
  mount    <- VPath("/memories")
  files    <- CompositeBackend(StateFileBackend(), mount -> memories)
yield files // thread state everywhere else, the shared store under /memories
```

- **It behaves as `InMemoryLongTermStore` does.** Both list keys in code-point order (UTF-8 bytes), and a
  `modify` whose change throws changes nothing, its token included. Both pass `LongTermStoreContract` (`llm4s-agent-testkit`), and
  check `StoreLimits` with the same code: 64 KiB an item, 1000 items and 4 MiB a namespace by default, counted in
  UTF-8 bytes. Each instance enforces the limits it was given, so give every machine the same.
- **A write is one transaction**, serialisable within its namespace on every machine (an advisory lock on the
  namespace), fenced by the run's claim token and recorded under the effect's key, so a run that is recovered on
  another machine applies each write once. Every call is bounded as the store's other calls are.
- **A tenant has its own namespaces.** `StoreFileBackend` keeps each run's tenant's files apart; nothing reads
  across namespaces. To offboard a tenant, `longTermStore.deleteTenant(Some(TenantId("acme")))` deletes every item of
  its namespaces by an index (schema 8), and `deleteNamespace(ns)` forgets one namespace
  ([#3269](https://github.com/llm4s/llm4s/issues/3269)). Neither is fenced: they are an operator's calls, so stop
  the tenant's runs first. `InMemoryLongTermStore` has both, and `forgetScope` for a deleted thread's fence.
- **A file read takes only what it reads.** `StoreFileBackend` reads a file by its key and lists a directory by its
  prefix; only a listing from `/` reads the whole namespace. A write still checks the tree's shape in its
  transaction.
- **Items outlive threads.** Deleting a thread, `prune` and the retention sweep never remove an item, and none
  expires by age; `updated_at` is the database's clock at the last write. What the store keeps per thread - the
  applied keys of effects in flight, and the newest claim token it has seen - goes with the thread: the keys when
  the thread is deleted, the token when its row is, tombstone included.
- **`search` is a keyword match**: the query, case-insensitively, as a substring of a key or of any string in a
  value. For a match by meaning, open the store with an index and call `semanticSearch` (below).
- **PostgreSQL text holds no NUL.** A key, or a tenant id, containing NUL is refused.
- **Values are stored in plain**, also when the checkpointer is wrapped for encryption: wrap this store too, with
  [`EncryptingLongTermStore`](#encrypting-the-long-term-store).

Opening a build with this store moves the schema to version 6 (three tables added, none changed); an older build
then refuses the schema, so upgrade every process sharing the database together. To write a store of your own, mix
`LongTermStoreContract` into a spec and implement `newStore` and `appliedKeys`.

### Semantic search over the long-term store

`semanticSearch(ns, query, limit)` ranks a namespace's items by meaning (#2771): best first, each with its score, the
cosine similarity of the item's text to the query's, ties in key order. A store has it when it is opened with a
`StoreIndex` - the `EmbeddingProvider` and model that embed, and which top-level fields of an item are embedded (every
string of the value when none are named):

```scala
import org.llm4s.agent.graph.TenantId
import org.llm4s.agent.graph.postgres.PostgresCheckpointer
import org.llm4s.agent.harness.{ Listing, Namespace, ScoredEntry, StoreIndex, StoreLimits }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

def recall(postgres: PostgresCheckpointer, embeddings: EmbeddingProvider, tenant: TenantId): Result[Listing[ScoredEntry]] =
  val model    = EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536)
  val index    = StoreIndex(embeddings, model, Vector("content"))
  val memories = postgres.longTermStore(StoreLimits.default, index) // or InMemoryLongTermStore(index)
  memories.semanticSearch(Namespace(Some(tenant), Vector("memories")), "what does the user prefer?", 5)
```

- **An item is embedded when a search first reaches it**, not when it is written: a write runs in a transaction that
  must not wait on a provider. A search embeds the query and every item written since a search last reached it, outside
  any transaction, in batches of 64, then ranks the namespace - which the store's limits bound - in the JVM, exactly.
- **Vectors are kept** in `checkpoint_store_vectors` (schema version 12), shared by every machine, with the digest of
  the text and the model (name and dimensions) that embedded it: an item whose text changed, or a store opened with
  another model, is embedded again. A vector is deleted with its item. Each write-back has its own transaction, so a
  concurrent namespace or tenant delete cannot deadlock the batch or roll back its other vectors. No `pgvector`
  extension is needed.
- **Give every machine the same index**, as the same limits.
- **An item the provider refuses to embed is left out**, not the search failed. An item's text is sent whole, so one
  longer than the model's input is refused by the provider: the batch is then sent again a text at a time, an item
  refused alone is left out of the ranking and its key logged at WARN, and the rest are ranked. Each later search asks
  once more for it, until the item is rewritten to fit. A failure worth sending again (a rate limit, a timeout, a
  5xx) still fails the search, as does a failure to embed the query.
- **A blank query is refused** (`BackendRefused`), as an over-long one and a `limit` below 1 are. An item whose score
  is not a number, because the provider's vector held one, ranks last.
- **A store opened without an index**, and `EncryptingLongTermStore` whatever it wraps, answer that they have no
  semantic search: a vector of an item's plaintext, kept beside its sealed value, would give the value away.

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
[Fencing](#fencing-a-run-that-lost-its-claim-stops-and-records-nothing)). `fork` does the same for its target.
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

## Encrypting what the store holds

A store keeps what users said and what tools returned in plain. `EncryptingCheckpointer`, `EncryptingRunQueue` and
`EncryptingLongTermStore` (`org.llm4s.agent.encryption`, experimental) wrap any store, its run queue and its
[long-term store](#long-term-memory-on-the-same-database) so those values are stored encrypted, with keys your
application holds: AES-256-GCM from the JDK, no schema change, and the same code over the in-memory, SQLite and
PostgreSQL checkpointers and run queues, and over `InMemoryLongTermStore` and the PostgreSQL long-term store (the
SQLite store has none).

```scala
import org.llm4s.agent.encryption.*

for
  store <- CheckpointerConfigLoader.open()
  queue <- store.runQueue
  key   <- EncryptionKey.fromBase64(KeyId("2026-11"), keyFromYourSecretStore) // 32 random bytes, Base64
  keys         = StaticKeySource(key)
  checkpointer = MeteredCheckpointer(EncryptingCheckpointer(store.checkpointer, keys), metrics)
  agent  <- Agent.builder("assistant", client).withRuntime(new GraphRuntime(checkpointer)).build()
  worker <- AgentWorker(EncryptingRunQueue(queue, keys), checkpointer, Seq(QueuedAgent(agent)), metrics = metrics)
yield worker
```

Wrap **both**: the queue is a separate SPI, and a queued query is the user's input (encryption protects what is
stored; to keep text out of the stores altogether, refuse or rewrite it in the turn's
[admission](middleware#admission), where input guardrails run). Every runtime, worker and
submitter of the service must use the wrappers with the same keys. Put `MeteredCheckpointer` outside, as above: it then
times commits with their encryption and still counts child tasks, whose events it reads before they are sealed.

The **long-term store is a third SPI**, and wrapping the checkpointer does not cover it: the `/memories/` files and
items an agent keeps across threads are stored in plain until you wrap it too
([below](#encrypting-the-long-term-store)).

- **Encrypted**: a checkpoint's state values, pending task inputs and parked questions; a pending write's updates,
  route payloads and question; a custom event's payload; an effect record's outcome; the error text of a settled
  run's outcome (a failure's message, an invalid typed answer's schema errors); a queue entry's `Start` input
  and `Resume` answers.
- **Still plain**, because the store orders, fences, lists and prunes by them: every id (thread, run, checkpoint,
  task, node, interrupt, entry, tenant) and submission key; statuses, timestamps, tokens and sequence
  numbers; which way a run settled (its outcome's case, a blocking guardrail's name, a failure's kind); the graph's
  id, version and shape, and the names of state keys; thread metadata (keep content out of it);
  trace contexts; the built-in events, with a failed run's error message, and a queue entry's failure message or
  cancel note; and the digests kept beside values, which let someone who can guess a value exactly confirm the guess.
  The size of each value shows too. Disk or database encryption still has a job. A guardrail's reason is in none of
  this: it is not stored at all, encrypted or not (see [Guardrails](guardrails)). A failed run's error message is
  sealed in its outcome and plain in its `graph.run_failed` event, so an error that quotes content still reaches the
  log.
- **Bound to its place.** Each value opens only on its thread and in its place (for a checkpoint: its tenant,
  checkpoint and state key), so one copied elsewhere in the database fails to open. Two things are not bound, because
  the store numbers them itself: a custom event to its sequence number, and a queued input to its entry id.
- **Failure is an error, never plaintext.** A missing key, a wrong key, a changed or moved value is a `Left`
  (`EncryptionError`); a write with no key for its tenant stores nothing.

**Keys.** `EncryptionKeySource` is the SPI: `current(tenant)` answers the key to write with and `key(id)` the key
that wrote a stored value. `StaticKeySource` holds keys in memory; implement the trait over your KMS for anything
else, caching what you fetch (both methods are on the commit path). Key material never appears in `toString`, a log
or an error.

```scala
val keys = StaticKeySource(december)            // every thread without a key of its own
  .withTenantKey(TenantId("acme"), acmeKey)     // acme's threads and queue entries
  .withRetiredKey(november)                     // still read, never written with
```

- **Per tenant.** A thread is sealed with its tenant's key. `StaticKeySource.tenantsOnly` has no default, so a tenant
  you gave no key cannot write at all.
- **Rotation.** Give the new key a new `KeyId` and keep the old one as retired. Every stored value names its key, so
  old rows stay readable and new writes use the new key. **Retention never makes a retired key droppable**: it always
  keeps each thread's latest checkpoint and its pending writes, and never removes effect records, so a thread idle
  since the rotation holds values sealed under the old key for as long as it exists, and a read of a row whose key is
  gone is `UnknownKey` - `latest`, `history`, `recover` and `resume` of that thread fail
  ([#3242](https://github.com/llm4s/llm4s/issues/3242)). To retire a key, **rewrap** the store, then **scan** it:
```scala
// 1. rotate: the new key is current, the old one retired
val rotated = EncryptingCheckpointer(store, StaticKeySource(december).withRetiredKey(november))

// 2. rewrap the whole store, a bounded page at a time; run it again for the threads it lists as busy or failed
@tailrec def rewrapFrom(after: Option[ThreadId], left: Vector[ThreadId]): Result[Vector[ThreadId]] =
  rotated.rewrap(after, RewrapPolicy(batchSize = 100, budget = 5.seconds)) match
    case Left(error) => Left(error)
    case Right(page) =>
      val notDone = left ++ page.busy ++ page.failed.keys
      page.next match
        case None       => Right(notDone)
        case Some(next) => rewrapFrom(Some(next), notDone)

// 3. scan the whole store: what it still holds, by key id
@tailrec def scanFrom(after: Option[ThreadId], found: KeyInventory, failed: Int): Result[(KeyInventory, Int)] =
  rotated.scanKeys(after) match
    case Left(error) => Left(error)
    case Right(page) =>
      val (all, unread) = (found ++ page.inventory, failed + page.failed.size)
      page.next match
        case None       => Right(all -> unread)
        case Some(next) => scanFrom(Some(next), all, unread)

// 4. drain the run queue: every entry submitted before the rotation closed (see below)
// 5. drop `november` - and plaintextReads - only once the scan counts nothing else and read every thread
val droppable = scanFrom(None, KeyInventory.empty, 0).map((found, unread) => unread == 0 && found.onlyUnder(Set(december.id)))
```

  - `rewrap` re-seals, in place, each checkpoint of every thread's history, the latest one's pending writes, its
    effect records and its custom events - also of a thread with no checkpoint, whose commits held only effect
    records or events: ids, sequence numbers and commit times stay as they were, and every value
    opens to what it held, so a replay, `recover` or `resume` sees the thread exactly as before.
  - It claims each thread it changes, as a run would, so a live run is never raced: a thread a run holds is listed in
    `busy` and left for a later pass, and a run that asks for a thread while the rewrap holds it is refused
    `ThreadBusy` for that moment. A thread already under its current key is only read. So a rewrap is idempotent, and
    safe to stop and start again from any cursor.
  - Each call visits at most `batchSize` threads for about `budget`, finishing the thread it is in, and returns the
    cursor to call again with until it is `None`.
  - `scanKeys` reads without opening anything, so it also counts values under a key the source no longer holds. Drop a
    retired key only once a full scan, made after the last rewrap pass, counts nothing under it and lists no failed
    thread.
  - **The run queue is not scanned or rewrapped.** `EncryptingRunQueue` seals each open entry's input with the key
    current when it was submitted, and opens it at every `take`. An entry submitted before the rotation and still
    open - waiting, or leased and retaken after its lease expires - fails its `take` with `UnknownKey` once the old
    key is gone, and stays at the head of its thread's queue. So before dropping a key, drain what was submitted
    under it: wait until every entry submitted before the rotation has closed. `queue.allDepths()` shows it when no
    agent's `oldestWaiting` is older than the rotation and no entry leased then is still leased - or stop submitting,
    let the workers empty the queue (every depth `0`), and drop the key then. Queue entries are short-lived, so this
    is a wait, not a migration.
  - Both need a store that can list its effect records and rewrite rows in place: `InMemoryCheckpointer`,
    `SqliteCheckpointer` and `PostgresCheckpointer` can; another store's threads come back in `failed`.
  - **The long-term store** has its own: `EncryptingLongTermStore.scanKeys(ns)` counts a namespace's items by the key
    that sealed them (and those in plain), and `rewrap(ns, maxItems)` re-seals up to `maxItems` of them under the
    tenant's current key, answering how many are left; call it until it answers `0` (#3325). A store lists no
    namespaces, so do it for each namespace your application uses. Each item is rewritten through `modify`, in the
    store's transaction, so it is safe while runs write and safe to run again; a rewritten item's `updated` time is
    the rewrap's. The outcomes the store records with each change are not counted or re-sealed: they keep the key
    current when the change ran until the guard forgets the thread's applied keys, so drop a key only once no thread
    that wrote with it can still be replayed.
- **Switching it on over an existing store.** Rows written before are plaintext, and by default reading one is
  refused (`NotEncrypted`), so that nobody who can write to the database can swap a ciphertext for a plaintext. Pass
  `EncryptionSettings().withPlaintextReads(true)` to the wrappers while old rows remain - writes are encrypted
  either way. Retention does not remove them either, so rewrap the store with the setting on, scan it, and turn the
  setting off once the scan counts no plaintext; until then the swap protection above does not hold.

- **Losing a key loses the data.** There is no recovery without it.

A thread put back to an earlier state of itself by someone who can write to the database still opens: encryption
binds a value to its place, not to its time. The design is
`docs/superpowers/specs/2026-11-22-checkpoint-encryption-design.md`.

### Encrypting the long-term store

`EncryptingLongTermStore` wraps any `LongTermStore` - `store.longTermStore(limits)`, `InMemoryLongTermStore` or your
own - with the same key source. Give the wrapper, never the store under it, to everything that takes the store, on
every instance:

```scala
val wanted = StoreLimits.default      // what callers may write: 64 KiB an item, 1000 items and 4 MiB a namespace
for
  memories <- StoreFileBackend(
                EncryptingLongTermStore(store.longTermStore(EncryptingLongTermStore.storageLimits(wanted)), keys),
                Vector("memories")
              )
  mount <- VPath("/memories")
  files <- CompositeBackend(StateFileBackend(), mount -> memories)
yield files // the files under /memories are stored encrypted
```

A `StoreFileBackend` over the wrapper needs nothing more: its files are items of the store.

- **Encrypted**: each item's value, and the outcome the store records with a write until the replay guard forgets
  it. A value opens only for its tenant, namespace and key, so one copied to another item, namespace or tenant fails.
- **Still plain**, because the store looks items up, lists and bounds by them: item keys (a file's path),
  namespaces and their tenants, `updated_at`, effect keys and claim tokens, the id of the key that sealed a value,
  and each value's size. Keep content out of keys and namespace paths.
- **Keys** are the namespace's tenant's: `keys.current(namespace.tenant)`, so `withTenantKey` seals a tenant's
  items as it seals its threads.
- **`semanticSearch` is refused**: a vector of the plaintext would reveal it.
- **`search` gives the same results** as without encryption, but the store cannot match ciphertext, so the wrapper
  reads the namespace, opens each value in key order and matches it itself, stopping once it has `limit` hits and
  one more. A search therefore costs up to the whole namespace read and decrypted - at most `maxItems` items and
  `maxBytes` bytes, 1000 and 4 MiB by default.
- **Limits mean what they meant.** The wrapper's `limits` are counted over what callers write, and it refuses with
  the messages the store gives. A sealed item is larger - at most `121 + 4n/3` bytes for `n` - so the wrapper offers
  the largest limits that always fit the store under it: over `StoreLimits.default`, about 48 KiB an item and
  2.9 MiB a namespace. Open the store with `EncryptingLongTermStore.storageLimits(wanted)`, as above, to offer exactly
  `wanted`; the item limit that can be offered tops out near 768 KiB. A write counts its namespace's bytes by
  reading the namespace once more than the store does.
- **Failure is an error, never plaintext or a shorter list.** One item that cannot be opened fails the `get`,
  `list` or `search` that reached it, and cannot be overwritten or deleted through the wrapper - a change is
  decided against the item as it is. Remove such an item through the store under it.
- **Items outlive retention**, so two things differ from threads. After a **rotation**, an item keeps its old key
  until it is next written: keep the retired key for as long as any item names it. And when **switching encryption on
  over a store that holds items**, pass `EncryptionSettings().withPlaintextReads(true)` and rewrite each item (read
  it and `put` it back) before removing the setting: no sweep will prune the plaintext for you.

## Writing a store

A store implements `Checkpointer`'s 17 abstract methods: `claim`, `renew` and `release` for claims; `commit`,
`latest`, `effect`, `history`, `checkpoint`, `latestOfRuns`, `eventsAfter`, `compactEvents`, `prune` and
`deleteThread` for a thread's data; `children`, `threads` and `incompleteThreads` for listing threads; and `sweep` for
the retention sweep. `awaitEventsAfter`, which subscriptions use to watch the store, has a default that polls
`eventsAfter`, and `owner` one that reads `latest`. The Scaladoc of `Checkpointer` states
the contract. In short:

- grant at most one live claim per thread, by the store's clock, and replace an expired one;
- record each claim's tenant (`ClaimRequest.tenantId`, returned as `RunClaim.tenantId`), and name a claim's holder
  to a later claim - as `BusyHolder.Run` in its `ThreadBusy`, or as its `RunClaim.takenOverFrom` - only when that
  claim is of the same tenant (`None` and `Some` differ); otherwise refuse with `BusyHolder.Unnamed` and leave
  `takenOverFrom` empty. A claim whose tenant the store cannot tell - stored before it recorded tenants - is of no
  tenant;
- give every claim a token greater than every token issued for that thread before, also after `deleteThread`;
- apply a `Commit` entirely or not at all, and only with the current claim's token (`StaleClaim`, checked first).
  With a `Commit.fence` of `(other, otherToken)`, apply it only if `otherToken` is also `other`'s current claim, in
  that same lock or transaction, the thread's own claim checked first (`StaleClaim` for `other` otherwise, writing
  nothing);
- delete a thread only with the current claim's token, checked in the same lock or transaction as the delete
  (`StaleClaim` otherwise, deleting nothing); a thread with no claim is refused too. With a `fence` of
  `(other, otherToken)`, delete only if `otherToken` is also `other`'s current claim, in that same lock or
  transaction, the thread's own claim checked first (`StaleClaim` for `other` otherwise, deleting nothing);
- keep, after `deleteThread`, where the thread's event numbering ended - a tombstone with no data, for a thread that
  numbered any event - and number the next thread of the id from one past the deleted thread's next number;
  refuse `eventsAfter`/`awaitEventsAfter` after a number of the deleted thread with `ThreadDeleted`
  (`Checkpointer.deleted(afterSeq, firstSeq)` is the rule), and read from `0`, or from just before the current
  thread's first event, from that first event. A store that wakes `awaitEventsAfter` on commits wakes it on a
  delete too;
- accept a new checkpoint only over the latest (`CheckpointConflict`) and with an id not already in the history,
  and pending writes only for it;
- keep every superseded checkpoint in the history until `prune`, a commit's `retractTurn` or `deleteThread`
  removes it, and keep pending writes for the latest only;
- on `retractTurn`, remove every checkpoint after the newest `Completed` or `Failed` one before adding the new one;
- number events contiguously inside the commit, and never reuse a number, also across `deleteThread`;
- record on each event the token of the commit that stored it (`EventRecord.committed(threadId, seq, commit.token,
  draft)`): a run's subscriptions tell its events from an earlier run's of the same `RunId` by it;
- release only with the current token, and treat any other as a no-op;
- return from `awaitEventsAfter` what `eventsAfter` would: at once if there is something, and otherwise within about
  its `timeout`. A store that can be told of commits, such as a database with a notification channel, overrides it
  to return as soon as one lands. It must then wake for commits made through every store over the same storage;
- tolerate the reading thread being interrupted at any point. Cancelling a subscription interrupts its watch, which
  may be in the middle of `eventsAfter` or `awaitEventsAfter`: that one call may fail (`CancelledError`), but the
  store must stay usable by every other thread. A driver whose I/O goes through a
  `java.nio.channels.InterruptibleChannel` (a `FileChannel` or `SocketChannel`) closes the channel when the thread is
  interrupted mid-read, so a store sharing one such connection between threads must read on a connection of its own
  for the watch, or replace a connection an interrupt closed;
- keep each thread's metadata, replaced only by a commit carrying `Commit.metadata` and removed by `deleteThread`, and
  answer `threads` and `incompleteThreads` from the latest checkpoint (its tenant, graph id, status and `deleting`),
  the claim judged by your clock, and when you last committed a checkpoint or metadata to the thread - tenant-scoped,
  root threads only, by an index, within your bound;
- return from every call within a bound you document - a configured timeout - whatever the storage is doing:
  waiting for a lock, another connection's write, the store's own earlier calls or the network. A call that reaches
  it fails, changing nothing (`GraphError.StoreUnavailable`), unless the commit was already in flight
  (`GraphError.CommitOutcomeUnknown`); `awaitEventsAfter` returns within its `timeout` plus the bound. A row that
  does not decode is `GraphError.StoreCorrupt`, a closed store `GraphError.StoreClosed`; a call made with the
  caller's interrupt flag set behaves as without it. Say which calls, if
  any, you cannot bound, and why. Keep the bound well inside `ttl - renewEvery` (see
  [When the store hangs](#when-the-store-hangs));
- recognise a commit sent again: one with the `Commit.id` and token of the thread's last applied commit, while that
  token is still the claim, applies nothing and returns the records that commit stored, checked right after the
  token. Keep the last applied commit's id, token and event range per thread, durably, and nothing older.
- recognise a claim sent again: one with the `ClaimRequest.id`, holder and tenant of the thread's live claim renews it
  to its `ttl` from now and returns it with its token and the `takenOverFrom` its grant named. Keep the request id and
  that named takeover with the claim, durably, and clear them when the claim goes.

### Testing it with the contract suite

```scala
// same version as llm4s-agent; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-agent-testkit" % llm4sVersion % Test
```

`CheckpointerContract` is the contract as a ScalaTest suite. Mix it into a spec and say how to make a store:

```scala
import org.llm4s.agent.graph.Checkpointer
import org.llm4s.agent.testkit.CheckpointerContract
import org.scalatest.flatspec.AnyFlatSpec

class MyCheckpointerContractSpec extends AnyFlatSpec with CheckpointerContract:
  protected def newCheckpointer(clock: java.time.Clock): Checkpointer =
    MyCheckpointer.open(freshDatabase(), clock)
```

It runs every case against your store: commits (also fenced by another thread's claim), conflicts, event numbering, compaction, `deleteThread` (fenced by
the current token and by the fence thread's, and a recreated thread numbered on past the deleted one, whose log a reader cannot continue), round
trips, the checkpoint history (paging, reads by id, unique ids, retraction and pruning by age, count and event
count), claims and fencing (also from many threads at once), each claim's tenant (a holder named only to a claim of
its own tenant, also across a reopen), and two or more `GraphRuntime`s contending over one
store - a live run refused elsewhere, renewal, takeover after expiry without re-running completed tasks, a stale
run's commits refused, only one of several runtimes admitted to recover a thread, `updateState` and `fork` fenced
against a live run, a blocked turn leaving nothing in the history, and another tenant's claim on a thread never
revealing its run to the thread's tenant through `ThreadBusy`, `RunRecoveredDetails.takenOverFrom` or `ClaimLost`. It also checks change notification:
`awaitEventsAfter` itself, and subscriptions in one runtime that receive another runtime's commits in order, mid-run,
across a restart, and only until they are cancelled or the thread is deleted. `InMemoryCheckpointer` passes it.

`newCheckpointer` is the one method a spec must write; the hooks below, each with a default, fit the suite to a
durable store:

```scala
class MyCheckpointerContractSpec extends AnyFlatSpec with CheckpointerContract:
  protected def newCheckpointer(clock: java.time.Clock): Checkpointer = MyCheckpointer.open(freshDatabase(), clock)

  // close the store and open the same storage again, as a restarted process would
  override protected def reopen(store: Checkpointer, clock: ManualClock): Checkpointer =
    store match
      case mine: MyCheckpointer =>
        mine.close()
        MyCheckpointer.open(mine.location, clock)
      case other => other
```

- **`reopen`** runs the cases that check a live claim, its token and the fencing of a stale holder survive a
  restart. It defaults to the same instance.
- **`sibling`** opens another store over the same storage, as another process would, while the first stays open:
  `MyCheckpointer.open(mine.location, clock)`. The change-notification cases put each runtime on a store of its own
  through it. It defaults to the same instance.
- **`boundedStore`** gives the case that checks the bound on every call a store configured with a short one, the
  bound it documents, and a way to make the storage busy from outside, as another process holding a write would:
  `CheckpointerContract.BoundedStore(store, bound, busy)`. The case makes many calls at once while the storage is
  busy, and fails if one takes longer than `bound` plus `boundGrace` (500 ms). It defaults to `None`, which skips the
  case: right for a store whose storage nothing outside it can hold, as `InMemoryCheckpointer`'s.
- **`advanceStoreClock`** is how the suite expires claims. By default it moves the `ManualClock` it handed to
  `newCheckpointer`, so the store must judge expiry by that `clock`. A store that can only use a clock of its own,
  such as a database server's `now()`, overrides it to make claims expire as if that clock had moved - by moving
  every stored expiry back by `by`, for example - and sets `exactExpiry = false`, so that `expiresAt` is checked by
  its effect rather than against the `ManualClock`.
- **`durable`** (`true` by default) says the store keeps what it holds beyond its instance. A case that restarts the
  store or opens a second one over its storage then cancels, naming the hook, when `reopen` or `sibling` hands the
  same instance back, rather than passing without testing anything (#3278). A store that keeps nothing beyond its
  instance, as `InMemoryCheckpointer`, sets it to `false`.
- **`contenders`** gives the cases that race many claims at once one store each over the same storage, `store`
  first: by default `store` and `n - 1` `sibling`s. **`closeExtra`** closes those extra stores (by default an
  `AutoCloseable` one).
- **`isolatedCheckpointer`** gives the retention-sweep cases a store over storage no other case shares: they page
  through every thread the store holds and move the mark new threads number their events from. It defaults to
  `newCheckpointer`, right when each case gets new storage; a spec whose cases share one database overrides it with
  a new database or schema.
- **`refuseDeletes`** makes removing one thread's rows fail until the returned function is called (a SQL store can
  install a trigger), for the cases that a sweep skips a thread it cannot prune and that a cut-short prune is
  finished. **`shortenSweepBudget`** makes each sweep call stop after the first thread of its page, for the case that
  a cut-short sweep resumes where it stopped. Their defaults (`None`, `false`) skip those cases.
- **`wakeBound`**, for a store told of commits rather than polling, is how soon a waiting `awaitEventsAfter` must
  return after a commit through a `sibling`. `None`, the default, skips the case.
- **`contractWait`** (10 seconds) is how long a case waits for a run or a background step before it fails.

## See also

- [Running agents on several machines](multiple-machines): one agent service on several instances over the
  PostgreSQL store - the run queue, workers, cancel, busy-thread policy, tracing, metrics, retention and upgrades.
- [Streaming events](streaming): subscribing to a thread's events, which a store numbers and replays.
- The design records: [§4.16](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.16-stage-2-slice-1-the-durable-checkpointer-contract.md), the
  design of claims and fencing; [§4.19](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.19-stage-2-slice-3-checkpoint-history-fork-and-retention.md), history,
  fork, `updateState` and retention; and [§4.21](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.21-stage-2-slice-6-live-subscriptions-across-runtimes.md),
  subscriptions across runtimes.
- [Migration guide](../../reference/migration#stage-2-migration-durable-execution): what changed for code that
  implemented `Checkpointer` or built a `Commit`.
