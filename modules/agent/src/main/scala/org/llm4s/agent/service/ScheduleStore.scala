package org.llm4s.agent.service

import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.types.Result

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/**
 * What a scheduler's tick has to do (decision 6): the store's `now`, the schedules due by it - not paused, their next
 * fire time at or before `now`, oldest first, then by tenant and id - and the firings left unsettled for longer than
 * the tick's `redriveAfter`, oldest claim first, then by tenant, schedule id and fire time.
 *
 * `unreadable` names the due schedules the store holds but cannot read back - a zone id this JVM does not know, a
 * cron expression or input this build cannot parse - each with why (decision 5: "an instance whose JVM does not know
 * the id leaves that schedule to the others and counts an error"). A scheduler skips them and counts them; one
 * unreadable row never fails the whole call. Empty for a store that holds schedules as values, as the in-memory one
 * does.
 */
@Experimental
final case class DueSchedules(
  now: Instant,
  schedules: Vector[Schedule],
  unsettled: Vector[Firing],
  unreadable: Vector[UnreadableSchedule] = Vector.empty
)

/**
 * A due schedule a store holds but cannot read back ([[DueSchedules.unreadable]]): its tenant and id, which a store
 * can always read, and `problem`, why the rest cannot be read. It stays due, and stays in the store, until an
 * instance that can read it fires it or a caller deletes or replaces it.
 */
@Experimental
final case class UnreadableSchedule(tenantId: Option[TenantId], id: ScheduleId, problem: String)

/**
 * A won claim ([[ScheduleStore.claim]]): the `firing` it recorded, and the `schedule` as the claim left it, read in
 * the claim's own step. The firing is submitted with this schedule's input, never with that of the read the claim
 * was made from, so an edit that landed between the read and the claim is the one that runs.
 */
@Experimental
final case class ClaimedFiring(schedule: Schedule, firing: Firing)

/**
 * The schedules of scheduled runs and the firings they made (#2446, decisions 1, 2 and 6 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`), in the database that holds the run queue. Like
 * [[RunQueue]] it is a separate SPI: no transaction spans a firing and the queue entry it submits. A fire time
 * happens once because it is claimed here, in one step, before anything is submitted for it.
 *
 * Implementations must be safe to call from several threads and processes, and must:
 *
 *  - '''judge time by the store's clock''' ([[now]]): a schedule's created and updated times, what is due, a claim's
 *    time, a settle's time and every age are the store's, never the caller's, so hosts whose clocks disagree agree
 *    on what is due (Stage 5 rule 1);
 *  - '''create''' a schedule under its `(tenantId, id)`, which is unique: a second create of the id in the tenant is
 *    refused ([[org.llm4s.agent.service.ScheduleError.Exists]]) and leaves the first as it was; a tenant's schedules are counted in the
 *    create's own transaction (or under its lock), so of concurrent creates no more succeed than `maxPerTenant`
 *    allows ([[org.llm4s.agent.service.ScheduleError.TooMany]]); a refusal for an existing id comes before one for the count; and never
 *    reuse a revision of the key: a schedule created again after a delete starts above the last revision the
 *    deleted one reached, so an update read from the deleted one is a [[org.llm4s.agent.service.ScheduleError.Conflict]] rather than
 *    overwriting the new one;
 *  - '''update''' a schedule only from the revision it was read at: a compare-and-set, each success giving it the next
 *    revision ([[org.llm4s.agent.service.ScheduleError.Conflict]] otherwise), so of two edits from one read the second is refused; and keep
 *    the stored next fire time unless the update names one, so an edit never conflicts with a claim and never puts
 *    the schedule back on a fire time already claimed: a person's edit never loses to the scheduler; an update that
 *    names a next fire time at or before one of the schedule's firings is a [[org.llm4s.agent.service.ScheduleError.Conflict]] too, in the
 *    update's own step, so a reschedule computed before a claim cannot rewind onto it;
 *  - '''scope by tenant''' (rule 9): [[create]], [[update]], [[delete]], [[schedule]], [[schedules]] and [[firings]]
 *    answer for the caller's tenant only (`None` and `Some` differ), another tenant's schedule being
 *    [[org.llm4s.agent.service.ScheduleError.NotFound]]; [[due]], [[claim]], [[settle]], [[threadsToDelete]], [[threadDeleted]] and
 *    [[reclaim]] are the operator's, store-wide;
 *  - '''claim''' a fire time in one step ([[claim]]): only while the schedule exists, is not paused and its next
 *    fire time, its target, its cron expression and its zone are still the ones the caller read, insert the firing, keyed `(tenantId, scheduleId, fireAt)`,
 *    move the schedule's next fire time on, and answer the schedule as it then stands; never moving its revision; so
 *    of any number of concurrent claims of one fire time, from any number of processes, exactly one succeeds;
 *  - '''copy inputs''': a schedule's input is held as written and answered as a copy, so changing an input a caller
 *    passed or was answered changes nothing stored;
 *  - '''settle''' a firing once: the first settle's outcome is kept and later ones change nothing;
 *  - '''keep firings''' until [[reclaim]] removes them, after their schedule is deleted too: never one that is
 *    unsettled, nor one whose thread is still to be deleted;
 *  - '''keep what they are given exactly''', refusing up front with a `ValidationError` what they could not: a
 *    `keepFor` or `Skip(lateAfter)` that is not a whole number of microseconds (the unit SQL stores keep durations
 *    in), in [[create]] or [[update]]; and a next fire time that is not a whole microsecond, or is outside
 *    1677-09-21T00:12:43.145225Z to 2262-04-11T23:47:16.854775Z (the whole microseconds epoch nanoseconds in a `Long`
 *    hold), in [[create]], [[update]] or [[claim]]. A fresh thread whose `keepFor` reaches past the latest of those
 *    times is to be deleted at it ([[Firing.deleteThreadAt]]), so a long `keepFor` can stand for "keep for ever".
 *
 * `ScheduleStoreContract` in `llm4s-agent-testkit` is the executable form of this contract.
 */
