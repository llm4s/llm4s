package org.llm4s.agent.graph

import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result

import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.{ Try, Using }

/**
 * A [[LiveRelay]] between runtimes of one process: for tests, and for a process whose workers and routes each have a
 * runtime of their own. Give every one the same instance. Frames are delivered in publish order by one virtual thread,
 * which lives only while there are some; past [[RelaySettings.outboundFrames]] waiting, more are dropped.
 */
@Experimental
final class InMemoryLiveRelay(
  val settings: RelaySettings = RelaySettings.default,
  override val metrics: MetricsCollector = MetricsCollector.noop
) extends LiveRelay:
  private val counts        = new RelayMetrics(metrics)
  private val subscriptions = new RelaySubscriptions

  /** Guards the state below; never held while `onFrame` runs. */
  private val lock       = new ReentrantLock()
  private val outbound   = mutable.Queue.empty[RelayFrame]
  private var delivering = false
  private var closed     = false

  def publish(frame: RelayFrame): Unit =
    val (queued, start) = withLock(lock) {
      if closed || outbound.size >= settings.outboundFrames then (false, false)
      else
        outbound.enqueue(frame)
        val idle = !delivering
        delivering = true
        (true, idle)
    }
    if !queued then counts.dropped("outbound_full", RelayFrame.events(frame))
    if start && Try(Thread.ofVirtual().name("llm4s-relay").start(() => deliverer())).isFailure then
      withLock(lock) { delivering = false }

  /** [[deliver]], and if a subscriber's fatal throw ends it, the next [[publish]] starts another deliverer. */
  private def deliverer(): Unit =
    var delivered = false
    Using.resource(new AutoCloseable {
      def close(): Unit = if !delivered then withLock(lock) { delivering = false }
    }) { _ =>
      deliver()
      delivered = true
    }

  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
    subscriptions.add(threadId)(onFrame)

  def close(): Unit =
    withLock(lock) {
      closed = true
      outbound.clear()
    }
    subscriptions.close()

  @tailrec private def deliver(): Unit =
    val next = withLock(lock) {
      val frame = Option.when(outbound.nonEmpty)(outbound.dequeue())
      if frame.isEmpty then delivering = false
      frame
    }
    next match
      case None => ()
      case Some(frame) =>
        subscriptions.give(frame)
        deliver()
