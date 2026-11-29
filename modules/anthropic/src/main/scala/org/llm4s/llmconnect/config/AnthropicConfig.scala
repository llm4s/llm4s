package org.llm4s.llmconnect.config

import org.llm4s.annotation.Stable
import org.llm4s.security.Secret
import org.llm4s.http.HttpNetworkSettings
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.auth.{ ApiKeyProvider, TokenExchange }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result

/**
 * Configuration for the Anthropic Claude API.
 *
 * Prefer [[AnthropicConfig.fromValues]], which validates the values and
 * resolves `contextWindow` and `reserveCompletion` from the bundled model
 * catalogue. The constructor is private: build one with the companion `apply`
 * and adjust it with the `with*` setters. Java and Kotlin, which cannot see
 * Scala default arguments, use `AnthropicConfig.apply(apiKey, model)` and the
 * setters, so adding a field never breaks them.
 *
 * @param apiKey        Anthropic API key; redacted in `toString`.
 * @param model         Model identifier, e.g. `"claude-sonnet-4-5-latest"`.
 * @param baseUrl       API base URL; defaults to [[AnthropicConfig.DEFAULT_BASE_URL]].
 * @param contextWindow Model's total token capacity (prompt + completion combined).
 * @param reserveCompletion Tokens held back from prompt history for the completion.
 * @param workloadIdentity  workload identity federation instead of `apiKey`, which is then empty. The SDK
 *                          posts the identity token to `<baseUrl>/v1/oauth/token` and the access token it gets back
 *                          to every request, so `baseUrl` must be `https://api.anthropic.com` (plain `http`
 *                          only to a loopback host, for tests). [[AnthropicConfig.fromValues]]
 *                          checks this, and `AnthropicClient` refuses a config built any other way that
 *                          breaks it.
 * @param timeouts how long a request and a stream may take: the section's `timeouts` block. An absent
 *                 value keeps the client's own default ([[ProviderTimeouts]])
 * @param webSearch whether the model may search the web: the section's `webSearch` key. When set, every request
 *                 carries Anthropic's server-side `web_search` tool, and the sources the answer cites arrive on
 *                 `Completion.citations`. Off by default; each search is billed by Anthropic.
 * @param apiKeyProvider asked for the key on every request instead of sending `apiKey`, so a rotated key is
 *                 used without rebuilding the client (#2313): a section's `apiKeyFile` sets one. Never set
 *                 together with `workloadIdentity`.
 * @param headers  extra HTTP headers sent on every request: the section's `headers` key, for a gateway's routing or
 *                 auth header (#3133). A header that carries the credential (`x-api-key`, `Authorization`) is refused
 *                 by [[AnthropicConfig.validate]]; values are hidden in `toString`.
 */
@Stable
final case class AnthropicConfig private (
  apiKey: Secret,
  model: ModelName,
  baseUrl: BaseUrl,
  contextWindow: Int,
  reserveCompletion: Int,
  workloadIdentity: Option[AnthropicWorkloadIdentity],
  override val timeouts: ProviderTimeouts,
  webSearch: Boolean,
  override val network: HttpNetworkSettings,
  override val apiKeyProvider: Option[ApiKeyProvider],
  headers: Map[String, String]
) extends ProviderConfig:
  override val providerId: ProviderId                                     = ProviderId("anthropic")
  override def endpointUrl: Option[BaseUrl]                               = Some(baseUrl)
  override def withModel(model: ModelName): AnthropicConfig               = copy(model = model)
  override def withTimeouts(timeouts: ProviderTimeouts): AnthropicConfig  = copy(timeouts = timeouts)
  override def withNetwork(network: HttpNetworkSettings): AnthropicConfig = copy(network = network)
  override def withApiKeyProvider(provider: ApiKeyProvider): Result[AnthropicConfig] = Right(
    copy(apiKeyProvider = Some(provider))
  )
  def withApiKeyProvider(provider: Option[ApiKeyProvider]): AnthropicConfig = copy(apiKeyProvider = provider)

  def withApiKey(apiKey: Secret): AnthropicConfig                    = copy(apiKey = apiKey)
  def withBaseUrl(baseUrl: BaseUrl): AnthropicConfig                 = copy(baseUrl = baseUrl)
  def withContextWindow(contextWindow: Int): AnthropicConfig         = copy(contextWindow = contextWindow)
  def withReserveCompletion(reserveCompletion: Int): AnthropicConfig = copy(reserveCompletion = reserveCompletion)
  def withWorkloadIdentity(workloadIdentity: AnthropicWorkloadIdentity): AnthropicConfig =
    copy(workloadIdentity = Some(workloadIdentity))
  def withWorkloadIdentity(workloadIdentity: Option[AnthropicWorkloadIdentity]): AnthropicConfig =
    copy(workloadIdentity = workloadIdentity)
  def withWebSearch(enabled: Boolean): AnthropicConfig = copy(webSearch = enabled)

  /** `headers` sent on every request, in place of any set before. */
  def withHeaders(headers: Map[String, String]): AnthropicConfig = copy(headers = headers)
  override def toString: String =
    s"AnthropicConfig(apiKey=$apiKey, model=$model, baseUrl=$baseUrl, contextWindow=$contextWindow, " +
      s"reserveCompletion=$reserveCompletion, workloadIdentity=$workloadIdentity, webSearch=$webSearch" +
      s"${apiKeyProvider.fold("")(p => s", apiKeyProvider=$p")}" +
      s"${if (headers.isEmpty) "" else headers.keys.map(k => s"$k -> ***").mkString(", headers=Map(", ", ", ")")})"

