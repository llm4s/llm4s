package org.llm4s.reranker

import org.llm4s.security.Secret
import org.llm4s.error.CancelledError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import ujson.{ Arr, Obj, read }

import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.util.Try

/**
 * Cohere Rerank API implementation.
 *
 * Calls POST https://api.cohere.com/v1/rerank with:
 * - model: reranking model name (e.g., "rerank-english-v3.0")
 * - query: search query
 * - documents: array of document strings
 * - top_n: number of results to return
 * - return_documents: whether to include document text
 *
 * @see https://docs.cohere.com/reference/rerank
 */
class CohereReranker(config: RerankProviderConfig, timeout: FiniteDuration) extends Reranker {

  /** A reranker with the default two-minute request timeout. */
  def this(config: RerankProviderConfig) = this(config, CohereReranker.DefaultTimeout)

  private val httpClient = Llm4sHttpClient.create()
  private val logger     = LoggerFactory.getLogger(getClass)

  /** Closes the HTTP client this reranker built (#3008). */
  override def close(): Unit = httpClient.close()

  override def rerank(request: RerankRequest): Result[RerankResponse] =
    // no request for nothing to rank: an empty candidate list, or no result asked for, is an empty answer (#3008)
    if (request.documents.isEmpty || request.topK.exists(_ <= 0)) Right(RerankResponse(results = Seq.empty))
    else rerankNonEmpty(request)

  private def rerankNonEmpty(request: RerankRequest): Result[RerankResponse] = CancelledError.attempt("cohere.rerank") {
    val topN = request.topK.getOrElse(request.documents.size)

    val payload = Obj(
      "model"            -> config.model,
      "query"            -> request.query,
      "documents"        -> Arr.from(request.documents),
      "top_n"            -> topN,
      "return_documents" -> request.returnDocuments
    )

    // a base URL with a trailing slash is not `//v1/rerank` (#3008)
    val url = s"${config.baseUrl.stripSuffix("/")}/v1/rerank"

    logger.debug(s"[CohereReranker] POST $url model=${config.model} docs=${request.documents.size} topN=$topN")

    // Asked per request, so a key read from a rotated apiKeyFile is sent from the next call on (#2478).
    def headers(key: String) = Map("Authorization" -> s"Bearer $key", "Content-Type" -> "application/json")

    // The client never throws: a timeout, I/O failure or interruption (flag restored) is a Left.
    // A cancellation passes through as it is (design section 4.4); any other failure is a RerankError.
    val respEither: Result[org.llm4s.http.HttpResponse] =
      config.currentApiKey().flatMap { key =>
        httpClient
          .post(url, headers(key.reveal), payload.render(), timeout = timeout)
          .left
          .map {
            case cancelled: CancelledError => cancelled
            case e => RerankError(code = None, message = s"HTTP request failed: ${e.message}", provider = "cohere")
          }
      }

    respEither.flatMap { response =>
      response.statusCode match {
        case 200 =>
          Try {
            val json = read(response.body)
            val results = json("results").arr.map { r =>
              val index = r("index").num.toInt
              val score = r("relevance_score").num
              val document = if (request.returnDocuments) {
                r("document")("text").str
              } else {
                request.documents(index)
              }
              RerankResult(index = index, score = score, document = document)
            }.toSeq

            val metadata = Map(
              "provider"  -> "cohere",
              "model"     -> config.model,
              "doc_count" -> request.documents.size.toString,
              "top_n"     -> topN.toString
            )

            RerankResponse(results = results, metadata = metadata)
          }.toEither.left
            .map { ex =>
              logger.error(s"[CohereReranker] Parse error: ${ex.getMessage}")
              RerankError(
                code = None,
                message = s"Parsing error: ${ex.getMessage}",
                provider = "cohere"
              )
            }
        case status =>
          // the typed error the status stands for, as every provider client maps it, so a 401 is an
          // AuthenticationError and a 429 a retryable RateLimitError with its Retry-After (#3008)
          logger.error(s"[CohereReranker] HTTP error $status: ${org.llm4s.util.Redaction.safeBody(response.body)}")
          Left(
            org.llm4s.llmconnect.provider.HttpErrorMapper.toError(
              status,
              response.body,
              org.llm4s.types.ProviderModelTypes.ProviderId("cohere"),
              response.headers
            )
          )
      }
    }
  }
}

object CohereReranker {

  /** Default Cohere API base URL */
  val DEFAULT_BASE_URL: String = "https://api.cohere.com"

  /** Default reranking model */
  val DEFAULT_MODEL: String = "rerank-english-v3.0"

  /** The request timeout of a reranker built without one: two minutes. */
  val DefaultTimeout: FiniteDuration = 2.minutes

  /**
   * Create a Cohere reranker from config.
   *
   * @param config Provider configuration
   * @return Cohere reranker instance
   */
  def apply(config: RerankProviderConfig): CohereReranker =
    new CohereReranker(config)

  /**
   * Create a Cohere reranker from individual parameters.
   *
   * @param apiKey Cohere API key
   * @param model Reranking model (default: rerank-english-v3.0)
   * @param baseUrl API base URL (default: https://api.cohere.com)
   * @return Cohere reranker instance
   */
  def apply(
    apiKey: String,
    model: String = DEFAULT_MODEL,
    baseUrl: String = DEFAULT_BASE_URL
  ): CohereReranker =
    new CohereReranker(RerankProviderConfig(baseUrl, Secret(apiKey), model))
}
