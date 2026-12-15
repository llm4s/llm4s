package org.llm4s.agent.encryption

import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.time.{ Duration as JDuration, Instant }
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.concurrent.duration.*

/**
 * A [[org.llm4s.agent.service.ScheduleStore ScheduleStore]] that encrypts the schedule inputs `inner` stores, with keys
 * from `keys` (#2446, decision 7 of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`; #2449): the
 * companion of [[EncryptingRunQueue]] for a store's schedules, a separate SPI that wrapping the checkpointer or the
 * queue does not cover. Build the `RunScheduler` over it, and its `RunSubmitter` over an [[EncryptingRunQueue]], with
 * the same keys, on every instance.
 *
 * '''What is encrypted''': a schedule's input - a `Start` or `Admitted` value, or each answer of a `Resume` - under the
 * key of the schedule's tenant, bound to the key id, the tenant and the schedule id, so an input moved to another
 * schedule or tenant does not open. A schedule created again under the same id opens its predecessor's ciphertext: the
 * id is what the ciphertext is bound to, not the revision.
 *
 * '''What stays in plain''', because the store orders, filters and claims by it: ids, tenants, the agent, the cron
 * expression and zone, the target, the policies, the webhook name, `paused`, revisions and times. A firing holds ids
 * and times only, and passes through unchanged.
 *
 * '''Reads.''' A schedule whose input cannot be opened - its key is missing here, or its ciphertext was altered or
 * moved - is answered with [[org.llm4s.agent.service.QueuedInput.Unreadable QueuedInput.Unreadable]] in its place by
 * `schedule`, `schedules`, `create`, `update` and `claim`, so one such schedule never fails a listing, and an update
 * of such a schedule keeps its stored ciphertext, so an instance without the key can still pause it; `due` answers
 * it in [[org.llm4s.agent.service.DueSchedules.unreadable DueSchedules.unreadable]], reading on past it so it never
 * counts against `due`'s limit; a scheduler skips and counts it, leaving it to an instance that holds the key
 * (decision 5). A `RunScheduler` never submits an unreadable
 * input: a firing claimed for one is left unsettled, for a scheduler that can open it to re-drive. A schedule stored
 * in plain is refused ([[EncryptionError.NotEncrypted]]) unless [[EncryptionSettings.plaintextReads]] is on.
 *
 * '''Key rotation''': an input is sealed under the tenant's current key whenever its schedule is created or updated;
 * nothing here re-seals the others, so keep a retired key until every schedule sealed under it has been updated.
 */
