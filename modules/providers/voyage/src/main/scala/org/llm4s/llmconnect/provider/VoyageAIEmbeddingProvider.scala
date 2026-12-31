package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.config.VoyageConfigKeys
import org.llm4s.error.{ CancelledError, NetworkError, TimeoutError }
import org.llm4s.http.{ HttpClientOptions, HttpHeaders, HttpResponse => Llm4sHttpResponse, Llm4sHttpClient }
import org.llm4s.llmconnect.config.EmbeddingProviderConfig
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.llmconnect.model._
import org.llm4s.error.{ EmbeddingError, RateLimitError }
import org.llm4s.util.Redaction
import org.slf4j.LoggerFactory
import ujson.{ Arr, Obj }

import scala.concurrent.duration.*
import scala.util.Try

/**
 * Embedding provider implementation for the Voyage AI embedding API.
 *
 * Generates text embeddings by posting batched input to the Voyage AI
 * `<baseUrl>/embeddings` endpoint (the default base URL is `https://api.voyageai.com/v1`). Unlike Ollama, Voyage accepts multiple inputs
 * in a single request, so all texts are sent in one HTTP call.
 *
 * Requires a valid Voyage AI API key in the provider configuration.
 *
 * Voyage's entry in the embedding half of the provider SPI.
 *
 * Voyage is the case that shapes the SPI: it supplies embeddings and no chat
 * client at all, which is why [[org.llm4s.llmconnect.spi.EmbeddingProviderDescriptor]]
 * is a separate trait rather than a method on the chat descriptor.
 *
 * It lives in `llm4s-voyage` and is registered by [[Llm4sVoyageModule]]; it was built into
 * `llm4s-core` until [[https://github.com/llm4s/llm4s/issues/1132 #1132]], package unchanged.
 *
 * @see [[EmbeddingProvider]] for the common embedding interface
 */
object VoyageAIEmbeddingProvider extends EmbeddingProviderDescriptor {

  val id: ProviderId = ProviderId("voyage")

  override val aliases: Set[String] = Set("voyageai")

  override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(
    requiresApiKey = true,
    defaultBaseUrl = Some(BaseUrl("https://api.voyageai.com/v1")),
    // Bound to the shared llm4s.credentials.voyage.apiKey in this module's reference.conf.
    apiKeyEnv = Seq(VoyageConfigKeys.VOYAGE_API_KEY)
  )

  /**
   * Default output dimensions. Several of these models accept an
   * `output_dimension` request parameter; the client does not send one, so the
   * default is what it gets.
   */
  override val modelDimensions: Map[ModelName, Int] = Map(
    ModelName("voyage-2")         -> 1024,
    ModelName("voyage-3")         -> 1024,
    ModelName("voyage-3-lite")    -> 512,
    ModelName("voyage-3-large")   -> 1024,
    ModelName("voyage-3.5")       -> 1024,
    ModelName("voyage-3.5-lite")  -> 1024,
    ModelName("voyage-code-2")    -> 1536,
    ModelName("voyage-code-3")    -> 1024,
    ModelName("voyage-finance-2") -> 1024,
    ModelName("voyage-law-2")     -> 1024,
    ModelName("voyage-context-3") -> 1024
  )

  /**
   * The `input_type` Voyage is sent for a request's purpose. Voyage's models are trained to embed a query and a
   * document differently, and prepend a different prompt for each, so the request says which it is.
   */
  private[provider] def inputTypeFor(purpose: InputPurpose): String = purpose match {
    case InputPurpose.Document => "document"
    case InputPurpose.Query    => "query"
  }

  /**
   * Builds the provider for the SPI; see [[fromConfig]] for the direct route. Requests go through the caller's
   * HTTP client when `EmbeddingClientOptions` supplied one, else through one built from the config's proxy and
   * TLS settings.
   */
  def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
    Right(create(config, context.httpClient.getOrElse(Llm4sHttpClient.create(HttpClientOptions(config.network)))))

