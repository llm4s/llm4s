package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.GraphError
import org.llm4s.error.{ LLMError, ProcessingError }

import java.sql.Connection
import scala.util.Using

/**
 * The tables a [[PostgresCheckpointer]] keeps in its PostgreSQL schema (`llm4s` by default), and their migrations.
 * Every name is qualified by the schema and prefixed `checkpoint_`, so later tables of other stores (a run queue,
 * a thread registry) can live in the same schema.
 *
 *  - `checkpoint_schema`: one row, the schema version the store's tables are at.
 *  - `checkpoint_fencing_tokens`: the sequence every claim's fencing token comes from, store-wide. A sequence never
 *    goes back, so tokens increase across releases, takeovers, restarts and `deleteThread`. A value is drawn only
 *    while the thread's row is locked, so a thread's tokens increase in the order its claims commit.
 *  - `checkpoint_child_order`: the sequence a child thread's place among its parent's children comes from. A value
 *    is drawn under a transaction-scoped advisory lock on the parent, so a parent's children are placed in the order
 *    their first commits land.
 *  - `checkpoint_threads`: one row per thread that has a checkpoint, a claim, an effect record or an event number
 *    spent: the latest checkpoint as JSON with its id (the thread's version), the next event number, the replay floor
 *    (`earliest_seq`) and the first event number of the thread now under the id (`first_seq`), the claim (holder,
 *    token, expiry by the database's clock, tenant), and the parent the latest checkpoint's origin names with the
 *    thread's place among that parent's children, and from version 2 the thread registry's columns and metadata
 *    ([[addThreadRegistry]]). Every write to a thread locks this row first (`FOR UPDATE`), so the
 *    checks a write makes and the write itself see one state of the thread. `deleteThread` keeps the row of a thread
 *    that numbered any event, emptied, as a tombstone, exactly as the SQLite store does.
 *  - `checkpoint_history`: every checkpoint of every thread's history, latest included, as JSON, keyed by
 *    `(thread, position)` and unique by `(thread, checkpoint id)`, with its status, for retraction, and `committed_at`,
 *    the database's clock when the commit wrote it, for retention (never the producer's `createdAt`: rule 1).
 *  - `checkpoint_pending_writes`: the latest checkpoint's pending writes as JSON, in commit order.
 *  - `checkpoint_events`: the durable event log, one JSON `EventRecord` per `(thread, seq)`, with the checkpoint it
 *    names and `committed_at` beside it, so `prune` decides by the database's clock without decoding the log.
 *  - `checkpoint_effects`: the thread's effect records (design §4.24), one JSON `EffectRecord` per
 *    `(thread, effect key)`, with its task's id and lineage and the token of the commit that wrote it.
 *  - `checkpoint_reclaimed` (version 3): one row, the first event number of a thread whose id has no row - the
 *    reclamation mark a retention sweep raises as it reclaims tombstones ([[addReclamation]]).
 *  - the run queue (version 4, design 4.55, [[addRunQueue]]): `checkpoint_queue_entries` and
 *    `checkpoint_queue_attempts`, with the sequences their ids and lease tokens come from, and `run_id` on every
 *    history row for the run-id lookup.
 *  - the long-term store (version 6, #2453, [[addLongTermStore]]): `checkpoint_store_items`,
 *    `checkpoint_store_applied` and `checkpoint_store_fences`.
 *  - from version 9, each thread's last applied commit on its row (`last_commit_id`, `last_commit_token`,
 *    `last_commit_first_seq`, `last_commit_events`, [[addLastCommit]]), for a commit sent again (#3262).
 *  - from version 10, the request id and named takeover of each thread's claim (`claim_request_id`,
 *    `claim_taken_over_from`, [[addClaimRequests]]), for a claim sent again (#3338).
 *  - from version 11, each queue entry's priority and latest take (`priority`, `taken_token`, [[addTakeOrder]]), which
 *    order a take's heads (#3370).
 *  - from version 12, the long-term store's item vectors (`checkpoint_store_vectors`, [[addStoreVectors]], #2771).
 *  - from version 13, the webhook outbox (#2447, [[addWebhookOutbox]]): a queue entry's `webhook`, and
 *    `checkpoint_webhook_deliveries`, one row per closed entry that named one, with the sequence its ids come from.
 *  - from version 14, the schedules of scheduled runs (#2446, [[addSchedules]]): `checkpoint_schedules`,
 *    `checkpoint_schedule_firings` and `checkpoint_schedule_tombstones`.
 *
 * Opening a store brings the schema to [[Current]] in one transaction under a transaction-scoped advisory lock on the
 * schema's name, so instances that start together migrate it once; it refuses a schema whose version is newer than
 * this build knows with [[org.llm4s.agent.graph.GraphError.UnsupportedStoreSchema GraphError.UnsupportedStoreSchema]],
 * changing nothing. A schema already at [[Current]] is only read, so a role without `CREATE` can open it. Version 0
 * is a schema without these tables.
 */
