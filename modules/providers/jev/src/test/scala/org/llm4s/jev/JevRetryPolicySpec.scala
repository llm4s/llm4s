package org.llm4s.jev

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class JevRetryPolicySpec extends AnyFlatSpec with Matchers {

  private val base = JevRetryPolicy.default

  /** The message of the `ConfigurationError` `result` must be. */
  private def refusal(result: Result[JevRetryPolicy]): String =
    result match {
      case Left(error: ConfigurationError) => error.message
      case other                           => fail(s"expected a ConfigurationError, got $other")
    }

  private def accepted(policy: JevRetryPolicy): Unit =
    policy.validate shouldBe Right(policy)

  "JevRetryPolicy.default and none" should "both validate" in {
    accepted(JevRetryPolicy.default)
    accepted(JevRetryPolicy.none)
  }

  "JevRetryPolicy.none" should "be the default with no retries" in {
    val none = JevRetryPolicy.none
    none.maxRetries shouldBe 0
    none.backoffInitial shouldBe base.backoffInitial
    none.backoffMax shouldBe base.backoffMax
    none.jitter shouldBe base.jitter
    none.budget shouldBe base.budget
  }

  "validate" should "accept maxRetries from 0 to MaxRetriesLimit and refuse -1 and 11" in {
    JevRetryPolicy.MaxRetriesLimit shouldBe 10
    accepted(base.withMaxRetries(0))
    accepted(base.withMaxRetries(10))
    refusal(base.withMaxRetries(-1).validate) should include("llm4s.jev.retry.maxRetries")
    refusal(base.withMaxRetries(11).validate) should include("llm4s.jev.retry.maxRetries")
  }

  it should "accept a backoffInitial of zero and refuse a negative one" in {
    accepted(base.withBackoffInitial(Duration.Zero))
    refusal(base.withBackoffInitial(-1.milli).validate) should include("llm4s.jev.retry.backoffInitial")
  }

  it should "accept a backoffMax equal to backoffInitial and refuse one a millisecond shorter" in {
    accepted(base.withBackoffInitial(2.seconds).withBackoffMax(2.seconds))
    refusal(base.withBackoffInitial(2.seconds).withBackoffMax(1999.millis).validate) should include(
      "llm4s.jev.retry.backoffMax"
    )
  }

  it should "accept a jitter of 0 and 1 and refuse one just outside, or NaN" in {
    accepted(base.withJitter(0.0))
    accepted(base.withJitter(1.0))
    Seq(-0.01, 1.01, Double.NaN).foreach { jitter =>
      withClue(s"jitter $jitter: ") {
        refusal(base.withJitter(jitter).validate) should include("llm4s.jev.retry.jitter")
      }
    }
  }

  it should "accept a budget of a millisecond and refuse zero or a negative one" in {
    accepted(base.withBudget(1.milli))
    refusal(base.withBudget(Duration.Zero).validate) should include("llm4s.jev.retry.budget")
    refusal(base.withBudget(-1.second).validate) should include("llm4s.jev.retry.budget")
  }

  it should "report the first problem when there are several" in {
    val all = base.withMaxRetries(-1).withBackoffInitial(-1.milli).withJitter(2.0).withBudget(Duration.Zero)
    refusal(all.validate) should include("llm4s.jev.retry.maxRetries")
    refusal(all.withMaxRetries(1).validate) should include("llm4s.jev.retry.backoffInitial")
    refusal(all.withMaxRetries(1).withBackoffInitial(1.second).withBackoffMax(1.milli).validate) should include(
      "llm4s.jev.retry.backoffMax"
    )
    refusal(all.withMaxRetries(1).withBackoffInitial(Duration.Zero).validate) should include("llm4s.jev.retry.jitter")
    refusal(all.withMaxRetries(1).withBackoffInitial(Duration.Zero).withJitter(0.5).validate) should include(
      "llm4s.jev.retry.budget"
    )
  }

  "the with* setters" should "each change only their own field" in {
    base.withMaxRetries(7) shouldBe JevRetryPolicy(maxRetries = 7)
    base.withBackoffInitial(1.second) shouldBe JevRetryPolicy(backoffInitial = 1.second)
    base.withBackoffMax(9.seconds) shouldBe JevRetryPolicy(backoffMax = 9.seconds)
    base.withJitter(0.5) shouldBe JevRetryPolicy(jitter = 0.5)
    base.withBudget(1.minute) shouldBe JevRetryPolicy(budget = 1.minute)
    JevRetryPolicy() shouldBe base
  }
}
