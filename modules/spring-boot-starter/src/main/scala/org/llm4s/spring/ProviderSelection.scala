package org.llm4s.spring

import org.llm4s.error.ConfigurationError
import org.llm4s.javaapi.{ LlmResult, ProviderModules }
import org.llm4s.llmconnect.config.{ OllamaConfig, ProviderConfig }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.springframework.core.env.ConfigurableEnvironment

/**
 * Chooses how the provider is configured (#1467).
 *
 * With any `llm4s.providers.*` property present, the provider is resolved through llm4s's own configuration
 * and the provider SPI ([[SpringProviderSource]]), which serves every provider on the classpath. Without one,
 * the flat `llm4s.provider`, `llm4s.model`, `llm4s.api-key` ... properties of the starter's first release
 * are read exactly as before by [[ProviderConfigParser]], for openai, anthropic and ollama. Either way the
 * `llm4s.http.*` properties - the proxy and TLS settings - apply, as `llm4s.http` does in HOCON (#2273).
 *
 * When a Spring Boot `@ServiceConnection` supplies [[OllamaConnectionDetails]] (#4495), it overrides the Ollama
 * endpoint (and provides the provider id and container model when properties leave them unset).
 */
private[spring] object ProviderSelection {

  def resolve(properties: Llm4sProperties, env: ConfigurableEnvironment): LlmResult[ProviderConfig] =
    resolve(properties, env, None)

  def resolve(
    properties: Llm4sProperties,
    env: ConfigurableEnvironment,
    ollamaConnection: Option[OllamaConnectionDetails]
  ): LlmResult[ProviderConfig] =
    if (SpringProviderSource.usesProvidersBlock(env)) {
      val resolved = SpringProviderSource.resolve(env, properties.provider).map(_.config)
      (resolved, ollamaConnection) match {
        case (r, Some(cd)) if r.isSuccess =>
          r.map {
            case ollama: OllamaConfig => ollama.withBaseUrl(BaseUrl(cd.getBaseUrl()))
            case other                => other
          }
        case _ => resolved
      }
    } else {
      val flatProvider = Option(properties.provider).fold("")(_.trim).toLowerCase(java.util.Locale.ROOT)
      val base = ollamaConnection match {
        case Some(cd) if flatProvider.isEmpty || flatProvider == "ollama" =>
          resolveServiceConnectionOllama(properties, cd)
        case _ =>
          ProviderConfigParser.parse(properties)
      }
      if (base.isFailure) base
      else
        SpringProviderSource
          .network(env)
          .fold(error => LlmResult.failure[ProviderConfig](error), network => base.map(_.withNetwork(network)))
    }

  private def resolveServiceConnectionOllama(
    properties: Llm4sProperties,
    cd: OllamaConnectionDetails
  ): LlmResult[ProviderConfig] = {
    val modelOpt = Option(properties.model)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(Option(cd.getModel()).map(_.trim).filter(_.nonEmpty))
    modelOpt match {
      case None =>
        LlmResult.failure(
          ConfigurationError(
            "llm4s.model is required when using @ServiceConnection with OllamaContainer " +
              "(or use OllamaLlm4sContainer, which reports its model automatically)",
            List("llm4s.model")
          )
        )
      case Some(model) =>
        ProviderConfigParser.validateTokenLimits(properties).getOrElse {
          ProviderModules.guard(ProviderModules.Ollama, "@ServiceConnection OllamaContainer") {
            LlmResult.success(
              OllamaConfig(
                model = ModelName(model),
                baseUrl = BaseUrl(cd.getBaseUrl()),
                contextWindow = properties.contextWindow,
                reserveCompletion = properties.reserveCompletion
              )
            )
          }
        }
    }
  }
}
