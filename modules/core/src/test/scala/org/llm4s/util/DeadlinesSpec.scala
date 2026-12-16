package org.llm4s.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class DeadlinesSpec extends AnyFlatSpec with Matchers {

  // the longest FiniteDuration there is: how a caller says "no timeout" (#4021)
  private def forever: FiniteDuration = FiniteDuration(Long.MaxValue, NANOSECONDS)

  "Deadlines.after" should "build a deadline from the longest timeout without overflowing, as MaxWait from now" in {
    val deadline = Deadlines.after(forever)
    deadline.timeLeft should be <= Deadlines.MaxWait
    deadline.timeLeft should be > (Deadlines.MaxWait - 1.minute)
  }

  it should "keep a short timeout as it is" in {
    Deadlines.after(2.seconds).timeLeft should ((be <= 2.seconds).and(be > 1.second))
  }

  "Deadlines.scaled" should "multiply a timeout, capping a product past MaxWait instead of overflowing" in {
    Deadlines.scaled(2.seconds, 4) shouldBe 8.seconds
    Deadlines.scaled(forever, 4) shouldBe Deadlines.MaxWait
    Deadlines.scaled(Deadlines.MaxWait, 4) shouldBe Deadlines.MaxWait
    Deadlines.scaled(3.seconds, 0) shouldBe 3.seconds
  }

  "Deadlines.passed" should "read a System.nanoTime deadline that wrapped past Long.MaxValue as not passed" in {
    Deadlines.passed(System.nanoTime() + forever.toNanos) shouldBe false
    Deadlines.passed(System.nanoTime() + 1.hour.toNanos) shouldBe false
    Deadlines.passed(System.nanoTime() - 1) shouldBe true
  }
}
