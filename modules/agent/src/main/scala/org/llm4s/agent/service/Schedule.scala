package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.time.{ Instant, ZoneId, ZoneOffset }
import scala.concurrent.duration.*

/**
 * A schedule's id (#2446, decision 1 of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`): chosen by the
 * caller, unique within its tenant, so a deployment script that creates a schedule can run again and be refused
 * ([[ScheduleError.Exists]]) rather than make a second one. 1 to 64 characters of `A-Z a-z 0-9 _ . -`.
 */
opaque type ScheduleId = String

@Experimental
object ScheduleId:

  /** The longest id accepted. */
  val MaxLength: Int = 64

  private val Pattern = "[A-Za-z0-9_.-]{1,64}".r

  /** `value` as an id; a `ValidationError` unless it is 1 to 64 characters of `A-Z a-z 0-9 _ . -`. */
  def of(value: String): Result[ScheduleId] =
    if Pattern.matches(value) then Right(value)
    else Left(ValidationError("scheduleId", s"'$value' must be 1 to $MaxLength characters of A-Z a-z 0-9 _ . -"))

  /** An id known to be valid, unchecked: a store reading back what it stored. */
  private[llm4s] def unsafe(value: String): ScheduleId = value

  extension (id: ScheduleId) def value: String = id

  /**
   * By the id's characters, compared as ASCII bytes (`-` `.` digits, upper case, `_`, lower case; `COLLATE "C"` in SQL),
   * never by a locale's collation: the order [[ScheduleStore.schedules]] pages in.
   */
  given Ordering[ScheduleId] = Ordering.String

/**
 * The thread a schedule's firings run on (decision 4).
 *
 *  - `Thread(threadId)`: every firing continues the one thread, creating it on the first; the schedule's
 *    [[BusyThreadPolicy]] decides what a firing does while the thread is busy.
 *  - `FreshThread(keepFor)`: each firing runs on a new thread, its id chosen when the firing is claimed. `keepFor`
 *    after the claim, once the firing's entry has closed, the thread is deleted; `None` keeps it.
 */
@Experimental
enum ScheduleTarget:
  case Thread(threadId: ThreadId)
  case FreshThread(keepFor: Option[FiniteDuration])

/**
 * What a schedule does with fire times that passed while no scheduler ran (decision 3). Either way an outage of any
 * length produces at most one run, and every fire time is recorded.
 *
 *  - `FireOnce`, the default: the first fire time not yet dealt with runs, however late; the ones after it, up to now,
 *    are passed over and counted on its firing ([[Firing.missed]]).
 *  - `Skip(lateAfter)`: as `FireOnce` while the fire time is at most `lateAfter` late; a later one is recorded
 *    [[FiringOutcome.SkippedMissed]] and does not run.
 */
@Experimental
enum MissedFirings:
  case FireOnce
  case Skip(lateAfter: FiniteDuration)

/**
 * A scheduled run (#2446, decision 1): agent `agentId` is started with `input` at each time `cron` names in `zone`, on
 * the thread `target` names, as tenant `tenantId`.
 *
 * Build one with [[Schedule.apply]] and the `with*` setters; a [[ScheduleStore]] fills in the rest:
 *
 *  - `revision`: 0 until the schedule is stored, then the number the store gave its latest version: each update moves
 *    it on, a claim of a fire time never does. An update is a compare-and-set on it ([[ScheduleStore.update]]), so
 *    two edits from one read conflict while an edit never conflicts with the scheduler. A key's revisions never
 *    repeat, across a delete and a create again.
 *  - `createdAt`, `updatedAt`: when the store created and last updated it, by the store's clock.
 *  - `nextFireAt`: the next fire time no instance has claimed yet; each claim moves it on.
 *
 * `paused` is set with [[withPaused]]: a paused schedule is never due and never claimed.
 *
 * `webhook` names the endpoint each firing's entry tells when it closes (decision 7, #2447): copied onto the firing's
 * submission, so a firing that makes no entry (skipped, abandoned, refused) sends none. `RunScheduler.create` and
 * `update` refuse a name the submitter's resolver does not know for the schedule's tenant, as `RunSubmitter.submit`
 * does; only the name is stored.
 */
