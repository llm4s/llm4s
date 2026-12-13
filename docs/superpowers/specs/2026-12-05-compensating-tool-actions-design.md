# Compensating tool actions

[#2454](https://github.com/llm4s/llm4s/issues/2454). Deferred by Decision 11 of the Stage 5 spec
(`2026-10-20-stage-5-production-design.md`); the parity page (`docs/reference/agent-platform-parity.md`) marked it
*Deferred*. Idempotency keys and `ReplayGuard` (design §4.17, §4.24) stop a tool's side effect from happening twice.
Before this change, nothing could undo a side effect. This document settles the issue's open questions. The code is in
`llm4s-agent`: `ToolCompensation`, `AgentToolSpec.withCompensation` and `AgentTool.fromToolFunction(function,
compensate)`, the compensation journal in the tool loop, and `Agent.compensate`. All of it is `@Experimental`.

## Intent

A run can fail, be cancelled or be blocked by a guardrail after a tool has charged a card, booked a seat or sent a
message. The runtime already undoes the run's *state*: an output Block retracts the turn's messages and every key the
turn wrote (§4.22), and `abandon` closes a turn without running anything again (#1750). The external effect stays.
Saga-style compensation lets a tool declare how to undo a successful call. The application can then undo the turn,
newest call first, without the undo itself running twice.

## Decisions

1. **Declaration: on the tool, taking the original call and its recorded result.**
   `AgentToolSpec.withCompensation((A, ToolCompensation) => Result[Unit])`, with the arguments decoded, and for a core
   `ToolFunction`, `AgentTool.fromToolFunction(function, compensate: ToolCompensation => Result[Unit])`, which puts the
   undo on the adapted tool's spec. A `ToolCompensation` holds the call (`ToolCallInfo`: its id and idempotency key), the arguments it ran with
   (an approval's edit included), its result as JSON (the text of a content-parts result) and the undo's own
   `idempotencyKey`. The record keeps the text of a parts result, not its media: every checkpoint copies the
   record, and an undo identifies an effect by its key and arguments, not by an image.
   - *Rejected: a field on `ToolFunction` (`ToolFunction.withCompensation`), as the issue first suggested.*
     `ToolFunction` is `@Stable` in core and frozen by the 1.0 MiMa baseline. A case-class field is a public accessor,
     and `stabilityTierCheck` refuses a `@Stable` member that names an `@Experimental` type. So the field would
     commit the compensation's shape to 1.x before anyone has used it. The adapter overload gives a `ToolFunction` the
     same declaration, and `ToolCompensation` can move to core once the shape is stable. Only the agent runs
     compensations, so the type lives where it is used.
   - *Rejected: a separate `Compensator` registry keyed by tool name.* The undo belongs with the tool. A registry can
     drift from the tool set and has no typed arguments.

2. **Record: a loop-owned state key, committed with the call's result.** When a call of a tool that declares a
   compensation succeeds, the call's task commits a `CompensationRecord` (agent, tool, call id, idempotency key,
   arguments, result, status `Pending`) in the same update as the call's result. So a call whose result is stored is
   recorded, and a call cut short by a cancel or crash is not. Its effect is then unknown, and it has no result to
   undo against. The key (`compensations`) is part of the graph only when some tool of the family declares a
   compensation, as the lock queue is, so every other agent's graph and checkpoints are unchanged. A tool or
   middleware cannot declare it.
   - The cost: a snapshot that holds a value for a key the graph lacks does not restore, so a thread that holds
     records is refused by an agent rebuilt with no compensating tool at all (`run` and `compensate` alike), as a
     thread holding a removed middleware's state is. An agent that keeps any compensating tool restores it, and
     answers a record whose own tool is gone `Failed`. Clearing the journal removes the key rather than storing an
     empty journal, so the refusal lasts only until a turn on an agent with a compensating tool has cleared it.
   - *Not done: the key in every loop's graph.* It would lift that refusal, but a snapshot records its graph's keys
     (its fingerprint and shape), so every agent's checkpoints would differ from those 1.0.0 wrote
     (`ObjectOutputFormatPinSpec` pins them byte for byte). Left for a decision of its own.
   - The journal holds **the latest turn's calls**: the input clears it as a turn starts, as it clears the turn's
     counted children. This keeps it bounded. Within a turn it is exactly the set the issue's triggers concern.
   - **A turn refused at its input clears it too**: an admission's block, a `beforeAgent` `Left` and a blank query
     each commit the reset with the Block. Otherwise the turn before, which completed, would still be in the
     journal, and compensating the refused turn (the usual answer to `AgentStatus.Blocked`) would undo it. The reset
     is written only to a thread that holds a journal.
     - *Rejected: scoping `compensate` to the records of the run that just ended.* A turn spans runs (`recover`,
       `resume`), so records would need a turn identity that the tool task does not have, and the stored record
       would grow a field for it.
   - The stored forms of `CompensationRecord`, `CompensationStatus` and `CompensationUpdate` are pinned by
     `CompensationJournalWireFormatSpec`.
   - An **output Block's retraction leaves it**. The block restores only the keys tools and middleware wrote, so the
     records of a blocked turn's calls stay. This is the point: the block undid the state, and the journal tells the
     caller which effects remain.

3. **When it runs, and who decides: the application, by calling `Agent.compensate(threadId)`.** The runtime never
   compensates on its own, and neither does the model. The runtime cannot tell a failed run that `recover` will
   continue from one that will be given up, or a blocked turn the caller accepts from one it rolls back. Compensating
   too early would undo effects that a recovered run then relies on. A human approval is the application's decision
   to call it. The triggers the issue names map onto the existing runtime:
   - *Guardrail block after a tool ran*: the turn ends `Blocked`, with the thread at rest. `compensate` undoes the
     turn's records.
   - *Failed or cancelled run*: the thread has an incomplete run, which `compensate` refuses (`ValidationError`)
     because `recover` may still continue it. `abandon` closes it without running anything. `compensate` then undoes
     the calls that committed. A suspended thread is `PendingInterrupts`: answer it first.
   - *Rewind / fork*: `fork` copies the source checkpoint's state, records included, and changes nothing. The fork's
     records keep the source calls' idempotency keys, so an undo of one call from either thread sends the same
     undo key, and a target that honours keys undoes it once. Undoing a rewound turn is the same call on the source.
   - A *completed* turn can be compensated too, when the caller decides it should not stand.
   - *Rejected: a `CompensationPolicy` on the builder that fires on `Blocked`, `Failed` or cancellation.* That policy
     would have to be overridden for every recoverable failure. It would also run undo code inside the failing run's
     settle path, where a second failure has nowhere to go.

4. **Durability: each outcome is committed as soon as it returns, through `GraphRuntime.updateState`.**
   `compensate` reads the latest checkpoint, runs the newest record that is not `Compensated`, and commits its
   outcome (`Compensated` or `Failed(message)`) as a new checkpoint with a `StateUpdated` event, fenced by a claim
   and checked against the checkpoint it read (`CheckpointConflict`). Then it repeats. A record compensated is
   never compensated again, by this runtime or by another sharing the store: a second process finishes the pass
   (W2 recovery). A process that dies between an undo and its commit runs that undo again at the next call. "Exactly
   once" is therefore what it is for tools: at least once, with a stable key (`ToolCompensation.keyOf`, the call's key
   with `/compensate` appended), so the effect is once at a target that honours the key.
   - *Rejected: new `RunEvent` cases (`CompensationStarted`/`Completed`).* The state record is the durable source of
     truth and the `StateUpdated` event marks each commit. New event kinds would change every store's event codec and
     the AG-UI and tracing mappings for no information the record lacks. They can be added if a consumer needs them.
   - *Rejected: running the pass as graph tasks under one run.* That would give per-task recovery, but it needs a
     second entry into the loop graph, and a thread already settled would have to be reopened as `Running`.
     Per-record commits give the same guarantee with the public `updateState`.

5. **Ordering and failure: reverse commit order. A failure stops the pass.** Records are undone newest first: in
   reverse of the order their calls committed, which for a batch of parallel calls is the batch's frontier order. A
   compensation that returns `Left`, throws, or whose tool is gone or no longer declares one is recorded `Failed(message)` and stops the pass. No earlier call is undone while a later one still stands, which is the saga rule. The next
   `compensate` runs the failed one again, with the same key, then goes on. An interrupt stops the pass with
   `CancelledError`, recording nothing for the undo it cut short. `compensate` returns the turn's records, in commit
   order, with their statuses. A failed compensation is an outcome there, not a `Left`, as a guardrail block is.

## Limits

- Compensation covers the latest turn. Start the next turn only after compensating, because the new turn clears the
  records.
- A run that fails at its input before the turn is stored (a cancel, an unavailable guardrail, a failing hook)
  commits nothing, so it does not clear the journal. `abandon`, and a queue worker's settle, clear it instead: the
  runtime tells them the run was still at the graph's entry task. Until one of them runs the thread has an
  incomplete run, which `compensate` refuses.
- A `wrapToolCall` middleware that returns a success without running the tool still leaves a record: the loop
  records the call's outcome, and cannot tell who produced it.
- `CompensationStatus.Failed` stores the compensation's error message in the checkpoint as given.
- A subagent's calls are recorded in its child thread. `compensate` refuses a child thread, and the parent's
  `compensate` does not reach into children. Compensating delegated work is a later issue.
- A turn must not start on the thread while `compensate` runs. The runtime detects it (`CheckpointConflict` or
  `ThreadBusy`), but only after the undo it could not record has run.
