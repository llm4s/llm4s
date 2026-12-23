package org.llm4s.agent.testkit

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Instant, LocalDateTime, ZoneId, ZoneOffset }
import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import scala.concurrent.duration.*

class ManualClockSpec extends AnyFlatSpec with Matchers:

  private val start   = Instant.parse("2026-01-15T10:00:00Z")
  private val kolkata = ZoneId.of("Asia/Kolkata")

  "ManualClock" should "read its start, in UTC unless given a zone" in {
    val clock = ManualClock(start)
    clock.instant() shouldBe start
    clock.getZone shouldBe ZoneOffset.UTC
    clock.millis() shouldBe start.toEpochMilli
    ManualClock(start, kolkata).getZone shouldBe kolkata
  }

  it should "advance exactly, to the nanosecond" in {
    val clock = ManualClock(start)
    clock.advance(1.second)
    clock.instant() shouldBe start.plusSeconds(1)
    clock.advance(1.nano)
    clock.instant() shouldBe start.plusSeconds(1).plusNanos(1)
    clock.millis() shouldBe start.toEpochMilli + 1000
  }

  it should "be set forward and backwards" in {
    val clock = ManualClock(start)
    clock.set(start.plusSeconds(3600))
    clock.instant() shouldBe start.plusSeconds(3600)
    clock.set(start.minusSeconds(60))
    clock.instant() shouldBe start.minusSeconds(60)
  }

  "ManualClock.withZone" should "give a view in the new zone that follows the clock" in {
    val clock = ManualClock(start)
    val view  = clock.withZone(kolkata)
    view.instant() shouldBe start
    view.getZone shouldBe kolkata
    clock.getZone shouldBe ZoneOffset.UTC

    clock.advance(90.seconds)
    view.instant() shouldBe start.plusSeconds(90)
    clock.set(start.minusSeconds(5))
    view.instant() shouldBe start.minusSeconds(5)
    view.millis() shouldBe start.minusSeconds(5).toEpochMilli
  }

  it should "give a view of a view that still follows the original clock" in {
    val clock     = ManualClock(start)
    val tokyo     = ZoneId.of("Asia/Tokyo")
    val viewOfOne = clock.withZone(kolkata).withZone(tokyo)
    viewOfOne.getZone shouldBe tokyo
    clock.advance(1.minute)
    viewOfOne.instant() shouldBe start.plusSeconds(60)
    clock.set(start)
    viewOfOne.instant() shouldBe start
  }

  it should "give the local time of the clock's instant to java.time" in {
    val clock = ManualClock(start)
    LocalDateTime.now(clock.withZone(kolkata)) shouldBe LocalDateTime.parse("2026-01-15T15:30:00")
    clock.advance(1.hour)
    LocalDateTime.now(clock.withZone(kolkata)) shouldBe LocalDateTime.parse("2026-01-15T16:30:00")
    LocalDateTime.now(clock) shouldBe LocalDateTime.parse("2026-01-15T11:00:00")
  }

  "ManualClock.advance" should "lose no step when called from several threads at once" in {
    val clock   = ManualClock(start)
    val threads = 8
    val pool    = Executors.newFixedThreadPool(threads)
    val ready   = CountDownLatch(1)
    val done    = CountDownLatch(threads)
    (1 to threads).foreach { _ =>
      pool.execute { () =>
        ready.await()
        (1 to 1000).foreach(_ => clock.advance(1.milli))
        done.countDown()
      }
    }
    ready.countDown()
    val finished = done.await(10, TimeUnit.SECONDS)
    pool.shutdown()
    finished shouldBe true
    clock.instant() shouldBe start.plusSeconds(8)
  }
