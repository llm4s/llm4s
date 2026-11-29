package org.llm4s.rag

import org.llm4s.error.{ CancelledError, LLMError }
import org.llm4s.types.Result

import java.util.concurrent.{ Executors, Future as JFuture }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Try, Using }

/**
 * Bounded concurrency and per-task timeouts for the RAG evaluation and benchmark runners (#3018, #3019).
 *
 * Every task runs on a virtual thread of its own, so a task that times out and is interrupted can never leak an
 * interrupt onto unrelated work on a reused pool thread.
 */
private[rag] object BoundedParallel {

  /**
   * `f` over `items`, at most `maxConcurrency` at once, the results in the order of `items`. With one item, or a
   * `maxConcurrency` of 1 or less, the items run one after another on the calling thread. A throw from `f` is returned
   * as `failure(item, throwable)`.
   */
  def map[A, B](items: Seq[A], maxConcurrency: Int, name: String)(f: A => Result[B])(
    failure: (A, Throwable) => LLMError
  ): Seq[Result[B]] = {
    def run(a: A): Result[B] = Try(f(a)).toEither.left.map(e => failure(a, e)).flatten
    if (items.size <= 1 || maxConcurrency <= 1) items.map(run)
    else {
      val factory = Thread.ofVirtual().name(s"$name-", 0).factory()
      Using.resource(Executors.newFixedThreadPool(math.min(maxConcurrency, items.size), factory)) { pool =>
        val futures: Seq[(A, JFuture[Result[B]])] = items.map(a => a -> pool.submit(() => run(a)))
        // `run` never throws, so `get` throws only if this thread is interrupted, which propagates
        futures.map((a, future) => Try(future.get()).toEither.left.map(e => failure(a, e)).flatten)
      }
    }
  }

  /**
   * `body` on a virtual thread of its own, waited for at most `timeout`. When it is not done by then it is
   * interrupted and the result is `Left(onTimeout)`. A blocking call that ignores interrupts keeps its thread until it
   * returns, but its result is discarded. A throw from `body` is `Left(failure(throwable))`; an interrupt of the
   * calling thread interrupts `body` too and is returned as a `CancelledError`, the caller's flag restored.
   */
  def withTimeout[A](timeout: FiniteDuration, name: String)(body: => Result[A])(
    onTimeout: => LLMError,
    failure: Throwable => LLMError
  ): Result[A] = {
    val outcome = new AtomicReference[Option[Result[A]]](None)
    val worker = Thread.ofVirtual().name(name).start { () =>
      val result = CancelledError
        .catchInterrupt(Try(body).toEither.left.map(failure).flatten)
        .left
        .map(_ => CancelledError(name): LLMError)
        .flatten
      outcome.compareAndSet(None, Some(result)): Unit
    }
    CancelledError.catchInterrupt(worker.join(math.max(1L, timeout.toMillis))) match {
      case Left(_) =>
        val cancelled: Result[A] = Left(CancelledError(name))
        outcome.compareAndSet(None, Some(cancelled)): Unit
        worker.interrupt()
        Thread.currentThread().interrupt()
        outcome.get().getOrElse(cancelled)
      case Right(()) =>
        // claim the outcome before interrupting, so a worker that reacts to the interrupt cannot win the race
        if (worker.isAlive && outcome.compareAndSet(None, Some(Left(onTimeout)))) worker.interrupt()
        outcome.get().getOrElse(Left(onTimeout))
    }
  }
}
