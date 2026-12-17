package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.types.Result

import java.sql.{ Connection, ResultSet }
import java.time.{ Clock, Instant }
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.Try

/**
 * The [[org.llm4s.agent.service.ScheduleStore ScheduleStore]] of a [[SqliteCheckpointer]]
 * (`SqliteCheckpointer.scheduleStore`, #2446): schedules, their firings and the tombstones of deleted schedules' last
 * revisions in the store's file (schema version 19), over its connection and in its transactions, so each call is
 * atomic and bounded as the store's calls are. Every write runs in a write transaction, which holds the file's lock:
 * a claim's checks, the firing's insert and the move of the schedule's next fire time are one step, so of the claims
 * of one fire time from any number of stores over the file exactly one succeeds, and a create counts the tenant's
 * schedules in the transaction that inserts. Times are the store's clock, in epoch nanoseconds; durations are kept in
 * microseconds.
 */
final private[sqlite] class SqliteScheduleStore(store: SqliteCheckpointer, clock: Clock) extends ScheduleStore:

  import SqliteCheckpointer.*
  import SqliteScheduleStore.*

  private given SqliteCheckpointer.ErrorContext = store.errorContext

  /** The store's clock, through the store's guard: like every other call, a `StoreClosed` once it is closed. */
  def now: Result[Instant] = store.reading("schedules.now")(_ => Right(clock.instant()))

  /** When the warning that a `due` read ended at its bound is logged, so that it is not on every tick. */
  private val heldBack = new HeldBackWarning

  // ---- schedules ----

  def create(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, Some(nextFireAt)))(store.writing("schedules.create") { c =>
      val scope = keyScope(schedule.tenantId)
      if rowOf(c, scope, schedule.id).isDefined then Left(ScheduleError.Exists(schedule.id))
      else if count(c, scope) >= maxPerTenant then Left(ScheduleError.TooMany(maxPerTenant))
      else
        val at = epochNanos(clock.instant())
        // a key's revisions never repeat: one deleted before leaves its last revision behind
        val last = query(
          c,
          "SELECT revision FROM llm4s_checkpoint_schedule_tombstones WHERE key_scope = ? AND schedule_id = ?",
          scope,
          schedule.id.value
        )(_.getLong(1)).headOption.getOrElse(0L)
        SqliteCheckpointer.update(
          c,
          s"INSERT INTO llm4s_checkpoint_schedules ($Columns) VALUES (${Columns.split(",").map(_ => "?").mkString(", ")})",
          (fields(schedule) ++ Vector(last + 1L, at, at, epochNanos(nextFireAt)))*
        )
        SqliteCheckpointer.update(
          c,
          "DELETE FROM llm4s_checkpoint_schedule_tombstones WHERE key_scope = ? AND schedule_id = ?",
          scope,
          schedule.id.value
        )
        found(c, scope, schedule.id)
    })

  def update(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, nextFireAt))(store.writing("schedules.update") { c =>
      val scope = keyScope(schedule.tenantId)
      rowOf(c, scope, schedule.id) match
        case None => Left(ScheduleError.NotFound(schedule.id))
        case Some(current) if current.revision != schedule.revision =>
          Left(ScheduleError.Conflict(schedule.id, current.revision))
        // a next fire time at or before one already claimed would put the schedule back on it: recompute from a read
        case Some(current) if nextFireAt.exists(t => firedFrom(c, scope, schedule.id, epochNanos(t))) =>
          Left(ScheduleError.Conflict(schedule.id, current.revision))
        case Some(current) =>
          SqliteCheckpointer.update(
            c,
            """UPDATE llm4s_checkpoint_schedules SET agent_id = ?, cron = ?, zone = ?, thread_id = ?, keep_for_micros = ?,
              |  input_json = ?, busy_policy = ?, missed_policy = ?, late_after_micros = ?, webhook = ?, paused = ?,
              |  revision = ?, updated_nanos = ?, next_fire_nanos = ?
              |WHERE key_scope = ? AND schedule_id = ?""".stripMargin,
            (written(schedule) ++ Vector(
              current.revision + 1L,
              epochNanos(clock.instant()),
              nextFireAt.map(epochNanos).getOrElse(current.nextFire),
              scope,
              schedule.id.value
            ))*
          )
          found(c, scope, schedule.id)
    })

  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit] = store.writing("schedules.delete") { c =>
    val scope = keyScope(tenantId)
    rowOf(c, scope, id) match
      case None => Left(ScheduleError.NotFound(id))
      case Some(current) =>
        SqliteCheckpointer.update(
          c,
          "DELETE FROM llm4s_checkpoint_schedules WHERE key_scope = ? AND schedule_id = ?",
          scope,
          id.value
        )
        SqliteCheckpointer.update(
          c,
          """INSERT INTO llm4s_checkpoint_schedule_tombstones (key_scope, schedule_id, revision) VALUES (?, ?, ?)
            |ON CONFLICT (key_scope, schedule_id) DO UPDATE SET revision = MAX(revision, excluded.revision)""".stripMargin,
          scope,
          id.value,
          current.revision
        )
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
    val afterClause  = if after.isDefined then " AND schedule_id > ?" else ""
    val threadClause = if thread.isDefined then " AND thread_id = ?" else ""
    sequence(
      query(
        c,
        s"""SELECT $Columns FROM llm4s_checkpoint_schedules WHERE key_scope = ?$afterClause$threadClause
           |ORDER BY schedule_id LIMIT ?""".stripMargin,
        (Vector[Any](keyScope(tenantId)) ++ after.map(_.value) ++ thread.map(_.value) :+ bounded(limit))*
      )(raw).map(decoded)
    )
  }

  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int): Result[Vector[Firing]] =
    store.reading("schedules.firings") { c =>
      sequence(
        query(
          c,
          s"""SELECT $FiringColumns FROM llm4s_checkpoint_schedule_firings WHERE key_scope = ? AND schedule_id = ?
             |ORDER BY fire_nanos DESC LIMIT ?""".stripMargin,
          keyScope(tenantId),
          id.value,
          bounded(limit)
        )(firingRaw).map(firingOf)
      )
    }

  // ---- the scheduler's ----

  def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] = store.reading("schedules.due") { c =>
    val at                      = clock.instant()
    val (schedules, unreadable) = dueRows(c, at, bounded(limit))
    val unsettled = query(
      c,
      s"""SELECT $FiringColumns FROM llm4s_checkpoint_schedule_firings
         |WHERE outcome_json IS NULL AND claimed_nanos < ?
         |ORDER BY claimed_nanos, key_scope, schedule_id, fire_nanos LIMIT ?""".stripMargin,
      clampedNanos(at.minusNanos(redriveAfter.toNanos)),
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
  private def dueRows(c: Connection, now: Instant, limit: Int): (Vector[Schedule], Vector[UnreadableSchedule]) =
    val at = epochNanos(now)
    @tailrec def from(
      after: Option[Raw],
      read: Vector[Schedule],
      unread: Vector[UnreadableSchedule],
      // whose the unreadable rows are, those past the `limit` that `unread` lists included
      scopes: Set[String],
      pages: Int
    ): (Vector[Schedule], Vector[UnreadableSchedule]) =
      val rows = after match
        case None => query(c, s"$DueSelect ORDER BY $DueOrder LIMIT ?", at, limit)(raw)
        case Some(last) =>
          query(
            c,
            s"$DueSelect AND (next_fire_nanos, key_scope, schedule_id) > (?, ?, ?) ORDER BY $DueOrder LIMIT ?",
            at,
            last.nextFire,
            last.scope,
            last.id,
            limit
          )(raw)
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
        warnBounded(now, pages, limit, r.size, s.map(tenantOf))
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
      SqliteScheduleStore.logger.warn(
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
        val scope = keyScope(schedule.tenantId)
        val at    = epochNanos(fireAt)
        // the caller chose `threadId` under the target it read, and computed `nextFireAt` from the cron expression and
        // zone it read: under others, the claim is the caller's to redo from a fresh read
        val claimable = rowOf(c, scope, schedule.id).filter { r =>
          !r.paused && r.nextFire == at && sameTarget(r, schedule.target) && r.cron == schedule.cron.toString &&
          r.zone == schedule.zone.getId
        }
        claimable.filterNot(_ => fired(c, scope, schedule.id, at)) match
          case None => Right(None)
          case Some(row) =>
            decoded(row).map { current =>
              val firing = Firing.claimed(current, fireAt, threadId, clock.instant(), missed)
              SqliteCheckpointer.update(
                c,
                s"""INSERT INTO llm4s_checkpoint_schedule_firings
                   |(key_scope, schedule_id, fire_nanos, agent_id, thread_id, claimed_nanos, missed, delete_thread_nanos)
                   |VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin,
                scope,
                schedule.id.value,
                at,
                current.agentId.value,
                threadId.value,
                epochNanos(firing.claimedAt),
                missed,
                firing.deleteThreadAt.map(epochNanos)
              )
              // the claim moves the next fire time only: never the revision or updatedAt (a person's edit never loses)
              SqliteCheckpointer.update(
                c,
                "UPDATE llm4s_checkpoint_schedules SET next_fire_nanos = ? WHERE key_scope = ? AND schedule_id = ?",
                epochNanos(nextFireAt),
                scope,
                schedule.id.value
              )
              Some(ClaimedFiring(current.claimedUpTo(nextFireAt), firing))
            }
      })

  def settle(firing: Firing, outcome: FiringOutcome): Result[Firing] = store.writing("schedules.settle") { c =>
    val key = keyOf(firing)
    firingRowOf(c, key) match
      case None => Left(ScheduleError.NotFound(firing.scheduleId))
      case Some(row) =>
        firingOf(row).map { stored =>
          if stored.outcome.isDefined then stored
          else
            val settled = stored.settled(outcome, clock.instant())
            SqliteCheckpointer.update(
              c,
              """UPDATE llm4s_checkpoint_schedule_firings
                |SET outcome_json = ?, entry_id = ?, settled_nanos = ?, delete_thread_nanos = ?
                |WHERE key_scope = ? AND schedule_id = ? AND fire_nanos = ?""".stripMargin,
              (Vector[Any](
                ScheduleStore.outcomeJson(outcome),
                entryOf(outcome),
                settled.settledAt.map(epochNanos),
                settled.deleteThreadAt.map(epochNanos)
              ) ++ key.params)*
            )
            settled
        }
  }

  def threadsToDelete(limit: Int): Result[Vector[Firing]] = store.reading("schedules.threadsToDelete") { c =>
    sequence(
      query(
        c,
        s"""SELECT $FiringColumns FROM llm4s_checkpoint_schedule_firings
           |WHERE outcome_json IS NOT NULL AND delete_thread_nanos <= ?
           |ORDER BY delete_thread_nanos, key_scope, schedule_id, fire_nanos LIMIT ?""".stripMargin,
        epochNanos(clock.instant()),
        bounded(limit)
      )(firingRaw).map(firingOf)
    )
  }

  def threadDeleted(firing: Firing): Result[Unit] = store.writing("schedules.threadDeleted") { c =>
    SqliteCheckpointer.update(
      c,
      """UPDATE llm4s_checkpoint_schedule_firings SET delete_thread_nanos = NULL
        |WHERE key_scope = ? AND schedule_id = ? AND fire_nanos = ?""".stripMargin,
      keyOf(firing).params*
    )
    Right(())
  }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = store.writing("schedules.reclaim") { c =>
    val cutoff = clampedNanos(clock.instant().minusNanos(lifetime.toNanos))
    val expired = query(
      c,
      """SELECT key_scope, schedule_id, fire_nanos FROM llm4s_checkpoint_schedule_firings
        |WHERE outcome_json IS NOT NULL AND delete_thread_nanos IS NULL AND settled_nanos <= ?
        |ORDER BY settled_nanos LIMIT ?""".stripMargin,
      cutoff,
      bounded(limit)
    )(r => FiringKey(r.getString(1), r.getString(2), r.getLong(3)))
    expired.foreach { key =>
      SqliteCheckpointer.update(
        c,
        "DELETE FROM llm4s_checkpoint_schedule_firings WHERE key_scope = ? AND schedule_id = ? AND fire_nanos = ?",
        key.params*
      )
    }
    Right(expired.size)
  }

  // ---- rows ----

  private def rowOf(c: Connection, scope: String, id: ScheduleId): Option[Raw] =
    query(
      c,
      s"SELECT $Columns FROM llm4s_checkpoint_schedules WHERE key_scope = ? AND schedule_id = ?",
      scope,
      id.value
    )(raw).headOption

  private def found(c: Connection, scope: String, id: ScheduleId): Result[Schedule] =
    rowOf(c, scope, id).toRight(ScheduleError.NotFound(id)).flatMap(decoded)

  private def count(c: Connection, scope: String): Long =
    query(c, "SELECT COUNT(*) FROM llm4s_checkpoint_schedules WHERE key_scope = ?", scope)(_.getLong(1)).head

  private def fired(c: Connection, scope: String, id: ScheduleId, at: Long): Boolean =
    query(
      c,
      "SELECT 1 FROM llm4s_checkpoint_schedule_firings WHERE key_scope = ? AND schedule_id = ? AND fire_nanos = ?",
      scope,
      id.value,
      at
    )(_ => ()).nonEmpty

  private def firedFrom(c: Connection, scope: String, id: ScheduleId, from: Long): Boolean =
    query(
      c,
      """SELECT 1 FROM llm4s_checkpoint_schedule_firings
        |WHERE key_scope = ? AND schedule_id = ? AND fire_nanos >= ? LIMIT 1""".stripMargin,
      scope,
      id.value,
      from
    )(_ => ()).nonEmpty

  private def firingRowOf(c: Connection, key: FiringKey): Option[FiringRaw] =
    query(
      c,
      s"""SELECT $FiringColumns FROM llm4s_checkpoint_schedule_firings
         |WHERE key_scope = ? AND schedule_id = ? AND fire_nanos = ?""".stripMargin,
      key.params*
    )(firingRaw).headOption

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
        fromEpochNanos(row.fireAt),
        ThreadId(row.threadId),
        fromEpochNanos(row.claimedAt),
        row.missed,
        row.outcome.map(text => ScheduleStore.outcomeOf(text).fold(p => throw new IllegalStateException(p), identity)),
        row.settledAt.map(fromEpochNanos),
        row.deleteThreadAt.map(fromEpochNanos)
      )
    )

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))

private[sqlite] object SqliteScheduleStore:

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[SqliteScheduleStore])

  /** The columns of a schedule's row, in the order [[raw]] reads and [[fields]] (then the four times) writes them. */
  val Columns: String =
    """key_scope, schedule_id, tenant_id, agent_id, cron, zone, thread_id, keep_for_micros, input_json, busy_policy,
      |missed_policy, late_after_micros, webhook, paused, revision, created_nanos, updated_nanos,
      |next_fire_nanos""".stripMargin.replace("\n", " ")

  /** The due schedules' query up to its order, the time bound first. */
  val DueSelect: String = s"SELECT $Columns FROM llm4s_checkpoint_schedules WHERE paused = 0 AND next_fire_nanos <= ?"

  /** The due order: oldest next fire time first, then by key scope and id. */
  val DueOrder: String = "next_fire_nanos, key_scope, schedule_id"

  val FiringColumns: String =
    """key_scope, schedule_id, fire_nanos, agent_id, thread_id, claimed_nanos, missed, outcome_json, settled_nanos,
      |delete_thread_nanos""".stripMargin.replace("\n", " ")

  /** The scope a schedule id is unique in, as the run queue scopes submission keys: `t:` and the tenant, or `-`. */
  def keyScope(tenantId: Option[TenantId]): String = SqliteRunQueue.keyScope(tenantId)

  /** The tenant a [[keyScope]] names. */
  def tenantOf(scope: String): Option[TenantId] = Option.when(scope.startsWith("t:"))(TenantId(scope.drop(2)))

  def bounded(limit: Int): Int = math.max(limit, 0)

  /**
   * A schedule's columns up to and including `paused`, as written: scope, id, tenant, agent, cron, zone, target,
   * input, policies, webhook, paused.
   */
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
      if s.paused then 1 else 0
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
    created: Long,
    updated: Long,
    nextFire: Long
  )

  def raw(r: ResultSet): Raw =
    def long(i: Int): Option[Long] = { val v = r.getLong(i); Option.when(!r.wasNull())(v) }
    Raw(
      r.getString(1),
      r.getString(2),
      Option(r.getString(3)),
      r.getString(4),
      r.getString(5),
      r.getString(6),
      Option(r.getString(7)),
      long(8),
      r.getString(9),
      r.getString(10),
      r.getString(11),
      long(12),
      Option(r.getString(13)),
      r.getInt(14) == 1,
      r.getLong(15),
      r.getLong(16),
      r.getLong(17),
      r.getLong(18)
    )

  /** Whether the stored row's target is `target`, as its columns encode it. */
  def sameTarget(row: Raw, target: ScheduleTarget): Boolean =
    ScheduleStore.targetColumns(target) == (row.threadId -> row.keepForMicros)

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
      SqliteCheckpointer.fromEpochNanos(row.created),
      SqliteCheckpointer.fromEpochNanos(row.updated),
      SqliteCheckpointer.fromEpochNanos(row.nextFire)
    )

  final case class FiringRaw(
    scope: String,
    scheduleId: String,
    fireAt: Long,
    agentId: String,
    threadId: String,
    claimedAt: Long,
    missed: Int,
    outcome: Option[String],
    settledAt: Option[Long],
    deleteThreadAt: Option[Long]
  )

  def firingRaw(r: ResultSet): FiringRaw =
    def long(i: Int): Option[Long] = { val v = r.getLong(i); Option.when(!r.wasNull())(v) }
    FiringRaw(
      r.getString(1),
      r.getString(2),
      r.getLong(3),
      r.getString(4),
      r.getString(5),
      r.getLong(6),
      r.getInt(7),
      Option(r.getString(8)),
      long(9),
      long(10)
    )

  final case class FiringKey(scope: String, scheduleId: String, fireAt: Long):
    def params: Vector[Any] = Vector(scope, scheduleId, fireAt)

  def keyOf(f: Firing): FiringKey =
    FiringKey(keyScope(f.tenantId), f.scheduleId.value, SqliteCheckpointer.epochNanos(f.fireAt))

  /** The entry a settled firing submitted, for the `entry_id` column. */
  def entryOf(outcome: FiringOutcome): Option[Long] = outcome match
    case FiringOutcome.Submitted(entryId) => Some(entryId.value)
    case _                                => None