object AnthropicConfig {

  /**
   * The Anthropic API base URL used when a named provider section sets no `baseUrl`.
   *
   * This was `DefaultConfig.DEFAULT_ANTHROPIC_BASE_URL` in `llm4s-core` until the
   * provider moved to `llm4s-anthropic` ([[https://github.com/llm4s/llm4s/issues/1132 #1132]]).
   */
  val DEFAULT_BASE_URL: BaseUrl = BaseUrl("https://api.anthropic.com")

  private val standardReserve = 4096

  /**
   * Builds a config without validating it; [[fromValues]] validates, and `AnthropicClient` applies
   * [[validate]] to whatever it is given. `workloadIdentity` defaults to `None`, which
   * authenticates with `apiKey`.
   */
  def apply(
    apiKey: Secret,
    model: ModelName,
    baseUrl: BaseUrl,
    contextWindow: Int,
    reserveCompletion: Int,
    workloadIdentity: Option[AnthropicWorkloadIdentity] = None
  ): AnthropicConfig =
    new AnthropicConfig(
      apiKey,
      model,
      baseUrl,
      contextWindow,
      reserveCompletion,
      workloadIdentity,
      ProviderTimeouts.default,
      webSearch = false,
      network = HttpNetworkSettings.default,
      apiKeyProvider = None,
      headers = Map.empty
    )

  /**
   * The API key and model, every other field at its default: the entry point for Java and Kotlin,
   * which do not see Scala default arguments. The base URL is [[DEFAULT_BASE_URL]], and
   * `contextWindow` and `reserveCompletion` come from the model name alone (200k for current
   * Claude models); set them, and the rest, with the `with*` setters, or use [[fromValues]] to
   * consult the bundled model catalogue.
   */
  def apply(apiKey: Secret, model: ModelName): AnthropicConfig = {
    val ContextLimits(cw, rc) = anthropicFallback(model)
    apply(apiKey, model, DEFAULT_BASE_URL, cw, rc)
  }

  private def anthropicFallback(modelName: ModelName): ContextLimits =
    modelName.asString match {
      case name if name.contains("claude-3")       => ContextLimits(200000, standardReserve)
      case name if name.contains("claude-3.5")     => ContextLimits(200000, standardReserve)
      case name if name.contains("claude-instant") => ContextLimits(100000, standardReserve)
      case _                                       => ContextLimits(200000, standardReserve)
    }

  /**
   * The hosts a config with `workloadIdentity` may target. Anthropic documents its federation token
   * endpoint only at `https://api.anthropic.com/v1/oauth/token`
   * ([[https://platform.claude.com/docs/en/manage-claude/wif-reference WIF reference]]), and the SDK
   * knows no other host. A gateway or proxy `baseUrl` stays available with an `apiKey`; with workload
   * identity it would receive both the identity token and the Anthropic access token minted from it.
   */
  private[llm4s] val WorkloadIdentityHosts: Set[String] = Set("api.anthropic.com")

