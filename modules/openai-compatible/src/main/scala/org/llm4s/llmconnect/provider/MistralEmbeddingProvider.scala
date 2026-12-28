package org.llm4s.llmconnect.provider

import org.llm4s.annotation.Experimental
import org.llm4s.config.OpenAICompatibleConfigKeys
import org.llm4s.error.{ CancelledError, EmbeddingError, NetworkError, RateLimitError, TimeoutError }
import org.llm4s.http.{ HttpClientOptions, HttpHeaders, HttpResponse, Llm4sHttpClient }
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, MistralConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage }
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor }
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.llm4s.util.Redaction
import org.slf4j.LoggerFactory
import ujson.{ Arr, Obj }

import java.time.Clock
import scala.concurrent.duration.*
import scala.util.Try

/**
 * Embeddings from the Mistral AI API: `mistral-embed` for text and `codestral-embed` for code
 * ([[https://github.com/llm4s/llm4s/issues/4498 #4498]]).
 *
 * All texts of a request go in one call to `<baseUrl>/v1/embeddings`. The base URL and the API key are read as for
 * Mistral chat: the API root, one that already ends in `/v1` included, and `MISTRAL_API_KEY`. Mistral embeds a query
 * and a document alike, so a request's [[org.llm4s.llmconnect.model.InputPurpose]] is not sent.
 *
 * Registered by [[Llm4sOpenAICompatibleModule]]. Experimental, as Mistral chat is.
 */
@Experimental
object MistralEmbeddingProvider extends EmbeddingProviderDescriptor {

  val id: ProviderId = MistralProvider.id

  override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(
    requiresApiKey = true,
    defaultBaseUrl = Some(MistralConfig.DEFAULT_BASE_URL),
    // Bound to the shared llm4s.credentials.mistral.apiKey in this module's reference.conf.
    apiKeyEnv = Seq(OpenAICompatibleConfigKeys.MISTRAL_API_KEY)
  )

  /** The sizes the models use by themselves; the client does not send `output_dimension`, which `codestral-embed` takes. */
  override val modelDimensions: Map[ModelName, Int] = Map(
    ModelName("mistral-embed")        -> 1024,
    ModelName("codestral-embed")      -> 1536,
    ModelName("codestral-embed-2505") -> 1536
  )

  /**
   * Builds the provider for the SPI; see [[fromConfig]] for the direct route. Requests go through the caller's
   * HTTP client when `EmbeddingClientOptions` supplied one, else through one built from the config's proxy and
   * TLS settings.
   */
  def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
    Right(create(config, context.httpClient.getOrElse(Llm4sHttpClient.create(HttpClientOptions(config.network)))))

  /** Creates an [[EmbeddingProvider]] backed by Mistral using the given configuration. */
  def fromConfig(cfg: EmbeddingProviderConfig): EmbeddingProvider =
    create(cfg, Llm4sHttpClient.create(HttpClientOptions(cfg.network)))

  private def create(cfg: EmbeddingProviderConfig, httpClient: Llm4sHttpClient): EmbeddingProvider =
    new EmbeddingProvider {
      private val logger = LoggerFactory.getLogger(MistralEmbeddingProvider.getClass)
      private val url    = OpenAICompatibleUrls.endpoint(MistralConfig.apiBaseUrl(cfg.baseUrl), "/embeddings")

      override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        CancelledError.attempt("mistral.embed") {
          logger.debug(s"POST ${Redaction.url(url)} model=${request.model.name.asString} inputs=${request.input.size}")
          for {
            // Asked per request, so a key read from a rotated apiKeyFile is sent from the next call on (#2478).
            key      <- cfg.currentApiKey()
            response <- send(request, key.fold("")(_.reveal))
            reply    <- read(request, response)
          } yield reply
        }

      private def send(request: EmbeddingRequest, key: String): Result[HttpResponse] =
        httpClient
          .post(
            url,
            Map("Authorization" -> s"Bearer $key", "Content-Type" -> "application/json"),
            Obj("model" -> request.model.name.asString, "input" -> Arr.from(request.input)).render(),
            timeout = cfg.timeouts.requestOr(2.minutes)
          )
          .left
          .map {
            // a provider that cannot be reached, or does not answer in time, keeps the client's typed error (#1781)
            case typed @ (_: CancelledError | _: NetworkError | _: TimeoutError) => typed
            case other => EmbeddingError(None, s"HTTP request failed: ${other.message}", id)
          }

      private def read(request: EmbeddingRequest, response: HttpResponse): Result[EmbeddingResponse] =
        response.statusCode match {
          case 200 =>
            Try(parse(request, response.body)).toEither.left.map { failure =>
              logger.error(s"Parse error: ${failure.getMessage}")
              EmbeddingError(None, s"Parsing error: ${failure.getMessage}", id)
            }
          case 429 =>
            logger.warn(s"Rate limit (429): ${Redaction.safeBody(response.body)}")
            val delay = HttpHeaders.retryAfter(response.headers, Clock.systemUTC())
            Left(delay.map(RateLimitError(id, _)).getOrElse(RateLimitError(id)))
          case status =>
            val body = Redaction.safeBody(response.body)
            logger.error(s"HTTP error $status: $body")
            Left(EmbeddingError(Some(status.toString), body, id))
        }

      private def parse(request: EmbeddingRequest, body: String): EmbeddingResponse = {
        val json  = ujson.read(body)
        val count = request.input.size
        val usage = Try(
          EmbeddingUsage(
            promptTokens = json("usage")("prompt_tokens").num.toInt,
            totalTokens = json("usage")("total_tokens").num.toInt
          )
        ).toOption
        EmbeddingResponse(
          embeddings = EmbeddingVectors.aligned(json("data").arr.toSeq, count),
          metadata = Map("provider" -> id.asString, "model" -> request.model.name.asString, "count" -> count.toString),
          usage = usage
        )
      }
    }
}
