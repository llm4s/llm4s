package org.llm4s.http4s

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

import scala.concurrent.duration.FiniteDuration

/**
 * Where a failure came from, which decides whether the caller reads the error's own text.
 */
@Experimental
enum FailureOrigin {

  /** Raised by the routes while reading the request, so the text is about what the caller sent. */
  case Request

  /** Raised by the run the routes started, so the text can hold a provider's detail or the server's own. */
  case Run
}

/**
 * How an [[org.llm4s.error.LLMError LLMError]] becomes an HTTP response: the status, the `Retry-After` delay when
 * there is one, the error that decided them, and where the error came from.
 *
 * Framework-neutral, so a route set, a controller or any other front end maps errors the same way.
 */
@Experimental
final case class HttpFailure(
  status: Int,
  retryAfter: Option[FiniteDuration],
  error: LLMError,
  origin: FailureOrigin = FailureOrigin.Run
) {

  /** `Retry-After` in whole seconds, rounded up: the header has no smaller unit, and `0` would mean "now". */
  def retryAfterSeconds: Option[Long] =
    retryAfter.map(d => math.max(1L, (d.toMillis + 999L) / 1000L))

  /**
   * The response body: `{"error": {"type", "message", "retryable"}}`.
   *
   * `message` is the error's own text only when the routes raised it while reading the request, so that it is about
   * what the caller sent ([[FailureOrigin.Request]]). Every error that comes out of a run - a provider's own `400`, a
   * refused credential, a connection refusal, a provider URL - is answered with a fixed sentence for its status
   * ([[FailureOrigin.Run]]), and the error itself goes to the `onError` callback of [[ChatRoutes]] for the operator to
   * log.
   */
  def body: ujson.Obj =
    ujson.Obj(
      "error" -> ujson.Obj(
        "type"      -> error.getClass.getSimpleName,
        "message"   -> HttpErrors.callerMessage(this),
        "retryable" -> error.isRetryable
      )
    )
}

@Experimental
object HttpErrors {

  /** What the caller reads for a failure that came out of a run, which never carries the error's own text. */
  private val FixedMessage: Map[Int, String] = Map(
    400 -> "the model provider rejected the request",
    413 -> "the request body is too large",
    429 -> "the model provider is rate limiting this server; try again later",
    500 -> "the server is misconfigured",
    502 -> "the model provider failed the request",
    503 -> "the model provider is temporarily unavailable; try again later",
    504 -> "the model provider did not answer in time"
  )

  /**
   * The `message` the caller reads. The error's own text is sent only for a failure the routes raised while reading
   * the request, which is about what the caller sent; anything that came out of a run gets a fixed sentence for its
   * status, a `400` included, so no internal detail reaches the caller.
   */
  def callerMessage(failure: HttpFailure): String = failure.origin match {
    case FailureOrigin.Request => failure.error.message
    case FailureOrigin.Run     => FixedMessage.getOrElse(failure.status, "the request failed")
  }

  /**
   * The error a run failed with, without the agent runtime's wrapping: a failed model call reaches the caller as
   * `GraphError.NodeFailed(cause)`, which is not retryable whatever its cause, so the status is decided by the
   * cause.
   */
  def rootCause(error: LLMError): LLMError = error match {
    case GraphError.NodeFailed(_, _, cause)     => rootCause(cause)
    case failed: GraphError.ToolFailed          => rootCause(failed.cause)
    case GraphError.StateUpdateFailed(_, cause) => rootCause(cause)
    case other                                  => other
  }

  /**
   * The failure for an error the routes raised while reading the request: the only one whose own text the caller
   * reads, because it is about what they sent. A provider's `400` is not one of these - it comes out of a run.
   */
  def forRequest(error: LLMError): HttpFailure = of(error).copy(origin = FailureOrigin.Request)

  /**
   * The status for `error`:
   *
   *  - `400` for a request the caller must change (`ValidationError`, `InvalidInputError`, a
   *    `ContextLengthError`, and a `ContentFilteredError`, whose prompt or reply the provider's content filter
   *    stopped);
   *  - `429` with `Retry-After` for a provider rate limit (the provider's hint, else `RetryPolicy.DefaultRateLimitDelay`);
   *  - `504` for a provider timeout;
   *  - `502` for a provider that refused the server's credentials (`AuthenticationError`): the credential is the
   *    server's, not the caller's, so a `401` would wrongly ask the caller to authenticate;
   *  - `500` for a server that is misconfigured (`ConfigurationError`);
   *  - otherwise by `LLMError.isRetryable`: `503` for an error worth trying again, and for an open circuit, `502`
   *    for anything else.
   */
  def of(error: LLMError): HttpFailure = rootCause(error) match {
    case e @ (_: ValidationError | _: InvalidInputError | _: ContentFilteredError | _: ContextLengthError) =>
      HttpFailure(400, None, e)
    case e: RateLimitError      => HttpFailure(429, e.retryAfter.orElse(Some(RetryPolicy.DefaultRateLimitDelay)), e)
    case e: TimeoutError        => HttpFailure(504, None, e)
    case e: AuthenticationError => HttpFailure(502, None, e)
    case e: ConfigurationError  => HttpFailure(500, None, e)
    case e: CircuitOpenError    => HttpFailure(503, Some(e.remaining).filter(_.toMillis > 0), e)
    case e if e.isRetryable     => HttpFailure(503, None, e)
    case e                      => HttpFailure(502, None, e)
  }
}
