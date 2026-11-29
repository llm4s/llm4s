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
 * @param model Vision model to use
 * @param baseUrl Base URL for OpenAI API (default: official OpenAI endpoint)
 * @param connectTimeout Connection timeout (default: 30 seconds)
 * @param requestTimeout Request timeout (default: 60 seconds)
 */
case class OpenAIVisionConfig(
  apiKey: Secret,
  model: String = "gpt-4-vision-preview",
  baseUrl: String = "https://api.openai.com/v1",
  connectTimeout: FiniteDuration = 30.seconds,
  requestTimeout: FiniteDuration = 60.seconds,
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
 * @param model Claude model to use
 * @param baseUrl Base URL for Anthropic API (default: official Anthropic endpoint)
 * @param connectTimeout Connection timeout (default: 30 seconds)
 * @param requestTimeout Request timeout (default: 60 seconds)
 */
case class AnthropicVisionConfig(
  apiKey: Secret,
  model: String = "claude-3-sonnet-20240229",
  baseUrl: String = "https://api.anthropic.com",
  connectTimeout: FiniteDuration = 30.seconds,
  requestTimeout: FiniteDuration = 60.seconds,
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
 * @param connectTimeoutSeconds Connection timeout in seconds (default: 30)
 * @param requestTimeoutSeconds Request timeout in seconds (default: 60)
 */
case class GeminiVisionConfig(
  apiKey: Secret,
  model: String = "gemini-3.6-flash",
  baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
  connectTimeoutSeconds: Int = 30,
  requestTimeoutSeconds: Int = 60,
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

  /** Prints the API key as `***`. */
  override def toString: String =
    s"GeminiVisionConfig(apiKey=$apiKey,model=$model,baseUrl=$baseUrl,connectTimeoutSeconds=$connectTimeoutSeconds,requestTimeoutSeconds=$requestTimeoutSeconds)"
}

/**
 * Configuration for local image processing.
 * This doesn't require external API calls.
 */
case class LocalImageProcessingConfig() extends ImageProcessingConfig
