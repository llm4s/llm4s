package org.llm4s.agent.service

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * How a [[RunScheduler]] works and what it allows (#2446, decisions 6 and 7 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`):
 *
 *  - `tickInterval`: how long the loop sleeps between ticks, give or take a fifth so instances spread out
 *    (default 15 seconds). A firing is late by at most about this plus the store calls.
 *  - `batchSize`: the most due schedules, unsettled firings and reclaimed firings one store call handles (100).
 *  - `redriveAfter`: how long a claimed firing may stay unsettled before any scheduler takes it up again: its claimant
 *    is taken to have died (30 seconds). Keep it well below half the queue's `ticketLifetime`, past which a firing is
 *    abandoned rather than re-driven.
 *  - `firingLifetime`: how long a settled firing is kept, for [[RunScheduler.firings]], before it is reclaimed
 *    (7 days).
 *  - `maxSchedulesPerTenant`: the most schedules one tenant may have (100).
 *  - `minInterval`: the least time allowed between two of a schedule's fire times, judged over its next 64 when it is
 *    created or its expression or zone change (1 minute, the dialect's own smallest step).
 *
 * Every duration must be positive and `batchSize` and `maxSchedulesPerTenant` at least 1: `apply` and the `with*`
 * setters throw `IllegalArgumentException` otherwise, and [[SchedulerSettings.of]] returns a `ValidationError`.
 */
@Experimental
final case class SchedulerSettings private (
  tickInterval: FiniteDuration,
  batchSize: Int,
  redriveAfter: FiniteDuration,
  firingLifetime: FiniteDuration,
  maxSchedulesPerTenant: Int,
  minInterval: FiniteDuration
):
  private def changed(
    tickInterval: FiniteDuration = tickInterval,
    batchSize: Int = batchSize,
    redriveAfter: FiniteDuration = redriveAfter,
    firingLifetime: FiniteDuration = firingLifetime,
    maxSchedulesPerTenant: Int = maxSchedulesPerTenant,
    minInterval: FiniteDuration = minInterval
  ): SchedulerSettings =
    SchedulerSettings(tickInterval, batchSize, redriveAfter, firingLifetime, maxSchedulesPerTenant, minInterval)

  def withTickInterval(d: FiniteDuration): SchedulerSettings   = changed(tickInterval = d)
  def withBatchSize(n: Int): SchedulerSettings                 = changed(batchSize = n)
  def withRedriveAfter(d: FiniteDuration): SchedulerSettings   = changed(redriveAfter = d)
  def withFiringLifetime(d: FiniteDuration): SchedulerSettings = changed(firingLifetime = d)
  def withMaxSchedulesPerTenant(n: Int): SchedulerSettings     = changed(maxSchedulesPerTenant = n)
  def withMinInterval(d: FiniteDuration): SchedulerSettings    = changed(minInterval = d)

@Experimental
object SchedulerSettings:

  val DefaultTickInterval: FiniteDuration   = 15.seconds
  val DefaultBatchSize: Int                 = 100
  val DefaultRedriveAfter: FiniteDuration   = 30.seconds
  val DefaultFiringLifetime: FiniteDuration = 7.days
  val DefaultMaxSchedulesPerTenant: Int     = 100
  val DefaultMinInterval: FiniteDuration    = 1.minute

  private def problems(
    tickInterval: FiniteDuration,
    batchSize: Int,
    redriveAfter: FiniteDuration,
    firingLifetime: FiniteDuration,
    maxSchedulesPerTenant: Int,
    minInterval: FiniteDuration
  ): List[String] =
    def positive(name: String, d: FiniteDuration) = Option.when(d.length <= 0)(s"$name must be positive, was $d")
    List(
      positive("tickInterval", tickInterval),
      Option.when(batchSize < 1)(s"batchSize must be at least 1, was $batchSize"),
      positive("redriveAfter", redriveAfter),
      positive("firingLifetime", firingLifetime),
      Option.when(maxSchedulesPerTenant < 1)(s"maxSchedulesPerTenant must be at least 1, was $maxSchedulesPerTenant"),
      positive("minInterval", minInterval)
    ).flatten

  /** Throws `IllegalArgumentException` for invalid settings; use [[of]] for untrusted input. */
  def apply(
    tickInterval: FiniteDuration = DefaultTickInterval,
    batchSize: Int = DefaultBatchSize,
    redriveAfter: FiniteDuration = DefaultRedriveAfter,
    firingLifetime: FiniteDuration = DefaultFiringLifetime,
    maxSchedulesPerTenant: Int = DefaultMaxSchedulesPerTenant,
    minInterval: FiniteDuration = DefaultMinInterval
  ): SchedulerSettings =
    val found = problems(tickInterval, batchSize, redriveAfter, firingLifetime, maxSchedulesPerTenant, minInterval)
    require(found.isEmpty, found.mkString("; "))
    new SchedulerSettings(tickInterval, batchSize, redriveAfter, firingLifetime, maxSchedulesPerTenant, minInterval)

  def of(
    tickInterval: FiniteDuration = DefaultTickInterval,
    batchSize: Int = DefaultBatchSize,
    redriveAfter: FiniteDuration = DefaultRedriveAfter,
    firingLifetime: FiniteDuration = DefaultFiringLifetime,
    maxSchedulesPerTenant: Int = DefaultMaxSchedulesPerTenant,
    minInterval: FiniteDuration = DefaultMinInterval
  ): Result[SchedulerSettings] =
    problems(tickInterval, batchSize, redriveAfter, firingLifetime, maxSchedulesPerTenant, minInterval) match
      case Nil =>
        Right(
          new SchedulerSettings(
            tickInterval,
            batchSize,
            redriveAfter,
            firingLifetime,
            maxSchedulesPerTenant,
            minInterval
          )
        )
      case found => Left(ValidationError("scheduler", found))

  /** The defaults. */
  val default: SchedulerSettings = apply()
