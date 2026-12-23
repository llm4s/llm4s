package org.llm4s.llmconnect.provider

import org.llm4s.annotation.Stable
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.config.NamedProviderConfig
import org.llm4s.config.{ AnthropicConfigKeys, AnthropicModelLister, ProviderModelLister }
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.auth.{ AuthConfig, IdentitySource }
import org.llm4s.llmconnect.config.{ AnthropicConfig, AnthropicWorkloadIdentity, ContextWindowResolver, ProviderConfig }
import org.llm4s.llmconnect.spi.{
  ProviderBuildContext,
  ProviderConfigContext,
  ProviderConfigKey,
  ProviderConfigSpec,
  ProviderDescriptor
}
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

/** Registration for the Anthropic Claude API. */
@Stable
object AnthropicProvider extends ProviderDescriptor:
  val id: ProviderId = ProviderId("anthropic")

  /** `auth` keys for Anthropic's workload identity federation. */
  private[llm4s] val FederationRuleIdKey: String = "federationRuleId"
  private[llm4s] val OrganizationIdKey: String   = "organizationId"
  private[llm4s] val ServiceAccountIdKey: String = "serviceAccountId"
  private[llm4s] val WorkspaceIdKey: String      = "workspaceId"

  /** Each `workloadIdentity` field a config refusal names, as the `auth` key the section spells it with. */
  private val AuthSectionKeys: Map[String, String] =
    (Seq(FederationRuleIdKey, OrganizationIdKey, ServiceAccountIdKey, WorkspaceIdKey) ++ AuthConfig.ReservedKeys)
      .map(key => s"${AnthropicWorkloadIdentity.FieldPrefix}$key" -> s"auth.$key")
      .toMap

  /**
   * The key falls back to `llm4s.credentials.anthropic.apiKey`, bound to `ANTHROPIC_API_KEY`; a section with an
   * `auth` block uses workload identity federation instead and needs no key.
   */
  val configSpec: ProviderConfigSpec =
    ProviderConfigSpec
      .apiKeyAndDefaultBaseUrl(
        AnthropicConfig.DEFAULT_BASE_URL,
        Seq(AnthropicConfigKeys.ANTHROPIC_API_KEY)
      )
      .withAuthExtras(
        Seq(
          ProviderConfigKey.required(FederationRuleIdKey, "the Anthropic federation rule id (fdrl_...)"),
          ProviderConfigKey.required(OrganizationIdKey, "the Anthropic organization id"),
          ProviderConfigKey.optional(ServiceAccountIdKey, "the Anthropic service account id (svac_...)"),
          ProviderConfigKey.optional(WorkspaceIdKey, "the Anthropic workspace id (wrkspc_...)")
        )
      )
      .withExtras(Seq(AnthropicWebSearch.WebSearchConfigKey))

  override val modelLister: Option[ProviderModelLister] = Some(AnthropicModelLister)

  def buildConfig(section: NamedProviderConfig, context: ProviderConfigContext): Result[ProviderConfig] =
    given ContextWindowResolver = context.contextWindows
    for
      workloadIdentity <- workloadIdentityOf(context.providerName, section)
      apiKey <-
        if (workloadIdentity.isDefined) Right(Secret(""))
        else ProviderDescriptor.requireApiKey(context.providerName, section)
      baseUrl <- ProviderDescriptor.resolveBaseUrl(context.providerName, section, configSpec)
      search  <- AnthropicWebSearch.webSearch(context.providerName, section)
      // `fromValues` holds the rules (an https baseUrl with workload identity, ...); a refusal names the section key.
      config <- AnthropicConfig
        .fromValues(section.model, apiKey, baseUrl, workloadIdentity)
        .left
        .map(ProviderConfig.inSection(context.providerName, AuthSectionKeys))
      // the section's `headers` go on every request; one that carries the credential is refused (#3133)
      withHeaders <- AnthropicConfig
        .validate(config.withWebSearch(search).withHeaders(section.headers))
        .left
        .map(ProviderConfig.inSection(context.providerName, Map.empty))
    yield withHeaders

  private def workloadIdentityOf(
    providerName: String,
    section: NamedProviderConfig
  ): Result[Option[AnthropicWorkloadIdentity]] =
    section.auth match
      case None => Right(None)
      case Some(auth) =>
        for
          file <- auth.identityToken match
            case IdentitySource.File(path) => Right(path)
            case IdentitySource.Socket(_, _, _) =>
              Left(
                ConfigurationError(
                  s"llm4s.providers.$providerName.auth: the Anthropic SDK reads the identity token from a file; " +
                    "a SPIFFE socket is not supported, set identityTokenFile",
                  List("identityTokenFile")
                )
              )
            case IdentitySource.Literal(_) =>
              Left(
                ConfigurationError(
                  s"llm4s.providers.$providerName.auth: the Anthropic SDK reads the identity token from a file; " +
                    "set identityTokenFile, not identityToken",
                  List("identityTokenFile")
                )
              )
          rule <- ProviderDescriptor.requireAuthExtra(providerName, auth, FederationRuleIdKey)
          org  <- ProviderDescriptor.requireAuthExtra(providerName, auth, OrganizationIdKey)
        yield Some(
          AnthropicWorkloadIdentity(file, rule, org, auth.extra(ServiceAccountIdKey), auth.extra(WorkspaceIdKey))
        )

  def build(config: ProviderConfig, context: ProviderBuildContext): Result[LLMClient] =
    given ModelRegistryService = context.modelRegistry
    ProviderDescriptor
      .expectConfig[AnthropicConfig](id, config)
      .flatMap(AnthropicClient(_, context.options))