@Experimental
trait ScheduleStore:

  /** The store's time: what every time this store records and every age it judges is measured by. */
  def now: Result[Instant]

  /**
   * Stores `schedule` as a new schedule of its tenant, at revision 1 - or, when the tenant had a schedule of the id
   * that was deleted, one above the last revision that one reached - created and updated now by the store's clock,
   * its next fire time `nextFireAt`, and answers it as stored. Refused with [[org.llm4s.agent.service.ScheduleError.Exists]] when the tenant
   * has a schedule of the id, and otherwise with [[org.llm4s.agent.service.ScheduleError.TooMany]] when it already has `maxPerTenant`.
   */
  def create(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule]

  /**
   * Replaces the tenant's schedule of `schedule.id` with `schedule`, if the stored one is still at
   * `schedule.revision`: answers it at the next revision, updated now by the store's clock, its creation time kept.
   * Its next fire time is `nextFireAt` when set - an edit of the cron expression or the zone passes the recomputed
   * one - and otherwise the stored one, whatever `schedule.nextFireAt` says, so an edit of the input or the other
   * fields never conflicts with a claim and never puts the schedule back on a fire time already claimed.
   * [[org.llm4s.agent.service.ScheduleError.Conflict]], naming the stored revision, when the schedule has been updated since it was read (a
   * claim does not count), or when `nextFireAt` is set at or before the fire time of one of the schedule's firings,
   * already claimed: recompute it from a fresh read; [[org.llm4s.agent.service.ScheduleError.NotFound]] when the tenant has no schedule of the
   * id. The store keeps its own copy of the input: changing the caller's afterwards changes nothing stored.
   */
  def update(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule]

  /**
   * Removes the tenant's schedule `id`; [[org.llm4s.agent.service.ScheduleError.NotFound]] when there is none. Its firings stay until
   * reclaimed.
   */
  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit]

  /** The tenant's schedule `id`; [[org.llm4s.agent.service.ScheduleError.NotFound]] when there is none. */
  def schedule(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule]

  /**
   * Up to `limit` of the tenant's schedules, by id in the byte order of its ASCII characters (`COLLATE "C"` in SQL,
   * never a locale's collation; [[org.llm4s.agent.service.ScheduleId]]'s `Ordering`), after `after` when it is set; only those bound to `thread`
   * (`ScheduleTarget.Thread`) when it is set.
   */
  def schedules(
    tenantId: Option[TenantId],
    thread: Option[ThreadId],
    after: Option[ScheduleId],
    limit: Int
  ): Result[Vector[Schedule]]

  /**
   * Up to `limit` firings of the tenant's schedule `id`, newest fire time first, whether or not the schedule still
   * exists; empty when there are none.
   */
  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int): Result[Vector[Firing]]

  /**
   * The store's now, up to `limit` schedules due by it, and up to `limit` firings claimed more than `redriveAfter`
   * before it and not yet settled; see [[DueSchedules]]. A due schedule whose row cannot be read is answered in
   * [[DueSchedules.unreadable]], up to `limit` of them, and never fails the call or counts against the readable
   * schedules' `limit`: a store reads on past it, so rows that cannot be read never keep a readable schedule from firing.
   *
   * A store may bound what one call reads, so a call may return fewer than `limit` schedules while due ones remain. The
   * SQLite and PostgreSQL stores read at most 10 pages of `limit` rows in one call, whatever the table holds. When
   * rows that cannot be read fill every page, the readable schedules behind them are not returned, on this call or any
   * later one, until the unreadable rows are deleted or repaired: such a row stays due and is reported in
   * [[DueSchedules.unreadable]] on every call, but only `limit` of them, so an operator clears them over several
   * calls. The store logs a warning when the bound ends a read.
   */
  def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules]

  /**
   * Claims `schedule`'s fire time `fireAt` for one firing on `threadId` that passed over `missed` later fire times,
   * and moves the schedule's next fire time to `nextFireAt`, in one step: only while the stored schedule exists, is
   * not paused, its next fire time is still `fireAt`, its target still `schedule.target` (the one `threadId` was
   * chosen under), and its cron expression and zone still `schedule.cron` and `schedule.zone` (the cadence
   * `nextFireAt` was computed from), and no firing of `fireAt` exists. Answers the firing,
   * claimed now by the store's clock, with the schedule as the claim left it (its current input, which the firing
   * runs with), or `None` when another claim came first, or the schedule was paused, deleted, given another next
   * fire time, another target or another cron expression or zone since it was read: read it again and claim from
   * that. An edit of only the input or the other fields does not stop the claim. A claim leaves the
   * schedule's revision and `updatedAt` as they were. A `ValidationError` when `fireAt` is not
   * `schedule.nextFireAt`: only the next fire time the caller read can be claimed.
   */
  def claim(
    schedule: Schedule,
    fireAt: Instant,
    nextFireAt: Instant,
    threadId: ThreadId,
    missed: Int
  ): Result[Option[ClaimedFiring]]

  /**
   * Settles `firing` with `outcome`, now by the store's clock, and answers it as stored: a firing settled already
   * keeps its first outcome and is answered with it. [[org.llm4s.agent.service.ScheduleError.NotFound]] for a firing the store no longer
   * holds.
   */
  def settle(firing: Firing, outcome: FiringOutcome): Result[Firing]

  /**
   * Up to `limit` settled firings whose thread is due for deletion by the store's clock ([[Firing.deleteThreadAt]]),
   * earliest deadline first.
   */
  def threadsToDelete(limit: Int): Result[Vector[Firing]]

  /** Records that `firing`'s thread has been deleted, so it is no longer listed by [[threadsToDelete]]. */
  def threadDeleted(firing: Firing): Result[Unit]

  /**
   * Removes up to `limit` settled firings that have no thread left to delete and were settled `lifetime` or more ago,
   * by the store's clock, oldest first, and answers how many it removed. Never an unsettled firing.
   */
  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int]

