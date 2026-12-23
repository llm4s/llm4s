package org.llm4s.rag.loader.internal

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._
import scala.util.Try

class BoundedCacheSpec extends AnyFlatSpec with Matchers {

  // =========================================================================
  // get, put and size
  // =========================================================================

  "BoundedCache" should "return a value that was put, and None for a missing key" in {
    val cache = new BoundedCache[String, Int](10)
    cache.put("a", 1)
    cache.put("b", 2)

    cache.get("a") shouldBe Some(1)
    cache.get("b") shouldBe Some(2)
    cache.get("missing") shouldBe None
    cache.size shouldBe 2
  }

  it should "replace the value of an existing key without growing" in {
    val cache = new BoundedCache[String, Int](10)
    cache.put("a", 1)
    cache.put("a", 2)

    cache.get("a") shouldBe Some(2)
    cache.size shouldBe 1
  }

  // =========================================================================
  // Least-recently-used eviction
  // =========================================================================

  it should "evict the least recently used entry once it holds more than maxEntries" in {
    val cache = new BoundedCache[String, Int](2)
    cache.put("a", 1)
    cache.put("b", 2)
    cache.put("c", 3)

    cache.get("a") shouldBe None
    cache.get("b") shouldBe Some(2)
    cache.get("c") shouldBe Some(3)
    cache.size shouldBe 2
  }

  it should "make an entry the newest when it is read, so the next eviction takes another" in {
    val cache = new BoundedCache[String, Int](2)
    cache.put("a", 1)
    cache.put("b", 2)
    cache.get("a") shouldBe Some(1)
    cache.put("c", 3)

    cache.get("b") shouldBe None
    cache.get("a") shouldBe Some(1)
    cache.get("c") shouldBe Some(3)
    cache.size shouldBe 2
  }

  // =========================================================================
  // getOrElseUpdate
  // =========================================================================

  it should "compute and cache a value on a miss, and not compute it again on a hit" in {
    val cache          = new BoundedCache[String, Int](10)
    val calls          = new AtomicInteger(0)
    def compute(): Int = { calls.incrementAndGet(); 42 }

    cache.getOrElseUpdate("a", compute()) shouldBe 42
    calls.get shouldBe 1
    cache.get("a") shouldBe Some(42)

    cache.getOrElseUpdate("a", compute()) shouldBe 42
    calls.get shouldBe 1
  }

  // =========================================================================
  // clear
  // =========================================================================

  it should "be empty after clear" in {
    val cache = new BoundedCache[String, Int](10)
    cache.put("a", 1)
    cache.put("b", 2)
    cache.clear()

    cache.size shouldBe 0
    cache.get("a") shouldBe None
    cache.get("b") shouldBe None
  }

  // =========================================================================
  // maxEntries validation
  // =========================================================================

  it should "refuse a maxEntries of zero or below" in {
    intercept[IllegalArgumentException](new BoundedCache[String, Int](0))
    intercept[IllegalArgumentException](new BoundedCache[String, Int](-1))
  }

  // =========================================================================
  // Concurrent use
  // =========================================================================

  it should "stay within maxEntries and throw nothing when several threads use it at once" in {
    val maxEntries = 50
    val cache      = new BoundedCache[Int, Int](maxEntries)
    val failures   = new ConcurrentLinkedQueue[Throwable]()
    val oversized  = new AtomicInteger(0)

    val threads = (0 until 8).map { t =>
      new Thread(() =>
        Try {
          (0 until 1000).foreach { i =>
            val k = t * 1000 + i
            cache.put(k, i)
            cache.get(k - 1)
            if (cache.size > maxEntries) oversized.incrementAndGet()
          }
        }.failed.foreach(e => failures.add(e))
      )
    }
    threads.foreach(_.start())
    threads.foreach(_.join(30000))

    threads.filter(_.isAlive) shouldBe empty
    failures.asScala.toList shouldBe empty
    oversized.get shouldBe 0
    cache.size shouldBe maxEntries
  }
}
