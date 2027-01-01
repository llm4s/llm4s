package org.llm4s.kotlin.ktor

import io.ktor.http.HttpStatusCode
import org.llm4s.agent.graph.GraphError
import org.llm4s.error.AuthenticationError
import org.llm4s.error.CircuitOpenError
import org.llm4s.error.ConfigurationError
import org.llm4s.error.ContentFilteredError
import org.llm4s.error.ContextLengthError
import org.llm4s.error.InvalidInputError
import org.llm4s.error.LLMError
import org.llm4s.error.RateLimitError
import org.llm4s.error.TimeoutError
import org.llm4s.error.ValidationError
import org.llm4s.javaapi.LlmException
import org.llm4s.kotlin.LLMException
import org.llm4s.reliability.RetryPolicy
import scala.concurrent.duration.FiniteDuration

/**
 * How a failure becomes an HTTP response or an SSE `error` event, mirroring `llm4s-zio-http`'s `HttpFailure`.
 *
 * [message] is what the caller reads: the error's own text only for a request refused while reading it; any failure
 * raised while running the agent gets a fixed sentence for its status, while [cause] is passed to `onError`.
 */
internal data class HttpFailure(
    val status: HttpStatusCode,
    val retryAfterSeconds: Long?,
    val errorType: String,
    val message: String,
    val retryable: Boolean,
    val cause: Throwable?,
)

/**
 * Maps llm4s errors to HTTP status codes, `Retry-After` delays and caller-safe messages, mirroring
 * `org.llm4s.ziohttp.HttpErrors` so Ktor, ZIO HTTP and http4s answer the same failures the same way.
 */
internal object ChatErrors {
    internal const val RunRejectedMessage = "the model provider rejected the request"
    internal const val TooLargeMessage = "the request body is too large"
    internal const val RateLimitedMessage = "the model provider is rate limiting this server; try again later"
    internal const val MisconfiguredMessage = "the server is misconfigured"
    internal const val ProviderFailedMessage = "the model provider failed the request"
    internal const val UnavailableMessage = "the model provider is temporarily unavailable; try again later"
    internal const val TimeoutMessage = "the model provider did not answer in time"

    private val FixedMessages: Map<HttpStatusCode, String> = mapOf(
        HttpStatusCode.BadRequest to RunRejectedMessage,
        HttpStatusCode.PayloadTooLarge to TooLargeMessage,
        HttpStatusCode.TooManyRequests to RateLimitedMessage,
        HttpStatusCode.InternalServerError to MisconfiguredMessage,
        HttpStatusCode.BadGateway to ProviderFailedMessage,
        HttpStatusCode.ServiceUnavailable to UnavailableMessage,
        HttpStatusCode.GatewayTimeout to TimeoutMessage,
    )

    /** Maps a failure raised while running an agent turn to a caller-safe [HttpFailure]. */
    fun ofRun(failure: Throwable): HttpFailure {
        val llmError = unwrapLlmError(failure)
        if (llmError == null) {
            return HttpFailure(
                status = HttpStatusCode.BadGateway,
                retryAfterSeconds = null,
                errorType = failure.javaClass.simpleName.ifEmpty { "UnknownError" },
                message = ProviderFailedMessage,
                retryable = false,
                cause = failure,
            )
        }
        val root = rootCause(llmError)
        val status = statusOf(root)
        val retryAfter = retryAfter(root)?.let(::roundUpSeconds)
        return HttpFailure(
            status = status,
            retryAfterSeconds = retryAfter,
            errorType = root.javaClass.simpleName,
            message = FixedMessages.getValue(status),
            retryable = root.isRetryable,
            cause = failure,
        )
    }

    /** Maps a request validation problem (bad JSON, missing or blank `message`) to a `400` with its own text. */
    fun ofRequest(message: String): HttpFailure = HttpFailure(
        status = HttpStatusCode.BadRequest,
        retryAfterSeconds = null,
        errorType = "ValidationError",
        message = message,
        retryable = false,
        cause = null,
    )

    /** Maps a request body larger than [maxBytes] to a `413 PayloadTooLarge`. */
    fun tooLarge(maxBytes: Long): HttpFailure = HttpFailure(
        status = HttpStatusCode.PayloadTooLarge,
        retryAfterSeconds = null,
        errorType = "PayloadTooLarge",
        message = "the request body must be at most $maxBytes bytes",
        retryable = false,
        cause = null,
    )

    internal fun roundUpSeconds(duration: FiniteDuration): Long =
        maxOf(1L, (duration.toMillis() + 999L) / 1000L)

    internal fun rootCause(error: LLMError): LLMError = when (error) {
        is GraphError.NodeFailed -> rootCause(error.cause())
        is GraphError.ToolFailed -> rootCause(error.cause())
        is GraphError.StateUpdateFailed -> rootCause(error.cause())
        else -> error
    }

    private fun unwrapLlmError(failure: Throwable): LLMError? = when (failure) {
        is LLMException -> (failure.cause as? LlmException)?.error()
        is LlmException -> failure.error()
        else -> null
    }

    private fun statusOf(error: LLMError): HttpStatusCode = when (error) {
        is ValidationError, is InvalidInputError, is ContentFilteredError, is ContextLengthError ->
            HttpStatusCode.BadRequest
        is RateLimitError -> HttpStatusCode.TooManyRequests
        is TimeoutError -> HttpStatusCode.GatewayTimeout
        is AuthenticationError -> HttpStatusCode.BadGateway
        is ConfigurationError -> HttpStatusCode.InternalServerError
        is CircuitOpenError -> HttpStatusCode.ServiceUnavailable
        else -> if (error.isRetryable) HttpStatusCode.ServiceUnavailable else HttpStatusCode.BadGateway
    }

    private fun retryAfter(error: LLMError): FiniteDuration? = when (error) {
        is RateLimitError -> {
            val hint = error.retryAfter()
            if (hint.isDefined) hint.get() else RetryPolicy.DefaultRateLimitDelay()
        }
        is CircuitOpenError -> error.remaining().takeIf { it.toMillis() > 0L }
        else -> null
    }
}
