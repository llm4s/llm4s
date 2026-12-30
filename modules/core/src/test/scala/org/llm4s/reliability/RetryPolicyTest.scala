package org.llm4s.reliability

import org.llm4s.error._
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration._

class RetryPolicyTest extends AnyFunSuite with Matchers {

  test("exponentialBackoff calculates correct delays") {
    val policy = RetryPolicy.exponentialBackoff(maxAttempts = 4, baseDelay = 1.second, maxDelay = 10.seconds)
    val error  = TimeoutError("test", 1.second, "test-op")

    policy.maxAttempts shouldBe 4
    policy.delayFor(1, error) shouldBe 1.second
    policy.delayFor(2, error) shouldBe 2.seconds
    policy.delayFor(3, error) shouldBe 4.seconds
    policy.delayFor(4, error) shouldBe 8.seconds
  }

  test("exponentialBackoff respects maxDelay cap") {
    val policy = RetryPolicy.exponentialBackoff(maxAttempts = 10, baseDelay = 1.second, maxDelay = 5.seconds)
    val error  = TimeoutError("test", 1.second, "test-op")

    policy.delayFor(1, error) shouldBe 1.second
    policy.delayFor(2, error) shouldBe 2.seconds
    policy.delayFor(3, error) shouldBe 4.seconds
    policy.delayFor(4, error) shouldBe 5.seconds // Capped
    policy.delayFor(5, error) shouldBe 5.seconds // Capped
  }

  test("exponentialBackoff respects server-provided Retry-After header") {
    val policy = RetryPolicy.exponentialBackoff(maxAttempts = 3, baseDelay = 1.second)
    val rateLimitError = RateLimitError(
      provider = ProviderId("test"),
      retryAfter = 5.seconds
    )

    // Should use server delay instead of exponential
    policy.delayFor(1, rateLimitError) shouldBe 5.seconds
    policy.delayFor(2, rateLimitError) shouldBe 5.seconds
  }

  // An exponential backoff of 1s, 2s, 4s, ... whose random draw is always `sample`
  private def jittered(jitter: Double, sample: Double, maxDelay: FiniteDuration = 32.seconds): RetryPolicy =
    new ExponentialBackoff(maxAttempts = 5, baseDelay = 1.second, maxDelay = maxDelay, jitter, () => sample)

  test("exponentialBackoff without jitter waits the exact delays, whatever the draw") {
    val error = TimeoutError("test", 1.second, "test-op")

    Seq(0.0, 0.5, 0.999).foreach { sample =>
      (1 to 4).map(jittered(0.0, sample).delayFor(_, error)) shouldBe Seq(1.second, 2.seconds, 4.seconds, 8.seconds)
    }
    val policy = RetryPolicy.exponentialBackoff(maxAttempts = 5)
    (1 to 4).map(policy.delayFor(_, error)) shouldBe Seq(1.second, 2.seconds, 4.seconds, 8.seconds)
  }

  test("exponentialBackoff jitter shortens each delay by up to that fraction of it") {
    val error = TimeoutError("test", 1.second, "test-op")

    jittered(0.5, sample = 0.0).delayFor(1, error) shouldBe 1.second
    jittered(0.5, sample = 0.5).delayFor(1, error) shouldBe 750.millis
    jittered(0.5, sample = 0.5).delayFor(3, error) shouldBe 3.seconds
    jittered(1.0, sample = 0.0).delayFor(2, error) shouldBe 2.seconds
    jittered(1.0, sample = 0.25).delayFor(2, error) shouldBe 1500.millis
    jittered(1.0, sample = 0.75).delayFor(2, error) shouldBe 500.millis
  }

  test("exponentialBackoff jitter is taken from the capped delay, so no wait exceeds maxDelay") {
    val error = TimeoutError("test", 1.second, "test-op")

    jittered(0.5, sample = 0.0, maxDelay = 5.seconds).delayFor(4, error) shouldBe 5.seconds
    jittered(0.5, sample = 0.5, maxDelay = 5.seconds).delayFor(4, error) shouldBe 3750.millis
    jittered(1.0, sample = 0.5, maxDelay = 5.seconds).delayFor(Int.MaxValue, error) shouldBe 2500.millis
  }

  test("exponentialBackoff draws a new wait each time, between (1 - jitter) of the delay and the delay") {
    val policy = RetryPolicy.exponentialBackoff(maxAttempts = 5, maxDelay = 5.seconds, jitter = 0.8)
    val error  = TimeoutError("test", 1.second, "test-op")

    Seq(1 -> 1.second, 2 -> 2.seconds, 3 -> 4.seconds, 4 -> 5.seconds).foreach { case (attempt, longest) =>
      val waits = (1 to 200).map(_ => policy.delayFor(attempt, error).toNanos)
      // One nanosecond of slack at the lower end for the Double arithmetic
      all(waits) should ((be >= longest.toNanos / 5 - 1).and(be <= longest.toNanos))
      waits.distinct.size should be > 1
    }
  }

  test("exponentialBackoff never jitters a delay the server asked for, nor the default for a rate limit") {
    val policy = jittered(1.0, sample = 0.9)

    policy.delayFor(1, RateLimitError(ProviderId("test"), 10.seconds)) shouldBe 10.seconds
    policy.delayFor(1, ServiceError(503, ProviderId("test"), "busy").withRetryAfter(7.seconds)) shouldBe 7.seconds
    policy.delayFor(1, RateLimitError(ProviderId("test"))) shouldBe RetryPolicy.DefaultRateLimitDelay
  }

