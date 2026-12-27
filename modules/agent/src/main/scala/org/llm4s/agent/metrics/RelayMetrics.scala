package org.llm4s.agent.metrics

import org.llm4s.metrics.MetricsCollector

import scala.util.Try

/** What a `LiveRelay` and the runtimes given it count ([[AgentMetrics]], RFC 0015). A failed recording reaches nobody. */
final private[agent] class RelayMetrics(metrics: MetricsCollector):
  import AgentMetrics.*

  /** Whether anything is recorded: not for [[MetricsCollector.noop]], the default. */
  def active: Boolean = metrics ne MetricsCollector.noop

  private def record(body: => Unit): Unit = if active then Try(body): Unit

  private def count(events: Long)(body: => Unit): Unit = if events > 0 then record(body)

  def published(events: Long): Unit = count(events)(metrics.increment(RelayPublished, Nil, events.toDouble))
  def received(events: Long): Unit  = count(events)(metrics.increment(RelayReceived, Nil, events.toDouble))
  def dropped(reason: String, events: Long): Unit =
    count(events)(metrics.increment(RelayDropped, Seq(reason), events.toDouble))
  def silent(): Unit                 = record(metrics.increment(RelaySilent, Nil, 1.0))
  def rejected(reason: String): Unit = record(metrics.increment(RelayRejected, Seq(reason), 1.0))

  /** `frames` wait in `queue`: `runtime` or `transport` ([[AgentMetrics.RelayOutbound]]). */
  def outbound(queue: String, frames: Int): Unit = record(metrics.set(RelayOutbound, Seq(queue), frames.toDouble))
