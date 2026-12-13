package org.llm4s.agent.metrics

import org.llm4s.agent.AgentId
import org.llm4s.agent.service.QueueDepth
import org.llm4s.metrics.MetricsCollector

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * What a `WebhookDispatcher` records ([[AgentMetrics]], #2447): attempts by result and status class, their duration,
 * the lag of a delivery, and the outbox's depth. Labels are the agent id and fixed sets only; never an endpoint name,
 * URL or tenant. A recording that fails never reaches the caller.
 */
final private[agent] class WebhookMetrics(metrics: MetricsCollector):
  import AgentMetrics.*

  /** Whether anything is recorded: a dispatcher with the no-op collector skips sampling the outbox's depth. */
  val enabled: Boolean = metrics ne MetricsCollector.noop

  private def record(body: => Unit): Unit = if enabled then Try(body): Unit

  /** An attempt of `agent`'s delivery ended as `result` with `status` (a class such as `2xx`, or `none`) in `took`. */
  def attempted(agent: AgentId, result: String, status: String, took: FiniteDuration): Unit = record {
    metrics.increment(WebhookAttempts, Seq(agent.value, result, status))
    metrics.observe(WebhookAttemptDuration, Seq(agent.value, result), took)
  }

  /** `agent`'s delivery was delivered `lag` after its entry closed. */
  def delivered(agent: AgentId, lag: FiniteDuration): Unit = record {
    metrics.observe(WebhookLag, Seq(agent.value), lag)
  }

  /** The outbox's depth, sampled. */
  def depth(d: QueueDepth): Unit = record {
    metrics.set(WebhookPending, Seq("waiting"), d.waiting.toDouble)
    metrics.set(WebhookPending, Seq("leased"), d.leased.toDouble)
    metrics.set(WebhookOldest, Seq.empty, d.oldestWaiting.fold(0.0)(_.toNanos / 1e9))
  }
