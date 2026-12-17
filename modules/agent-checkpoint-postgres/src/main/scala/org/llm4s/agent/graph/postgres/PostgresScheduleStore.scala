package org.llm4s.agent.graph.postgres

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.types.Result

import java.sql.{ Connection, ResultSet }
import java.time.{ Instant, OffsetDateTime }
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * The [[org.llm4s.agent.service.ScheduleStore ScheduleStore]] of a [[PostgresCheckpointer]]
 * (`PostgresCheckpointer.scheduleStore`, #2446): schedules, their firings and the tombstones of deleted schedules' last
 * revisions in the store's schema (version 14), each call one transaction on a pooled connection, bounded as the
 * store's calls are. Every time is the database's clock - the one claims and leases expire by - never a host's.
 *
 * Concurrency, across every instance over the schema:
 *
 *  - '''claim''' is one conditional `UPDATE` of the schedule's row: it moves the next fire time on only while the row
 *    is not paused and still has the fire time, target, cron expression and zone the caller read, and no firing of the
 *    fire time exists; the firing is inserted in the same transaction, keyed `(key_scope, schedule_id, fire_at)`. The
 *    update locks the row, so a concurrent claim of the same fire time waits for it, then finds the fire time moved
 *    and answers `None`.
 *  - '''create''' takes a transaction-scoped advisory lock on the tenant before it looks the id up and counts the
 *    tenant's schedules, so of concurrent creates no more succeed than the limit allows.
 *  - '''update''' locks the schedule's row (`FOR UPDATE`) before it compares the revision and looks for a firing at or
 *    after the next fire time it names: a claim that committed first is seen, one that comes after waits for it.
 *  - '''settle''' locks the firing's row, so the first settle's outcome is the one kept.
 *
 * Reads run in a repeatable-read, read-only transaction and never wait for a writer.
 */
final private[postgres] class PostgresScheduleStore(store: PostgresCheckpointer) extends ScheduleStore:

  import PostgresCheckpointer.*
  import PostgresScheduleStore.*

  private val t                                   = store.t
  private given PostgresCheckpointer.ErrorContext = store.errorContext

  def now: Result[Instant] = store.reading("schedules.now")(c => Right(store.clockNow(c)))

  /** When the warning that a `due` read ended at its bound is logged, so that it is not on every tick. */
  private val heldBack = new HeldBackWarning

  // ---- schedules ----

  def create(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, Some(nextFireAt)))(store.writing("schedules.create") { c =>
      val scope = keyScope(schedule.tenantId)
      // the tenant's creates one at a time, so its count is the count the insert lands on
      lock(c, s"tenant:$scope")
      if rowOf(c, scope, schedule.id, lock = false).isDefined then Left(ScheduleError.Exists(schedule.id))
      else if count(c, scope) >= maxPerTenant then Left(ScheduleError.TooMany(maxPerTenant))
      else
        val at = store.clockNow(c)
        // a key's revisions never repeat: one deleted before leaves its last revision behind
        val last = query(c, Sql.scheduleTombstone(t), scope, schedule.id.value)(_.getLong(1)).headOption.getOrElse(0L)
        PostgresCheckpointer.update(
          c,
          Sql.insertSchedule(t),
          (fields(schedule) ++ Vector(last + 1L, at, at, nextFireAt))*
        )
        PostgresCheckpointer.update(c, Sql.deleteScheduleTombstone(t), scope, schedule.id.value)
        found(c, scope, schedule.id)
    })

  def update(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, nextFireAt))(store.writing("schedules.update") { c =>
      val scope = keyScope(schedule.tenantId)
      rowOf(c, scope, schedule.id, lock = true) match
        case None => Left(ScheduleError.NotFound(schedule.id))
        case Some(current) if current.revision != schedule.revision =>
          Left(ScheduleError.Conflict(schedule.id, current.revision))
        // a next fire time at or before one already claimed would put the schedule back on it: recompute from a read
        case Some(current) if nextFireAt.exists(at => firedFrom(c, scope, schedule.id, at)) =>
          Left(ScheduleError.Conflict(schedule.id, current.revision))
        case Some(current) =>
          PostgresCheckpointer.update(
            c,
            Sql.updateSchedule(t),
            (written(schedule) ++ Vector(
              current.revision + 1L,
              store.clockNow(c),
              nextFireAt.getOrElse(current.nextFireAt),
              scope,
              schedule.id.value
            ))*
          )
          found(c, scope, schedule.id)
    })

  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit] = store.writing("schedules.delete") { c =>
    val scope = keyScope(tenantId)
    query(c, Sql.deleteSchedule(t), scope, id.value)(_.getLong(1)).headOption match
      case None => Left(ScheduleError.NotFound(id))
      case Some(revision) =>
        PostgresCheckpointer.update(c, Sql.upsertScheduleTombstone(t), scope, id.value, revision)
        Right(())
  }

  def schedule(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] =
    store.reading("schedules.schedule")(c => found(c, keyScope(tenantId), id))

  def schedules(
    tenantId: Option[TenantId],
    thread: Option[ThreadId],
    after: Option[ScheduleId],
    limit: Int
  ): Result[Vector[Schedule]] = store.reading("schedules.schedules") { c =>
    val statement = (after.isDefined, thread.isDefined) match
      case (false, false) => Sql.schedulesPage(t)
      case (true, false)  => Sql.schedulesPageAfter(t)
      case (false, true)  => Sql.schedulesPageOnThread(t)
      case (true, true)   => Sql.schedulesPageAfterOnThread(t)
    sequence(
      query(
        c,
        statement,
        (Vector[Any](keyScope(tenantId)) ++ after.map(_.value) ++ thread.map(_.value) :+ bounded(limit))*
      )(raw).map(decoded)
    )
  }

  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int): Result[Vector[Firing]] =
    store.reading("schedules.firings") { c =>
      sequence(
        query(
          c,
          Sql.scheduleFirings(t),
          keyScope(tenantId),
          id.value,
          bounded(limit)
        )(firingRaw).map(firingOf)
      )
    }

  // ---- the scheduler's ----

  def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] = store.reading("schedules.due") { c =>
    val at                      = store.clockNow(c)
    val (schedules, unreadable) = dueRows(c, at, bounded(limit))
    val unsettled = query(
      c,
      Sql.unsettledFirings(t),
      clamped(at.minusNanos(redriveAfter.toNanos)),
      bounded(limit)
    )(firingRaw)
    sequence(unsettled.map(firingOf)).map(stale => DueSchedules(at, schedules, stale, unreadable))
  }

  /**
   * The due rows, read in pages of `limit` in the due order, each page after the last row of the one before, until
   * `limit` of them read back, none are left, or [[ScheduleStore.DuePages]] pages are read. A row that does not read
   * back goes to `unreadable` (up to `limit` of them) and never counts against `limit`: the SQL's LIMIT sizes a page,
   * never the answer, so rows that cannot be read never keep a readable schedule behind them from firing, until the
   * bound ends the read: then the schedules behind them wait for those rows to be deleted or repaired, and a warning
   * says so ([[warnBounded]]).
   */
  private def dueRows(c: Connection, at: Instant, limit: Int): (Vector[Schedule], Vector[UnreadableSchedule]) =
    @tailrec def from(
      after: Option[Raw],
      read: Vector[Schedule],
      unread: Vector[UnreadableSchedule],
      // whose the unreadable rows are, those past the `limit` that `unread` lists included
      scopes: Set[String],
      pages: Int
    ): (Vector[Schedule], Vector[UnreadableSchedule]) =
      val rows = after match
        case None       => query(c, Sql.dueSchedules(t), at, limit)(raw)
        case Some(last) => query(c, Sql.dueSchedulesAfter(t), at, last.nextFireAt, last.scope, last.id, limit)(raw)
      val (r, u, s) = rows.foldLeft((read, unread, scopes)) { case ((r, u, s), row) =>
        if r.size >= limit then (r, u, s)
        else
          readBack(row) match
            case Right(schedule) => (r :+ schedule, u, s)
            case Left(problem) if u.size < limit =>
              (r, u :+ UnreadableSchedule(tenantOf(row.scope), ScheduleId.unsafe(row.id), problem), s + row.scope)
            case Left(_) => (r, u, s + row.scope)
      }
      if r.size >= limit || rows.size < limit then (r, u)
      else if pages >= ScheduleStore.DuePages then
        warnBounded(at, pages, limit, r.size, s.map(tenantOf))
        (r, u)
      else from(rows.lastOption, r, u, s, pages + 1)
    if limit == 0 then (Vector.empty, Vector.empty) else from(None, Vector.empty, Vector.empty, Set.empty, 1)

  /**
   * Warns, when [[HeldBackWarning]] says to, that the bound ended a read that came up short: `pages` full pages of
   * `limit` rows held only `readable` schedules that can be read, so due schedules behind the unreadable rows, which
   * are `tenants`', are not firing. Counts and tenants only: never a row's content or input.
   */
  private def warnBounded(
    now: Instant,
    pages: Int,
    limit: Int,
    readable: Int,
    tenants: Set[Option[TenantId]]
  ): Unit =
    heldBack.warn(tenants, now)(whose =>
      PostgresScheduleStore.logger.warn(
        s"Stopped reading due schedules after $pages pages of $limit rows, the most one read takes, with $readable " +
          s"that can be read and ${pages * limit - readable} that cannot, of $whose: due schedules behind them are " +
          s"not firing until the unreadable rows, reported in `unreadable` ($limit at most per call), are deleted or " +
          s"repaired. ${HeldBackWarning.Again}"
      )
    )

  /** The schedule `row` holds, or why it cannot be read back; never logged, as the caller counts it. */
  private def readBack(row: Raw): Either[String, Schedule] =
    Try(scheduleOf(row)).toEither.left.map(e => Option(e.getMessage).getOrElse(e.getClass.getName)).flatten

  def claim(
    schedule: Schedule,
    fireAt: Instant,
    nextFireAt: Instant,
    threadId: ThreadId,
    missed: Int
  ): Result[Option[ClaimedFiring]] =
    if !schedule.nextFireAt.contains(fireAt) then Left(ScheduleStore.notNextFireAt(schedule, fireAt))
    else
      ScheduleStore.unless(ScheduleStore.unkept(nextFireAt))(store.writing("schedules.claim") { c =>
        val scope             = keyScope(schedule.tenantId)
        val (thread, keepFor) = ScheduleStore.targetColumns(schedule.target)
        // one conditional update: the caller chose `threadId` under the target it read, and computed `nextFireAt` from
        // the cron expression and zone it read; under others the claim is the caller's to redo from a fresh read. It
        // moves the next fire time only, never the revision or updatedAt: a person's edit never loses to the scheduler
        val moved = query(
          c,
          Sql.claimSchedule(t),
          nextFireAt,
          scope,
          schedule.id.value,
          fireAt,
          schedule.cron.toString,
          schedule.zone.getId,
          thread,
          keepFor,
          fireAt
        )(raw).headOption
        moved match
          case None => Right(None)
          case Some(row) =>
            decoded(row).map { current =>
              val firing = Firing.claimed(current, fireAt, threadId, store.clockNow(c), missed)
              PostgresCheckpointer.update(
                c,
                Sql.insertFiring(t),
                scope,
                schedule.id.value,
                fireAt,
                current.agentId.value,
                threadId.value,
                firing.claimedAt,
                missed,
                firing.deleteThreadAt
              )
              Some(ClaimedFiring(current, firing))
            }
      })

  def settle(firing: Firing, outcome: FiringOutcome): Result[Firing] = store.writing("schedules.settle") { c =>
    val key = keyOf(firing)
    // locked, so of settles raced from many instances the first one's outcome is kept
    query(c, Sql.lockedFiring(t), key*)(firingRaw).headOption match
      case None => Left(ScheduleError.NotFound(firing.scheduleId))
      case Some(row) =>
        firingOf(row).map { stored =>
          if stored.outcome.isDefined then stored
          else
            val settled = stored.settled(outcome, store.clockNow(c))
            PostgresCheckpointer.update(
              c,
              Sql.settleFiring(t),
              (Vector[Any](
                ScheduleStore.outcomeJson(outcome),
                entryOf(outcome),
                settled.settledAt,
                settled.deleteThreadAt
              ) ++ key)*
            )
            settled
        }
  }

  def threadsToDelete(limit: Int): Result[Vector[Firing]] = store.reading("schedules.threadsToDelete") { c =>
    sequence(
      query(c, Sql.threadsToDelete(t), store.clockNow(c), bounded(limit))(firingRaw).map(firingOf)
    )
  }

  def threadDeleted(firing: Firing): Result[Unit] = store.writing("schedules.threadDeleted") { c =>
    PostgresCheckpointer.update(c, Sql.firingThreadDeleted(t), keyOf(firing)*)
    Right(())
  }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = store.writing("schedules.reclaim") { c =>
    val cutoff = clamped(store.clockNow(c).minusNanos(lifetime.toNanos))
    // rows another reclaim holds are skipped rather than waited for: it removes them
    Right(updated(c, Sql.reclaimFirings(t), cutoff, bounded(limit)))
  }

  // ---- rows ----

  /** Takes the transaction-scoped advisory lock `name`, in this store's schema, waiting for it. */
  private def lock(c: Connection, name: String): Unit =
    query(c, Sql.lockScheduleTenant, s"llm4s.agent.schedules:${t.quotedSchema}:$name")(_ => ()): Unit

  private def rowOf(c: Connection, scope: String, id: ScheduleId, lock: Boolean): Option[Raw] =
    query(c, if lock then Sql.lockedSchedule(t) else Sql.schedule(t), scope, id.value)(raw).headOption

  private def found(c: Connection, scope: String, id: ScheduleId): Result[Schedule] =
    rowOf(c, scope, id, lock = false).toRight(ScheduleError.NotFound(id)).flatMap(decoded)

  private def count(c: Connection, scope: String): Long =
    query(c, Sql.countSchedules(t), scope)(_.getLong(1)).head

  private def firedFrom(c: Connection, scope: String, id: ScheduleId, from: Instant): Boolean =
    query(c, Sql.scheduleFiredFrom(t), scope, id.value, from)(_ => ()).nonEmpty

  private def decoded(row: Raw): Result[Schedule] =
    decoding("schedules", "schedule")(
      scheduleOf(row).fold(problem => throw new IllegalStateException(problem), identity)
    )

  private def firingOf(row: FiringRaw): Result[Firing] =
    decoding("schedules", "firing")(
      Firing.stored(
        ScheduleId.unsafe(row.scheduleId),
        tenantOf(row.scope),
        AgentId.unsafe(row.agentId),
        row.fireAt,
        ThreadId(row.threadId),
        row.claimedAt,
        row.missed,
        row.outcome.map(text => ScheduleStore.outcomeOf(text).fold(p => throw new IllegalStateException(p), identity)),
        row.settledAt,
        row.deleteThreadAt
      )
    )

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))

