package org.llm4s.runner

import org.llm4s.error.CancelledError

import java.util.concurrent.{ ExecutorService, TimeUnit }
import scala.concurrent.duration.FiniteDuration

/** Stopping the runner's thread pools at shutdown (#4031). */
private[runner] object PoolStop {

  /**
   * Shuts `pool` down, waits up to `wait` for its tasks to end, and stops the ones still running then. On an
   * interrupted thread it does the same and returns with the interrupt still set: the interrupt is taken off for the
   * wait, never thrown out of it, as `Try` would (it does not catch `InterruptedException`).
   */
  def stop(pool: ExecutorService, wait: FiniteDuration): Unit = {
    pool.shutdown()
    val interrupted = Thread.interrupted()
    val ended       = CancelledError.catchInterrupt(pool.awaitTermination(wait.toMillis, TimeUnit.MILLISECONDS))
    if (!ended.contains(true)) pool.shutdownNow(): Unit
    if (interrupted || ended.isLeft) Thread.currentThread().interrupt()
  }
}
