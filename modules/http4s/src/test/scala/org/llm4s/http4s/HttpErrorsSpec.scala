package org.llm4s.http4s

import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.agent.graph.{ GraphError, NodeId, StateKeyId, TaskId, ToolName }
import org.llm4s.error.{
  AuthenticationError,
  CircuitOpenError,
  ConfigurationError,
  ContentFilteredError,
  ContextLengthError,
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

  it should "answer 400 for a context that is too long, as for any request the caller must change" in {
    HttpErrors.of(ContextLengthError(ProviderId("fake"), "9000 tokens over an 8192 limit")).status shouldBe 400
  }

  it should "answer 503 with the circuit's remaining time for an open circuit" in {
    val failure = HttpErrors.of(CircuitOpenError.open(ProviderId("fake"), 12.seconds))
    failure.status shouldBe 503
    failure.retryAfterSeconds shouldBe Some(12)
    HttpErrors.of(CircuitOpenError.open(ProviderId("fake"), Duration.Zero)).retryAfterSeconds shouldBe None
  }

  it should "answer 504 for a timeout, 502 for refused credentials and 500 for a misconfigured server" in {
    HttpErrors.of(TimeoutError("slow", 30.seconds, "complete")).status shouldBe 504
    HttpErrors.of(AuthenticationError(ProviderId("fake"), "bad key")).status shouldBe 502
    HttpErrors.of(ConfigurationError("no provider")).status shouldBe 500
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

  it should "describe the error in its body without its internal text" in {
    val body = HttpErrors.of(NetworkError("Connection refused: http://10.0.3.7:11434/api/chat", None, "http://x")).body
    body("error")("type").str shouldBe "NetworkError"
    body("error")("message").str shouldBe "the model provider is temporarily unavailable; try again later"
    (body("error")("message").str should not).include("10.0.3.7")
    body("error")("retryable").bool shouldBe true
  }

  it should "give the caller a request's own text, and a fixed sentence for the same error out of a run" in {
    val error = ValidationError("message", "must not be blank")
    HttpErrors.forRequest(error).body("error")("message").str should include("must not be blank")
    HttpErrors.of(error).body("error")("message").str shouldBe "the model provider rejected the request"
  }

  it should "keep a provider's own 400 text from the caller, as for any error out of a run" in {
    // a provider's refusal of the request reaches the clients as a ValidationError, which is not about the caller's
    // body as these routes read it: the provider's text stays on the server
    val provider = ValidationError("request", "Invalid schema for function 'lookup_salary': http://10.0.3.7/v1")
      .withHttpStatus(400)
    val failure = HttpErrors.of(provider)
    failure.status shouldBe 400
    failure.origin shouldBe FailureOrigin.Run
    failure.body("error")("message").str shouldBe "the model provider rejected the request"
    (failure.body("error")("message").str should not).include("10.0.3.7")
  }
}
