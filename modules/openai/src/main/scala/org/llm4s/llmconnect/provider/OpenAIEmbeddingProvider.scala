package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.annotation.Stable
import org.llm4s.config.OpenAIConfigKeys
import org.llm4s.error.{ CancelledError, NetworkError, TimeoutError }
import org.llm4s.http.{ HttpClientOptions, HttpHeaders, HttpResponse, Llm4sHttpClient }
import org.llm4s.llmconnect.auth.{ AccessTokenProvider, CachingAccessTokenProvider }
import org.llm4s.security.{ Secret, TokenGenerations }
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, ProviderConfig }
import org.llm4s.llmconnect.spi.{
  EmbeddingBuildContext,
  EmbeddingConfigContext,
  EmbeddingConfigSpec,
  EmbeddingProviderDescriptor,
  EmbeddingProviderSection,
  ProviderConfigKey
}
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.llmconnect.model._
import org.llm4s.error.{ ConfigurationError, EmbeddingError, RateLimitError }
import org.llm4s.util.Redaction
import org.slf4j.LoggerFactory
import ujson.{ Arr, Obj, read }

import java.net.URI
import scala.concurrent.duration.DurationInt
import scala.util.Try

/**
 * OpenAI embedding provider implementation.
 *
 * Provides text embeddings using OpenAI's embedding API (text-embedding-3-small,
 * text-embedding-3-large, text-embedding-ada-002). Supports batch embedding of
 * multiple texts in a single request.
 *
 * == Supported Models ==
 *  - `text-embedding-3-small` - Efficient, lower cost (recommended)
 *  - `text-embedding-3-large` - Higher quality, higher cost
 *  - `text-embedding-ada-002` - Legacy model
 *
 * == Token Usage ==
 * The response includes token usage information when available from the API.
 *
 * OpenAI's entry in the embedding half of the provider SPI.
 *
 * The object that builds the provider is also its [[org.llm4s.llmconnect.spi.EmbeddingProviderDescriptor]],
 * so there is one place per provider rather than a descriptor shadowing a factory.
 *
 * @see [[EmbeddingProvider]] for the provider interface
 * @see [[org.llm4s.llmconnect.config.EmbeddingProviderConfig]] for configuration
 */
@Stable
object OpenAIEmbeddingProvider extends EmbeddingProviderDescriptor {

  val id: ProviderId = ProviderId("openai")

  /** The key for the path under `baseUrl` that embedding requests go to, when it is not OpenAI's (#4295). */
  private val PathKey = "path"

  /**
   * The key is `llm4s.embeddings.openai.apiKey` when that is set, and otherwise OpenAI's
   * shared `llm4s.credentials.openai.apiKey`, which this module's `reference.conf` binds to
   * `OPENAI_API_KEY` - the same key the OpenAI chat sections use, so one variable serves both.
   */
  override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(
    requiresApiKey = true,
    defaultBaseUrl = Some(BaseUrl("https://api.openai.com/v1")),
    apiKeyEnv = Seq(OpenAIConfigKeys.OPENAI_API_KEY),
    extras = Seq(
      ProviderConfigKey.optional(PathKey, "the path under baseUrl that embedding requests go to, e.g. /embeddings")
    )
  )

  override val modelDimensions: Map[ModelName, Int] = Map(
    ModelName("text-embedding-3-small") -> 1536,
    ModelName("text-embedding-3-large") -> 3072,
    ModelName("text-embedding-ada-002") -> 1536
  )

  /**
   * The embeddings endpoint for a base URL.
   *
   * The default base URL, like the chat providers', is the versioned API root
   * (`https://api.openai.com/v1`), so a base URL ending in `/v1` gets `/embeddings`. One without it
   * (`https://api.openai.com`, a proxy root) gets `/v1/embeddings`, as before; appending that to the
   * default produced `/v1/v1/embeddings`. A configured `path` is used as it is, with no `/v1` added.
   */
  private[provider] def embeddingsUrl(baseUrl: String, path: Option[String] = None): String = {
    val root = baseUrl.trim.stripSuffix("/")
    path.map(_.trim).filter(_.nonEmpty) match {
      case Some(own)                    => s"$root/${own.stripPrefix("/")}"
      case None if root.endsWith("/v1") => s"$root/embeddings"
      case None                         => s"$root/v1/embeddings"
    }
  }

