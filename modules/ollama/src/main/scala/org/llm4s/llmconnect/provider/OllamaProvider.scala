package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.annotation.Stable
import org.llm4s.config.NamedProviderConfig
import org.llm4s.config.{ OllamaConfigKeys, OllamaModelLister, ProviderModelLister }
import org.llm4s.llmconnect.config.{ ContextWindowResolver, OllamaConfig, ProviderConfig }
import org.llm4s.llmconnect.spi.{
  ProviderBuildContext,
  ProviderConfigContext,
  ProviderConfigSpec,
  ProviderDescriptor,
  ProviderFeatures
}
import org.llm4s.llmconnect.LLMClient
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

/**
 * Registration for a locally-running Ollama instance.
 *
 * A section's `baseUrl` defaults to `http://localhost:11434`, where `ollama serve`
 * listens and where Ollama's own clients look, so a local section needs only
 * `provider` and `model` ([[https://github.com/llm4s/llm4s/issues/1991 #1991]]). For
 * another host, set `baseUrl`, or bind the conventional variable in the section:
 * `baseUrl = ${?OLLAMA_BASE_URL}`. It needs no API key — access is controlled at
 * the network level. A section's `headers` go on every request, for a proxy in front of the server that
 * wants one ([[https://github.com/llm4s/llm4s/issues/4570 #4570]]).
 */
@Stable
object OllamaProvider extends ProviderDescriptor:

  /** Sends its requests through `LlmClientOptions.httpClient` when one is supplied (#2341). */
  override def features: ProviderFeatures = ProviderFeatures.default.withCustomHttpClient(true)

  val id: ProviderId = ProviderId("ollama")

  /** Where `ollama serve` listens by default; used when a section sets no `baseUrl`. */
  private[llm4s] val DefaultBaseUrl: BaseUrl = BaseUrl("http://localhost:11434")

  val configSpec: ProviderConfigSpec = ProviderConfigSpec(
    defaultBaseUrl = Some(DefaultBaseUrl),
    baseUrlEnv = Some(OllamaConfigKeys.OLLAMA_BASE_URL)
  )

  override val modelLister: Option[ProviderModelLister] = Some(OllamaModelLister)

  def buildConfig(section: NamedProviderConfig, context: ProviderConfigContext): Result[ProviderConfig] =
    given ContextWindowResolver = context.contextWindows
    ProviderDescriptor
      .resolveBaseUrl(context.providerName, section, configSpec)
      .flatMap(baseUrl => OllamaConfig.fromValues(section.model, baseUrl))
      .map(_.withHeaders(section.headers))

  def build(config: ProviderConfig, context: ProviderBuildContext): Result[LLMClient] =
    given ModelRegistryService = context.modelRegistry
    ProviderDescriptor
      .expectConfig[OllamaConfig](id, config)
      .flatMap(OllamaClient(_, context.options))
