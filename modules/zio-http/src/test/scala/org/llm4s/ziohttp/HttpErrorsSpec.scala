package org.llm4s.ziohttp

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
import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.types.ProviderModelTypes.ProviderId
import zio.http.Status
import zio.test.*

import scala.concurrent.duration.*

object HttpErrorsSpec extends ZIOSpecDefault {

  def spec = suite("HttpErrors")(
    suite("HttpErrors.ofRun")(
      test("answers 400 for a request the caller must change") {
        assertTrue(
          HttpErrors.ofRun(ValidationError("message", "must not be blank")).status == Status.BadRequest,
          HttpErrors.ofRun(InvalidInputError("message", "", "empty")).status == Status.BadRequest,
          // a content filter stopped the prompt or reply: the caller must change it, the provider is not at fault
          HttpErrors.ofRun(ContentFilteredError.prompt(ProviderId("gemini"), "SAFETY")).status == Status.BadRequest,
          HttpErrors.ofRun(ContentFilteredError.reply(ProviderId("gemini"), "SAFETY")).status == Status.BadRequest
        )
      },
      test("answers 400 for a context that is too long, as for any request the caller must change") {
        assertTrue(
          HttpErrors.ofRun(ContextLengthError(ProviderId("fake"), "9000 tokens over an 8192 limit")).status ==
            Status.BadRequest
        )
      },
      test("answers 429 with the provider's Retry-After for a rate limit") {
        val failure = HttpErrors.ofRun(RateLimitError(ProviderId("fake"), 7.seconds))
        assertTrue(failure.status == Status.TooManyRequests, failure.retryAfterSeconds == Some(7L))
      },
      test("falls back to RateLimitError's default delay when the provider gave none") {
        assertTrue(
          HttpErrors.ofRun(RateLimitError(ProviderId("fake"))).retryAfterSeconds ==
            Some(org.llm4s.reliability.RetryPolicy.DefaultRateLimitDelay.toSeconds)
        )
      },
      test("answers 503 with the circuit's remaining time for an open circuit") {
        val failure = HttpErrors.ofRun(CircuitOpenError.open(ProviderId("fake"), 12.seconds))
        assertTrue(
          failure.status == Status.ServiceUnavailable,
          failure.retryAfterSeconds == Some(12L),
          HttpErrors.ofRun(CircuitOpenError.open(ProviderId("fake"), Duration.Zero)).retryAfterSeconds.isEmpty
        )
      },
      test("answers 504 for a timeout, 502 for refused credentials and 500 for a misconfigured server") {
        assertTrue(
          HttpErrors.ofRun(TimeoutError("slow", 30.seconds, "complete")).status == Status.GatewayTimeout,
          HttpErrors.ofRun(AuthenticationError(ProviderId("fake"), "bad key")).status == Status.BadGateway,
          HttpErrors.ofRun(ConfigurationError("no provider")).status == Status.InternalServerError
        )
      },
      test("answers 503 for any other retryable error and 502 for any other error") {
        assertTrue(
          HttpErrors.ofRun(NetworkError("down", None, "http://x")).status == Status.ServiceUnavailable,
          HttpErrors.ofRun(ServiceError(500, ProviderId("fake"), "oops")).status == Status.ServiceUnavailable,
          HttpErrors.ofRun(ProcessingError("parse", "bad answer")).status == Status.BadGateway
        )
      },
      test("decides by the cause of the agent runtime's wrapping, not the wrapper") {
        val limited = RateLimitError(ProviderId("fake"), 2.seconds)
        assertTrue(
          HttpErrors.ofRun(GraphError.NodeFailed(NodeId("model"), TaskId("t"), limited)).status ==
            Status.TooManyRequests,
          HttpErrors.ofRun(GraphError.ToolFailed(ToolName("search"), ToolCallId("c"), limited)).status ==
            Status.TooManyRequests,
          HttpErrors
            .ofRun(
              GraphError.StateUpdateFailed(StateKeyId("k"), GraphError.NodeFailed(NodeId("n"), TaskId("t"), limited))
            )
            .error == limited
        )
      },
      test("answers in a fixed sentence for every status, the same sentences llm4s-http4s uses") {
        assertTrue(
          HttpErrors.ofRun(ValidationError("request", "x")).message == "the model provider refused the request",
          HttpErrors.ofRun(RateLimitError(ProviderId("fake"), 1.second)).message ==
            "the model provider is rate limiting this server; try again later",
          HttpErrors.ofRun(TimeoutError("slow", 30.seconds, "complete")).message ==
            "the model provider did not answer in time",
          HttpErrors.ofRun(AuthenticationError(ProviderId("fake"), "bad key")).message ==
            "the model provider failed the request",
          HttpErrors.ofRun(NetworkError("down", None, "http://x")).message ==
            "the model provider is temporarily unavailable; try again later",
          HttpErrors.ofRun(ConfigurationError("no provider")).message == "the server is misconfigured",
          HttpErrors.ofRun(ProcessingError("parse", "bad answer")).message == "the model provider failed the request"
        )
      },
      test("never puts the error's own words in the body, whatever the status") {
        val failures = Seq(
          HttpErrors.ofRun(NetworkError("down", None, "http://provider.internal:8080")),
          HttpErrors.ofRun(AuthenticationError(ProviderId("fake"), "key sk-secret is rejected")),
          HttpErrors.ofRun(ValidationError("request", "the provider said the temperature is out of range")),
          HttpErrors.ofRun(ConfigurationError("no provider named in llm4s.conf"))
        )
        assertTrue(
          failures.forall(f => f.message == f.body("error")("message").str),
          !failures.exists(_.body.render().contains("sk-secret")),
          !failures.exists(_.body.render().contains("provider.internal")),
          !failures.exists(_.body.render().contains("temperature")),
          !failures.exists(_.body.render().contains("llm4s.conf"))
        )
      }
    ),
    suite("HttpErrors.ofRequest")(
      test("answers 400 in the request's own words for a body the routes refused") {
        val failure = HttpErrors.ofRequest(ValidationError("message", "must not be blank"))
        assertTrue(
          failure.status == Status.BadRequest,
          failure.message.contains("must not be blank"),
          failure.retryAfterSeconds.isEmpty
        )
      }
    ),
    suite("ChatProtocol.tooLarge")(
      test("answers 413 with the limit, as llm4s-http4s does") {
        val body = ChatProtocol.tooLarge(1024)
        assertTrue(
          body("error")("type").str == "PayloadTooLarge",
          body("error")("message").str == "the request body must be at most 1024 bytes",
          !body("error")("retryable").bool
        )
      }
    ),
    suite("HttpFailure")(
      test("rounds Retry-After up to whole seconds, at least one") {
        val error = RateLimitError(ProviderId("fake"))
        assertTrue(
          HttpFailure(Status.TooManyRequests, Some(1500.millis), error, "later").retryAfterSeconds == Some(2L),
          HttpFailure(Status.TooManyRequests, Some(Duration.Zero), error, "later").retryAfterSeconds == Some(1L),
          HttpFailure(Status.TooManyRequests, None, error, "later").retryAfterSeconds.isEmpty
        )
      },
      test("describes the error in its body, without the error's own words") {
        val body = HttpErrors.ofRun(NetworkError("down", None, "http://x")).body
        assertTrue(
          body("error")("type").str == "NetworkError",
          body("error")("message").str == "the model provider is temporarily unavailable; try again later",
          body("error")("retryable").bool
        )
      }
    )
  )
}
