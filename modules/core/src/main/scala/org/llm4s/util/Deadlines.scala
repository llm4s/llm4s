package org.llm4s.util

import scala.concurrent.duration.{ Deadline, DurationInt, DurationLong, FiniteDuration }

/**
 * Deadlines for a timeout of any length, up to `FiniteDuration`'s own limit of about 292 years (#4021).
 *
 * A caller says "no timeout" with the longest `FiniteDuration` there is, `Duration.Inf` not being one. Its deadline
 * overflows: `Deadline.now + timeout` and `timeout * 4` throw, and `System.nanoTime() + timeout.toNanos` wraps past
 * `Long.MaxValue`. A timeout over [[MaxWait]] is therefore treated as [[MaxWait]], which is still effectively never, and
 * a `System.nanoTime` deadline is compared by subtraction ([[passed]]), which is right even when the sum wrapped.
 */
private[llm4s] object Deadlines {

  /** The longest wait honoured: about a hundred years. */
  val MaxWait: FiniteDuration = 36500.days

  /** `timeout`, at most [[MaxWait]]. */
  def capped(timeout: FiniteDuration): FiniteDuration = timeout.min(MaxWait)

  /** `timeout` from now, capped so that building the deadline can never overflow. */
  def after(timeout: FiniteDuration): Deadline = {
    val now  = Deadline.now
    val room = (Long.MaxValue - math.max(now.time.toNanos, 0L)).nanos
    now + capped(timeout).min(room)
  }

  /** `timeout` times `factor` (at least 1), at most [[MaxWait]]: the product never overflows. */
  def scaled(timeout: FiniteDuration, factor: Int): FiniteDuration =
    val times = math.max(1, factor).toLong
    if (capped(timeout) > MaxWait / times) MaxWait else timeout * times

  /** Whether `deadline`, a `System.nanoTime` reading plus a timeout's nanoseconds, has passed, even if the sum wrapped. */
  def passed(deadline: Long): Boolean = deadline - System.nanoTime() <= 0
}