private[llm4s] object ScheduleStore:

  /**
   * The most pages of `limit` rows one `due` call reads in the SQLite and PostgreSQL stores, so a call reads at most
   * `DuePages * limit` due rows however many the table holds.
   */
  private[llm4s] val DuePages: Int = 10

  /**
   * The latest time a store keeps: the last whole microsecond that epoch nanoseconds in a `Long` hold, so the SQLite
   * store's nanoseconds and the PostgreSQL store's microseconds both keep it exactly.
   */
  private[llm4s] val LatestTime: Instant = Instant.parse("2262-04-11T23:47:16.854775Z")

  /** The earliest time a store keeps: the first whole microsecond that epoch nanoseconds in a `Long` hold. */
  private[llm4s] val EarliestTime: Instant = Instant.parse("1677-09-21T00:12:43.145225Z")

  /**
   * Why `schedule`, to be stored with next fire time `nextFireAt` (the stored one when `None`), cannot be stored
   * exactly: every store refuses it before it writes.
   */
  private[llm4s] def refusal(schedule: Schedule, nextFireAt: Option[Instant]): Option[ValidationError] =
    def notWhole(d: FiniteDuration) = d.toNanos % 1000L != 0L
    val keepFor = schedule.target match
      case ScheduleTarget.FreshThread(Some(keep)) if notWhole(keep) =>
        Some(ValidationError("keepFor", s"$keep is not a whole number of microseconds"))
      case _ => None
    val lateAfter = schedule.missed match
      case MissedFirings.Skip(late) if notWhole(late) =>
        Some(ValidationError("lateAfter", s"$late is not a whole number of microseconds"))
      case _ => None
    keepFor.orElse(lateAfter).orElse(nextFireAt.flatMap(unkept))

  /** `body`, unless `refused` is set: then the refusal, and nothing written. */
  private[llm4s] def unless[A](refused: Option[ValidationError])(body: => Result[A]): Result[A] =
    refused.fold(body)(Left(_))

  /**
   * The refusal of a next fire time a store cannot keep exactly - not a whole microsecond, or outside [[EarliestTime]]
   * to [[LatestTime]] - which every store answers.
   */
  private[llm4s] def unkept(nextFireAt: Instant): Option[ValidationError] =
    if nextFireAt.getNano % 1000 != 0 then
      Some(ValidationError("nextFireAt", s"$nextFireAt is not a whole microsecond, as a schedule store keeps times"))
    else if nextFireAt.isBefore(EarliestTime) || nextFireAt.isAfter(LatestTime) then
      Some(
        ValidationError(
          "nextFireAt",
          s"$nextFireAt is outside $EarliestTime to $LatestTime, the times a schedule store keeps"
        )
      )
    else None

  /** The refusal of a claim of `fireAt`, which is not `schedule`'s next fire time as read: every store answers it. */
  private[llm4s] def notNextFireAt(schedule: Schedule, fireAt: Instant): ValidationError =
    val read = schedule.nextFireAt.fold("none")(_.toString)
    ValidationError("fireAt", s"$fireAt is not schedule '${schedule.id.value}''s next fire time as read ($read)")

  /**
   * A firing's outcome as the SQL stores keep it (`outcome_json`), ASCII JSON: `{"kind": "submitted", "entryId": "n"}`
   * (the id in decimal, a string),
   * `{"kind": "skippedBusy"}`, `{"kind": "skippedMissed"}`, `{"kind": "abandoned"}` or
   * `{"kind": "refused", "message": text}`.
   */
  private[llm4s] def outcomeJson(outcome: FiringOutcome): String =
    val json = outcome match
      case FiringOutcome.Submitted(entryId) =>
        // a string: a JSON number past 2^53 is not read back exactly
        ujson.Obj("kind" -> "submitted", "entryId" -> entryId.value.toString)
      case FiringOutcome.SkippedBusy      => ujson.Obj("kind" -> "skippedBusy")
      case FiringOutcome.SkippedMissed    => ujson.Obj("kind" -> "skippedMissed")
      case FiringOutcome.Abandoned        => ujson.Obj("kind" -> "abandoned")
      case FiringOutcome.Refused(message) => ujson.Obj("kind" -> "refused", "message" -> message)
    ujson.write(json, escapeUnicode = true)

  /**
   * A schedule's target as the SQL stores' columns hold it: the thread of a thread-bound schedule, or a fresh thread's
   * `keepFor` in microseconds; neither for a fresh thread kept for ever.
   */
  private[llm4s] def targetColumns(target: ScheduleTarget): (Option[String], Option[Long]) = target match
    case ScheduleTarget.Thread(t)         => (Some(t.value), None)
    case ScheduleTarget.FreshThread(keep) => (None, keep.map(_.toMicros))

  /** A missed-firing policy as the SQL stores' columns hold it: `FireOnce`, or `Skip` and its `lateAfter` in microseconds. */
  private[llm4s] def missedColumns(missed: MissedFirings): (String, Option[Long]) = missed match
    case MissedFirings.FireOnce        => ("FireOnce", None)
    case MissedFirings.Skip(lateAfter) => ("Skip", Some(lateAfter.toMicros))

  /** A schedule's input as the SQL stores keep it: ASCII JSON, as a queue entry's. */
  private[llm4s] def inputJson(input: QueuedInput): String =
    ujson.write(QueuedInput.toJson(input), escapeUnicode = true)

  /**
   * The schedule an SQL store's row holds - its columns as [[targetColumns]], [[missedColumns]] and [[inputJson]] wrote
   * them, its webhook name as its text - or why it cannot be read: a cron expression, zone id, input, policy or webhook
   * name this build does not know.
   */
  private[llm4s] def storedSchedule(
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
  ): Either[String, Schedule] =
    import scala.util.Try
    for
      parsed <- CronExpression.parse(cron).left.map(e => s"cron expression: ${e.message}")
      zoneId <- Try(java.time.ZoneId.of(zone)).toEither.left.map(_ => s"unknown zone id '$zone'")
      json   <- Try(ujson.read(input)).toEither.left.map(_ => "input is not JSON")
      read   <- QueuedInput.fromJson(json)
      policy <- Try(BusyThreadPolicy.valueOf(busy)).toEither.left.map(_ => s"unknown busy-thread policy '$busy'")
      late <- missed match
        case "FireOnce" => Right(MissedFirings.FireOnce)
        case "Skip"     => lateAfterMicros.map(m => MissedFirings.Skip(micros(m))).toRight("Skip without lateAfter")
        case other      => Left(s"unknown missed-firing policy '$other'")
      hook <- webhook match
        case None       => Right(None)
        case Some(name) => WebhookName.of(name).map(Some(_)).left.map(e => s"webhook: ${e.message}")
    yield
      val target = threadId match
        case Some(thread) => ScheduleTarget.Thread(ThreadId(thread))
        case None         => ScheduleTarget.FreshThread(keepForMicros.map(micros))
      Schedule(
        ScheduleId.unsafe(id),
        org.llm4s.agent.AgentId.unsafe(agentId),
        parsed,
        read,
        target = target,
        tenantId = tenantId.map(TenantId(_)),
        zone = zoneId,
        busy = policy,
        missed = late,
        webhook = hook
      ).withPaused(paused).stored(revision, createdAt, updatedAt, nextFireAt)

  /** A duration stored in microseconds, in the coarsest unit that keeps it exact. */
  private def micros(value: Long): FiniteDuration =
    FiniteDuration(value, java.util.concurrent.TimeUnit.MICROSECONDS).toCoarsest

  /** The outcome [[outcomeJson]] wrote, or why it cannot be read. */
  private[llm4s] def outcomeOf(text: String): Either[String, FiringOutcome] =
    scala.util.Try(ujson.read(text)).toOption.flatMap(_.objOpt) match
      case None => Left("a firing's outcome is not a JSON object")
      case Some(fields) =>
        fields.get("kind").flatMap(_.strOpt) match
          case Some("submitted") =>
            fields
              .get("entryId")
              .flatMap(_.strOpt)
              .filter(text => text.nonEmpty && text.forall(_.isDigit))
              .flatMap(text => EntryId.parse(text).toOption)
              .map(FiringOutcome.Submitted(_))
              .toRight("a submitted outcome has no entry id")
          case Some("skippedBusy")   => Right(FiringOutcome.SkippedBusy)
          case Some("skippedMissed") => Right(FiringOutcome.SkippedMissed)
          case Some("abandoned")     => Right(FiringOutcome.Abandoned)
          case Some("refused") =>
            fields.get("message").flatMap(_.strOpt).map(FiringOutcome.Refused(_)).toRight("a refusal has no message")
          case other => Left(s"unknown firing outcome kind ${other.getOrElse("(none)")}")

/**
 * Errors a [[ScheduleStore]] answers with (decision 1). Every case is non-recoverable: retrying the same call at once
 * changes nothing.
 */
@Experimental
sealed trait ScheduleError extends LLMError

@Experimental
object ScheduleError:

  /** The caller's tenant has no schedule `id`: it never had one, it was deleted, or it is another tenant's. */
  final case class NotFound(id: ScheduleId) extends ScheduleError:
    override val message: String = s"No schedule '${id.value}'"

  /** The caller's tenant already has a schedule `id`. */
  final case class Exists(id: ScheduleId) extends ScheduleError:
    override val message: String = s"Schedule '${id.value}' already exists"

  /** Schedule `id` has changed since it was read: it is now at `revision`. Read it again and reapply the change. */
  final case class Conflict(id: ScheduleId, revision: Long) extends ScheduleError:
    override val message: String = s"Schedule '${id.value}' has changed since it was read: it is at revision $revision"

  /** The caller's tenant already has `limit` schedules, the most it may have. */
  final case class TooMany(limit: Int) extends ScheduleError:
    override val message: String = s"The tenant already has $limit schedules, the most it may have"
