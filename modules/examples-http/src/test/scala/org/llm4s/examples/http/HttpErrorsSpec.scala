package org.llm4s.examples.http

import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.agent.graph.{ GraphError, NodeId, StateKeyId, TaskId, ToolName }
import org.llm4s.error.{
  AuthenticationError,
  CircuitOpenError,
  ConfigurationError,
  ContentFilteredError,
  InvalidInputError,
  NetworkError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  TimeoutError,
  ValidationError
}
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class HttpErrorsSpec extends AnyFlatSpec with Matchers {

  "HttpErrors.of" should "answer 400 for a request the caller must change" in {
    HttpErrors.of(ValidationError("message", "must not be blank")).status shouldBe 400
    HttpErrors.of(InvalidInputError("message", "", "empty")).status shouldBe 400
    // a content filter stopped the prompt or reply: the caller must change it, the provider is not at fault
    HttpErrors.of(ContentFilteredError.prompt(ProviderId("gemini"), "SAFETY")).status shouldBe 400
    HttpErrors.of(ContentFilteredError.reply(ProviderId("gemini"), "SAFETY")).status shouldBe 400
  }

  it should "answer 429 with the provider's Retry-After for a rate limit" in {
    val failure = HttpErrors.of(RateLimitError(ProviderId("fake"), 7.seconds))
    failure.status shouldBe 429
    failure.retryAfterSeconds shouldBe Some(7L)
  }

  it should "fall back to RateLimitError's default delay when the provider gave none" in {
    HttpErrors.of(RateLimitError(ProviderId("fake"))).retryAfterSeconds shouldBe Some(
      org.llm4s.reliability.RetryPolicy.DefaultRateLimitDelay.toSeconds
    )
  }

  it should "answer 504 for a timeout, 502 for refused credentials and 500 for a misconfigured server" in {
    HttpErrors.of(TimeoutError("slow", 30.seconds, "complete")).status shouldBe 504
    HttpErrors.of(AuthenticationError(ProviderId("fake"), "bad key")).status shouldBe 502
    HttpErrors.of(ConfigurationError("no provider")).status shouldBe 500
  }

  it should "answer 503 with Retry-After for an open circuit, rounded up to whole seconds" in {
    val openFailure = HttpErrors.of(CircuitOpenError.open(ProviderId("fake"), 3.seconds))
    openFailure.status shouldBe 503
    openFailure.retryAfterSeconds shouldBe Some(3L)

    val subSecond = HttpErrors.of(CircuitOpenError.open(ProviderId("fake"), 300.millis))
    subSecond.status shouldBe 503
    subSecond.retryAfterSeconds shouldBe Some(1L)
  }

  it should "answer 503 without Retry-After for a half-open circuit that is already probing" in {
    val probingFailure = HttpErrors.of(CircuitOpenError.probing(ProviderId("fake")))
    probingFailure.status shouldBe 503
    probingFailure.retryAfterSeconds shouldBe None
  }

  it should "preserve CircuitOpenError mapping when wrapped in GraphError.NodeFailed" in {
    val openError  = CircuitOpenError.open(ProviderId("fake"), 3.seconds)
    val openResult = HttpErrors.of(GraphError.NodeFailed(NodeId("model"), TaskId("t"), openError))
    openResult.status shouldBe 503
    openResult.retryAfterSeconds shouldBe Some(3L)
    openResult.error shouldBe openError

    val probingError  = CircuitOpenError.probing(ProviderId("fake"))
    val probingResult = HttpErrors.of(GraphError.NodeFailed(NodeId("model"), TaskId("t"), probingError))
    probingResult.status shouldBe 503
    probingResult.retryAfterSeconds shouldBe None
    probingResult.error shouldBe probingError
  }

  it should "answer 503 for any other retryable error and 502 for any other error" in {
    HttpErrors.of(NetworkError("down", None, "http://x")).status shouldBe 503
    HttpErrors.of(ServiceError(500, ProviderId("fake"), "oops")).status shouldBe 503
    HttpErrors.of(ProcessingError("parse", "bad answer")).status shouldBe 502
  }

  it should "decide by the cause of the agent runtime's wrapping, not the wrapper" in {
    val limited = RateLimitError(ProviderId("fake"), 2.seconds)
    HttpErrors.of(GraphError.NodeFailed(NodeId("model"), TaskId("t"), limited)).status shouldBe 429
    HttpErrors.of(GraphError.ToolFailed(ToolName("search"), ToolCallId("c"), limited)).status shouldBe 429
    HttpErrors
      .of(GraphError.StateUpdateFailed(StateKeyId("k"), GraphError.NodeFailed(NodeId("n"), TaskId("t"), limited)))
      .error shouldBe limited
  }

  "HttpFailure" should "round Retry-After up to whole seconds, at least one" in {
    val error = RateLimitError(ProviderId("fake"))
    HttpFailure(429, Some(1500.millis), error).retryAfterSeconds shouldBe Some(2L)
    HttpFailure(429, Some(Duration.Zero), error).retryAfterSeconds shouldBe Some(1L)
    HttpFailure(429, None, error).retryAfterSeconds shouldBe None
  }

  it should "describe the error in its body" in {
    val body = HttpErrors.of(NetworkError("down", None, "http://x")).body
    body("error")("type").str shouldBe "NetworkError"
    body("error")("message").str should include("down")
    body("error")("retryable").bool shouldBe true
  }
}