@Experimental
final class EncryptingScheduleStore private (
  val inner: ScheduleStore,
  keys: EncryptionKeySource,
  settings: EncryptionSettings
) extends ScheduleStore:
  import PayloadCipher.{ traverse, Codec }
  import EncryptingScheduleStore.{ logger, HeldBack, ReadPastFactor }

  /** The last past-the-cap warning this store logged, so that it is not logged on every tick. */
  private val warned = new AtomicReference[Option[HeldBack]](None)

  private def cipher(schedule: Schedule) = PayloadCipher.ofSchedule(schedule.tenantId, schedule.id, keys, settings)

  private def through(codec: Codec, input: QueuedInput): Result[QueuedInput] = input match
    case QueuedInput.Start(value)    => codec(Vector("start"), value).map(QueuedInput.Start(_))
    case QueuedInput.Admitted(value) => codec(Vector("admitted"), value).map(QueuedInput.Admitted(_))
    case QueuedInput.Resume(answers) =>
      traverse(answers.toVector)((id, answer) => codec(Vector("resume", id.value), answer).map(id -> _))
        .map(opened => QueuedInput.Resume(opened.toMap))
    case QueuedInput.Recover                => Right(QueuedInput.Recover)
    case unreadable: QueuedInput.Unreadable => Right(unreadable)

  /** `schedule` with its input sealed under its tenant's current key; an unreadable input is refused, not stored. */
  private def sealedInput(schedule: Schedule): Result[Schedule] = schedule.input match
    case QueuedInput.Unreadable(_) =>
      Left(ValidationError("input", "an unreadable input cannot be stored: read the schedule again or replace it"))
    case QueuedInput.Recover => Right(schedule)
    case input =>
      for
        key <- keys.current(schedule.tenantId)
        scope = cipher(schedule)
        envelope <- through((place, value) => scope.seal(key, place, value), input)
      yield schedule.withInput(envelope)

  /** `schedule` with its input opened, or why it cannot be. */
  private def openedInput(schedule: Schedule): Result[Schedule] =
    through(cipher(schedule).open, schedule.input).map(schedule.withInput)

  /** `schedule` with its input opened; one that cannot be opened is answered unreadable in its place. */
  private def opened(schedule: Schedule): Result[Schedule] =
    openedInput(schedule).left.flatMap {
      case error: EncryptionError =>
        Right(schedule.withInput(QueuedInput.Unreadable(s"its input cannot be opened: ${error.message}")))
      case other => Left(other)
    }

  def now: Result[Instant] = inner.now

  def create(schedule: Schedule, nextFireAt: Instant, maxPerTenant: Int): Result[Schedule] =
    sealedInput(schedule).flatMap(inner.create(_, nextFireAt, maxPerTenant)).flatMap(opened)

  /**
   * Updates the schedule with its input sealed. A schedule read here with its input unreadable - this instance lacks
   * its key - keeps the stored ciphertext, so an edit of the other fields (a pause, say) still goes through; the
   * store's compare-and-set on the revision refuses it if the input changed since the read.
   */
  def update(schedule: Schedule, nextFireAt: Option[Instant]): Result[Schedule] =
    val written = schedule.input match
      case QueuedInput.Unreadable(_) =>
        inner.schedule(schedule.tenantId, schedule.id).map(s => schedule.withInput(s.input))
      case _ => sealedInput(schedule)
    written.flatMap(inner.update(_, nextFireAt)).flatMap(opened)

  /** Passed to the store unchanged. */
  def delete(tenantId: Option[TenantId], id: ScheduleId): Result[Unit] = inner.delete(tenantId, id)

  def schedule(tenantId: Option[TenantId], id: ScheduleId): Result[Schedule] =
    inner.schedule(tenantId, id).flatMap(opened)

  def schedules(
    tenantId: Option[TenantId],
    thread: Option[ThreadId],
    after: Option[ScheduleId],
    limit: Int
  ): Result[Vector[Schedule]] =
    inner.schedules(tenantId, thread, after, limit).flatMap(traverse(_)(opened))

  /** Passed to the store unchanged: a firing holds nothing that is encrypted. */
  def firings(tenantId: Option[TenantId], id: ScheduleId, limit: Int): Result[Vector[Firing]] =
    inner.firings(tenantId, id, limit)

  /**
   * The store's due schedules with their inputs opened, up to `limit`; one whose input cannot be opened here is
   * answered in `unreadable` (up to `limit` of them) and does not count against `limit`, as the SPI requires. The inner
   * store counts such a schedule as readable, so when it filled a page that opened short, this asks it again for a
   * page at least twice as large, reading on past them: a tenant whose key was destroyed, with a batch of due
   * schedules, does not keep another tenant's schedule from firing.
   *
   * '''Cost and cap.''' Each ask reads from the oldest due schedule. Doubling the ask makes reading past `n` schedules
   * that cannot be opened about `log2(n / limit)` asks and under `4(n + limit)` rows read and opened in all. The ask
   * stops growing at [[EncryptingScheduleStore.ReadPastFactor]] times `limit` (10,000 rows for the scheduler's
   * default batch of 100), so one tick's memory and decryption work stay bounded. A readable schedule behind more
   * than that many unopenable due ones is still held back, and `due` logs a warning with how many it could not open
   * and whose they are: the first time, when the tenants they belong to change, and every hour while it lasts, not on
   * every call. Deleting or pausing those schedules, which needs no key, frees the ones behind them.
   */
  def due(redriveAfter: FiniteDuration, limit: Int): Result[DueSchedules] =
    val wanted = math.max(limit, 0)
    val cap    = math.min(Int.MaxValue.toLong, wanted.toLong * ReadPastFactor).toInt
    @tailrec def read(asked: Int): Result[DueSchedules] =
      inner.due(redriveAfter, asked).flatMap(due => opening(due.schedules).map(due -> _)) match
        case Left(error)                      => Left(error)
        case Right((due, (opened, unopened))) =>
          // the page was full and opened short: what did not open took places a readable schedule could have had
          val short = opened.size < wanted && due.schedules.size >= asked
          if short && asked < cap then
            read(math.min(cap.toLong, math.max(wanted.toLong + unopened.size, asked.toLong * 2)).toInt)
          else
            if short then warnHeldBack(due.now, wanted, unopened)
            Right(
              DueSchedules(
                due.now,
                opened.take(wanted),
                due.unsettled.take(wanted),
                (due.unreadable ++ unopened).take(wanted)
              )
            )
    read(wanted)

  /**
   * Warns, at most once per [[EncryptingScheduleStore.HeldBack]] condition, that a read for `wanted` schedules ended at
   * its cap on `unopened`. The condition is whose schedules they are, not how many: the count moves from tick to tick
   * as readable schedules in front of the cap fire, and the tenants are what an operator acts on.
   */
  private def warnHeldBack(now: Instant, wanted: Int, unopened: Vector[UnreadableSchedule]): Unit =
    val last    = warned.get
    val current = HeldBack(unopened.map(_.tenantId).toSet, now)
    // of two concurrent reads that find the same condition, the one that records it logs it
    if !last.exists(_.covers(current)) && warned.compareAndSet(last, Some(current)) then
      logger.warn(
        s"Read past ${unopened.size} due schedules whose input cannot be opened here, the most one read " +
          s"takes ($ReadPastFactor times its limit of $wanted), of ${current.described}: due schedules behind them " +
          "wait for an instance that can open them, or for those to be deleted or paused. Logged again when those " +
          s"tenants change, and every ${HeldBack.WarnAgainAfter} while it lasts"
      )

  /** `schedules` with their inputs opened, and those whose input cannot be opened here, in order. */
  private def opening(schedules: Vector[Schedule]): Result[(Vector[Schedule], Vector[UnreadableSchedule])] =
    traverse(schedules)(s =>
      openedInput(s).map(Right(_)).left.flatMap {
        case error: EncryptionError =>
          Right(Left(UnreadableSchedule(s.tenantId, s.id, s"its input cannot be opened: ${error.message}")))
        case other => Left(other)
      }
    ).map(read => (read.collect { case Right(s) => s }, read.collect { case Left(u) => u }))

  /** Claimed in the store as it is: a claim compares and moves only what stays in plain, never the input. */
  def claim(
    schedule: Schedule,
    fireAt: Instant,
    nextFireAt: Instant,
    threadId: ThreadId,
    missed: Int
  ): Result[Option[ClaimedFiring]] =
    inner.claim(schedule, fireAt, nextFireAt, threadId, missed).flatMap {
      case Some(ClaimedFiring(current, firing)) => opened(current).map(s => Some(ClaimedFiring(s, firing)))
      case None                                 => Right(None)
    }

  // ---- forwarded as they are: a firing holds nothing that is encrypted ----

  /** Passed to the store unchanged. */
  def settle(firing: Firing, outcome: FiringOutcome): Result[Firing] = inner.settle(firing, outcome)

  /** Passed to the store unchanged. */
  def threadsToDelete(limit: Int): Result[Vector[Firing]] = inner.threadsToDelete(limit)

  /** Passed to the store unchanged. */
  def threadDeleted(firing: Firing): Result[Unit] = inner.threadDeleted(firing)

  /** Passed to the store unchanged. */
  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = inner.reclaim(lifetime, limit)

