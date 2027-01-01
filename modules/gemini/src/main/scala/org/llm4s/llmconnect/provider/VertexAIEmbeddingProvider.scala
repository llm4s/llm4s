package org.llm4s.llmconnect.provider

import org.llm4s.annotation.Experimental
import org.llm4s.config.VertexAIAdcConfigLoader
import org.llm4s.error.{ CancelledError, ConfigurationError, EmbeddingError, NetworkError, TimeoutError }
import org.llm4s.http.{ HttpClientOptions, HttpResponse => Llm4sHttpResponse, Llm4sHttpClient }
import org.llm4s.llmconnect.auth.TokenExchange
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, VertexAIConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage, InputPurpose }
import org.llm4s.llmconnect.spi.{
  EmbeddingBuildContext,
  EmbeddingConfigContext,
  EmbeddingConfigSpec,
  EmbeddingProviderDescriptor,
  EmbeddingProviderSection,
  ProviderConfigKey
}
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import ujson.{ Arr, Obj }

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Paths }
import scala.concurrent.duration.*
import scala.util.Try

/**
 * The Vertex AI `task_type` sent on each entry of `instances` for the `:predict` text-embeddings API.
 *
 * Google's Vertex AI text embedding models embed queries and documents differently, so matching the task
 * to the caller's side of retrieval avoids degrading search quality. A request declares this with
 * [[org.llm4s.llmconnect.model.InputPurpose]], which maps onto [[VertexAITaskType.RetrievalDocument RetrievalDocument]] or [[VertexAITaskType.RetrievalQuery RetrievalQuery]].
 * For task types that [[org.llm4s.llmconnect.model.InputPurpose]] cannot express, pass an explicit
 * [[VertexAITaskType]] to [[VertexAIEmbeddingProvider.fromConfig]]; it takes precedence over the request purpose.
 *
 * Official task type reference:
 * [[https://cloud.google.com/vertex-ai/generative-ai/docs/embeddings/task-types]]
 *
 * @param wireName the value sent as `task_type` inside each instance object
 */
@Experimental
enum VertexAITaskType(val wireName: String):
  /** A document to index in a retrieval corpus; pair with [[RetrievalQuery]] at search time. */
  case RetrievalDocument extends VertexAITaskType("RETRIEVAL_DOCUMENT")

  /** A search query run against documents indexed as [[RetrievalDocument]]. */
  case RetrievalQuery extends VertexAITaskType("RETRIEVAL_QUERY")

  /** Symmetric semantic similarity between texts of the same kind. */
  case SemanticSimilarity extends VertexAITaskType("SEMANTIC_SIMILARITY")

  /** Input for a text classification model. */
  case Classification extends VertexAITaskType("CLASSIFICATION")

  /** Input for clustering similar texts. */
  case Clustering extends VertexAITaskType("CLUSTERING")

  /** A question in a question-answering retrieval workflow. */
  case QuestionAnswering extends VertexAITaskType("QUESTION_ANSWERING")

  /** A statement evaluated in a fact-verification workflow. */
  case FactVerification extends VertexAITaskType("FACT_VERIFICATION")

  /** A natural-language query searching source code indexed as [[RetrievalDocument]]. */
  case CodeRetrievalQuery extends VertexAITaskType("CODE_RETRIEVAL_QUERY")

@Experimental
object VertexAITaskType:
  /** Default task type when none is specified: [[RetrievalDocument]]. */
  val default: VertexAITaskType = RetrievalDocument

  /** Maps a request's [[org.llm4s.llmconnect.model.InputPurpose]] onto Vertex AI's retrieval task types. */
  def forPurpose(purpose: InputPurpose): VertexAITaskType = purpose match
    case InputPurpose.Document => RetrievalDocument
    case InputPurpose.Query    => RetrievalQuery