  /** Creates an [[EmbeddingProvider]] backed by Voyage AI using the given configuration. */
  def fromConfig(cfg: EmbeddingProviderConfig): EmbeddingProvider =
    create(cfg, Llm4sHttpClient.create(HttpClientOptions(cfg.network)))

  private[provider] def forTest(cfg: EmbeddingProviderConfig, httpClient: Llm4sHttpClient): EmbeddingProvider =
    create(cfg, httpClient)

  private def create(cfg: EmbeddingProviderConfig, httpClient: Llm4sHttpClient): EmbeddingProvider =
    new EmbeddingProvider {
      private val logger = LoggerFactory.getLogger(getClass)

      override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        CancelledError.attempt("voyage.embed") {
          val model = request.model.name.asString
          val input = request.input
          val payload = Obj(
            "input"      -> Arr.from(input),
            "model"      -> model,
            "input_type" -> inputTypeFor(request.purpose)
          )

          val url = s"${cfg.baseUrl.asUrl.stripSuffix("/")}/embeddings"
          logger.debug(s"[VoyageAIEmbeddingProvider] POST $url model=$model inputs=${input.size}")

          // Asked per request, so a key read from a rotated apiKeyFile is sent from the next call on (#2478).
          def headers(key: String) = Map(
            "Authorization" -> s"Bearer $key",
            "Content-Type"  -> "application/json"
          )

          // A cancellation is not a failed request: it passes through, as the contract in
          // docs/design/typed-agent-runtime-design.md section 4.4 requires.
          val respEither: Result[Llm4sHttpResponse] =
            cfg
              .currentApiKey()
              .flatMap(key =>
                httpClient
                  .post(
                    url,
                    headers(key.fold("")(_.reveal)),
                    payload.render(),
                    timeout = cfg.timeouts.requestOr(120.seconds)
                  )
                  .left
                  .map {
                    // a provider that cannot be reached, or does not answer in time, keeps the client's typed error (#1781)
                    case typed @ (_: CancelledError | _: NetworkError | _: TimeoutError) => typed
                    case err =>
                      EmbeddingError(
                        code = None,
                        message = s"HTTP request failed: ${err.message}",
                        provider = ProviderId("voyage")
                      )
                  }
              )

          respEither.flatMap { response =>
            response.statusCode match {
              case 200 =>
                Try {
                  val json    = ujson.read(response.body)
                  val vectors = EmbeddingVectors.aligned(json("data").arr.toSeq, input.size)
                  val usage = for {
                    usageObj    <- json.obj.get("usage").flatMap(_.objOpt)
                    totalTokens <- usageObj.get("total_tokens").flatMap(_.numOpt).map(_.toInt)
                  } yield EmbeddingUsage(promptTokens = totalTokens, totalTokens = totalTokens)
                  val metadata =
                    Map("provider" -> "voyage", "model" -> model, "count" -> input.size.toString)
                  EmbeddingResponse(embeddings = vectors, metadata = metadata, usage = usage)
                }.toEither.left
                  .map { ex =>
                    logger.error(s"[VoyageAIEmbeddingProvider] Parse error: ${ex.getMessage}")
                    EmbeddingError(
                      code = None,
                      message = s"Parsing error: ${ex.getMessage}",
                      provider = ProviderId("voyage")
                    )
                  }
              case 429 =>
                logger.warn(s"[VoyageAIEmbeddingProvider] Rate limit (429): ${Redaction.safeBody(response.body)}")
                val delay = HttpHeaders.retryAfter(response.headers, java.time.Clock.systemUTC())
                Left(delay.map(RateLimitError(id, _)).getOrElse(RateLimitError(id)))
              case status =>
                val body = Redaction.safeBody(response.body)
                logger.error(s"[VoyageAIEmbeddingProvider] HTTP error: $body")
                Left(EmbeddingError(code = Some(status.toString), message = body, provider = ProviderId("voyage")))
            }
          }
        }
    }
}