  /** The default config, once the section's `path` is known to be one: a full URL or an invalid path is refused. */
  override def buildConfig(
    section: EmbeddingProviderSection,
    context: EmbeddingConfigContext
  ): Result[EmbeddingProviderConfig] =
    if (
      section
        .extra(PathKey)
        .forall(path => Try(new URI(path)).toOption.exists(uri => !uri.isAbsolute && uri.getRawFragment == null))
    )
      super.buildConfig(section, context)
    else
      Left(
        ConfigurationError(
          s"${EmbeddingConfigSpec.fieldPath(id, PathKey)} must be a valid path under baseUrl, e.g. /embeddings, not a full URL and without a #fragment"
        )
      )

  /** Builds the provider for the SPI; see [[fromConfig]] for the direct route. */
  def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
    requireApiKey(config.apiKey).map(_ => provider(config, apiKeyOf(config), None, context.httpClient))

  /** A blank `apiKey` would be sent as an empty bearer token: a `ConfigurationError` instead. */
  private def requireApiKey(key: Option[Secret]): Result[Secret] =
    ProviderConfig.nonEmpty("OpenAI embeddings", "apiKey", key.fold("")(_.reveal)).map(_ => key.getOrElse(Secret("")))

  /**
   * Creates an OpenAI embedding provider from configuration.
   *
   * @param cfg embedding provider configuration with API key and base URL
   * @return configured EmbeddingProvider instance
   */
  def fromConfig(cfg: EmbeddingProviderConfig): EmbeddingProvider =
    provider(cfg, apiKeyOf(cfg), None, None)

  // Asked per request, so a key read from a rotated apiKeyFile is sent from the next call on (#2478).
  private def apiKeyOf(cfg: EmbeddingProviderConfig): () => Result[String] =
    () => cfg.currentApiKey().flatMap(requireApiKey).map(_.reveal)

  /**
   * An embedding provider that authenticates with bearer tokens from `tokenProvider` rather than an API key
   * (#2274): Azure OpenAI with Microsoft Entra ID, whose `baseUrl` is the resource's unified v1 API -
   * `https://<resource>.openai.azure.com/openai/v1` - and whose model is the embedding deployment's name.
   * `cfg.apiKey` is not used. `AzureEntraId.defaultCredential()` in `llm4s-azure-identity` gives a
   * provider that caches the token and refreshes it before it expires; a token the service rejects with a
   * 401 is reported to `tokenProvider`, and the request is sent once more with a new one. A second 401 is
   * reported too and returned as the error.
   */
  def fromConfig(cfg: EmbeddingProviderConfig, tokenProvider: AccessTokenProvider): EmbeddingProvider = {
    val tokens = new RefreshedTokens(tokenProvider)
    provider(cfg, () => tokens.current(), Some(tokens), None)
  }

  /** The tokens of `source`, which may be the caller's own code: each is registered here, before it is sent. */
  final private class RefreshedTokens(source: AccessTokenProvider) {
    private val generations = new TokenGenerations

    def current(): Result[String] =
      CachingAccessTokenProvider.guarded(source.current()).map { token =>
        generations.rotate(token.reveal)
        token.reveal
      }

    /** Reports a token the service refused. */
    def rejected(token: String): Unit = Try(source.invalidate(Secret.unregistered(token))): Unit

    /** Keeps `token` registered while `use` runs, however many newer requests rotate past it meanwhile. */
    def holding[A](token: String)(use: => A): A = generations.holding(token)(use)
  }

