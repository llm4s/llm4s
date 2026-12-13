package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.annotation.Stable
import org.llm4s.syntax.toLLMError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.BaseLifecycleLLMClient
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.config.VertexAIConfig
import org.llm4s.llmconnect.model._
import org.llm4s.model.{ AdjustmentLog, ModelRegistryService, TransformationResult, UnmappedOptions }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * [[LLMClient]] implementation for Google Cloud Vertex AI.
 *
 * Calls the Vertex AI REST API (`aiplatform.googleapis.com`) using the same
 * Gemini-compatible JSON format as [[GeminiClient]], but with:
 *  - A region-scoped endpoint: `https://{location}-aiplatform.googleapis.com/v1/projects/{project}/...`
 *  - OAuth2 bearer-token auth via [[VertexAIAuthProvider]] (ADC) instead of an API-key query param.
 *
 * == Authentication ==
 *
 * Tokens are obtained and cached by [[VertexAIAuthProvider]], which supports
 * `authorized_user` refresh-token credentials (from `gcloud auth application-default login`),
 * `service_account` JWT credentials, and the GCE/GKE metadata server (Workload Identity).
 * Set `GOOGLE_ACCESS_TOKEN` as an escape hatch for testing.
 *
 * == Message format ==
 *
 * Identical to [[GeminiClient]]:
 *  - Roles are `"user"` and `"model"`.
 *  - System messages go into `systemInstruction`.
 *  - Tool results are sent as `functionResponse` parts keyed by function name.
 *  - Synthetic UUIDs are generated for tool-call IDs (Vertex AI does not return them).
 *
 * @param config         [[org.llm4s.llmconnect.config.VertexAIConfig VertexAIConfig]] with project, location, model, and credential path.
 * @param metrics        Receives per-call latency and token-usage events.
 * @param exchangeLogging Controls whether raw request/response bodies are recorded.
 * @param httpClient     HTTP client (injectable for testing).
 *
 * Build one with the companion's factory, or let `LLMConnect.getClient` build it from a named section: the
 * constructor is not public, so that an option can be added without breaking a caller, and the class is final.
 */
