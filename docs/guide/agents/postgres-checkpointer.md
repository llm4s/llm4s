---
layout: page
title: PostgreSQL Checkpointer
description: "PostgresCheckpointer keeps LLM4S agent threads in a PostgreSQL schema shared by many machines, with upgrades and a long-term store with semantic search."
search_title: "PostgreSQL checkpointer for Scala LLM agents"
nav_order: 3
parent: Durable Checkpointers
grand_parent: Agents
type: guide
module: llm4s-agent-checkpoint-postgres
---

# PostgreSQL Checkpointer
{: .no_toc }

A PostgreSQL schema that runtimes on any number of machines share, with a long-term store on the same database.
{: .fs-6 .fw-300 }

{: .note }
> **Experimental at 1.0.** The persistence API on this page (`GraphRuntime`, `withRuntime`, the `Checkpointer` contract and the checkpointer modules) is `@Experimental`: usable, but outside the 1.x compatibility promise, so it can change in a minor release, with a migration note. The stable core of `llm4s-agent` - building an agent, running, continuing and recovering a thread, handoffs and guardrails - is listed in [API Stability](../../reference/api-stability#tiers-in-the-code).

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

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
`DataSource` the application already has, and closes it with the store only if `ownsDataSource`. Set pgjdbc's
`logServerErrorDetail=false` on such a pool, as `open` does on its own, or its log can show the rows of a failed batch
([details](../vector-store-pgvector#sharing-your-applications-connection-pool)).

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

## Upgrades

A release that changes neither the store's schema nor the checkpoint format can replace instances one at a time. A
release that changes either needs every instance stopped before the first new one starts: an old instance that meets
the newer schema refuses to open with `GraphError.UnsupportedStoreSchema`, and writes nothing, and one that was
already running when the new one migrated fails each write with the same error (every write checks the schema's
version as it begins), so it stops writing, though it keeps running until it is stopped. A migration may take up to
`migrationTimeout`.
[Running agents on several machines](multiple-machines#upgrades) covers the rest of a rolling upgrade: draining,
and runs in flight at an older graph version.

## Long-term memory on the same database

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
  [`EncryptingLongTermStore`](checkpoint-encryption#encrypting-the-long-term-store).

Opening a build with this store moves the schema to version 6 (three tables added, none changed); an older build
then refuses the schema, so upgrade every process sharing the database together. To write a store of your own, mix
`LongTermStoreContract` into a spec and implement `newStore` and `appliedKeys`.

## Semantic search over the long-term store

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
