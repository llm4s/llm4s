package org.llm4s.llmconnect.config

import org.llm4s.annotation.Stable
import org.llm4s.security.Secret
import org.llm4s.http.HttpNetworkSettings
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * Configuration for the DeepSeek API.
 *
 * Prefer [[DeepSeekConfig.fromValues]] over the companion `apply`; it
 * resolves `contextWindow` and `reserveCompletion` automatically, and logs a
 * warning for unknown or legacy model names.
 *
 * The constructor is private: build one with the companion `apply`, whose defaults cover every
 * field after `model`, and adjust it with the `with*` setters. Java and Kotlin, which cannot see
 * Scala default arguments, use `DeepSeekConfig.apply(apiKey, model)` and the setters, so adding a field
 * never breaks them ([[https://github.com/llm4s/llm4s/issues/2264 #2264]]).
 *
 * @param apiKey        DeepSeek API key; redacted in `toString`.
 * @param model         Model identifier, e.g. `"deepseek-chat"` or `"deepseek-reasoner"`.
 * @param baseUrl       API base URL; defaults to [[DeepSeekConfig.DEFAULT_BASE_URL]].
 * @param contextWindow Model's total token capacity (prompt + completion combined).
 * @param reserveCompletion Tokens held back from prompt history for the completion.
 * @param timeouts how long a request and a stream may take: the section's `timeouts` block. An absent
 *                 value keeps the client's own default ([[ProviderTimeouts]])
 * @param apiKeyProvider asked for the key on every request instead of sending `apiKey`, so a rotated key is
 *                 used without rebuilding the client (#2477): a section's `apiKeyFile` sets one
 */
@Stable
final case class DeepSeekConfig private (
  apiKey: Secret,
  model: ModelName,
  baseUrl: BaseUrl,
  contextWindow: Int,
  reserveCompletion: Int,
  override val timeouts: ProviderTimeouts,
  override val network: HttpNetworkSettings,
  override val apiKeyProvider: Option[ApiKeyProvider]
) extends ProviderConfig:
  override val providerId: ProviderId                                    = ProviderId("deepseek")
  override def endpointUrl: Option[BaseUrl]                              = Some(baseUrl)
  override def withModel(model: ModelName): DeepSeekConfig               = copy(model = model)
  override def withTimeouts(timeouts: ProviderTimeouts): DeepSeekConfig  = copy(timeouts = timeouts)
  override def withNetwork(network: HttpNetworkSettings): DeepSeekConfig = copy(network = network)
  override def withApiKeyProvider(provider: ApiKeyProvider): Result[DeepSeekConfig] = Right(
    copy(apiKeyProvider = Some(provider))
  )
  def withApiKeyProvider(provider: Option[ApiKeyProvider]): DeepSeekConfig = copy(apiKeyProvider = provider)

  def withApiKey(apiKey: Secret): DeepSeekConfig                    = copy(apiKey = apiKey)
  def withBaseUrl(baseUrl: BaseUrl): DeepSeekConfig                 = copy(baseUrl = baseUrl)
  def withContextWindow(contextWindow: Int): DeepSeekConfig         = copy(contextWindow = contextWindow)
  def withReserveCompletion(reserveCompletion: Int): DeepSeekConfig = copy(reserveCompletion = reserveCompletion)
  override def toString: String =
    s"DeepSeekConfig(apiKey=$apiKey, model=$model, baseUrl=$baseUrl, contextWindow=$contextWindow, " +
      s"reserveCompletion=$reserveCompletion${apiKeyProvider.fold("")(p => s", apiKeyProvider=$p")})"

object DeepSeekConfig {
  private val logger          = LoggerFactory.getLogger(getClass)
  private val standardReserve = 8192

  val DEFAULT_BASE_URL: BaseUrl = BaseUrl("https://api.deepseek.com")

  /** The context window `apply` uses when none is given; [[fromValues]] resolves the model's own. */
  val DEFAULT_CONTEXT_WINDOW: Int = 128000

  /** The completion reserve `apply` uses when none is given; [[fromValues]] resolves the model's own. */
  val DEFAULT_RESERVE_COMPLETION: Int = 8192

  /**
   * Builds a config without validating it; [[fromValues]] validates and resolves the context window
   * from the model. Every field after `model` has a default.
   */
  def apply(
    apiKey: Secret,
    model: ModelName,
    baseUrl: BaseUrl = DEFAULT_BASE_URL,
    contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    reserveCompletion: Int = DEFAULT_RESERVE_COMPLETION,
    timeouts: ProviderTimeouts = ProviderTimeouts.default
  ): DeepSeekConfig =
    new DeepSeekConfig(
      apiKey,
      model,
      baseUrl,
      contextWindow,
      reserveCompletion,
      timeouts,
      network = HttpNetworkSettings.default,
      apiKeyProvider = None
    )

  /**
   * The API key and model, every other field at its default: the entry point for Java and Kotlin,
   * which do not see Scala default arguments. Set the rest with the `with*` setters.
   */
  def apply(apiKey: Secret, model: ModelName): DeepSeekConfig =
    apply(apiKey, model, baseUrl = DEFAULT_BASE_URL)

  private def deepSeekFallback(modelName: ModelName): ContextLimits =
    // Explicit allowlist based on official DeepSeek API (as of Feb 2026)
    // Source: https://api-docs.deepseek.com/quick_start/pricing
    modelName.asString.toLowerCase(java.util.Locale.ROOT) match {
      case "deepseek-chat" | "deepseek/deepseek-chat" | "deepseek-reasoner" | "deepseek/deepseek-reasoner" =>
        ContextLimits(128000, standardReserve)
      case "deepseek-chat-r1" | "deepseek/deepseek-chat-r1" | "deepseek-r1-distill" | "deepseek/deepseek-r1-distill" |
          "deepseek-coder" | "deepseek/deepseek-coder" | "deepseek-v3" | "deepseek/deepseek-v3" =>
        logger.warn(s"Legacy/variant model $modelName - may not be available via official API")
        ContextLimits(128000, standardReserve)
      case _ =>
        logger.warn(s"Unknown DeepSeek model: $modelName, using conservative 128K fallback")
        ContextLimits(128000, standardReserve)
    }

  /**
   * Constructs a [[DeepSeekConfig]], resolving `contextWindow` and
   * `reserveCompletion` from the model name automatically.
   *
   * Unknown or legacy model names produce a warning log but still succeed,
   * falling back to a conservative 128K context window.
   *
   * @param modelName Model identifier; see DeepSeek API docs for the current
   *                  allowlist (`"deepseek-chat"`, `"deepseek-reasoner"`).
   * @param apiKey    DeepSeek API key; must be non-empty.
   * @param baseUrl   API base URL; must be non-empty. Defaults to
   *                  [[DeepSeekConfig.DEFAULT_BASE_URL]] when loaded via
   *                  [[org.llm4s.config.Llm4sConfig]].
   */
  def fromValues(
    modelName: ModelName,
    apiKey: Secret,
    baseUrl: BaseUrl
  )(using resolver: ContextWindowResolver): Result[DeepSeekConfig] =
    for {
      _ <- ProviderConfig.nonEmpty("DeepSeek", "apiKey", apiKey.reveal)
      _ <- ProviderConfig.nonEmpty("DeepSeek", "baseUrl", baseUrl.asUrl)
    } yield {
      val ContextLimits(cw, rc) = resolver.resolve(
        lookupProviders = Seq(ProviderId("deepseek")),
        modelName = modelName,
        defaultContextWindow = 64000,
        defaultReserve = standardReserve,
        fallbackResolver = deepSeekFallback
      )
      DeepSeekConfig(
        apiKey = apiKey,
        model = modelName,
        baseUrl = baseUrl,
        contextWindow = cw,
        reserveCompletion = rc
      )
    }
}
