package org.llm4s.javaapi

import org.llm4s.config.Llm4sConfig
import org.llm4s.config.NamedProviderConfig
import org.llm4s.error.ValidationError
import org.llm4s.http.{ HttpNetwork, HttpNetworkSettings, HttpProxy, HttpTls }
import org.llm4s.llmconnect.config.{
  AnthropicConfig,
  AzureConfig,
  ContextWindowResolver,
  GeminiConfig,
  OllamaConfig,
  OpenAICompatibleConfig,
  OpenAIApi,
  OpenAIConfig,
  OpenAIReasoningSummary,
  ProviderConfig,
  ProviderTimeouts
}
import org.llm4s.llmconnect.auth.AccessTokenProvider
import org.llm4s.llmconnect.provider.{ AzureEntraIdSupport, OpenAICompatibleProvider }
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ ApiKey, BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result

import java.time.Duration
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.jdk.DurationConverters.*

/**
 * Not part of the API: what each client builder's `build()` does with what it was told (#1489). Every config is made
 * the way the provider's descriptor makes it from a section of `application.conf` - through the provider's public
 * `fromValues`, which reads the model catalogue for the context window, or for an OpenAI-compatible server through
 * the descriptor itself, which also infers the catalogue's provider from the base URL's host - so the same values give
 * the same config either way (`ClientBuildersSpec` compares them). Sizes and timeouts the caller set are then applied
 * with the config's `with` setters.
 * The client then comes from what [[Llm4s.createClient]] calls, with the collector the builder was given, as for a
 * config a caller made, and with the retries, circuit breaker and deadline the builder was given (#4502).
 *
 * Every check of the caller's values is a [[org.llm4s.error.ValidationError ValidationError]] naming the builder's field, so a Java caller reads one
 * kind, `VALIDATION`, for anything it set wrong or left out.
 */
