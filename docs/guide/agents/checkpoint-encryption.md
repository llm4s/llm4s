---
layout: page
title: Checkpoint Encryption
description: "Encrypt what an LLM4S checkpoint store, run queue and long-term store hold, with AES-256-GCM keys your application holds, per tenant, and rotate them."
search_title: "Encrypt agent checkpoints in Scala"
nav_order: 5
parent: Durable Checkpointers
grand_parent: Agents
type: guide
module: llm4s-agent
---

# Checkpoint Encryption
{: .no_toc }

Store what users said and what tools returned encrypted, with keys your application holds.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

A store keeps what users said and what tools returned in plain. `EncryptingCheckpointer`, `EncryptingRunQueue` and
`EncryptingLongTermStore` (`org.llm4s.agent.encryption`, experimental) wrap any store, its run queue and its
[long-term store](postgres-checkpointer#long-term-memory-on-the-same-database) so those values are stored encrypted, with keys your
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

The sample `org.llm4s.samples.durable.EncryptedCheckpointsExample` runs an agent on an `EncryptingCheckpointer`
with keys held in memory: it shows what the raw store holds, rotates the key, and shows that a key source without
the retired key cannot read the old turn. It needs no API key:
`sbt "samples/runMain org.llm4s.samples.durable.EncryptedCheckpointsExample"`.

## Encrypting the long-term store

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

## Live events on the wire

A run's live events - its text, reasoning and tool calls as they come - are never stored, so the wrappers above do not
cover them. When a [`LiveRelay`](streaming#live-events-across-runtimes) sends them to other processes, whoever can read
its channel can read them, and whoever can write to it can send text to your users. `EncryptingLiveRelay` wraps any
relay with the same key source. Give the wrapper to every runtime that shares the relay:

```scala
import org.llm4s.agent.encryption.*
import org.llm4s.agent.graph.*

val relay   = EncryptingLiveRelay(transport, keys) // the store's keys
val runtime = GraphRuntime(EncryptingCheckpointer(store, keys), relay = relay)
```

- **Encrypted**: the whole of each frame - the events, the thread, run and tenant ids, their order and count, and who
  sent them when - under the key of the thread's tenant. A frame that was changed, or moved to another thread, does not
  open.
- **Still plain**: a hash of the thread id, by which frames are routed, so whoever can guess a thread id can confirm it
  and see when that thread runs; the id of the key, so do not name keys after tenants if their names are a secret; and
  each frame's size and time.
- **Any key the source can read with can forge a frame**, a retired or another tenant's too: a frame names its key, and a
  key source does not say whose a key is. Once a key has leaked, give the relay a source without it, even while the store
  still needs it for its rewrap.
- **A recent frame can be sent again** by whoever can read and write the channel. A subscriber that has seen the run
  refuses it. One that has not can be shown the run's own text of the last `RelaySettings.maxAge` (30 seconds).
- **A failure costs live events, never a run.** A frame that does not open is dropped and counted in
  `llm4s.relay.rejected` as `seal`. One that cannot be encrypted, because the key source has no key for its tenant or
  fails, is not sent, and its events are counted in `llm4s.relay.dropped` as `seal_failed`. Each of the two is logged as
  a warning once an hour at most, whatever the cause, so watch the counts. The durable events and the answer still arrive.
- **Rotation**: every process must be able to read the new key before one of them encrypts with it, so first add it with
  `withRetiredKey`, which only means "read, never written with". The relay itself needs the old key for `maxAge` after
  the last process stopped using it. It keeps nothing, so it has nothing to rewrap. The store has, and needs the old key
  until that is done.
- **Your key source is asked for every frame**, and a received frame names whatever key its sender chose. Answer from a
  cache, and refuse an unknown id without a remote call each time.
- **Switching it on while processes run**: one that does not encrypt yet refuses the frames of one that does, so its
  subscribers miss live events until it is updated. The other way round, `EncryptionSettings().withPlaintextReads(true)`
  takes plain frames too. Turn it off when the last process is on: until then anyone who can write to the channel can
  forge a frame.
- An `InMemoryLiveRelay` stays inside one process and needs no encryption.
