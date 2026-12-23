package org.llm4s.rag

import org.llm4s.error.{ CancelledError, LLMError, SimpleError }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

class BoundedParallelSpec extends AnyFlatSpec with Matchers {

  private def itemFailure(item: Int, e: Throwable): LLMError = SimpleError(s"item $item failed: ${e.getMessage}")

  // =========================================================================
  // map: results and their order
  // =========================================================================

  "BoundedParallel.map" should "return no results for no items" in {
    BoundedParallel.map(Seq.empty[Int], 4, "spec")(i => Right(i))(itemFailure) shouldBe Right(Seq())
  }

  it should "return the results in the order of the items, even when later items finish first" in {
    val items = Seq(1, 2, 3, 4)
    val result = BoundedParallel.map(items, 4, "spec") { i =>
      Thread.sleep((5 - i) * 30L)
      Right(i * 10)
    }(itemFailure)

    result shouldBe Right(Seq(Right(10), Right(20), Right(30), Right(40)))
  }

  // =========================================================================
  // map: the concurrency bound
  // =========================================================================

  it should "never run more than maxConcurrency items at once" in {
    val inFlight    = new AtomicInteger(0)
    val maxInFlight = new AtomicInteger(0)
    val result = BoundedParallel.map(1 to 6, 2, "spec") { i =>
      val now = inFlight.incrementAndGet()
      maxInFlight.accumulateAndGet(now, (a, b) => math.max(a, b)): Unit
      Thread.sleep(20)
      inFlight.decrementAndGet(): Unit
      Right(i)
    }(itemFailure)

    result shouldBe Right((1 to 6).map(Right(_)))
    maxInFlight.get should be <= 2
  }

  // =========================================================================
  // map: an item's failure
  // =========================================================================

  it should "turn a throw from f into that item's failure and leave the other items' results" in {
    val result = BoundedParallel.map(Seq(1, 2, 3), 4, "spec") { i =>
      if (i == 2) throw new IllegalStateException("boom")
      Right(i)
    }(itemFailure)

    result shouldBe Right(Seq(Right(1), Left(SimpleError("item 2 failed: boom")), Right(3)))
  }

  // =========================================================================
  // map: the calling thread
  // =========================================================================

  it should "run a single item on the calling thread" in {
    val caller  = Thread.currentThread()
    val threads = new ConcurrentLinkedQueue[Thread]()
    val result = BoundedParallel.map(Seq(1), 4, "spec") { i =>
      threads.add(Thread.currentThread())
      Right(i)
    }(itemFailure)

    result shouldBe Right(Seq(Right(1)))
    threads.asScala.toList shouldBe List(caller)
  }

  it should "run every item on the calling thread when maxConcurrency is 1" in {
    val caller  = Thread.currentThread()
    val threads = new ConcurrentLinkedQueue[Thread]()
    val result = BoundedParallel.map(Seq(1, 2, 3), 1, "spec") { i =>
      threads.add(Thread.currentThread())
      Right(i)
    }(itemFailure)

    result shouldBe Right(Seq(Right(1), Right(2), Right(3)))
    threads.asScala.toList shouldBe List(caller, caller, caller)
  }

  // =========================================================================
  // map: an interrupted caller
  // =========================================================================

  it should "cancel without running an item when the caller is already interrupted" in {
    val ran = new AtomicInteger(0)
    Thread.currentThread().interrupt()
    val result = BoundedParallel.map(Seq(1, 2, 3), 1, "spec") { i =>
      ran.incrementAndGet(): Unit
      Right(i)
    }(itemFailure)
    val stillInterrupted = Thread.interrupted()

    result shouldBe Left(CancelledError("spec"))
    ran.get shouldBe 0
    stillInterrupted shouldBe true
  }

  it should "cancel a parallel call when the caller is already interrupted, and leave the flag set" in {
    Thread.currentThread().interrupt()
    val result           = BoundedParallel.map(Seq(1, 2, 3), 4, "spec")(i => Right(i))(itemFailure)
    val stillInterrupted = Thread.interrupted()

    result shouldBe Left(CancelledError("spec"))
    stillInterrupted shouldBe true
  }

  // =========================================================================
  // withTimeout
  // =========================================================================

  "BoundedParallel.withTimeout" should "return the body's result when it finishes in time" in {
    BoundedParallel.withTimeout(5.seconds, "spec")(Right(42))(
      SimpleError("timed out"),
      e => SimpleError(s"failed: ${e.getMessage}")
    ) shouldBe Right(42)
  }

  it should "return onTimeout well before a slow body would finish" in {
    val started = System.nanoTime()
    val result = BoundedParallel.withTimeout(100.millis, "spec") {
      Thread.sleep(5000)
      Right(42)
    }(SimpleError("timed out"), e => SimpleError(s"failed: ${e.getMessage}"))
    val elapsed = (System.nanoTime() - started).nanos

    result shouldBe Left(SimpleError("timed out"))
    elapsed should be < 3.seconds
  }

  it should "turn a throw from the body into failure" in {
    BoundedParallel.withTimeout[Int](5.seconds, "spec")(throw new IllegalStateException("boom"))(
      SimpleError("timed out"),
      e => SimpleError(s"failed: ${e.getMessage}")
    ) shouldBe Left(SimpleError("failed: boom"))
  }
}
