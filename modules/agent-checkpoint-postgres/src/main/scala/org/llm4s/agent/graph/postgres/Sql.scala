package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.postgres.PostgresSchema.Tables

/**
 * Every statement a [[PostgresCheckpointer]] runs, built for the schema's tables. Kept apart from the store so the
 * statements can be read, and tested, as text: each names its tables through [[PostgresSchema.Tables]], so none can
 * reach outside the store's schema.
 */
private[postgres] object Sql:

  private val rowColumns =
    "checkpoint_id, next_seq, earliest_seq, first_seq, claim_holder, claim_token, claim_expires_at, claim_tenant, " +
      "parent_thread_id, claim_request_id, claim_taken_over_from"

  /** A thread's row, read without a lock (by a read-only snapshot). */
  def row(t: Tables): String = s"SELECT $rowColumns FROM ${t.threads} WHERE thread_id = ?"

  /** A thread's row, locked for the rest of the transaction. */
  def lockedRow(t: Tables): String = s"${row(t)} FOR UPDATE"

  /**
   * A thread's row, locked for the rest of the transaction - or no row if another transaction holds its lock: a sweep
   * reclaiming tombstones under the exclusive reclamation lock skips a row in use rather than wait for it (design 4.53).
   */
  def lockedRowIfFree(t: Tables): String = s"${row(t)} FOR UPDATE SKIP LOCKED"

  /** A row for a new id, numbering from the reclamation mark (schema 3, design 4.53). */
  def ensureRow(t: Tables): String =
    s"""INSERT INTO ${t.threads} (thread_id, next_seq, earliest_seq, first_seq)
       |SELECT ?, first_seq, first_seq, first_seq FROM ${t.reclaimed}
       |ON CONFLICT (thread_id) DO NOTHING""".stripMargin

  /** The first event number of a thread whose id has no row (schema 3). */
  def reclaimedFirst(t: Tables): String = s"SELECT first_seq FROM ${t.reclaimed}"

  def raiseReclaimed(t: Tables): String = s"UPDATE ${t.reclaimed} SET first_seq = GREATEST(first_seq, ?)"

  /**
   * The transaction-scoped advisory lock, keyed by the name bound, that orders reclaiming tombstones before creating a
   * row: a sweep takes it exclusively while it reclaims, a claim on an id with no row shares it while it creates one,
   * so a row is never created from a reclamation mark a reclamation in flight is about to raise.
   */
  val lockReclamation: String  = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))"
  val shareReclamation: String = "SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 0))"

  /** A page of the store's threads, tombstones included, by primary key: from the start, and after an id. */
  def sweepPage(t: Tables): String = s"SELECT thread_id FROM ${t.threads} ORDER BY thread_id LIMIT ?"
  def sweepPageAfter(t: Tables): String =
    s"SELECT thread_id FROM ${t.threads} WHERE thread_id > ? ORDER BY thread_id LIMIT ?"

  /**
   * Of the threads `?` (an array), those whose row looks like a tombstone deleted before the cutoff bound second, read
   * without a lock (#3261): the candidates a sweep then locks and [[reclaim]]s, which checks every condition again.
   */
  def tombstoneCandidates(t: Tables): String =
    s"""SELECT thread_id FROM ${t.threads}
       |WHERE thread_id = ANY(?) AND checkpoint_id IS NULL AND next_seq = first_seq AND metadata IS NULL
       |  AND deleted_at IS NOT NULL AND deleted_at < ?
       |ORDER BY thread_id""".stripMargin

  /**
   * Removes the thread's row if it is only a tombstone, deleted before the cutoff bound second, with nothing stored
   * under the id since - no checkpoint, event, metadata, effect or pending write, and no claim but one that expired
   * before the cutoff (bound third) - returning its first event number.
   */
  def reclaim(t: Tables): String =
    s"""DELETE FROM ${t.threads} th
       |WHERE th.thread_id = ? AND th.checkpoint_id IS NULL AND th.next_seq = th.first_seq AND th.metadata IS NULL
       |  AND th.deleted_at IS NOT NULL AND th.deleted_at < ?
       |  AND (th.claim_token IS NULL OR th.claim_expires_at < ?)
       |  AND NOT EXISTS (SELECT 1 FROM ${t.effects} e WHERE e.thread_id = th.thread_id)
       |  AND NOT EXISTS (SELECT 1 FROM ${t.pendingWrites} w WHERE w.thread_id = th.thread_id)
       |RETURNING th.first_seq""".stripMargin

  def setClaim(t: Tables): String =
    s"""UPDATE ${t.threads}
       |SET claim_holder = ?, claim_token = ?, claim_expires_at = ?, claim_tenant = ?, claim_request_id = ?,
       |    claim_taken_over_from = ?
       |WHERE thread_id = ?""".stripMargin

  def nextToken(t: Tables): String = s"SELECT nextval('${t.tokens}')"

  def dropIfEmpty(t: Tables): String =
    s"""DELETE FROM ${t.threads} th
       |WHERE th.thread_id = ? AND th.checkpoint_id IS NULL AND th.claim_token IS NULL AND th.next_seq = th.first_seq
       |  AND th.deleted_at IS NULL AND th.metadata IS NULL
       |  AND NOT EXISTS (SELECT 1 FROM ${t.effects} e WHERE e.thread_id = th.thread_id)""".stripMargin

  /**
   * Empties the row of a deleted thread into its tombstone. Every SET expression reads the row as it was: the next
   * thread starts one past the deleted one's next number, which is never used (`Checkpointer.deleted`); a thread that
   * numbered no event leaves nothing, and a tombstone that numbered no event since its delete keeps its numbering.
   * The child place stays, so a page boundary survives. A tombstone records when it was deleted (bound first, schema
   * 3); a row that numbered no event and was never deleted records nothing, so it can go.
   */
  def tombstone(t: Tables): String =
    val moved = "CASE WHEN next_seq <> first_seq THEN next_seq + 1 ELSE next_seq END"
    s"""UPDATE ${t.threads}
       |SET checkpoint_id = NULL, checkpoint_json = NULL,
       |    next_seq = $moved, first_seq = $moved, earliest_seq = $moved,
       |    deleted_at = CASE WHEN next_seq <> first_seq OR deleted_at IS NOT NULL THEN ? ELSE NULL END,
       |    claim_holder = NULL, claim_token = NULL, claim_expires_at = NULL, claim_tenant = NULL,
       |    claim_request_id = NULL, claim_taken_over_from = NULL,
       |    tenant_id = NULL, graph_id = NULL, thread_status = NULL, updated_at = NULL, metadata = NULL
       |WHERE thread_id = ?""".stripMargin

  // ---- checkpoints ----

  def latest(t: Tables): String =
    s"SELECT checkpoint_json FROM ${t.threads} WHERE thread_id = ? AND checkpoint_json IS NOT NULL"

  /** Whose the thread is (#2642): the registry's columns that follow the latest checkpoint, without its JSON. */
  def owner(t: Tables): String =
    s"""SELECT thread_status IS NOT NULL, tenant_id, parent_thread_id FROM ${t.threads}
       |WHERE thread_id = ? AND checkpoint_json IS NOT NULL""".stripMargin

  /** The latest checkpoint, and the registry's columns that follow it (schema 2). */
  def setLatest(t: Tables): String =
    s"""UPDATE ${t.threads}
       |SET checkpoint_id = ?, checkpoint_json = ?, tenant_id = ?, graph_id = ?, thread_status = ?, updated_at = ?
       |WHERE thread_id = ?""".stripMargin

  // ---- the thread registry (schema 2) ----

  /** The thread's metadata as a JSON object, NULL for none, and when the store committed it. */
  def setMetadata(t: Tables): String =
    s"UPDATE ${t.threads} SET metadata = CAST(? AS jsonb), updated_at = ? WHERE thread_id = ?"

  /** The predicate every registry index shares: root threads with a registered latest checkpoint. */
  val Registered: String = "parent_thread_id IS NULL AND thread_status IS NOT NULL"

  /** Whether a live claim holds the thread at the time bound: its expiry after it (NULL, so false, for none). */
  val LiveClaim: String = "claim_expires_at > ?"

  /**
   * A page of the registry, and one row more to tell whether another follows, given its `WHERE` clause: newest first
   * by commit time, then thread id - compared byte by byte (`COLLATE "C"`), as the indexes are - or oldest first. The
   * last column is whether a live claim holds the thread, at the time bound first.
   */
  def registryPage(t: Tables, where: String, newestFirst: Boolean): String =
    val order = if newestFirst then "DESC" else "ASC"
    s"""SELECT thread_id, tenant_id, graph_id, thread_status, checkpoint_id, metadata::text, updated_at,
       |  COALESCE($LiveClaim, false)
       |FROM ${t.threads} WHERE $where
       |ORDER BY updated_at $order, thread_id COLLATE "C" $order LIMIT ?""".stripMargin

  def nextPosition(t: Tables): String =
    s"SELECT COALESCE(MAX(position) + 1, 0) FROM ${t.history} WHERE thread_id = ?"

  def insertHistory(t: Tables): String =
    s"""INSERT INTO ${t.history} (thread_id, position, checkpoint_id, status, committed_at, checkpoint_json, run_id)
       |VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin

  /** A blocked turn retracted back to the newest settled checkpoint (statuses bound as the 3rd and 4th parameters). */
  def retract(t: Tables): String =
    s"""DELETE FROM ${t.history} WHERE thread_id = ? AND position > COALESCE(
       |  (SELECT MAX(position) FROM ${t.history} WHERE thread_id = ? AND status IN (?, ?)), -1)""".stripMargin

  /** A page of the history, newest first: a backwards range of the `(thread, position)` primary key. */
  def historyPage(t: Tables): String =
    s"""SELECT checkpoint_json FROM ${t.history}
       |WHERE thread_id = ? AND position < ? ORDER BY position DESC LIMIT ?""".stripMargin

  def checkpointById(t: Tables): String =
    s"SELECT checkpoint_json FROM ${t.history} WHERE thread_id = ? AND checkpoint_id = ?"

  def positionById(t: Tables): String = s"SELECT position FROM ${t.history} WHERE thread_id = ? AND checkpoint_id = ?"

  /**
   * The history oldest first, with each checkpoint's commit time and the run that committed it (`run_id`, NULL for a
   * row whose JSON could not be read when it was backfilled): what `prune` and a sweep decide on.
   */
  def historyAges(t: Tables): String =
    s"SELECT position, checkpoint_id, committed_at, run_id FROM ${t.history} WHERE thread_id = ? ORDER BY position"

  /**
   * The run-id lookup (design 4.55): the newest checkpoint any of the runs bound first (a `text[]`) committed on the
   * thread bound second - one backwards probe of the `(thread_id, run_id, position)` index per run.
   */
  def latestOfRuns(t: Tables): String =
    s"""SELECT h.checkpoint_json FROM unnest(?::text[]) AS r(run_id)
       |CROSS JOIN LATERAL (
       |  SELECT position, checkpoint_json FROM ${t.history}
       |  WHERE thread_id = ? AND run_id = r.run_id ORDER BY position DESC LIMIT 1) h
       |ORDER BY h.position DESC LIMIT 1""".stripMargin

  /** Marks the thread's open queue entries as having outlived their thread: `deleteThread`, in its transaction. */
  def queueThreadDeleted(t: Tables): String =
    s"UPDATE ${t.queueEntries} SET thread_deleted = true WHERE thread_id = ? AND state = 'open'"

  /**
   * A queue entry's attempt, as run `?` on thread `?`, recorded before a delete of the thread marked the entry: fenced
   * until the entry is reclaimed, open or closed, since its worker may still hold a claim taken before the close.
   */
  def orphanedAttempt(t: Tables): String =
    s"""SELECT 1 FROM ${t.queueAttempts} a JOIN ${t.queueEntries} e ON e.entry_id = a.entry_id
       |WHERE a.thread_id = ? AND a.run_id = ? AND e.thread_deleted LIMIT 1""".stripMargin

  /** Marks every open entry that recorded run `?` (bound second) on thread `?` as admitted: in a commit's transaction. */
  def admitAttempt(t: Tables): String =
    s"""UPDATE ${t.queueEntries} SET admitted = true
       |WHERE state = 'open' AND NOT admitted AND entry_id IN (
       |  SELECT entry_id FROM ${t.queueAttempts} WHERE thread_id = ? AND run_id = ?)""".stripMargin

  /** Whether a run id already names a checkpoint or a queue attempt on the thread (bound twice). */
  def runIdUsed(t: Tables): String =
    s"""SELECT EXISTS (SELECT 1 FROM ${t.queueAttempts} WHERE thread_id = ? AND run_id = ?)
       |    OR EXISTS (SELECT 1 FROM ${t.history} WHERE thread_id = ? AND run_id = ?)""".stripMargin

  /** The positions `prune` keeps for open queue entries: the newest checkpoint of each run they recorded on the thread. */
  def queueEvidence(t: Tables): String =
    s"""SELECT MAX(h.position) FROM ${t.history} h
       |JOIN ${t.queueAttempts} a ON a.thread_id = h.thread_id AND a.run_id = h.run_id
       |JOIN ${t.queueEntries} e ON e.entry_id = a.entry_id AND e.state = 'open'
       |WHERE h.thread_id = ? GROUP BY h.run_id""".stripMargin

  /** The thread's checkpoints at any of the positions bound second (a `bigint[]`). */
  def deleteHistoryAtAny(t: Tables): String =
    s"DELETE FROM ${t.history} WHERE thread_id = ? AND position = ANY (?)"

  // ---- pending writes ----

  def pendingWrites(t: Tables): String =
    s"SELECT write_json FROM ${t.pendingWrites} WHERE thread_id = ? ORDER BY position"

  def deletePendingWrites(t: Tables): String = s"DELETE FROM ${t.pendingWrites} WHERE thread_id = ?"

  def nextWritePosition(t: Tables): String =
    s"SELECT COALESCE(MAX(position) + 1, 0) FROM ${t.pendingWrites} WHERE thread_id = ?"

  def insertWrite(t: Tables): String =
    s"INSERT INTO ${t.pendingWrites} (thread_id, position, checkpoint_id, write_json) VALUES (?, ?, ?, ?)"

  // ---- events ----

  def insertEvent(t: Tables): String =
    s"INSERT INTO ${t.events} (thread_id, seq, checkpoint_id, committed_at, record_json) VALUES (?, ?, ?, ?, ?)"

  def setNextSeq(t: Tables): String = s"UPDATE ${t.threads} SET next_seq = ? WHERE thread_id = ?"

  /** The thread's last applied commit (schema 9, #3262): its id, token, first event number and event count. */
  def setLastCommit(t: Tables): String =
    s"""UPDATE ${t.threads}
       |SET last_commit_id = ?, last_commit_token = ?, last_commit_first_seq = ?, last_commit_events = ?
       |WHERE thread_id = ?""".stripMargin

  /** The first event number and event count of the thread's last applied commit, if it had the id and token bound. */
  def lastCommit(t: Tables): String =
    s"""SELECT last_commit_first_seq, last_commit_events FROM ${t.threads}
       |WHERE thread_id = ? AND last_commit_id = ? AND last_commit_token = ?""".stripMargin

  /** The events numbered from the second bound up to the third, exclusive, ascending. */
  def eventsBetween(t: Tables): String =
    s"SELECT record_json FROM ${t.events} WHERE thread_id = ? AND seq >= ? AND seq < ? ORDER BY seq"

  def eventsAfter(t: Tables): String =
    s"SELECT record_json FROM ${t.events} WHERE thread_id = ? AND seq > ? ORDER BY seq LIMIT ?"

  /** The first event recorded against any of the checkpoints bound (as a `text[]`) second; NULL if none. */
  def firstEventOf(t: Tables): String =
    s"SELECT MIN(seq) FROM ${t.events} WHERE thread_id = ? AND checkpoint_id = ANY (?)"

  /** The first event committed at or after the time bound second; NULL if none. */
  def firstEventSince(t: Tables): String =
    s"SELECT MIN(seq) FROM ${t.events} WHERE thread_id = ? AND committed_at >= ?"

  /** The seq of the event the third parameter places past the thread's first event at or after the second, by the key. */
  def eventAtOffset(t: Tables): String =
    s"SELECT seq FROM ${t.events} WHERE thread_id = ? AND seq >= ? ORDER BY seq LIMIT 1 OFFSET ?"

  def deleteEventsBefore(t: Tables): String = s"DELETE FROM ${t.events} WHERE thread_id = ? AND seq < ?"

  def setFloor(t: Tables): String = s"UPDATE ${t.threads} SET earliest_seq = ? WHERE thread_id = ?"

  // ---- effects ----

  def effect(t: Tables): String = s"SELECT record_json FROM ${t.effects} WHERE thread_id = ? AND effect_key = ?"

  def effectTasks(t: Tables): String =
    s"SELECT effect_key, task_id, task_lineage FROM ${t.effects} WHERE thread_id = ?"

  def deleteEffect(t: Tables): String = s"DELETE FROM ${t.effects} WHERE thread_id = ? AND effect_key = ?"

  def upsertEffect(t: Tables): String =
    s"""INSERT INTO ${t.effects} (thread_id, effect_key, task_id, task_lineage, writer_token, record_json)
       |VALUES (?, ?, ?, ?, ?, ?)
       |ON CONFLICT (thread_id, effect_key) DO UPDATE SET
       |  task_id = excluded.task_id, task_lineage = excluded.task_lineage, writer_token = excluded.writer_token,
       |  record_json = excluded.record_json""".stripMargin

  // ---- children ----

  /** The transaction-scoped advisory lock a commit takes before it draws a child place under the parent bound. */
  val lockChildren: String = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))"

  def nextChildOrder(t: Tables): String = s"SELECT nextval('${t.childOrder}')"

  def setParent(t: Tables): String =
    s"UPDATE ${t.threads} SET parent_thread_id = ?, child_order = ? WHERE thread_id = ?"

  def childOrderOf(t: Tables): String =
    s"""SELECT child_order FROM ${t.threads}
       |WHERE thread_id = ? AND parent_thread_id = ? AND child_order IS NOT NULL""".stripMargin

  /** A page of a parent's children, oldest first; a tombstone keeps its place but is not listed. */
  def childrenPage(t: Tables): String =
    s"""SELECT checkpoint_json FROM ${t.threads}
       |WHERE parent_thread_id = ? AND child_order > ? AND checkpoint_json IS NOT NULL
       |ORDER BY child_order LIMIT ?""".stripMargin

  // ---- the run queue (design 4.55) ----

  private def queueColumns: String = PostgresRunQueue.Columns

  /**
   * A thread's open entries, the rows aliased `a` and [[queueRanked]], in the order they run (rule 5): attempted first;
   * then each tenant's entries together, the tenants in the order of their oldest open entry, so an `Interrupt` entry
   * goes ahead of its own tenant's entries only (#3085); within a tenant `Interrupt` entries first, then by id.
   */
  def queueRunOrder(a: String): String =
    s"($a.attempt_count = 0), $a.tenant_first, $a.is_interrupt DESC, $a.entry_id"

  /**
   * The open entries `where` selects, each with `tenant_first`, its tenant's oldest open entry among them: computed
   * once per row set by a window, never by a subquery per row (#3085).
   */
  def queueRanked(t: Tables, where: String): String =
    s"""SELECT *, MIN(entry_id) OVER (PARTITION BY tenant_id) AS tenant_first
       |FROM ${t.queueEntries} WHERE $where AND state = 'open'""".stripMargin

  /** The head of thread `thread` (a column), as a correlated subquery. */
  def queueHeadOf(t: Tables, thread: String = "e.thread_id"): String =
    s"SELECT h.entry_id FROM (${queueRanked(t, s"thread_id = $thread")}) h ORDER BY ${queueRunOrder("h")} LIMIT 1"

  /** Another open entry of `e`'s thread holding a live lease at the time bound, as a correlated subquery. */
  def queueLiveSibling(t: Tables): String =
    s"""SELECT 1 FROM ${t.queueEntries} o WHERE o.thread_id = e.thread_id AND o.state = 'open' AND o.entry_id <> e.entry_id
       |  AND o.lease_token IS NOT NULL AND o.lease_expires_at > ?""".stripMargin

  def queueEntry(t: Tables): String       = s"SELECT $queueColumns FROM ${t.queueEntries} WHERE entry_id = ?"
  def lockedQueueEntry(t: Tables): String = s"${queueEntry(t)} FOR UPDATE"
  def queueEntryThread(t: Tables): String = s"SELECT thread_id FROM ${t.queueEntries} WHERE entry_id = ?"

  def queueEntryByKey(t: Tables): String =
    s"SELECT $queueColumns FROM ${t.queueEntries} WHERE key_scope = ? AND submission_key = ? FOR UPDATE"

  /** The open entries of thread `?` and tenant `?` (null for none), in the order they run. */
  def openQueueEntries(t: Tables): String =
    s"SELECT $queueColumns FROM (${queueRanked(t, s"thread_id = ? AND $TenantIs")}) q ORDER BY ${queueRunOrder("q")}"

  /** [[openQueueEntries]] without their inputs (#3095): what a submission decides by. */
  def openQueueEntriesLight(t: Tables): String =
    s"""SELECT entry_id, is_interrupt, attempt_count, stop_json
       |FROM (${queueRanked(t, s"thread_id = ? AND $TenantIs")}) q ORDER BY ${queueRunOrder("q")}""".stripMargin

  /** The ids of [[openQueueEntries]], in run order: each one's position (#3095). */
  def openQueueEntryIds(t: Tables): String =
    s"SELECT entry_id FROM (${queueRanked(t, s"thread_id = ? AND $TenantIs")}) q ORDER BY ${queueRunOrder("q")}"

  /** The head of thread `?` in the run order of every tenant's entries. */
  def queueHeadIdOf(t: Tables): String =
    s"SELECT h.entry_id FROM (${queueRanked(t, "thread_id = ?")}) h ORDER BY ${queueRunOrder("h")} LIMIT 1"

  /**
   * How many open entries of thread `?` and tenant `?` run before an entry whose `attempt_count = 0`,
   * `NOT is_interrupt` and id are bound next: counted from the run order's columns, reading no input (#3095).
   */
  def queuePosition(t: Tables): String =
    s"""SELECT COUNT(*) FROM ${t.queueEntries} o
       |WHERE o.thread_id = ? AND (o.tenant_id = CAST(? AS text) OR (o.tenant_id IS NULL AND CAST(? AS text) IS NULL))
       |  AND o.state = 'open' AND ((o.attempt_count = 0), (NOT o.is_interrupt), o.entry_id) < (?, ?, ?)""".stripMargin

  /** The entries of the ids `?` (an array of their text forms). */
  def queueEntriesOf(t: Tables): String =
    s"SELECT $queueColumns FROM ${t.queueEntries} WHERE entry_id = ANY(?::text[]::bigint[])"

  /** Entry `?`'s state, if it is tenant `?`'s (bound twice): what a wait for its close reads (#3092). */
  def queueEntryState(t: Tables): String =
    s"""SELECT state FROM ${t.queueEntries}
       |WHERE entry_id = ? AND (tenant_id = CAST(? AS text) OR (tenant_id IS NULL AND CAST(? AS text) IS NULL))""".stripMargin

  /** Entry `?`'s thread, if it is an `Interrupt` entry that never started: one whose close withdraws its stops. */
  def unstartedInterruptThread(t: Tables): String =
    s"SELECT thread_id FROM ${t.queueEntries} WHERE entry_id = ? AND is_interrupt AND attempt_count = 0"

  /** The stop requests of thread `?`'s open entries other than entry `?`. */
  def siblingStops(t: Tables): String =
    s"""SELECT entry_id, stop_json FROM ${t.queueEntries}
       |WHERE thread_id = ? AND state = 'open' AND entry_id <> ? AND stop_json IS NOT NULL FOR UPDATE""".stripMargin

  def clearQueueStop(t: Tables): String = s"UPDATE ${t.queueEntries} SET stop_json = NULL WHERE entry_id = ?"

  /**
   * Each thread's head that no worker has taken (#3093): no attempt, no live lease on the thread at the time bound
   * second, submitted at or before the time bound first; oldest first, at most the limit bound third.
   */
  def queueUntaken(t: Tables): String =
    s"""SELECT e.entry_id, e.thread_id, e.tenant_id, e.agent_id FROM ${t.queueEntries} e
       |WHERE e.entry_id IN (
       |    SELECT (${queueHeadOf(t, "th.thread_id")})
       |    FROM (SELECT DISTINCT thread_id FROM ${t.queueEntries} WHERE state = 'open') th)
       |  AND e.state = 'open' AND e.attempt_count = 0 AND e.submitted_at <= ?
       |  AND NOT EXISTS (
       |    SELECT 1 FROM ${t.queueEntries} o WHERE o.thread_id = e.thread_id AND o.state = 'open'
       |      AND o.lease_token IS NOT NULL AND o.lease_expires_at > ?)
       |ORDER BY e.entry_id LIMIT ?""".stripMargin

  /**
   * Whether entry `?` is still untaken, read under its thread's lock (#3093): open, with no attempt, its thread's head,
   * and no entry of the thread holding a live lease at the time bound second - a take that leased it since the sweep
   * chose it has committed, since a take leases only under the thread's lock.
   */
  def queueStillUntaken(t: Tables): String =
    s"""SELECT 1 FROM ${t.queueEntries} e
       |WHERE e.entry_id = ? AND e.state = 'open' AND e.attempt_count = 0
       |  AND e.entry_id = (${queueHeadOf(t)})
       |  AND NOT EXISTS (
       |    SELECT 1 FROM ${t.queueEntries} o WHERE o.thread_id = e.thread_id AND o.state = 'open'
       |      AND o.lease_token IS NOT NULL AND o.lease_expires_at > ?)
       |FOR UPDATE OF e""".stripMargin

  /** [[closeQueueEntry]], only while the entry is open with no attempt and no live lease at the time bound last. */
  def closeUntakenQueueEntry(t: Tables): String =
    s"${closeUnstartedQueueEntry(t)} AND (lease_token IS NULL OR lease_expires_at <= ?)"

  /** A tenant column matching the tenant bound twice, null for none. */
  private val TenantIs = "(tenant_id = CAST(? AS text) OR (tenant_id IS NULL AND CAST(? AS text) IS NULL))"

  def nextQueueEntryId(t: Tables): String = s"SELECT nextval('${t.queueEntryIds}')"
  def nextLeaseToken(t: Tables): String   = s"SELECT nextval('${t.queueLeaseTokens}')"

  def issuedQueueEntries(t: Tables): String =
    s"SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM ${t.queueEntryIds}"

  def insertQueueEntry(t: Tables): String =
    s"""INSERT INTO ${t.queueEntries}
       |(entry_id, thread_id, agent_id, tenant_id, input_json, policy, is_interrupt, key_scope, submission_key,
       | max_attempts, attempt_count, submitted_at, thread_deleted, admitted, state, trace_parent, priority, webhook)
       |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, false, false, 'open', ?, ?, ?)""".stripMargin

  /**
   * Candidate heads for `take` past entry id `?` (the agents twice, the time twice, that id, then the time again): each thread
   * with an open entry of the agents, its head found once (#3085). Read, not locked: a take locks only the one row it
   * leases ([[queueTakeable]], #3096), so a batch of candidates never hides heads from other workers' takes.
   */
  def queueCandidates(t: Tables): String =
    s"""SELECT e.entry_id, e.thread_id FROM ${t.queueEntries} e
       |WHERE ${queueCandidateWhere(t)}
       |ORDER BY e.entry_id LIMIT ${PostgresRunQueue.Candidates}""".stripMargin

  /** What makes an entry a candidate head for `take`, the entry aliased `e`; see [[queueCandidates]]. */
  def queueCandidateWhere(t: Tables): String =
    s"""e.entry_id IN (
       |    SELECT (${queueHeadOf(t, "th.thread_id")})
       |    FROM (SELECT DISTINCT thread_id FROM ${t.queueEntries} WHERE state = 'open' AND agent_id = ANY(?)) th)
       |  AND e.state = 'open' AND e.agent_id = ANY(?) AND (e.lease_token IS NULL OR e.lease_expires_at <= ?)
       |  AND (e.not_before IS NULL OR e.not_before <= ? OR e.stop_json IS NOT NULL)
       |  AND e.entry_id > ?
       |  AND NOT EXISTS (${queueLiveSibling(t)})""".stripMargin

  /**
   * [[queueCandidates]]' heads in the take order (#3370), with each one's place in it: its priority negated, its
   * tenant's last turn for its agent - the latest take of their entries the store holds, `0` for none, found by the
   * `checkpoint_queue_entries_turn` index - and its id. With `past`, only the heads after the place bound last (three
   * values), so a take goes on past a full batch.
   */
  def queueRankedCandidates(t: Tables, past: Boolean): String =
    val after = if past then "WHERE (c.rank, c.turn, c.entry_id) > (?, ?, ?)" else ""
    s"""SELECT c.entry_id, c.thread_id, c.rank, c.turn FROM (
       |  SELECT e.entry_id, e.thread_id, -(e.priority::bigint) AS rank,
       |    COALESCE((SELECT MAX(o.taken_token) FROM ${t.queueEntries} o
       |      WHERE o.agent_id = e.agent_id AND o.key_scope = e.key_scope AND o.taken_token IS NOT NULL), 0) AS turn
       |  FROM ${t.queueEntries} e
       |  WHERE ${queueCandidateWhere(t)}) c
       |$after
       |ORDER BY c.rank, c.turn, c.entry_id LIMIT ${PostgresRunQueue.Candidates}""".stripMargin

  /**
   * Per agent of `?` (an array), its open entries waiting and leased at the time bound three times, and the oldest
   * waiting one's submission time.
   */
  def queueDepth(t: Tables): String = queueDepthWhere(t, "AND agent_id = ANY(?)")

  /** [[queueDepth]] for every agent with open entries (#3093). */
  def queueAllDepths(t: Tables): String = queueDepthWhere(t, "")

  private def queueDepthWhere(t: Tables, agents: String): String =
    s"""SELECT agent_id,
       |  COUNT(*) FILTER (WHERE NOT (lease_token IS NOT NULL AND lease_expires_at > ?)),
       |  COUNT(*) FILTER (WHERE lease_token IS NOT NULL AND lease_expires_at > ?),
       |  MIN(submitted_at) FILTER (WHERE NOT (lease_token IS NOT NULL AND lease_expires_at > ?))
       |FROM ${t.queueEntries}
       |WHERE state = 'open' $agents
       |GROUP BY agent_id""".stripMargin

  /** The attempts' run ids of the open entries of the threads `?` (an array), one row per entry or attempt. */
  def queueOpenRuns(t: Tables): String =
    s"""SELECT e.thread_id, a.run_id FROM ${t.queueEntries} e
       |LEFT JOIN ${t.queueAttempts} a ON a.entry_id = e.entry_id
       |WHERE e.state = 'open' AND e.thread_id = ANY(?)""".stripMargin

  /**
   * Whether entry `?` is still a takeable head at the time bound three times, checked under the thread's lock; its row is
   * locked, skipping it if another call holds it: the one row a take locks (#3096).
   */
  def queueTakeable(t: Tables): String =
    s"""SELECT 1 FROM ${t.queueEntries} e
       |WHERE e.entry_id = ? AND e.state = 'open' AND (e.lease_token IS NULL OR e.lease_expires_at <= ?)
       |  AND (e.not_before IS NULL OR e.not_before <= ? OR e.stop_json IS NOT NULL)
       |  AND e.entry_id = (${queueHeadOf(t)})
       |  AND NOT EXISTS (${queueLiveSibling(t)})
       |FOR UPDATE OF e SKIP LOCKED""".stripMargin

  def siblingLeases(t: Tables): String =
    s"""SELECT lease_expires_at FROM ${t.queueEntries}
       |WHERE thread_id = ? AND state = 'open' AND entry_id <> ? AND lease_token IS NOT NULL FOR UPDATE""".stripMargin

  def endSiblingLeases(t: Tables): String =
    s"""UPDATE ${t.queueEntries} SET lease_holder = NULL, lease_token = NULL, lease_expires_at = NULL
       |WHERE thread_id = ? AND state = 'open' AND entry_id <> ? AND lease_token IS NOT NULL""".stripMargin

  def setLease(t: Tables): String =
    // an attempt whose lease lapsed with it still open ended in a crash (#3287): counted, and given back
    s"""UPDATE ${t.queueEntries} SET lease_holder = ?, lease_token = ?, lease_expires_at = ?, not_before = NULL,
       |  crashes = crashes + CASE WHEN lease_token IS NOT NULL AND attempt_open THEN 1 ELSE 0 END,
       |  max_attempts = max_attempts + CASE WHEN lease_token IS NOT NULL AND attempt_open THEN 1 ELSE 0 END,
       |  attempt_open = false, taken_token = ?
       |WHERE entry_id = ?""".stripMargin

  def renewLease(t: Tables): String = s"UPDATE ${t.queueEntries} SET lease_expires_at = ? WHERE entry_id = ?"

  /** Records the stop asked of entry `?` (its JSON bound first, schema 5, design 4.57). */
  def setQueueStop(t: Tables): String = s"UPDATE ${t.queueEntries} SET stop_json = ? WHERE entry_id = ?"

  /**
   * Whether a live claim of a tenant holds thread `?` at the time bound (the thread, the tenant twice, then the time): what a
   * `Reject` submission refuses (W3); another tenant's claim is never reported (rule 9).
   */
  def queueThreadClaimed(t: Tables): String =
    s"""SELECT 1 FROM ${t.threads} WHERE thread_id = ? AND claim_token IS NOT NULL
       |  AND (claim_tenant = CAST(? AS text) OR (claim_tenant IS NULL AND CAST(? AS text) IS NULL)) AND $LiveClaim""".stripMargin

  def releaseLease(t: Tables): String =
    s"""UPDATE ${t.queueEntries} SET lease_holder = NULL, lease_token = NULL, lease_expires_at = NULL,
       |  attempt_open = false
       |WHERE entry_id = ?""".stripMargin

  /** [[releaseLease]] for an attempt a drain cut short (#3241): the entry gets one more attempt if it made one. */
  def releaseDrainedLease(t: Tables): String =
    s"""UPDATE ${t.queueEntries} SET lease_holder = NULL, lease_token = NULL, lease_expires_at = NULL,
       |  max_attempts = CASE WHEN attempt_count > 0 THEN max_attempts + 1 ELSE max_attempts END, attempt_open = false
       |WHERE entry_id = ?""".stripMargin

  /** [[releaseLease]] for a failed attempt (#3257): no take hands the entry out before the time bound first. */
  def releaseRetryLease(t: Tables): String =
    s"""UPDATE ${t.queueEntries} SET lease_holder = NULL, lease_token = NULL, lease_expires_at = NULL, not_before = ?,
       |  attempt_open = false
       |WHERE entry_id = ?""".stripMargin

  /** The closed entries in state `?` of tenant `?` (twice, for `NULL`) past entry `?`, oldest first, at most `?` (#3257). */
  def queueClosedEntries(t: Tables): String =
    s"""SELECT $queueColumns FROM ${t.queueEntries}
       |WHERE state = ? AND (tenant_id = CAST(? AS text) OR (tenant_id IS NULL AND CAST(? AS text) IS NULL))
       |  AND entry_id > ? ORDER BY entry_id LIMIT ?""".stripMargin

  def insertQueueAttempt(t: Tables): String =
    s"""INSERT INTO ${t.queueAttempts} (entry_id, attempt, thread_id, run_id, started_at, holder)
       |VALUES (?, ?, ?, ?, ?, ?)""".stripMargin

  def countQueueAttempt(t: Tables): String =
    s"UPDATE ${t.queueEntries} SET attempt_count = attempt_count + 1, attempt_open = true WHERE entry_id = ?"

  def queueAttemptsOf(t: Tables): String =
    s"SELECT run_id, started_at, holder FROM ${t.queueAttempts} WHERE entry_id = ? ORDER BY attempt"

  /** Closes entry `?` (state, outcome and time bound first), recording the thread's last event number then. */
  def closeQueueEntry(t: Tables): String =
    s"""UPDATE ${t.queueEntries} e
       |SET state = ?, outcome_json = ?, closed_at = ?, lease_holder = NULL, lease_token = NULL, lease_expires_at = NULL,
       |  closed_seq = COALESCE((SELECT th.next_seq - 1 FROM ${t.threads} th WHERE th.thread_id = e.thread_id), 0)
       |WHERE entry_id = ?""".stripMargin

  /** [[closeQueueEntry]], only while the entry is open with no attempt (checked on the locked row). */
  def closeUnstartedQueueEntry(t: Tables): String = s"${closeQueueEntry(t)} AND state = 'open' AND attempt_count = 0"

  def reclaimableQueueEntries(t: Tables): String =
    s"""SELECT entry_id FROM ${t.queueEntries} WHERE state <> 'open' AND closed_at <= ?
       |ORDER BY closed_at, entry_id LIMIT ? FOR UPDATE SKIP LOCKED""".stripMargin

  def deleteQueueAttempts(t: Tables): String =
    s"DELETE FROM ${t.queueAttempts} WHERE entry_id = ANY(?::text[]::bigint[])"

  def deleteQueueEntries(t: Tables): String =
    s"DELETE FROM ${t.queueEntries} WHERE entry_id = ANY(?::text[]::bigint[])"

  /** The webhook entry `?` names, if any (schema 13, #2447): whether its close writes a delivery. */
  def queueEntryWebhook(t: Tables): String = s"SELECT webhook FROM ${t.queueEntries} WHERE entry_id = ?"

  // ---- the webhook outbox (schema 13, #2447) ----

  private def deliveryColumns: String = PostgresWebhookOutbox.Columns

  def nextDeliveryId(t: Tables): String = s"SELECT nextval('${t.webhookDeliveryIds}')"

  /** Writes a closed entry's delivery, pending and due at its close (the close time bound twice). */
  def insertDelivery(t: Tables): String =
    s"""INSERT INTO ${t.webhookDeliveries}
       |(delivery_id, entry_id, thread_id, agent_id, tenant_id, webhook, payload_json, trace_parent, closed_at, state,
       | attempt_count, next_attempt_at)
       |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 0, ?)""".stripMargin

  def delivery(t: Tables): String = s"SELECT $deliveryColumns FROM ${t.webhookDeliveries} WHERE delivery_id = ?"

  /** The delivery of entry `?` of tenant `?` (twice, for `NULL`). */
  def deliveryOfEntry(t: Tables): String =
    s"""SELECT $deliveryColumns FROM ${t.webhookDeliveries}
       |WHERE entry_id = ? AND $TenantIs""".stripMargin

  /** The state of delivery `?` of tenant `?` (twice, for `NULL`), its row locked. */
  def lockedDeliveryState(t: Tables): String =
    s"SELECT state FROM ${t.webhookDeliveries} WHERE delivery_id = ? AND $TenantIs FOR UPDATE"

  /**
   * Leases up to `?` pending deliveries due at the time bound, unleased or with an expired lease (the time bound twice
   * first), the earliest due first, to holder `?` until the time bound last, each with a fresh token from the queue's
   * lease-token sequence and its attempt counted; rows another take holds are skipped, never waited for.
   */
  def takeDeliveries(t: Tables): String =
    s"""UPDATE ${t.webhookDeliveries} d
       |SET lease_holder = ?, lease_token = nextval('${t.queueLeaseTokens}'), lease_expires_at = ?,
       |  attempt_count = d.attempt_count + 1
       |FROM (SELECT delivery_id FROM ${t.webhookDeliveries}
       |      WHERE state = 'pending' AND next_attempt_at <= ? AND (lease_token IS NULL OR lease_expires_at <= ?)
       |      ORDER BY next_attempt_at, delivery_id LIMIT ? FOR UPDATE SKIP LOCKED) due
       |WHERE d.delivery_id = due.delivery_id
       |RETURNING ${deliveryColumns.split(",").map(c => s"d.${c.trim}").mkString(", ")}, d.lease_token""".stripMargin

  /** Whether lease `?` (its delivery, then its token) is its delivery's current one, the row locked. */
  def currentDeliveryLease(t: Tables): String =
    s"SELECT 1 FROM ${t.webhookDeliveries} WHERE delivery_id = ? AND lease_token = ? FOR UPDATE"

  /** Settles delivery `?` delivered at the time bound first. */
  def settleDelivered(t: Tables): String =
    s"""UPDATE ${t.webhookDeliveries} SET state = 'delivered', next_attempt_at = NULL, lease_holder = NULL,
       |  lease_token = NULL, lease_expires_at = NULL, settled_at = ?
       |WHERE delivery_id = ?""".stripMargin

  /** Makes delivery `?` due again at the time bound first, with failure `?`, its lease ended. */
  def settleRetry(t: Tables): String =
    s"""UPDATE ${t.webhookDeliveries} SET next_attempt_at = ?, last_failure = ?, lease_holder = NULL, lease_token = NULL,
       |  lease_expires_at = NULL
       |WHERE delivery_id = ?""".stripMargin

  /** Settles delivery `?` dead with reason `?` at the time bound. */
  def settleDead(t: Tables): String =
    s"""UPDATE ${t.webhookDeliveries} SET state = 'dead', next_attempt_at = NULL, last_failure = ?, lease_holder = NULL,
       |  lease_token = NULL, lease_expires_at = NULL, settled_at = ?
       |WHERE delivery_id = ?""".stripMargin

  /** Makes dead delivery `?` pending again, due at the time bound first. */
  def redeliver(t: Tables): String =
    s"UPDATE ${t.webhookDeliveries} SET state = 'pending', next_attempt_at = ?, settled_at = NULL WHERE delivery_id = ?"

  /** The pending deliveries waiting and leased at the time bound three times, and the oldest waiting one's close. */
  def deliveryDepth(t: Tables): String =
    s"""SELECT COUNT(*) FILTER (WHERE NOT (lease_token IS NOT NULL AND lease_expires_at > ?)),
       |  COUNT(*) FILTER (WHERE lease_token IS NOT NULL AND lease_expires_at > ?),
       |  MIN(closed_at) FILTER (WHERE NOT (lease_token IS NOT NULL AND lease_expires_at > ?))
       |FROM ${t.webhookDeliveries} WHERE state = 'pending'""".stripMargin

  /** Deletes up to `?` deliveries settled at or before the time bound first, oldest first; never a pending one. */
  def reclaimDeliveries(t: Tables): String =
    s"""DELETE FROM ${t.webhookDeliveries} WHERE delivery_id IN (
       |  SELECT delivery_id FROM ${t.webhookDeliveries} WHERE state <> 'pending' AND settled_at <= ?
       |  ORDER BY settled_at, delivery_id LIMIT ? FOR UPDATE SKIP LOCKED)""".stripMargin

  // ---- the schedules of scheduled runs (schema 14, #2446) ----

  private def scheduleColumns: String = PostgresScheduleStore.Columns
  private def firingColumns: String   = PostgresScheduleStore.FiringColumns

  /**
   * The transaction-scoped advisory lock, keyed by the name bound, a schedule create holds on its tenant from before
   * it looks the id up and counts until it commits, so its count is the one the insert lands on.
   */
  val lockScheduleTenant: String = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))"

  /** Schedule `?` of key scope `?`, read without a lock. */
  def schedule(t: Tables): String =
    s"SELECT $scheduleColumns FROM ${t.schedules} WHERE key_scope = ? AND schedule_id = ?"

  /** Schedule `?` of key scope `?`, its row locked for the rest of the transaction. */
  def lockedSchedule(t: Tables): String = s"${schedule(t)} FOR UPDATE"

  def countSchedules(t: Tables): String = s"SELECT COUNT(*) FROM ${t.schedules} WHERE key_scope = ?"

  /** The last revision of the deleted schedule `?` of key scope `?`, if any. */
  def scheduleTombstone(t: Tables): String =
    s"SELECT revision FROM ${t.scheduleTombstones} WHERE key_scope = ? AND schedule_id = ?"

  def insertSchedule(t: Tables): String =
    s"INSERT INTO ${t.schedules} ($scheduleColumns) VALUES (${scheduleColumns.split(",").map(_ => "?").mkString(", ")})"

  def deleteScheduleTombstone(t: Tables): String =
    s"DELETE FROM ${t.scheduleTombstones} WHERE key_scope = ? AND schedule_id = ?"

  /** Updates every column of schedule `?` of key scope `?` (bound last) an edit writes, as listed. */
  def updateSchedule(t: Tables): String =
    s"""UPDATE ${t.schedules} SET agent_id = ?, cron = ?, zone = ?, thread_id = ?, keep_for_micros = ?,
       |  input_json = ?, busy_policy = ?, missed_policy = ?, late_after_micros = ?, webhook = ?, paused = ?,
       |  revision = ?, updated_at = ?, next_fire_at = ?
       |WHERE key_scope = ? AND schedule_id = ?""".stripMargin

  def deleteSchedule(t: Tables): String =
    s"DELETE FROM ${t.schedules} WHERE key_scope = ? AND schedule_id = ? RETURNING revision"

  /** Keeps the revision bound last as its key's tombstone, never lowering one already there. */
  def upsertScheduleTombstone(t: Tables): String =
    s"""INSERT INTO ${t.scheduleTombstones} AS tomb (key_scope, schedule_id, revision) VALUES (?, ?, ?)
       |ON CONFLICT (key_scope, schedule_id)
       |DO UPDATE SET revision = GREATEST(tomb.revision, EXCLUDED.revision)""".stripMargin

  /** Up to `?` schedules of key scope `?`, by id: the first page. */
  def schedulesPage(t: Tables): String = schedulesWhere(t, "")

  /** As [[schedulesPage]], after id `?`. */
  def schedulesPageAfter(t: Tables): String = schedulesWhere(t, " AND schedule_id > ?")

  /** As [[schedulesPage]], bound to thread `?`. */
  def schedulesPageOnThread(t: Tables): String = schedulesWhere(t, " AND thread_id = ?")

  /** As [[schedulesPage]], after id `?` and bound to thread `?`. */
  def schedulesPageAfterOnThread(t: Tables): String = schedulesWhere(t, " AND schedule_id > ? AND thread_id = ?")

  private def schedulesWhere(t: Tables, clauses: String): String =
    s"""SELECT $scheduleColumns FROM ${t.schedules} WHERE key_scope = ?$clauses
       |ORDER BY schedule_id LIMIT ?""".stripMargin

  /** Up to `?` firings of schedule `?` of key scope `?` (bound first), newest fire time first. */
  def scheduleFirings(t: Tables): String =
    s"""SELECT $firingColumns FROM ${t.scheduleFirings} WHERE key_scope = ? AND schedule_id = ?
       |ORDER BY fire_at DESC LIMIT ?""".stripMargin

  /** Whether schedule `?` of key scope `?` (bound first) has a firing at or after the time bound. */
  def scheduleFiredFrom(t: Tables): String =
    s"SELECT 1 FROM ${t.scheduleFirings} WHERE key_scope = ? AND schedule_id = ? AND fire_at >= ? LIMIT 1"

  /** Up to `?` schedules not paused and due at the time bound, oldest first. */
  def dueSchedules(t: Tables): String =
    s"""SELECT $scheduleColumns FROM ${t.schedules} WHERE NOT paused AND next_fire_at <= ?
       |ORDER BY next_fire_at, key_scope, schedule_id LIMIT ?""".stripMargin

  /**
   * Up to `?` schedules not paused and due at the time bound first, oldest first, after the one at next fire time `?`,
   * key scope `?` and id `?` in that order: the next page of [[dueSchedules]].
   */
  def dueSchedulesAfter(t: Tables): String =
    s"""SELECT $scheduleColumns FROM ${t.schedules} WHERE NOT paused AND next_fire_at <= ?
       |  AND (next_fire_at, key_scope, schedule_id) > (?, ?, ?)
       |ORDER BY next_fire_at, key_scope, schedule_id LIMIT ?""".stripMargin

  /** Up to `?` unsettled firings claimed before the time bound, oldest claim first. */
  def unsettledFirings(t: Tables): String =
    s"""SELECT $firingColumns FROM ${t.scheduleFirings} WHERE outcome_json IS NULL AND claimed_at < ?
       |ORDER BY claimed_at, key_scope, schedule_id, fire_at LIMIT ?""".stripMargin

  /**
   * A claim (#2446): moves schedule `?` of key scope `?` to the next fire time bound first, only while it is not
   * paused, still at the fire time, cron expression, zone and target bound after them, and no firing of the fire time
   * (bound last) exists, returning the row as moved. The update locks the row: a concurrent claim waits for it.
   */
  def claimSchedule(t: Tables): String =
    s"""UPDATE ${t.schedules} s SET next_fire_at = ?
       |WHERE s.key_scope = ? AND s.schedule_id = ? AND NOT s.paused AND s.next_fire_at = ?
       |  AND s.cron = ? AND s.zone = ?
       |  AND (s.thread_id, s.keep_for_micros) IS NOT DISTINCT FROM (?, ?)
       |  AND NOT EXISTS (SELECT 1 FROM ${t.scheduleFirings} f
       |                  WHERE f.key_scope = s.key_scope AND f.schedule_id = s.schedule_id AND f.fire_at = ?)
       |RETURNING ${scheduleColumns.split(",").map(col => s"s.${col.trim}").mkString(", ")}""".stripMargin

  def insertFiring(t: Tables): String =
    s"""INSERT INTO ${t.scheduleFirings}
       |(key_scope, schedule_id, fire_at, agent_id, thread_id, claimed_at, missed, delete_thread_at)
       |VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin

  /** Firing `(key_scope, schedule_id, fire_at)`, its row locked, so of settles raced the first one's outcome is kept. */
  def lockedFiring(t: Tables): String =
    s"""SELECT $firingColumns FROM ${t.scheduleFirings}
       |WHERE key_scope = ? AND schedule_id = ? AND fire_at = ? FOR UPDATE""".stripMargin

  def settleFiring(t: Tables): String =
    s"""UPDATE ${t.scheduleFirings}
       |SET outcome_json = ?, entry_id = ?, settled_at = ?, delete_thread_at = ?
       |WHERE key_scope = ? AND schedule_id = ? AND fire_at = ?""".stripMargin

  /** Up to `?` settled firings whose thread is due for deletion at the time bound, earliest deadline first. */
  def threadsToDelete(t: Tables): String =
    s"""SELECT $firingColumns FROM ${t.scheduleFirings}
       |WHERE outcome_json IS NOT NULL AND delete_thread_at <= ?
       |ORDER BY delete_thread_at, key_scope, schedule_id, fire_at LIMIT ?""".stripMargin

  def firingThreadDeleted(t: Tables): String =
    s"""UPDATE ${t.scheduleFirings} SET delete_thread_at = NULL
       |WHERE key_scope = ? AND schedule_id = ? AND fire_at = ?""".stripMargin

  /**
   * Removes up to `?` settled firings with no thread to delete, settled at or before the time bound first, oldest
   * first; rows another reclaim holds are skipped rather than waited for: it removes them.
   */
  def reclaimFirings(t: Tables): String =
    s"""DELETE FROM ${t.scheduleFirings} WHERE (key_scope, schedule_id, fire_at) IN (
       |  SELECT key_scope, schedule_id, fire_at FROM ${t.scheduleFirings}
       |  WHERE outcome_json IS NOT NULL AND delete_thread_at IS NULL AND settled_at <= ?
       |  ORDER BY settled_at LIMIT ? FOR UPDATE SKIP LOCKED)""".stripMargin

  // ---- the long-term store (schema 6, #2453) ----

  /**
   * Makes the token bound second the newest of the scope bound first, returning it - or no row, changing nothing, if
   * the scope has a newer one. The scope's row stays locked for the rest of the transaction, so calls on one scope
   * (one thread) run one at a time.
   */
  def storeFence(t: Tables): String =
    s"""INSERT INTO ${t.storeFences} AS f (scope, token) VALUES (?, ?)
       |ON CONFLICT (scope) DO UPDATE SET token = excluded.token WHERE f.token <= excluded.token
       |RETURNING f.token""".stripMargin

  def storeFenceOf(t: Tables): String = s"SELECT token FROM ${t.storeFences} WHERE scope = ?"

  /**
   * The transaction-scoped advisory lock, keyed by the name bound, a `modify` holds on its namespace from before it
   * reads the namespace until it commits: what makes it serialisable within the namespace.
   */
  val lockStoreNamespace: String = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))"

  def storeApplied(t: Tables): String = s"SELECT outcome_json FROM ${t.storeApplied} WHERE effect_key = ?"

  def recordStoreApplied(t: Tables): String =
    s"""INSERT INTO ${t.storeApplied} (effect_key, scope, outcome_json) VALUES (?, ?, ?)
       |ON CONFLICT (effect_key) DO UPDATE SET scope = excluded.scope, outcome_json = excluded.outcome_json""".stripMargin

  def forgetStoreApplied(t: Tables): String = s"DELETE FROM ${t.storeApplied} WHERE effect_key = ?"

  /** The applied keys of a deleted thread's scope, which nothing can replay; and its fence, once its row is gone. */
  def deleteStoreApplied(t: Tables): String = s"DELETE FROM ${t.storeApplied} WHERE scope = ?"
  def deleteStoreFence(t: Tables): String   = s"DELETE FROM ${t.storeFences} WHERE scope = ?"

  private val storeColumns = "item_key, value_json, updated_at"

  /** Deletes every item of namespace `?` (its digest, #3269). */
  def deleteStoreNamespace(t: Tables): String = s"DELETE FROM ${t.storeItems} WHERE namespace_id = ?"

  /** Deletes every item of tenant `?` (its key, `=` and the tenant or empty for none), by its index (#3269). */
  def deleteStoreTenant(t: Tables): String = s"DELETE FROM ${t.storeItems} WHERE tenant_key = ?"

  def storeItem(t: Tables): String =
    s"SELECT $storeColumns FROM ${t.storeItems} WHERE namespace_id = ? AND item_key = ?"

  /** A namespace's items whose key starts with the prefix bound second, in key order, at most the limit bound third. */
  def storeItemsWithPrefix(t: Tables): String =
    s"""SELECT $storeColumns FROM ${t.storeItems}
       |WHERE namespace_id = ? AND starts_with(item_key, ?) ORDER BY item_key LIMIT ?""".stripMargin

  /** A page of a namespace in key order, past the key bound second: what `search` reads and matches. */
  def storeItemsFirst(t: Tables): String =
    s"SELECT $storeColumns FROM ${t.storeItems} WHERE namespace_id = ? ORDER BY item_key LIMIT ?"
  def storeItemsAfter(t: Tables): String =
    s"SELECT $storeColumns FROM ${t.storeItems} WHERE namespace_id = ? AND item_key > ? ORDER BY item_key LIMIT ?"

  /** A namespace's item count and bytes, and (bound first) the bytes of the item about to be replaced, 0 for none. */
  def storeTotals(t: Tables): String =
    s"""SELECT COUNT(*), COALESCE(SUM(item_bytes), 0), COUNT(*) FILTER (WHERE item_key = ?),
       |  COALESCE(SUM(item_bytes) FILTER (WHERE item_key = ?), 0)
       |FROM ${t.storeItems} WHERE namespace_id = ?""".stripMargin

  def putStoreItem(t: Tables): String =
    s"""INSERT INTO ${t.storeItems} (namespace_id, item_key, tenant_key, namespace, value_json, item_bytes, updated_at)
       |VALUES (?, ?, ?, ?, ?, ?, ?)
       |ON CONFLICT (namespace_id, item_key) DO UPDATE SET
       |  value_json = excluded.value_json, item_bytes = excluded.item_bytes, updated_at = excluded.updated_at""".stripMargin

  def removeStoreItem(t: Tables): String =
    s"DELETE FROM ${t.storeItems} WHERE namespace_id = ? AND item_key = ?"

  /** A namespace's item vectors (#2771): key, text digest, model and vector. */
  def storeVectors(t: Tables): String =
    s"SELECT item_key, text_digest, model, vector FROM ${t.storeVectors} WHERE namespace_id = ?"

  /**
   * Keeps an item's vector - namespace, key, digest, model, vector, then the namespace and key again - if the item is
   * still there: a vector of an item deleted since the search read it is not written.
   */
  def putStoreVector(t: Tables): String =
    s"""INSERT INTO ${t.storeVectors} (namespace_id, item_key, text_digest, model, vector)
       |SELECT ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM ${t.storeItems} WHERE namespace_id = ? AND item_key = ?)
       |ON CONFLICT (namespace_id, item_key) DO UPDATE SET
       |  text_digest = excluded.text_digest, model = excluded.model, vector = excluded.vector""".stripMargin
