package org.llm4s.spring

import org.llm4s.javaapi.{ JLlmClient, LlmErrorKind, LlmException }
import org.llm4s.reliability.CircuitBreakerConfig
import org.llm4s.testkit.LocalProviderTestServer.{ openAICompletion, sendJsonResponse, withServer }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner

import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt

/**
 * `llm4s.reliability.*` (#4502): the auto-configured client's retries, circuit breaker and deadline, against a local
 * server that fails its first requests. With none of the properties set, every call is sent once, as before.
 */
class Llm4sReliabilitySpec extends AnyFlatSpec with Matchers {

  private val runner = new ApplicationContextRunner()
    .withConfiguration(AutoConfigurations.of(classOf[Llm4sAutoConfiguration]))

  private val fastRetries =
    Seq("llm4s.reliability.retry.max-attempts=3", "llm4s.reliability.retry.base-delay=1ms")

  /** The flat form's keys for a client of `baseUrl`. */
  private def flat(baseUrl: String): Seq[String] =
    Seq("llm4s.provider=openai", "llm4s.model=gpt-4o", "llm4s.api-key=k", s"llm4s.base-url=$baseUrl/v1")

  /** The `llm4s.providers.*` form's keys for the same client. */
  private def section(baseUrl: String): Seq[String] = Seq(
    "llm4s.default-provider=main",
    "llm4s.providers.main.provider=openai",
    "llm4s.providers.main.model=gpt-4o",
    "llm4s.providers.main.api-key=k",
    s"llm4s.providers.main.base-url=$baseUrl/v1"
  )

  /** Runs `test` with the client that `properties` configure, whose provider answers its first `failures` requests 503. */
  private def withClient(failures: Int, properties: String => Seq[String])(
    test: (JLlmClient, AtomicInteger) => Any
  ): Unit = {
    val requests = new AtomicInteger
    withServer("/") { exchange =>
      exchange.getRequestBody.readAllBytes(): Unit
      if (requests.getAndIncrement() < failures)
        sendJsonResponse(exchange, 503, """{"error":{"message":"not now"}}""")
      else sendJsonResponse(exchange, 200, openAICompletion("hi"))
    } { baseUrl =>
      runner.withPropertyValues(properties(baseUrl)*).run { ctx =>
        ctx.getStartupFailure shouldBe null
        test(ctx.getBean(classOf[JLlmClient]), requests): Unit
      }
    }
  }

  private def kindOf(client: JLlmClient): LlmErrorKind = client.complete("Say hi").getError().getKind

  "llm4s.reliability.retry" should "send a failed call again, in the flat form and with llm4s.providers" in
    Seq(flat, section).foreach { form =>
      withClient(2, form(_) ++ fastRetries) { (client, requests) =>
        client.complete("Say hi").get() shouldBe "hi"
        requests.get shouldBe 3
      }
    }

  "a client without llm4s.reliability" should "send a call once" in
    withClient(1, flat) { (client, requests) =>
      kindOf(client) shouldBe LlmErrorKind.SERVICE
      requests.get shouldBe 1
    }

  "llm4s.reliability.circuit-breaker" should "open the circuit after failure-threshold failures" in
    withClient(2, flat(_) :+ "llm4s.reliability.circuit-breaker.failure-threshold=2") { (client, requests) =>
      kindOf(client) shouldBe LlmErrorKind.SERVICE
      kindOf(client) shouldBe LlmErrorKind.SERVICE
      client.complete("Say hi").getError().getMessage should startWith("Circuit breaker is open for openai")
      requests.get shouldBe 2
    }

  "llm4s.reliability.deadline" should "leave no time for a retry that would pass it" in
    withClient(
      1,
      flat(_) ++ Seq(
        "llm4s.reliability.retry.max-attempts=2",
        "llm4s.reliability.retry.base-delay=10s",
        "llm4s.reliability.deadline=5s"
      )
    ) { (client, requests) =>
      kindOf(client) shouldBe LlmErrorKind.TIMEOUT
      requests.get shouldBe 1
    }

  "a value out of range" should "fail startup, naming the property, also when its feature is off" in
    Seq(
      ("retry.max-attempts", "0", "must be at least 1, got 0"),
      ("retry.base-delay", "-1s", "must not be negative, got PT-1S"),
      ("retry.max-delay", "-1s", "must not be negative, got PT-1S"),
      ("circuit-breaker.failure-threshold", "-1", "must be at least 0, got -1"),
      ("circuit-breaker.recovery-timeout", "-1s", "must not be negative, got PT-1S"),
      ("circuit-breaker.success-threshold", "0", "must be at least 1, got 0"),
      ("deadline", "0s", "must be more than zero, got PT0S"),
      ("deadline", "-1s", "must be more than zero, got PT-1S"),
      ("deadline", "110000d", "must be at most 292 years, got PT2640000H")
    ).foreach { (name, value, message) =>
      val property = s"llm4s.reliability.$name"
      withClue(s"$property=$value: ") {
        runner.withPropertyValues((flat("http://localhost:1") :+ s"$property=$value")*).run { ctx =>
          val causes = Iterator.iterate[Throwable](ctx.getStartupFailure)(_.getCause).takeWhile(_ != null).toList
          causes.collect { case e: LlmException => e.getMessage }.mkString should include(s"$property $message")
        }
      }
    }

  "the features" should "be off by default, and each be switched on by itself" in {
    def settings(set: ReliabilityProperties => Unit) = {
      val properties = new ReliabilityProperties
      set(properties)
      ReliabilitySettings
        .of(properties)
        .map(_.map(config => (config.retryPolicy.maxAttempts, config.circuitBreaker, config.deadline)))
    }
    settings(_ => ()) shouldBe Right(None)
    settings(_.retry.maxAttempts = 2) shouldBe Right(Some((2, CircuitBreakerConfig.disabled, None)))
    settings(_.circuitBreaker.failureThreshold = 1) shouldBe
      Right(Some((1, CircuitBreakerConfig(1, 30.seconds, 2), None)))
    settings(_.deadline = Duration.ofSeconds(5)) shouldBe
      Right(Some((1, CircuitBreakerConfig.disabled, Some(5.seconds))))
  }

  "a duration set to null in code" should "be refused, naming the property" in {
    val properties = new ReliabilityProperties
    properties.retry.baseDelay = null
    ReliabilitySettings.of(properties).left.map(_.message) shouldBe
      Left("llm4s.reliability.retry.base-delay must not be negative, got null")
  }
}