@Experimental
final case class Schedule private (
  id: ScheduleId,
  tenantId: Option[TenantId],
  agentId: AgentId,
  cron: CronExpression,
  zone: ZoneId,
  target: ScheduleTarget,
  input: QueuedInput,
  busy: BusyThreadPolicy,
  missed: MissedFirings,
  webhook: Option[WebhookName],
  paused: Boolean,
  revision: Long,
  createdAt: Option[Instant],
  updatedAt: Option[Instant],
  nextFireAt: Option[Instant]
):
  def withAgentId(a: AgentId): Schedule             = copy(agentId = a)
  def withCron(c: CronExpression): Schedule         = copy(cron = c)
  def withZone(z: ZoneId): Schedule                 = copy(zone = z)
  def withTarget(t: ScheduleTarget): Schedule       = copy(target = t)
  def withInput(i: QueuedInput): Schedule           = copy(input = i)
  def withBusy(b: BusyThreadPolicy): Schedule       = copy(busy = b)
  def withMissed(m: MissedFirings): Schedule        = copy(missed = m)
  def withWebhook(w: WebhookName): Schedule         = copy(webhook = Some(w))
  def withWebhook(w: Option[WebhookName]): Schedule = copy(webhook = w)
  def withTenantId(t: TenantId): Schedule           = copy(tenantId = Some(t))
  def withTenantId(t: Option[TenantId]): Schedule   = copy(tenantId = t)
  def withPaused(p: Boolean): Schedule              = copy(paused = p)

  /** This schedule as a store holds it: its revision, times and next fire time the store's. */
  private[llm4s] def stored(
    revision: Long,
    createdAt: Instant,
    updatedAt: Instant,
    nextFireAt: Instant
  ): Schedule =
    copy(revision = revision, createdAt = Some(createdAt), updatedAt = Some(updatedAt), nextFireAt = Some(nextFireAt))

  /**
   * This stored schedule as a claim leaves it: its next fire time moved, its revision and `updatedAt` kept, so a
   * person's edit read before the claim still goes through ([[ScheduleStore.update]]).
   */
  private[llm4s] def claimedUpTo(next: Instant): Schedule = copy(nextFireAt = Some(next))

@Experimental
object Schedule:

  /**
   * A schedule not yet stored: revision 0, no times. By default each firing runs on a fresh thread kept for 7 days,
   * in UTC, as no tenant, a busy thread refusing it, a missed fire time run once, late, and no webhook told of it.
   */
  def apply(
    id: ScheduleId,
    agentId: AgentId,
    cron: CronExpression,
    input: QueuedInput,
    target: ScheduleTarget = ScheduleTarget.FreshThread(Some(7.days)),
    tenantId: Option[TenantId] = None,
    zone: ZoneId = ZoneOffset.UTC,
    busy: BusyThreadPolicy = BusyThreadPolicy.Reject,
    missed: MissedFirings = MissedFirings.FireOnce,
    webhook: Option[WebhookName] = None
  ): Schedule =
    new Schedule(id, tenantId, agentId, cron, zone, target, input, busy, missed, webhook, false, 0L, None, None, None)

  /**
   * Why `schedule` cannot be created or saved, empty when it can (decision 4 and the review of slice C3): its input
   * must be a `QueuedInput.Start`, since every firing starts a turn; a thread-bound schedule's thread must not be one
   * the agent worker reserves; and a fresh thread's `keepFor` and a `Skip`'s `lateAfter` must be zero or more and a
   * whole number of microseconds, the unit the durable stores keep them in, so a stored schedule reads back exactly as
   * it was given rather than silently cut short. `RunScheduler.create` and `update` refuse a schedule with any.
   */
  private[llm4s] def problems(schedule: Schedule): List[String] =
    def duration(name: String, d: FiniteDuration): Option[String] =
      if d.length < 0 then Some(s"$name must not be negative, was $d")
      else if d.toNanos % 1000L != 0L then
        Some(s"$name must be a whole number of microseconds, was $d: stores keep it in microseconds")
      else None
    val input = schedule.input match
      case QueuedInput.Start(_) => None
      case other => Some(s"a schedule's input must start a turn (QueuedInput.Start), was a ${other.kind} input")
    val thread = schedule.target match
      case ScheduleTarget.Thread(t) if ThreadId.isReserved(t) => Some(ThreadId.reservedError(t).message)
      case _                                                  => None
    val keepFor = schedule.target match
      case ScheduleTarget.FreshThread(Some(keep)) => duration("keepFor", keep)
      case _                                      => None
    val lateAfter = schedule.missed match
      case MissedFirings.Skip(late) => duration("lateAfter", late)
      case MissedFirings.FireOnce   => None
    List(input, thread, keepFor, lateAfter).flatten

