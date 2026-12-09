package org.llm4s.llmconnect.config

import org.llm4s.annotation.Experimental
import org.llm4s.security.Secret
import org.llm4s.http.HttpNetworkSettings
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result

/**
 * Configuration for the xAI (Grok) API.
 *
 * Prefer [[XaiConfig.fromValues]] over the companion `apply`; it resolves
 * `contextWindow` and `reserveCompletion` from the model registry (provider `xai`), falling
 * back to xAI's published windows for models the registry does not list.
 *
 * The constructor is private: build one with the companion `apply`, whose defaults cover every
 * field after `model`, and adjust it with the `with*` setters. Java and Kotlin, which cannot see
 * Scala default arguments, use `XaiConfig.apply(apiKey, model)` and the setters, so adding a field
 * never breaks them ([[https://github.com/llm4s/llm4s/issues/2264 #2264]]).
 *
 * @param apiKey        xAI API key; redacted in `toString`.
 * @param model         Model identifier, e.g. `"grok-4.7"`.
 * @param baseUrl       API base URL; defaults to [[XaiConfig.DEFAULT_BASE_URL]]. Requests go to
 *                      `<baseUrl>/chat/completions`.
 * @param contextWindow Model's total token capacity (prompt + completion combined).
 * @param reserveCompletion Tokens held back from prompt history for the completion.
 * @param timeouts how long a request and a stream may take: the section's `timeouts` block. An absent
 *                 value keeps the client's own default ([[ProviderTimeouts]])
 * @param apiKeyProvider asked for the key on every request instead of sending `apiKey`, so a rotated key is
 *                 used without rebuilding the client (#2477): a section's `apiKeyFile` sets one
 */
@Experimental
final case class XaiConfig private (
  apiKey: Secret,
  model: ModelName,
  baseUrl: BaseUrl,
  contextWindow: Int,
  reserveCompletion: Int,
  override val timeouts: ProviderTimeouts,
  override val network: HttpNetworkSettings,
  override val apiKeyProvider: Option[ApiKeyProvider]
) extends ProviderConfig:
  override val providerId: ProviderId                               = ProviderId("xai")
  override def endpointUrl: Option[BaseUrl]                         = Some(baseUrl)
  override def withModel(model: ModelName): XaiConfig               = copy(model = model)
  override def withTimeouts(timeouts: ProviderTimeouts): XaiConfig  = copy(timeouts = timeouts)
  override def withNetwork(network: HttpNetworkSettings): XaiConfig = copy(network = network)
  override def withApiKeyProvider(provider: ApiKeyProvider): Result[XaiConfig] = Right(
    copy(apiKeyProvider = Some(provider))
  )
  def withApiKeyProvider(provider: Option[ApiKeyProvider]): XaiConfig = copy(apiKeyProvider = provider)

  def withApiKey(apiKey: Secret): XaiConfig                    = copy(apiKey = apiKey)
  def withBaseUrl(baseUrl: BaseUrl): XaiConfig                 = copy(baseUrl = baseUrl)
  def withContextWindow(contextWindow: Int): XaiConfig         = copy(contextWindow = contextWindow)
  def withReserveCompletion(reserveCompletion: Int): XaiConfig = copy(reserveCompletion = reserveCompletion)
  override def toString: String =
    s"XaiConfig(apiKey=$apiKey, model=$model, baseUrl=$baseUrl, contextWindow=$contextWindow, " +
      s"reserveCompletion=$reserveCompletion${apiKeyProvider.fold("")(p => s", apiKeyProvider=$p")})"

@Experimental
object XaiConfig {
  private val standardReserve = 8192

  /** xAI's API base. Requests go to `<baseUrl>/chat/completions`. */
  val DEFAULT_BASE_URL: BaseUrl = BaseUrl("https://api.x.ai/v1")

  /** The context window `apply` uses when none is given; [[fromValues]] resolves the model's own. */
  val DEFAULT_CONTEXT_WINDOW: Int = 131072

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
  ): XaiConfig =
    new XaiConfig(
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
  def apply(apiKey: Secret, model: ModelName): XaiConfig =
    apply(apiKey, model, baseUrl = DEFAULT_BASE_URL)

  private val HalfMillionWindow = """grok-4\.[5-9](?:-.*)?""".r
  private val MillionWindow     = """grok-4\.(?:3|20)(?:-.*)?""".r

  /**
   * The window for a model the registry does not list, from xAI's models page: 500k for
   * `grok-4.5` to `grok-4.7`, 1M for `grok-4.3` and `grok-4.20`, 256k for the other Grok 4
   * models and 131072 otherwise.
   */
  private[config] def xaiFallback(modelName: ModelName): ContextLimits =
    modelName.asString.toLowerCase(java.util.Locale.ROOT) match {
      case HalfMillionWindow()               => ContextLimits(500000, standardReserve)
      case MillionWindow()                   => ContextLimits(1000000, standardReserve)
      case name if name.startsWith("grok-4") => ContextLimits(256000, standardReserve)
      case _                                 => ContextLimits(131072, standardReserve)
    }

  /**
   * Constructs an [[XaiConfig]], resolving `contextWindow` and `reserveCompletion` from the
   * model name automatically.
   *
   * @param modelName Model identifier, e.g. `"grok-4.7"`.
   * @param apiKey    xAI API key; must be non-empty.
   * @param baseUrl   API base URL; must be non-empty. Defaults to [[XaiConfig.DEFAULT_BASE_URL]]
   *                  when loaded via [[org.llm4s.config.Llm4sConfig]].
   */
  def fromValues(
    modelName: ModelName,
    apiKey: Secret,
    baseUrl: BaseUrl
  )(using resolver: ContextWindowResolver): Result[XaiConfig] =
    for {
      _ <- ProviderConfig.nonEmpty("xAI", "apiKey", apiKey.reveal)
      _ <- ProviderConfig.nonEmpty("xAI", "baseUrl", baseUrl.asUrl)
    } yield {
      val ContextLimits(cw, rc) = resolver.resolve(
        lookupProviders = Seq(ProviderId("xai")),
        modelName = modelName,
        defaultContextWindow = 131072,
        defaultReserve = standardReserve,
        fallbackResolver = xaiFallback
      )
      XaiConfig(
        apiKey = apiKey,
        model = modelName,
        baseUrl = baseUrl,
        contextWindow = cw,
        reserveCompletion = rc
      )
    }
}
