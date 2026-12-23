package org.llm4s.reliability

import org.llm4s.error._
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  StreamedChunk,
  UserMessage
}
import org.llm4s.metrics.{ Metric, MetricsCollector }
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration._
import scala.util.Try

/**
 * What an attempt's outcome does to the circuit and to the retry: a throw during a half-open probe (#3916), a
 * caller-side error (#3921) and a server's `Retry-After` longer than the client will wait (#3925).
 */
class ReliableClientOutcomeSpec extends AnyFlatSpec with Matchers {

  private val provider     = ProviderId("test")
  private val conversation = Conversation(List(UserMessage("test")))
  private val completion =
    Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(content = "ok", toolCalls = List.empty))

  final private class Scripted(var behavior: () => Result[Completion]) extends LLMClient {
    var calls = 0
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls += 1
      behavior()
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int       = 4096
    override def reserveCompletion: Int   = 512
    override def validate(): Result[Unit] = Right(())
    override def close(): Unit            = ()
  }

  private val timeout: Result[Completion] = Left(TimeoutError("timeout", 1.second, "test"))

  /** A client whose circuit (threshold 1) has opened and whose recovery time has passed: the next call probes. */
  final private class HalfOpen(
    policy: RetryPolicy = RetryPolicy.noRetry,
    deadline: Option[FiniteDuration] = None,
    collector: Option[MetricsCollector] = None
  ) {
    var now        = 0L
    val underlying = new Scripted(() => timeout)
    private val base = ReliableClient(
      underlying,
      "test",
      ReliabilityConfig(
        retryPolicy = policy,
        circuitBreaker = CircuitBreakerConfig(failureThreshold = 1, recoveryTimeout = 100.millis, successThreshold = 1),
        deadline = deadline
      )
    )
    val client: ReliableClient =
      collector.fold(base)(base.withMetrics).withClock(() => Instant.ofEpochMilli(now)).withSleep(_ => ())
    Try(client.complete(conversation)) // a policy that throws opens the circuit by throwing
    client.currentCircuitState shouldBe CircuitState.Open
    now += 1000

    /** The circuit is not stuck: once the recovery time has passed again, a healthy provider closes it. */
    def recovers(): Unit = {
      now += 1000
      underlying.behavior = () => Right(completion)
      client.complete(conversation) shouldBe Right(completion)
      client.currentCircuitState shouldBe CircuitState.Closed
    }
  }

  private def boom: Nothing = throw new IllegalStateException("boom")

  "A half-open probe that throws" should "hand its permit back and count as a failure" in {
    val h = new HalfOpen()
    h.underlying.behavior = () => boom
    an[IllegalStateException] should be thrownBy h.client.complete(conversation)
    h.client.currentCircuitState shouldBe CircuitState.Open
    h.recovers()
  }

  it should "hand its permit back under a deadline too" in {
    val h = new HalfOpen(deadline = Some(1.minute))
    h.underlying.behavior = () => boom
    an[IllegalStateException] should be thrownBy h.client.complete(conversation)
    h.client.currentCircuitState shouldBe CircuitState.Open
    h.recovers()
  }

  it should "hand its permit back when the retry policy's delay function throws" in {
    for (deadline <- Seq(None, Some(1.minute))) {
      val h = new HalfOpen(policy = RetryPolicy.custom(3, (_, _) => boom), deadline = deadline)
      an[IllegalStateException] should be thrownBy h.client.complete(conversation)
      h.recovers()
    }
  }

  it should "hand its permit back when the metrics collector throws, at any point of the call" in {
    // Throws on the n-th thing recorded after the circuit first opened, for every n the probe reaches
    for {
      failAt <- 1 to 4
      probe  <- Seq(timeout, Right(completion))
    } {
      var recorded = 0
      var armed    = false
      val collector = new MetricsCollector {
        override def observeRequest(p: String, m: String, o: org.llm4s.metrics.Outcome, d: FiniteDuration): Unit = ()
        override def addTokens(p: String, m: String, inputTokens: Long, outputTokens: Long): Unit                = ()
        override def recordCost(p: String, m: String, costUsd: Double): Unit                                     = ()
        override def increment(metric: Metric.Counter, labelValues: Seq[String], amount: Double): Unit =
          if (armed) {
            recorded += 1
            if (recorded == failAt) boom
          }
      }
      val h = new HalfOpen(collector = Some(collector))
      h.underlying.behavior = () => probe
      armed = true
      Try(h.client.complete(conversation))
      armed = false
      withClue(s"collector threw on record $failAt: ")(h.recovers())
    }
  }

  /** A client with a failure threshold of 2, after five calls that each ended in `error`. */
  private def breakerOf(error: LLMError): ReliableClient = {
    val client = ReliableClient(
      new Scripted(() => Left(error)),
      "test",
      ReliabilityConfig(
        retryPolicy = RetryPolicy.noRetry,
        circuitBreaker = CircuitBreakerConfig(failureThreshold = 2, recoveryTimeout = 1.minute, successThreshold = 1),
        deadline = None
      )
    )
    (1 to 5).foreach(_ => client.complete(conversation))
    client
  }

  "A caller-side error" should "not open the circuit, however often it is returned" in {
    val callerSide = Seq(
      ValidationError("request", "malformed").withHttpStatus(400),
      ContextLengthError(provider, "too long"),
      ModelNotFoundError(provider, "no-such-model"),
      ServiceError(400, provider, "bad request"),
      ServiceError(413, provider, "too large"),
      ServiceError(422, provider, "unprocessable")
    )
    callerSide.foreach(error => withClue(error)(breakerOf(error).currentCircuitState shouldBe CircuitState.Closed))
  }

  it should "leave a half-open circuit half-open, with its permit handed back" in {
    val h = new HalfOpen()
    h.underlying.behavior = () => Left(ContextLengthError(provider, "too long"))
    h.client.complete(conversation).isLeft shouldBe true
    h.client.currentCircuitState shouldBe CircuitState.HalfOpen
    h.underlying.behavior = () => Right(completion)
    h.client.complete(conversation) shouldBe Right(completion)
    h.client.currentCircuitState shouldBe CircuitState.Closed
  }

  "A provider-side error" should "still open the circuit" in {
    val providerSide = Seq(
      AuthenticationError(provider, "rejected", "401"),
      ServiceError(404, provider, "not found"),
      ServiceError(500, provider, "down")
    )
    providerSide.foreach(error => withClue(error)(breakerOf(error).currentCircuitState shouldBe CircuitState.Open))
  }

  /** A client that always fails with `error`, and the waits it chose. */
  private def retrying(error: LLMError, policy: RetryPolicy, deadline: Option[FiniteDuration] = None) = {
    val waits      = ListBuffer.empty[FiniteDuration]
    val underlying = new Scripted(() => Left(error))
    val client = ReliableClient(
      underlying,
      "test",
      ReliabilityConfig(retryPolicy = policy, circuitBreaker = CircuitBreakerConfig.disabled, deadline = deadline)
    ).withClock(() => Instant.EPOCH).withSleep(waits += _)
    (client.complete(conversation), underlying, waits.toList)
  }

  "A Retry-After longer than the policy's longest wait" should "end the call with the error itself, unslept" in {
    val errors = Seq(RateLimitError(provider, 24.hours), ServiceError(503, provider, "busy").withRetryAfter(1.hour))
    for {
      error    <- errors
      policy   <- Seq(RetryPolicy.exponentialBackoff(), RetryPolicy.linearBackoff(), RetryPolicy.fixedDelay())
      deadline <- Seq(None, Some(48.hours))
    } {
      val (result, underlying, waits) = retrying(error, policy, deadline)
      result shouldBe Left(error)
      result.left.toOption.flatMap(_.retryAfter) shouldBe error.retryAfter
      underlying.calls shouldBe 1
      waits shouldBe Nil
    }
  }

  "A Retry-After within the policy's longest wait" should "be waited as the server gave it" in {
    val (_, underlying, waits) =
      retrying(RateLimitError(provider, 20.seconds), RetryPolicy.exponentialBackoff(maxAttempts = 3))
    underlying.calls shouldBe 3
    waits shouldBe List(20.seconds, 20.seconds)
  }

  it should "be waited up to two minutes by a policy whose own delays are shorter" in {
    val bound = RetryPolicy.MinServerDelayBound
    bound shouldBe 2.minutes
    for (asked <- Seq(60.seconds, bound - 1.second, bound)) {
      val (_, _, waits) = retrying(RateLimitError(provider, asked), RetryPolicy.fixedDelay(2, 1.millis))
      waits shouldBe List(asked)
    }
    val over              = RateLimitError(provider, bound + 1.second)
    val (result, _, none) = retrying(over, RetryPolicy.fixedDelay(2, 1.millis))
    result shouldBe Left(over)
    none shouldBe Nil
  }

  it should "be waited longer than two minutes when the policy's own longest delay is" in {
    val (_, _, waits) =
      retrying(RateLimitError(provider, 4.minutes), RetryPolicy.exponentialBackoff(2, 1.second, 5.minutes))
    waits shouldBe List(4.minutes)
  }

  "A custom policy" should "wait what its delay function says, whatever the server asked" in {
    val (_, _, waits) = retrying(RateLimitError(provider, 24.hours), RetryPolicy.custom(2, (_, _) => 1.second))
    waits shouldBe List(1.second)
  }

  it should "retry at once when its delay function returns a negative delay (#4075)" in {
    val negative = RetryPolicy.custom(3, (_, _) => -1.second)
    for (deadline <- Seq(None, Some(1.minute))) {
      val (result, underlying, waits) = retrying(TimeoutError("timeout", 1.second, "test"), negative, deadline)
      result shouldBe timeout
      underlying.calls shouldBe 3
      waits shouldBe List(Duration.Zero, Duration.Zero)
    }
    // with the real sleep, which throws IllegalArgumentException on a negative delay, the call still returns a Result
    for (deadline <- Seq(None, Some(1.minute))) {
      val underlying = new Scripted(() => timeout)
      val client = ReliableClient(
        underlying,
        "test",
        ReliabilityConfig(retryPolicy = negative, circuitBreaker = CircuitBreakerConfig.disabled, deadline = deadline)
      )
      client.complete(conversation) shouldBe timeout
      underlying.calls shouldBe 3
    }
  }

  "A server delay the deadline leaves no time for" should "end the call with the rate limit, not a TimeoutError" in {
    val limited = Seq(RateLimitError(provider, 10.seconds), RateLimitError(provider))
    limited.foreach { error =>
      val (result, underlying, waits) = retrying(error, RetryPolicy.exponentialBackoff(), Some(5.seconds))
      result shouldBe Left(error)
      underlying.calls shouldBe 1
      waits shouldBe Nil
    }
    val busy = ServiceError(503, provider, "busy").withRetryAfter(10.seconds)
    retrying(busy, RetryPolicy.exponentialBackoff(), Some(5.seconds))._1 shouldBe Left(busy)
  }

  "A backoff the deadline leaves no time for" should "still end as a TimeoutError when no server delay is involved" in {
    val (result, _, _) =
      retrying(ServiceError(503, provider, "busy"), RetryPolicy.fixedDelay(3, 10.seconds), Some(5.seconds))
    result.left.toOption.get shouldBe a[TimeoutError]
  }
}