/**
 * What became of one fire time (decision 2), recorded when its firing is settled.
 *
 *  - `Submitted(entryId)`: the firing's run was queued as entry `entryId`.
 *  - `SkippedBusy`: the schedule's thread was busy and its policy is `Reject`.
 *  - `SkippedMissed`: the fire time was later than the schedule's `Skip(lateAfter)` allows.
 *  - `Abandoned`: the firing was left unsubmitted for too long to submit it safely - its submission key may no
 *    longer be held - or its schedule was deleted before it was submitted, taking its input with it. Its claimant may
 *    have submitted it before it died.
 *  - `Refused(message)`: the queue refused the submission for any other reason, with its message.
 */
@Experimental
enum FiringOutcome:
  case Submitted(entryId: EntryId)
  case SkippedBusy
  case SkippedMissed
  case Abandoned
  case Refused(message: String)

/**
 * One fire time of a schedule, claimed by one instance (decision 2): the store holds one per
 * `(tenantId, scheduleId, fireAt)`, so a fire time is claimed once across the fleet.
 *
 *  - `threadId`: the thread the firing runs on, fixed when it is claimed, so a firing taken up again after its
 *    claimant died runs on the same one.
 *  - `claimedAt`: when it was claimed, by the store's clock.
 *  - `missed`: how many later fire times this firing passed over (decision 3).
 *  - `outcome`, `settledAt`: what became of it and when, by the store's clock; `None` until it is settled.
 *  - `deleteThreadAt`: for a fresh-thread schedule with a `keepFor`, when its thread is to be deleted - `keepFor`
 *    after the claim, or 2262-04-11T23:47:16.854775Z, the latest time a store keeps, when that is earlier - until
 *    the thread has been deleted ([[ScheduleStore.threadDeleted]]); `None` otherwise, and `None` once the firing is
 *    settled `SkippedMissed` or `Refused`, which never made a thread. `Abandoned` keeps it: its claimant may have
 *    submitted before it died.
 */
@Experimental
final case class Firing private (
  scheduleId: ScheduleId,
  tenantId: Option[TenantId],
  agentId: AgentId,
  fireAt: Instant,
  threadId: ThreadId,
  claimedAt: Instant,
  missed: Int,
  outcome: Option[FiringOutcome],
  settledAt: Option[Instant],
  deleteThreadAt: Option[Instant]
):

  /** This firing settled with `outcome` at `at`: with no thread to delete when the outcome made none. */
  private[llm4s] def settled(outcome: FiringOutcome, at: Instant): Firing =
    val deleteAt = outcome match
      case FiringOutcome.SkippedMissed | FiringOutcome.Refused(_) => None
      case _                                                      => deleteThreadAt
    copy(outcome = Some(outcome), settledAt = Some(at), deleteThreadAt = deleteAt)

  /** This firing with its thread deleted: nothing left to delete. */
  private[llm4s] def threadGone: Firing = copy(deleteThreadAt = None)

@Experimental
object Firing:

  /**
   * The firing a claim of `schedule`'s fire time `fireAt` records, at `claimedAt`: its thread to be deleted `keepFor`
   * after the claim when the schedule's target is a `FreshThread` with one.
   */
  private[llm4s] def claimed(
    schedule: Schedule,
    fireAt: Instant,
    threadId: ThreadId,
    claimedAt: Instant,
    missed: Int
  ): Firing =
    val deleteAt = schedule.target match
      // past the latest time a store keeps, the thread is deleted at it (ScheduleStore's contract)
      case ScheduleTarget.FreshThread(Some(keepFor)) =>
        val at = claimedAt.plusNanos(keepFor.toNanos)
        Some(if at.isAfter(ScheduleStore.LatestTime) then ScheduleStore.LatestTime else at)
      case _ => None
    new Firing(
      schedule.id,
      schedule.tenantId,
      schedule.agentId,
      fireAt,
      threadId,
      claimedAt,
      missed,
      None,
      None,
      deleteAt
    )

  /** A firing as a store read it back. */
  private[llm4s] def stored(
    scheduleId: ScheduleId,
    tenantId: Option[TenantId],
    agentId: AgentId,
    fireAt: Instant,
    threadId: ThreadId,
    claimedAt: Instant,
    missed: Int,
    outcome: Option[FiringOutcome],
    settledAt: Option[Instant],
    deleteThreadAt: Option[Instant]
  ): Firing =
    new Firing(scheduleId, tenantId, agentId, fireAt, threadId, claimedAt, missed, outcome, settledAt, deleteThreadAt)
