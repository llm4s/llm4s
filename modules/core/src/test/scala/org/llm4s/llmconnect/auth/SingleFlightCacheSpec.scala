package org.llm4s.llmconnect.auth

import org.llm4s.error.{ LLMError, NetworkError }
import org.llm4s.types.Result
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

class SingleFlightCacheSpec extends AnyWordSpec with Matchers:

  private val start = Instant.parse("2026-10-04T12:00:00Z")

  private val down: LLMError = NetworkError("connection refused", None, "secret-store")

  /** Answers the n-th load with the n-th outcome (the last one once they run out), a value living `lifetime`. */
  final private class Loader(clock: MutableClock, lifetime: FiniteDuration, outcomes: Result[String]*):
    private val calls = new AtomicInteger(0)
    def loads: Int    = calls.get
    def load(): Result[(String, Instant)] =
      val n = calls.incrementAndGet()
      outcomes(math.min(n, outcomes.size) - 1).map(v => (v, clock.instant().plusMillis(lifetime.toMillis)))

  "SingleFlightCache.get" should {
    "serve a fresh value without loading again, and load again once it expires" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 10.seconds, Right("a"), Right("b"))

      cache.get(() => loader.load()) shouldBe Right("a")
      clock.advance(9.seconds)
      cache.get(() => loader.load()) shouldBe Right("a")
      loader.loads shouldBe 1

      clock.advance(1.second)
      cache.get(() => loader.load()) shouldBe Right("b")
      loader.loads shouldBe 2
    }

    "share a failed load for TransientFailureTtl, then load again" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 10.seconds, Left(down), Right("a"))

      cache.get(() => loader.load()) shouldBe Left(down)
      clock.advance(SingleFlightCache.TransientFailureTtl - 1.millisecond)
      cache.get(() => loader.load()) shouldBe Left(down)
      loader.loads shouldBe 1

      clock.advance(1.millisecond)
      cache.get(() => loader.load()) shouldBe Right("a")
      loader.loads shouldBe 2
    }
  }

  "SingleFlightCache.get with staleFor" should {
    "answer a failed load with the expired value, and tell onStale the failure once" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 10.seconds, Right("a"), Left(down))
      val told   = ListBuffer.empty[LLMError]

      cache.get(() => loader.load()) shouldBe Right("a")
      clock.advance(10.seconds)
      cache.get(() => loader.load(), 10.seconds, e => told += e) shouldBe Right("a")
      cache.get(() => loader.load(), 10.seconds, e => told += e) shouldBe Right("a")

      loader.loads shouldBe 2
      told.toList shouldBe List(down)
    }

    "return the failure once the value is staleFor past its instant, without telling onStale" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 10.seconds, Right("a"), Left(down))
      val told   = ListBuffer.empty[LLMError]

      cache.get(() => loader.load()) shouldBe Right("a")
      clock.advance(20.seconds)
      cache.get(() => loader.load(), 10.seconds, e => told += e) shouldBe Left(down)

      clock.advance(1.minute)
      cache.get(() => loader.load(), 10.seconds, e => told += e) shouldBe Left(down)

      loader.loads shouldBe 3
      told shouldBe empty
    }

    "return the failure at once when staleFor is zero" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 10.seconds, Right("a"), Left(down))
      val told   = ListBuffer.empty[LLMError]

      cache.get(() => loader.load()) shouldBe Right("a")
      clock.advance(10.seconds)
      cache.get(() => loader.load(), Duration.Zero, e => told += e) shouldBe Left(down)

      told shouldBe empty
    }
  }

  "SingleFlightCache.invalidateIf and invalidate" should {
    "drop a matching value, keep one that does not match, and drop any value on invalidate" in {
      val clock  = MutableClock(start)
      val cache  = SingleFlightCache[String]("secret.read", clock)
      val loader = Loader(clock, 1.hour, Right("a"), Right("b"), Right("c"))

      cache.get(() => loader.load()) shouldBe Right("a")
      cache.invalidateIf(_ == "a")
      cache.get(() => loader.load()) shouldBe Right("b")
      loader.loads shouldBe 2

      cache.invalidateIf(_ == "a")
      cache.get(() => loader.load()) shouldBe Right("b")
      loader.loads shouldBe 2

      cache.invalidate()
      cache.get(() => loader.load()) shouldBe Right("c")
      loader.loads shouldBe 3
    }
  }
