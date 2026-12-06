package org.llm4s.agent.metrics

import org.llm4s.agent.AgentId
import org.llm4s.agent.service.FiringOutcome
import org.llm4s.metrics.MetricsCollector

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * What a `RunScheduler` records of its ticks and firings ([[AgentMetrics]], #2446 decision 7): one method per thing
 * that happened, each turning it into bounded labels, never a schedule id or a tenant. A recording that fails never
 * reaches the caller.
 */
final private[agent] class ScheduleMetrics(metrics: MetricsCollector):
  import AgentMetrics.*

  private def record(body: => Unit): Unit = if metrics ne MetricsCollector.noop then Try(body): Unit

  /** A firing of `agent` was settled with `outcome`. */
  def settled(agent: AgentId, outcome: FiringOutcome): Unit = record {
    val name = outcome match
      case FiringOutcome.Submitted(_)  => "submitted"
      case FiringOutcome.SkippedBusy   => "skipped_busy"
      case FiringOutcome.SkippedMissed => "skipped_missed"
      case FiringOutcome.Abandoned     => "abandoned"
      case FiringOutcome.Refused(_)    => "refused"
    metrics.increment(ScheduleFirings, Seq(agent.value, name))
  }

  /** A firing of `agent` passed over `count` later fire times. */
  def missed(agent: AgentId, count: Int): Unit = record {
    if count > 0 then metrics.increment(ScheduleMissed, Seq(agent.value), count.toDouble)
  }

  /** A firing of `agent` was queued `late` after its fire time. */
  def lateness(agent: AgentId, late: FiniteDuration): Unit = record {
    metrics.observe(ScheduleLateness, Seq(agent.value), late)
  }

  /** An unsettled firing of `agent` was taken up again. */
  def redriven(agent: AgentId): Unit = record(metrics.increment(ScheduleRedrives, Seq(agent.value)))

  /** A tick ended: `failed` when its read of the due schedules did. */
  def ticked(failed: Boolean): Unit = record {
    metrics.increment(ScheduleTicks, Seq(if failed then "failed" else "done"))
  }

  /** A due schedule could not be read, and was skipped. */
  def unreadable(): Unit = record(metrics.increment(ScheduleUnreadable, Seq.empty))
