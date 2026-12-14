package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.annotation.Stable
import org.llm4s.util.Redaction
import org.llm4s.error.AuthenticationError
import org.llm4s.error.TroubleshootingLinks
import org.llm4s.syntax.toLLMError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.BaseLifecycleLLMClient
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.auth.CachingAccessTokenProvider
import org.llm4s.llmconnect.config.GeminiConfig
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.ProviderResultOps.*
import org.llm4s.model.{ AdjustmentLog, ModelRegistryService, TransformationResult, UnmappedOptions }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * [[LLMClient]] implementation for Google Gemini models.
 *
 * Calls the Google Generative AI REST API directly using
 * [[org.llm4s.http.Llm4sHttpClient]].
 *
 * == Message format ==
 *
 * Gemini uses a different conversation structure from OpenAI:
 *  - Roles are `"user"` and `"model"` (not `"user"` and `"assistant"`).
 *  - `SystemMessage` values are sent as a separate `systemInstruction`
 *    field, not inside the `contents` array.
 *  - Tool results (`ToolMessage`) are sent as `functionResponse` parts
 *    inside a `"user"` turn, keyed by function name (not tool-call ID).
 *    The function name is resolved from an in-request map built while
 *    processing the preceding `AssistantMessage`.
 *
 * == Tool call IDs ==
 *
 * The Gemini API does not return an ID with function-call responses.
 * This client generates a random UUID for each tool call so that the
 * llm4s `ToolCall` / `ToolMessage` pairing convention is preserved.
 * These IDs are synthetic and are not round-tripped to Gemini.
 *
 * == Authentication ==
 *
 * The API key is sent in the `x-goog-api-key` header on every request, never in the URL (#3134)
 * (Google's API requires this; it is not sent as a header). The full URL
 * is not logged; only the base URL and model are emitted at DEBUG level.
 *
 * == Schema sanitisation ==
 *
 * OpenAI-specific fields (`strict`, `additionalProperties`) are stripped
 * from tool schemas before sending, because Gemini's API rejects them.
 *
 * @param config  `GeminiConfig` with API key, model, and base URL.
 * @param metrics Receives per-call latency and token-usage events.
 *                Defaults to `MetricsCollector.noop`.
 *
 * Build one with the companion's factory, or let `LLMConnect.getClient` build it from a named section: the
 * constructor is not public, so that an option can be added without breaking a caller, and the class is final.
 */
@Stable
final class GeminiClient private[provider] (
  config: GeminiConfig,
  protected val metrics: org.llm4s.metrics.MetricsCollector = org.llm4s.metrics.MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled,
  httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  // The injected client, or one routed by the config's proxy and TLS settings when none was given.
  private[provider] val http: Llm4sHttpClient = Llm4sHttpClient.resolve(httpClient, config.network)

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * The key for the next request: asked of the config's `ApiKeyProvider` each time when it has one (a section's
   * `apiKeyFile`), so a rotated key is sent without rebuilding the client (#2477); otherwise `apiKey`. A provider
   * that throws fails the request with an `AuthenticationError` rather than escaping it.
   */
  private def requestKey(): Result[String] =
    config.apiKeyProvider.fold[Result[String]](Right(config.apiKey.reveal))(keys =>
      CachingAccessTokenProvider.guarded(keys.current()).map(_.asKey)
    )

  /** How long a non-streaming call may take: the section's `timeouts.request`, else GeminiClient.DefaultRequestTimeout. */
  private[provider] def requestTimeout: FiniteDuration = config.timeouts.requestOr(GeminiClient.DefaultRequestTimeout)

  /** How long a streamed call may take: the section's `timeouts.stream`, else GeminiClient.DefaultStreamTimeout. */
  private[provider] def streamTimeout: FiniteDuration = config.timeouts.streamOr(GeminiClient.DefaultStreamTimeout)

  // the model's path segment: a `models/` prefix is dropped, or the URL would read `models/models/...` (#3134)
  private val modelPath: String = config.model.asString.stripPrefix("models/")

  protected def clientDescription: String = s"Gemini client for model ${config.model}"
  protected def provider: ProviderId      = ProviderId("gemini")
  private def providerName: String        = provider.asString
  protected def modelName: ModelName      = config.model

  // thought signatures are replayed only to the provider and model id they were produced by (see ReplayOrigin)
  private val replayOrigin = ReplayOrigin(providerName, config.model.asString)

  // the references Gemini takes: web URLs and this provider's uploaded files
  private val fileUri = GeminiParts.geminiFileUri(provider, config.baseUrl.asUrl)

  // what the transformer dropped, and what `reasoning` and `thinking` were sent as (see GeminiThinking), goes
  // on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(providerName)

  // the model's registry capabilities, looked up once: the registry is a static snapshot
  private lazy val capabilities = registryService.lookup(config.model).toOption.map(_.capabilities)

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
      .flatMap(transformed => requestKey().map(transformed -> _))
      .flatMap { (transformed, key) =>
        val thinkingPlan = GeminiThinking.plan(config.model.asString, transformed.options, capabilities)
        val adjustments = transformed.adjustments ++ thinkingPlan.adjustments ++
          UnmappedOptions.promptCacheAutomatic("Gemini", transformed.options) ++
          GeminiServiceTier.gemini(transformed.options)._2 ++
          UnmappedOptions.penalties(GeminiUnsent.Penalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        val transformedConversation = conversation.withMessages(transformed.messages)
        val requestBody = buildRequestBody(transformedConversation, transformed.options, thinkingPlan.thinkingConfig)
        val requestText = requestBody.render()
        val url         = s"${config.baseUrl}/models/$modelPath:generateContent"

        logger.debug(s"[Gemini] Sending request to $url")
        // a plain slf4j logger builds the message first: redact only for a line that is logged (#2631)
        // the body is redacted as the JSON value it is (layer B1, #1965), then rendered and cut
        if (logger.isDebugEnabled)
          logger.debug(
            s"[Gemini] Request body: ${Redaction.truncateForLog(Redaction.redact(requestBody).render(), 1000)}"
          )

        val headers = Map("Content-Type" -> "application/json", GeminiClient.ApiKeyHeader -> key)

        http.post(url, headers, requestText, timeout = requestTimeout) match {
          case Left(error) =>
            recordingExchange(startedAt, requestText)(Left(error))(None)
          case Right(response) =>
            val result = Try {
              if (response.statusCode >= 200 && response.statusCode < 300)
                GeminiReply
                  .parseCompletionResponse(provider, config.model, "Gemini", response.body)
                  .map(c =>
                    c.withMessage(ThinkingReplay.bindOrigin(replayOrigin, c.message))
                      .withAdjustments(adjustments)
                      .withServedTier(GeminiServiceTier.served(response.headers).orElse(c.servedTier))
                  )
              else handleErrorResponse(response.statusCode, response.body, response.headers)
            }.toEither.left
              .map(e => e.toLLMError)
              .flatten
            recordingExchange(startedAt, requestText)(result)(Some(response.body))
        }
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
      .flatMap(transformed => requestKey().map(transformed -> _))
      .flatMap { (transformed, key) =>
        val thinkingPlan = GeminiThinking.plan(config.model.asString, transformed.options, capabilities)
        val adjustments = transformed.adjustments ++ thinkingPlan.adjustments ++
          UnmappedOptions.promptCacheAutomatic("Gemini", transformed.options) ++
          GeminiServiceTier.gemini(transformed.options)._2 ++
          UnmappedOptions.penalties(GeminiUnsent.Penalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        val transformedConversation = conversation.withMessages(transformed.messages)
        val requestBody = buildRequestBody(transformedConversation, transformed.options, thinkingPlan.thinkingConfig)
        val requestText = requestBody.render()
        val url         = s"${config.baseUrl}/models/$modelPath:streamGenerateContent?alt=sse"

        logger.debug(s"[Gemini] Starting stream to $url")

        val headers = Map("Content-Type" -> "application/json", GeminiClient.ApiKeyHeader -> key)

        http.postStream(url, headers, requestText, timeout = streamTimeout) match {
          case Left(error) =>
            recordingExchange(startedAt, requestText)(Left(error))(None)
          case Right(response) if response.statusCode < 200 || response.statusCode >= 300 =>
            val err = Using(response.body)(in => new String(in.readAllBytes(), StandardCharsets.UTF_8)).getOrElse("")
            recordingExchange(startedAt, requestText)(
              handleErrorResponse(response.statusCode, err, response.headers)
            )(Some(err))
          case Right(response) =>
            val (result, raw) = GeminiReply.readStream(
              provider,
              config.model,
              "Gemini",
              "Gemini",
              logger,
              response.body,
              url,
              s"${config.baseUrl}/models/$modelPath:streamGenerateContent",
              streamTimeout,
              onChunk
            )(c =>
              c.withMessage(ThinkingReplay.bindOrigin(replayOrigin, c.message))
                .withAdjustments(adjustments)
                .withServedTier(GeminiServiceTier.served(response.headers).orElse(c.servedTier))
            )
            recordingExchange(startedAt, requestText)(result)(
              successResponse = Some(raw),
              failureResponse = Option.when(raw.nonEmpty)(raw)
            )
        }
      }
  }

  override def contextWindow: Int = config.contextWindow

  override def reserveCompletion: Int = config.reserveCompletion

  /**
   * Asks for the configured model with `GET <baseUrl>/models/<model>` (the API's `models.get`), sending the key as
   * a completion does. `Right(())` means the endpoint answered, took the key and has the model. A refused key is an
   * `AuthenticationError` and an unknown model the `ServiceError` 404 a completion gets.
   */
  override def validate(): Result[Unit] = validateNotClosed.flatMap { _ =>
    requestKey().flatMap { key =>
      // the key goes in its header, as a completion's does
      http
        .get(
          s"${config.baseUrl}/models/$modelPath",
          headers = Map(GeminiClient.ApiKeyHeader -> key),
          timeout = requestTimeout.min(GeminiClient.ValidationTimeout)
        )
        .flatMap { response =>
          if (response.statusCode >= 200 && response.statusCode < 300) Right(())
          else handleErrorResponse(response.statusCode, response.body, response.headers)
        }
    }
  }

  /**
   * Builds the Gemini API request body from a conversation and options.
   *
   * The messages are encoded by [[GeminiWire.encode]], which [[VertexAIClient]] shares: every system message in
   * `systemInstruction`, and a run of tool results as one `user` content of `functionResponse` parts, each named
   * for the call it answers (Gemini's requirement).
   */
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

    // Build generation config
    // the sampling options are sent only when the caller set them: unset, Gemini's own defaults apply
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

    // Build request
    val request = ujson.Obj(
      "contents"         -> ujson.Arr.from(encoded.contents),
      "generationConfig" -> generationConfig
    )
    GeminiServiceTier.gemini(options)._1.foreach(tier => request("serviceTier") = tier)

    encoded.systemInstruction.foreach(instruction => request("systemInstruction") = instruction)

    // Function declarations, and the Google Search grounding tool when the section enables it
    val functions = Option.when(options.tools.nonEmpty)(
      ujson.Obj("functionDeclarations" -> ujson.Arr(options.tools.map(convertToolToGeminiFormat): _*))
    )
    val search = Option.when(config.googleSearch)(ujson.Obj("google_search" -> ujson.Obj()))
    val tools  = functions.toSeq ++ search
    if (tools.nonEmpty) request("tools") = ujson.Arr(tools: _*)

    request
  }

  /**
   * Convert a tool to Gemini's function declaration format.
   * Strips OpenAI-specific fields like 'strict' and 'additionalProperties' from the schema
   * to maintain compatibility with the Gemini API.
   */
  private[provider] def convertToolToGeminiFormat(tool: ToolFunction[_]): ujson.Value = {
    // Generate base JSON schema without strict mode
    val schema = ujson.read(tool.schema.toJsonSchema(false).render())

    // Fix: Explicitly remove OpenAI-only fields to meet Gemini's contract
    schema.obj.remove("strict")
    schema.obj.remove("additionalProperties")

    // Recursively remove additionalProperties from all nested objects
    stripAdditionalProperties(schema)

    ujson.Obj(
      "name"        -> tool.name,
      "description" -> tool.description,
      "parameters"  -> schema
    )
  }

  private[provider] def stripAdditionalProperties(json: ujson.Value): Unit = GeminiReply.stripAdditionalProperties(json)

  private def handleErrorResponse(
    statusCode: Int,
    body: String,
    headers: Map[String, Seq[String]]
  ): Result[Nothing] = {
    logger.error(s"[Gemini] Error response: $statusCode")
    val details = HttpErrorMapper.extractErrorDetails(body, statusCode, provider)
    if statusCode == 400 && isInvalidApiKey(body, details) then
      Left(TroubleshootingLinks.annotate(AuthenticationError(provider, details).withHttpStatus(statusCode)))
    else
      Left(
        HttpErrorMapper.naming(HttpErrorMapper.toError(statusCode, body, provider, headers), config.model.asString)
      )
  }

  /**
   * Whether a 400 refuses the API key: its `google.rpc.ErrorInfo` reason is `API_KEY_INVALID` (what an expired key
   * gets too, with "API key expired" as the message, #3132), or, for a body without details, its message says so.
   */
  private def isInvalidApiKey(body: String, details: String): Boolean = {
    val normalized = details.toLowerCase(java.util.Locale.ROOT)
    HttpErrorMapper.googleErrorReasons(body).contains("API_KEY_INVALID") ||
    normalized.contains("api key not valid") ||
    normalized.contains("invalid api key")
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

  /**
   * Records the exchange and returns `result` unchanged, for call sites where
   * success and failure share the same response body (the full HTTP response
   * text is already available before the status check).
   */
  private def recordingExchange(
    startedAt: Instant,
    requestBody: String
  )(result: Result[Completion])(responseBody: => Option[String]): Result[Completion] =
    result
      .tapRight(c => recordExchange(startedAt, requestBody, responseBody, Right(c)))
      .tapLeft(e => recordExchange(startedAt, requestBody, responseBody, Left(e)))

  /**
   * Records the exchange and returns `result` unchanged, for call sites where
   * the response body differs between outcomes - streaming only accumulates a
   * body worth recording once at least one chunk has arrived.
   */
  private def recordingExchange(
    startedAt: Instant,
    requestBody: String
  )(
    result: Result[Completion]
  )(successResponse: => Option[String], failureResponse: => Option[String]): Result[Completion] =
    result
      .tapRight(c => recordExchange(startedAt, requestBody, successResponse, Right(c)))
      .tapLeft(e => recordExchange(startedAt, requestBody, failureResponse, Left(e)))

  // A client the caller supplied is the caller's to close (#2341).
  override protected def releaseResources(): Unit = Llm4sHttpClient.closeIfOwned(httpClient, http)
}

object GeminiClient {

  /** The header the API key goes in, as Google's SDKs and `GeminiModelLister` send it: never the URL (#3134). */
  private[provider] val ApiKeyHeader: String = "x-goog-api-key"

  /** The timeout of a non-streaming call when the section sets no `timeouts.request`: two minutes. */
  val DefaultRequestTimeout: FiniteDuration = 120.seconds

  /** The longest `validate()` waits for its one request: ten seconds. */
  val ValidationTimeout: FiniteDuration = 10.seconds

  /** The timeout of a streamed call when the section sets no `timeouts.stream`: ten minutes. */
  val DefaultStreamTimeout: FiniteDuration = 10.minutes
  import org.llm4s.syntax.toResult

  /**
   * A [[GeminiClient]] for `config`, or why one cannot be built: a config its provider refuses, or anything the
   * client's construction fails on, is a `Left`, never an exception.
   * `options.httpClient`, when set, carries every request and stays the caller's to close.
   *
   * @param config  the provider's configuration.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   */
  def apply(config: GeminiConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[GeminiClient] =
    Try(
      new GeminiClient(
        config,
        options.metrics,
        options.exchangeLogging,
        Llm4sHttpClient.suppliedOrFromConfig(options.httpClient)
      )
    ).toResult
}