private[postgres] object PostgresScheduleStore:

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[PostgresScheduleStore])

  /** The columns of a schedule's row, in the order [[raw]] reads and [[fields]] (then the four times) writes them. */
  val Columns: String =
    "key_scope, schedule_id, tenant_id, agent_id, cron, zone, thread_id, keep_for_micros, input_json, busy_policy, " +
      "missed_policy, late_after_micros, webhook, paused, revision, created_at, updated_at, next_fire_at"

  val FiringColumns: String =
    "key_scope, schedule_id, fire_at, agent_id, thread_id, claimed_at, missed, outcome_json, settled_at, " +
      "delete_thread_at"

  /** The scope a schedule id is unique in, as the run queue scopes submission keys: `t:` and the tenant, or `-`. */
  def keyScope(tenantId: Option[TenantId]): String = PostgresRunQueue.keyScope(tenantId)

  /** The tenant a [[keyScope]] names. */
  def tenantOf(scope: String): Option[TenantId] = Option.when(scope.startsWith("t:"))(TenantId(scope.drop(2)))

  def bounded(limit: Int): Int = math.max(limit, 0)

  /** A schedule's columns up to and including `paused`, as written. */
  def fields(s: Schedule): Vector[Any] =
    val (thread, keepFor)   = ScheduleStore.targetColumns(s.target)
    val (missed, lateAfter) = ScheduleStore.missedColumns(s.missed)
    Vector(
      keyScope(s.tenantId),
      s.id.value,
      s.tenantId.map(_.value),
      s.agentId.value,
      s.cron.toString,
      s.zone.getId,
      thread,
      keepFor,
      ScheduleStore.inputJson(s.input),
      s.busy.toString,
      missed,
      lateAfter,
      s.webhook.map(_.value),
      java.lang.Boolean.valueOf(s.paused)
    )

  /** The columns an update writes, as its `SET` lists them: agent to paused. */
  def written(s: Schedule): Vector[Any] = fields(s).drop(3)

  final case class Raw(
    scope: String,
    id: String,
    tenantId: Option[String],
    agentId: String,
    cron: String,
    zone: String,
    threadId: Option[String],
    keepForMicros: Option[Long],
    input: String,
    busy: String,
    missed: String,
    lateAfterMicros: Option[Long],
    webhook: Option[String],
    paused: Boolean,
    revision: Long,
    createdAt: Instant,
    updatedAt: Instant,
    nextFireAt: Instant
  )

  private def long(r: ResultSet, i: Int): Option[Long] = { val v = r.getLong(i); Option.when(!r.wasNull())(v) }

  private def time(r: ResultSet, i: Int): Option[Instant] =
    Option(r.getObject(i, classOf[OffsetDateTime])).map(_.toInstant)

  def raw(r: ResultSet): Raw =
    Raw(
      r.getString(1),
      r.getString(2),
      Option(r.getString(3)),
      r.getString(4),
      r.getString(5),
      r.getString(6),
      Option(r.getString(7)),
      long(r, 8),
      r.getString(9),
      r.getString(10),
      r.getString(11),
      long(r, 12),
      Option(r.getString(13)),
      r.getBoolean(14),
      r.getLong(15),
      PostgresCheckpointer.instant(r, 16),
      PostgresCheckpointer.instant(r, 17),
      PostgresCheckpointer.instant(r, 18)
    )

  /** The schedule `row` holds, or why it cannot be read. */
  def scheduleOf(row: Raw): Either[String, Schedule] =
    ScheduleStore.storedSchedule(
      row.id,
      row.tenantId,
      row.agentId,
      row.cron,
      row.zone,
      row.threadId,
      row.keepForMicros,
      row.input,
      row.busy,
      row.missed,
      row.lateAfterMicros,
      row.webhook,
      row.paused,
      row.revision,
      row.createdAt,
      row.updatedAt,
      row.nextFireAt
    )

  final case class FiringRaw(
    scope: String,
    scheduleId: String,
    fireAt: Instant,
    agentId: String,
    threadId: String,
    claimedAt: Instant,
    missed: Int,
    outcome: Option[String],
    settledAt: Option[Instant],
    deleteThreadAt: Option[Instant]
  )

  def firingRaw(r: ResultSet): FiringRaw =
    FiringRaw(
      r.getString(1),
      r.getString(2),
      PostgresCheckpointer.instant(r, 3),
      r.getString(4),
      r.getString(5),
      PostgresCheckpointer.instant(r, 6),
      r.getInt(7),
      Option(r.getString(8)),
      time(r, 9),
      time(r, 10)
    )

  /** A firing's key columns, as the statements bind them. */
  def keyOf(f: Firing): Vector[Any] = Vector(keyScope(f.tenantId), f.scheduleId.value, f.fireAt)

  /** The entry a settled firing submitted, for the `entry_id` column. */
  def entryOf(outcome: FiringOutcome): Option[Long] = outcome match
    case FiringOutcome.Submitted(entryId) => Some(entryId.value)
    case _                                => None
