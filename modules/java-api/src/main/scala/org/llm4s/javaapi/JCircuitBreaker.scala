package org.llm4s.javaapi

import org.llm4s.reliability.CircuitBreakerConfig
import org.llm4s.types.Result

import java.time.Duration

/**
 * When a client stops calling a provider that keeps failing, for the `circuitBreaker` of every client builder (#4502):
 * the Java form of [[org.llm4s.reliability.CircuitBreakerConfig CircuitBreakerConfig]].
 *
 * {{{
 * Llm4s.openAi().apiKey(apiKey).model("gpt-5.6-luna")
 *     .circuitBreaker(JCircuitBreaker.of(5, Duration.ofSeconds(30)))
 *     .build();
 * }}}
 *
 * Once `failureThreshold` calls in a row have failed, the circuit opens: for `recoveryTimeout` every call fails at once
 * with a [[org.llm4s.error.CircuitOpenError CircuitOpenError]] (kind `OTHER`, not retryable) and no request is sent.
 * Then one call at a time is let through, and after `successThreshold` of them succeeded the circuit closes again. A
 * call and its retries count as one, and a request the provider refused for what it is (a 400, a prompt too long, an
 * unknown model, the content filter) is not a failure of the provider. The circuit belongs to the client: two clients
 * of one provider do not share it.
 *
 * The factories do not throw: a value out of range gives a breaker that the builder's `build()` refuses with a failed
 * result of kind `VALIDATION` naming the value.
 */
final class JCircuitBreaker private[javaapi] (
  token: FacadeToken,
  private[javaapi] val config: Result[CircuitBreakerConfig],
  settings: String
) {

  FacadeToken.check(token, "JCircuitBreaker")

  override def toString: String =
    config.fold(e => s"JCircuitBreaker(invalid: ${e.message})", _ => s"JCircuitBreaker($settings)")
}

object JCircuitBreaker {

  /**
   * A circuit that closes again after 2 successes.
   *
   * @param failureThreshold the calls in a row that must fail to open the circuit, at least 1
   * @param recoveryTimeout how long the open circuit refuses calls, not negative
   */
  def of(failureThreshold: Int, recoveryTimeout: Duration): JCircuitBreaker = of(failureThreshold, recoveryTimeout, 2)

  /**
   * @param failureThreshold the calls in a row that must fail to open the circuit, at least 1
   * @param recoveryTimeout how long the open circuit refuses calls, not negative
   * @param successThreshold the calls let through after that which must succeed to close it, at least 1
   */
  def of(failureThreshold: Int, recoveryTimeout: Duration, successThreshold: Int): JCircuitBreaker =
    new JCircuitBreaker(
      FacadeToken.INSTANCE,
      for {
        failures  <- ClientBuilds.atLeastOne("circuitBreaker.failureThreshold", failureThreshold)
        recovery  <- ClientBuilds.notNegative("circuitBreaker.recoveryTimeout", recoveryTimeout)
        successes <- ClientBuilds.atLeastOne("circuitBreaker.successThreshold", successThreshold)
      } yield CircuitBreakerConfig(failures, recovery, successes),
      s"failureThreshold=$failureThreshold, recoveryTimeout=$recoveryTimeout, successThreshold=$successThreshold"
    )
}
