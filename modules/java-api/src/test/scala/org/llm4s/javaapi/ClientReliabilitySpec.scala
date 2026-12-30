package org.llm4s.javaapi

import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.CircuitOpenError
import org.llm4s.javaapi.usage.ClientReliabilityCheck
import org.llm4s.metrics.{ Metric, MetricsCollector, Outcome }
import org.llm4s.testkit.LocalProviderTestServer.{
  anthropicMessage,
  openAICompletion,
  openAISseBody,
  sendJsonResponse,
  sendSseResponse,
  withServer
}
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*

/**
 * The retries, circuit breaker and deadline of the Java client builders (#4502), against a local server standing in for
 * the provider: what is sent again and what is not, how long the client waits, and that a client given none of the
 * three sends every call once, as before.
 */
class ClientReliabilitySpec extends AnyFlatSpec with Matchers with Eventually {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(20, Millis))

  private val AMinute = Duration.ofMinutes(1)
  private val AMilli  = Duration.ofMillis(1)

  /** Tries at most three times, waiting next to nothing in between. */
  private def threeTries: JRetry = JRetry.exponential(3, AMilli, AMilli)

  /** What a failing provider sends: a status, and a `Retry-After` when it says how long to wait. */
  final private case class Failure(status: Int, retryAfter: Option[Int] = None)

  private def answer(exchange: HttpExchange): Unit = {
    val path = exchange.getRequestURI.getPath
    val reply =
      if (path.endsWith("/v1/messages")) anthropicMessage("hi")
      else if (path.contains(":generateContent"))
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"hi"}]},"finishReason":"STOP"}]}"""
      else if (path == "/api/chat") """{"model":"llama3.2","message":{"role":"assistant","content":"hi"},"done":true}"""
      else openAICompletion("hi")
    sendJsonResponse(exchange, 200, reply)
  }

  /**
   * Runs `test` against a provider that sends `failures`, one a request, and answers "hi" from then on; `requests` is
   * how many it has received.
   */
  private def failingFirst(failures: Failure*)(test: (String, AtomicInteger) => Any): Unit = {
    val requests = new AtomicInteger
    withServer("/") { exchange =>
      exchange.getRequestBody.readAllBytes(): Unit
      failures.lift(requests.getAndIncrement()) match {
        case Some(failure) =>
          failure.retryAfter.foreach(s => exchange.getResponseHeaders.add("Retry-After", s.toString))
          sendJsonResponse(exchange, failure.status, """{"error":{"message":"not now"}}""")
        case None => answer(exchange)
      }
    }(baseUrl => test(baseUrl, requests))
  }

  private def openAi(baseUrl: String): OpenAiClientBuilder =
    Llm4s.openAi().apiKey("k").model("gpt-4o-mini").baseUrl(baseUrl + "/v1")

  private def kindOf(result: LlmResult[?]): LlmErrorKind = result.getError().getKind

  private def timed[A](body: => A): (A, Duration) = {
    val start  = System.nanoTime()
    val result = body
    (result, Duration.ofNanos(System.nanoTime() - start))
  }

  "every builder's client" should "send a call again after a failure that may pass, read from Java" in {
    Seq("openAi", "anthropic", "gemini", "ollama", "openAiCompatible", "azureOpenAi").foreach { name =>
      withClue(name) {
        failingFirst(Failure(503), Failure(500)) { (baseUrl, requests) =>
          val clients = ClientReliabilityCheck.each(baseUrl, threeTries, null, null).asScala
          clients(name).get().complete("Say hi").get() shouldBe "hi"
          requests.get shouldBe 3
        }
      }
    }
  }

  it should "send every call once when no retry is set, as before" in {
    failingFirst(Seq.fill(6)(Failure(503))*) { (baseUrl, requests) =>
      val clients = ClientReliabilityCheck.each(baseUrl, null, null, null).asScala
      clients should have size 6
      clients.foreach((name, client) =>
        withClue(name)(kindOf(client.get().complete("Say hi")) shouldBe LlmErrorKind.SERVICE)
      )
      requests.get shouldBe 6
    }
  }

  it should "stop at the circuit breaker it was given" in {
    failingFirst(Seq.fill(6)(Failure(503))*) { (baseUrl, requests) =>
      ClientReliabilityCheck.each(baseUrl, null, JCircuitBreaker.of(1, AMinute), null).asScala.foreach {
        (name, client) =>
          withClue(name) {
            kindOf(client.get().complete("Say hi")) shouldBe LlmErrorKind.SERVICE
            client.get().complete("Say hi").getError().error shouldBe a[CircuitOpenError]
          }
      }
      requests.get shouldBe 6
    }
  }

  it should "keep the deadline it was given" in {
    failingFirst(Seq.fill(6)(Failure(503))*) { (baseUrl, requests) =>
      val clients = ClientReliabilityCheck
        .each(baseUrl, JRetry.fixed(5, AMinute), null, Duration.ofSeconds(30))
        .asScala
      clients.foreach((name, client) =>
        withClue(name)(kindOf(client.get().complete("Say hi")) shouldBe LlmErrorKind.TIMEOUT)
      )
      requests.get shouldBe 6 // the minute's wait would pass the deadline, so there is no second attempt
    }
  }

  "retry" should "wait as long as the provider's Retry-After says, not the delay of the policy" in {
    failingFirst(Failure(429, retryAfter = Some(1))) { (baseUrl, requests) =>
      val client          = openAi(baseUrl).retry(JRetry.exponential(2, AMinute, AMinute)).build().get()
      val (reply, waited) = timed(client.complete("Say hi"))
      reply.get() shouldBe "hi"
      requests.get shouldBe 2
      waited should be >= Duration.ofSeconds(1)
      waited should be < Duration.ofSeconds(30)
    }
  }

  it should "end the call with the error when Retry-After is longer than two minutes" in {
    failingFirst(Failure(429, retryAfter = Some(600))) { (baseUrl, requests) =>
      val error = openAi(baseUrl).retry(threeTries).build().get().complete("Say hi").getError()
      error.getKind shouldBe LlmErrorKind.RATE_LIMIT
      error.getRetryAfter.get() shouldBe Duration.ofSeconds(600)
      requests.get shouldBe 1
    }
  }

  it should "not send a call again that would fail again" in {
    Seq(
      400 -> LlmErrorKind.VALIDATION,
      401 -> LlmErrorKind.AUTHENTICATION,
      403 -> LlmErrorKind.AUTHENTICATION
    ).foreach { (status, kind) =>
      withClue(status) {
        failingFirst(Failure(status)) { (baseUrl, requests) =>
          val error = openAi(baseUrl).retry(threeTries).build().get().complete("Say hi").getError()
          (error.getKind, error.isRetryable) shouldBe ((kind, false))
          requests.get shouldBe 1
        }
      }
    }
  }

  it should "return the last failure once the attempts are used up" in {
    failingFirst(Failure(500), Failure(502), Failure(503), Failure(504)) { (baseUrl, requests) =>
      val error = openAi(baseUrl).retry(JRetry.fixed(3, Duration.ZERO)).build().get().complete("Say hi").getError()
      (error.getKind, error.getStatusCode.getAsInt) shouldBe ((LlmErrorKind.SERVICE, 503))
      requests.get shouldBe 3
    }
  }

  it should "send a streamed call again when it failed before its first chunk" in {
    val requests = new AtomicInteger
    withServer("/") { exchange =>
      exchange.getRequestBody.readAllBytes(): Unit
      if (requests.getAndIncrement() == 0) sendJsonResponse(exchange, 503, """{"error":{"message":"not now"}}""")
      else sendSseResponse(exchange, openAISseBody(Seq("h", "i")))
    } { baseUrl =>
      val pieces = new ConcurrentLinkedQueue[String]()
      val client = openAi(baseUrl).retry(threeTries).build().get()
      client.stream("Say hi", (piece: String) => pieces.add(piece): Unit).get().await().get().content() shouldBe "hi"
      pieces.asScala.mkString shouldBe "hi"
      requests.get shouldBe 2
    }
  }

  it should "end as CANCELLED when its thread is interrupted while it waits, the flag still set" in {
    failingFirst(Failure(503)) { (baseUrl, requests) =>
      val client  = openAi(baseUrl).retry(JRetry.fixed(2, AMinute)).build().get()
      val outcome = new java.util.concurrent.atomic.AtomicReference[(LlmErrorKind, Boolean)]()
      val caller = Thread.ofVirtual().start { () =>
        val kind = kindOf(client.complete("Say hi"))
        outcome.set((kind, Thread.currentThread().isInterrupted))
      }
      eventually(caller.getState shouldBe Thread.State.TIMED_WAITING)
      eventually(requests.get shouldBe 1)
      caller.interrupt()
      caller.join(Duration.ofSeconds(20)) shouldBe true
      outcome.get shouldBe ((LlmErrorKind.CANCELLED, true))
      requests.get shouldBe 1
    }
  }

  it should "report each retry to the client's collector, once" in {
    val counted = new ConcurrentLinkedQueue[(String, Seq[String])]()
    val metrics = new MetricsCollector {
      override def observeRequest(provider: String, model: String, outcome: Outcome, duration: FiniteDuration): Unit =
        ()
      override def addTokens(provider: String, model: String, inputTokens: Long, outputTokens: Long): Unit = ()
      override def recordCost(provider: String, model: String, costUsd: Double): Unit                      = ()
      override def increment(metric: Metric.Counter, labelValues: Seq[String], amount: Double): Unit =
        counted.add((metric.name, labelValues)): Unit
    }
    failingFirst(Failure(503), Failure(503)) { (baseUrl, _) =>
      openAi(baseUrl).metrics(metrics).retry(threeTries).build().get().complete("Say hi").get() shouldBe "hi"
    }
    counted.asScala.toList shouldBe List("llm4s.retries" -> Seq("openai"), "llm4s.retries" -> Seq("openai"))
  }

  "circuitBreaker" should "count a call and its retries as one failure, and send nothing while the circuit is open" in {
    failingFirst(Seq.fill(10)(Failure(503))*) { (baseUrl, requests) =>
      val client = openAi(baseUrl)
        .retry(JRetry.fixed(2, Duration.ZERO))
        .circuitBreaker(JCircuitBreaker.of(2, AMinute))
        .build()
        .get()
      kindOf(client.complete("one")) shouldBe LlmErrorKind.SERVICE
      kindOf(client.complete("two")) shouldBe LlmErrorKind.SERVICE
      requests.get shouldBe 4
      val refused = client.complete("three").getError()
      (refused.getKind, refused.isRetryable) shouldBe ((LlmErrorKind.OTHER, false))
      refused.getMessage should startWith("Circuit breaker is open for openai")
      requests.get shouldBe 4
    }
  }

  it should "let a call through after the recovery time, and close again after enough successes" in {
    failingFirst(Failure(503)) { (baseUrl, requests) =>
      val client = openAi(baseUrl).circuitBreaker(JCircuitBreaker.of(1, Duration.ofMillis(50), 1)).build().get()
      kindOf(client.complete("one")) shouldBe LlmErrorKind.SERVICE
      eventually(client.complete("again").isSuccess shouldBe true)
      client.complete("closed").get() shouldBe "hi"
      requests.get shouldBe 3
    }
  }

  "build()" should "refuse a value out of range, naming it as VALIDATION" in {
    val tooLong = Duration.ofSeconds(Long.MaxValue)
    val b       = openAi("http://localhost:1")
    val refused = Seq(
      b.retry(JRetry.exponential(0))    -> "Field 'retry.maxAttempts' is invalid: must be at least 1, got 0",
      b.retry(JRetry.fixed(-1, AMilli)) -> "Field 'retry.maxAttempts' is invalid: must be at least 1, got -1",
      b.retry(
        JRetry.exponential(2, Duration.ofMillis(-1), AMilli)
      ) -> "Field 'retry.baseDelay' is invalid: must not be negative, got PT-0.001S",
      b.retry(
        JRetry.exponential(2, AMilli, Duration.ofMillis(-1))
      ) -> "Field 'retry.maxDelay' is invalid: must not be negative, got PT-0.001S",
      b.retry(JRetry.exponential(2, null, AMilli)) -> "Field 'retry.baseDelay' is required",
      b.retry(JRetry.fixed(2, null))               -> "Field 'retry.delay' is required",
      b.retry(JRetry.fixed(2, tooLong))            -> "Field 'retry.delay' is invalid: must be at most",
      b.circuitBreaker(
        JCircuitBreaker.of(0, AMinute)
      ) -> "Field 'circuitBreaker.failureThreshold' is invalid: must be at least 1, got 0",
      b.circuitBreaker(
        JCircuitBreaker.of(1, AMinute, 0)
      ) -> "Field 'circuitBreaker.successThreshold' is invalid: must be at least 1, got 0",
      b.circuitBreaker(JCircuitBreaker.of(1, null)) -> "Field 'circuitBreaker.recoveryTimeout' is required",
      b.deadline(Duration.ZERO)                     -> "Field 'deadline' is invalid: must be more than zero, got PT0S"
    )
    refused.foreach { (builder, message) =>
      withClue(message) {
        val error = builder.build().getError()
        error.getKind shouldBe LlmErrorKind.VALIDATION
        error.getMessage should startWith(message)
      }
    }
  }

  "a builder" should "show the three settings in toString, and drop one set to null" in {
    val base = Llm4s.ollama().model("llama3.2")
    val all = base
      .retry(JRetry.exponential(4))
      .circuitBreaker(JCircuitBreaker.of(5, Duration.ofSeconds(30)))
      .deadline(AMinute)
    all.toString shouldBe "OllamaClientBuilder(model=llama3.2, " +
      "retry=JRetry(exponential, maxAttempts=4, baseDelay=PT1S, maxDelay=PT32S), " +
      "circuitBreaker=JCircuitBreaker(failureThreshold=5, recoveryTimeout=PT30S, successThreshold=2), deadline=PT1M)"
    base.toString shouldBe "OllamaClientBuilder(model=llama3.2)"
    all.retry(null).circuitBreaker(null).deadline(null).toString shouldBe base.toString
    JRetry.fixed(2, AMilli).toString shouldBe "JRetry(fixed, maxAttempts=2, delay=PT0.001S)"
    JRetry.exponential(0).toString should startWith("JRetry(invalid: ")
    JCircuitBreaker.of(0, AMilli).toString should startWith("JCircuitBreaker(invalid: ")
  }

  "the defaults" should "be the ones of core's RetryPolicy and CircuitBreakerConfig" in {
    import org.llm4s.error.ServiceError
    import org.llm4s.reliability.{ CircuitBreakerConfig, RetryPolicy }
    import org.llm4s.types.ProviderModelTypes.ProviderId
    val down                   = ServiceError(503, ProviderId("p"), "down")
    def delays(p: RetryPolicy) = (1 to 8).map(p.delayFor(_, down))
    JRetry.exponential(9).policy.map(delays) shouldBe Right(delays(RetryPolicy.exponentialBackoff(9)))
    val breaker = CircuitBreakerConfig.default
    JCircuitBreaker.of(breaker.failureThreshold, Duration.ofSeconds(30)).config shouldBe Right(breaker)
  }
}
