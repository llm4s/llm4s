package org.llm4s.agent.service

import org.llm4s.agent.graph.{ GraphError, GraphRuntime, TenantId, ThreadId }
import org.llm4s.agent.metrics.ScheduleMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.time.{ Duration as JDuration, Instant, ZoneId }
import java.util.UUID
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.{ Random, Try }

/**
 * Scheduled runs (#2446, `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`): the API over a
 * [[ScheduleStore]] that creates, edits, pauses and lists schedules, and the loop that fires them through `submitter`'s
 * run queue.
 *
 * '''Managing schedules.''' Every call is tenant-scoped (rule 9). [[create]] and [[update]] refuse a schedule whose
 * input is not a start, whose thread is one the worker reserves, whose `keepFor` or `lateAfter` is negative or not a
 * whole number of microseconds, whose input is longer than the queue accepts, whose webhook `submitter`'s resolver
 * does not know for the schedule's tenant (as `RunSubmitter.submit` refuses one), or - when it is created or its cron
 * expression or zone change - whose next 64 fire times include two closer than `settings.minInterval`; [[create]]
 * also refuses a tenant's schedule past `settings.maxSchedulesPerTenant`. Creating a schedule, changing its
 * expression or zone, and [[resume]] each set its next fire time to the first one after the store's now, never one at
 * or before it: no firing is owed for the time a schedule was paused or different. Any other edit keeps the next fire
 * time as stored, so an edit form saved after any number of firings goes through.
 *
 * '''Firing.''' [[start]] runs a loop on a virtual thread that ticks every `settings.tickInterval`, with jitter; start
 * one in each instance that should fire schedules. There is no leader and no lock: instances contend only in the
 * store's claim, which exactly one wins. A tick reads what is due by the store's clock, then for each due schedule
 * decides how late it is (`MissedFirings`), claims its fire time, submits the firing with the input of the schedule
 * as the claim left it under the key `llm4s:schedule:<id>:<fire time's epoch second>`, and settles it with what
 * happened. A firing left unsettled for `settings.redriveAfter` - its claimant died - is submitted again under the
 * same key, which finds the first submission's entry if there was one, so a fire time yields one entry; one older
 * than half the queue's `ticketLifetime`, past which its key may have been reclaimed, is settled `Abandoned` instead.
 * A due schedule the store cannot read (an unknown zone id, say) is skipped, logged and counted, and so is a firing
 * whose input the store answers unreadable (an [[org.llm4s.agent.encryption.EncryptingScheduleStore]] without its
 * key): it is left unsettled for a scheduler that can read it. A firing names its schedule's webhook, so its entry's
 * close is delivered there.
 *
 * '''Fresh threads''' (decision 4). A fresh-thread firing's thread is deleted through `runtime`
 * (`RunSubmitter.deleteThread`) once the firing's deadline, `keepFor` after its claim, has passed by the store's
 * clock, and only while the thread has no open entry: a thread whose entry is still queued or running - the firing's
 * own, or one a caller added to it - is left for a later tick, never cancelled; only an entry submitted while the
 * delete itself runs closes `Cancelled(ThreadDeleted)`, as with any delete. A run suspended for an approval or a
 * question has no open entry, so its thread is deleted at the deadline unanswered. The deadline is on the firing, so a
 * deleted or edited schedule orphans nothing. Last, settled firings older than `settings.firingLifetime` with no
 * thread left to delete are reclaimed.
 *
 * Metrics (`metrics`): `llm4s.agent.schedule.firings`, `.missed`, `.lateness`, `.redrives`, `.ticks` and
 * `.unreadable` ([[org.llm4s.agent.metrics.AgentMetrics AgentMetrics]]).
 */
