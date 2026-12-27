package org.llm4s.agent.graph.postgres

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.agent.graph.*
import org.llm4s.agent.harness.{ LongTermStore, StoreIndex, StoreLimits }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError, ValidationError }
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.util.{ DurationRounding, Redaction }
import org.llm4s.vectorstore.PgErrors

import java.sql.{ Connection, DriverManager, PreparedStatement, ResultSet, SQLException }
import java.time.{ Instant, OffsetDateTime, ZoneOffset }
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ Executor, ScheduledFuture, ScheduledThreadPoolExecutor, ThreadFactory, TimeUnit }
import javax.sql.DataSource
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * A durable [[org.llm4s.agent.graph.Checkpointer]] in a PostgreSQL database: threads, their checkpoint histories,
 * pending writes, event logs, effect records and run claims, shared by every runtime on every machine that opens a
 * store over the same database and schema. It is the store for running one agent service on several machines
 * (Stage 5, design 4.50).
 *
 * Open it with [[PostgresCheckpointer.open]], over a pool of its own, or [[PostgresCheckpointer.create]], over a
 * `DataSource` the caller already has; close it with [[close]]. It meets the `Checkpointer` contract and passes
 * `CheckpointerContract` from `llm4s-agent-testkit`:
 *
 *  - '''Atomic, fenced commits.''' Every call that writes is one transaction, which first locks the thread's row
 *    (`SELECT ... FOR UPDATE`) and then checks the claim's token, a `Commit.fence`'s claim on another thread, and the
 *    parent checkpoint, before it allocates event numbers from the row and writes. A call that locks two threads' rows
 *    - a fenced commit or delete - locks them in the order of their ids, so two such calls never deadlock.
 *  - '''The database decides time.''' A claim's expiry and a retention policy's age are judged by the database
 *    server's clock (`clock_timestamp()`, read once the call holds its locks), never a host's: skew between the
 *    machines sharing the store changes nothing. Age is measured from the commit time the store stamps, by that
 *    clock, on every checkpoint and event row - never from the producer's `Checkpoint.createdAt` or event
 *    `timestamp`, which stay as the producer's record. The `clock` a runtime is given still schedules its renewals.
 *  - '''Fencing tokens''' come from one sequence for the whole schema, so they increase across restarts, releases,
 *    takeovers and [[deleteThread]], and are never issued twice.
 *  - '''History, retention, deletes and children''' behave exactly as in the SQLite store: every superseded
 *    checkpoint is kept until `prune`, `retractTurn` or [[deleteThread]] removes it; a deleted thread leaves a
 *    tombstone of its event numbering; a parent's children are listed in the order their first commits landed.
 *  - '''The retention sweep''' (design 4.53) pages through the threads by primary key, prunes each and reclaims old
 *    tombstones, raising the schema's reclamation mark in the same transaction, under an advisory lock that every
 *    claim creating a row shares; see [[sweep]].
 *  - '''Data only.''' Checkpoints, pending writes, events and effect records are stored as JSON text and decoded on
 *    read, so nothing executable is stored.
 *  - '''Change notification by `LISTEN`/`NOTIFY`''' (design 4.51). A commit that stores events, and a delete, `NOTIFY`s the
 *    schema's channel inside its transaction, so the notification is delivered only if it commits; its payload is a
 *    hash of the thread id, nothing of the thread's content. One dedicated connection per store, opened by the first
 *    [[awaitEventsAfter]] and kept until [[close]], `LISTEN`s and wakes the store's waiting calls, so a commit through
 *    any store over the same database and schema wakes them as soon as it is delivered: within a second, tested, on a
 *    healthy database. A notification is only a hint: a woken call reads the log again, so a missed or duplicated one
 *    loses nothing. While the listening connection is down - not yet open, lost, or found dead by its heartbeat - a
 *    call waits out its `timeout` and its caller reads again, polling under its `WatchPolicy`; the connection is
 *    reopened in the background and, once it listens, every waiting call reads again. A wait never depends on that
 *    connection, so every call keeps its bound.
 *
 * Reads run in a `REPEATABLE READ`, read-only transaction, so what one call reads is one snapshot; they never wait for
 * a writer.
 *
 * '''Every call returns within a bound''', as the `Checkpointer` contract requires (#1919): the pool's connection
 * timeout plus [[PostgresCheckpointerConfig.callTimeout]], plus the time a rollback takes. The call timeout is set on
 * the server for the transaction (`statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout`) and
 * enforced on the client as well: a call that reaches it has its connection aborted and discarded from the pool, so a
 * stalled network cannot hold it either. A call that reaches the bound fails with a `ProcessingError`. Like any
 * networked store, a call that times out while its `COMMIT` is in flight cannot know whether the commit landed; the
 * claim's fencing keeps that safe, as a later commit on a stale view is refused.
 *
 * '''Interrupts.''' An interrupt flag already set when a call begins decides nothing: it is cleared for the call and
 * set again when the call returns. An interrupt that lands during a call (on a virtual thread, it closes the
 * connection's socket) ends that call with `CancelledError` or a failed result, and the connection is discarded, so
 * the store stays usable by every other thread.
 *
 * Every failure of the database itself is a `ProcessingError`, and so is any call after [[close]]. Safe to call from
 * any number of threads: each call takes a connection of its own from the pool.
 */
@Experimental
final class PostgresCheckpointer private (
  dataSource: DataSource,
  ownsDataSource: Boolean,
  val config: PostgresCheckpointerConfig,
  clockSql: String
) extends Checkpointer
    with AutoCloseable:

  import PostgresCheckpointer.*

  private[postgres] val t                            = PostgresSchema.Tables(config.schema)
  @volatile private var shut                         = false
  private[postgres] given errorContext: ErrorContext = ErrorContext(config.schema)
  private val callTimeout                            = config.callTimeout

  /** How long one sweep call prunes before it hands back its cursor; a spec shortens it to cut a sweep short. */
  @volatile private[postgres] var sweepBudget: FiniteDuration = config.callTimeout
  private val transactionSetting                              = settings(callTimeout)

  /**
   * A write's transaction begins by checking the schema's version (#3090): one that a newer build migrated since this
   * store opened fails the write with `GraphError.UnsupportedStoreSchema`, changing nothing, so an instance that was
   * already running when a newer one migrated stops writing, as one that opens after it is refused.
   */
  private val writeSetting = s"$transactionSetting; ${schemaGuard(t)}"
  private val notifier = new ChangeNotifier(
    ChangeNotifier.channelFor(config.schema),
    listenerConnection(dataSource, config),
    callTimeout,
    config.schema
  )

  /** The schema this store's tables are in. */
  def schema: String = config.schema

  // ---- claims ----

  // an id this store cannot store exactly is refused before anything is read (#3097)
  def claim(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] =
    StorableText.ofClaim(threadId, request).toLeft(()).flatMap(_ => claimStorable(threadId, request))

  private def claimStorable(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] = writing("claim") { c =>
    val current = lockOrCreate(c, threadId)
    val now     = clockNow(c)
    current.claim.filter(live => now.isBefore(live.expiresAt)) match
      // the request sent again (#3338): its claim, renewed to `ttl` from now, as first granted
      case Some(held) if request.resends(held.requestId, held.holder, held.tenant) =>
        val renewed = held.copy(expiresAt = micros(now.plusNanos(request.ttl.toNanos)))
        setClaim(c, threadId, Some(renewed))
        Right(granted(threadId, renewed).withTakenOverFrom(renewed.takenOverFrom.map(RunId(_))))
      case Some(live) =>
        // another tenant's holder is never named
        val holder =
          if live.tenant == request.tenantId.map(_.value) then GraphError.BusyHolder.Run(RunId(live.holder))
          else GraphError.BusyHolder.Unnamed
        Left(GraphError.ThreadBusy(threadId.value, current.checkpointId, holder))
      case None =>
        val claim = Claim(
          request.holder.value,
          request.tenantId.map(_.value),
          nextToken(c),
          micros(now.plusNanos(request.ttl.toNanos))
        )
        // a claim still held here has expired: this one takes it over
        val grant = granted(threadId, claim, current.claim)
        setClaim(
          c,
          threadId,
          Some(claim.copy(requestId = request.id.map(_.value), takenOverFrom = grant.takenOverFrom.map(_.value)))
        )
        Right(grant)
  }

  def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration): Result[RunClaim] = writing("renew") { c =>
    val current = lockRow(c, threadId)
    current.flatMap(_.claim).filter(_.token == token.value) match
      case None => Left(stale(threadId, current, token))
      case Some(held) =>
        val renewed = held.copy(expiresAt = micros(clockNow(c).plusNanos(ttl.toNanos)))
        setClaim(c, threadId, Some(renewed))
        Right(granted(threadId, renewed))
  }

  def release(threadId: ThreadId, token: FencingToken): Result[Unit] = writing("release") { c =>
    if lockRow(c, threadId).flatMap(_.claim).exists(_.token == token.value) then
      setClaim(c, threadId, None)
      // a row dropped takes the long-term store's fence and applied keys with it, as a delete and the sweep do (#3101)
      if updated(c, Sql.dropIfEmpty(t), threadId.value) > 0 then forgetStoreScope(c, threadId)
    Right(())
  }

  // ---- data ----

  def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] =
    StorableText.ofCommit(threadId, commit).toLeft(()).flatMap(_ => commitStorable(threadId, commit))

  private def commitStorable(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] = writing("commit") { c =>
    val rows    = lockRows(c, threadId +: commit.fence.map(_._1).toVector)
    val current = rows.get(threadId)
    resent(c, threadId, current.flatMap(_.claim).map(_.token), commit).getOrElse(applied(c, threadId, rows, commit))
  }

  /**
   * What a commit sent again stored (#3262): the records of the thread's last applied commit, if it had `commit`'s id
   * and token and that token is still the thread's claim (`claimToken`, read under the row's lock); `None` for a
   * commit to apply.
   */
  private def resent(
    c: Connection,
    threadId: ThreadId,
    claimToken: Option[Long],
    commit: Commit
  ): Option[Result[Vector[EventRecord]]] =
    commit.id
      .filter(_ => claimToken.contains(commit.token.value))
      .flatMap { id =>
        query(c, Sql.lastCommit(t), threadId.value, id.value, commit.token.value)(rows =>
          (rows.getLong(1), rows.getLong(2))
        ).headOption
      }
      .map { (first, count) =>
        val stored = query(c, Sql.eventsBetween(t), threadId.value, first, first + count)(_.getString(1))
        decoding("commit", "event")(stored.map(upickle.default.read[EventRecord](_)))
      }

  private def applied(
    c: Connection,
    threadId: ThreadId,
    rows: Map[ThreadId, Row],
    commit: Commit
  ): Result[Vector[EventRecord]] = {
    val current  = rows.get(threadId)
    val latestId = current.flatMap(_.checkpointId)
    // the thread's own claim first, then the fence's, both under the locks the commit is made under
    val fenced = Option
      .when(!current.flatMap(_.claim).exists(_.token == commit.token.value))(stale(threadId, current, commit.token))
      .orElse(commit.fence.flatMap { (other, otherToken) =>
        val above = rows.get(other)
        Option.when(!above.flatMap(_.claim).exists(_.token == otherToken.value))(stale(other, above, otherToken))
      })
    val conflict = commit.checkpoint.filter(_.parent != latestId).map { checkpoint =>
      GraphError.CheckpointConflict(threadId.value, checkpoint.parent, latestId)
    }
    def invalid(reason: String) = GraphError.InvalidCommit(threadId.value, reason)
    // checked only once the token and the version have passed, so a stale writer learns nothing of the history
    def duplicate = commit.checkpoint.filter(c0 => positionOf(c, threadId, c0.id).isDefined).map { checkpoint =>
      invalid(s"checkpoint ${checkpoint.id} is already in the thread's history")
    }
    val resultingId = commit.checkpoint.map(_.id).orElse(latestId)
    val misdirected = commit.pendingWrites.find(w => !resultingId.contains(w.checkpointId)).map { write =>
      invalid(
        s"pending write for task ${write.taskId} names checkpoint ${write.checkpointId}, not ${resultingId.getOrElse("<none>")}"
      )
    }
    val unanchored =
      Option.when(commit.retractTurn && commit.checkpoint.isEmpty)(invalid("retractTurn needs a new checkpoint"))
    // a queued attempt recorded before a delete never writes to the id again (design 4.55); the thread's row is
    // locked, and a delete locks it too, so the delete's marks are seen
    def orphaned = commit.checkpoint
      .filter(c0 => query(c, Sql.orphanedAttempt(t), threadId.value, c0.runId)(_ => ()).nonEmpty)
      .map(checkpoint =>
        invalid(
          s"run ${checkpoint.runId} is an attempt of a queue entry whose thread was deleted after it was recorded"
        )
      )
    fenced.orElse(conflict).orElse(duplicate).orElse(misdirected).orElse(unanchored).orElse(orphaned).toLeft(()).map {
      _ =>
        // a thread with a claim always has a row
        val row = current.getOrElse(throw new IllegalStateException("a claimed thread has no row"))
        // what retention judges age by: the database's clock, never the producer's timestamps (rule 1)
        val committedAt =
          if commit.checkpoint.isDefined || commit.events.nonEmpty || commit.metadata.isDefined then clockNow(c)
          else Instant.EPOCH
        commit.checkpoint.foreach { checkpoint =>
          writeCheckpoint(c, threadId, row, commit.retractTurn, committedAt, checkpoint)
          // an open queue entry whose attempt this is was admitted, whatever a later retraction removes (design 4.55)
          update(c, Sql.admitAttempt(t), threadId.value, checkpoint.runId)
        }
        appendWrites(c, threadId, commit.pendingWrites)
        // the registry's metadata (schema 2): empty is kept as none, so an emptied row can go
        commit.metadata.foreach { metadata =>
          update(
            c,
            Sql.setMetadata(t),
            Option.unless(metadata.isEmpty)(ujson.write(metadata.toJson)),
            committedAt,
            threadId.value
          )
        }
        // released before this commit's own records are applied
        if commit.checkpoint.isDefined then
          query(c, Sql.effectTasks(t), threadId.value)(rows =>
            (rows.getString(1), TaskId(rows.getString(2)), rows.getString(3))
          ).filter((_, task, lineage) => commit.releasesEffect(task, lineage)).foreach { (key, _, _) =>
            update(c, Sql.deleteEffect(t), threadId.value, key)
          }
        commit.effects.foreach { record =>
          update(
            c,
            Sql.upsertEffect(t),
            threadId.value,
            record.key.value,
            record.taskId.value,
            record.lineage,
            commit.token.value,
            ujson.write(EffectRecord.toJson(record), escapeUnicode = true)
          )
        }
        val stored = commit.events.zipWithIndex.map { (draft, i) =>
          val seq = row.nextSeq + i
          (
            seq,
            draft,
            upickle.default.write(EventRecord.committed(threadId.value, seq, commit.token, draft), escapeUnicode = true)
          )
        }
        if stored.nonEmpty then
          Using.resource(c.prepareStatement(Sql.insertEvent(t))) { insert =>
            stored.foreach { (seq, draft, json) =>
              bind(insert, threadId.value, seq, draft.checkpointId, committedAt, json)
              insert.addBatch()
            }
            insert.executeBatch(): Unit
          }
          update(c, Sql.setNextSeq(t), row.nextSeq + stored.size, threadId.value)
          notifyCommit(c, threadId)
        // the last applied commit, for a commit sent again (schema 9, #3262); a commit with no id clears it
        update(
          c,
          Sql.setLastCommit(t),
          commit.id.map(_.value),
          commit.id.map(_ => commit.token.value),
          commit.id.map(_ => row.nextSeq),
          commit.id.map(_ => stored.size.toLong),
          threadId.value
        )
        // handed back decoded from what was stored, as a later read would see them
        stored.map((_, _, json) => upickle.default.read[EventRecord](json))
    }
  }

  /** A commit's new checkpoint, inside its transaction: history, latest, pending writes cleared, its child place. */
  private def writeCheckpoint(
    c: Connection,
    threadId: ThreadId,
    row: Row,
    retract: Boolean,
    committedAt: Instant,
    checkpoint: Checkpoint
  ): Unit =
    val json = ujson.write(Checkpoint.toJson(checkpoint), escapeUnicode = true)
    // no checkpoint yet means a new thread under the id (a tombstone's, or none); a retraction below empties the
    // history but leaves the thread the same one
    val fresh = row.checkpointId.isEmpty
    // positions only grow, also across a retraction, so the history's order is its primary key's
    val position = query(c, Sql.nextPosition(t), threadId.value)(_.getLong(1)).head
    // a blocked turn is retracted back to the newest settled checkpoint, which stays
    if retract then
      update(
        c,
        Sql.retract(t),
        threadId.value,
        threadId.value,
        CheckpointStatus.Completed.toString,
        CheckpointStatus.Failed.toString
      )
    update(
      c,
      Sql.insertHistory(t),
      threadId.value,
      position,
      checkpoint.id,
      checkpoint.status.toString,
      committedAt,
      json,
      checkpoint.runId
    )
    update(
      c,
      Sql.setLatest(t),
      checkpoint.id,
      json,
      checkpoint.tenantId,
      checkpoint.snapshot.graphId,
      registryStatus(checkpoint),
      committedAt,
      threadId.value
    )
    update(c, Sql.deletePendingWrites(t), threadId.value)
    placeChild(c, threadId, row, checkpoint, fresh)

  /**
   * Records the parent `checkpoint`'s origin names: the thread keeps its place among that parent's children while the
   * parent stays the same, takes a new place under a new one (or as a new thread under the id), and has none as a
   * top-level thread. A new place is drawn from the store's sequence under a transaction-scoped advisory lock on the
   * parent, so places among one parent's children follow the order their commits land, and a reader paging them
   * never passes a place a commit still in flight will take. That lock is the last one the commit takes, so it adds
   * no deadlock.
   */
  private def placeChild(c: Connection, threadId: ThreadId, row: Row, checkpoint: Checkpoint, fresh: Boolean): Unit =
    val parent = checkpoint.origin.map(_.parent.value)
    if row.parent != parent || fresh then
      val order = parent.map { p =>
        query(c, Sql.lockChildren, PostgresSchema.lockName(config.schema) + ":children:" + p)(_ => ()): Unit
        query(c, Sql.nextChildOrder(t))(_.getLong(1)).head
      }
      update(c, Sql.setParent(t), parent, order, threadId.value)

  def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]] =
    reading("latest") { c =>
      val checkpoint = query(c, Sql.latest(t), threadId.value)(_.getString(1)).headOption
      val writes = checkpoint.fold(Vector.empty[String]) { _ =>
        query(c, Sql.pendingWrites(t), threadId.value)(_.getString(1))
      }
      Right(checkpoint.map(_ -> writes))
    }.flatMap {
      case None => Right(None)
      case Some((json, writes)) =>
        for
          checkpoint <- decodeCheckpoint("latest", json)
          decoded    <- decoding("latest", "pending write")(writes.map(upickle.default.read[PendingWrite](_)))
        yield Some(StoredCheckpoint(checkpoint, decoded))
    }

  /**
   * Read from the registry's columns, which follow the latest checkpoint, without decoding it. A thread whose
   * registry columns were never filled - its checkpoint's JSON had no status when schema 2 backfilled them - is read
   * through [[latest]], which reports why.
   */
  override def owner(threadId: ThreadId): Result[Option[ThreadOwner]] =
    reading("owner") { c =>
      Right(
        query(c, Sql.owner(t), threadId.value)(rows =>
          Option.when(rows.getBoolean(1))(
            ThreadOwner(Option(rows.getString(2)), Option(rows.getString(3)).map(ThreadId(_)))
          )
        ).headOption
      )
    }.flatMap {
      case None              => Right(None)
      case Some(Some(found)) => Right(Some(found))
      case Some(None)        => super.owner(threadId)
    }

  def effect(threadId: ThreadId, key: EffectKey): Result[Option[EffectRecord]] =
    reading("effect")(c => Right(query(c, Sql.effect(t), threadId.value, key.value)(_.getString(1)).headOption))
      .flatMap {
        case None => Right(None)
        case Some(json) =>
          decoding("effect", "effect record")(ujson.read(json)).flatMap { parsed =>
            EffectRecord
              .fromJson(parsed)
              .left
              .map(e => undecodable("effect", "effect record", e.message, None))
              .map(Some(_))
          }
      }

  def history(threadId: ThreadId, before: Option[String], limit: Int): Result[Vector[Checkpoint]] =
    reading("history") { c =>
      val from = before match
        case None     => Right(Long.MaxValue)
        case Some(id) => positionOf(c, threadId, id).toRight(GraphError.CheckpointNotFound(threadId.value, id))
      from.map { position =>
        if limit <= 0 then Vector.empty
        else query(c, Sql.historyPage(t), threadId.value, position, limit)(_.getString(1))
      }
    }.flatMap(rows => sequence(rows.map(decodeCheckpoint("history", _))))

  def checkpoint(threadId: ThreadId, checkpointId: String): Result[Option[Checkpoint]] =
    reading("checkpoint") { c =>
      Right(query(c, Sql.checkpointById(t), threadId.value, checkpointId)(_.getString(1)).headOption)
    }.flatMap {
      case None       => Right(None)
      case Some(json) => decodeCheckpoint("checkpoint", json).map(Some(_))
    }

  /**
   * Removes what `policy` does not keep, in one transaction holding the thread's row, so it sees and changes one
   * state of the thread; it takes no claim, as the contract says. Age is judged by the database's clock against the
   * time, by that clock, each checkpoint and event was committed - never the producer's `createdAt` or `timestamp`,
   * which a writer with a skewed clock would make too old or too young (rule 1).
   */
  def prune(threadId: ThreadId, policy: RetentionPolicy): Result[Unit] = writing("prune") { c =>
    lockRow(c, threadId).foreach(pruneStep(c, threadId, _, policy, Set.empty, None, Int.MaxValue))
    Right(())
  }

  override def pruneKeeping(
    threadId: ThreadId,
    policy: RetentionPolicy,
    keep: Set[RunId],
    token: FencingToken
  ): Result[Unit] =
    writing("prune") { c =>
      // fenced by the claim in the row lock's transaction, as a commit is (#3324)
      lockRow(c, threadId) match
        case Some(current) if !current.claim.exists(_.token == token.value) =>
          Left(stale(threadId, Some(current), token))
        case row =>
          row.foreach(pruneStep(c, threadId, _, policy, keep, None, Int.MaxValue))
          Right(())
    }

  /**
   * One step of [[prune]] of a thread whose row the caller's transaction holds locked, also keeping the newest
   * checkpoint each of `protectedRuns` committed (a sweep's protected thread, design 4.53). Events go first, then
   * checkpoints, so the floor a prune works towards can always be worked out again from what is stored - the
   * checkpoints it drops are still there until the events are gone (#3086): a step raises the events' floor towards
   * it by at most `limit` events, and once it is reached removes at most `limit` of the checkpoints the policy drops,
   * oldest first. `carried`, the plan an earlier step of the same call worked out, saves reading the history again:
   * the thread is planned once per call, and a later call plans it again from the rows. With `limit` `Int.MaxValue`
   * one step is the whole prune, as [[prune]] runs it.
   */
  private def pruneStep(
    c: Connection,
    threadId: ThreadId,
    current: Row,
    policy: RetentionPolicy,
    protectedRuns: Set[RunId],
    carried: Option[RetentionSweep.PrunePlan],
    limit: Int
  ): RetentionSweep.Step[RetentionSweep.PrunePlan] =
    val planned = carried.filter(_.firstSeq == current.firstSeq).getOrElse {
      val (dropped, floor) = plan(c, threadId, current, policy, protectedRuns)
      RetentionSweep.PrunePlan(current.firstSeq, floor, dropped)
    }
    val target = planned.floor
    val eventsDone =
      current.earliestSeq >= target || {
        val nth =
          if limit == Int.MaxValue then None
          else query(c, Sql.eventAtOffset(t), threadId.value, current.earliestSeq, limit)(_.getLong(1)).headOption
        val to = RetentionSweep.chunkFloor(current.earliestSeq, target, nth)
        update(c, Sql.deleteEventsBefore(t), threadId.value, to)
        update(c, Sql.setFloor(t), to, threadId.value)
        to >= target
      }
    if !eventsDone then RetentionSweep.Step.More(Some(planned))
    else
      // an open queue entry's evidence is read again in this transaction: an entry opened since the plan keeps its own
      val queued   = if carried.isEmpty then Set.empty[Long] else queueEvidence(c, threadId)
      val removing = planned.dropped.take(limit).filterNot(queued).map(java.lang.Long.valueOf).toArray
      if removing.nonEmpty then update(c, Sql.deleteHistoryAtAny(t), threadId.value, removing)
      val rest = planned.dropped.drop(limit)
      if rest.nonEmpty then RetentionSweep.Step.More(Some(planned.copy(dropped = rest)))
      else RetentionSweep.Step.Done

  private def queueEvidence(c: Connection, threadId: ThreadId): Set[Long] =
    query(c, Sql.queueEvidence(t), threadId.value)(_.getLong(1)).toSet

  /**
   * What `policy` prunes of the thread: the positions of the checkpoints it drops, oldest first, and the events' floor
   * it prunes to - worked out while those checkpoints are still stored.
   */
  private def plan(
    c: Connection,
    threadId: ThreadId,
    current: Row,
    policy: RetentionPolicy,
    protectedRuns: Set[RunId]
  ): (Vector[Long], Long) =
    val cutoff = policy.maxAge.map(age => clockNow(c).minusNanos(age.toNanos))
    // oldest first: (position, id, committed at, run)
    val history =
      query(c, Sql.historyAges(t), threadId.value)(rows =>
        (rows.getLong(1), rows.getString(2), instant(rows, 3), Option(rows.getString(4)).getOrElse(""))
      )
    val (kept, evidence) = RetentionSweep.kept(history, policy, cutoff, _._3, _._4, protectedRuns)
    // and an open queue entry's admission evidence (rule 4, design 4.55): the newest checkpoint each of its runs
    // committed, read in this transaction
    val queued        = queueEvidence(c, threadId)
    val keptPositions = (kept ++ evidence).map(_._1).toSet ++ queued
    val dropped       = history.filterNot(h => keptPositions(h._1)).map(_._1)
    // events are kept while their checkpoints are: from the oldest kept checkpoint's first event on
    val byCheckpoint =
      if kept.size == history.size then None
      else
        query(c, Sql.firstEventOf(t), threadId.value, kept.map(_._2).toArray)(rows =>
          Option(rows.getObject(1)).map(_ => rows.getLong(1))
        ).head
    val byAge = cutoff.map { cut =>
      query(c, Sql.firstEventSince(t), threadId.value, cut)(rows =>
        Option(rows.getObject(1)).map(_ => rows.getLong(1))
      ).head
        .getOrElse(current.nextSeq)
    }
    val bySize = policy.maxEvents.map(n => current.nextSeq - n)
    (dropped, (Vector(current.earliestSeq) ++ byCheckpoint ++ byAge ++ bySize).max.min(current.nextSeq))

  /**
   * One page of the sweep (design 4.53). The page's ids are read by the primary key, and the guard asked outside any
   * transaction. Then, if the policy reclaims, the page's old tombstones are reclaimed in one transaction under the
   * reclamation lock (taken exclusively, so no claim creates a row from the mark meanwhile), each row locked in id
   * order as every call locks rows - skipping a row another call holds, which is in use and so no tombstone to
   * reclaim, for a sweep holding the reclamation lock never waits on a live thread's commit while every claim of a new
   * id waits on it - and removed only if it is still only an old tombstone. Then the rest of the page is pruned in its
   * order, each thread in transactions of its own (#3086), each removing at most `RetentionSweep.ChunkRows`
   * checkpoints or events, so every transaction stays well within the call timeout however large a thread's backlog
   * is and the page always makes progress. A thread whose prune fails is logged and skipped, and the page still hands
   * back its cursor; once the call timeout has passed - after the page's first thread, which is always finished - the
   * page stops after the step in flight and hands back the last thread it finished, so the next call starts with the
   * one it stopped in. A step's work is never carried between calls: the events' floor is worked out again from the
   * rows that remain. Time is the database's.
   */
  def sweep(policy: SweepPolicy, after: Option[ThreadId], guard: SweepGuard): Result[SweepPage] =
    reading("sweep") { c =>
      Right(after match
        case None => query(c, Sql.sweepPage(t), policy.batchSize + 1)(rows => ThreadId(rows.getString(1)))
        case Some(id) =>
          query(c, Sql.sweepPageAfter(t), id.value, policy.batchSize + 1)(rows => ThreadId(rows.getString(1)))
      )
    }.flatMap { page =>
      val visited = page.take(policy.batchSize)
      // asked outside the store's transactions: the guard may read another store, such as a run queue
      guard.retained(visited).flatMap { protectedRuns =>
        // idle threads first, each claimed and deleted as any caller would (#3260); their tombstones are swept later
        policy.threadAge.foreach { age =>
          reading("sweep")(c => Right(clockNow(c).minusNanos(age.toNanos))).foreach { idleBefore =>
            visited.filterNot(protectedRuns.contains).foreach { thread =>
              // read again under the sweep's claim, so an update that landed before it keeps the thread
              val updated = () =>
                reading("sweep") { c =>
                  Right(
                    query(
                      c,
                      s"SELECT updated_at FROM ${t.threads} WHERE thread_id = ? AND updated_at IS NOT NULL",
                      thread.value
                    )(rows => instant(rows, 1)).headOption
                  )
                }
              RetentionSweep.removeIdle(this, thread, idleBefore, updated, protectedRuns): Unit
            }
          }
        }
        // in the page's own order, the database's: no id is compared in Scala, whose UTF-16 order is not the collation's
        val candidates = visited.filterNot(protectedRuns.contains)
        // one budget for the whole page, reclamation and pruning together (Codex, #3261): a chunk past it is left to
        // the next call, which starts from the cursor this one returns
        val deadline = System.nanoTime() + sweepBudget.toNanos
        // the tombstones reclaimed, and the first one the budget left for the next call
        val reclaimed: Result[(Set[ThreadId], Option[ThreadId])] = policy.tombstoneAge match
          case Some(age) if candidates.nonEmpty =>
            // the page's tombstones old enough, read without a lock (#3261): only they are locked, under the exclusive
            // reclamation lock, a few at a time, so a page never holds every live thread's row - or every new id's
            // first claim - for the length of one transaction; the DELETE checks every condition again
            reading("sweep") { c =>
              val cutoff = clockNow(c).minusNanos(age.toNanos)
              Right(
                query(c, Sql.tombstoneCandidates(t), candidates.map(_.value).toArray, cutoff)(r =>
                  ThreadId(r.getString(1))
                )
              )
            }.flatMap { tombstones =>
              val chunks = tombstones.grouped(ReclaimChunk).toVector
              chunks.zipWithIndex.foldLeft[Result[(Set[ThreadId], Option[ThreadId])]](Right(Set.empty -> None)) {
                case (done, (chunk, i)) =>
                  done.flatMap {
                    // the budget ran out: the rest of the page's tombstones wait for the next call
                    case (reclaimedSoFar, cut @ Some(_)) => Right(reclaimedSoFar -> cut)
                    case (reclaimedSoFar, None) if i > 0 && System.nanoTime() - deadline > 0 =>
                      Right(reclaimedSoFar -> chunk.headOption)
                    case (reclaimedSoFar, None) =>
                      writing("sweep") { c =>
                        query(c, Sql.lockReclamation, reclamationLock)(_ => ()): Unit
                        val cutoff = clockNow(c).minusNanos(age.toNanos)
                        val gone = chunk.flatMap { threadId =>
                          readRow(c, threadId, Sql.lockedRowIfFree(t)).flatMap { _ =>
                            query(c, Sql.reclaim(t), threadId.value, cutoff, cutoff)(_.getLong(1)).headOption
                              .map(threadId -> _)
                          }
                        }
                        // the long-term store's fence of a reclaimed thread goes with its row (#2453)
                        gone.foreach((threadId, _) => forgetStoreScope(c, threadId))
                        // readers of a reclaimed log are still refused: a new thread of the id starts past it
                        gone.map(_._2).maxOption.foreach(first => update(c, Sql.raiseReclaimed(t), first))
                        Right((reclaimedSoFar ++ gone.map(_._1)) -> None)
                      }
                  }
              }
            }
          case _ => Right(Set.empty -> None)
        reclaimed.flatMap { (gone, cut) =>
          // a page the budget cut short in its reclamation ends before its first tombstone left: pruned up to it
          // the page's prefix before that tombstone, in the database's order the page was read in: never a Scala
          // comparison of ids, whose UTF-16 order differs from the collation's (Codex)
          val visitedNow = cut.fold(visited)(first => visited.takeWhile(_ != first))
          // one row locked per transaction, so in the page's own order: its cursor is the last thread finished
          val pruned =
            if policy.retention == RetentionPolicy.keepAll then
              Right(RetentionSweep.Visited(visitedNow.size, 0, cutShort = cut.isDefined))
            else
              RetentionSweep.visit[RetentionSweep.PrunePlan](
                visitedNow,
                math.max(0L, deadline - System.nanoTime()).nanos,
                s"PostgresCheckpointer(${config.schema})",
                shut
              ) { (threadId, floor) =>
                if gone(threadId) then Right(RetentionSweep.Step.Done)
                else
                  writing("sweep") { c =>
                    Right(
                      lockRow(c, threadId)
                        .fold[RetentionSweep.Step[RetentionSweep.PrunePlan]](RetentionSweep.Step.Done) { row =>
                          val runs = protectedRuns.getOrElse(threadId, Set.empty)
                          pruneStep(c, threadId, row, policy.retention, runs, floor, RetentionSweep.ChunkRows)
                        }
                    )
                  }
              }
          pruned.map { v =>
            val next =
              if v.cutShort then v.cursor(visitedNow, policy.batchSize, after)
              else if cut.isDefined then visitedNow.lastOption.orElse(after)
              else v.cursor(page, policy.batchSize)
            SweepPage(v.examined, gone.size, next)
          }
        }
      }
    }

  /** The most tombstones one reclaiming transaction locks and deletes (#3261). */
  private val ReclaimChunk: Int = 50

  /** The key of the reclamation lock (see `Sql.lockReclamation`): one per schema. */
  private val reclamationLock = PostgresSchema.lockName(config.schema) + ":reclamation"

  def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
    reading("eventsAfter") { c =>
      val row = readRow(c, threadId, Sql.row(t))
      // an id with no row numbers from the reclamation mark (design 4.53)
      val first    = row.fold(query(c, Sql.reclaimedFirst(t))(_.getLong(1)).headOption.getOrElse(1L))(_.firstSeq)
      val earliest = row.fold(first)(_.earliestSeq)
      // a reader from the start reads the thread now under the id, from its first event
      if Checkpointer.deleted(afterSeq, first) then Left(GraphError.ThreadDeleted(threadId.value, afterSeq, first))
      else if math.max(afterSeq, first - 1) + 1 < earliest then
        Left(GraphError.ReplayUnavailable(threadId.value, earliest))
      else if limit <= 0 then Right(Vector.empty)
      else Right(query(c, Sql.eventsAfter(t), threadId.value, afterSeq, limit)(_.getString(1)))
    }.flatMap(rows => decoding("eventsAfter", "event")(rows.map(upickle.default.read[EventRecord](_))))

  def latestOfRuns(threadId: ThreadId, runIds: Set[RunId]): Result[Option[Checkpoint]] =
    if runIds.isEmpty then Right(None)
    else
      reading("latestOfRuns") { c =>
        query(c, Sql.latestOfRuns(t), runIds.toVector.map(_.value).toArray, threadId.value)(
          _.getString(1)
        ).headOption match
          case None       => Right(None)
          case Some(json) => decodeCheckpoint("latestOfRuns", json).map(Some(_))
      }

  /**
   * The store's run queue (design 4.55), in the same schema and over the same pool as its checkpoints: its open
   * entries learn of their thread's deletion in [[deleteThread]]'s own transaction, its leases expire by the same
   * database clock as claims, and [[prune]] keeps the newest checkpoint of every run an open entry recorded. Closing
   * the store closes it.
   */
  lazy val runQueue: org.llm4s.agent.service.RunQueue = new PostgresRunQueue(this)

  /**
   * The store's webhook outbox (#2447), in the same schema and over the same pool as [[runQueue]], whose closes write
   * its deliveries in their own transactions, so an entry never closes without its delivery. Dispatchers on every
   * machine take from it, skipping each other's deliveries; its leases expire by the same database clock as claims.
   * Closing the store closes it.
   */
  lazy val webhookOutbox: org.llm4s.agent.service.WebhookOutbox = new PostgresWebhookOutbox(this)

  /**
   * The store's schedules of scheduled runs and their firings (#2446, schema 14), in the same schema and over the same
   * pool as its run queue, judged by the same database clock. A claim is one conditional update of the schedule's row,
   * so of any number of claims of one fire time, from any number of instances, exactly one succeeds. Closing the store
   * closes it.
   */
  lazy val scheduleStore: org.llm4s.agent.service.ScheduleStore = new PostgresScheduleStore(this)

  /**
   * The store's long-term store (#2453), in the same schema and over the same pool as its checkpoints, so every
   * machine of an agent service shares `/memories/` files (`StoreFileBackend`) and whatever else it keeps by
   * `(Namespace, key)`. It passes `llm4s-agent-testkit`'s `LongTermStoreContract`, as `InMemoryLongTermStore` does:
   *
   *  - `modify` is one transaction, serialisable within its namespace across every instance (an advisory lock on the
   *    namespace), fenced by the newest claim token seen for the effect's thread, with `(effect, outcome)` recorded
   *    beside the write;
   *  - `limits` are checked in that transaction, counted as the in-memory store counts them; each instance enforces
   *    its own, so give every machine the same;
   *  - `StoreItem.updated` is the database's clock, and every call is bounded as the store's calls are;
   *  - `search` is the in-memory store's keyword match (case-insensitive, keys and string values); `semanticSearch`
   *    needs a `StoreIndex` (the overload below);
   *  - a key, or a namespace's tenant, holding NUL or an unpaired surrogate is refused: PostgreSQL text holds neither.
   *
   * '''Retention.''' Items belong to no thread: neither [[deleteThread]], [[prune]] nor [[sweep]] removes one, and
   * none expires by age. What the store keeps per thread goes with the thread: [[deleteThread]] removes the applied
   * keys of the thread's effects in its own transaction (nothing can replay them once the thread's effect records
   * are gone), and its fence goes when the thread's row does - at once for a thread that leaves no tombstone, else
   * when a [[sweep]] reclaims the tombstone.
   *
   * Closing the store closes it. A `change` passed to `modify` runs inside the transaction: it must not block.
   */
  def longTermStore(limits: StoreLimits = StoreLimits.default): LongTermStore = new PostgresLongTermStore(this, limits)

  /**
   * [[longTermStore]] with `LongTermStore.semanticSearch` over `index` (#2771): an item's vector is kept in the
   * store's schema (`checkpoint_store_vectors`, version 12) with the digest of the text it embeds and the model that
   * embedded it, shared by every machine, and deleted with its item. Give every machine the same index, as the same
   * limits. A search embeds, outside any transaction, the query and every item written since a search last reached it.
   */
  def longTermStore(limits: StoreLimits, index: StoreIndex): LongTermStore =
    new PostgresLongTermStore(this, limits, Some(index))

  // whether this thread is inside a `modify` change of this store's long-term store, which must not call back into it
  private val storeChange                        = new ThreadLocal[java.lang.Boolean]()
  private[postgres] def inStoreChange: Boolean   = storeChange.get() != null
  private[postgres] def enterStoreChange(): Unit = storeChange.set(java.lang.Boolean.TRUE)
  private[postgres] def leaveStoreChange(): Unit = storeChange.remove()

  /** Removes what the long-term store keeps for a thread whose row is gone: its fence and any applied key left. */
  private def forgetStoreScope(c: Connection, threadId: ThreadId): Unit =
    val scope = EffectKey.scopeOf(threadId)
    update(c, Sql.deleteStoreApplied(t), scope)
    update(c, Sql.deleteStoreFence(t), scope)

  /**
   * [[eventsAfter]], waiting for a commit when there is nothing to return yet (see `Checkpointer.awaitEventsAfter`). The
   * call registers its wait before it reads, so a commit that lands after the read wakes it; a wake reads the log
   * again and returns what it finds, or waits on for what is left of `timeout` if a notification brought nothing (a
   * hash collision, or a commit that stored nothing past `afterSeq`). It waits only on its own `timeout`, never on the
   * listening connection: while that is down, the call returns empty once `timeout` passes, and its caller's next call
   * reads again, so it polls. It returns within `timeout` plus the bound of each read it makes.
   */
  override def awaitEventsAfter(
    threadId: ThreadId,
    afterSeq: Long,
    limit: Int,
    timeout: FiniteDuration
  ): Result[Vector[EventRecord]] =
    Using.resource(notifier.register(threadId)) { waiter =>
      ChangeNotifier.readUntilWoken(threadId, waiter, timeout)(eventsAfter(threadId, afterSeq, limit))
    }

  /**
   * Whether this store's listening connection is up (#3098): while it is, a commit or close through any store over the
   * schema wakes this store's waits at once; while it is not - before the first wait, after the connection is lost,
   * or for good over a `DataSource` whose connections are not PostgreSQL JDBC connections - they poll. For a health
   * check or a gauge; the store logs each failure to listen at WARN.
   */
  def listening: Boolean = notifier.listening

  /** The listening connection's backend process id while it is up: for tests that kill it. */
  private[postgres] def listenerPid: Option[Int] = notifier.listenerPid

  /** How many listening connections this store has opened: one, unless one was lost. For tests. */
  private[postgres] def listenerConnections: Int = notifier.connectionsOpened

  /** The channel this store's commits notify and its listener listens on. */
  private[postgres] def channel: String = notifier.channel

  /** A waiter for the close of queue entry `entryId`, woken by [[notifyClosed]] in any store over the schema. */
  private[postgres] def closeWaiter(entryId: org.llm4s.agent.service.EntryId): ChangeNotifier.Waiter =
    notifier.register(entryId)

  /** Tells every store listening on the schema's channel that entry `entryId` closed, when this transaction commits. */
  private[postgres] def notifyClosed(c: Connection, entryId: org.llm4s.agent.service.EntryId): Unit =
    query(c, ChangeNotifier.NotifySql, notifier.channel, ChangeNotifier.payload(entryId))(_ => ()): Unit

  /** Tells every store listening on the schema's channel that `threadId` changed, when this transaction commits. */
  private def notifyCommit(c: Connection, threadId: ThreadId): Unit =
    query(c, ChangeNotifier.NotifySql, notifier.channel, ChangeNotifier.payload(threadId))(_ => ()): Unit

  def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] = writing("compactEvents") { c =>
    lockRow(c, threadId).foreach { current =>
      val floor = math.max(current.earliestSeq, math.min(beforeSeq, current.nextSeq))
      update(c, Sql.deleteEventsBefore(t), threadId.value, floor)
      update(c, Sql.setFloor(t), floor, threadId.value)
    }
    Right(())
  }

  def children(parent: ThreadId, after: Option[ThreadId], limit: Int): Result[Vector[ChildThread]] =
    reading("children") { c =>
      val from: Result[Long] = after match
        case None => Right(0L)
        case Some(cursor) =>
          query(c, Sql.childOrderOf(t), cursor.value, parent.value)(_.getLong(1)).headOption
            .toRight(ValidationError("after", s"'${cursor.value}' is not a known child of '${parent.value}'"))
      from.map { order =>
        // a tombstone keeps its place but is not listed
        if limit <= 0 then Vector.empty
        else query(c, Sql.childrenPage(t), parent.value, order, limit)(_.getString(1))
      }
    }.flatMap(rows => sequence(rows.map(decodeCheckpoint("children", _))).map(_.flatMap(ChildThread.of)))

  def threads(query: ThreadQuery): Result[ThreadPage] =
    reading("threads")(c => Right(registry(c, threadsStatement(t, query, clockNow(c)))))
      .flatMap(rows => summaries("threads", rows, query.limit))

  def incompleteThreads(
    tenantId: Option[TenantId],
    after: Option[ThreadCursor],
    limit: Int
  ): Result[ThreadPage] =
    ThreadQuery.checkLimit(limit).flatMap { limit =>
      reading("incompleteThreads")(c => Right(registry(c, incompleteStatement(t, tenantId, after, limit, clockNow(c)))))
        .flatMap(rows => summaries("incompleteThreads", rows, limit))
    }

  private def registry(c: Connection, statement: (String, Vector[Any])): Vector[RegistryRow] =
    query(c, statement._1, statement._2*) { rows =>
      RegistryRow(
        rows.getString(1),
        Option(rows.getString(2)),
        rows.getString(3),
        rows.getString(4),
        rows.getString(5),
        Option(rows.getString(6)),
        instant(rows, 7),
        rows.getBoolean(8)
      )
    }

  /**
   * Deletes the thread in one transaction, which first locks its row (and a `fence` thread's, in id order) and checks
   * that `token` is its current claim - so the check and the delete see one state of the thread. The row stays,
   * emptied, as a tombstone once the thread has numbered an event, so that a new thread of the id numbers on past it.
   */
  def deleteThread(
    threadId: ThreadId,
    token: FencingToken,
    fence: Option[(ThreadId, FencingToken)]
  ): Result[Unit] = writing("deleteThread")(c => deleting(c, threadId, token, fence))

  // under the thread's lock a submission to the run queue also takes: an entry is enqueued before this, or after the
  // delete (#3260)
  override def deleteIdle(threadId: ThreadId, token: FencingToken): Result[Boolean] =
    writing("deleteThread") { c =>
      query(
        c,
        "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
        s"llm4s.agent.queue:${t.quotedSchema}:thread:${threadId.value}"
      )(_ => ()): Unit
      val queued =
        query(c, s"SELECT 1 FROM ${t.queueEntries} WHERE thread_id = ? AND state = 'open' LIMIT 1", threadId.value)(_ =>
          ()
        ).nonEmpty
      if queued then Right(false) else deleting(c, threadId, token, None).map(_ => true)
    }

  override def effectRecords(threadId: ThreadId): Result[Vector[EffectRecord]] =
    reading("effectRecords") { c =>
      Right(
        query(c, s"SELECT record_json FROM ${t.effects} WHERE thread_id = ? ORDER BY effect_key", threadId.value)(
          _.getString(1)
        )
      )
    }.flatMap { rows =>
      sequence(rows.map { json =>
        decoding("effectRecords", "effect record")(ujson.read(json)).flatMap { parsed =>
          EffectRecord.fromJson(parsed).left.map(e => undecodable("effectRecords", "effect record", e.message, None))
        }
      })
    }

  /** In one transaction, under the thread's row lock and fenced by its claim: only the JSON of rows still stored changes (#3242). */
  override def rewrite(threadId: ThreadId, token: FencingToken, rewrite: StoredRewrite): Result[Unit] =
    writing("rewrite") { c =>
      val current = lockRow(c, threadId)
      val misfit =
        if !current.flatMap(_.claim).exists(_.token == token.value) then Some(stale(threadId, current, token))
        else if rewrite.pendingWrites.isEmpty then None
        else
          val stored = query(c, Sql.pendingWrites(t), threadId.value)(_.getString(1))
          decoding("rewrite", "pending write")(stored.map(upickle.default.read[PendingWrite](_))) match
            case Left(error)   => Some(error)
            case Right(writes) => rewrite.misfits(threadId, writes)
      misfit.toLeft(()).map { _ =>
        val latestId = current.flatMap(_.checkpointId)
        rewrite.checkpoints.foreach { checkpoint =>
          val json = ujson.write(Checkpoint.toJson(checkpoint), escapeUnicode = true)
          update(
            c,
            s"UPDATE ${t.history} SET checkpoint_json = ? WHERE thread_id = ? AND checkpoint_id = ?",
            json,
            threadId.value,
            checkpoint.id
          )
          if latestId.contains(checkpoint.id) then
            update(
              c,
              s"UPDATE ${t.threads} SET checkpoint_json = ? WHERE thread_id = ? AND checkpoint_id = ?",
              json,
              threadId.value,
              checkpoint.id
            )
        }
        rewrite.pendingWrites.foreach { writes =>
          val positions =
            query(c, s"SELECT position FROM ${t.pendingWrites} WHERE thread_id = ? ORDER BY position", threadId.value)(
              _.getLong(1)
            )
          positions.zip(writes).foreach { (position, write) =>
            update(
              c,
              s"UPDATE ${t.pendingWrites} SET write_json = ? WHERE thread_id = ? AND position = ?",
              upickle.default.write(write, escapeUnicode = true),
              threadId.value,
              position
            )
          }
        }
        rewrite.effects.foreach { record =>
          update(
            c,
            s"UPDATE ${t.effects} SET record_json = ? WHERE thread_id = ? AND effect_key = ?",
            ujson.write(EffectRecord.toJson(record), escapeUnicode = true),
            threadId.value,
            record.key.value
          )
        }
        rewrite.events.foreach { record =>
          update(
            c,
            s"UPDATE ${t.events} SET record_json = ? WHERE thread_id = ? AND seq = ?",
            upickle.default.write(record, escapeUnicode = true),
            threadId.value,
            record.seq
          )
        }
      }
    }

  private def deleting(
    c: Connection,
    threadId: ThreadId,
    token: FencingToken,
    fence: Option[(ThreadId, FencingToken)]
  ): Result[Unit] =
    val rows    = lockRows(c, threadId +: fence.map(_._1).toVector)
    val current = rows.get(threadId)
    val refused = Option
      .when(!current.flatMap(_.claim).exists(_.token == token.value))(stale(threadId, current, token))
      .orElse(fence.flatMap { (other, otherToken) =>
        val above = rows.get(other)
        Option.when(!above.flatMap(_.claim).exists(_.token == otherToken.value))(stale(other, above, otherToken))
      })
    refused match
      case Some(error) => Left(error)
      case None =>
        Vector(t.events, t.pendingWrites, t.history, t.effects).foreach { table =>
          update(c, s"DELETE FROM $table WHERE thread_id = ?", threadId.value)
        }
        // the thread's open queue entries learn of the delete in its own transaction (design 4.55), so none of them
        // runs on a new thread of the id, whatever the deleted thread numbered
        update(c, Sql.queueThreadDeleted(t), threadId.value)
        update(c, Sql.tombstone(t), clockNow(c), threadId.value)
        // the long-term store's applied keys of this thread go with the effect records that could replay them; its
        // fence stays with a tombstone, and goes with a row that leaves none (#2453)
        if updated(c, Sql.dropIfEmpty(t), threadId.value) > 0 then forgetStoreScope(c, threadId)
        else update(c, Sql.deleteStoreApplied(t), EffectKey.scopeOf(threadId))
        // a reader waiting inside the deleted log is told at once
        notifyCommit(c, threadId)
        Right(())

  /**
   * Closes the store, and its pool if it owns one. Later calls return a `ProcessingError`; closing again does nothing.
   * A claim this store granted stays in the database until it is released through another store or expires.
   */
  def close(): Unit =
    if !shut then
      shut = true
      notifier.close()
      if ownsDataSource then
        dataSource match
          case closeable: AutoCloseable => Try(closeable.close()): Unit
          case _                        => ()

  /** Whether [[close]] has been called. */
  def isClosed: Boolean = shut

  // ---- transactions ----

  /** `body` in one read-committed transaction that locks the rows it writes; see [[call]]. */
  private[postgres] def writing[A](operation: String)(body: Connection => Result[A]): Result[A] =
    call(operation, writeSetting)(body)

  /**
   * `body` - opening the store: reading and migrating its schema - in one transaction bounded by `migrationTimeout`
   * rather than `callTimeout` (#3089), on the server (its statement and lock timeouts, so the wait for another
   * instance's migration too) and the client (the watch, and the connection's network timeout).
   */
  private[postgres] def migrating[A](body: Connection => Result[A]): Result[A] =
    call("open", settings(config.migrationTimeout), config.migrationTimeout, migration = true)(body)

  /** `body` in one repeatable-read, read-only transaction, so what it reads is one snapshot; see [[call]]. */
  private[postgres] def reading[A](operation: String)(body: Connection => Result[A]): Result[A] =
    call(operation, s"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY; $transactionSetting")(body)

  /**
   * `body` in one transaction on a connection of its own from the pool, begun with `begin` (which bounds it on the
   * server), committed if it returns `Right` and rolled back otherwise. A [[Watch]] aborts the connection if the call
   * is still running after the call timeout. A connection whose call threw, or that was aborted, is discarded rather
   * than returned to the pool, so a socket an interrupt closed, or a cancel that may still be in flight, never reaches
   * another call.
   */
  private def call[A](
    operation: String,
    begin: String,
    timeout: FiniteDuration = callTimeout,
    migration: Boolean = false
  )(body: Connection => Result[A]): Result[A] =
    if shut then
      Left(GraphError.StoreClosed(PostgresSchema.description(config.schema), s"postgres-checkpointer.$operation"))
    else
      // a flag set before the call decides nothing here: on a virtual thread it would close the socket
      val flagged = Thread.interrupted()
      // set once the transaction's commit is sent: a failure from then on may have landed (#3262)
      var committing = false
      val result = Try(dataSource.getConnection()).toEither.left
        .map(e => unavailable(operation, describe(e)))
        .flatMap { c =>
          val watch = Watch.arm(c, timeout)
          // a migration's statements may outlast the pool's socket timeout: its connection waits as long as its bound
          val network = Option.when(migration)(Try(c.getNetworkTimeout).toOption).flatten
          if migration then
            Try(
              c.setNetworkTimeout(
                DirectExecutor,
                DurationRounding.ceilMillis(timeout * 2).min(Int.MaxValue.toLong).toInt
              )
            ): Unit
          val outcome = Try {
            c.setAutoCommit(false)
            Using.resource(RollbackUnlessCommitted(c)) { guard =>
              execute(c, begin)
              val result = body(c)
              if result.isRight then
                committing = true
                c.commit()
                guard.committed = true
              result
            }
          }
          val aborted  = !watch.disarm()
          val restored = network.forall(ms => Try(c.setNetworkTimeout(DirectExecutor, ms)).isSuccess)
          // back to the pool only as it came, after a call that went well; anything else is discarded, so a connection
          // whose reset or close fails is never left checked out
          val returned =
            !aborted && restored && outcome.isSuccess && Try(c.setAutoCommit(true)).isSuccess && Try(
              c.close()
            ).isSuccess
          if !returned then discard(c)
          outcome.toEither.left.map { e =>
            // a write that failed while its commit was in flight may have landed: its outcome is unknown (#3262)
            if committing && !migration && !begin.contains("READ ONLY") then
              GraphError.CommitOutcomeUnknown(
                PostgresSchema.description(config.schema),
                s"postgres-checkpointer.$operation",
                if aborted then timedOut(timeout) else describe(e)
              )
            else if aborted || transientState(e) then
              unavailable(operation, if aborted then timedOut(timeout) else describe(e))
            else if e.isInstanceOf[UnstorableText] then
              val unstorable = e.asInstanceOf[UnstorableText]
              ValidationError(
                s"postgres-checkpointer.$operation",
                s"parameter ${unstorable.index} ${unstorable.problem}"
              )
            else if newerSchema(e).isDefined then
              GraphError.UnsupportedStoreSchema(
                PostgresSchema.description(config.schema),
                newerSchema(e).get,
                PostgresSchema.Current
              )
            else failure(operation, describe(e), Some(e))
          }.flatten
        }
      val interrupted = Thread.currentThread().isInterrupted
      if flagged || interrupted then Thread.currentThread().interrupt()
      // an interrupt that landed during the call is why it failed: a failure of the call itself - however it was
      // classified, a broken socket's StoreUnavailable included - is the caller's cancel (Codex, #3264), but a write
      // whose commit was in flight may still have landed, and a refusal the store decided (a stale claim, say) stands
      if interrupted && !flagged then
        result.left.map {
          case cancelled: CancelledError                => cancelled
          case unknown: GraphError.CommitOutcomeUnknown => unknown
          case failed: ProcessingError        => CancelledError(s"postgres-checkpointer.$operation", failed.cause)
          case _: GraphError.StoreUnavailable => CancelledError(s"postgres-checkpointer.$operation", None)
          case other                          => other
        }
      else result

  /** Takes `c` out of the pool for good: evicted from a HikariCP pool, aborted otherwise. */
  private def discard(c: Connection): Unit =
    dataSource match
      case hikari: HikariDataSource => Try(hikari.evictConnection(c)): Unit
      case _ =>
        Try(c.abort(DirectExecutor)): Unit
        Try(c.close()): Unit

  // ---- rows ----

  private[postgres] def clockNow(c: Connection): Instant = query(c, s"SELECT $clockSql")(instant(_, 1)).head

  private def readRow(c: Connection, threadId: ThreadId, sql: String): Option[Row] =
    query(c, sql, threadId.value) { rows =>
      val token = rows.getLong(6)
      val claim = Option.when(!rows.wasNull()) {
        Claim(
          rows.getString(5),
          Option(rows.getString(8)),
          token,
          instant(rows, 7),
          Option(rows.getString(10)),
          Option(rows.getString(11))
        )
      }
      Row(
        Option(rows.getString(1)),
        rows.getLong(2),
        rows.getLong(3),
        rows.getLong(4),
        claim,
        Option(rows.getString(9))
      )
    }.headOption

  /** The thread's row, locked for the rest of the transaction; `None` if it has none. */
  private def lockRow(c: Connection, threadId: ThreadId): Option[Row] = readRow(c, threadId, Sql.lockedRow(t))

  /** The rows of `threadIds`, each locked, in the order of their ids - the one order every call locks rows in. */
  private def lockRows(c: Connection, threadIds: Vector[ThreadId]): Map[ThreadId, Row] =
    threadIds.distinct.sortBy(_.value).flatMap(id => lockRow(c, id).map(id -> _)).toMap

  /**
   * The thread's row, created if it has none, and locked. A row a concurrent call deletes (an emptied thread's, or a
   * tombstone a sweep reclaims) while this one waits for its lock is gone once the lock is granted: the insert is
   * tried again. A row is created only under the reclamation lock, shared, so it numbers from a reclamation mark no
   * sweep in flight is raising (design 4.53); a row that exists is locked without it.
   */
  private def lockOrCreate(c: Connection, threadId: ThreadId): Row =
    lockRow(c, threadId).getOrElse {
      query(c, Sql.shareReclamation, reclamationLock)(_ => ()): Unit
      Iterator
        .continually {
          update(c, Sql.ensureRow(t), threadId.value)
          lockRow(c, threadId)
        }
        .take(8)
        .collectFirst { case Some(row) => row }
        .getOrElse(throw new IllegalStateException(s"thread ${threadId.value}'s row kept vanishing while being locked"))
    }

  private def setClaim(c: Connection, threadId: ThreadId, claim: Option[Claim]): Unit =
    update(
      c,
      Sql.setClaim(t),
      claim.map(_.holder),
      claim.map(_.token),
      claim.map(_.expiresAt),
      claim.flatMap(_.tenant),
      claim.flatMap(_.requestId),
      claim.flatMap(_.takenOverFrom),
      threadId.value
    )

  private def positionOf(c: Connection, threadId: ThreadId, id: String): Option[Long] =
    query(c, Sql.positionById(t), threadId.value, id)(_.getLong(1)).headOption

  /** The next fencing token for the whole schema; drawn only while the thread's row is locked. */
  private def nextToken(c: Connection): Long = query(c, Sql.nextToken(t))(_.getLong(1)).head

  private def appendWrites(c: Connection, threadId: ThreadId, writes: Vector[PendingWrite]): Unit =
    if writes.nonEmpty then
      val first = query(c, Sql.nextWritePosition(t), threadId.value)(_.getLong(1)).head
      Using.resource(c.prepareStatement(Sql.insertWrite(t))) { insert =>
        writes.zipWithIndex.foreach { (write, i) =>
          bind(
            insert,
            threadId.value,
            first + i,
            write.checkpointId,
            upickle.default.write(write, escapeUnicode = true)
          )
          insert.addBatch()
        }
        insert.executeBatch(): Unit
      }

  /** A stored checkpoint decoded: a format this build cannot read is the contract's refusal, anything else a bad row. */
  private def decodeCheckpoint(operation: String, json: String): Result[Checkpoint] =
    decoding(operation, "checkpoint")(ujson.read(json)).flatMap { parsed =>
      Checkpoint.fromJson(parsed).left.map {
        case refusal: GraphError => refusal
        case other               => undecodable(operation, "checkpoint", other.message, None)
      }
    }

