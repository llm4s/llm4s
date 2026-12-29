package org.llm4s.spring

import org.llm4s.error.ConfigurationError
import org.llm4s.reliability.{ CircuitBreakerConfig, ReliabilityConfig, RetryPolicy }
import org.llm4s.types.Result

import java.time.Duration
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters.*
import scala.util.Try

/** Reads `llm4s.reliability.*` (#4502). */
private[spring] object ReliabilitySettings {

  /**
   * The retries, circuit breaker and deadline that `properties` ask for, or an error naming the first property out of
   * range. Every property is checked, those of a feature that is off too. Retrying starts at 2 attempts and the circuit
   * breaker at 1 failure, so with their defaults, 1 and 0, and no deadline there is nothing to add to the client.
   */
  def of(properties: ReliabilityProperties): Result[Option[ReliabilityConfig]] = {
    val (retry, breaker) = (properties.retry, properties.circuitBreaker)
    for {
      attempts  <- atLeast(1, "retry.max-attempts", retry.maxAttempts)
      base      <- notNegative("retry.base-delay", retry.baseDelay)
      longest   <- notNegative("retry.max-delay", retry.maxDelay)
      failures  <- atLeast(0, "circuit-breaker.failure-threshold", breaker.failureThreshold)
      recovery  <- notNegative("circuit-breaker.recovery-timeout", breaker.recoveryTimeout)
      successes <- atLeast(1, "circuit-breaker.success-threshold", breaker.successThreshold)
      deadline <- Option(properties.deadline).fold[Result[Option[FiniteDuration]]](Right(None))(
        positive("deadline", _).map(Some(_))
      )
    } yield Option.when(attempts > 1 || failures > 0 || deadline.isDefined)(
      ReliabilityConfig(
        retryPolicy =
          if (attempts > 1) RetryPolicy.exponentialBackoff(attempts, base, longest) else RetryPolicy.noRetry,
        circuitBreaker =
          if (failures > 0) CircuitBreakerConfig(failures, recovery, successes) else CircuitBreakerConfig.disabled,
        deadline = deadline
      )
    )
  }

  private def refused(property: String, rule: String, value: Any): Result[Nothing] = {
    val key = s"llm4s.reliability.$property"
    Left(ConfigurationError(s"$key must $rule, got $value", List(key)))
  }

  private def atLeast(least: Int, property: String, value: Int): Result[Int] =
    if (value >= least) Right(value) else refused(property, s"be at least $least", value)

  private def notNegative(property: String, value: Duration): Result[FiniteDuration] =
    if (value == null || value.isNegative) refused(property, "not be negative", value) else finite(property, value)

  private def positive(property: String, value: Duration): Result[FiniteDuration] =
    if (value.isNegative || value.isZero) refused(property, "be more than zero", value) else finite(property, value)

  private def finite(property: String, value: Duration): Result[FiniteDuration] =
    Try(value.toScala).toOption.toRight(value).left.flatMap(refused(property, "be at most 292 years", _))
}