private[postgres] object PostgresSchema:

  /** The schema version this build writes. */
  val Current: Int = 14

  /** A migration from the version it is keyed by to the next, given the tables' names. */
  type Step = Tables => Vector[String]

  /** The steps, keyed by the version each upgrades from. */
  val steps: Map[Int, Step] =
    Map(
      0  -> createTables,
      1  -> addThreadRegistry,
      2  -> addReclamation,
      3  -> addRunQueue,
      4  -> addStopRequests,
      5  -> addLongTermStore,
      6  -> addRetryAccounting,
      7  -> addStoreTenantIndex,
      8  -> addLastCommit,
      9  -> addClaimRequests,
      10 -> addTakeOrder,
      11 -> addStoreVectors,
      12 -> addWebhookOutbox,
      13 -> addSchedules
    )

  /**
   * Version 12: the long-term store's item vectors (#2771), for `LongTermStore.semanticSearch`.
   * `checkpoint_store_vectors` holds one row per indexed item, keyed as its item is and deleted with it (a foreign key
   * that cascades): the digest of the text it embeds, the model (name and dimensions) that embedded it, and the vector
   * as big-endian 4-byte floats. A row is a cache: one whose digest or model no longer matches is embedded again. Adds
   * a table and changes no row, and needs no extension: a namespace is ranked in the JVM.
   */
  private def addStoreVectors(t: Tables): Vector[String] =
    Vector(
      s"""CREATE TABLE ${t.storeVectors} (
         |  namespace_id text COLLATE "C" NOT NULL,
         |  item_key     text COLLATE "C" NOT NULL,
         |  text_digest  text NOT NULL,
         |  model        text NOT NULL,
         |  vector       bytea NOT NULL,
         |  PRIMARY KEY (namespace_id, item_key),
         |  FOREIGN KEY (namespace_id, item_key) REFERENCES ${t.storeItems} (namespace_id, item_key) ON DELETE CASCADE
         |)""".stripMargin
    )

  /**
   * Version 13: the webhook outbox (#2447, run-completion webhooks design, Decision 7). Each queue entry gains the
   * `webhook` its submission named (`NULL` for none, as every entry of a version-12 schema has), and
   * `checkpoint_webhook_deliveries` holds one delivery per closed entry that named one, written in the transaction that
   * closes it: self-contained (ids, the payload built at the close, the trace context, the close time), so it outlives
   * the entry. Unique by `entry_id`, so a second delivery of one entry fails its close; indexed by
   * `(next_attempt_at, delivery_id)` over pending rows, which a take reads skip-locked from the front of, and by
   * `(settled_at, delivery_id)` over settled ones, which reclamation does. Ids come from
   * `checkpoint_webhook_delivery_ids`, lease tokens from the queue's lease-token sequence. Text compared for equality
   * (`webhook`, the ids and the tenant) is compared byte by byte (`COLLATE "C"`), whatever the database's collation.
   */
  private def addWebhookOutbox(t: Tables): Vector[String] =
    Vector(
      s"""ALTER TABLE ${t.queueEntries} ADD COLUMN webhook text COLLATE "C"""",
      s"CREATE SEQUENCE ${t.webhookDeliveryIds} AS bigint MINVALUE 1 NO CYCLE",
      s"""CREATE TABLE ${t.webhookDeliveries} (
         |  delivery_id      bigint PRIMARY KEY,
         |  entry_id         bigint NOT NULL,
         |  thread_id        text COLLATE "C" NOT NULL,
         |  agent_id         text COLLATE "C" NOT NULL,
         |  tenant_id        text COLLATE "C",
         |  webhook          text COLLATE "C" NOT NULL,
         |  payload_json     text NOT NULL,
         |  trace_parent     text,
         |  closed_at        timestamptz NOT NULL,
         |  state            text NOT NULL,
         |  attempt_count    integer NOT NULL,
         |  next_attempt_at  timestamptz,
         |  last_failure     text,
         |  lease_holder     text,
         |  lease_token      bigint,
         |  lease_expires_at timestamptz,
         |  settled_at       timestamptz
         |)""".stripMargin,
      s"CREATE UNIQUE INDEX checkpoint_webhook_deliveries_entry ON ${t.webhookDeliveries} (entry_id)",
      s"""CREATE INDEX checkpoint_webhook_deliveries_due ON ${t.webhookDeliveries} (next_attempt_at, delivery_id)
         |WHERE state = 'pending'""".stripMargin,
      s"""CREATE INDEX checkpoint_webhook_deliveries_settled ON ${t.webhookDeliveries} (settled_at, delivery_id)
         |WHERE state <> 'pending'""".stripMargin
    )

  /**
   * Version 14: the schedules of scheduled runs (#2446, `PostgresCheckpointer.scheduleStore`). It adds tables and
   * changes none, so a version-13 schema's threads, queue, long-term store and webhook outbox are untouched. Ids are
   * compared and ordered byte by byte (`COLLATE "C"`), whatever the database's collation.
   *
   *  - `checkpoint_schedules`: one row per schedule, keyed by `(key_scope, schedule_id)` - `key_scope` the tenant as the
   *    queue's submission keys scope it (`t:` and the tenant, or `-` for none) - with its tenant, agent, cron
   *    expression (its normalised text) and zone id; its target, `thread_id` for a thread-bound schedule (NULL for a
   *    fresh thread each firing) and `keep_for_micros` for a fresh thread's `keepFor` (NULL for none); its input as
   *    ASCII JSON, as a queue entry's; its busy-thread and missed-firing policies (`late_after_micros` for `Skip`);
   *    `webhook`, NULL until the schedule carries one (#2447); whether it is paused; its revision; and its created,
   *    updated and next fire times by the database's clock. Indexed by `next_fire_at` for the schedules not paused,
   *    which `due` reads.
   *  - `checkpoint_schedule_firings`: one row per fire time claimed, keyed by `(key_scope, schedule_id, fire_at)` - so
   *    a fire time is claimed once - with the firing's agent and thread, when it was claimed, how many fire times it
   *    passed over, its outcome as JSON with the entry it submitted (`entry_id`), when it was settled and when its
   *    fresh thread is to be deleted. Indexed by claim time for the unsettled ones (re-drive), by deletion deadline,
   *    and by settle time for the ones `reclaim` may remove.
   *  - `checkpoint_schedule_tombstones`: the last revision of each deleted schedule's key, so a schedule created again
   *    under it starts above it: a key's revisions never repeat. A create removes its key's tombstone; nothing else
   *    does, so the tombstone of an id never created again stays, one small row per such id.
   */
  private def addSchedules(t: Tables): Vector[String] = Vector(
    s"""CREATE TABLE ${t.schedules} (
       |  key_scope         text COLLATE "C" NOT NULL,
       |  schedule_id       text COLLATE "C" NOT NULL,
       |  tenant_id         text,
       |  agent_id          text NOT NULL,
       |  cron              text NOT NULL,
       |  zone              text NOT NULL,
       |  thread_id         text,
       |  keep_for_micros   bigint,
       |  input_json        text NOT NULL,
       |  busy_policy       text NOT NULL,
       |  missed_policy     text NOT NULL,
       |  late_after_micros bigint,
       |  webhook           text,
       |  paused            boolean NOT NULL,
       |  revision          bigint NOT NULL,
       |  created_at        timestamptz NOT NULL,
       |  updated_at        timestamptz NOT NULL,
       |  next_fire_at      timestamptz NOT NULL,
       |  PRIMARY KEY (key_scope, schedule_id)
       |)""".stripMargin,
    s"CREATE INDEX checkpoint_schedules_due ON ${t.schedules} (next_fire_at) WHERE NOT paused",
    s"""CREATE TABLE ${t.scheduleFirings} (
       |  key_scope        text COLLATE "C" NOT NULL,
       |  schedule_id      text COLLATE "C" NOT NULL,
       |  fire_at          timestamptz NOT NULL,
       |  agent_id         text NOT NULL,
       |  thread_id        text NOT NULL,
       |  claimed_at       timestamptz NOT NULL,
       |  missed           integer NOT NULL,
       |  outcome_json     text,
       |  entry_id         bigint,
       |  settled_at       timestamptz,
       |  delete_thread_at timestamptz,
       |  PRIMARY KEY (key_scope, schedule_id, fire_at)
       |)""".stripMargin,
    s"""CREATE INDEX checkpoint_schedule_firings_unsettled
       |ON ${t.scheduleFirings} (claimed_at) WHERE outcome_json IS NULL""".stripMargin,
    s"""CREATE INDEX checkpoint_schedule_firings_delete
       |ON ${t.scheduleFirings} (delete_thread_at) WHERE delete_thread_at IS NOT NULL""".stripMargin,
    s"""CREATE INDEX checkpoint_schedule_firings_settled
       |ON ${t.scheduleFirings} (settled_at) WHERE outcome_json IS NOT NULL AND delete_thread_at IS NULL""".stripMargin,
    s"""CREATE TABLE ${t.scheduleTombstones} (
       |  key_scope   text COLLATE "C" NOT NULL,
       |  schedule_id text COLLATE "C" NOT NULL,
       |  revision    bigint NOT NULL,
       |  PRIMARY KEY (key_scope, schedule_id)
       |)""".stripMargin
  )

  /**
   * Version 11: the take order (#3370). Each queue entry gains its submission's `priority` (`0` for an entry of a
   * version-10 schema, so every such entry keeps its place) and `taken_token`, the lease token of its latest take, kept
   * when the lease ends: the greatest of an agent's and tenant's is when the tenant was last served for the agent,
   * which orders a take's heads between tenants. An entry a version-10 schema holds a lease on counts as taken under
   * it; one it holds none on, as never taken. Indexed by `(agent_id, key_scope, taken_token)`, so a take finds each
   * tenant's last turn by the index.
   */
  private def addTakeOrder(t: Tables): Vector[String] =
    Vector(
      s"""ALTER TABLE ${t.queueEntries}
         |  ADD COLUMN priority integer NOT NULL DEFAULT 0,
         |  ADD COLUMN taken_token bigint""".stripMargin,
      s"UPDATE ${t.queueEntries} SET taken_token = lease_token WHERE lease_token IS NOT NULL",
      s"""CREATE INDEX checkpoint_queue_entries_turn ON ${t.queueEntries} (agent_id, key_scope, taken_token)
         |WHERE taken_token IS NOT NULL""".stripMargin
    )

  /**
   * Version 10: claims sent again (#3338). Each thread's row gains its claim's request id and the holder its grant
   * named as taken over from (`claim_request_id`, `claim_taken_over_from`), so a claim sent again with its request's
   * id - after a write whose outcome was unknown - is renewed and answered with the claim it was granted rather than
   * refused as busy. A claim a version-9 schema holds has neither: a claim sent again after the upgrade is a new one.
   */
  private def addClaimRequests(t: Tables): Vector[String] =
    Vector(
      s"""ALTER TABLE ${t.threads}
         |  ADD COLUMN claim_request_id text,
         |  ADD COLUMN claim_taken_over_from text""".stripMargin
    )

  /**
   * Version 9: commits sent again (#3262). Each thread's row gains the last applied commit's id, token and events
   * (`last_commit_id`, `last_commit_token`, `last_commit_first_seq`, `last_commit_events`), so a commit sent again
   * under the same claim - after a write whose outcome was unknown - is answered with the records it stored rather
   * than applied twice. Every row of a version-8 schema has none: a commit sent again after the upgrade is a new one.
   */
  private def addLastCommit(t: Tables): Vector[String] =
    Vector(
      s"""ALTER TABLE ${t.threads}
         |  ADD COLUMN last_commit_id text,
         |  ADD COLUMN last_commit_token bigint,
         |  ADD COLUMN last_commit_first_seq bigint,
         |  ADD COLUMN last_commit_events bigint""".stripMargin
    )

  /**
   * Version 8: the long-term store's items by tenant (#3269), so a tenant's offboarding (`LongTermStore.deleteTenant`)
   * deletes by an index rather than scanning every item. Adds an index and changes no row.
   */
  private def addStoreTenantIndex(t: Tables): Vector[String] =
    Vector(s"CREATE INDEX checkpoint_store_items_tenant ON ${t.storeItems} (tenant_key)")

  /**
   * Version 7: retry and crash accounting (#3257, #3287). Each queue entry gains `not_before`, the time by the
   * database's clock before which no take hands it out - set when a failed attempt is given back for a retry, cleared
   * by the take that hands it out; `NULL` for none - and `crashes`, how many of its attempts ended with their lease
   * lapsing, with `attempt_open`, whether the current lease recorded an attempt it has not given back. Every entry of a
   * version-6 schema may be taken as before, has no crash counted and no attempt open.
   */
  private def addRetryAccounting(t: Tables): Vector[String] =
    Vector(
      s"ALTER TABLE ${t.queueEntries} ADD COLUMN not_before timestamptz",
      s"ALTER TABLE ${t.queueEntries} ADD COLUMN crashes integer NOT NULL DEFAULT 0",
      s"ALTER TABLE ${t.queueEntries} ADD COLUMN attempt_open boolean NOT NULL DEFAULT false"
    )

  /**
   * Version 6: the long-term store (#2453, `PostgresCheckpointer.longTermStore`). It adds tables and changes none, so
   * a version-5 schema's threads and queue are untouched.
   *
   *  - `checkpoint_store_items`: one row per item, keyed by `(namespace_id, item_key)`. `namespace_id` is a digest of
   *    the namespace, tenant included, because a namespace may be longer than an index row holds; `namespace` is the
   *    namespace itself as a JSON array, tenant (or `null`) first, and `tenant_key` its tenant as
   *    `checkpoint_threads.tenant_key` writes one (`=` and the tenant, or empty for none), both for whoever reads the
   *    table. `value_json` is the value as ASCII JSON, `item_bytes` the item's size as `StoreLimits` counts it (its
   *    key's and its compact value's UTF-8 bytes), and `updated_at` the database's clock at the write. Keys are
   *    compared byte by byte (`COLLATE "C"`), whatever the database's collation.
   *  - `checkpoint_store_applied`: the applied keys (design 4.24): an effect's key, its scope and its outcome as
   *    JSON, written in the transaction of the effect's write and removed when the replay guard forgets it.
   *  - `checkpoint_store_fences`: the newest fencing token any call carried for a scope (one per thread).
   */
  private def addLongTermStore(t: Tables): Vector[String] = Vector(
    s"""CREATE TABLE ${t.storeItems} (
       |  namespace_id text COLLATE "C" NOT NULL,
       |  item_key     text COLLATE "C" NOT NULL,
       |  tenant_key   text NOT NULL,
       |  namespace    text NOT NULL,
       |  value_json   text NOT NULL,
       |  item_bytes   bigint NOT NULL,
       |  updated_at   timestamptz NOT NULL,
       |  PRIMARY KEY (namespace_id, item_key)
       |)""".stripMargin,
    s"""CREATE TABLE ${t.storeApplied} (
       |  effect_key   text COLLATE "C" PRIMARY KEY,
       |  scope        text COLLATE "C" NOT NULL,
       |  outcome_json text NOT NULL
       |)""".stripMargin,
    s"CREATE INDEX checkpoint_store_applied_scope ON ${t.storeApplied} (scope)",
    s"""CREATE TABLE ${t.storeFences} (
       |  scope text COLLATE "C" PRIMARY KEY,
       |  token bigint NOT NULL
       |)""".stripMargin
  )

  /**
   * Version 3: tombstone reclamation (Stage 5 slice S4, design 4.53). Each thread's row gains `deleted_at`, when the
   * store last deleted a thread of the id by the database's clock, which a sweep judges a tombstone's age by and which
   * keeps a tombstone from being dropped as an empty row; `checkpoint_reclaimed` holds one row, `first_seq`, the first
   * event number of a thread whose id has no row - `1` until a sweep reclaims a tombstone, then the highest first
   * number of every tombstone reclaimed.
   *
   * A version-2 schema's rows whose `first_seq` is past 1 are its tombstones and the threads created again over one:
   * they are stamped with the migration's time by the database's clock, so a tombstone's age counts from the upgrade.
   */
  private def addReclamation(t: Tables): Vector[String] = Vector(
    s"ALTER TABLE ${t.threads} ADD COLUMN deleted_at timestamptz",
    s"UPDATE ${t.threads} SET deleted_at = clock_timestamp() WHERE first_seq > 1",
    s"CREATE TABLE ${t.reclaimed} (first_seq bigint NOT NULL)",
    s"INSERT INTO ${t.reclaimed} (first_seq) VALUES (1)"
  )

  /**
   * Version 2: the thread registry (Stage 5 slice S3, design 4.52). Each thread's row gains what `threads` and
   * `incompleteThreads` filter and order by: its latest checkpoint's tenant (`tenant_id`), graph (`graph_id`) and
   * status (`thread_status`, `Deleted` while a cascade delete is under way), when the store last committed a
   * checkpoint or metadata to it (`updated_at`, by the database's clock), and its metadata (`metadata`, a JSON object,
   * NULL for none). Partial indexes on root threads serve each filter newest first and oldest first - thread ids
   * compared byte by byte (`COLLATE "C"`), whatever the database's collation - and a GIN index metadata containment.
   * The indexes lead with `tenant_key`, which the database generates from `tenant_id` (`=` and the tenant, or empty
   * for none), because an index scan is in the order of the columns after one compared by equality, not by `IS NULL`.
   *
   * A version-1 schema's threads are backfilled from their latest checkpoint's JSON (written by this build line,
   * format 8: `tenantId` absent or a string, `deleting` absent or a boolean), `updated_at` from its commit time. They
   * have no metadata.
   */
  private def addThreadRegistry(t: Tables): Vector[String] =
    val registered = "WHERE parent_thread_id IS NULL AND thread_status IS NOT NULL"
    Vector(
      s"""ALTER TABLE ${t.threads}
         |  ADD COLUMN tenant_id     text,
         |  ADD COLUMN graph_id      text,
         |  ADD COLUMN thread_status text,
         |  ADD COLUMN updated_at    timestamptz,
         |  ADD COLUMN metadata      jsonb,
         |  ADD COLUMN tenant_key    text GENERATED ALWAYS AS (COALESCE('=' || tenant_id, '')) STORED""".stripMargin,
      s"""UPDATE ${t.threads} th
         |SET tenant_id = src.j ->> 'tenantId',
         |    graph_id = src.j -> 'snapshot' ->> 'graphId',
         |    thread_status = CASE WHEN COALESCE((src.j ->> 'deleting')::boolean, false) THEN 'Deleted'
         |                         ELSE src.j ->> 'status' END,
         |    updated_at = COALESCE(
         |      (SELECT h.committed_at FROM ${t.history} h
         |       WHERE h.thread_id = th.thread_id AND h.checkpoint_id = th.checkpoint_id),
         |      (src.j ->> 'createdAt')::timestamptz)
         |FROM (SELECT thread_id, checkpoint_json::jsonb AS j FROM ${t.threads} WHERE checkpoint_json IS NOT NULL) src
         |WHERE src.thread_id = th.thread_id""".stripMargin,
      s"""CREATE INDEX checkpoint_threads_registry
         |ON ${t.threads} (tenant_key, updated_at, thread_id COLLATE "C") $registered""".stripMargin,
      s"""CREATE INDEX checkpoint_threads_registry_status
         |ON ${t.threads} (tenant_key, thread_status, updated_at, thread_id COLLATE "C") $registered""".stripMargin,
      s"""CREATE INDEX checkpoint_threads_registry_agent
         |ON ${t.threads} (tenant_key, graph_id, updated_at, thread_id COLLATE "C") $registered""".stripMargin,
      s"""CREATE INDEX checkpoint_threads_registry_claimed
         |ON ${t.threads} (tenant_key, updated_at, thread_id COLLATE "C")
         |$registered AND claim_expires_at IS NOT NULL""".stripMargin,
      s"""CREATE INDEX checkpoint_threads_registry_metadata
         |ON ${t.threads} USING gin (metadata jsonb_path_ops) $registered""".stripMargin
    )

  /**
   * Version 4: the run queue (Stage 5 slice W1, design 4.55). Every history row gets the run that committed it
   * (`run_id`), backfilled from its JSON (NULL for a row whose JSON cannot be read), indexed by `(thread_id, run_id, position)` for the run-id lookup.
   *
   * `checkpoint_queue_entries` holds one row per entry: its id (from `checkpoint_queue_entry_ids`, so ids follow
   * submission order and are never reused, and the sequence's last value tells a reclaimed id from one never issued),
   * thread, agent, tenant, input and policy, its submission key under `key_scope` (the tenant, or `-` for none) - unique
   * while held - its `max_attempts` and `attempt_count`, whether `deleteThread` deleted its thread while it was open
   * (`thread_deleted`, set in the delete's own transaction), whether one of its attempts' runs has committed a
   * checkpoint (`admitted`, set in that commit's transaction), whether it is an `Interrupt` entry, its lease (holder, token from
   * `checkpoint_queue_lease_tokens`, expiry by the database's clock), its state (`open` or the outcome's), outcome JSON,
   * close time (the database's clock), the thread's last event number at the close (`closed_seq`) and the trace context it carries (`trace_parent`). Partial indexes serve the run
   * order (by thread), `take` (by agent) and `reclaim` (by close time). `checkpoint_queue_attempts` holds
   * `(entry_id, attempt)` with the attempt's thread, run id, start time and holder, indexed by `(thread_id, run_id)`
   * for `prune`'s evidence.
   */
  /**
   * Version 5: stop requests (Stage 5 slice W3, design 4.57). Each queue entry gains `stop_json`, the cancel or
   * interrupt asked of its running attempt, as `StopRequest.toJson` writes it; `NULL` for none, so every entry of a
   * version-4 schema has none.
   */
  private def addStopRequests(t: Tables): Vector[String] =
    Vector(s"ALTER TABLE ${t.queueEntries} ADD COLUMN stop_json text")

  private def addRunQueue(t: Tables): Vector[String] = Vector(
    s"ALTER TABLE ${t.history} ADD COLUMN run_id text",
    // a row whose JSON cannot be read keeps no run id: its reads already fail as undecodable, and the schema still opens
    """CREATE FUNCTION pg_temp.llm4s_run_id(checkpoint text) RETURNS text LANGUAGE plpgsql AS $$
      |BEGIN
      |  RETURN CASE WHEN jsonb_typeof(checkpoint::jsonb -> 'runId') = 'string' THEN checkpoint::jsonb ->> 'runId' END;
      |EXCEPTION WHEN others THEN
      |  RETURN NULL;
      |END $$""".stripMargin,
    s"UPDATE ${t.history} SET run_id = pg_temp.llm4s_run_id(checkpoint_json)",
    "DROP FUNCTION pg_temp.llm4s_run_id(text)",
    s"CREATE INDEX checkpoint_history_run ON ${t.history} (thread_id, run_id, position)",
    s"CREATE SEQUENCE ${t.queueEntryIds} AS bigint MINVALUE 1 NO CYCLE",
    s"CREATE SEQUENCE ${t.queueLeaseTokens} AS bigint MINVALUE 1 NO CYCLE",
    s"""CREATE TABLE ${t.queueEntries} (
       |  entry_id          bigint PRIMARY KEY,
       |  thread_id         text NOT NULL,
       |  agent_id          text NOT NULL,
       |  tenant_id         text,
       |  input_json        text NOT NULL,
       |  policy            text NOT NULL,
       |  is_interrupt      boolean NOT NULL,
       |  key_scope         text NOT NULL,
       |  submission_key    text,
       |  max_attempts      integer NOT NULL,
       |  attempt_count     integer NOT NULL,
       |  submitted_at      timestamptz NOT NULL,
       |  thread_deleted    boolean NOT NULL,
       |  admitted          boolean NOT NULL DEFAULT false,
       |  trace_parent      text,
       |  lease_holder      text,
       |  lease_token       bigint,
       |  lease_expires_at  timestamptz,
       |  state             text NOT NULL,
       |  outcome_json      text,
       |  closed_at         timestamptz,
       |  closed_seq        bigint
       |)""".stripMargin,
    s"""CREATE UNIQUE INDEX checkpoint_queue_entries_key
       |ON ${t.queueEntries} (key_scope, submission_key) WHERE submission_key IS NOT NULL""".stripMargin,
    s"CREATE INDEX checkpoint_queue_entries_thread ON ${t.queueEntries} (thread_id, entry_id) WHERE state = 'open'",
    s"CREATE INDEX checkpoint_queue_entries_agent ON ${t.queueEntries} (agent_id, entry_id) WHERE state = 'open'",
    s"CREATE INDEX checkpoint_queue_entries_closed ON ${t.queueEntries} (closed_at, entry_id) WHERE state <> 'open'",
    s"""CREATE TABLE ${t.queueAttempts} (
       |  entry_id    bigint NOT NULL,
       |  attempt     integer NOT NULL,
       |  thread_id   text NOT NULL,
       |  run_id      text NOT NULL,
       |  started_at  timestamptz NOT NULL,
       |  holder      text NOT NULL,
       |  PRIMARY KEY (entry_id, attempt)
       |)""".stripMargin,
    s"CREATE INDEX checkpoint_queue_attempts_run ON ${t.queueAttempts} (thread_id, run_id, entry_id)"
  )

  /** The qualified name of each table and sequence in `schema`. */
  final case class Tables(schema: String):
    private def q(name: String): String = s""""$schema".$name"""
    val quotedSchema: String            = s""""$schema""""
    val version: String                 = q("checkpoint_schema")
    val tokens: String                  = q("checkpoint_fencing_tokens")
    val childOrder: String              = q("checkpoint_child_order")
    val threads: String                 = q("checkpoint_threads")
    val history: String                 = q("checkpoint_history")
    val pendingWrites: String           = q("checkpoint_pending_writes")
    val events: String                  = q("checkpoint_events")
    val effects: String                 = q("checkpoint_effects")
    val queueEntryIds: String           = q("checkpoint_queue_entry_ids")
    val queueLeaseTokens: String        = q("checkpoint_queue_lease_tokens")
    val queueEntries: String            = q("checkpoint_queue_entries")
    val queueAttempts: String           = q("checkpoint_queue_attempts")
    val webhookDeliveryIds: String      = q("checkpoint_webhook_delivery_ids")
    val webhookDeliveries: String       = q("checkpoint_webhook_deliveries")
    val reclaimed: String               = q("checkpoint_reclaimed")
    val storeItems: String              = q("checkpoint_store_items")
    val storeApplied: String            = q("checkpoint_store_applied")
    val storeFences: String             = q("checkpoint_store_fences")
    val storeVectors: String            = q("checkpoint_store_vectors")
    val schedules: String               = q("checkpoint_schedules")
    val scheduleFirings: String         = q("checkpoint_schedule_firings")
    val scheduleTombstones: String      = q("checkpoint_schedule_tombstones")

  /** Version 1: every table, as the store's Scaladoc describes them. */
  private def createTables(t: Tables): Vector[String] = Vector(
    s"CREATE SEQUENCE ${t.tokens} AS bigint MINVALUE 1 NO CYCLE",
    s"CREATE SEQUENCE ${t.childOrder} AS bigint MINVALUE 1 NO CYCLE",
    s"""CREATE TABLE ${t.threads} (
       |  thread_id         text PRIMARY KEY,
       |  checkpoint_id     text,
       |  checkpoint_json   text,
       |  next_seq          bigint NOT NULL,
       |  earliest_seq      bigint NOT NULL,
       |  first_seq         bigint NOT NULL,
       |  claim_holder      text,
       |  claim_token       bigint,
       |  claim_expires_at  timestamptz,
       |  claim_tenant      text,
       |  parent_thread_id  text,
       |  child_order       bigint
       |)""".stripMargin,
    s"CREATE INDEX checkpoint_threads_parent ON ${t.threads} (parent_thread_id, child_order)",
    s"""CREATE TABLE ${t.history} (
       |  thread_id        text NOT NULL,
       |  position         bigint NOT NULL,
       |  checkpoint_id    text NOT NULL,
       |  status           text NOT NULL,
       |  committed_at     timestamptz NOT NULL,
       |  checkpoint_json  text NOT NULL,
       |  PRIMARY KEY (thread_id, position),
       |  UNIQUE (thread_id, checkpoint_id)
       |)""".stripMargin,
    s"""CREATE TABLE ${t.pendingWrites} (
       |  thread_id      text NOT NULL,
       |  position       bigint NOT NULL,
       |  checkpoint_id  text NOT NULL,
       |  write_json     text NOT NULL,
       |  PRIMARY KEY (thread_id, position)
       |)""".stripMargin,
    s"""CREATE TABLE ${t.events} (
       |  thread_id      text NOT NULL,
       |  seq            bigint NOT NULL,
       |  checkpoint_id  text,
       |  committed_at   timestamptz NOT NULL,
       |  record_json    text NOT NULL,
       |  PRIMARY KEY (thread_id, seq)
       |)""".stripMargin,
    s"""CREATE TABLE ${t.effects} (
       |  thread_id     text NOT NULL,
       |  effect_key    text NOT NULL,
       |  task_id       text NOT NULL,
       |  task_lineage  text NOT NULL,
       |  writer_token  bigint NOT NULL,
       |  record_json   text NOT NULL,
       |  PRIMARY KEY (thread_id, effect_key)
       |)""".stripMargin
  )

  /**
   * The versions to apply, in order, to bring a schema at `found` to `target`: empty when it is there already, and
   * `Left` - refusing it, with nothing to apply - when it is newer than `target` or a step is missing.
   */
  def plan(schema: String, found: Int, target: Int, steps: Map[Int, Step]): Either[LLMError, Vector[Int]] =
    if found > target then Left(GraphError.UnsupportedStoreSchema(description(schema), found, target))
    else
      (found until target).find(v => !steps.contains(v)) match
        case Some(missing) =>
          Left(
            ProcessingError(
              "postgres-checkpointer.open",
              s"this build has no migration of ${description(schema)} from checkpoint schema version $missing to ${missing + 1}"
            )
          )
        case None => Right((found until target).toVector)

  /** How an error names the store's storage. */
  def description(schema: String): String = s"""PostgreSQL schema "$schema""""

  /**
   * The key of the transaction-scoped advisory lock openers of `schema` take before they read or migrate it: one
   * per schema, so stores in two schemas of one database never wait for each other.
   */
  def lockName(schema: String): String = s"llm4s.agent.checkpoint:$schema"

  /**
   * Brings `schema` to `target` inside the caller's transaction, under the schema's advisory lock, and returns the
   * version it was at; `Left` with nothing changed if it is newer than `target` or a step is missing. A schema
   * already at `target` is read, never written: no DDL runs.
   */
  def migrate(
    connection: Connection,
    schema: String,
    target: Int = Current,
    steps: Map[Int, Step] = steps
  ): Either[LLMError, Int] =
    val tables = Tables(schema)
    Using.resource(connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) { lock =>
      lock.setString(1, lockName(schema))
      Using.resource(lock.executeQuery())(_.next()): Unit
    }
    val found = version(connection, schema)
    plan(schema, found, target, steps).map { versions =>
      if versions.nonEmpty then
        if !exists(connection, "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = ?)", schema) then
          execute(connection, s"CREATE SCHEMA ${tables.quotedSchema}")
        execute(connection, s"CREATE TABLE IF NOT EXISTS ${tables.version} (version integer NOT NULL)")
        versions.foreach(v => steps(v)(tables).foreach(execute(connection, _)))
        execute(connection, s"DELETE FROM ${tables.version}")
        Using.resource(connection.prepareStatement(s"INSERT INTO ${tables.version} (version) VALUES (?)")) { insert =>
          insert.setInt(1, target)
          insert.executeUpdate(): Unit
        }
      found
    }

  /** The version `schema` is at; 0 for one without the version table (or no schema at all). */
  def version(connection: Connection, schema: String): Int =
    val table = Tables(schema).version
    if !exists(connection, "SELECT to_regclass(?) IS NOT NULL", table) then 0
    else
      Using.resource(connection.createStatement()) { statement =>
        Using.resource(statement.executeQuery(s"SELECT COALESCE(MAX(version), 0) FROM $table")) { rows =>
          if rows.next() then rows.getInt(1) else 0
        }
      }

  private def exists(connection: Connection, sql: String, params: String*): Boolean =
    Using.resource(connection.prepareStatement(sql)) { query =>
      params.zipWithIndex.foreach((p, i) => query.setString(i + 1, p))
      Using.resource(query.executeQuery())(rows => rows.next() && rows.getBoolean(1))
    }

  private def execute(connection: Connection, sql: String): Unit =
    Using.resource(connection.createStatement())(_.execute(sql): Unit)
