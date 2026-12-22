---
layout: page
title: Claims, Recovery and Fencing
description: "How LLM4S checkpoint stores keep one run per thread: claims and fencing tokens, recovering a run whose process died, a hung store, and cross-runtime events."
search_title: "Agent run claims, recovery and fencing in Scala"
nav_order: 1
parent: Durable Checkpointers
grand_parent: Agents
cites_closed_issues: [1919]
cites_issues: [3262, 3264, 3338]
type: guide
module: llm4s-agent
---

# Claims, Recovery and Fencing
{: .no_toc }

How a store lets a thread run one run at a time, and what happens when a run's process dies or its store hangs.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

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
  [Deleting a thread](checkpoint-history#deleting-a-thread)).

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
plus the time its own SQL takes (see [The SQLite store](sqlite-checkpointer)); `InMemoryCheckpointer` never waits on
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

## Subscriptions across runtimes

A subscription sees every commit on its thread, made through any runtime or process that shares the store, not
only through its own: durable events in `seq` order, without gap or duplicate, as for its own runtime's commits.
(Where another runtime's commit falls among this runtime's live events is not fixed: it depends on whether the
subscription's initial replay, its store watch or a hand-over's gap read delivers it first; see
[Ordering across runtimes](streaming#ordering-across-runtimes).) Each live subscription
watches the store with `Checkpointer.awaitEventsAfter`. A store that is told of commits, such as PostgreSQL's (by
`LISTEN`/`NOTIFY`, [the PostgreSQL store](postgres-checkpointer)), returns at once. A store that is not, such as SQLite, is polled every `WatchPolicy.pollInterval` (250 ms by default):

```scala
val runtime = GraphRuntime(store, watch = WatchPolicy(pollInterval = 100.millis))
```

The watch brings durable events only. Live progress is never stored, and crosses runtimes only when they share a
[`LiveRelay`](streaming#live-events-across-runtimes). A thread deleted through any runtime ends its
subscriptions with `ThreadDeleted`, with the exceptions [Deleting a thread](checkpoint-history#deleting-a-thread) lists. See
[Subscriptions across runtimes](streaming#subscriptions-across-runtimes) for the delivery and back-pressure rules.
