package org.llm4s.agent.service

import org.llm4s.agent.graph.{ GraphError, TenantId, ThreadId, withLock }
import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

import java.time.{ Clock, Instant }
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/**
 * The [[ScheduleStore]] of an `InMemoryCheckpointer` (`InMemoryCheckpointer.scheduleStore`, #2446): schedules and
 * firings in memory, under a lock of its own, every time judged and stamped by the checkpointer's clock. Each call is
 * one step under the lock, so a claim, a create's count and a settle are atomic. The store-wide calls read every
 * schedule or firing it holds: it is the reference store, for tests and one process.
 */
@Experimental
final class InMemoryScheduleStore private[agent] (clock: Clock) extends ScheduleStore:

  private type Key       = (Option[TenantId], ScheduleId)
  private type FiringKey = (Option[TenantId], ScheduleId, Instant)

  private val lock      = new ReentrantLock()
  private val schedules = mutable.Map.empty[Key, Schedule]
  private val firings   = mutable.Map.empty[FiringKey, Firing]

  /** The last revision of each deleted schedule's key: a schedule created again under it starts above it. */
  private val retired = mutable.Map.empty[Key, Long]

  /**
   * The schedules made unreadable by [[corrupt]], with why: [[due]] answers them in `unreadable` and [[schedule]]
   * refuses them, as a durable store does a row it cannot decode, until an update replaces or a delete removes them.
   */
  private val corrupted = mutable.Map.empty[Key, String]

  /**
   * Makes the tenant's schedule `id` read as a durable store reads a row it cannot decode, for `problem`: a test's way
   * to reach [[DueSchedules.unreadable]] (`ScheduleStoreContract.corruptSchedule`), which this store never produces
   * on its own, since it holds schedules as values.
   */
  private[llm4s] def corrupt(tenantId: Option[TenantId], id: ScheduleId, problem: String): Unit = withLock(lock) {
    if schedules.contains(tenantId -> id) then corrupted.update(tenantId -> id, problem)
  }

  private def unreadable(key: Key, operation: String): GraphError =
    GraphError.StoreCorrupt("in-memory", operation, s"schedule '${key._2.value}'", corrupted.getOrElse(key, ""))

  /**
   * `s` with an input of its own: the JSON inside a `QueuedInput` is mutable, so the store keeps a copy of what it is
   * given and answers a copy of what it holds, as `InMemoryRunQueue` does, never sharing one with a caller.
   */
  private def isolated(s: Schedule): Schedule =
    s.withInput(QueuedInput.fromJson(QueuedInput.toJson(s.input)).getOrElse(s.input))

  private def keyOf(s: Schedule): Key               = (s.tenantId, s.id)
  private def keyOf(f: Firing): FiringKey           = (f.tenantId, f.scheduleId, f.fireAt)
  private def bounded(limit: Int): Int              = math.max(limit, 0)
  private def ago(by: FiniteDuration, now: Instant) = now.minusNanos(by.toNanos)

  def now: Result[Instant] = Right(clock.instant())

  def create(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, Some(nextFireAt)))(created(schedule, nextFireAt, maxPerTenant))

  private def created(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule] = withLock(lock) {
    val key = keyOf(schedule)
    if schedules.contains(key) then Left(ScheduleError.Exists(schedule.id))
    else if schedules.keysIterator.count(_._1 == schedule.tenantId) >= maxPerTenant then
      Left(ScheduleError.TooMany(maxPerTenant))
    else
      val at     = clock.instant()
      val stored = isolated(schedule.stored(retired.getOrElse(key, 0L) + 1L, at, at, nextFireAt))
      schedules.update(key, stored)
      Right(isolated(stored))
  }

  def update(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule] =
    ScheduleStore.unless(ScheduleStore.refusal(schedule, nextFireAt))(updated(schedule, nextFireAt))

  private def updated(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule] = withLock(lock) {
    schedules.get(keyOf(schedule)) match
      case None => Left(ScheduleError.NotFound(schedule.id))
      case Some(current) if current.revision != schedule.revision =>
        Left(ScheduleError.Conflict(schedule.id, current.revision))
      // a next fire time at or before one already claimed would put the schedule back on it: recompute from a read
      case Some(current) if nextFireAt.exists(t => firings.keysIterator.exists(claimedFrom(current, t))) =>
        Left(ScheduleError.Conflict(schedule.id, current.revision))
      case Some(current) =>
        val stored = isolated(
          schedule.stored(
            current.revision + 1,
            current.createdAt.getOrElse(clock.instant()),
            clock.instant(),
            nextFireAt.orElse(current.nextFireAt).getOrElse(clock.instant())
          )
        )
        schedules.update(keyOf(schedule), stored)
        corrupted.remove(keyOf(schedule))
        Right(isolated(stored))
  }

  /** Whether firing `key` is of `s` and at or after `t`: a fire time `t` would put `s` back on. */
  private def claimedFrom(s: Schedule, t: Instant)(key: FiringKey): Boolean =
    key._1 == s.tenantId && key._2 == s.id && !key._3.isBefore(t)

  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit] = withLock(lock) {
    schedules
      .remove(tenantId -> id)
      .map { removed =>
        corrupted.remove(tenantId -> id)
        retired.update(tenantId   -> id, removed.revision)
      }
      .toRight(ScheduleError.NotFound(id))
  }

  def schedule(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] = withLock(lock) {
    if corrupted.contains(tenantId -> id) then Left(unreadable(tenantId -> id, "schedule"))
    else schedules.get(tenantId -> id).map(isolated).toRight(ScheduleError.NotFound(id))
  }

  def schedules(
    tenantId: Option[TenantId],
    thread: Option[ThreadId],
    after: Option[ScheduleId],
    limit: Int
  ): Result[Vector[Schedule]] = withLock(lock) {
    Right(
      schedules.valuesIterator
        .filter(s => s.tenantId == tenantId && after.forall(a => Ordering[ScheduleId].gt(s.id, a)))
        .filter(s => thread.forall(t => s.target == ScheduleTarget.Thread(t)))
        .toVector
        .sortBy(_.id)
        .take(bounded(limit))
        .map(isolated)
    )
  }

  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int): Result[Vector[Firing]] = withLock(lock) {
    Right(
      firings.valuesIterator
        .filter(f => f.tenantId == tenantId && f.scheduleId == id)
        .toVector
        .sortBy(_.fireAt)(using Ordering[Instant].reverse)
        .take(bounded(limit))
    )
  }

  def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] = withLock(lock) {
    val at = clock.instant()
    val (broken, readable) = schedules.valuesIterator
      .filter(s => !s.paused && s.nextFireAt.exists(!_.isAfter(at)))
      .toVector
      .sortBy(s => (s.nextFireAt.getOrElse(Instant.MIN), s.tenantId.map(_.value).getOrElse(""), s.id.value))
      .partition(s => corrupted.contains(keyOf(s)))
    val dueNow = readable.take(bounded(limit)).map(isolated)
    val unreadableNow = broken
      .take(bounded(limit))
      .map(s => UnreadableSchedule(s.tenantId, s.id, corrupted.getOrElse(keyOf(s), "")))
    val cutoff = ago(redriveAfter, at)
    val stale = firings.valuesIterator
      .filter(f => f.outcome.isEmpty && f.claimedAt.isBefore(cutoff))
      .toVector
      .sortBy(f => (f.claimedAt, f.tenantId.map(_.value).getOrElse(""), f.scheduleId.value, f.fireAt))
      .take(bounded(limit))
    Right(DueSchedules(at, dueNow, stale, unreadableNow))
  }

  def claim(
    schedule: Schedule,
    fireAt: Instant,
    nextFireAt: Instant,
    threadId: ThreadId,
    missed: Int
  ): Result[Option[ClaimedFiring]] =
    if !schedule.nextFireAt.contains(fireAt) then Left(ScheduleStore.notNextFireAt(schedule, fireAt))
    else
      ScheduleStore.unless(ScheduleStore.tooLate(nextFireAt))(withLock(lock) {
        val claimable = schedules
          .get(keyOf(schedule))
          // the caller chose `threadId` under the target it read, and computed `nextFireAt` from the cron expression
          // and zone it read: under others, the claim is the caller's to redo from a fresh read
          .filter(current =>
            !current.paused && current.nextFireAt.contains(fireAt) && current.target == schedule.target &&
              current.cron == schedule.cron && current.zone == schedule.zone
          )
          .filterNot(current => firings.contains((current.tenantId, current.id, fireAt)))
        Right(claimable.map { current =>
          val firing = Firing.claimed(current, fireAt, threadId, clock.instant(), missed)
          val moved  = current.claimedUpTo(nextFireAt)
          firings.update(keyOf(firing), firing)
          schedules.update(keyOf(moved), moved)
          ClaimedFiring(isolated(moved), firing)
        })
      })

  def settle(firing: Firing, outcome: FiringOutcome): Result[Firing] = withLock(lock) {
    firings.get(keyOf(firing)) match
      case None                                     => Left(ScheduleError.NotFound(firing.scheduleId))
      case Some(stored) if stored.outcome.isDefined => Right(stored)
      case Some(stored) =>
        val settled = stored.settled(outcome, clock.instant())
        firings.update(keyOf(settled), settled)
        Right(settled)
  }

  def threadsToDelete(limit: Int): Result[Vector[Firing]] = withLock(lock) {
    val at = clock.instant()
    Right(
      firings.valuesIterator
        .filter(f => f.outcome.isDefined && f.deleteThreadAt.exists(!_.isAfter(at)))
        .toVector
        .sortBy(_.deleteThreadAt.getOrElse(Instant.MIN))
        .take(bounded(limit))
    )
  }

  def threadDeleted(firing: Firing): Result[Unit] = withLock(lock) {
    firings.get(keyOf(firing)).foreach(stored => firings.update(keyOf(stored), stored.threadGone))
    Right(())
  }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = withLock(lock) {
    val cutoff = ago(lifetime, clock.instant())
    val expired = firings.valuesIterator
      .filter(f => f.deleteThreadAt.isEmpty && f.settledAt.exists(!_.isAfter(cutoff)))
      .toVector
      .sortBy(_.settledAt.getOrElse(Instant.MIN))
      .take(bounded(limit))
    expired.foreach(f => firings.remove(keyOf(f)))
    Right(expired.size)
  }