/**
 * Embedding provider for Google Cloud Vertex AI text embeddings via the `:predict` REST endpoint:
 * `POST <baseUrl>/projects/<project>/locations/<location>/publishers/google/models/<model>:predict`.
 *
 * Authentication reuses [[VertexAIAuthProvider]] (OAuth2 via Application Default Credentials, or a
 * service-account / `authorized_user` JSON credential file path supplied in `apiKey`). There is no
 * `llm4s.credentials.vertexai` API key binding. Access tokens are never logged. A token rejected
 * with HTTP 401 is invalidated and the request retried once with a fresh token, matching [[VertexAIClient]].
 *
 * Batching follows Vertex AI's documented online prediction limits:
 *  - `gemini-embedding-*` models (such as `gemini-embedding-001`; Google does not document a higher batch limit
 *    for `gemini-embedding-2`) are sent 1 input text per request.
 *  - Other text embedding models (e.g. `text-embedding-005`, `text-multilingual-embedding-002`) accept up
 *    to [[MaxTextsPerRequest]] (250) input texts per request.
 *  - Every request is also capped at [[MaxEstimatedTokensPerRequest]] (20,000) estimated input tokens, using
 *    each text's UTF-8 byte length as a conservative upper bound (since llm4s has no Vertex tokenizer).
 *
 * Larger inputs are split into sequential requests, results are concatenated in input order, and token
 * usage is summed from `predictions[].embeddings.statistics.token_count`. If any prediction omits
 * `statistics.token_count`, `EmbeddingResponse.usage` is left `None` rather than fabricated (for example
 * from `metadata.billableCharacterCount`). Vertex AI truncates individual inputs at 2,048 tokens and reports
 * `statistics.truncated`; a warning is logged (without the input text) when `true`.
 *
 * Official API reference:
 * [[https://cloud.google.com/vertex-ai/generative-ai/docs/embeddings/get-text-embeddings]]
 *
 * @see [[VertexAIProvider]] for Vertex AI chat configuration conventions
 */
@Experimental
object VertexAIEmbeddingProvider extends EmbeddingProviderDescriptor {

  val id: ProviderId = ProviderId("vertexai")

  override val aliases: Set[String] = Set("vertex")

  /** The config extra key naming the GCP project ID (shared constant with [[VertexAIProvider]]). */
  val ProjectKey: String = VertexAIProvider.ProjectKey

  /** The config extra key naming the GCP region (shared constant with [[VertexAIProvider]]). */
  val LocationKey: String = VertexAIProvider.LocationKey

  /** Optional config extra key sent as `parameters.outputDimensionality` when configured. */
  val OutputDimensionalityKey: String = "outputDimensionality"

  /** Google's current unified multilingual text embedding model on Vertex AI. */
  val DefaultModel: ModelName = ModelName("gemini-embedding-001")

  /** Maximum input texts per online `:predict` request for multi-instance models such as `text-embedding-005`. */
  val MaxTextsPerRequest: Int = 250

  /**
   * Vertex AI's maximum combined input tokens per `:predict` request. Since llm4s has no Vertex tokenizer,
   * [[batchInputs]] estimates each text's tokens conservatively using its UTF-8 byte length.
   */
  val MaxEstimatedTokensPerRequest: Int = 20000

  /** Default request timeout, matching [[VertexAIClient.DefaultRequestTimeout]]. */
  val DefaultTimeout: FiniteDuration = 120.seconds

  override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(
    requiresApiKey = false,
    defaultBaseUrl = None,
    defaultModel = Some(DefaultModel),
    apiKeyEnv = Seq.empty,
    extras = Seq(
      ProviderConfigKey.required(
        ProjectKey,
        "the GCP project ID that owns your Vertex AI resources"
      ),
      ProviderConfigKey.optional(
        LocationKey,
        s"the GCP region that serves the model (default ${VertexAIConfig.DEFAULT_LOCATION})",
        default = Some(VertexAIConfig.DEFAULT_LOCATION)
      ),
      ProviderConfigKey.optional(
        OutputDimensionalityKey,
        "optional output vector size sent as parameters.outputDimensionality"
      )
    )
  )

  /** Native output dimensions for current Vertex AI text embedding models. */
  override val modelDimensions: Map[ModelName, Int] = Map(
    ModelName("gemini-embedding-001")            -> 3072,
    ModelName("text-embedding-005")              -> 768,
    ModelName("text-multilingual-embedding-002") -> 768
  )

  /**
   * Maximum number of texts accepted in one `:predict` request for `model`.
   *
   * Per Google Cloud docs, `gemini-embedding-001` allows only 1 input text per online prediction request on
   * Vertex AI, and `gemini-embedding-2` has no documented multi-text limit, so every `gemini-embedding-*`
   * model is sent 1 text per request. Other models (e.g. `text-embedding-005`, `text-multilingual-embedding-002`)
   * accept up to [[MaxTextsPerRequest]] (250).
   */
  private[provider] def batchSizeFor(model: String): Int =
    if (model.startsWith("gemini-embedding-")) 1 else MaxTextsPerRequest

