package org.llm4s.agent.service

import org.llm4s.agent.graph.TenantId

import java.time.{ Duration as JDuration, Instant }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/**
 * When a [[ScheduleStore]] logs that one `due` read ended at its bound on schedules it could not answer, so that due
 * schedules behind them wait: the first time, when the tenants those schedules belong to change, and every
 * [[HeldBackWarning.WarnAgainAfter]] while it lasts, not on every scheduler tick. The condition is whose schedules they
 * are, not how many: the count moves from tick to tick as other schedules fire, and the tenants are what an operator
 * acts on. One per store; safe for concurrent reads. Only the last condition is kept, so schedulers that read one store
 * object with different limits, and so find different tenants, are each logged as a change.
 */
final private[llm4s] class HeldBackWarning:
  import HeldBackWarning.*

  private val last = new AtomicReference[Option[HeldBack]](None)

  /** Calls `log` with the tenants described, if a read at `now` (the store's) held back by `tenants`' is to be logged. */
  def warn(tenants: Set[Option[TenantId]], now: Instant)(log: String => Unit): Unit =
    val before  = last.get
    val current = HeldBack(tenants, now)
    // of two concurrent reads that find the same condition, the one that records it logs it
    if !before.exists(_.covers(current)) && last.compareAndSet(before, Some(current)) then log(described(tenants))

private[llm4s] object HeldBackWarning:

  val WarnAgainAfter: FiniteDuration = 1.hour
  private val MaxNamed: Int          = 10

  /** What the end of each such warning says of when the next one comes. */
  val Again: String = s"Logged again when those tenants change, and every $WarnAgainAfter while it lasts"

  final private case class HeldBack(tenants: Set[Option[TenantId]], at: Instant):
    /**
     * Whether the warning logged for this still says what `next` would: the same tenants, within [[WarnAgainAfter]]
     * either way, so a store clock set back silences it for less than twice that.
     */
    def covers(next: HeldBack): Boolean =
      next.tenants == tenants &&
        JDuration.between(at, next.at).abs.compareTo(JDuration.ofNanos(WarnAgainAfter.toNanos)) < 0

  /** The tenants by name, the first [[MaxNamed]] of them. */
  private def described(tenants: Set[Option[TenantId]]): String =
    val names = tenants.toVector.map(_.fold("(none)")(_.value)).sorted
    val more  = names.size - MaxNamed
    (if names.size == 1 then "tenant " else "tenants ") + names.take(MaxNamed).mkString(", ") +
      (if more > 0 then s" and $more more" else "")