  /**
   * The provider; `bearer` gives the token for each request, and `refreshed` is there when `bearer` can fetch a new
   * one. Requests go through `supplied`, the caller's HTTP client, when there is one.
   */
  private def provider(
    cfg: EmbeddingProviderConfig,
    bearer: () => Result[String],
    refreshed: Option[RefreshedTokens],
    supplied: Option[Llm4sHttpClient]
  ): EmbeddingProvider = new EmbeddingProvider {
    private val httpClient = supplied.getOrElse(Llm4sHttpClient.create(HttpClientOptions(cfg.network)))
    private val logger     = LoggerFactory.getLogger(getClass)

    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = CancelledError.attempt("openai.embed") {
      val model = request.model.name.asString
      val input = request.input
      val payload = Obj(
        "input" -> Arr.from(input),
        "model" -> model
      )

      val url = embeddingsUrl(cfg.baseUrl.asUrl, cfg.extra(PathKey))
      logger.debug(s"[OpenAIEmbeddingProvider] POST ${Redaction.url(url)} model=$model inputs=${input.size}")

      // The client never throws: a timeout, I/O failure or interruption (flag restored) is a Left.
      // A cancellation (design section 4.4), a network failure and a timeout pass through as they are; any other
      // failure is an EmbeddingError.
      def send(token: String): Result[HttpResponse] =
        httpClient
          .post(
            url,
            Map("Authorization" -> s"Bearer $token", "Content-Type" -> "application/json"),
            payload.render(),
            timeout = cfg.timeouts.requestOr(2.minutes)
          )
          .left
          .map {
            // a provider that cannot be reached, or does not answer in time, keeps the client's typed error (#1781)
            case typed @ (_: CancelledError | _: NetworkError | _: TimeoutError) => typed
            case e =>
              EmbeddingError(
                code = None,
                message = s"HTTP request failed: ${e.message}",
                provider = ProviderId("openai")
              )
          }

      def reply(response: HttpResponse): Result[EmbeddingResponse] =
        response.statusCode match {
          case 200 =>
            Try {
              val json     = read(response.body)
              val vectors  = EmbeddingVectors.aligned(json("data").arr.toSeq, input.size)
              val metadata = Map("provider" -> "openai", "model" -> model, "count" -> input.size.toString)

              // Extract token usage if available
              val usage = json.obj.get("usage").flatMap { usageJson =>
                Try {
                  val promptTokens = usageJson("prompt_tokens").num.toInt
                  val totalTokens  = usageJson("total_tokens").num.toInt
                  EmbeddingUsage(promptTokens = promptTokens, totalTokens = totalTokens)
                }.toOption
              }

              EmbeddingResponse(embeddings = vectors, metadata = metadata, usage = usage)
            }.toEither.left
              .map { ex =>
                logger.error(s"[OpenAIEmbeddingProvider] Parse error: ${ex.getMessage}")
                EmbeddingError(
                  code = None,
                  message = s"Parsing error: ${ex.getMessage}",
                  provider = ProviderId("openai")
                )
              }
          case 429 =>
            logger.warn(s"[OpenAIEmbeddingProvider] Rate limit (429): ${Redaction.safeBody(response.body)}")
            val delay = HttpHeaders.retryAfter(response.headers, java.time.Clock.systemUTC())
            Left(delay.map(RateLimitError(id, _)).getOrElse(RateLimitError(id)))
          case status =>
            val body = Redaction.safeBody(response.body)
            logger.error(s"[OpenAIEmbeddingProvider] HTTP error: $body")
            Left(EmbeddingError(code = Some(status.toString), message = body, provider = ProviderId("openai")))
        }

      // A blank key would be sent as `Authorization: Bearer `: `bearer` refuses it before any request. A token the
      // service refused is reported each time, so that the next call does not send the second one again. A token is
      // held until the reply, the one to the second request included, has been scrubbed and logged.
      def attempt(retry: Boolean): Result[EmbeddingResponse] =
        bearer().flatMap { token =>
          def exchange(): Result[EmbeddingResponse] =
            send(token).flatMap { response =>
              val unauthorized = response.statusCode == 401
              if (unauthorized) refreshed.foreach(_.rejected(token))
              if (unauthorized && retry) attempt(retry = false) else reply(response)
            }
          refreshed.fold(exchange())(_.holding(token)(exchange()))
        }

      attempt(retry = refreshed.isDefined)
    }
  }
}