private[javaapi] object ClientBuilds {

  /** Where Ollama listens unless told otherwise, as its embedding provider and its documentation assume. */
  val OllamaDefaultBaseUrl: String = "http://localhost:11434"

  /** The section name an OpenAI-compatible builder's config is made under, as a named section's would be. */
  private val SectionName: String = "openAiCompatible"

  // Each build first checks that its provider module is on the classpath: the provider modules are optional
  // dependencies of llm4s-java-api (#1496), and the config methods below load the module's classes.
  def openAi(s: ClientSettings): LlmResult[JLlmClient] =
    client(ProviderModules.require(ProviderModules.OpenAI, "OpenAiClientBuilder").flatMap(_ => openAiConfig(s)), s)

  def anthropic(s: ClientSettings): LlmResult[JLlmClient] =
    client(
      ProviderModules.require(ProviderModules.Anthropic, "AnthropicClientBuilder").flatMap(_ => anthropicConfig(s)),
      s
    )

  def gemini(s: ClientSettings): LlmResult[JLlmClient] =
    client(ProviderModules.require(ProviderModules.Gemini, "GeminiClientBuilder").flatMap(_ => geminiConfig(s)), s)

  def ollama(s: ClientSettings): LlmResult[JLlmClient] =
    client(ProviderModules.require(ProviderModules.Ollama, "OllamaClientBuilder").flatMap(_ => ollamaConfig(s)), s)

  def openAiCompatible(s: ClientSettings): LlmResult[JLlmClient] =
    client(
      ProviderModules
        .require(ProviderModules.OpenAICompatible, "OpenAiCompatibleClientBuilder")
        .flatMap(_ => openAiCompatibleConfig(s)),
      s
    )

  def azureOpenAi(s: ClientSettings): LlmResult[JLlmClient] =
    client(
      ProviderModules.require(ProviderModules.OpenAI, "AzureOpenAiClientBuilder").flatMap(_ => azureOpenAiConfig(s)),
      s
    )

  def openAiConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      apiKey   <- required("apiKey", s.apiKey).map(Secret(_))
      model    <- required("model", s.model).map(ModelName(_))
      resolver <- resolver
      config <- OpenAIConfig.fromValues(
        model,
        apiKey,
        present(s.baseUrl).map(BaseUrl(_)).getOrElse(OpenAIConfig.DEFAULT_BASE_URL),
        present(s.organization)
      )(using resolver)
      sized    <- sizes(s, config.contextWindow, config.reserveCompletion)
      timeouts <- timeouts(s)
      api <- present(s.api).fold[Result[Option[OpenAIApi]]](Right(None))(v =>
        OpenAIApi.parse(v).left.map(e => ValidationError.invalid("api", e.message)).map(Some(_))
      )
      summary <- present(s.reasoningSummary).fold[Result[Option[OpenAIReasoningSummary]]](Right(None))(v =>
        OpenAIReasoningSummary
          .parse(v)
          .left
          .map(e => ValidationError.invalid("reasoningSummary", e.message))
          .map(Some(_))
      )
    } yield config
      .withContextWindow(sized._1)
      .withReserveCompletion(sized._2)
      .withTimeouts(timeouts)
      .withApi(api)
      .withReasoningSummary(summary)
      .withKeepReasoning(s.keepReasoning)

  def anthropicConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      apiKey   <- required("apiKey", s.apiKey).map(Secret(_))
      model    <- required("model", s.model).map(ModelName(_))
      resolver <- resolver
      config <- AnthropicConfig
        .fromValues(model, apiKey, present(s.baseUrl).map(BaseUrl(_)).getOrElse(AnthropicConfig.DEFAULT_BASE_URL))(using
          resolver
        )
      sized    <- sizes(s, config.contextWindow, config.reserveCompletion)
      timeouts <- timeouts(s)
    } yield config.withContextWindow(sized._1).withReserveCompletion(sized._2).withTimeouts(timeouts)

  def geminiConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      apiKey   <- required("apiKey", s.apiKey).map(Secret(_))
      model    <- required("model", s.model).map(ModelName(_))
      resolver <- resolver
      config <- GeminiConfig.fromValues(
        model,
        apiKey,
        present(s.baseUrl).map(BaseUrl(_)).getOrElse(GeminiConfig.DEFAULT_BASE_URL)
      )(using
        resolver
      )
      sized    <- sizes(s, config.contextWindow, config.reserveCompletion)
      timeouts <- timeouts(s)
    } yield config.withContextWindow(sized._1).withReserveCompletion(sized._2).withTimeouts(timeouts)

  def ollamaConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      model    <- required("model", s.model).map(ModelName(_))
      resolver <- resolver
      config <- OllamaConfig.fromValues(
        model,
        present(s.baseUrl).map(BaseUrl(_)).getOrElse(BaseUrl(OllamaDefaultBaseUrl))
      )(using resolver)
      sized    <- sizes(s, config.contextWindow, config.reserveCompletion)
      timeouts <- timeouts(s)
    } yield config.withContextWindow(sized._1).withReserveCompletion(sized._2).withTimeouts(timeouts)

  /**
   * The config a section with these values makes: the descriptor's own, so the context window is the section's, else
   * the model catalogue's for the provider the base URL's host names (Groq, Together, Fireworks, xAI, Perplexity),
   * else the default, and the reserve a quarter of the window up to the default unless set.
   */
  def openAiCompatibleConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      baseUrl  <- required("baseUrl", s.baseUrl)
      model    <- required("model", s.model)
      window   <- counts(s)
      resolver <- resolver
      section = NamedProviderConfig(
        provider = ProviderId(OpenAICompatibleConfig.ProviderIdName),
        model = ModelName(model),
        baseUrl = Some(BaseUrl(baseUrl)),
        apiKey = present(s.apiKey).map(ApiKey(_)),
        headers = s.headers.asScala.toMap,
        extras = window.map(w => OpenAICompatibleProvider.ContextWindowKey -> w.toString).toMap
      )
      config   <- OpenAICompatibleProvider.configOf(SectionName, section)(using resolver)
      reserve  <- reserveWithin(s, config.contextWindow)
      timeouts <- timeouts(s)
    } yield reserve.fold(config)(config.withReserveCompletion).withTimeouts(timeouts)

  def azureOpenAiConfig(s: ClientSettings): Result[ProviderConfig] =
    for {
      endpoint <- required("endpoint", s.endpoint).map(BaseUrl(_))
      model    <- required("model", s.model).map(ModelName(_))
      resolver <- resolver
      apiVersion = present(s.apiVersion).getOrElse(AzureConfig.DEFAULT_API_VERSION)
      config <- azureCredential(s) match {
        case Left(apiKey) =>
          apiKey.flatMap(AzureConfig.fromValues(model, _, endpoint, apiVersion)(using resolver))
        case Right(tokens) =>
          tokens.flatMap(AzureConfig.fromTokenProvider(model, _, endpoint, apiVersion)(using resolver))
      }
      sized    <- sizes(s, config.contextWindow, config.reserveCompletion)
      timeouts <- timeouts(s)
    } yield config.withContextWindow(sized._1).withReserveCompletion(sized._2).withTimeouts(timeouts)

  /**
   * The Azure builder's credential: an API key (`Left`), or bearer tokens (`Right`) from its token provider or, for
   * `entraId()`, from `llm4s-azure-identity`'s `DefaultAzureCredential` (#2274). With neither, the API key is required.
   */
  private def azureCredential(s: ClientSettings): Either[Result[Secret], Result[AccessTokenProvider]] =
    Option(s.tokenProvider) match {
      case Some(tokens)      => Right(Right(tokens))
      case None if s.entraId => Right(AzureEntraIdSupport.tokenProvider(present(s.entraIdClientId)))
      case None              => Left(required("apiKey", s.apiKey).map(Secret(_)))
    }

  /** The client for `config`, reporting to the builder's collector, or the first thing wrong with what it was told. */
  private def client(config: Result[ProviderConfig], s: ClientSettings): LlmResult[JLlmClient] =
    (for {
      c       <- config
      network <- network(s.network)
      reliability <- FacadeInternals.reliability(
        s.reliability.retry,
        s.reliability.circuitBreaker,
        s.reliability.deadline
      )
    } yield FacadeInternals.createClient(c.withNetwork(network), s.metrics, reliability))
      .fold(LlmResult.failure, identity)

  /**
   * The proxy and TLS settings the builder was given, as `llm4s.http` gives them to a configured provider: a proxy URL
   * it cannot use, or a store it cannot read, is a `ValidationError` naming the builder's field.
   */
  private[javaapi] def network(n: ClientNetwork): Result[HttpNetworkSettings] =
    for {
      proxy <- present(n.proxyUrl).fold[Result[Option[HttpProxy]]](Right(None)) { url =>
        HttpProxy.fromUrl(url).left.map(e => ValidationError.invalid("proxy", e.message)).map { parsed =>
          Some(
            parsed
              .withUsername(present(n.proxyUsername).orElse(parsed.username))
              .withPassword(Option(n.proxyPassword).map(Secret(_)).orElse(parsed.password))
              .withNonProxyHosts(Option(n.nonProxyHosts).fold(parsed.nonProxyHosts)(_.asScala.toSeq))
          )
        }
      }
      tls = HttpTls(
        Option(n.trustStore),
        Option(n.trustStorePassword).map(Secret(_)),
        Option(n.keyStore),
        Option(n.keyStorePassword).map(Secret(_))
      )
      _ <- HttpNetwork.tlsMaterial(tls).left.map { e =>
        ValidationError.invalid(if (e.message.startsWith("tls.keyStore")) "keyStore" else "trustStore", e.message)
      }
    } yield HttpNetworkSettings(proxy, tls)

  /** The model catalogue's view of context windows, as a configured provider's section is read with. */
  private def resolver: Result[ContextWindowResolver] =
    Llm4sConfig.modelRegistryService().map(new ContextWindowResolver(_))

  /** `value`, which the builder must have been given: `null` or blank is not given. */
  private def required(field: String, value: String): Result[String] =
    present(value).toRight(ValidationError.required(field))

  /** `value` when it says something: `null` and blank say nothing. */
  private def present(value: String): Option[String] = Option(value).map(_.trim).filter(_.nonEmpty)

  /**
   * The context window the caller set, if any, once each size it set is in range: a window of at least 1, a reserve of
   * at least 0, and, when it set both, a reserve less than the window.
   */
  private def counts(s: ClientSettings): Result[Option[Int]] = {
    val window  = Option(s.contextWindow).map(_.intValue)
    val reserve = Option(s.reserveCompletion).map(_.intValue)
    (window, reserve) match {
      case (Some(w), _) if w < 1 => invalid("contextWindow", s"must be at least 1, got $w")
      case (_, Some(r)) if r < 0 => invalid("reserveCompletion", s"must be at least 0, got $r")
      case _                     => Right(window)
    }
  }

  /** The reserve the caller set, if any, which must leave room for the conversation in `window`. */
  private def reserveWithin(s: ClientSettings, window: Int): Result[Option[Int]] =
    Option(s.reserveCompletion).map(_.intValue) match {
      case Some(r) if r >= window =>
        invalid("reserveCompletion", s"the reply's reserve, $r, must be less than the context window, $window")
      case reserve => Right(reserve)
    }

  /**
   * The context window and reply reserve: what the builder was given, else what the provider's factory chose for the
   * model. A window set alone keeps a quarter of itself for the reply, up to the provider's reserve, as an
   * OpenAI-compatible section's `contextWindow` does; a reserve set must leave room for the conversation.
   */
  private def sizes(s: ClientSettings, defaultWindow: Int, defaultReserve: Int): Result[(Int, Int)] =
    for {
      window <- counts(s)
      w = window.getOrElse(defaultWindow)
      reserve <- reserveWithin(s, w)
    } yield (w, reserve.getOrElse(if (window.isDefined) math.min(defaultReserve, w / 4) else defaultReserve))

  private def invalid(field: String, reason: String): Result[Nothing] = Left(ValidationError.invalid(field, reason))

  /** The timeouts the builder was given, each more than zero; unset ones keep the provider's default. */
  private def timeouts(s: ClientSettings): Result[ProviderTimeouts] =
    for {
      request <- positive("requestTimeout", s.requestTimeout)
      stream  <- positive("streamTimeout", s.streamTimeout)
    } yield ProviderTimeouts(request, stream)

  /** The longest duration a `FiniteDuration` holds: `Long.MaxValue` nanoseconds, about 292 years. */
  private val Longest: Duration = Duration.ofNanos(Long.MaxValue)

  /** `value`, if set, which must be more than zero. */
  private[javaapi] def positive(field: String, value: Duration): Result[Option[FiniteDuration]] =
    Option(value) match {
      case Some(d) if d.isNegative || d.isZero => invalid(field, s"must be more than zero, got $d")
      case Some(d) if d.compareTo(Longest) > 0 => invalid(field, s"must be at most $Longest, got $d")
      case other                               => Right(other.map(_.toScala))
    }

  /** `value`, which must be set and may be zero. */
  private[javaapi] def notNegative(field: String, value: Duration): Result[FiniteDuration] =
    Option(value) match {
      case None                                => Left(ValidationError.required(field))
      case Some(d) if d.isNegative             => invalid(field, s"must not be negative, got $d")
      case Some(d) if d.compareTo(Longest) > 0 => invalid(field, s"must be at most $Longest, got $d")
      case Some(d)                             => Right(d.toScala)
    }

  /** `value`, which must be at least 1. */
  private[javaapi] def atLeastOne(field: String, value: Int): Result[Int] =
    if (value >= 1) Right(value) else invalid(field, s"must be at least 1, got $value")
}
