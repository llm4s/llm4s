package org.llm4s.runner

import org.llm4s.error.CancelledError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import scala.concurrent.duration._

class PoolStopSpec extends AnyFlatSpec with Matchers {

  /** A pool running one task that waits until it is interrupted; the latch counts down once it is. */
  private def busyPool() = {
    val pool    = Executors.newCachedThreadPool()
    val started = new CountDownLatch(1)
    val stopped = new CountDownLatch(1)
    pool.execute { () =>
      started.countDown()
      if (CancelledError.catchInterrupt(new CountDownLatch(1).await()).isLeft) stopped.countDown()
    }
    started.await(5, TimeUnit.SECONDS) shouldBe true
    (pool, stopped)
  }

  "PoolStop.stop" should "stop a pool whose task is still running, on an interrupted thread, and keep the interrupt" in {
    val (pool, stopped) = busyPool()
    Thread.currentThread().interrupt()
    val outcome     = CancelledError.catchInterrupt(PoolStop.stop(pool, 200.millis))
    val interrupted = Thread.interrupted()

    outcome shouldBe Right(())
    interrupted shouldBe true
    stopped.await(5, TimeUnit.SECONDS) shouldBe true
    pool.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
  }

  it should "stop a task still running after the wait, on a thread that is not interrupted" in {
    val (pool, stopped) = busyPool()
    PoolStop.stop(pool, 200.millis)

    Thread.currentThread().isInterrupted shouldBe false
    stopped.await(5, TimeUnit.SECONDS) shouldBe true
    pool.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
  }
}