@Experimental
final class RunScheduler(
  store: ScheduleStore,
  submitter: RunSubmitter,
  runtime: GraphRuntime,
  settings: SchedulerSettings = SchedulerSettings.default,
  metrics: MetricsCollector = MetricsCollector.noop
):
  import RunScheduler.*

  private val meter    = new ScheduleMetrics(metrics)
  private val stopping = new CountDownLatch(1)
  private val loop     = new AtomicReference[Option[Thread]](None)

  /** The unreadable schedules this scheduler has warned of: each is logged once, and counted on every tick. */
  private val warnedUnreadable = java.util.concurrent.ConcurrentHashMap.newKeySet[(Option[TenantId], ScheduleId)]()

  // a firing is re-driven only while younger than half the ticket lifetime: past that, every dead claimant's firing
  // would be abandoned unrun
  if settings.redriveAfter >= submitter.settings.ticketLifetime / 2 then
    logger.warn(
      s"redriveAfter (${settings.redriveAfter}) is not below half the queue's ticketLifetime " +
        s"(${submitter.settings.ticketLifetime}): a firing whose claimant dies is abandoned rather than re-driven"
    )

  // ---- managing schedules ----

  /**
   * Stores `schedule` as a new schedule of its tenant, its next fire time the first after the store's now. Refused
   * with a `ValidationError` for a schedule that cannot fire (see the class doc), [[ScheduleError.Exists]] for an id
   * the tenant has, and [[ScheduleError.TooMany]] past `settings.maxSchedulesPerTenant`.
   */
  def create(schedule: Schedule): Result[Schedule] =
    for
      _       <- valid(schedule)
      now     <- store.now
      _       <- spaced(schedule.cron, schedule.zone, now)
      created <- store.create(schedule, schedule.cron.next(now, schedule.zone), settings.maxSchedulesPerTenant)
    yield created

  /**
   * Saves `schedule`, read at `schedule.revision`, over the stored one: [[ScheduleError.Conflict]] when another edit
   * came first (a firing never counts). When its cron expression or zone differ from the stored ones, or it was paused
   * and is not now, its next fire time becomes the first after the store's now; otherwise the stored one is kept.
   */
  def update(schedule: Schedule): Result[Schedule] =
    for
      _       <- valid(schedule)
      current <- store.schedule(schedule.tenantId, schedule.id)
      saved   <- saved(schedule, current)
    yield saved

  /** Pauses the tenant's schedule `id`: it is not due, and no firing is claimed, until [[resume]]. */
  def pause(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] =
    edited(tenantId, id)(s => Option.when(!s.paused)(s.withPaused(true)))

  /** Resumes the tenant's schedule `id`, its next fire time the first after the store's now: nothing is owed. */
  def resume(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] =
    edited(tenantId, id)(s => Option.when(s.paused)(s.withPaused(false)))

  /**
   * Removes the tenant's schedule `id`. Firings it already submitted run on (cancel them through
   * `RunSubmitter.cancel`); one claimed and not yet submitted is settled `Abandoned`; its firings stay until reclaimed.
   */
  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit] = store.delete(tenantId, id)

  /** The tenant's schedule `id`. */
  def schedule(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] = store.schedule(tenantId, id)

  /** Up to `limit` of the tenant's schedules by id, after `after`; only those bound to `thread` when it is set. */
  def schedules(
    tenantId: Option[TenantId],
    thread: Option[ThreadId] = None,
    after: Option[ScheduleId] = None,
    limit: Int = 100
  ): Result[Vector[Schedule]] = store.schedules(tenantId, thread, after, limit)

  /** Up to `limit` firings of the tenant's schedule `id`, newest fire time first. */
  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int = 100): Result[Vector[Firing]] =
    store.firings(tenantId, id, limit)

  /** Why `schedule` cannot be stored, as a `ValidationError`. */
  private def valid(schedule: Schedule): Result[Unit] =
    val tooLarge = Option.when(Submission.bytesOf(schedule.input) > submitter.settings.maxInputBytes)(
      s"a schedule's input of ${Submission.bytesOf(schedule.input)} bytes is longer than the queue's limit of " +
        s"${submitter.settings.maxInputBytes}"
    )
    Schedule.problems(schedule) ++ tooLarge match
      case Nil      => submitter.resolvable(schedule.tenantId, schedule.webhook)
      case problems => Left(ValidationError("schedule", problems))

  /**
   * Refuses `cron` in `zone` when two of its next 64 fire times after `now` are closer than `settings.minInterval`.
   */
  private def spaced(cron: CronExpression, zone: ZoneId, now: Instant): Result[Unit] =
    val times = Iterator.iterate(cron.next(now, zone))(cron.next(_, zone)).take(SpacingWindow).toVector
    times.zip(times.drop(1)).find((a, b) => JDuration.between(a, b).toNanos < settings.minInterval.toNanos) match
      case Some((a, b)) =>
        Left(
          ValidationError(
            "cron",
            s"'$cron' in $zone fires at $a and $b, closer than the minimum interval of ${settings.minInterval}"
          )
        )
      case None => Right(())

  /** `edited`, read at `current`'s revision, saved: rescheduled from the store's now when its cadence or pause changed. */
  private def saved(edited: Schedule, current: Schedule): Result[Schedule] =
    val cadence = edited.cron != current.cron || edited.zone != current.zone
    val resumed = current.paused && !edited.paused
    val next: Result[Option[Instant]] =
      if !cadence && !resumed then Right(None)
      else
        for
          now <- store.now
          _   <- if cadence then spaced(edited.cron, edited.zone, now) else Right(())
        yield Some(edited.cron.next(now, edited.zone))
    next.flatMap(store.update(edited, _))

  /**
   * The tenant's schedule `id` with `change` applied, read and saved again while another edit keeps landing in
   * between (a few times); as it is when `change` has nothing to do.
   */
  private def edited(tenantId: Option[TenantId], id: ScheduleId)(change: Schedule => Option[Schedule]) =
    @tailrec def attempt(left: Int): Result[Schedule] =
      store.schedule(tenantId, id).flatMap(current => change(current).fold(Right(current))(saved(_, current))) match
        case Left(_: ScheduleError.Conflict) if left > 1 => attempt(left - 1)
        case other                                       => other
    attempt(EditAttempts)

  // ---- the loop ----

  /** Starts ticking on a virtual thread: at once, then every `settings.tickInterval`, with jitter. Once only. */
  def start(): Unit =
    if stopping.getCount > 0 then
      val thread = Thread.ofVirtual().unstarted(() => ticking())
      if loop.compareAndSet(None, Some(thread)) then
        thread.setName("llm4s-scheduler")
        thread.start()
        logger.info("Run scheduler started")

  /**
   * Stops the loop: a tick in progress stops between schedules, and this waits up to `settings.tickInterval` for it.
   * A firing it had claimed and not settled is taken up by another scheduler after `settings.redriveAfter`.
   */
  def shutdown(): Unit =
    stopping.countDown()
    loop.get.foreach(t => Try(t.join(JDuration.ofNanos(settings.tickInterval.toNanos))))

  /** The loop's thread once [[start]] has run: a test joins it after [[shutdown]]. */
  private[service] def loopThread: Option[Thread] = loop.get

  private def stopRequested: Boolean = stopping.getCount == 0

  private def ticking(): Unit =
    while !stopRequested do
      // a tick that throws - a third-party store's - is logged and the loop goes on
      Try(tick()).failed.foreach(thrown => logger.warn(s"A scheduler tick threw: $thrown", thrown))
      val jitter = 1.0 + (Random.nextDouble() - 0.5) * 0.4
      Try(stopping.await((settings.tickInterval.toNanos * jitter).toLong, TimeUnit.NANOSECONDS))

  /**
   * One tick (decision 6): fire every due schedule, re-drive every stale firing, delete the fresh threads past their
   * deadline, then reclaim old firings. Answers the
   * error of the read of what is due, the one failure that stops a tick; every other failure is logged and left for
   * the next tick, its firing unsettled.
   */
  private[service] def tick(): Result[Unit] =
    val pass = store.due(settings.redriveAfter, settings.batchSize).map { due =>
      due.unreadable.foreach { u =>
        meter.unreadable()
        // logged once per schedule by this scheduler: it stays due, and is counted, on every tick
        if warnedUnreadable.add(u.tenantId -> u.id) then
          logger.warn(
            s"Skipped schedule '${u.id.value}' of tenant ${u.tenantId.fold("(none)")(_.value)}: it cannot be read " +
              s"(${u.problem}); an instance that can read it will fire it. Counted on every tick " +
              "(llm4s.agent.schedule.unreadable), logged once"
          )
      }
      due.schedules.iterator.takeWhile(_ => !stopRequested).foreach(fire(_, due.now))
      due.unsettled.iterator.takeWhile(_ => !stopRequested).foreach(redrive(_, due.now))
      deleteThreads()
      reclaim()
    }
    meter.ticked(pass.isLeft)
    pass.left.foreach(e => logger.warn(s"A scheduler tick could not read the due schedules: ${e.message}"))
    pass

  /**
   * Claims `schedule`'s next fire time, read due at the store's `now`, moving it on to the first fire time after
   * `now`, and submits or skips it (decisions 2 to 4).
   */
  private def fire(schedule: Schedule, now: Instant): Unit =
    schedule.nextFireAt.foreach { fireAt =>
      val (next, missed) = passedOver(schedule, fireAt, now)
      val thread = schedule.target match
        case ScheduleTarget.Thread(t)      => t
        case ScheduleTarget.FreshThread(_) => ThreadId(s"schedule-${schedule.id.value}-${UUID.randomUUID()}")
      store.claim(schedule, fireAt, next, thread, missed) match
        case Left(error) =>
          logger.warn(s"Claiming a firing of schedule '${schedule.id.value}' failed: ${error.message}")
        // another instance claimed it, or the schedule changed since it was read: the next tick reads it again
        case Right(None) => ()
        case Right(Some(ClaimedFiring(current, firing))) =>
          meter.missed(firing.agentId, firing.missed)
          if tooLate(current, firing) then settle(firing, FiringOutcome.SkippedMissed): Unit
          else submit(current, firing): Unit
    }

  /**
   * The first fire time of `schedule` after `now`, and how many fire times after `fireAt` it passes over, counted up
   * to [[MaxMissed]] (decision 3).
   */
  private def passedOver(schedule: Schedule, fireAt: Instant, now: Instant): (Instant, Int) =
    @tailrec def count(t: Instant, n: Int): (Instant, Int) =
      if t.isAfter(now) then (t, n)
      else if n >= MaxMissed then (schedule.cron.next(now, schedule.zone), n)
      else count(schedule.cron.next(t, schedule.zone), n + 1)
    count(schedule.cron.next(fireAt, schedule.zone), 0)

  /** Whether `firing`, claimed by the store's clock, is later than `schedule`'s `Skip(lateAfter)` allows. */
  private def tooLate(schedule: Schedule, firing: Firing): Boolean = schedule.missed match
    case MissedFirings.FireOnce => false
    case MissedFirings.Skip(lateAfter) =>
      JDuration.between(firing.fireAt, firing.claimedAt).toNanos > lateAfter.toNanos

  /**
   * Takes up `firing`, left unsettled: submits it again under its key, with its schedule's current input, while it
   * is younger than half the ticket lifetime; settles it `Abandoned` when it is older, or its schedule is gone or was
   * created again under its id since the claim.
   */
  private def redrive(firing: Firing, now: Instant): Unit =
    val age = JDuration.between(firing.claimedAt, now).toNanos
    if age >= (submitter.settings.ticketLifetime / 2).toNanos then settle(firing, FiringOutcome.Abandoned): Unit
    else
      // counted once the re-drive has settled the firing: one that failed and is left for the next is not
      val redriven = store.schedule(firing.tenantId, firing.scheduleId) match
        // deleted and created again under the same id since the claim: another schedule, whose input is not this
        // firing's to run
        case Right(schedule) if schedule.createdAt.exists(_.isAfter(firing.claimedAt)) =>
          settle(firing, FiringOutcome.Abandoned)
          false
        // a claimant that died between its claim and settling a too-late firing skipped leaves it to be skipped here
        case Right(schedule) if tooLate(schedule, firing) => settle(firing, FiringOutcome.SkippedMissed)
        case Right(schedule)                              => submit(schedule, firing)
        // nothing to re-drive: the input went with the schedule
        case Left(_: ScheduleError.NotFound) =>
          settle(firing, FiringOutcome.Abandoned)
          false
        case Left(error) =>
          logger.warn(s"Re-driving a firing of schedule '${firing.scheduleId.value}' failed: ${error.message}")
          false
      if redriven then meter.redriven(firing.agentId)

  /**
   * Submits `firing` with `schedule`'s input under the firing's key, on the firing's thread, as its agent and tenant,
   * and settles it with what the queue answered - or leaves it unsettled, for a re-drive, when the queue failed in a
   * way a later call may not. Answers whether this call settled it.
   */
  private def submit(schedule: Schedule, firing: Firing): Boolean =
    val policy = schedule.target match
      case ScheduleTarget.Thread(_)      => schedule.busy
      case ScheduleTarget.FreshThread(_) => BusyThreadPolicy.Reject
    lazy val answer = submitter.queued(
      firing.threadId,
      firing.agentId,
      schedule.input,
      firing.tenantId,
      policy,
      Some(submissionKey(firing)),
      None,
      Submission.DefaultPriority,
      schedule.webhook
    )
    schedule.input match
      // the store could not open it here (its key is another instance's): a scheduler that can re-drives the firing
      case QueuedInput.Unreadable(problem) =>
        logger.warn(
          s"Left a firing of schedule '${firing.scheduleId.value}' unsettled: its input cannot be read here ($problem)"
        )
        false
      case _ => outcome(firing, answer)

  /** Settles `firing` with what the queue answered its submit, or leaves it for a re-drive; whether it settled it. */
  private def outcome(firing: Firing, answer: Result[Ticket]): Boolean =
    answer match
      case Right(ticket) => settle(firing, FiringOutcome.Submitted(ticket.entryId))
      // the claimant submitted before it died, and the schedule was edited since: that entry is the firing's
      case Left(QueueError.SubmissionKeyReused(_, entryId)) => settle(firing, FiringOutcome.Submitted(entryId))
      case Left(_: GraphError.ThreadBusy)                   => settle(firing, FiringOutcome.SkippedBusy)
      case Left(error) if transient(error) =>
        logger.warn(
          s"Submitting a firing of schedule '${firing.scheduleId.value}' failed; it will be re-driven: ${error.message}"
        )
        false
      case Left(error) => settle(firing, FiringOutcome.Refused(error.message))

  /**
   * Settles `firing` with `outcome`, counting it when the store answers it settled with `outcome`, and answers whether
   * the store did.
   *
   * Two known limits of a claimant that stalls past `settings.redriveAfter` while another scheduler re-drives its
   * firing. Neither makes more than one run of a fire time, since both submit under its one key:
   *
   *  - '''Metrics.''' A store answers a firing settled already as it stands, so the two settling it alike (the
   *    stalled claimant's submit finding the re-driver's entry, `Ticket.existing`) may both count it: the metrics are
   *    a close count, the firings themselves exact.
   *  - '''The record.''' The first settle wins, so the stalled claimant's outcome can stand for a run the re-driver
   *    queued: a thread-bound `Reject` schedule whose claimant found the thread busy, then settles `SkippedBusy`
   *    after the re-driver found it free and submitted, has one run and a `SkippedBusy` record. A settle that reports
   *    whether it won is an SPI change, left to the durable stores' slice.
   */
  private def settle(firing: Firing, outcome: FiringOutcome): Boolean =
    store.settle(firing, outcome) match
      case Right(stored) if stored.outcome.contains(outcome) =>
        meter.settled(stored.agentId, outcome)
        (outcome, stored.settledAt) match
          case (_: FiringOutcome.Submitted, Some(at)) =>
            meter.lateness(stored.agentId, math.max(0L, JDuration.between(stored.fireAt, at).toNanos).nanos)
          case _ => ()
        true
      case Right(_) => false
      case Left(error) =>
        logger.warn(
          s"Settling a firing of schedule '${firing.scheduleId.value}' failed; it will be re-driven: ${error.message}"
        )
        false

  /**
   * Deletes the threads of fresh-thread firings past their deadline, a batch a tick, earliest deadline first. A
   * thread with an open entry is left as it is, for a later tick: deleting it would cancel that entry. A thread never
   * made (its firing abandoned before a submit) is recorded deleted too: the runtime answers an unknown thread's
   * delete as done.
   */
  private def deleteThreads(): Unit =
    store.threadsToDelete(settings.batchSize) match
      case Left(error)    => logger.warn(s"Listing fresh threads to delete failed: ${error.message}")
      case Right(firings) => firings.iterator.takeWhile(_ => !stopRequested).foreach(deleteThread)

  private def deleteThread(firing: Firing): Unit =
    val deleted = submitter.queue.openEntries(firing.tenantId, firing.threadId).flatMap { open =>
      if open.nonEmpty then Right(())
      else
        submitter
          .deleteThread(runtime, firing.tenantId, firing.threadId, settings.deleteTimeout)
          .flatMap(_ => store.threadDeleted(firing))
    }
    deleted.left.foreach(error =>
      logger.warn(
        s"Deleting thread '${firing.threadId.value}' of schedule '${firing.scheduleId.value}' failed; it is tried " +
          s"again next tick: ${error.message}"
      )
    )

  /** Reclaims settled firings past `settings.firingLifetime`, a batch at a time. */
  private def reclaim(): Unit =
    @tailrec def next(): Unit =
      store.reclaim(settings.firingLifetime, settings.batchSize) match
        case Right(n) if n == settings.batchSize && !stopRequested => next()
        case Right(_)                                              => ()
        case Left(error) => logger.warn(s"Reclaiming settled firings failed: ${error.message}")
    next()

