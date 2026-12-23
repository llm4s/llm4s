---
layout: page
title: Writing a Checkpointer
description: "Implement the LLM4S Checkpointer contract for a store of your own, and test it with the CheckpointerContract suite from llm4s-agent-testkit."
nav_order: 6
parent: Durable Checkpointers
grand_parent: Agents
type: guide
module: llm4s-agent
---

# Writing a Checkpointer
{: .no_toc }

Implement `Checkpointer` for a store of your own, and test it against the contract every store must meet.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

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
  [When the store hangs](checkpointer-claims#when-the-store-hangs));
- recognise a commit sent again: one with the `Commit.id` and token of the thread's last applied commit, while that
  token is still the claim, applies nothing and returns the records that commit stored, checked right after the
  token. Keep the last applied commit's id, token and event range per thread, durably, and nothing older.
- recognise a claim sent again: one with the `ClaimRequest.id`, holder and tenant of the thread's live claim renews it
  to its `ttl` from now and returns it with its token and the `takenOverFrom` its grant named. Keep the request id and
  that named takeover with the claim, durably, and clear them when the claim goes.

## Testing it with the contract suite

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