  /**
   * The rules every [[AnthropicConfig]] must meet, whichever way it was built: [[fromValues]] applies
   * them, and `AnthropicClient` applies them again to a config built with `apply` or changed with a `with*` setter.
   * Without `workloadIdentity`, `apiKey` must not be blank: it is the only credential. With
   * `workloadIdentity` set, it must meet its own rules (no blank `identityTokenFile`,
   * `federationRuleId`, `organizationId`, `serviceAccountId` or `workspaceId`), `apiKey` must be empty (a config authenticates one way) and
   * `baseUrl` must be `https` to one of [[WorkloadIdentityHosts]] - or a loopback host, for tests -
   * since the SDK posts the identity token to `<baseUrl>/v1/oauth/token` and sends the access token
   * it gets back with every request.
   */
  private[llm4s] def validate(config: AnthropicConfig): Result[AnthropicConfig] =
    validHeaders(config).flatMap(validCredential)

  /** The headers that carry the credential, which a section's `headers` must not set: the client sends them. */
  private[llm4s] val CredentialHeaders: Set[String] = Set("x-api-key", "authorization")

  private def validHeaders(config: AnthropicConfig): Result[AnthropicConfig] =
    config.headers.keys.find(name => CredentialHeaders.contains(name.trim.toLowerCase(java.util.Locale.ROOT))) match
      case Some(name) =>
        Left(
          ConfigurationError(
            s"Anthropic config sets the header $name, which carries the credential: set apiKey (or apiKeyFile, or " +
              "an auth block) instead",
            List("headers")
          )
        )
      case None => Right(config)

  private def validCredential(config: AnthropicConfig): Result[AnthropicConfig] =
    config.workloadIdentity match
      // Without workload identity the key is the only credential: a blank one would authenticate as nobody.
      // With an API key provider, the provider's key is sent instead.
      case None if config.apiKeyProvider.isDefined => Right(config)
      case None => ProviderConfig.nonEmpty("Anthropic", "apiKey", config.apiKey.reveal).map(_ => config)
      case Some(identity) =>
        for
          _ <- AnthropicWorkloadIdentity.validate(identity)
          _ <- Either.cond(
            config.apiKeyProvider.isEmpty,
            (),
            ConfigurationError(
              "Anthropic config sets both an API key provider (apiKeyFile) and workloadIdentity; a config " +
                "authenticates one way - use one",
              List("apiKeyFile", "workloadIdentity")
            )
          )
          _ <- Either.cond(
            config.apiKey.reveal.trim.isEmpty,
            (),
            ConfigurationError(
              "Anthropic config sets both apiKey and workloadIdentity; a config authenticates one way - use one",
              List("apiKey", "workloadIdentity")
            )
          )
          _ <- TokenExchange.requireTrustedHost(config.baseUrl.asUrl, "baseUrl", "Anthropic", WorkloadIdentityHosts)
        yield config

  /**
   * Constructs an [[AnthropicConfig]], resolving `contextWindow` and
   * `reserveCompletion` from the model name automatically.
   *
   * @param modelName Model identifier, e.g. `"claude-sonnet-4-5-latest"`.
   * @param apiKey    Anthropic API key; must be non-empty.
   * @param baseUrl   API base URL; must be non-empty, and `https://api.anthropic.com` (or `http` to a loopback
   *                  host) when `workloadIdentity` is set.
   * @param workloadIdentity workload identity federation; `apiKey` must then be empty.
   * @return `Left(ConfigurationError)` for a blank field or a config [[validate]] refuses.
   */
  def fromValues(
    modelName: ModelName,
    apiKey: Secret,
    baseUrl: BaseUrl,
    workloadIdentity: Option[AnthropicWorkloadIdentity] = None
  )(using resolver: ContextWindowResolver): Result[AnthropicConfig] =
    (for {
      _ <- if (workloadIdentity.isDefined) Right(()) else ProviderConfig.nonEmpty("Anthropic", "apiKey", apiKey.reveal)
      _ <- ProviderConfig.nonEmpty("Anthropic", "baseUrl", baseUrl.asUrl)
    } yield {
      val ContextLimits(cw, rc) = resolver.resolve(
        lookupProviders = Seq(ProviderId("anthropic")),
        modelName = modelName,
        defaultContextWindow = 200000,
        defaultReserve = standardReserve,
        fallbackResolver = anthropicFallback
      )
      AnthropicConfig(
        apiKey = apiKey,
        model = modelName,
        baseUrl = baseUrl,
        contextWindow = cw,
        reserveCompletion = rc,
        workloadIdentity = workloadIdentity
      )
    }).flatMap(validate)
}
