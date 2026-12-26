package org.llm4s.agent.graph

import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.util.concurrent.locks.ReentrantLock
import scala.util.Try

/** Who a [[LiveRelay]] gives its frames to, by route, as its contract asks: at most once each, and never once cancelled. */
final private[agent] class RelaySubscriptions:
  /** Guards the state below; never held while `onFrame` runs. */
  private val lock    = new ReentrantLock()
  private var byRoute = Map.empty[RelayRoute, Vector[Subscribed]]
  private var closed  = false

  /** Gives `onFrame` each frame of `threadId`'s route from now on; refused once [[close]] was called. */
  def add(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
    val route      = RelayRoute.of(threadId)
    val subscribed = new Subscribed(route, onFrame)
    withLock(lock) {
      if closed then Left(ValidationError("relay", "it is closed"))
      else
        byRoute = byRoute.updated(route, byRoute.getOrElse(route, Vector.empty) :+ subscribed)
        Right(subscribed)
    }

  /** Whether anyone is given the frames of `route`. */
  def has(route: RelayRoute): Boolean = withLock(lock)(byRoute.contains(route))

  /** Gives `frame` to each subscription of its route, one after the other, on this thread. */
  def give(frame: RelayFrame): Unit =
    withLock(lock)(byRoute.getOrElse(frame.route, Vector.empty)).foreach(_.give(frame))

  /** Cancels every subscription; none is added any more. */
  def close(): Unit =
    val open = withLock(lock) {
      closed = true
      byRoute.values.flatten.toVector
    }
    open.foreach(_.cancel())

  final private class Subscribed(route: RelayRoute, onFrame: RelayFrame => Unit) extends RelaySubscription:
    /** Held while `onFrame` runs, so that [[cancel]] waits for it; one called from it does not wait for itself. */
    private val calling = new ReentrantLock()
    private var over    = false

    // a subscriber that throws loses the frame, and no other subscriber does
    def give(frame: RelayFrame): Unit = withLock(calling)(if !over then Try(onFrame(frame)): Unit)

    def cancel(): Unit =
      withLock(calling) { over = true }
      withLock(lock) {
        byRoute = byRoute.updatedWith(route)(_.map(_.filterNot(_ eq this)).filter(_.nonEmpty))
      }
