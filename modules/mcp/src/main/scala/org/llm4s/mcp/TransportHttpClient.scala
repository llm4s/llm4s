package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.SetHasAsScala
import scala.util.Using

/**
 * The HTTP client of a transport, which closes it with itself if it created it ([[owned]]); one it was given is the
 * caller's (#3078).
 *
 * Closing a JDK client waits for its requests, so a [[close]] waits a second at most for it. While a handshake runs
 * ([[handshake]]) the client is left to it, so that it can still end a session it was given. The handshake does not wait
 * for the client either: the event stream it opened may still be open as it returns, for its caller to close.
 */
final private[mcp] class TransportHttpClient(val client: Llm4sHttpClient, owned: Boolean) {
  private val handshakes = new AtomicInteger(0)
  private val closing    = new AtomicBoolean(false)
  private val closed     = new AtomicBoolean(false)
  private val background = ConcurrentHashMap.newKeySet[Thread]() // what `detached` has started

  /** Runs `body`, which the client stays open for; the last to finish after [[close]] has it closed, on another thread. */
  def handshake[A](body: => A): A = {
    handshakes.incrementAndGet(): Unit
    Using.resource(finished)(_ => body)
  }

  /**
   * Runs `body` as a [[handshake]] on a thread of its own, which an interrupt of the caller does not reach, and does not
   * wait for it: [[awaitDetached]] does.
   */
  def detached(body: => Unit): Unit = {
    handshakes.incrementAndGet(): Unit
    background.removeIf(!_.isAlive): Unit
    background.add(Thread.ofVirtual().start(() => Using.resource(finished)(_ => body))): Unit
  }

  /** Waits a second at most for all that [[detached]] has started. */
  def awaitDetached(): Unit = waitFor(background.asScala.toSeq)

  /** Runs `body` with this thread's interrupt set aside, and set again after it; an interrupt meanwhile is kept too. */
  def uninterrupted[A](body: => Result[A]): Result[A] = {
    val interrupted = Thread.interrupted()
    Using.resource((() => if (interrupted) Thread.currentThread().interrupt()): AutoCloseable)(_ =>
      CancelledError.attempt("mcp.close")(body)
    )
  }

  private def finished: AutoCloseable = () =>
    if (handshakes.decrementAndGet() == 0 && closing.get && owned) Thread.ofVirtual().start(() => release()): Unit

  def close(): Unit = {
    closing.set(true)
    if (handshakes.get == 0 && owned) waitFor(Seq(Thread.ofVirtual().start(() => release())))
  }

  /** Waits a second at most for all of `threads`, on an interrupted thread too, whose interrupt is kept. */
  private def waitFor(threads: Seq[Thread]): Unit = {
    val until       = System.nanoTime() + 1.second.toNanos
    var interrupted = Thread.interrupted()
    threads.foreach { thread =>
      while (thread.isAlive && System.nanoTime() < until)
        CancelledError
          .catchInterrupt(thread.join(Duration.ofNanos((until - System.nanoTime()).max(1L))))
          .left
          .foreach(_ => interrupted = true)
    }
    if (interrupted) Thread.currentThread().interrupt()
  }

  private def release(): Unit = if (closed.compareAndSet(false, true)) client.close()
}

private[mcp] object TransportHttpClient {
  def of(http: MCPHttpOptions): TransportHttpClient =
    new TransportHttpClient(http.httpClient.getOrElse(Llm4sHttpClient.create()), http.httpClient.isEmpty)
}
