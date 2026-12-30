package org.llm4s.kotlin

import org.llm4s.javaapi.AnthropicClientBuilder
import org.llm4s.javaapi.AzureOpenAiClientBuilder
import org.llm4s.javaapi.GeminiClientBuilder
import org.llm4s.javaapi.JCircuitBreaker
import org.llm4s.javaapi.JRetry
import org.llm4s.javaapi.OllamaClientBuilder
import org.llm4s.javaapi.OpenAiClientBuilder
import org.llm4s.javaapi.OpenAiCompatibleClientBuilder
import org.llm4s.metrics.MetricsCollector
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import org.llm4s.javaapi.Llm4s as JLlm4s

/**
 * What every provider's client block of [Llm4s] sets (#1495): the receiver of [Llm4s.openAi], [Llm4s.anthropic],
 * [Llm4s.gemini], [Llm4s.ollama], [Llm4s.openAiCompatible] and [Llm4s.azureOpenAi]. Each block is turned into the Java
 * facade's builder for that provider, so a field means what it means there; a field left `null` keeps the default the
 * library's own configuration gives it.
 */
@Llm4sDsl
sealed class ClientSpec {
    /** The model to call - required. */
    var model: String? = null

    /** The model's context window in tokens, at least 1, instead of the one the library knows for the model. */
    var contextWindow: Int? = null

    /** The tokens of the context window kept for the reply, at least 0, instead of the library's figure. */
    var reserveCompletion: Int? = null

    /** How long a call may take, more than zero; `null` for the provider's default. */
    var requestTimeout: Duration? = null

    /** How long a streamed call may go without a chunk, more than zero; `null` for the provider's default. */
    var streamTimeout: Duration? = null

    /** Where the client reports every call - outcome, duration, tokens and cost; `null` records nothing. */
    var metrics: MetricsCollector? = null

    /**
     * How long the attempts of one call and the waits between them may take together, more than zero; `null` for no
     * limit. It starts no further attempt but does not stop one that is running, so it matters only with [retry].
     */
    var deadline: Duration? = null

    internal var retryJava: JRetry? = null
        private set

    internal var circuitBreakerJava: JCircuitBreaker? = null
        private set

    /**
     * Sends a call again after a failure that may pass, such as a rate limit, a timeout or a 5xx (#4502): at most
     * [maxAttempts] attempts, the first included, waiting [baseDelay], then twice as long each time, up to [maxDelay].
     * A provider's `Retry-After` is waited for instead. Without this a call is sent once. See the Java facade's `JRetry`.
     */
    fun retry(maxAttempts: Int, baseDelay: Duration = 1.seconds, maxDelay: Duration = 32.seconds) {
        retryJava = JRetry.exponential(maxAttempts, baseDelay.toJavaDuration(), maxDelay.toJavaDuration())
    }

    /**
     * Stops calling a provider that keeps failing (#4502): after [failureThreshold] failed calls in a row, every call
     * fails at once for [recoveryTimeout] and no request is sent; then one call at a time is let through, until
     * [successThreshold] of them succeeded. See the Java facade's `JCircuitBreaker`.
     */
    fun circuitBreaker(failureThreshold: Int, recoveryTimeout: Duration = 30.seconds, successThreshold: Int = 2) {
        circuitBreakerJava = JCircuitBreaker.of(failureThreshold, recoveryTimeout.toJavaDuration(), successThreshold)
    }

    internal val deadlineJava: java.time.Duration? get() = deadline?.toJavaDuration()
    internal val requestTimeoutJava: java.time.Duration? get() = requestTimeout?.toJavaDuration()
    internal val streamTimeoutJava: java.time.Duration? get() = streamTimeout?.toJavaDuration()
}

/** The receiver of [Llm4s.openAi]: `apiKey` and `model` are required. */
class OpenAiSpec internal constructor() : ClientSpec() {
    /** The API key - required. */
    var apiKey: String? = null

    /** The API's base URL, when not OpenAI's own `https://api.openai.com/v1`. */
    var baseUrl: String? = null

    /** The OpenAI organization ID, sent as the `OpenAI-Organization` header. */
    var organization: String? = null

