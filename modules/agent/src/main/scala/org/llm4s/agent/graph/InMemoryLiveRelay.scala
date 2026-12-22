package org.llm4s.agent.graph

import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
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
  private val counts = new RelayMetrics(metrics)

  /** Guards the state below; never held while `onFrame` runs. */
  private val lock          = new ReentrantLock()
  private val outbound      = mutable.Queue.empty[RelayFrame]
  private var subscriptions = Map.empty[RelayRoute, Vector[Subscribed]]
  private var delivering    = false
  private var closed        = false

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
    val route      = RelayRoute.of(threadId)
    val subscribed = new Subscribed(route, onFrame)
    withLock(lock) {
      if closed then Left(ValidationError("relay", "it is closed"))
      else
        subscriptions = subscriptions.updated(route, subscriptions.getOrElse(route, Vector.empty) :+ subscribed)
        Right(subscribed)
    }

  def close(): Unit =
    val open = withLock(lock) {
      closed = true
      outbound.clear()
      subscriptions.values.flatten.toVector
    }
    open.foreach(_.cancel())

  @tailrec private def deliver(): Unit =
    val next = withLock(lock) {
      val frame = Option.when(outbound.nonEmpty)(outbound.dequeue())
      if frame.isEmpty then delivering = false
      frame.map(f => f -> subscriptions.getOrElse(f.route, Vector.empty))
    }
    next match
      case None => ()
      case Some((frame, to)) =>
        to.foreach(_.give(frame))
        deliver()

  final private class Subscribed(route: RelayRoute, onFrame: RelayFrame => Unit) extends RelaySubscription:
    /** Held while `onFrame` runs, so that [[cancel]] waits for it; one called from it does not wait for itself. */
    private val calling = new ReentrantLock()
    private var over    = false

    // a subscriber that throws loses the frame, and no other subscriber does
    def give(frame: RelayFrame): Unit = withLock(calling)(if !over then Try(onFrame(frame)): Unit)

    def cancel(): Unit =
      withLock(calling) { over = true }
      withLock(lock) {
        subscriptions = subscriptions.updatedWith(route)(_.map(_.filterNot(_ eq this)).filter(_.nonEmpty))
      }