  /**
   * Splits `texts` into sequential request batches respecting both [[batchSizeFor]] and
   * [[MaxEstimatedTokensPerRequest]] (using UTF-8 byte length as an upper bound for token count).
   * A single text that exceeds [[MaxEstimatedTokensPerRequest]] is sent alone in its own batch.
   */
  private[provider] def batchInputs(texts: Seq[String], model: String): Vector[Seq[String]] = {
    val maxTexts = batchSizeFor(model)
    val batches  = Vector.newBuilder[Seq[String]]
    var current  = Vector.empty[String]
    var tokens   = 0L
    texts.foreach { text =>
      val cost = text.getBytes(StandardCharsets.UTF_8).length.toLong
      if (current.nonEmpty && (current.size >= maxTexts || tokens + cost > MaxEstimatedTokensPerRequest)) {
        batches += current
        current = Vector.empty
        tokens = 0L
      }
      current :+= text
      tokens += cost
    }
    if (current.nonEmpty) batches += current
    batches.result()
  }

  /**
   * Regional Vertex AI REST base URL: `https://aiplatform.googleapis.com/v1` for `global`, else
   * `https://<location>-aiplatform.googleapis.com/v1` (same rule as [[VertexAIConfig.computedBaseUrl]]).
   */
  private[provider] def computedBaseUrl(location: String): String =
    if (location.trim.equalsIgnoreCase("global")) "https://aiplatform.googleapis.com/v1"
    else s"https://${location.trim}-aiplatform.googleapis.com/v1"

  /** Resolves and validates `llm4s.embeddings.vertexai` into an [[org.llm4s.llmconnect.config.EmbeddingProviderConfig]]. */
  override def buildConfig(
    section: EmbeddingProviderSection,
    context: EmbeddingConfigContext
  ): Result[EmbeddingProviderConfig] =
    for {
      model     <- EmbeddingConfigSpec.resolveModel(id, context.modelOverride, configSpec)
      projectId <- requireProject(section.extras)
      location = resolveLocation(section.extras)
      outputDim <- parseOutputDimensionality(section.extras)
      baseUrl   <- resolveBaseUrl(section.baseUrl, location)
      extras = Map(ProjectKey -> projectId, LocationKey -> location) ++
        outputDim.map(d => OutputDimensionalityKey -> d.toString)
    } yield EmbeddingProviderConfig(
      providerId = id,
      baseUrl = baseUrl,
      model = model,
      apiKey = section.apiKey,
      timeouts = section.timeouts,
      extras = extras
    )

  /** Builds the provider for the SPI using `context.httpClient` when provided (without closing it). */
  override def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
    for {
      wellKnown <- VertexAIAdcConfigLoader.load()
      http = context.httpClient.getOrElse(Llm4sHttpClient.create(HttpClientOptions(config.network)))
      provider <- create(config, None, http, wellKnownCredentialPath = Some(wellKnown))
    } yield provider

  /** Creates a Vertex AI embedding provider whose `task_type` follows each request's [[org.llm4s.llmconnect.model.InputPurpose]]. */
  def fromConfig(cfg: EmbeddingProviderConfig): Result[EmbeddingProvider] =
    VertexAIAdcConfigLoader.load().flatMap { wellKnown =>
      create(
        cfg,
        None,
        Llm4sHttpClient.create(HttpClientOptions(cfg.network)),
        wellKnownCredentialPath = Some(wellKnown)
      )
    }

  /**
   * Creates a Vertex AI embedding provider that sends `taskType` with every request, overriding each
   * request's [[org.llm4s.llmconnect.model.InputPurpose]].
   */
  def fromConfig(cfg: EmbeddingProviderConfig, taskType: VertexAITaskType): Result[EmbeddingProvider] =
    VertexAIAdcConfigLoader.load().flatMap { wellKnown =>
      create(
        cfg,
        Some(taskType),
        Llm4sHttpClient.create(HttpClientOptions(cfg.network)),
        wellKnownCredentialPath = Some(wellKnown)
      )
    }