  test("linearBackoff calculates correct delays") {
    val policy = RetryPolicy.linearBackoff(maxAttempts = 4, baseDelay = 2.seconds)
    val error  = TimeoutError("test", 1.second, "test-op")

    policy.maxAttempts shouldBe 4
    policy.delayFor(1, error) shouldBe 2.seconds
    policy.delayFor(2, error) shouldBe 4.seconds
    policy.delayFor(3, error) shouldBe 6.seconds
    policy.delayFor(4, error) shouldBe 8.seconds
  }

  test("fixedDelay returns constant delay") {
    val policy = RetryPolicy.fixedDelay(maxAttempts = 5, delay = 3.seconds)
    val error  = TimeoutError("test", 1.second, "test-op")

    policy.maxAttempts shouldBe 5
    policy.delayFor(1, error) shouldBe 3.seconds
    policy.delayFor(2, error) shouldBe 3.seconds
    policy.delayFor(3, error) shouldBe 3.seconds
  }

  test("noRetry policy has maxAttempts = 1 and nothing is retryable") {
    val policy = RetryPolicy.noRetry

    policy.maxAttempts shouldBe 1
    policy.isRetryable(RateLimitError(ProviderId("test"), 60.seconds)) shouldBe false
    policy.isRetryable(TimeoutError("test", 1.second, "test")) shouldBe false
    policy.isRetryable(NetworkError("test", None, "test")) shouldBe false
  }

  test("custom policy allows user-defined logic") {
    val policy = RetryPolicy.custom(
      attempts = 3,
      delayFn = (attempt, _) => (attempt * 500).millis,
      retryableFn = {
        case _: TimeoutError => true
        case _               => false
      }
    )

    val timeoutError = TimeoutError("test", 1.second, "test")
    val authError    = AuthenticationError(ProviderId("test"), "test")

    policy.maxAttempts shouldBe 3
    policy.delayFor(1, timeoutError) shouldBe 500.millis
    policy.delayFor(2, timeoutError) shouldBe 1000.millis
    policy.isRetryable(timeoutError) shouldBe true
    policy.isRetryable(authError) shouldBe false
  }

  test("isRetryable returns true for RateLimitError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = RateLimitError(ProviderId("test"), 60.seconds)

    policy.isRetryable(error) shouldBe true
  }

  test("isRetryable returns true for TimeoutError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = TimeoutError("Timed out", 1.second, "test")

    policy.isRetryable(error) shouldBe true
  }

  test("isRetryable returns true for NetworkError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = NetworkError("Connection failed", None, "test")

    policy.isRetryable(error) shouldBe true
  }

  test("isRetryable returns true for ServiceError with 5xx status") {
    val policy = RetryPolicy.exponentialBackoff()

    policy.isRetryable(ServiceError(500, ProviderId("test"), "Internal server error")) shouldBe true
    policy.isRetryable(ServiceError(502, ProviderId("test"), "Bad gateway")) shouldBe true
    policy.isRetryable(ServiceError(503, ProviderId("test"), "Service unavailable")) shouldBe true
  }

  test("isRetryable returns true for ServiceError with 429 (rate limit)") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = ServiceError(429, ProviderId("test"), "Too many requests")

    policy.isRetryable(error) shouldBe true
  }

  test("isRetryable returns true for ServiceError with 408 (timeout)") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = ServiceError(408, ProviderId("test"), "Request timeout")

    policy.isRetryable(error) shouldBe true
  }

  test("isRetryable returns false for ServiceError with 4xx status (except 408/429)") {
    val policy = RetryPolicy.exponentialBackoff()

    policy.isRetryable(ServiceError(400, ProviderId("test"), "Bad request")) shouldBe false
    policy.isRetryable(ServiceError(401, ProviderId("test"), "Unauthorized")) shouldBe false
    policy.isRetryable(ServiceError(403, ProviderId("test"), "Forbidden")) shouldBe false
    policy.isRetryable(ServiceError(404, ProviderId("test"), "Not found")) shouldBe false
  }

  test("isRetryable returns false for AuthenticationError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = AuthenticationError(ProviderId("test"), "Invalid API key")

    policy.isRetryable(error) shouldBe false
  }

  test("isRetryable returns false for ValidationError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = ValidationError("input", "Invalid input")

    policy.isRetryable(error) shouldBe false
  }

  test("isRetryable returns false for ConfigurationError") {
    val policy = RetryPolicy.exponentialBackoff()
    val error  = ConfigurationError("Missing config")

    policy.isRetryable(error) shouldBe false
  }

  test("every policy waits as long as a service error's Retry-After asks") {
    val hinted = ServiceError(503, ProviderId("test"), "unavailable").withRetryAfter(7.seconds)
    Seq(
      RetryPolicy.exponentialBackoff(maxAttempts = 3, baseDelay = 1.second),
      RetryPolicy.linearBackoff(maxAttempts = 3, baseDelay = 1.second),
      RetryPolicy.fixedDelay(maxAttempts = 3, delay = 1.second)
    ).foreach(policy => policy.delayFor(1, hinted) shouldBe 7.seconds)
  }

  test("a service error without Retry-After gets the policy's own backoff, not its 2s default") {
    val unhinted = ServiceError(503, ProviderId("test"), "unavailable")
    RetryPolicy.exponentialBackoff(maxAttempts = 4, baseDelay = 1.second).delayFor(3, unhinted) shouldBe 4.seconds
    RetryPolicy.fixedDelay(maxAttempts = 3, delay = 5.seconds).delayFor(1, unhinted) shouldBe 5.seconds
  }
}