@Experimental
object RunScheduler:

  private val logger = LoggerFactory.getLogger(classOf[RunScheduler])

  /** The submission keys `RunSubmitter.submit` refuses: llm4s's own, a scheduled firing's among them. */
  private[service] val ReservedKeyPrefix: String = "llm4s:"

  /** The most fire times a firing counts as passed over (decision 3). */
  private[service] val MaxMissed: Int = 1000

  /** How many of a schedule's next fire times `minInterval` is judged over (decision 7). */
  private val SpacingWindow: Int = 64

  /** How many times pause and resume read and save again when another edit lands in between. */
  private val EditAttempts: Int = 5

  /** The key `firing` is submitted under: `llm4s:schedule:<scheduleId>:<fire time's epoch second>`. */
  private[service] def submissionKey(firing: Firing): SubmissionKey =
    SubmissionKey.unsafe(s"${ReservedKeyPrefix}schedule:${firing.scheduleId.value}:${firing.fireAt.getEpochSecond}")

  /**
   * Whether a failed submit may succeed if made again, so its firing is left for a re-drive rather than settled
   * `Refused`: the store could not be reached, or did not say whether it wrote.
   */
  private def transient(error: LLMError): Boolean = error match
    case _: GraphError.CommitOutcomeUnknown                     => true
    case _: GraphError.StoreCorrupt | _: GraphError.StoreClosed => false
    case other                                                  => other.isRetryable
