# Background subagents, slice B1: the kernel

- **Status:** built (this PR). Part of #2452.
- **Design:** the whole feature is designed in
  [`2026-11-22-background-subagents-design.md`](2026-11-22-background-subagents-design.md) (merged in #2762), which
  answers the issue's open questions and splits the work into slices B1 to B8. This record covers B1 only: what it
  builds, the choices the main design left to the slice, and what it leaves to later slices.
- **Checked against** `main` at `347281046` (2026-12-05).

## What B1 builds

B1 is the kernel the later slices stand on. It adds nothing a model or an application can call yet: no agent starts a
background child until B2 adds `start_task`.

1. **`RunOrigin.background: Option[AgentId]`**, the agent whose call started the child without waiting for it; `None`
   for a `task` child. Appended last, defaulting to `None`, with `withBackground` (a value or an `Option`) and
   `isBackground`; the six-argument `apply` stays as an overload. A thread is a background child only because its
   latest checkpoint's origin says so, never because of its id (rule B-1, 4.41).
2. **Checkpoint format 10.** The migration from 9 rewrites nothing - every earlier child was waited for - but a build
   that ignored the field would read a background child as a `task` child and abandon it at its parent's next `start`,
   so an older build must refuse the format (Stage 5 Decision 9). Format 9 shipped in 0.7.0, so the bump is needed.
3. **`GraphRuntime.registerChild`** (`private[agent]`): `startChild`'s admission - the child's first checkpoint, with
   its origin, fenced by the parent's claim (#2071) - and then nothing run: the child's claim and the runtime's hold
   are given back at once. The child is left `Running` at its first checkpoint, exactly the state a crash just after
   a start's first commit leaves, which `recoverChild` already continues (rule B-2).
4. **The unfenced continuation.** `recoverChild` with no `parentClaim` already admits a child without checking its
   parent; B1 documents it as how a background child is driven after the parent's run that registered it has ended.
5. **Child retention** (`keepChildren`) leaves a background child alone: a running or suspended one is never settled
   as abandoned at the parent's next `start` or terminal pass, and a settled one is neither pruned nor counted against
   `childRetention`. The cascade delete still takes it with its parent's thread.

## Decisions B1 makes

- **Register, then recover, for both drivers.** The main design has the in-process driver run the child straight
  from its start (`startChild` not awaited) and the queue driver register it and release. B1 gives one entry point,
  `registerChild`, that never runs anything; both drivers then continue the child with `recoverChild` (the queue
  driver through a `QueuedInput.Recover` entry, which `AttemptPlan` already handles). One path means one crash window
  to test, and the first run is the same as every later one. The cost is one claim taken and given back, which is
  small beside a model call. *Rejected:* a `launch` flag on `startChild`, which would give the parent's run a handle
  to a run it must not own.
- **`registering` beside `exclusively`.** The admission is shared (`startAdmission`, factored out of `startOn`); only
  what follows it differs: `exclusively` launches the run, `registering` releases the store claim and the thread
  whatever the admission returned. No event hub observation is made, since nothing runs.
- **Settled background children are kept, not pruned by count.** The main design makes a settled background child
  prunable once collected or `resultTtl` after it settled (B2, B3). Until those exist, pruning one by count could
  delete a result its parent has not read, so B1 keeps every background child until its parent's thread is deleted.
  The bound on how many there are is `maxBackgroundTasks` (B2).
- **No public driver yet.** `registerChild` is `private[agent]`; `RunOrigin.withBackground` is public because
  `RunOrigin` is, and so a store's contract can write one.

## Tests

- `ChildThreadSpec`: registration commits one `Running` checkpoint with the background origin and gives the child's
  claim back; a registered child is continued to completion by `recoverChild` with no parent claim while another run
  holds the parent; a parent taken over before the first commit registers nothing (`ClaimLost` on the parent); a
  second registration is `ThreadExists`, and the public `start` and `recover` are `ChildThread`; retention at the
  parent's next `start` abandons, prunes and counts no background child while pruning `task` children; a cascade
  delete takes a background child; a format-9 child checkpoint reads with no `background`, and a background origin
  round-trips; `RunOrigin`'s setters and both `apply`s.
- `CheckpointerContract`: a background child's origin reads back on the latest and in its parent's `children`, across
  a reopen, on every store (in memory, SQLite, encrypted, PostgreSQL).

## Left to later slices

B2 (the tools in process, the grant and `maxLifetime`, collected-once usage, `BackgroundTaskStarted`), B3 (the
lifecycle: cancel flows down, a cut batch's child, delete through a queue, `resultTtl`, re-drive at admission), B4
(`wait_tasks`), B5 (the queue driver), B6 (waiting children), B7 (waking the parent) and B8 (harness, guide, parity
row), as the main design's slice map has them. The parity row stays *Deferred* until B8.
