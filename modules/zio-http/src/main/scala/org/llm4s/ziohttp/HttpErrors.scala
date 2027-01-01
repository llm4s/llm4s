package org.llm4s.ziohttp

import org.llm4s.agent.graph.GraphError
import org.llm4s.annotation.Experimental
import org.llm4s.error.{
  AuthenticationError,
  CircuitOpenError,
  ConfigurationError,
  ContentFilteredError,
  ContextLengthError,
  InvalidInputError,
  LLMError,
  RateLimitError,
  TimeoutError,
  ValidationError
}
import org.llm4s.reliability.RetryPolicy
import zio.http.Status

import scala.concurrent.duration.FiniteDuration

/**
 * How an [[org.llm4s.error.LLMError LLMError]] becomes an HTTP response: the status, the `Retry-After` delay when
 * there is one, the error that decided them, and the one sentence the caller reads.
 *
 * `error` is for the operator: it can carry a provider's URL, the name of a missing credential or a connection
 * refusal, so it is never the text of the response. `message` is what the caller sees, and it is the error's own text
 * only for a request the routes themselves refused while reading it; everything a run raises gets a fixed sentence
 * for its status, and the error itself goes to the `onError` callback of [[ChatRoutes]].
 */
@Experimental
final case class HttpFailure(status: Status, retryAfter: Option[FiniteDuration], error: LLMError, message: String) {

  /** `Retry-After` in whole seconds, rounded up: the header has no smaller unit, and `0` would mean "now". */
  def retryAfterSeconds: Option[Long] =
    retryAfter.map(d => math.max(1L, (d.toMillis + 999L) / 1000L))

  /** The response body: `{"error": {"type", "message", "retryable"}}`. */
  def body: ujson.Obj =
    ujson.Obj(
      "error" -> ujson.Obj(
        "type"      -> error.getClass.getSimpleName,
        "message"   -> message,
        "retryable" -> error.isRetryable
      )
    )
}

@Experimental
object HttpErrors {

  /** What the caller reads for a status whose error is not about the request they sent. */
  private[ziohttp] val FixedMessage: Map[Status, String] = Map(
    Status.RequestEntityTooLarge -> "the request body is too large",
    Status.TooManyRequests       -> "the model provider is rate limiting this server; try again later",
    Status.InternalServerError   -> "the server is misconfigured",
    Status.BadGateway            -> "the model provider failed the request",
    Status.ServiceUnavailable    -> "the model provider is temporarily unavailable; try again later",
    Status.GatewayTimeout        -> "the model provider did not answer in time"
  )

  /** What the caller reads when a run rejected their request: the provider's own words never leave the server. */
  private[ziohttp] val RunRejected = "the model provider rejected the request"

  /**
   * The error a run failed with, without the agent runtime's wrapping: a failed model call reaches the caller as
   * `GraphError.NodeFailed(cause)`, which is not retryable whatever its cause, so the status is decided by the
   * cause.
   */
  private[ziohttp] def rootCause(error: LLMError): LLMError = error match {
    case GraphError.NodeFailed(_, _, cause)     => rootCause(cause)
    case failed: GraphError.ToolFailed          => rootCause(failed.cause)
    case GraphError.StateUpdateFailed(_, cause) => rootCause(cause)
    case other                                  => other
  }

  /**
   * The failure for an error a run raised, which never says why in the error's own words: a provider maps its HTTP
   * `400` to a `ValidationError` carrying the provider's response, so a `400` from a run is answered with a fixed
   * sentence like every other status, and the error itself goes to `ChatRoutes`' `onError` for the operator.
   *
   * The status is `400` for a request the caller must change, `429` with `Retry-After` for a provider rate limit (the
   * provider's hint, else `RetryPolicy.DefaultRateLimitDelay`), `504` for a provider timeout, `502` for a provider
   * that refused the server's credentials (`AuthenticationError`: the credential is the server's, so a `401` would
   * wrongly ask the caller to authenticate) or for anything unexpected, `500` for a misconfigured server, and
   * otherwise by `LLMError.isRetryable`: `503` for an error worth trying again, and for an open circuit.
   */
  def ofRun(error: LLMError): HttpFailure = {
    val cause  = rootCause(error)
    val status = statusOf(cause)
    val message =
      if (status == Status.BadRequest) RunRejected else FixedMessage.getOrElse(status, "the request failed")
    HttpFailure(status, retryAfter(cause), cause, message)
  }

  /**
   * The failure for a request the routes refused while reading it, whose own text the caller can act on: a body that
   * is not JSON, has no `message` or has a blank one, or one that could not be read.
   */
  def ofRequest(error: ValidationError): HttpFailure =
    HttpFailure(Status.BadRequest, None, error, error.message)

  private def statusOf(error: LLMError): Status = error match {
    case _: ValidationError | _: InvalidInputError | _: ContentFilteredError | _: ContextLengthError =>
      Status.BadRequest
    case _: RateLimitError      => Status.TooManyRequests
    case _: TimeoutError        => Status.GatewayTimeout
    case _: AuthenticationError => Status.BadGateway
    case _: ConfigurationError  => Status.InternalServerError
    case _: CircuitOpenError    => Status.ServiceUnavailable
    case e if e.isRetryable     => Status.ServiceUnavailable
    case _                      => Status.BadGateway
  }

  private def retryAfter(error: LLMError): Option[FiniteDuration] = error match {
    case e: RateLimitError   => e.retryAfter.orElse(Some(RetryPolicy.DefaultRateLimitDelay))
    case e: CircuitOpenError => Some(e.remaining).filter(_.toMillis > 0)
    case _                   => None
  }
}
