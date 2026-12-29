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
 * Texts go to `<baseUrl>/v1/embeddings` in calls of at most 64 texts and 32,000 characters, one after the other; the
 * first call that fails fails the request. The base URL and the API key are read as for Mistral chat: the API root, one
 * that already ends in `/v1` included, and `MISTRAL_API_KEY`. Mistral embeds a query and a document alike, so a
 * request's [[org.llm4s.llmconnect.model.InputPurpose]] is not sent.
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

  // Mistral refuses a call with too many texts or too many tokens, and documents neither limit. So both of these are
  // careful: 32,000 characters are 16,000 tokens at two characters a token
  private val MaxTexts      = 64
  private val MaxCharacters = 32000L

  /** `texts`, in order, as the calls that send them. A text over the limit goes alone. */
  private def inCalls(texts: Seq[String]): Vector[Vector[String]] =
    texts.foldLeft(Vector.empty[Vector[String]]) { (calls, text) =>
      calls.lastOption match {
        case Some(last) if last.size < MaxTexts && last.map(_.length.toLong).sum + text.length <= MaxCharacters =>
          calls.init :+ (last :+ text)
        case _ => calls :+ Vector(text)
      }
    }

  /** What one call answered: a vector for each of its texts, and the tokens it used when the API says so. */
  final private case class Answer(vectors: Seq[Seq[Double]], usage: Option[EmbeddingUsage])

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
          val model = request.model.name.asString
          inCalls(request.input)
            .foldLeft[Result[Vector[Answer]]](Right(Vector.empty)) { (done, texts) =>
              done.flatMap(answers => call(model, texts).map(answers :+ _))
            }
            .map { answers =>
              EmbeddingResponse(
                embeddings = answers.flatMap(_.vectors),
                metadata = Map("provider" -> id.asString, "model" -> model, "count" -> request.input.size.toString),
                usage = totalUsage(answers)
              )
            }
        }

      /** The tokens of all calls; `None` when one of them did not say, since the sum would be too small. */
      private def totalUsage(answers: Seq[Answer]): Option[EmbeddingUsage] = {
        val usages = answers.flatMap(_.usage)
        Option.when(usages.nonEmpty && usages.size == answers.size)(
          EmbeddingUsage(promptTokens = usages.map(_.promptTokens).sum, totalTokens = usages.map(_.totalTokens).sum)
        )
      }

      private def call(model: String, texts: Seq[String]): Result[Answer] = {
        logger.debug(s"POST ${Redaction.url(url)} model=$model inputs=${texts.size}")
        for {
          // Asked per call, so a key read from a rotated apiKeyFile is sent from the next one on (#2478).
          key      <- cfg.currentApiKey()
          response <- send(model, texts, key.fold("")(_.reveal))
          answer   <- read(texts.size, response)
        } yield answer
      }

      private def send(model: String, texts: Seq[String], key: String): Result[HttpResponse] =
        httpClient
          .post(
            url,
            Map("Authorization" -> s"Bearer $key", "Content-Type" -> "application/json"),
            Obj("model" -> model, "input" -> Arr.from(texts)).render(),
            timeout = cfg.timeouts.requestOr(2.minutes)
          )
          .left
          .map {
            // a provider that cannot be reached, or does not answer in time, keeps the client's typed error (#1781)
            case typed @ (_: CancelledError | _: NetworkError | _: TimeoutError) => typed
            case other => EmbeddingError(None, s"HTTP request failed: ${other.message}", id)
          }

      private def read(texts: Int, response: HttpResponse): Result[Answer] =
        response.statusCode match {
          case 200 =>
            Try(parse(texts, response.body)).toEither.left.map { failure =>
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

      private def parse(texts: Int, body: String): Answer = {
        val json = ujson.read(body)
        val usage = Try(
          EmbeddingUsage(
            promptTokens = json("usage")("prompt_tokens").num.toInt,
            totalTokens = json("usage")("total_tokens").num.toInt
          )
        ).toOption
        Answer(EmbeddingVectors.aligned(json("data").arr.toSeq, texts), usage)
      }
    }
}
