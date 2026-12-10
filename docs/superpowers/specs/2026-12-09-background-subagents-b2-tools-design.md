# Background subagents, slice B2: tools in process

- **Status:** implementation record for #2452. Builds on B1 (`2026-12-05-background-subagents-b1-kernel-design.md`) and the accepted sliced design.
- **Scope:** depth-0 generic and typed `start_task`, non-blocking `check_task`, `list_tasks`, `cancel_task`, fixed grants, bounds, dynamic status, collected-once usage, durable events, metrics, and in-process recovery over real child threads. B3-B8 remain separate.

## Journal and execution

The child thread remains the only task journal. A start resolves the derived child before counting a new registration, writes `DelegationKeys.input` and a fixed `ChildGrant` through `registerChild` under the parent fence, releases that claim, then calls `recoverChild` without a parent fence. The in-process driver retains only execution ownership (`AgentRun` handles), never a second task record. Reads and cancellation resolve `<agent>/<24 hex>` beneath the calling parent and then require tenant, origin parent, origin agent, and `origin.background` to match.

A family catalog binds `(origin.background, origin.agent)` to the real `Agent`, including after a handoff. Background recovery continues `origin.trace`, creates no nested parent stream, and records parent thread/run metadata on `AgentRunEnded`. Read-triggered recovery is the B2 exception to admission-time re-drive. An orphan has no `BackgroundTaskStarted`, but is listed and can be re-driven by a background read.

`start_task` and typed starts share `(Invoke, task:<agent>)` and one batch lock. `cancel_task` validates the id before deriving the same grant. Only starts consume `maxTasksPerTurn`; only new registrations consume `maxBackgroundTasks`. The latter counts unsettled `children(parent)`, while replay at the bound remains valid.

## Fixed grant and lifetime

At registration: steps are `TaskBudget.maxSteps`, else the definition's own `maxSteps`, else the parent agent's `maxSteps`, with no parent-turn remainder cap. Tokens are the task budget cap limited by the starting run's remaining tokens, or unlimited when neither applies. Time is `min(TaskBudget.timeout, BackgroundConfig.maxLifetime)` from the recorded `RunOrigin.startedAt`, never a parent deadline. Later admissions consume this stored grant and fold failed-attempt usage/steps without narrowing it from a later parent. `maxConcurrentChildren` remains synchronous-only.

The recommended open choices are adopted: one-hour default lifetime, depth-0-only background tools, and collected background usage included in full result/thread/run usage but excluded from the collecting run's token budget. Failed-task lost usage stays the parent's own model usage.

## Collection and crash outcomes

A terminal `check_task` performs a child-claim compare-and-set of `DelegationKeys.collected` to its call's `IdempotencyKey`. A newly marked child and a same-key replay authorize the whole-life roll-up and `TaskEnded`; another key receives the report with neither. The amendment preserves terminal run id, status, outcome, origin, and frontier. `list_tasks` and `cancel_task` never collect. Per-task dedup prevents wrapper repetition from duplicating usage or events.

- After registration, before start-result commit: same-call replay validates digest and returns the same id, driving at most one continuation.
- After start-result commit: no replay; the child still finishes once.
- Registration followed by an Async/OnExit different replan: no started event; a later background read lists and re-drives the orphan.
- After collection mark, before parent result: same-key retry adds usage/event; a different call adds neither (accepted under-count).
- Live cancellation uses `stopSettling` with `RunOutcome.Failed(kind = "Cancelled")`; unowned registration uses unfenced `settleChild`. Repeated cancellation and cancellation of terminal children do not overwrite outcomes or collect.

`BackgroundTaskStarted` is durable only with a committed start result. `TaskEnded` is durable only with an authorized collecting result. Background task-start metrics come from the former, not registration/recovery `RunStarted`; task-end metrics come from the latter.

## Tracing decision and scope conflict

Start-span parentage is representable and is implemented through `RunOrigin.trace`. The initial continuation receives the starting parent run; later recoveries resolve parent thread/run metadata from the durable `BackgroundTaskStarted` event. An orphan created by a different replan has no such event, and `RunOrigin` has no parent-run field, so its `AgentRunEnded.parentRunId` remains absent rather than inventing an id; its parent thread and start span remain correct.

The accepted design also asks for a child-thread-id attribute on check/cancel spans. `TraceSpan` and agent `ToolExecuted` currently expose no attribute channel, and adding one would require a separately reviewed additive core SPI change plus backend mappings. B2 therefore explicitly defers that attribute; it does not hide ids in tool input/output content or broaden core. This is an open follow-up for the tracing contract, not a claim that the requirement is implemented.

`maxWait` and `resultTtl` are validated configuration for B4/B3 but are not wired here. `notifyParent = true` is refused until B7. No checkpoint-format or SQL change is introduced; format remains 10. No parent cancellation cascade, admission re-drive, wait tool, queue driver, public waiting/resume API, notification, preset enablement, or language wrapper is added.

## Verification

Shared behaviors run against fresh in-memory and reopened SQLite stores with real agents, child claims, replay, and checkpoints. Focused suites cover configuration/growth compatibility, permission denial/ask/edit, origin and tenant refusal, parallel bounds, grant/lifetime, collection races and crash windows, usage/budget separation, durable events, metrics, and tracing. Docker/PostgreSQL and live providers are outside B2.