  private[provider] def forTest(
    cfg: EmbeddingProviderConfig,
    httpClient: Llm4sHttpClient,
    taskType: Option[VertexAITaskType] = None,
    envReader: String => Option[String] = _ => None,
    fileReader: String => Result[String] = path =>
      Try(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)).toEither.left.map { ex =>
        ConfigurationError(s"Failed to read credential file '$path': ${ex.getMessage}")
      },
    wellKnownCredentialPath: Option[String] = None
  ): Result[EmbeddingProvider] =
    create(cfg, taskType, httpClient, Some(envReader), fileReader, wellKnownCredentialPath)

  private val logger = LoggerFactory.getLogger(getClass)

  final private case class Batch(vectors: Seq[Vector[Double]], tokenCounts: Seq[Option[Int]])

  private def sectionPath: String = EmbeddingConfigSpec.sectionPath(id)

  private def requireProject(extras: Map[String, String]): Result[String] =
    extras
      .get(ProjectKey)
      .map(_.trim)
      .filter(_.nonEmpty)
      .toRight(
        ConfigurationError(
          s"Missing Vertex AI embeddings GCP project: set $sectionPath.$ProjectKey"
        )
      )

  private def resolveLocation(extras: Map[String, String]): String =
    extras
      .get(LocationKey)
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(VertexAIConfig.DEFAULT_LOCATION)

  private def parseOutputDimensionality(extras: Map[String, String]): Result[Option[Int]] =
    extras.get(OutputDimensionalityKey).map(_.trim).filter(_.nonEmpty) match {
      case None => Right(None)
      case Some(raw) =>
        Try(raw.toInt).toOption.filter(_ > 0) match {
          case Some(dim) => Right(Some(dim))
          case None =>
            Left(
              ConfigurationError(
                s"Invalid $sectionPath.$OutputDimensionalityKey '$raw': expected a positive integer"
              )
            )
        }
    }

  private def resolveBaseUrl(overrideUrl: Option[BaseUrl], location: String): Result[BaseUrl] =
    overrideUrl match {
      case None => Right(BaseUrl(computedBaseUrl(location)))
      case Some(url) =>
        TokenExchange
          .requireSecureUrl(url.asUrl, "baseUrl", "the Vertex AI access token")
          .map(_ => BaseUrl(url.asUrl.stripSuffix("/")))
    }

  private def parseBatch(body: String, expected: Int, model: String): Batch = {
    val json        = ujson.read(body)
    val predictions = json("predictions").arr
    if (predictions.size != expected)
      throw new IllegalStateException(
        s"expected $expected embeddings for $expected inputs but received ${predictions.size}"
      )
    val parsed = predictions.zipWithIndex.map { case (pred, idx) =>
      val emb    = pred("embeddings").obj
      val values = emb.getOrElse("values", throw new IllegalStateException("prediction has no embeddings.values")).arr
      val vector = values.map(_.num).toVector
      val stats  = emb.get("statistics").flatMap(_.objOpt)
      if (stats.flatMap(_.get("truncated")).flatMap(_.boolOpt).contains(true))
        logger.warn(
          s"[VertexAIEmbeddingProvider] Input ${idx + 1} of $expected was truncated by Vertex AI " +
            s"for model=$model (2,048-token input limit)"
        )
      // Vertex AI returns token counts per prediction under embeddings.statistics.token_count.
      // Protobuf JSON may serialize numeric fields as int or float; read safely via numOpt.
      val tokenCount = stats
        .flatMap(_.get("token_count"))
        .flatMap(_.numOpt)
        .map(_.toInt)
      (vector, tokenCount)
    }.toSeq
    Batch(parsed.map(_._1), parsed.map(_._2))
  }

  private def create(
    cfg: EmbeddingProviderConfig,
    explicitTaskType: Option[VertexAITaskType],
    httpClient: Llm4sHttpClient,
    envReader: Option[String => Option[String]] = None,
    fileReader: String => Result[String] = path =>
      Try(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)).toEither.left.map { ex =>
        ConfigurationError(s"Failed to read credential file '$path': ${ex.getMessage}")
      },
    wellKnownCredentialPath: Option[String]
  ): Result[EmbeddingProvider] =
    for {
      projectId <- requireProject(cfg.extras)
      location = resolveLocation(cfg.extras)
      outputDim <- parseOutputDimensionality(cfg.extras)
      _         <- TokenExchange.requireSecureUrl(cfg.baseUrl.asUrl, "baseUrl", "the Vertex AI access token")
    } yield {
      val baseUrl = cfg.baseUrl.asUrl.stripSuffix("/")
      val authProvider = envReader match {
        case Some(reader) =>
          new VertexAIAuthProvider(
            credentialFilePath = cfg.apiKey.map(_.reveal),
            httpClient = httpClient,
            envReader = reader,
            fileReader = fileReader,
            wellKnownCredentialPath = wellKnownCredentialPath
          )
        case None =>
          new VertexAIAuthProvider(
            credentialFilePath = cfg.apiKey.map(_.reveal),
            httpClient = httpClient,
            fileReader = fileReader,
            wellKnownCredentialPath = wellKnownCredentialPath
          )
      }

      new EmbeddingProvider {
        private def authHeaders(token: String): Map[String, String] =
          Map("Authorization" -> s"Bearer $token") ++ authProvider.quotaProject.map("x-goog-user-project" -> _)

        /**
         * Sends one request with a cached OAuth2 token; on HTTP 401, invalidates that token and retries once
         * with a fresh one (matching [[VertexAIClient]]).
         */
        private def postWithToken(url: String, body: String): Result[Llm4sHttpResponse] =
          authProvider.getAccessToken().flatMap { token =>
            def postOnce(tok: String): Result[Llm4sHttpResponse] =
              httpClient
                .post(
                  url,
                  Map("Content-Type" -> "application/json") ++ authHeaders(tok),
                  body,
                  timeout = cfg.timeouts.requestOr(DefaultTimeout)
                )
                .left
                .map {
                  case typed @ (_: CancelledError | _: NetworkError | _: TimeoutError) => typed
                  case err =>
                    EmbeddingError(
                      code = None,
                      message = s"HTTP request failed: ${err.message}",
                      provider = id
                    )
                }

            postOnce(token).flatMap {
              case refused if refused.statusCode == 401 =>
                authProvider.invalidate(token)
                authProvider.getAccessToken() match {
                  case Right(fresh) => postOnce(fresh)
                  case Left(_)      => Right(refused)
                }
              case response => Right(response)
            }
          }

        override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
          CancelledError.attempt("vertexai.embed")(embedBatches(request))

        private def embedBatches(request: EmbeddingRequest): Result[EmbeddingResponse] = {
          val model    = request.model.name.asString
          val input    = request.input
          val taskType = explicitTaskType.getOrElse(VertexAITaskType.forPurpose(request.purpose))
          val metadata = Map(
            "provider"  -> id.asString,
            "model"     -> model,
            "count"     -> input.size.toString,
            "task_type" -> taskType.wireName,
            "location"  -> location
          ) ++ outputDim.map(d => "output_dimensionality" -> d.toString)

          // Vertex AI rejects an empty `instances` array; return immediately without calling the API.
          if (input.isEmpty) Right(EmbeddingResponse(embeddings = Seq.empty, metadata = metadata))
          else {
            val url     = s"$baseUrl/projects/$projectId/locations/$location/publishers/google/models/$model:predict"
            val batches = batchInputs(input, model)
            batches
              .foldLeft[Result[Vector[Batch]]](Right(Vector.empty))((done, texts) =>
                done.flatMap(acc => sendBatch(url, model, texts, taskType).map(acc :+ _))
              )
              .map { done =>
                val allTokenCounts = done.flatMap(_.tokenCounts)
                // Record usage only when every prediction reported statistics.token_count.
                // Do not fabricate token counts from metadata.billableCharacterCount.
                val usage =
                  if (allTokenCounts.nonEmpty && allTokenCounts.forall(_.isDefined)) {
                    val tokens = allTokenCounts.flatten.sum
                    Some(EmbeddingUsage(promptTokens = tokens, totalTokens = tokens))
                  } else None
                EmbeddingResponse(
                  embeddings = done.flatMap(_.vectors),
                  metadata = metadata,
                  usage = usage
                )
              }
          }
        }

        private def sendBatch(
          url: String,
          model: String,
          texts: Seq[String],
          taskType: VertexAITaskType
        ): Result[Batch] = {
          val instances = texts.map(text => Obj("content" -> text, "task_type" -> taskType.wireName))
          val payload   = Obj("instances" -> Arr.from(instances))
          outputDim.foreach(dim => payload("parameters") = Obj("outputDimensionality" -> dim))

          logger.debug(
            s"[VertexAIEmbeddingProvider] POST $url model=$model task_type=${taskType.wireName} inputs=${texts.size}"
          )

          postWithToken(url, payload.render()).flatMap { response =>
            if (response.statusCode == 200)
              Try(parseBatch(response.body, texts.size, model)).toEither.left.map { ex =>
                logger.error(s"[VertexAIEmbeddingProvider] Parse error: ${ex.getMessage}")
                EmbeddingError(
                  code = None,
                  message = s"Parsing error: ${ex.getMessage}",
                  provider = id
                )
              }
            else {
              logger.error(s"[VertexAIEmbeddingProvider] Error response: ${response.statusCode}")
              Left(
                HttpErrorMapper.naming(
                  HttpErrorMapper.toError(response.statusCode, response.body, id, response.headers),
                  model
                )
              )
            }
          }
        }
      }
    }
}
