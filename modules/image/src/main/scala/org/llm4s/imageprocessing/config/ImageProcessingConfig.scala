package org.llm4s.imageprocessing.config

import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.security.Secret
import org.llm4s.types.Result
import scala.concurrent.duration.*

/**
 * Base trait for image processing configurations.
 */
sealed trait ImageProcessingConfig

/**
 * Configuration for OpenAI Vision API.
 *
 * @param apiKey OpenAI API key
 * @param model Vision model to use: no default, since a fixed default is retired by the vendor in time
 * @param baseUrl Base URL for OpenAI API (default: official OpenAI endpoint)
 * @param connectTimeout Connection timeout (default: 30 seconds)
 * @param requestTimeout Request timeout (default: 60 seconds)
 * @param maxOutputTokens The reply limit, sent as `max_completion_tokens` (default: 4096); a reply cut at it is a `Left`
 */
case class OpenAIVisionConfig(
  apiKey: Secret,
  model: String,
  baseUrl: String = "https://api.openai.com/v1",
  connectTimeout: FiniteDuration = 30.seconds,
  requestTimeout: FiniteDuration = 60.seconds,
  maxOutputTokens: Int = 4096,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageProcessingConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): OpenAIVisionConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)
}

/**
 * Configuration for Anthropic Claude Vision API.
 *
 * @param apiKey Anthropic API key
 * @param model Claude model to use: no default, since a fixed default is retired by the vendor in time
 * @param baseUrl Base URL for Anthropic API (default: official Anthropic endpoint)
 * @param connectTimeout Connection timeout (default: 30 seconds)
 * @param requestTimeout Request timeout (default: 60 seconds)
 * @param maxOutputTokens The reply limit, sent as `max_tokens` (default: 4096); a reply cut at it is a `Left`
 */
case class AnthropicVisionConfig(
  apiKey: Secret,
  model: String,
  baseUrl: String = "https://api.anthropic.com",
  connectTimeout: FiniteDuration = 30.seconds,
  requestTimeout: FiniteDuration = 60.seconds,
  maxOutputTokens: Int = 4096,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageProcessingConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): AnthropicVisionConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)
}

/**
 * Configuration for Google Gemini Vision API.
 *
 * @param apiKey Google API key
 * @param model Gemini model to use
 * @param baseUrl Base URL for Google Generative Language API
 * @param connectTimeout Connection timeout (default: 30 seconds)
 * @param requestTimeout Request timeout (default: 60 seconds)
 * @param maxOutputTokens The reply limit, sent as `generationConfig.maxOutputTokens` (default: 4096); a reply cut at
 *                        it is a `Left`
 */
case class GeminiVisionConfig(
  apiKey: Secret,
  model: String = "gemini-3.6-flash",
  baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
  connectTimeout: FiniteDuration = 30.seconds,
  requestTimeout: FiniteDuration = 60.seconds,
  maxOutputTokens: Int = 4096,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageProcessingConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): GeminiVisionConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)

  /** The connection timeout in whole seconds. */
  @deprecated("use connectTimeout, a FiniteDuration", since = "1.1.0")
  def connectTimeoutSeconds: Int = connectTimeout.toSeconds.toInt

  /** The request timeout in whole seconds. */
  @deprecated("use requestTimeout, a FiniteDuration", since = "1.1.0")
  def requestTimeoutSeconds: Int = requestTimeout.toSeconds.toInt

  /** Prints the API key as `***`. */
  override def toString: String =
    s"GeminiVisionConfig(apiKey=$apiKey,model=$model,baseUrl=$baseUrl,connectTimeout=$connectTimeout,requestTimeout=$requestTimeout,maxOutputTokens=$maxOutputTokens)"
}

object GeminiVisionConfig {

  /** The 1.0 form, with the timeouts in whole seconds. */
  @deprecated("use the connectTimeout and requestTimeout FiniteDuration parameters", since = "1.1.0")
  def apply(
    apiKey: Secret,
    model: String,
    baseUrl: String,
    connectTimeoutSeconds: Int,
    requestTimeoutSeconds: Int
  ): GeminiVisionConfig =
    new GeminiVisionConfig(apiKey, model, baseUrl, connectTimeoutSeconds.seconds, requestTimeoutSeconds.seconds)
}

/**
 * Configuration for local image processing.
 * This doesn't require external API calls.
 */
case class LocalImageProcessingConfig() extends ImageProcessingConfig
