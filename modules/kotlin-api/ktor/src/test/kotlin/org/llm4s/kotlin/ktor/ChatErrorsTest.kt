package org.llm4s.kotlin.ktor

import io.ktor.http.HttpStatusCode
import org.llm4s.agent.graph.GraphError
import org.llm4s.error.AuthenticationError
import org.llm4s.error.CircuitOpenError
import org.llm4s.error.ConfigurationError
import org.llm4s.error.ContentFilteredError
import org.llm4s.error.ContextLengthError
import org.llm4s.error.InvalidInputError
import org.llm4s.error.NetworkError
import org.llm4s.error.ProcessingError
import org.llm4s.error.RateLimitError
import org.llm4s.error.ServiceError
import org.llm4s.error.TimeoutError
import org.llm4s.error.ValidationError
import org.llm4s.javaapi.LlmException
import org.llm4s.kotlin.LLMException
import scala.Option
import scala.concurrent.duration.FiniteDuration
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatErrorsTest {

    private val provider = "openai"

    private fun wrap(error: org.llm4s.error.LLMError): LLMException =
        LLMException(error.message(), LlmException(error))

    private fun millis(ms: Long): FiniteDuration = FiniteDuration.apply(ms, TimeUnit.MILLISECONDS)

    @Test
    fun `maps validation, invalid input, content filter and context length errors to 400`() {
        listOf(
            ValidationError.apply("field", "secret detail"),
            InvalidInputError.apply("field", "secret detail", "reason"),
            ContentFilteredError.prompt(provider, "secret"),
            ContextLengthError.apply(provider, "too long"),
        ).forEach { err ->
            val failure = ChatErrors.ofRun(wrap(err))
            assertEquals(HttpStatusCode.BadRequest, failure.status)
            assertEquals(ChatErrors.RunRejectedMessage, failure.message)
            assertNull(failure.retryAfterSeconds)
        }
    }

    @Test
    fun `maps rate limit with and without retryAfter to 429`() {
        val withHint = RateLimitError.apply(provider, millis(1_001))
        val mappedHint = ChatErrors.ofRun(wrap(withHint))
        assertEquals(HttpStatusCode.TooManyRequests, mappedHint.status)
        assertEquals(2L, mappedHint.retryAfterSeconds)
        assertEquals(ChatErrors.RateLimitedMessage, mappedHint.message)
        assertTrue(mappedHint.retryable)

        val noHint = RateLimitError.apply(provider)
        val mappedDefault = ChatErrors.ofRun(wrap(noHint))
        assertEquals(HttpStatusCode.TooManyRequests, mappedDefault.status)
        assertEquals(30L, mappedDefault.retryAfterSeconds)
    }

    @Test
    fun `maps timeout, authentication, configuration and circuit open errors`() {
        assertEquals(
            HttpStatusCode.GatewayTimeout,
            ChatErrors.ofRun(
                wrap(
                    TimeoutError.apply(
                        "slow",
                        millis(5000),
                        "openai",
                        TimeoutError.`apply$default$4`(),
                        TimeoutError.`apply$default$5`(),
                    ),
                ),
            ).status,
        )
        assertEquals(
            HttpStatusCode.BadGateway,
            ChatErrors.ofRun(wrap(AuthenticationError.apply(provider, "bad key"))).status,
        )
        assertEquals(
            HttpStatusCode.InternalServerError,
            ChatErrors.ofRun(wrap(ConfigurationError.apply("missing key", ConfigurationError.`apply$default$2`()))).status,
        )

        val open = CircuitOpenError.open(provider, millis(50))
        val mappedOpen = ChatErrors.ofRun(wrap(open))
        assertEquals(HttpStatusCode.ServiceUnavailable, mappedOpen.status)
        assertEquals(1L, mappedOpen.retryAfterSeconds)

        val zeroRemaining = CircuitOpenError.open(provider, millis(0))
        assertNull(ChatErrors.ofRun(wrap(zeroRemaining)).retryAfterSeconds)
    }

    @Test
    fun `maps retryable errors to 503 and non-retryable or unknown errors to 502`() {
        val retryable = ServiceError.apply(503, provider, "down")
        assertEquals(HttpStatusCode.ServiceUnavailable, ChatErrors.ofRun(wrap(retryable)).status)
        assertEquals(
            HttpStatusCode.ServiceUnavailable,
            ChatErrors.ofRun(wrap(NetworkError.apply("offline", Option.empty<Throwable>(), "openai"))).status,
        )

        val fatal = ProcessingError.apply("step", "bug", ProcessingError.`apply$default$3`())
        assertEquals(HttpStatusCode.BadGateway, ChatErrors.ofRun(wrap(fatal)).status)

        val rawLlmException = LlmException(ConfigurationError.apply("bad", ConfigurationError.`apply$default$2`()))
        assertEquals(HttpStatusCode.InternalServerError, ChatErrors.ofRun(rawLlmException).status)

        val plain = ChatErrors.ofRun(RuntimeException("boom"))
        assertEquals(HttpStatusCode.BadGateway, plain.status)
        assertEquals("RuntimeException", plain.errorType)
        assertFalse(plain.retryable)

        val anonymous = ChatErrors.ofRun(object : RuntimeException("anon") {})
        assertEquals("UnknownError", anonymous.errorType)
    }

    @Test
    fun `unwraps nested GraphError wrappers before mapping status`() {
        val cause = RateLimitError.apply(provider, millis(2_000))
        val nodeFailed = GraphError.NodeFailed.apply("node", "task-1", cause)
        val toolFailed = GraphError.ToolFailed.apply("tool", "call-1", nodeFailed)
        val stateFailed = GraphError.StateUpdateFailed.apply("state", toolFailed)

        val mapped = ChatErrors.ofRun(wrap(stateFailed))
        assertEquals(HttpStatusCode.TooManyRequests, mapped.status)
        assertEquals(2L, mapped.retryAfterSeconds)
        assertEquals("RateLimitError", mapped.errorType)
    }

    @Test
    fun `ofRequest and tooLarge preserve caller-actionable messages`() {
        val req = ChatErrors.ofRequest("must not be blank")
        assertEquals(HttpStatusCode.BadRequest, req.status)
        assertEquals("ValidationError", req.errorType)
        assertEquals("must not be blank", req.message)
        assertNull(req.cause)

        val big = ChatErrors.tooLarge(1024L)
        assertEquals(HttpStatusCode.PayloadTooLarge, big.status)
        assertEquals("PayloadTooLarge", big.errorType)
        assertEquals("the request body must be at most 1024 bytes", big.message)
    }
}