    /**
     * Which of OpenAI's APIs to call: `"responses"` or `"chat-completions"`. `null`, the default, lets the client
     * choose; any other value makes the build fail with a `VALIDATION` error.
     */
    var api: String? = null

    /** Whether a conversation keeps the model's reasoning across requests on the Responses API; `null` is `true`. */
    var keepReasoning: Boolean? = null

    /** The reasoning summary to ask the Responses API for: `"auto"`, `"concise"` or `"detailed"`; `null` asks for none. */
    var reasoningSummary: String? = null

    internal fun toBuilder(): OpenAiClientBuilder {
        var builder = JLlm4s.openAi().apiKey(apiKey).model(model).baseUrl(baseUrl).organization(organization)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        api?.let { builder = builder.api(it) }
        keepReasoning?.let { builder = builder.keepReasoning(it) }
        reasoningSummary?.let { builder = builder.reasoningSummary(it) }
        return builder
    }
}

/** The receiver of [Llm4s.anthropic]: `apiKey` and `model` are required. */
class AnthropicSpec internal constructor() : ClientSpec() {
    /** The API key - required. */
    var apiKey: String? = null

    /** The API's base URL, when not Anthropic's own. */
    var baseUrl: String? = null

    internal fun toBuilder(): AnthropicClientBuilder {
        var builder = JLlm4s.anthropic().apiKey(apiKey).model(model).baseUrl(baseUrl)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        return builder
    }
}

/** The receiver of [Llm4s.gemini]: `apiKey` and `model` are required. */
class GeminiSpec internal constructor() : ClientSpec() {
    /** The API key - required. */
    var apiKey: String? = null

    /** The API's base URL, when not Google's own. */
    var baseUrl: String? = null

    internal fun toBuilder(): GeminiClientBuilder {
        var builder = JLlm4s.gemini().apiKey(apiKey).model(model).baseUrl(baseUrl)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        return builder
    }
}

/** The receiver of [Llm4s.ollama]: `model` is required, and the server is `http://localhost:11434` unless set. */
class OllamaSpec internal constructor() : ClientSpec() {
    /** The Ollama server, when not `http://localhost:11434`. */
    var baseUrl: String? = null

    internal fun toBuilder(): OllamaClientBuilder {
        var builder = JLlm4s.ollama().model(model).baseUrl(baseUrl)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        return builder
    }
}

/** The receiver of [Llm4s.openAiCompatible]: a server speaking OpenAI's chat completions API; see its builder. */
class OpenAiCompatibleSpec internal constructor() : ClientSpec() {
    /** The API key, when the server needs one. */
    var apiKey: String? = null

    /** The server's base URL - required. */
    var baseUrl: String? = null

    private val headers = linkedMapOf<String, String>()

    /** A header sent with every request, such as a gateway's tenant id; setting one again replaces it. */
    fun header(name: String, value: String) {
        headers[name] = value
    }

    internal fun toBuilder(): OpenAiCompatibleClientBuilder {
        var builder = JLlm4s.openAiCompatible().apiKey(apiKey).model(model).baseUrl(baseUrl)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        headers.forEach { (name, value) -> builder = builder.header(name, value) }
        return builder
    }
}

/** The receiver of [Llm4s.azureOpenAi]: `endpoint`, `apiKey` and `model` (the deployment) are required. */
class AzureOpenAiSpec internal constructor() : ClientSpec() {
    /** The Azure OpenAI resource's endpoint, such as `https://my-resource.openai.azure.com` - required. */
    var endpoint: String? = null

    /** The API key - required. */
    var apiKey: String? = null

    /** The Azure OpenAI API version, when not the library's default. */
    var apiVersion: String? = null

    internal fun toBuilder(): AzureOpenAiClientBuilder {
        var builder = JLlm4s.azureOpenAi().endpoint(endpoint).apiKey(apiKey).model(model).apiVersion(apiVersion)
            .requestTimeout(requestTimeoutJava).streamTimeout(streamTimeoutJava).metrics(metrics)
            .retry(retryJava).circuitBreaker(circuitBreakerJava).deadline(deadlineJava)
        contextWindow?.let { builder = builder.contextWindow(it) }
        reserveCompletion?.let { builder = builder.reserveCompletion(it) }
        return builder
    }
}
