# DRAFT: a durable task store for `llm4s-agent-a2a` (#2450, slice A2)

Status: draft for discussion on #2450. No code yet. Written from reading `TaskStore.scala`, `A2aOptions.scala`,
`Interrupts.scala`, RFC 0014 and `RunQueue.scala` on `main`. Items marked **(open)** are questions
for the maintainers; items marked **(unchecked)** I have not verified.

## Problem

`TaskStore` keeps every task in one in-memory `LinkedHashMap` behind one lock. So:

1. A restart forgets every task. A client's `GetTask` answers `TaskNotFoundError`, and a turn that was suspended for
   input is refused (`refused`, "a turn this server holds no task for").
2. Two servers behind one load balancer cannot see each other's tasks, so `GetTask` and `ListTasks` depend on which
   server the request hits.
3. `maxTasks` forgets the oldest finished task. That is a memory bound, not a retention policy.

The thread (history) is already durable through the agent's `Checkpointer`. Only the task (status, answer, pending
questions) is lost.

## What would be stored

Everything in `TaskRecord` except what is live:

| Field | Stored? | Note |
| --- | --- | --- |
| `id`, `contextId`, `thread`, `scope` (tenant + principal) | yes | the key is `(tenant, id)` |
| `state`, `answer`, `message`, `updated`, `waitingSince` | yes | `message` is stored as JSON |
| `pending` (`PendingInterrupt`: id, kind, description, answerAs) | yes | `InterruptId` is an opaque `String`; `InterruptKind` is an a2a-private enum with a `wire` string, so both round-trip. `description` is already `ujson.Obj` |
| `entry`: the run queue's `EntryId` | yes, optional | not in `TaskRecord` yet: empty until the queue step, which the design's A2 row needs it for (task id to thread and entry) |
| `run: Option[AgentRun]` | **no** | a live handle; meaningless after a restart |
| `turn: CompletableFuture[TurnEnd]` | **no** | in-process wait; see "Waiting" |

## Restart rule

A task found in `Submitted` or `Working` after a restart has lost its run. Proposal: on first read it becomes `FAILED`
with a fixed message ("the server restarted while the task was running"), never silently `WORKING` forever.
`INPUT_REQUIRED` survives: its thread is suspended in the checkpointer, so a resume still works. **(open)** Should a
`Working` task instead be re-run from its last checkpoint? That is the run queue's job (`RunQueue`), which the
plan puts after the store, so the first version only fails it.

## Where it lives

RFC 0014 says the module "defines no SPI" and "changes no persisted format". A durable store does both, so the RFC
needs a short amendment, and the Experimental tier is what allows it.

**(open)** Three placements, smallest first:

- **A.** A small `A2aTaskStore` trait in `llm4s-agent-a2a` (`get`, `put`, `list` by scope and update time, `forget`)
  with the current in-memory code as its default, and SQLite and Postgres implementations in new files of
  `agent-checkpoint-sqlite` and `agent-checkpoint-postgres`, beside `SqliteRunQueue` and `PostgresRunQueue`, sharing
  their connection and schema migration. The new trait is public, so it needs `@Experimental`.
- **B.** Store each task as a `LongTermStore` item under a namespace per tenant. No new trait, but that store is a
  key-value store with size limits (`StoreLimits`: 64 KiB an item by default) and `list` returns entries in key order only (by key prefix, by code point),
  not by update time, which `ListTasks` needs. So B would sort every tenant's tasks in memory for each page.
- **C.** A new module `llm4s-agent-a2a-store-*`. More build work (coverage floor, CI leg, bom) than A for the same
  result.

Proposal (the author's choice): A, because `ListTasks` needs an index on `(tenant, updated)` and the checkpointer databases already exist.

## Concurrency

Today one `synchronized` lock makes `claim` (InputRequired to Working, so two resumes never race) and `ending`/`settle`
atomic. With a database shared by two servers the lock is not enough. Proposal: every transition that the lock protects
becomes a conditional update (`UPDATE ... WHERE id = ? AND state = ?`, which returns whether it won), so the second
resume of a task gets the same `not waiting for input` error it gets now. The in-memory store keeps its lock.

## Waiting and `SubscribeToTask`

`TaskRecord.turn` (a `CompletableFuture`) is how `SubscribeToTask` and `SendStreamingMessage` (#4615) wait for a
turn's end; a blocking `SendMessage` waits on the run itself (`run.await()`). It stays in process: a subscriber on server B to a task run by server A would poll the stored state.
**(open)** Polling interval, or a change notification (`PostgresLiveRelay` and `ChangeNotifier` exist; unchecked
whether they fit)? First version: poll, with the interval an `A2aOptions` setting.

## Limits and expiry

`maxTasks` and `maxTasksPerTenant` keep their meaning but become a count query and a delete of the oldest finished
task in the same transaction as the insert. `inputTimeout` stays: `expire` runs when a task is read, and becomes a
conditional update so two servers do not both close it. **(open)** A time-based retention (for example forget a finished
task after 30 days) as a new option, or leave the count limits as they are?

## `ListTasks`

`ListTasks` (#4221) pages by `updated` with a cursor. `TaskStore.touch` makes `updated` unique within one process. Across
servers it is not: two servers can stamp the same microsecond. Proposal: the page key is `(updated, id)`, and the cursor
carries both. Today the token is the `updated` time in microseconds as decimal text (`TaskQuery.token`); it would gain the id. Clients treat it as opaque (A2A spec text unchecked).

## Out of scope

The run queue (`RunSubmitter`), re-running `Working` tasks, push notifications, and a migration of existing tasks
(there are none: the current store has nothing on disk).

## Tests

A contract spec for `A2aTaskStore`, run against the in-memory, SQLite and (tagged, `modules/it`) Postgres stores, the
way `CheckpointerContract` is (`agent-testkit`). Cases: create and read, tenant isolation (another tenant's id is
`NotFound`), a lost `claim` race, expiry, page order with equal `updated`, the per-tenant limit, a restart turning
`Working` into `Failed`.

## Questions for Rory

1. We propose placement A (see "Where it lives"). Is that right?
2. Restart: fail a `Working` task, or leave re-running it to the queue step?
3. Is an amendment to RFC 0014 the right place to record "this module now has an SPI and a stored format"?
4. Should the Postgres part wait until the SQLite one is merged?