@Experimental
object EncryptingScheduleStore:

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[EncryptingScheduleStore])

  /** Unopenable schedules of `tenants` holding others back past the cap, as a read at `at` (the store's now) found. */
  final private case class HeldBack(tenants: Set[Option[TenantId]], at: Instant):
    /**
     * Whether the warning logged for this still says what `next` would: the same tenants, within
     * [[HeldBack.WarnAgainAfter]] either way, so a store clock set back does not silence it for longer than that.
     */
    def covers(next: HeldBack): Boolean =
      next.tenants == tenants &&
        JDuration.between(at, next.at).abs.compareTo(JDuration.ofNanos(HeldBack.WarnAgainAfter.toNanos)) < 0

    /** The tenants by name, the first [[HeldBack.MaxNamed]] of them. */
    def described: String =
      val names = tenants.toVector.map(_.fold("(none)")(_.value)).sorted
      val more  = names.size - HeldBack.MaxNamed
      (if names.size == 1 then "tenant " else "tenants ") + names.take(HeldBack.MaxNamed).mkString(", ") +
        (if more > 0 then s" and $more more" else "")

  private object HeldBack:
    val WarnAgainAfter: FiniteDuration = 1.hour
    val MaxNamed: Int                  = 10

  /**
   * How many times its `limit` one `due` reads at most to find readable schedules past ones it cannot open. A
   * constant, not a setting: it bounds one tick's work rather than tuning behaviour. 100 lets the scheduler's default
   * batch of 100 read past 9,900 unopenable due schedules (99 crypto-shredded tenants with 100 due schedules each) in
   * 8 asks and 22,700 rows read.
   */
  val ReadPastFactor: Int = 100

  /** `inner`, storing its schedules' inputs encrypted with `keys`. */
  def apply(
    inner: ScheduleStore,
    keys: EncryptionKeySource,
    settings: EncryptionSettings = EncryptionSettings()
  ): EncryptingScheduleStore = new EncryptingScheduleStore(inner, keys, settings)