object PostgresCheckpointer:

  /**
   * Opens the store over a HikariCP pool of its own to `jdbcUrl` (`jdbc:postgresql://host:port/database`), sized and
   * timed out by `config`, and brings its schema to the current version (see [[create]]). The pool is closed with the
   * store. The driver's socket timeout is set past the call timeout, as a last resort behind the store's own bound.
   */
  def open(
    jdbcUrl: String,
    user: String,
    password: Secret,
    config: PostgresCheckpointerConfig = PostgresCheckpointerConfig.default
  ): Result[PostgresCheckpointer] =
    given ErrorContext = ErrorContext(config.schema)
    Try {
      val hikari = new HikariConfig()
      hikari.setJdbcUrl(jdbcUrl)
      hikari.setUsername(user)
      hikari.setPassword(password.reveal)
      hikari.setMaximumPoolSize(config.maxPoolSize)
      hikari.setConnectionTimeout(DurationRounding.ceilMillis(config.connectionTimeout))
      hikari.setPoolName(s"llm4s-checkpointer-${config.schema}")
      hikari.addDataSourceProperty("socketTimeout", socketTimeoutSeconds(config.callTimeout).toString)
      hikari.addDataSourceProperty("tcpKeepAlive", "true")
      hikari.addDataSourceProperty("ApplicationName", "llm4s-agent-checkpoint-postgres")
      hikari.addDataSourceProperty(PgErrors.DetailProperty, "false")
      new HikariDataSource(hikari)
    }.toEither.left
      .map(e => failure("open", describe(e), Some(e)))
      .flatMap(pool => create(pool, ownsDataSource = true, config))

  /**
   * The store over `dataSource`, a pool the caller already has, closed with the store only if `ownsDataSource`. The
   * schema `config` names is created if it is missing and brought to the current version in one transaction, under a
   * transaction-scoped advisory lock, so any number of instances may start at once. A schema that a newer build
   * migrated is refused with `GraphError.UnsupportedStoreSchema`, changing nothing; a database that cannot be reached
   * is a `ProcessingError`. Either way an owned `dataSource` is closed.
   *
   * The pool's own connection timeout takes `config.connectionTimeout`'s place in the store's bound, and its driver
   * should set a socket timeout; the call timeout is the store's.
   */
  def create(
    dataSource: DataSource,
    ownsDataSource: Boolean,
    config: PostgresCheckpointerConfig = PostgresCheckpointerConfig.default
  ): Result[PostgresCheckpointer] = createWith(dataSource, ownsDataSource, config, ServerClock)

  /** The `ApplicationName` of a store's listening connection, as `pg_stat_activity` shows it. */
  private[postgres] val ListenerApplicationName: String = "llm4s-agent-checkpoint-postgres-listener"

  /**
   * How a store opens its listening connection: outside the pool where the pool says how to connect (a HikariCP pool
   * with a JDBC URL, as [[open]] builds), bounded by the store's connection and call timeouts; otherwise from
   * `dataSource`, holding one of its connections for as long as the store listens.
   */
  private[postgres] def listenerConnection(
    dataSource: DataSource,
    config: PostgresCheckpointerConfig
  ): () => Connection =
    dataSource match
      case hikari: HikariDataSource if hikari.getJdbcUrl != null =>
        () => DriverManager.getConnection(hikari.getJdbcUrl, listenerProperties(hikari, config))
      case other => () => other.getConnection()

  /**
   * The driver properties of a listening connection opened outside `hikari`: the pool's own driver properties and
   * credentials, with the store's connection and call timeouts and the listener's `ApplicationName`.
   */
  private[postgres] def listenerProperties(
    hikari: HikariDataSource,
    config: PostgresCheckpointerConfig
  ): java.util.Properties =
    val properties = new java.util.Properties()
    properties.putAll(hikari.getDataSourceProperties)
    Option(hikari.getUsername).foreach(properties.setProperty("user", _))
    Option(hikari.getPassword).foreach(properties.setProperty("password", _))
    dedicated(properties, config, ListenerApplicationName)

  /**
   * `properties` with what a dedicated connection, one outside a pool, needs: the store's connection and call timeouts,
   * and the `ApplicationName` it is shown as.
   */
  private[postgres] def dedicated(
    properties: java.util.Properties,
    config: PostgresCheckpointerConfig,
    applicationName: String
  ): java.util.Properties =
    // whole seconds, rounded up: the driver reads 0 as no timeout
    val connectSeconds = math.max(1L, (config.connectionTimeout.toMillis + 999) / 1000)
    properties.setProperty("connectTimeout", connectSeconds.toString)
    properties.setProperty("loginTimeout", connectSeconds.toString)
    properties.setProperty("socketTimeout", socketTimeoutSeconds(config.callTimeout).toString)
    properties.setProperty("tcpKeepAlive", "true")
    properties.setProperty("ApplicationName", applicationName)
    properties

  /** The database server's clock, read once a call holds its locks. */
  private[postgres] val ServerClock: String = "clock_timestamp()"

  /**
   * [[create]] judging time by `clockSql`, an SQL expression of type `timestamptz` evaluated in the database: the
   * server's clock outside tests; a test reads a clock it moves from a table, so claims expire without real waiting.
   */
  private[postgres] def createWith(
    dataSource: DataSource,
    ownsDataSource: Boolean,
    config: PostgresCheckpointerConfig,
    clockSql: String
  ): Result[PostgresCheckpointer] =
    val store    = new PostgresCheckpointer(dataSource, ownsDataSource, config, clockSql)
    val migrated = store.migrating(c => PostgresSchema.migrate(c, config.schema))
    migrated match
      case Right(_) => Right(store)
      case Left(error) =>
        store.close()
        Left(error)

  // ---- rows ----

  /**
   * A stored claim; `tenant` is the tenant it was requested for, `None` for a claim of no tenant. `requestId` is the id
   * of the request granted it and `takenOverFrom` the holder its grant named (schema 10, #3338), for a claim sent again.
   */
  final private case class Claim(
    holder: String,
    tenant: Option[String],
    token: Long,
    expiresAt: Instant,
    requestId: Option[String] = None,
    takenOverFrom: Option[String] = None
  )

  final private case class Row(
    checkpointId: Option[String],
    nextSeq: Long,
    earliestSeq: Long,
    firstSeq: Long,
    claim: Option[Claim],
    parent: Option[String]
  )

  // the replaced claim's holder is named only to a claim of its own tenant
  private def granted(threadId: ThreadId, claim: Claim, replaced: Option[Claim] = None): RunClaim =
    RunClaim(
      threadId,
      RunId(claim.holder),
      claim.tenant.map(TenantId(_)),
      FencingToken(claim.token),
      claim.expiresAt,
      replaced.filter(_.tenant == claim.tenant).map(r => RunId(r.holder))
    )

  private def stale(threadId: ThreadId, current: Option[Row], token: FencingToken): GraphError =
    GraphError.StaleClaim(threadId.value, token, current.flatMap(_.claim).map(c => FencingToken(c.token)))

  /** PostgreSQL keeps microseconds: an instant the store hands back is one it can store exactly. */
  private[postgres] def micros(at: Instant): Instant = at.truncatedTo(ChronoUnit.MICROS)

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))

  // ---- the thread registry (schema 2) ----

  /** The status the registry stores for a thread whose latest checkpoint is `checkpoint`: `Deleted` once deleting. */
  private def registryStatus(checkpoint: Checkpoint): String =
    if checkpoint.deleting then ThreadStatus.Deleted.toString else checkpoint.status.toString

  /**
   * The registry's key for a tenant (`tenant_key`, a column the database generates from `tenant_id`): `=` and the
   * tenant, or empty for none, so that no tenant is NULL in the indexes - PostgreSQL orders an index scan by the
   * columns after one compared by equality, but not after one tested with `IS NULL`.
   */
  /** The earliest and latest instants a `timestamptz` holds, well inside its range: what a bound is clamped to. */
  private val EarliestBound: Instant = java.time.LocalDate.of(-4712, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant
  private val LatestBound: Instant   = java.time.LocalDate.of(294275, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant

  /** `at`, clamped to what a `timestamptz` holds (#3264): for a query's bound, never a stored time. */
  private[postgres] def clamped(at: Instant): Instant =
    if at.isBefore(EarliestBound) then EarliestBound else if at.isAfter(LatestBound) then LatestBound else at

  private[postgres] def tenantKey(tenantId: Option[TenantId]): String = tenantId.fold("")(t => "=" + t.value)

  /** The statement and parameters of a page of `query`, its claims judged at `now`, the database's clock. */
  private[postgres] def threadsStatement(
    t: PostgresSchema.Tables,
    query: ThreadQuery,
    now: Instant
  ): (String, Vector[Any]) =
    registryStatement(t, query.tenantId, newestFirst = !query.oldestFirst, query.after, query.limit, now) { where =>
      query.status.foreach(statusFilter(where, _, now))
      query.agent.foreach(agent => where.add("graph_id = ?", agent))
      // an instant past what a timestamptz holds (Instant.MIN or MAX) is clamped, never thrown (#3264)
      query.updatedSince.foreach(since => where.add("updated_at >= ?", PostgresCheckpointer.clamped(since)))
      query.updatedBefore.foreach(before => where.add("updated_at < ?", PostgresCheckpointer.clamped(before)))
      // containment, through the GIN index on the metadata
      if !query.metadata.isEmpty then where.add("metadata @> CAST(? AS jsonb)", ujson.write(query.metadata.toJson))
    }

  /** The statement and parameters of a page of `tenantId`'s incomplete threads, their claims judged at `now`. */
  private[postgres] def incompleteStatement(
    t: PostgresSchema.Tables,
    tenantId: Option[TenantId],
    after: Option[ThreadCursor],
    limit: Int,
    now: Instant
  ): (String, Vector[Any]) =
    registryStatement(t, tenantId, newestFirst = false, after, limit, now)(statusFilter(_, ThreadStatus.Idle, now))

  /**
   * One page of the registry, and one row more to tell whether another follows: the root threads of `tenantId` with a
   * checkpoint, past `after` in the page's order, narrowed by the conditions `filters` adds, through the registry's
   * partial indexes. Each row says whether a live claim holds its thread at `now`.
   */
  private def registryStatement(
    t: PostgresSchema.Tables,
    tenantId: Option[TenantId],
    newestFirst: Boolean,
    after: Option[ThreadCursor],
    limit: Int,
    now: Instant
  )(filters: Conditions => Unit): (String, Vector[Any]) =
    val where = Conditions()
    // the partial indexes' own predicate, so every one of them serves the statement
    where.add(Sql.Registered)
    where.add("tenant_key = ?", tenantKey(tenantId))
    filters(where)
    after.foreach { cursor =>
      val direction = if newestFirst then "<" else ">"
      where.add(s"""(updated_at, thread_id COLLATE "C") $direction (?, ?)""", cursor.updatedAt, cursor.threadId.value)
    }
    Sql.registryPage(t, where.sql, newestFirst) -> ((now +: where.params) :+ (limit + 1))

  /**
   * The condition a status filter adds: the stored status (`Deleted` while a cascade delete is under way) and whether
   * a live claim holds the thread at `now`, as `ThreadStatus.of` decides.
   */
  private def statusFilter(where: Conditions, status: ThreadStatus, now: Instant): Unit =
    val unclaimed = "(claim_expires_at IS NULL OR claim_expires_at <= ?)"
    status match
      case ThreadStatus.Deleted => where.add("thread_status = ?", ThreadStatus.Deleted.toString)
      case ThreadStatus.Running =>
        // through the partial index of claimed threads
        where.add("claim_expires_at IS NOT NULL")
        where.add(s"thread_status <> ? AND ${Sql.LiveClaim}", ThreadStatus.Deleted.toString, now)
      case ThreadStatus.Idle => where.add(s"thread_status = ? AND $unclaimed", CheckpointStatus.Running.toString, now)
      case other             => where.add(s"thread_status = ? AND $unclaimed", other.toString, now)

  /** A `WHERE` clause built a condition at a time, with its parameters in order. */
  final private class Conditions:
    private val clauses = Vector.newBuilder[String]
    private val values  = Vector.newBuilder[Any]
    def add(clause: String, params: Any*): Unit =
      clauses += clause
      values ++= params
    def sql: String         = clauses.result().mkString(" AND ")
    def params: Vector[Any] = values.result()

  /** A registry row as read: `claimed`, whether a live claim held the thread by the database's clock when read. */
  final private case class RegistryRow(
    threadId: String,
    tenant: Option[String],
    graphId: String,
    status: String,
    checkpointId: String,
    metadata: Option[String],
    updatedAt: Instant,
    claimed: Boolean
  )

  /** The page `rows` hold, decoded; a row that does not decode is a `ProcessingError` naming the operation. */
  private def summaries(operation: String, rows: Vector[RegistryRow], limit: Int)(using
    ErrorContext
  ): Result[ThreadPage] =
    sequence(rows.map { row =>
      for
        metadata <- row.metadata.fold[Result[ThreadMetadata]](Right(ThreadMetadata.empty)) { json =>
          decoding(operation, "thread metadata")(ujson.read(json)).flatMap(
            ThreadMetadata.fromJson(_).left.map(e => undecodable(operation, "thread metadata", e.message, None))
          )
        }
        status <- decoding(operation, "thread status") {
          if row.status == ThreadStatus.Deleted.toString then ThreadStatus.Deleted
          else ThreadStatus.of(CheckpointStatus.valueOf(row.status), deleting = false, row.claimed)
        }
      yield ThreadSummary(
        ThreadId(row.threadId),
        row.tenant.map(TenantId(_)),
        row.graphId,
        status,
        row.checkpointId,
        metadata,
        row.updatedAt
      )
    }).map(ThreadPage.of(_, limit))

  // ---- errors ----

  final private[postgres] case class ErrorContext(schema: String)

  private def failure(operation: String, message: String, cause: Option[Throwable])(using
    context: ErrorContext
  ): LLMError =
    ProcessingError(
      s"postgres-checkpointer.$operation",
      s"$message (${PostgresSchema.description(context.schema)})",
      cause.map(PgErrors.withoutRow)
    )

  private def undecodable(
    operation: String,
    what: String,
    problem: String,
    @scala.annotation.unused cause: Option[Throwable]
  )(using context: ErrorContext): LLMError =
    // a row that does not decode is not a failure to retry (#3264)
    GraphError.StoreCorrupt(
      PostgresSchema.description(context.schema),
      s"postgres-checkpointer.$operation",
      what,
      problem
    )

  /** A call that could not be answered now, changing nothing (#3264): the database unreachable, or a bound reached. */
  private def unavailable(operation: String, detail: String)(using context: ErrorContext): LLMError =
    GraphError.StoreUnavailable(PostgresSchema.description(context.schema), s"postgres-checkpointer.$operation", detail)

  /**
   * Whether `e` is a failure the database reports as passing: a timeout it enforced (57014, 55P03, 25P03), a lost or
   * refused connection (class 08), or a server shutting down (57P01-57P03) - the call changed nothing.
   */
  private def transientState(e: Throwable): Boolean = sqlState(e).exists { state =>
    state.startsWith("08") || Set("57014", "55P03", "25P03", "57P01", "57P02", "57P03")(state)
  }

  private[postgres] def decoding[A](operation: String, what: String)(body: => A)(using ErrorContext): Result[A] =
    Try(body).toEither.left.map(e =>
      undecodable(operation, what, Option(Redaction.scrubKnown(e.getMessage)).getOrElse(e.getClass.getName), Some(e))
    )

  private[postgres] def timedOut(callTimeout: FiniteDuration): String =
    s"the call did not finish within its call timeout ($callTimeout), so its connection was discarded"

  /** What went wrong, from an exception: a timeout the server enforced is named as one. */
  private[postgres] def describe(e: Throwable): String =
    val message = PgErrors.message(e)
    sqlState(e) match
      case Some("57014") => s"the call reached its call timeout on the server: $message"
      case Some("55P03") => s"the call waited its whole call timeout for a lock another connection holds: $message"
      case Some("25P03") => s"the transaction sat idle past its call timeout: $message"
      case _             => message

  private def sqlState(e: Throwable): Option[String] =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(8).collectFirst {
      case sql: SQLException if sql.getSQLState != null => sql.getSQLState
    }

  // ---- bounds ----

  /**
   * The settings that bound one transaction on the server: a statement, a lock wait and an idle transaction may each
   * last `callTimeout` at most. Set with `SET LOCAL`, so they end with the transaction and never leak into the pool.
   */
  private[postgres] def settings(callTimeout: FiniteDuration): String =
    val millis = DurationRounding.ceilMillis(callTimeout)
    Vector("statement_timeout", "lock_timeout", "idle_in_transaction_session_timeout")
      .map(name => s"SET LOCAL $name = $millis")
      .mkString("; ")

  /** A bound text this store refuses to send, and why (#3097): see `StorableText`. */
  final private[postgres] case class UnstorableText(index: Int, problem: String)
      extends RuntimeException(s"parameter $index $problem", null, false, false)

  /** The SQLSTATE [[schemaGuard]] raises for a schema newer than this build's. */
  private[postgres] val NewerSchemaState: String = "LL4S1"

  /**
   * A statement that fails with [[NewerSchemaState]], naming the version, when the schema of `t` is newer than this
   * build's: a single-row read of the version table, run as a write's transaction begins (#3090). It first takes the
   * schema's advisory lock shared, held to the write's end: a migration holds it exclusively, so a write never reads
   * the version while a migration is in flight and then writes after it commits.
   */
  private[postgres] def schemaGuard(t: PostgresSchema.Tables): String =
    s"""DO $$llm4s$$ DECLARE found integer; BEGIN
       |  PERFORM pg_advisory_xact_lock_shared(hashtextextended('${PostgresSchema.lockName(t.schema)}', 0));
       |  SELECT COALESCE(MAX(version), 0) INTO found FROM ${t.version};
       |  IF found > ${PostgresSchema.Current} THEN
       |    RAISE EXCEPTION 'llm4s checkpoint schema version %', found USING ERRCODE = '$NewerSchemaState';
       |  END IF;
       |END $$llm4s$$""".stripMargin

  /** The newer schema version [[schemaGuard]] found, if `e` (or a cause) is its failure. */
  private[postgres] def newerSchema(e: Throwable): Option[Int] =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(8)
      .collectFirst { case sql: java.sql.SQLException if sql.getSQLState == NewerSchemaState => sql }
      .flatMap(sql => "version (\\d+)".r.findFirstMatchIn(Option(sql.getMessage).getOrElse("")).map(_.group(1).toInt))

  /** The driver's socket timeout for an owned pool: whole seconds, past twice the call timeout. */
  private[postgres] def socketTimeoutSeconds(callTimeout: FiniteDuration): Long =
    math.max(1L, (callTimeout * 2).toSeconds + 1)

  private object DirectExecutor extends Executor:
    def execute(command: Runnable): Unit = command.run()

  /** One daemon thread, for every store in the JVM, that aborts the connections of calls past their timeout. */
  private lazy val watchdog: ScheduledThreadPoolExecutor =
    val count = new AtomicInteger()
    val factory: ThreadFactory = runnable =>
      val thread = new Thread(runnable, s"llm4s-postgres-checkpointer-watchdog-${count.incrementAndGet()}")
      thread.setDaemon(true)
      thread
    val executor = new ScheduledThreadPoolExecutor(1, factory)
    executor.setRemoveOnCancelPolicy(true)
    executor

  /**
   * A call's client-side bound: unless [[disarm]]ed first, it aborts the call's connection once `timeout` has passed,
   * closing its socket, so a call whose server or network stalls fails at the bound rather than at the socket timeout.
   */
  final private[postgres] class Watch private (connection: Connection):
    private val state = new java.util.concurrent.atomic.AtomicInteger(0) // 0 armed, 1 disarmed, 2 fired
    @volatile private var task: Option[ScheduledFuture[?]] = None

    private def fire(): Unit =
      if state.compareAndSet(0, 2) then Try(connection.abort(DirectExecutor)): Unit

    /**
     * Stops the watch and takes its task off the watchdog's queue, so a finished call holds neither its connection
     * nor a queued task until its timeout; `false` if it had already fired and aborted the connection.
     */
    def disarm(): Boolean =
      val stopped = state.compareAndSet(0, 1) || state.get == 1
      task.foreach(_.cancel(false))
      stopped

  private[postgres] object Watch:
    def arm(connection: Connection, timeout: FiniteDuration): Watch =
      val watch = new Watch(connection)
      watch.task = Some(watchdog.schedule((() => watch.fire()): Runnable, timeout.toNanos, TimeUnit.NANOSECONDS))
      watch

    /** How many watches are queued, armed or not: what a finished call must not leave behind. */
    private[postgres] def queued: Int = watchdog.getQueue.size

  // ---- JDBC ----

  private[postgres] def instant(rows: ResultSet, index: Int): Instant =
    rows.getObject(index, classOf[OffsetDateTime]).toInstant

  private def bind(statement: PreparedStatement, params: Any*): Unit =
    params.zipWithIndex.foreach { (param, i) =>
      param match
        case None        => statement.setObject(i + 1, null)
        case Some(value) => bind1(statement, i + 1, value)
        case value       => bind1(statement, i + 1, value)
    }

  private def bind1(statement: PreparedStatement, index: Int, value: Any): Unit = value match
    // text the server would refuse (NUL) or the driver would change (an unpaired surrogate) is never sent (#3097)
    case s: String if StorableText.problem(s).isDefined => throw UnstorableText(index, StorableText.problem(s).get)
    case s: String                                      => statement.setString(index, s)
    case l: Long                                        => statement.setLong(index, l)
    case i: Int                                         => statement.setInt(index, i)
    case at: Instant => statement.setObject(index, OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
    case a: Array[String] =>
      statement.setArray(index, statement.getConnection.createArrayOf("text", a.map(s => s: AnyRef)))
    case a: Array[java.lang.Long] =>
      statement.setArray(index, statement.getConnection.createArrayOf("bigint", a.map(l => l: AnyRef)))
    case other => statement.setObject(index, other)

  private[postgres] def update(c: Connection, sql: String, params: Any*): Unit = updated(c, sql, params*): Unit

  /** [[update]], answering how many rows it changed. */
  private[postgres] def updated(c: Connection, sql: String, params: Any*): Int =
    Using.resource(c.prepareStatement(sql)) { statement =>
      bind(statement, params*)
      statement.executeUpdate()
    }

  private[postgres] def query[A](c: Connection, sql: String, params: Any*)(read: ResultSet => A): Vector[A] =
    Using.resource(c.prepareStatement(sql)) { statement =>
      bind(statement, params*)
      Using.resource(statement.executeQuery()) { rows =>
        Iterator.continually(rows).takeWhile(_.next()).map(read).toVector
      }
    }

  private def execute(c: Connection, sql: String): Unit =
    Using.resource(c.createStatement())(_.execute(sql): Unit)

  final private class RollbackUnlessCommitted(c: Connection) extends AutoCloseable:
    var committed = false
    def close(): Unit =
      if !committed then Try(c.rollback()): Unit