@Stable
final class VertexAIClient private[provider] (
  config: VertexAIConfig,
  protected val metrics: org.llm4s.metrics.MetricsCollector = org.llm4s.metrics.MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled,
  httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  // A configured baseUrl receives the OAuth2 token: only over TLS, or plain http to a loopback host (#3134), for a
  // config built by hand as for one VertexAIProvider loaded.
  config.baseUrl.foreach(url =>
    org.llm4s.llmconnect.auth.TokenExchange
      .requireSecureUrl(url.asUrl, "baseUrl", "the Vertex AI access token")
      .left
      .foreach(error => throw new IllegalArgumentException(error.message))
  )

  // The injected client, or one routed by the config's proxy and TLS settings when none was given.
  private[provider] val http: Llm4sHttpClient = Llm4sHttpClient.resolve(httpClient, config.network)

  private val logger = LoggerFactory.getLogger(getClass)

  /** How long a non-streaming call may take: the section's `timeouts.request`, else VertexAIClient.DefaultRequestTimeout. */
  private[provider] def requestTimeout: FiniteDuration =
    config.timeouts.requestOr(VertexAIClient.DefaultRequestTimeout)

  /** How long a streamed call may take: the section's `timeouts.stream`, else VertexAIClient.DefaultStreamTimeout. */
  private[provider] def streamTimeout: FiniteDuration = config.timeouts.streamOr(VertexAIClient.DefaultStreamTimeout)

  private val authProvider = new VertexAIAuthProvider(
    config.credentialFilePath,
    http,
    wellKnownCredentialPath = config.wellKnownCredentialPath
  )

  protected def clientDescription: String = s"Vertex AI client for model ${config.model}"
  protected def provider: ProviderId      = ProviderId("vertexai")
  private def providerName: String        = provider.asString
  protected def modelName: ModelName      = config.model

  // thought signatures are replayed only to the provider and model id they were produced by (see ReplayOrigin)
  private val replayOrigin = ReplayOrigin(providerName, config.model.asString)

  // the references Vertex AI takes: Cloud Storage objects
  private val fileUri = GeminiParts.vertexFileUri

  // what the transformer dropped, and what `reasoning` and `thinking` were sent as (see GeminiThinking), goes
  // on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(providerName)

  // the model's registry capabilities, looked up once: the registry is a static snapshot
  private lazy val capabilities = registryService.lookup(config.model).toOption.map(_.capabilities)

  /** The `Authorization` header for `token`, and `x-goog-user-project` when user credentials name a quota project. */
  private def authHeaders(token: String): Map[String, String] =
    Map("Authorization" -> s"Bearer $token") ++ authProvider.quotaProject.map("x-goog-user-project" -> _)

  /**
   * Sends a request with the current token. A token refused with a 401 is dropped and the request sent once more
   * with a fresh one (#3126), so a token revoked before its expiry fails one attempt, not every call until then.
   * The outer `Left` is a token that could not be had, the inner one the request's own failure.
   *
   * @param status  the response's HTTP status
   * @param discard releases a refused response before the retry
   */
  private def sendWithToken[R](send: Map[String, String] => Result[R])(
    status: R => Int,
    discard: R => Unit
  ): Result[Result[R]] =
    authProvider.getAccessToken().map { token =>
      send(authHeaders(token)).flatMap {
        case refused if status(refused) == 401 =>
          authProvider.invalidate(token)
          authProvider.getAccessToken() match {
            case Right(fresh) =>
              discard(refused)
              send(authHeaders(fresh))
            case Left(_) => Right(refused) // no fresh token: the 401 stands
          }
        case response => Right(response)
      }
    }

  private def modelUrl(suffix: String): String = {
    val base = config.effectiveBaseUrl
    s"$base/projects/${config.projectId}/locations/${config.location}/publishers/google/models/${config.model}:$suffix"
  }

  override def complete(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    TransformationResult
      .transform(
        config.model,
        options,
        conversation.messages,
        org.llm4s.model.RequestTransformer.default(registryService),
        dropUnsupported = true
      )
      // a part Gemini cannot take fails the request here, before anything is sent
      .flatMap(transformed =>
        GeminiParts
          .check(provider, transformed.messages, fileUri)
          .map(_ => transformed)
      )
      .flatMap { transformed =>
        val thinkingPlan = GeminiThinking.plan(config.model.asString, transformed.options, capabilities)
        val (tierHeaders, tierAdjustments) = GeminiServiceTier.vertex(transformed.options)
        val adjustments = transformed.adjustments ++ thinkingPlan.adjustments ++
          UnmappedOptions.promptCacheAutomatic("Vertex AI", transformed.options) ++ tierAdjustments ++
          UnmappedOptions.penalties(GeminiUnsent.Penalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        val transformedConversation = conversation.withMessages(transformed.messages)
        val requestBody = buildRequestBody(transformedConversation, transformed.options, thinkingPlan.thinkingConfig)
        val requestText = requestBody.render()
        val url         = modelUrl("generateContent")

        logger.debug(s"[VertexAI] Sending request to $url")
        // a plain slf4j logger builds the message first: redact only for a line that is logged (#2631)
        if (logger.isDebugEnabled)
          // the body is redacted as the JSON value it is (layer B1, #1965), then rendered and cut
          logger.debug(
            s"[VertexAI] Request body: ${org.llm4s.util.Redaction
                .truncateForLog(org.llm4s.util.Redaction.redact(requestBody).render(), 1000)}"
          )

        for {
          sent <- sendWithToken(auth =>
            http
              .post(url, Map("Content-Type" -> "application/json") ++ auth ++ tierHeaders, requestText, requestTimeout)
          )(_.statusCode, _ => ())
          attempt <- sent match {
            case Left(error) =>
              recordExchange(startedAt, requestText, None, Left(error))
              Left(error)
            case Right(response) =>
              val result = Try {
                if (response.statusCode >= 200 && response.statusCode < 300)
                  GeminiReply
                    .parseCompletionResponse(provider, config.model, "Vertex AI", response.body)
                    .map(c =>
                      c.withMessage(
                        ThinkingReplay.bindOrigin(replayOrigin, c.message)
                      ).withAdjustments(adjustments)
                    )
                else handleErrorResponse(response.statusCode, response.body, response.headers)
              }.toEither.left.map(e => e.toLLMError).flatten
              recordExchange(startedAt, requestText, Some(response.body), result)
              result
          }
        } yield attempt
      }
  }

  override def streamComplete(conversation: Conversation, options: CompletionOptions = CompletionOptions())(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    TransformationResult
      .transform(
        config.model,
        options,
        conversation.messages,
        org.llm4s.model.RequestTransformer.default(registryService),
        dropUnsupported = true
      )
      // a part Gemini cannot take fails the request here, before anything is sent
      .flatMap(transformed =>
        GeminiParts
          .check(provider, transformed.messages, fileUri)
          .map(_ => transformed)
      )
      .flatMap { transformed =>
        val thinkingPlan = GeminiThinking.plan(config.model.asString, transformed.options, capabilities)
        val (tierHeaders, tierAdjustments) = GeminiServiceTier.vertex(transformed.options)
        val adjustments = transformed.adjustments ++ thinkingPlan.adjustments ++
          UnmappedOptions.promptCacheAutomatic("Vertex AI", transformed.options) ++ tierAdjustments ++
          UnmappedOptions.penalties(GeminiUnsent.Penalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        val transformedConversation = conversation.withMessages(transformed.messages)
        val requestBody = buildRequestBody(transformedConversation, transformed.options, thinkingPlan.thinkingConfig)
        val requestText = requestBody.render()
        val url         = s"${modelUrl("streamGenerateContent")}?alt=sse"

        logger.debug(s"[VertexAI] Starting stream to $url")

        for {
          sent <- sendWithToken(auth =>
            http.postStream(
              url,
              Map("Content-Type" -> "application/json") ++ auth ++ tierHeaders,
              requestText,
              streamTimeout
            )
          )(_.statusCode, response => Try(response.body.close()): Unit)
          result <- sent match {
            case Left(error) =>
              recordExchange(startedAt, requestText, None, Left(error))
              Left(error)
            case Right(response) if response.statusCode < 200 || response.statusCode >= 300 =>
              val err =
                Using(response.body)(in => new String(in.readAllBytes(), StandardCharsets.UTF_8)).getOrElse("")
              val errorResult = handleErrorResponse(response.statusCode, err, response.headers)
              recordExchange(startedAt, requestText, Some(err), errorResult)
              errorResult
            case Right(response) =>
              val (result, raw) = GeminiReply.readStream(
                provider,
                config.model,
                "Vertex AI",
                "VertexAI",
                logger,
                response.body,
                url,
                url,
                streamTimeout,
                onChunk
              )(c => c.withMessage(ThinkingReplay.bindOrigin(replayOrigin, c.message)).withAdjustments(adjustments))
              recordExchange(startedAt, requestText, Option.when(result.isRight || raw.nonEmpty)(raw), result)
              result
          }
        } yield result
      }
  }

  override def contextWindow: Int     = config.contextWindow
  override def reserveCompletion: Int = config.reserveCompletion

  /**
   * Gets the configured publisher model, `GET <base>/publishers/google/models/<model>` (Vertex AI's
   * `publishers.models.get`), with the OAuth2 token a completion carries. `Right(())` means credentials were found
   * and exchanged, the regional endpoint answered, took the token and has the model. A refused token is an
   * `AuthenticationError` and an unknown model a `ServiceError` 404. The project is not checked: the request names
   * none, so a project the credentials may not call is found only by a completion.
   */
  override def validate(): Result[Unit] = validateNotClosed.flatMap { _ =>
    sendWithToken(auth =>
      http.get(
        s"${config.effectiveBaseUrl}/publishers/google/models/${config.model}",
        auth,
        timeout = requestTimeout.min(VertexAIClient.ValidationTimeout)
      )
    )(_.statusCode, _ => ()).flatMap { sent =>
      sent
        .flatMap { response =>
          if (response.statusCode >= 200 && response.statusCode < 300) Right(())
          else handleErrorResponse(response.statusCode, response.body, response.headers)
        }
    }
  }

  private def buildRequestBody(
    conversation: Conversation,
    options: CompletionOptions,
    thinkingConfig: Option[ujson.Obj]
  ): ujson.Value = {
    // Thought signatures are sent back only to the provider and model that produced them; unlike
    // Anthropic's prefix rule, Google wants them PRESERVED when earlier history is pruned or edited
    // (Gemini 3 answers 400 for a missing function-call signature), so the binding is origin-only
    // and a foreign or re-modelled signature is dropped here (see ThinkingReplay.bindOrigin)
    val messages = ThinkingReplay.replayableOrigin(replayOrigin, conversation.messages)
    // the system instruction and contents, shared with the other client (GeminiWire)
    val encoded = GeminiWire.encode(provider, messages, fileUri)

    // the sampling options are sent only when the caller set them: unset, the model's own defaults apply
    val generationConfig = ujson.Obj()
    options.temperature.foreach(t => generationConfig("temperature") = t)
    options.topP.foreach(p => generationConfig("topP") = p)
    options.maxTokens.foreach(mt => generationConfig("maxOutputTokens") = mt)
    thinkingConfig.foreach(tc => generationConfig("thinkingConfig") = tc)

    options.responseFormat.foreach {
      case ResponseFormat.Json =>
        generationConfig("responseMimeType") = "application/json"
      case js: ResponseFormat.JsonSchema =>
        generationConfig("responseMimeType") = "application/json"
        generationConfig("responseSchema") = js.schema
    }

    val request = ujson.Obj("contents" -> ujson.Arr.from(encoded.contents), "generationConfig" -> generationConfig)

    encoded.systemInstruction.foreach(instruction => request("systemInstruction") = instruction)

    // Function declarations, and the Google Search grounding tool when the section enables it
    val functions = Option.when(options.tools.nonEmpty)(
      ujson.Obj("functionDeclarations" -> ujson.Arr(options.tools.map(convertToolToVertexFormat): _*))
    )
    val search = Option.when(config.googleSearch)(ujson.Obj("googleSearch" -> ujson.Obj()))
    val tools  = functions.toSeq ++ search
    if (tools.nonEmpty) request("tools") = ujson.Arr(tools: _*)

    request
  }

  private[provider] def convertToolToVertexFormat(tool: ToolFunction[_]): ujson.Value = {
    val schema = ujson.read(tool.schema.toJsonSchema(false).render())
    schema.obj.remove("strict")
    schema.obj.remove("additionalProperties")
    stripAdditionalProperties(schema)
    ujson.Obj("name" -> tool.name, "description" -> tool.description, "parameters" -> schema)
  }

  private[provider] def stripAdditionalProperties(json: ujson.Value): Unit = GeminiReply.stripAdditionalProperties(json)

  private def handleErrorResponse(
    statusCode: Int,
    body: String,
    headers: Map[String, Seq[String]]
  ): Result[Nothing] = {
    logger.error(s"[VertexAI] Error response: $statusCode")
    Left(
      HttpErrorMapper.naming(HttpErrorMapper.toError(statusCode, body, provider, headers), config.model.asString)
    )
  }

  private def recordExchange(
    startedAt: Instant,
    requestBody: String,
    responseBody: Option[String],
    result: Result[?]
  ): Unit =
    ProviderExchangeRecorder.record(
      exchangeLogging,
      ProviderExchangeCall(
        provider = provider,
        startedAt = startedAt,
        requestBody = requestBody,
        model = Some(config.model),
        responseBody = responseBody
      ),
      result
    )

  // A client the caller supplied is the caller's to close (#2341).
  override protected def releaseResources(): Unit = Llm4sHttpClient.closeIfOwned(httpClient, http)
}

object VertexAIClient {

  /** The timeout of a non-streaming call when the section sets no `timeouts.request`: two minutes. */
  val DefaultRequestTimeout: FiniteDuration = 120.seconds

  /** The timeout of a streamed call when the section sets no `timeouts.stream`: ten minutes. */
  val DefaultStreamTimeout: FiniteDuration = 10.minutes

  /** The longest `validate()` waits for its one request: ten seconds. */
  val ValidationTimeout: FiniteDuration = 10.seconds
  import org.llm4s.syntax.toResult

  /**
   * A [[VertexAIClient]] for `config`, or why one cannot be built: a config its provider refuses, or anything the
   * client's construction fails on, is a `Left`, never an exception.
   * `options.httpClient`, when set, carries every request and stays the caller's to close.
   *
   * @param config  the provider's configuration.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   */
  def apply(config: VertexAIConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[VertexAIClient] =
    Try(
      new VertexAIClient(
        config,
        options.metrics,
        options.exchangeLogging,
        Llm4sHttpClient.suppliedOrFromConfig(options.httpClient)
      )
    ).toResult
}
