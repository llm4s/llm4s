package org.llm4s.javaapi

import org.llm4s.reliability.RetryPolicy
import org.llm4s.types.Result

import java.time.Duration

/**
 * How often a client sends a call again after a failure that may pass, and how long it waits in between, for the
 * `retry` of every client builder (#4502): the Java form of [[org.llm4s.reliability.RetryPolicy RetryPolicy]].
 *
 * {{{
 * Llm4s.openAi().apiKey(apiKey).model("gpt-5.6-luna")
 *     .retry(JRetry.exponential(4, Duration.ofSeconds(1), Duration.ofSeconds(20)))
 *     .build();
 * }}}
 *
 * A failure is sent again when `LlmException.isRetryable()` is `true` for it: a rate limit, a timeout, a network error,
 * a 5xx. When the provider said how long to wait (its `Retry-After`), that is the wait, not the delay set here; a rate
 * limit without a `Retry-After` waits 30 seconds. A `Retry-After` longer than two minutes, and than the longest delay
 * set here, is not waited for: the call ends with the error, which carries it as `getRetryAfter()`.
 *
 * The factories do not throw: a value out of range gives a policy that the builder's `build()` refuses with a failed
 * result of kind `VALIDATION` naming the value.
 */
final class JRetry private[javaapi] (
  token: FacadeToken,
  private[javaapi] val policy: Result[RetryPolicy],
  settings: String
) {

  FacadeToken.check(token, "JRetry")

  override def toString: String = policy.fold(e => s"JRetry(invalid: ${e.message})", _ => s"JRetry($settings)")
}

object JRetry {

  /**
   * Waits 1 second before the second attempt, then 2, 4 and so on, up to 32 seconds.
   *
   * @param maxAttempts the most attempts one call makes, the first included, at least 1: 3 is the first try and up to
   *                    two more
   */
  def exponential(maxAttempts: Int): JRetry =
    exponential(maxAttempts, Duration.ofSeconds(1), Duration.ofSeconds(32))

  /**
   * Waits `baseDelay` before the second attempt and twice as long before each one after it, never longer than
   * `maxDelay`.
   *
   * @param maxAttempts the most attempts one call makes, the first included, at least 1
   * @param baseDelay the first wait, not negative
   * @param maxDelay the longest wait, not negative
   */
  def exponential(maxAttempts: Int, baseDelay: Duration, maxDelay: Duration): JRetry =
    new JRetry(
      FacadeToken.INSTANCE,
      for {
        attempts <- ClientBuilds.atLeastOne("retry.maxAttempts", maxAttempts)
        base     <- ClientBuilds.notNegative("retry.baseDelay", baseDelay)
        longest  <- ClientBuilds.notNegative("retry.maxDelay", maxDelay)
      } yield RetryPolicy.exponentialBackoff(attempts, base, longest),
      s"exponential, maxAttempts=$maxAttempts, baseDelay=$baseDelay, maxDelay=$maxDelay"
    )

  /**
   * Waits `delay` before every attempt after the first.
   *
   * @param maxAttempts the most attempts one call makes, the first included, at least 1
   * @param delay the wait, not negative
   */
  def fixed(maxAttempts: Int, delay: Duration): JRetry =
    new JRetry(
      FacadeToken.INSTANCE,
      for {
        attempts <- ClientBuilds.atLeastOne("retry.maxAttempts", maxAttempts)
        wait     <- ClientBuilds.notNegative("retry.delay", delay)
      } yield RetryPolicy.fixedDelay(attempts, wait),
      s"fixed, maxAttempts=$maxAttempts, delay=$delay"
    )
}
