package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ GraphError, RunId, TenantId, ThreadId, withLock }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.types.Result

import java.time.{ Clock, Instant }
import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/**
 * The [[RunQueue]] of an `InMemoryCheckpointer` (`InMemoryCheckpointer.runQueue`): entries in memory, under the
 * checkpointer's own lock, leases judged and closes stamped by its clock. It shares the checkpointer's lock so the
 * checkpointer's `deleteThread` marks its open entries, and its `prune` reads their runs, and a `Reject` submission
 * reads the thread's claim, in one step. [[awaitClosed]] wakes on closes rather than polling. Its calls take only each other's brief turn at the lock,
 * so each returns at once.
 */
@Experimental
final class InMemoryRunQueue private[agent] (
  clock: Clock,
  lock: ReentrantLock,
  outbox: InMemoryWebhookOutbox,
  runCommitted: (ThreadId, RunId) => Boolean,
  lastEvent: ThreadId => Long,
  liveClaim: (ThreadId, Option[String]) => Boolean
) extends RunQueue:

  final private case class Held(holder: String, token: Long, expiresAt: Instant)

  final private case class Row(
    id: Long,
    threadId: ThreadId,
    agentId: AgentId,
    tenantId: Option[TenantId],
    input: ujson.Value,
    policy: BusyThreadPolicy,
    key: Option[SubmissionKey],
    maxAttempts: Int,
    trace: Option[org.llm4s.trace.TraceContext],
    submittedAt: Instant,
    threadDeleted: Boolean,
    attempts: Vector[Attempt],
    lease: Option[Held],
    outcome: Option[EntryOutcome],
    closedAt: Option[Instant],
    closedAtSeq: Option[Long] = None,
    admitted: Boolean = false,
    stop: Option[StopRequest] = None,
    retryAt: Option[Instant] = None,
    crashes: Int = 0,
    attemptOpen: Boolean = false,
    priority: Int = Submission.DefaultPriority,
    taken: Option[Long] = None,
    webhook: Option[WebhookName] = None
  ):
    def open: Boolean = outcome.isEmpty

    /** Whether a retry's delay still holds the entry back at `now` (#3257). */
    def waiting(now: Instant): Boolean = retryAt.exists(now.isBefore)

  private val rows      = mutable.TreeMap.empty[Long, Row]
  private val keys      = mutable.Map.empty[(Option[String], String), Long]
  private var lastId    = 0L
  private var lastLease = 0L

  /** Each thread's open entries, and the run ids every held entry of it recorded: so no call scans every entry. */
  private val openByThread = mutable.Map.empty[ThreadId, mutable.Set[Long]]
  private val attemptRuns  = mutable.Map.empty[ThreadId, mutable.Set[RunId]]

  /**
   * The run ids of attempts recorded before their thread's delete, by thread: fenced from committing to the id until
   * their entry is reclaimed, whether or not it is still open ([[orphaned]]).
   */
  private val deletedRuns = mutable.Map.empty[ThreadId, mutable.Set[RunId]]

  /**
   * For each agent and tenant, the lease token of the latest take of each of its entries the queue holds (#3370): the
   * greatest is when the tenant was last served for the agent, which orders a take's heads between tenants.
   */
  private val turns = mutable.Map.empty[(AgentId, Option[TenantId]), mutable.TreeSet[Long]]

  /** When `row`'s tenant was last handed a lease for its agent: `0` for never, of the entries the queue holds. */
  private def turnOf(row: Row): Long = turns.get(row.agentId -> row.tenantId).flatMap(_.lastOption).getOrElse(0L)

  /** Records `row`'s take as lease `token`, in place of its earlier take. */
  private def served(row: Row, token: Long): Unit =
    val held = turns.getOrElseUpdate(row.agentId -> row.tenantId, mutable.TreeSet.empty)
    row.taken.foreach(held -= _)
    held += token

  /** Forgets `row`'s take, as the row is reclaimed. */
  private def forgotten(row: Row): Unit =
    row.taken.foreach { token =>
      turns.get(row.agentId -> row.tenantId).foreach { held =>
        held -= token
        if held.isEmpty then turns.remove(row.agentId -> row.tenantId)
      }
    }

  /** Closed entries by when they closed, then id: what `reclaim` takes from the front of. */
  private val closedOrder = mutable.TreeSet.empty[(Instant, Long)]

  /** Signalled, under `lock`, whenever an entry closes. */
  private val closed = lock.newCondition()

  // ---- the run order (rule 5) ----

  /**
   * A thread's open entries in the order they run (rule 5): an attempted entry first; then each tenant's entries
   * together, the tenants in the order of their oldest open entry, so an `Interrupt` entry goes ahead of its own
   * tenant's entries only (#3085); within a tenant `Interrupt` entries first, then by id.
   */
  private def queueOf(threadId: ThreadId): Vector[Row] =
    openByThread.get(threadId).fold(Vector.empty[Row]) { ids =>
      val open   = ids.toVector.map(rows)
      val oldest = open.groupMapReduce(_.tenantId)(_.id)(math.min)
      open.sortBy(r => (r.attempts.isEmpty, oldest(r.tenantId), r.policy != BusyThreadPolicy.Interrupt, r.id))
    }

  /** The thread's open entries of `tenantId`, in the order they run. */
  private def tenantQueueOf(threadId: ThreadId, tenantId: Option[TenantId]): Vector[Row] =
    queueOf(threadId).filter(_.tenantId == tenantId)

  private def view(row: Row): QueueEntry =
    // only the entry's own tenant's entries are counted (rule 9)
    val position = Option.when(row.open)(tenantQueueOf(row.threadId, row.tenantId).indexWhere(_.id == row.id))
    QueueEntry
      .stored(
        EntryId.unsafe(row.id),
        row.threadId,
        row.agentId,
        row.tenantId,
        // an input that cannot be read is answered as such, never thrown (#3091)
        QueuedInput.fromJson(row.input).fold(p => QueuedInput.Unreadable(s"its input cannot be read: $p"), identity),
        row.policy,
        row.key,
        row.maxAttempts,
        row.trace,
        row.submittedAt,
        row.attempts,
        row.admitted,
        row.lease.map(_.holder),
        row.lease.map(_.expiresAt),
        row.outcome,
        row.closedAt,
        row.closedAtSeq,
        position,
        row.stop
      )
      .withAccounting(row.crashes, row.retryAt)
      .withPriority(row.priority)
      .withWebhook(row.webhook)

  private def live(row: Row, now: Instant): Boolean = row.lease.exists(l => now.isBefore(l.expiresAt))

  // ---- submissions ----

  def submit(submission: Submission): Result[Ticket] = withLock(lock) {
    val tenant = submission.tenantId.map(_.value)
    submission.submissionKey.flatMap(k => keys.get(tenant -> k.value)).flatMap(rows.get) match
      case Some(existing) =>
        if same(existing, submission) then
          Right(Ticket(EntryId.unsafe(existing.id), existing.threadId, view(existing).position, existing = true))
        else Left(QueueError.SubmissionKeyReused(submission.submissionKey.get, EntryId.unsafe(existing.id)))
      case None =>
        // only the submitter's tenant's entries are seen (rule 9, #3085): another tenant's are never reported
        val queued = tenantQueueOf(submission.threadId, submission.tenantId)
        // Reject: busy with an open entry of the submitter's tenant, or with a live claim of its tenant - a direct run
        // (W3); another tenant's entry or claim is never reported (rule 9): its submission is queued, and the worker
        // refuses it as TenantMismatch
        val claimed = liveClaim(submission.threadId, submission.tenantId.map(_.value))
        if submission.policy == BusyThreadPolicy.Reject && (queued.nonEmpty || claimed) then
          Left(GraphError.ThreadBusy(submission.threadId.value, None, GraphError.BusyHolder.Unnamed))
        else Submission.refusal(submission, queued.size).toLeft(()).flatMap(_ => inserted(submission, queued))
  }

  /** Inserts `submission`, behind `queued` - its tenant's open entries of the thread - under the lock. */
  private def inserted(submission: Submission, queued: Vector[Row]): Result[Ticket] =
    val tenant = submission.tenantId.map(_.value)
    lastId += 1
    val id  = lastId
    val now = clock.instant()
    // an Interrupt reaches only its own tenant's entries of the thread (rule 9)
    // of two Interrupt entries the later goes first: an earlier one that has not started is closed before it runs
    // the entries closed here are answered in the ticket, under the lock, so only this submit reports them
    val interrupted =
      if submission.policy != BusyThreadPolicy.Interrupt then Vector.empty
      else
        queued
          .filter(r => r.policy == BusyThreadPolicy.Interrupt && r.attempts.isEmpty)
          .map(r => closeRow(r, EntryOutcome.Interrupted(Some(EntryId.unsafe(id))), now))
    if submission.policy == BusyThreadPolicy.Interrupt then
      // an entry that has started is asked to stop at its next safe point for this one, unless it is cancelled (W3)
      queued.filter(r => r.attempts.nonEmpty && !cancelling(r)).foreach { r =>
        rows.update(r.id, r.copy(stop = Some(StopRequest.Interrupt(EntryId.unsafe(id)))))
      }
    val row = Row(
      id,
      submission.threadId,
      submission.agentId,
      submission.tenantId,
      QueuedInput.toJson(submission.input),
      submission.policy,
      submission.submissionKey,
      submission.maxAttempts,
      submission.traceContext,
      now,
      false,
      Vector.empty,
      None,
      None,
      None,
      priority = submission.priority,
      webhook = submission.webhook
    )
    rows.update(id, row)
    openByThread.getOrElseUpdate(row.threadId, mutable.Set.empty) += id
    submission.submissionKey.foreach(k => keys.update(tenant -> k.value, id))
    Right(
      Ticket(EntryId.unsafe(id), submission.threadId, view(row).position, existing = false, interrupted.map(view))
    )

  private def cancelling(row: Row): Boolean = row.stop.exists(_.isInstanceOf[StopRequest.Cancel])

  private def same(row: Row, submission: Submission): Boolean =
    row.threadId == submission.threadId && row.agentId == submission.agentId && row.tenantId == submission.tenantId &&
      row.input == QueuedInput.toJson(submission.input) && row.policy == submission.policy &&
      row.webhook == submission.webhook

  // ---- reads ----

  def entry(tenantId: Option[TenantId], entryId: EntryId): Result[QueueEntry] = withLock(lock)(found(tenantId, entryId))

  private def found(tenantId: Option[TenantId], entryId: EntryId): Result[QueueEntry] =
    rows.get(entryId.value).filter(_.tenantId == tenantId) match
      case Some(row)                       => Right(view(row))
      case None if entryId.value <= lastId => Left(QueueError.TicketExpired(entryId))
      case None                            => Left(QueueError.TicketNotFound(entryId))

  /** Waits on the queue's own closes rather than polling; see [[RunQueue.awaitClosed]]. */
  override def awaitClosed(tenantId: Option[TenantId], entryId: EntryId, timeout: FiniteDuration): Result[QueueEntry] =
    CancelledError.catchInterrupt(withLock(lock) {
      @tailrec def await(remaining: Long): Result[QueueEntry] =
        found(tenantId, entryId) match
          case Right(open) if open.isOpen && remaining > 0 => await(closed.awaitNanos(remaining))
          case other                                       => other
      await(timeout.toNanos)
    }) match
      case Right(result) => result
      case Left(interrupted) =>
        Thread.currentThread().interrupt()
        Left(CancelledError(s"waiting for queue entry ${entryId.value}", Some(interrupted)))

  def openEntries(tenantId: Option[TenantId], threadId: ThreadId): Result[Vector[QueueEntry]] = withLock(lock) {
    Right(tenantQueueOf(threadId, tenantId).map(view))
  }

  // ---- leases ----

  def take(request: TakeRequest): Result[Option[LeasedEntry]] = withLock(lock) {
    val now = clock.instant()
    def heads = openByThread.keysIterator
      .flatMap { thread =>
        val ordered = queueOf(thread)
        val head    = ordered.head
        // one run per thread: no other entry of the thread holds a live lease; a head waiting out a retry's delay holds
        // its thread back (#3257), unless a stop was asked of it, which a worker acts on at once
        Option.when(
          !live(head, now) && (!head.waiting(now) || head.stop.isDefined) && !ordered.tail.exists(live(_, now))
        )(head)
      }
      .filter(head => request.agents.contains(head.agentId) && request.admits(EntryId.unsafe(head.id)))
    // a head whose input cannot be read is closed, and the take goes on to the next (#3091)
    // by priority, then the tenant least recently served for the agent, then id (#3370); paging past `after` by id alone
    def first(): Option[Row] =
      if request.after.isDefined then heads.minByOption(_.id)
      else heads.minByOption(head => (-head.priority.toLong, turnOf(head), head.id))
    @tailrec def readable(): Option[Row] =
      first() match
        case Some(head) if QueuedInput.fromJson(head.input).isLeft =>
          closeRow(
            head,
            EntryOutcome.Failed(FailureReason.Unrunnable(view(head).input match
              case QueuedInput.Unreadable(problem) => s"the stored entry cannot be read: $problem"
              case _                               => "the stored entry cannot be read"
            )),
            now
          )
          readable()
        case other => other
    readable() match
      case None       => Right(None)
      case Some(head) =>
        // a sibling whose lease expired loses it now, so its holder can no longer act beside the new head's
        queueOf(head.threadId)
          .filter(r => r.id != head.id && r.lease.isDefined)
          .foreach(r => rows.update(r.id, r.copy(lease = None)))
        lastLease += 1
        val held = Held(request.holder, lastLease, now.plusNanos(request.ttl.toNanos))
        // an attempt whose lease lapsed with it still open ended in a crash, not a failure of its own (#3287): it is
        // counted as one and given back to the entry's maxAttempts
        val crashed = head.lease.isDefined && head.attemptOpen
        val row = head.copy(
          lease = Some(held),
          retryAt = None,
          crashes = if crashed then head.crashes + 1 else head.crashes,
          maxAttempts = if crashed then head.maxAttempts + 1 else head.maxAttempts,
          attemptOpen = false,
          taken = Some(held.token)
        )
        served(head, held.token)
        rows.update(row.id, row)
        // a takeable head still holding a lease holds an expired one, never released
        Right(Some(LeasedEntry(view(row), leaseOf(row, held), expiredLease = head.lease.isDefined)))
  }

  def depth(agents: Set[AgentId]): Result[Map[AgentId, QueueDepth]] = withLock(lock)(depthOf(agents.contains))

  def allDepths(): Result[Map[AgentId, QueueDepth]] = withLock(lock)(depthOf(_ => true))

  def closeUntaken(age: FiniteDuration, limit: Int): Result[Vector[QueueEntry]] = withLock(lock) {
    val now    = clock.instant()
    val cutoff = now.minusNanos(age.toNanos)
    val untaken = openByThread.keysIterator
      .map(queueOf)
      .flatMap { ordered =>
        val head = ordered.head
        Option.when(
          head.attempts.isEmpty && !head.submittedAt.isAfter(cutoff) && !ordered.exists(live(_, now)) &&
            !liveClaim(head.threadId, head.tenantId.map(_.value))
        )(head)
      }
      .toVector
      .sortBy(_.id)
      .take(math.max(limit, 0))
    Right(untaken.map(head => view(closeRow(head, RunQueue.untakenOutcome(head.agentId, age), now))))
  }

  private def depthOf(asked: AgentId => Boolean): Result[Map[AgentId, QueueDepth]] =
    val now  = clock.instant()
    val open = openByThread.valuesIterator.flatMap(_.iterator.map(rows)).filter(r => asked(r.agentId))
    Right(
      open.toVector.groupBy(_.agentId).map { (agent, entries) =>
        val (leased, waiting) = entries.partition(live(_, now))
        val oldest            = waiting.map(_.submittedAt).minOption
        agent -> QueueDepth(waiting.size.toLong, leased.size.toLong, oldest.map(QueueDepth.age(_, now)))
      }
    )

  private def leaseOf(row: Row, held: Held): Lease =
    Lease(EntryId.unsafe(row.id), LeaseToken(held.token), held.holder, held.expiresAt, row.stop)

  /** `lease`'s entry, if `lease` is its current lease and it is open. */
  private def leased(lease: Lease): Result[Row] =
    rows.get(lease.entryId.value) match
      case None => Left(QueueError.LeaseLost(lease.entryId, lease.token, None))
      case Some(row) =>
        row.outcome match
          case Some(outcome) => Left(QueueError.EntryClosed(lease.entryId, outcome))
          case None if !row.lease.exists(_.token == lease.token.value) =>
            Left(QueueError.LeaseLost(lease.entryId, lease.token, row.lease.map(h => LeaseToken(h.token))))
          case None => Right(row)

  def renew(lease: Lease, ttl: FiniteDuration): Result[Lease] = withLock(lock) {
    leased(lease).map { row =>
      val held = Held(lease.holder, lease.token.value, clock.instant().plusNanos(ttl.toNanos))
      rows.update(row.id, row.copy(lease = Some(held)))
      leaseOf(row, held)
    }
  }

  def release(lease: Lease): Result[Unit] = withLock(lock) {
    released(leased(lease)).map(_.foreach(row => rows.update(row.id, row.copy(lease = None, attemptOpen = false))))
  }

  override private[llm4s] def releaseDrained(lease: Lease): Result[Unit] = withLock(lock) {
    released(leased(lease)).map(_.foreach { row =>
      // the drained attempt stays in the history, and the entry is given one more (#3241); an entry with no attempt
      // recorded has nothing to give back
      val budget = if row.attempts.isEmpty then row.maxAttempts else row.maxAttempts + 1
      rows.update(row.id, row.copy(lease = None, maxAttempts = budget, attemptOpen = false))
    })
  }

  override private[llm4s] def releaseRetry(lease: Lease, delay: FiniteDuration): Result[Unit] = withLock(lock) {
    released(leased(lease)).map(_.foreach { row =>
      rows.update(
        row.id,
        row.copy(lease = None, retryAt = Some(clock.instant().plusNanos(delay.toNanos)), attemptOpen = false)
      )
    })
  }

  override def closedEntries(
    tenantId: Option[TenantId],
    state: String,
    after: Option[EntryId],
    limit: Int
  ): Result[Vector[QueueEntry]] = withLock(lock) {
    RunQueue.closedEntriesRefusal(state, limit).toLeft {
      rows
        .valuesIteratorFrom(after.fold(0L)(_.value + 1))
        .filter(r => r.tenantId == tenantId && r.outcome.exists(_.state == state))
        .take(limit)
        .map(view)
        .toVector
    }
  }

  /** What `release` does with `leased`'s answer: a closed entry is reported, a lease that is not current is a no-op. */
  private def released(leased: Result[Row]): Result[Option[Row]] = leased match
    case Right(row)                    => Right(Some(row))
    case Left(_: QueueError.LeaseLost) => Right(None)
    case Left(other)                   => Left(other)

  def recordAttempt(lease: Lease, runId: RunId): Result[AttemptStart] = withLock(lock) {
    leased(lease).flatMap { row =>
      // an attempt's run id names no other run on the thread: no checkpoint and no other attempt has it (rule 4)
      val used = runCommitted(row.threadId, runId) ||
        attemptRuns.get(row.threadId).exists(_.contains(runId))
      // an entry an Interrupt entry displaced after its take is no longer the head: its lease ends here, so the
      // interrupting entry runs first (W3, Codex round 6)
      if !queueOf(row.threadId).headOption.exists(_.id == row.id) then
        rows.update(row.id, row.copy(lease = None))
        Left(QueueError.LeaseLost(lease.entryId, lease.token, None))
      else if used then
        Left(
          ValidationError(
            "runId",
            s"run '${runId.value}' already names a run or an attempt on thread '${row.threadId.value}'"
          )
        )
      else if row.threadDeleted then
        Right(AttemptStart.ThreadDeleted(view(closeRow(row, EntryOutcome.Cancelled(CancelReason.ThreadDeleted)))))
      else if row.attempts.size >= row.maxAttempts then Right(AttemptStart.Exhausted(view(row)))
      else
        val recorded =
          row.copy(attempts = row.attempts :+ Attempt(runId, clock.instant(), lease.holder), attemptOpen = true)
        rows.update(row.id, recorded)
        attemptRuns.getOrElseUpdate(row.threadId, mutable.Set.empty) += runId
        Right(AttemptStart.Recorded(view(recorded)))
    }
  }

  def cancel(tenantId: Option[TenantId], target: CancelTarget, reason: CancelReason): Result[Cancellation] =
    withLock(lock) {
      val targeted: Result[Vector[Row]] = target match
        case CancelTarget.Entry(id) => found(tenantId, id).map(_ => Vector(rows(id.value)))
        case CancelTarget.Thread(t) => Right(tenantQueueOf(t, tenantId))
      targeted.map { targets =>
        // (entry, closed by this call), decided under the lock
        val answered = targets.map { row =>
          if !row.open then view(row) -> false
          // never started: closed now, so no worker runs it
          else if row.attempts.isEmpty then view(closeRow(row, EntryOutcome.Cancelled(reason))) -> true
          else if cancelling(row) then view(row) -> false
          else
            val asked = row.copy(stop = Some(StopRequest.Cancel(reason)))
            rows.update(row.id, asked)
            view(asked) -> false
        }
        Cancellation(answered.map(_._1), answered.collect { case (e, true) => e.id }.toSet)
      }
    }

  def close(lease: Lease, outcome: EntryOutcome): Result[QueueEntry] = withLock(lock) {
    leased(lease).map(row => view(closeRow(row, outcome)))
  }

  /**
   * Closes `row`; an `Interrupt` entry that never started withdraws the stop it asked of its thread's other open
   * entries (#3094), so a cancelled or superseded interruption stops nothing.
   */
  private def closeRow(row: Row, outcome: EntryOutcome, at: Instant = clock.instant()): Row =
    val done =
      row.copy(lease = None, outcome = Some(outcome), closedAt = Some(at), closedAtSeq = Some(lastEvent(row.threadId)))
    // the delivery is written under the lock the close is made under, first, so the close never stands without it
    // (#2447)
    outbox.closed(view(done))
    rows.update(row.id, done)
    if row.policy == BusyThreadPolicy.Interrupt && row.attempts.isEmpty then
      val asked = Some(StopRequest.Interrupt(EntryId.unsafe(row.id)))
      openByThread
        .get(row.threadId)
        .foreach(_.iterator.map(rows).filter(_.stop == asked).foreach(r => rows.update(r.id, r.copy(stop = None))))
    closedOrder += (at -> row.id)
    openByThread.get(row.threadId).foreach { open =>
      open -= row.id
      if open.isEmpty then openByThread.remove(row.threadId)
    }
    closed.signalAll()
    done

  def reclaim(ticketLifetime: FiniteDuration, limit: Int): Result[Int] = withLock(lock) {
    val cutoff  = clock.instant().minusNanos(ticketLifetime.toNanos)
    val expired = closedOrder.iterator.takeWhile((at, _) => !at.isAfter(cutoff)).take(math.max(limit, 0)).toVector
    expired.map(_._2).flatMap(rows.get).foreach { r =>
      rows.remove(r.id)
      forgotten(r)
      closedOrder -= (r.closedAt.get -> r.id)
      attemptRuns.get(r.threadId).foreach { runs =>
        runs --= r.attempts.map(_.runId)
        if runs.isEmpty then attemptRuns.remove(r.threadId)
      }
      if r.threadDeleted then
        deletedRuns.get(r.threadId).foreach { runs =>
          runs --= r.attempts.map(_.runId)
          if runs.isEmpty then deletedRuns.remove(r.threadId)
        }
      r.key.foreach(k => keys.remove(r.tenantId.map(_.value) -> k.value))
    }
    Right(expired.size)
  }

  def openRuns(threads: Vector[ThreadId]): Result[Map[ThreadId, Set[RunId]]] = withLock(lock) {
    Right(
      threads.distinct.flatMap { thread =>
        Option.when(openByThread.contains(thread))(thread -> queueOf(thread).flatMap(_.attempts.map(_.runId)).toSet)
      }.toMap
    )
  }

  /**
   * Whether `runId` is an attempt recorded before a delete of `threadId` while its entry was open: such an attempt
   * must never write to the id again - also once its entry has closed, since its worker may still hold a claim taken
   * before the close - until the entry is reclaimed. Call under the lock.
   */
  private[agent] def orphaned(threadId: ThreadId, runId: RunId): Boolean =
    deletedRuns.get(threadId).exists(_.contains(runId))

  /** Marks the thread's open entries as having outlived their thread: the checkpointer's `deleteThread`, under the lock. */
  /** Whether the thread has an open entry, of any tenant: the sweep's idle-thread check (#3260). Call under the lock. */
  private[agent] def hasOpen(threadId: ThreadId): Boolean = openByThread.contains(threadId)

  private[agent] def threadDeleted(threadId: ThreadId): Unit =
    queueOf(threadId).foreach { r =>
      rows.update(r.id, r.copy(threadDeleted = true))
      if r.attempts.nonEmpty then deletedRuns.getOrElseUpdate(threadId, mutable.Set.empty) ++= r.attempts.map(_.runId)
    }

  /**
   * Records that run `runId` committed a checkpoint on `threadId`: an open entry that recorded it as an attempt is
   * admitted from now on, whatever later leaves the history ([[QueueEntry.admitted]]). The checkpointer's commit,
   * under the lock.
   */
  private[agent] def committed(threadId: ThreadId, runId: RunId): Unit =
    if attemptRuns.get(threadId).exists(_.contains(runId)) then
      queueOf(threadId).filter(r => !r.admitted && r.attempts.exists(_.runId == runId)).foreach { r =>
        rows.update(r.id, r.copy(admitted = true))
      }

  /**
   * The runs whose newest checkpoint on `threadId` the checkpointer's `prune` keeps: every attempt of every open entry
   * of the thread (rule 4). Call under the lock.
   */
  private[agent] def keptRuns(threadId: ThreadId): Set[String] =
    queueOf(threadId).iterator.flatMap(_.attempts.map(_.runId.value)).toSet

  /**
   * Replaces entry `entryId`'s stored input with `input` - by default one that cannot be read, as a newer build's
   * might be: for the contract.
   */
  private[agent] def corruptInput(
    entryId: EntryId,
    input: ujson.Value = ujson.Obj("kind" -> "from-a-newer-build")
  ): Unit =
    withLock(lock) {
      rows.get(entryId.value).foreach(r => rows.update(r.id, r.copy(input = input)))
    }
