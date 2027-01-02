package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.llmconnect.LlmClientOptions

import com.fasterxml.jackson.databind.json.JsonMapper
import com.openai.auth.{ SubjectTokenProvider, SubjectTokenType, WorkloadIdentity }
import com.openai.azure.credential.AzureApiKeyCredential
import com.openai.azure.{ AzureOpenAIServiceVersion, AzureUrlPathMode }
import com.openai.client.okhttp.{ OkHttpClient, OpenAIOkHttpClient }
import com.openai.client.{ OpenAIClient => SdkClient, OpenAIClientImpl }
import com.openai.core.{ ClientOptions, JsonField, JsonValue, ObjectMappers, RequestOptions, Timeout }
import com.openai.core.http.{ HttpClient => SdkHttpClient, ProxyAuthenticator, StreamResponse }
import com.openai.credential.BearerTokenCredential
import com.openai.errors.{
  OpenAIException,
  OpenAIIoException,
  OpenAIServiceException,
  SseException,
  UnauthorizedException
}
import com.openai.models.chat.completions.{
  ChatCompletion,
  ChatCompletionAssistantMessageParam,
  ChatCompletionChunk,
  ChatCompletionContentPart,
  ChatCompletionContentPartImage,
  ChatCompletionContentPartInputAudio,
  ChatCompletionContentPartText,
  ChatCompletionCreateParams,
  ChatCompletionMessage,
  ChatCompletionMessageFunctionToolCall,
  ChatCompletionMessageParam,
  ChatCompletionStreamOptions,
  ChatCompletionSystemMessageParam,
  ChatCompletionToolMessageParam,
  ChatCompletionUserMessageParam
}
import com.openai.models.completions.CompletionUsage
import com.openai.models.responses.{ Response, ResponseCreateParams, ResponseStreamEvent }
import com.openai.models.{ ResponseFormatJsonObject, ResponseFormatJsonSchema }
import org.llm4s.error.{ ContentFilteredError, LLMError, NetworkError, ServiceError, UnknownError }
import org.llm4s.http.{ HttpNetwork, HttpNetworkSettings }
import org.llm4s.syntax.toLLMError
import org.llm4s.llmconnect.BaseLifecycleLLMClient
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.auth.{
  AccessTokenProvider,
  ApiKeyProvider,
  CachingAccessTokenProvider,
  IdentityTokenProvider
}
import org.llm4s.llmconnect.config.{
  AzureConfig,
  OpenAIApi,
  OpenAIConfig,
  OpenAIWorkloadIdentity,
  ProviderConfig,
  ProviderTimeouts
}
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.OpenAICompatibleClient.StreamToolCalls
import org.llm4s.llmconnect.provider.ProviderResultOps.*
import org.llm4s.llmconnect.streaming._
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.model.{ AdjustmentLog, ModelRegistryService, TransformationResult, UnmappedOptions }
import org.llm4s.security.{ KnownSecrets, Secret, TokenGenerations }
import org.llm4s.toolapi.OpenAIToolHelper
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.{ BoundedJson, Redaction }
import org.slf4j.{ Logger, LoggerFactory }

import java.time.Instant
import java.util.concurrent.{ CompletableFuture, Executor }
import scala.annotation.nowarn
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.{ Try, Using }

/**
 * The calls [[OpenAIClient]] makes. The model travels in `params`; for Azure it is the
 * deployment name, which the SDK puts in the request path.
 */
private[provider] trait OpenAIClientTransport {
  def createChatCompletion(params: ChatCompletionCreateParams): ChatCompletion
  def createChatCompletionStream(params: ChatCompletionCreateParams): StreamResponse[ChatCompletionChunk]

  /** `POST /responses`, OpenAI's Responses API. */
  def createResponse(params: ResponseCreateParams): Response

  /** `POST /responses` with `stream: true`: the Responses API's server-sent events. */
  def createResponseStream(params: ResponseCreateParams): StreamResponse[ResponseStreamEvent]

  /** `GET /models/<model>`, for `validate()`: returns when the service has `model`, and throws as a completion does. */
  def retrieveModel(model: String): Unit

  /** `GET /models`, for `validate()`: returns when the service lists its models, and throws as a completion does. */
  def listModels(): Unit

  /** Releases the transport's connections and threads. */
  def close(): Unit = ()
}

/**
 * LLMClient implementation for OpenAI, Azure OpenAI and Requesty, built on OpenAI's official
 * Java SDK (`com.openai:openai-java`).
 *
 * Handles message conversion between llm4s format and the chat-completions format, completion
 * requests, streaming responses, and tool calling (function calling). OpenAI and Requesty
 * are reached through an [[org.llm4s.llmconnect.config.OpenAIConfig]]; Azure OpenAI through an
 * [[org.llm4s.llmconnect.config.AzureConfig]], using the SDK's Azure support (an `api-key`
 * header, the deployment in the path and an `api-version` query parameter).
 *
 * Until [[https://github.com/llm4s/llm4s/issues/1132 #1132]] this client ran on Microsoft's
 * `com.azure:azure-ai-openai` SDK, which Microsoft has deprecated in favour of `openai-java`.
 *
 * == Reasoning ==
 *
 * `CompletionOptions.reasoning` is sent as `reasoning_effort` (`Low`, `Medium` and `High` as
 * `low`, `medium` and `high`; `None` sends nothing, leaving the model's default) to OpenAI
 * reasoning models - the o-series and the gpt-5 family, as the model registry flags them - and
 * never to other models, which reject it. On Azure a deployment name the registry cannot
 * resolve gets it whenever it is asked for. Reasoning models get `max_completion_tokens` rather
 * than `max_tokens`, and no `temperature`, `top_p` or penalties. The reasoning tokens a
 * response reports (`completion_tokens_details.reasoning_tokens`) become
 * `TokenUsage.thinkingTokens`, streamed or not. OpenAI counts them inside `completion_tokens`;
 * they are taken out of `TokenUsage.completionTokens`, which never includes thinking, and
 * `totalTokens` is kept as reported. See [[OpenAIReasoning]].
 *
 * == Streamed usage ==
 *
 * Streaming requests set `stream_options.include_usage`, so the service reports token usage on
 * a final chunk with no choices, and a streamed `Completion` carries `usage` and
 * `estimatedCost` (Azure from api-version `2024-09-01-preview` on).
 *
 * For Anthropic Claude models with extended thinking, use `AnthropicClient` (in `llm4s-anthropic`), which has
 * full support for the `thinking` parameter with `budget_tokens`.
 *
 * @param model the model identifier (e.g., "gpt-4o"); for Azure, the deployment name
 * @param transport the SDK calls this client makes
 * @param config provider configuration containing context window and reserve completion settings
 * @param metrics metrics collector for observability (default: noop)
 * @param provider the provider this client serves - `openai`, `azure` or `requesty` - which labels
 *                 its metrics, exchange log and errors
 *
 * Build one with the companion's factory, or let `LLMConnect.getClient` build it from a named section: the
 * constructor is not public, so that an option can be added without breaking a caller, and the class is final.
 */
@Stable
final class OpenAIClient private[provider] (
  private val model: String,
  private val transport: OpenAIClientTransport,
  private val config: ProviderConfig,
  protected val metrics: org.llm4s.metrics.MetricsCollector,
  exchangeLogging: ProviderExchangeLogging,
  protected val provider: ProviderId = OpenAIProvider.id
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  private lazy val logger: Logger = LoggerFactory.getLogger(getClass)

  private val displayName: String = OpenAIClient.displayName(provider)

  /** The API this client speaks, resolved once by [[OpenAIApiRouting]]. */
  private val api: OpenAIApi = {
    val OpenAIApiRouting.Choice(resolved, reason) = OpenAIApiRouting.resolve(config, provider, model, registryService)
    logger.info(s"$displayName client for model $model uses ${OpenAIApi.configValue(resolved)}: $reason")
    resolved
  }

  // The workload-identity ids, which an error built from a remote reply must not repeat; the keys are Secrets.
  OpenAIClient.registerCredentials(config)

  protected def clientDescription: String = s"$displayName client for model $model"
  private def providerName: String        = provider.asString
  // sealed reasoning is replayed only to the provider and model this client is configured for
  private val replayOrigin           = ReplayOrigin(providerName, model)
  protected def modelName: ModelName = ModelName(model)

  // what the transformer dropped goes on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(providerName)

  /**
   * Creates an OpenAI client for direct OpenAI API access (or Requesty, or any other
   * OpenAI-compatible base URL).
   *
   * @param config OpenAI configuration with API key and base URL
   * @param metrics metrics collector (default: noop)
   */
  private[provider] def this(config: OpenAIConfig, metrics: org.llm4s.metrics.MetricsCollector)(using
    ModelRegistryService
  ) =
    this(config.model.asString, OpenAIClientTransport.openAI(config), config, metrics, ProviderExchangeLogging.Disabled)

  private[provider] def this(
    config: OpenAIConfig,
    metrics: org.llm4s.metrics.MetricsCollector,
    exchangeLogging: ProviderExchangeLogging
  )(using ModelRegistryService) =
    this(config.model.asString, OpenAIClientTransport.openAI(config), config, metrics, exchangeLogging)

  /**
   * Creates an OpenAI client for Azure OpenAI service.
   *
   * @param config Azure configuration with API key, endpoint, and API version
   * @param metrics metrics collector (default: noop)
   */
  private[provider] def this(config: AzureConfig, metrics: org.llm4s.metrics.MetricsCollector)(using
    ModelRegistryService
  ) =
    this(
      config.model.asString,
      OpenAIClientTransport.azure(config),
      config,
      metrics,
      ProviderExchangeLogging.Disabled,
      config.providerId
    )

  private[provider] def this(
    config: AzureConfig,
    metrics: org.llm4s.metrics.MetricsCollector,
    exchangeLogging: ProviderExchangeLogging
  )(using ModelRegistryService) =
    this(
      config.model.asString,
      OpenAIClientTransport.azure(config),
      config,
      metrics,
      exchangeLogging,
      config.providerId
    )

  override def complete(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[Completion] = completeWithMetrics(completeAndRecord(conversation, options)(_ => ()))

  /** A failed call's error, and the request and reply bodies it has to record (none before a reply was read). */
  final private case class Failed(error: LLMError, bodies: Option[(String, String)])

  /** One recorded completion call; `deliver` sees the completion before its exchange is recorded, a throw a `Left`. */
  private def completeAndRecord(conversation: Conversation, options: CompletionOptions)(
    deliver: Completion => Unit
  ): Result[Completion] = {
    val startedAt = Instant.now()
    // Transform options and messages for model-specific constraints
    val result: Either[Failed, Completion] = for {
      request <- transformedRequest(conversation, options).left.map(Failed(_, None))
      (transformedConversation, transformedOptions, adjustments) = request
      exchange <- api match {
        case OpenAIApi.Responses => completeOnResponses(transformedConversation, transformedOptions, adjustments)
        case OpenAIApi.ChatCompletions =>
          completeOnChatCompletions(transformedConversation, transformedOptions, adjustments).left
            .map(Failed(_, None))
      }
      (body, responseBody, completion) = exchange
      // on Responses the reply was read, so a consumer's failure keeps both bodies in the exchange
      _ <- call("delivery")(deliver(completion)).left.map(
        Failed(_, Option.when(api == OpenAIApi.Responses)((body, responseBody)))
      )
      _ = recordExchange(
        startedAt,
        Some(body),
        Some(responseBody),
        Right(completion)
      )
    } yield completion

    result.left.foreach(failed =>
      recordExchange(startedAt, failed.bodies.map(_._1), failed.bodies.map(_._2), Left(failed.error))
    )
    result.left.map(_.error)
  }

  /** The conversation and options the model's rules leave, and the adjustments the request reports. */
  private def transformedRequest(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[(Conversation, CompletionOptions, Seq[RequestAdjustment])] =
    TransformationResult
      .transform(
        modelName,
        options,
        conversation.messages,
        OpenAIModelRules.transformer(registryService),
        dropUnsupported = true
      )
      .map { transformed =>
        val adjustments = openAIAdjustments(options, transformed) ++
          (if (api == OpenAIApi.Responses)
             OpenAIResponsesRequest.adjustments(transformed.options, omitsSampling(transformed.options))
           else Nil)
        (conversation.withMessages(transformed.messages), transformed.options, adjustments)
      }

  /** One Chat Completions call: the request body, the reply's JSON and the `Completion`. */
  private def completeOnChatCompletions(
    conversation: Conversation,
    options: CompletionOptions,
    adjustments: Seq[RequestAdjustment]
  ): Result[(String, String, Completion)] =
    for {
      params <- buildParams(
        conversation,
        options,
        OpenAIModelRules.requiresMaxCompletionTokens(model),
        streaming = false
      )
      _    = adjustmentLog.record(model, adjustments) // once the request is built, so a failed build spends no warning
      body = serializeParams(params)
      response   <- call("completion", config.timeouts.request)(transport.createChatCompletion(params))
      completion <- convertFromOpenAIFormat(response).flatMap(c => filteredReply(c.withAdjustments(adjustments)))
    } yield (body, serialize(response), completion)

  /**
   * One Responses API call, step for step as [[completeOnChatCompletions]], except that a reply that maps to an error
   * keeps the request and reply bodies for the exchange log.
   */
  private def completeOnResponses(
    conversation: Conversation,
    options: CompletionOptions,
    adjustments: Seq[RequestAdjustment]
  ): Either[Failed, (String, String, Completion)] =
    for {
      params <- OpenAIResponsesRequest
        .build(responsesSettings(options), conversation, options)
        .left
        .map(Failed(_, None))
      _    = adjustmentLog.record(model, adjustments)
      body = serialize(params._body())
      response <- callMapping(
        "response",
        OpenAIClient.mapResponsesError(
          _,
          provider,
          carriesReasoning = OpenAIReasoningRejection.carriesReasoning(params),
          timeout = config.timeouts.request
        )
      )(
        transport.createResponse(params)
      ).left.map(Failed(_, None))
      responseBody = serialize(response)
      completion <- responsesCompletion(response, adjustments, OpenAIReasoningRejection.carriesReasoning(params)).left
        .map(Failed(_, Some((body, responseBody))))
    } yield (body, responseBody, completion)

  /**
   * A Responses reply as `complete` returns it: priced, with the request's adjustments, failing when filtered. A
   * `failed` reply to a request that `carriedReasoning` is explained as [[OpenAIReasoningRejection]] says.
   */
  private def responsesCompletion(
    response: Response,
    adjustments: Seq[RequestAdjustment],
    carriedReasoning: Boolean
  ): Result[Completion] =
    OpenAIResponsesReply
      .completion(response, provider, modelName, replayOrigin, keepReasoning, carriedReasoning)
      .map(c => c.withEstimatedCost(estimatedCostOf(c.usage)).withAdjustments(adjustments))
      .flatMap(filteredReply)

  private def keepReasoning: Boolean = config match
    case openAI: OpenAIConfig => openAI.keepReasoning
    case _                    => true

  private def reasoningSummary: Option[org.llm4s.llmconnect.config.OpenAIReasoningSummary] = config match
    case openAI: OpenAIConfig => openAI.reasoningSummary
    case _                    => None

  private def responsesSettings(options: CompletionOptions): OpenAIResponsesRequest.Settings =
    OpenAIResponsesRequest.Settings(
      model = model,
      provider = provider,
      effort = reasoningEffortFor(options),
      serviceTier = OpenAIServiceTier.onResponses(serviceTierPlan(options)._1),
      omitsSampling = omitsSampling(options),
      reasons = isReasoningRequest(options),
      summary = reasoningSummary,
      origin = replayOrigin,
      keepReasoning = keepReasoning
    )

  override def streamComplete(conversation: Conversation, options: CompletionOptions = CompletionOptions())(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = completeWithMetrics {
    if (api == OpenAIApi.ChatCompletions) streamOnChatCompletions(conversation, options, onChunk)
    // a model that cannot stream natively answers one unstreamed call, delivered as chunks
    else if (OpenAIModelRules.transformer(registryService).requiresFakeStreaming(modelName))
      completeAndRecord(conversation, options)(emitCompletionAsChunks(_, onChunk))
    else streamOnResponses(conversation, options, onChunk)
  }

  /**
   * A Responses API stream: its events delivered as chunks as they arrive ([[OpenAIResponsesStream]]), and the
   * completion built from its terminal event's `Response` as `complete` builds it. Only then is the finish chunk
   * delivered; one exchange is recorded, with the events received so far.
   */
  private def streamOnResponses(
    conversation: Conversation,
    options: CompletionOptions,
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = {
    val startedAt = Instant.now()
    transformedRequest(conversation, options)
      .flatMap((c, o, adjustments) => OpenAIResponsesRequest.build(responsesSettings(o), c, o).map((_, adjustments)))
      .tapLeft(error => recordExchange(startedAt, None, None, Left(error)))
      .flatMap { (params, adjustments) =>
        adjustmentLog.record(model, adjustments) // once the request is built, so a failed build spends no warning
        val rawEvents = StringBuilder()
        val stream    = new OpenAIResponsesStream(onChunk)
        val carried   = OpenAIReasoningRejection.carriesReasoning(params)
        // `onChunk` runs inside `call`, so a caller's failure is a `Left` too, with the stream closed
        val attempt = callMapping(
          "response stream",
          OpenAIClient.mapResponsesStreamError(_, provider, carried, config.timeouts.stream, "stream")
        ) {
          Using.resource(transport.createResponseStream(params)) { response =>
            response.stream().forEach { event =>
              rawEvents.append(serialize(event)).append('\n')
              stream.accept(event)
            }
          }
        }
        // the body the SDK sends: `createStreaming` adds `stream: true`
        val body = serialize(params._body().toBuilder().putAdditionalProperty("stream", JsonValue.from(true)).build())
        recordingExchange(startedAt, Some(body)) {
          attempt
            .flatMap(_ =>
              stream.streamError
                .map(e => OpenAIClient.explained(OpenAIResponsesReply.errorOf(e, provider), e, carried))
                .toLeft(())
            )
            .flatMap(_ =>
              stream.terminal.toRight(OpenAIClient.unfinished(config.endpointUrl.map(_.asUrl).getOrElse(displayName)))
            )
            .flatMap(responsesCompletion(_, adjustments, carried))
            .flatMap(c => call("response stream")(stream.finish(c.finishReason)).map(_ => c))
        }(
          successResponse = _ => Some(rawEvents.result()),
          failureResponse = Option.when(rawEvents.nonEmpty)(rawEvents.result())
        )
      }
  }

  private def streamOnChatCompletions(
    conversation: Conversation,
    options: CompletionOptions,
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = {
    val startedAt = Instant.now()
    // Transform options and messages for model-specific constraints.
    // Only a failure before the call is recorded here: executeFakeStreaming/executeNativeStreaming
    // already record their own exchange on both success and failure.
    TransformationResult
      .transform(
        modelName,
        options,
        conversation.messages,
        OpenAIModelRules.transformer(registryService),
        dropUnsupported = true
      )
      .flatMap { transformed =>
        val adjustments             = openAIAdjustments(options, transformed)
        val transformedConversation = conversation.withMessages(transformed.messages)
        // A faked stream is an ordinary completion call, which must not carry `stream_options`.
        buildParams(
          transformedConversation,
          transformed.options,
          OpenAIModelRules.requiresMaxCompletionTokens(model),
          streaming = !transformed.requiresFakeStreaming
        ).map { params =>
          adjustmentLog.record(model, adjustments) // once the request is built, so a failed build spends no warning
          (transformed, params, adjustments)
        }
      }
      .tapLeft(error => recordExchange(startedAt, None, None, Left(error)))
      .flatMap { (transformed, params, adjustments) =>
        val requestBody = serializeParams(params)
        if (transformed.requiresFakeStreaming)
          executeFakeStreaming(startedAt, requestBody, params, adjustments, onChunk)
        else executeNativeStreaming(startedAt, requestBody, params, adjustments, onChunk)
      }
  }

  override protected def releaseResources(): Unit = {
    Try(transport.close()).failed.foreach(e => logger.warn(s"Closing the $clientDescription failed", e))
    logger.debug(s"$clientDescription closed")
  }

  /** Runs one SDK call, logging and mapping any failure to an [[org.llm4s.error.LLMError LLMError]]. */
  private def call[A](
    what: String,
    timeout: Option[scala.concurrent.duration.FiniteDuration] = None,
    operation: String = "completion"
  )(body: => A): Result[A] = callMapping(what, OpenAIClient.mapErrorWithin(_, provider, timeout, operation))(body)

  /** [[call]] with `mapping` for the failure; the Responses stream reads an `SseException` through its error table. */
  private def callMapping[A](what: String, mapping: Throwable => LLMError)(body: => A): Result[A] =
    Try(body).toEither.left.map { e =>
      val error = mapping(e)
      e match {
        // The SDK's exceptions carry the service's (or the token endpoint's) reply in their message, which
        // may repeat a credential: only the redacted error is logged, not the exception.
        case _: OpenAIException =>
          logger.error(s"$displayName $what failed for model $model: ${error.message}")
        case _ => logger.error(s"$displayName $what failed for model $model", e)
      }
      error
    }

  /**
   * Handles fake streaming for models that don't support native streaming.
   * Makes a regular completion call and emits the result as chunks.
   */
  private def executeFakeStreaming(
    startedAt: Instant,
    requestBody: String,
    params: ChatCompletionCreateParams,
    adjustments: Seq[RequestAdjustment],
    onChunk: StreamedChunk => Unit
  ): Result[Completion] =
    call("fake streaming", config.timeouts.request)(transport.createChatCompletion(params)) match {
      case Left(error) =>
        recordExchange(startedAt, Some(requestBody), None, Left(error))
        Left(error)
      case Right(response) =>
        // a filtered reply fails before any chunk, as `complete` fails on it
        val result = convertFromOpenAIFormat(response).flatMap(c => filteredReply(c.withAdjustments(adjustments)))
        // a consumer's failure is this call's failure; the exchange is recorded either way, the call being billed
        val delivered = result.flatMap(c => call("delivery")(emitCompletionAsChunks(c, onChunk)).map(_ => c))
        recordExchange(startedAt, Some(requestBody), Some(serialize(response)), delivered)
        delivered
    }

  /**
   * Handles native streaming for models that support streaming.
   * Processes streaming chunks and accumulates the final completion.
   */
  private def executeNativeStreaming(
    startedAt: Instant,
    requestBody: String,
    params: ChatCompletionCreateParams,
    adjustments: Seq[RequestAdjustment],
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = {
    val accumulator = StreamingAccumulator(modelName)
    val toolCalls   = new StreamToolCalls
    val rawStream   = StringBuilder()
    val state       = new StreamState

    val attempt = call("native streaming", config.timeouts.stream, "stream") {
      Using.resource(transport.createChatCompletionStream(params)) { response =>
        response.stream().forEach { chunk =>
          rawStream.append(serialize(chunk)).append('\n')
          processStreamingChunk(chunk, toolCalls, accumulator, state, onChunk)
        }
      }
    }

    recordingExchange(startedAt, Some(requestBody)) {
      // a content-filter finish fails the stream, with the usage reported after it
      attempt
        .flatMap(_ => state.filtered.map(_.withUsage(state.usage)).toLeft(()))
        // checked here, not left to the SDK, which ends the stream quietly at the end of the body (RFC 0009, rule 1)
        .filterOrElse(
          _ => state.finished,
          OpenAIClient.unfinished(config.endpointUrl.map(_.asUrl).getOrElse(displayName))
        )
        .flatMap(_ =>
          // `StreamingAccumulator.toCompletion` puts the tool calls on the message only; a
          // non-streaming `complete` also reports them as `Completion.toolCalls`, so this does too.
          // The accumulator holds the service's own usage report, with its reasoning and cached-token
          // breakdown and its total (`StreamingAccumulator.updateUsage`).
          accumulator.toCompletion.map { c =>
            val cost = c.usage.flatMap(u => CostEstimator.estimate(provider, modelName, u))
            c
              .withEstimatedCost(cost)
              .withAdjustments(adjustments)
              .withServedTier(state.servedTier)
          }
        )
    }(
      successResponse = _ => Some(rawStream.result()),
      failureResponse = Option.when(rawStream.nonEmpty)(rawStream.result())
    )
  }

  /**
   * Runs a completion-producing operation and records the provider exchange exactly
   * once, regardless of whether it succeeds or fails.
   */
  private def recordingExchange(
    startedAt: Instant,
    requestBody: Option[String]
  )(operation: => Result[Completion])(
    successResponse: Completion => Option[String],
    failureResponse: => Option[String]
  ): Result[Completion] =
    operation
      .tapRight(completion => recordExchange(startedAt, requestBody, successResponse(completion), Right(completion)))
      .tapLeft(error => recordExchange(startedAt, requestBody, failureResponse, Left(error)))

  /**
   * Processes one streamed chunk: emits its content and tool-call deltas, and merges any token
   * usage it carries into the accumulator. A chunk with no choices (Azure's prompt-filter chunk, or the
   * usage-only final chunk that `stream_options.include_usage` asks for) emits nothing.
   */
  private def processStreamingChunk(
    chunk: ChatCompletionChunk,
    toolCalls: StreamToolCalls,
    accumulator: StreamingAccumulator,
    state: StreamState,
    onChunk: StreamedChunk => Unit
  ): Unit = {
    // after a content-filter finish nothing more is delivered; the stream is read on for its usage
    if (state.filtered.isEmpty) known(chunk._choices()).flatMap(_.asScala.headOption).foreach { choice =>
      val delta = known(choice._delta())
      val calls = delta.map(d => streamingToolCalls(d, toolCalls)).getOrElse(Seq.empty)
      // a refusal is the model's answer, as on the Responses API
      val contentOpt = delta.flatMap { d =>
        val content = known(d._content())
        content.filter(_.nonEmpty).orElse(known(d._refusal())).orElse(content)
      }
      val finishReason =
        known(choice._finishReason()).map(_.asString()).filter(_.nonEmpty).map(ChatCompletionsFinishReason(_))
      val chunkId = known(chunk._id()).getOrElse("")

      ChatCompletionsFinishReason.filtered(
        provider,
        finishReason,
        state.textLength + contentOpt.map(_.length).getOrElse(0),
        None
      ) match {
        // the event that stopped the reply is not delivered; the text before it stays delivered
        case Some(filtered) =>
          state.finished = true
          state.filtered = Some(filtered)
        case None =>
          if (finishReason.isDefined) state.finished = true
          state.textLength += contentOpt.map(_.length).getOrElse(0)
          emitStreamingChunks(chunkId, contentOpt, calls, finishReason, accumulator, onChunk)
      }
    }

    known(chunk._usage()).map(toTokenUsage).foreach { usage =>
      state.usage = Some(usage)
      accumulator.updateUsage(usage)
    }
    known(chunk._serviceTier()).flatMap(t => OpenAIServiceTier.served(t.asString())).foreach { tier =>
      state.servedTier = Some(tier)
    }
  }

  /** What a native stream has seen so far, beyond what the accumulator holds. */
  final private class StreamState {
    var textLength: Int                        = 0     // characters of answer text delivered
    var filtered: Option[ContentFilteredError] = None  // a content-filter finish: the reply's end
    var usage: Option[TokenUsage]              = None  // the last usage report
    var finished: Boolean                      = false // whether a choice stated its finish_reason
    var servedTier: Option[ServiceTier]        = None  // the last service_tier a chunk named
  }

  /**
   * The tool-call deltas in one streamed chunk.
   *
   * A streamed tool call is split across deltas: the first carries its `id`, `name` and the
   * start of its arguments; each continuation carries only its `index` and the next fragment,
   * and calls can be interleaved. Continuations are matched by `index` through
   * [[OpenAICompatibleClient.StreamToolCalls]], so every chunk names its call. (On the Azure
   * SDK they were keyed by `id`, which a continuation does not carry, and their arguments were
   * lost.)
   *
   * Each call's arguments are its fragment verbatim, as a string (an empty fragment is the
   * empty-object sentinel), for the accumulator and `onChunk` alike: fragments are concatenated
   * to rebuild the arguments, and one that is itself valid JSON, such as `":"` or `"Paris"`,
   * would lose its quotes if parsed.
   */
  private def streamingToolCalls(
    delta: ChatCompletionChunk.Choice.Delta,
    state: StreamToolCalls
  ): Seq[ToolCall] =
    known(delta._toolCalls()).map(_.asScala.toSeq).getOrElse(Seq.empty).zipWithIndex.map { (call, position) =>
      val function = known(call._function())
      val raw      = function.flatMap(f => known(f._arguments())).getOrElse("")
      val (id, name) = state.resolve(
        index = known(call._index()).map(_.intValue).getOrElse(position),
        id = known(call._id()).filter(_.nonEmpty),
        name = function.flatMap(f => known(f._name())).filter(_.nonEmpty)
      )
      ToolCall(ToolCallId(id), name, if (raw.isEmpty) ujson.Obj() else ujson.Str(raw))
    }

  /**
   * Emits streaming chunks for content and tool calls: one per tool call, the first also
   * carrying the text and finish reason. The accumulator and `onChunk` get the same chunks.
   */
  private def emitStreamingChunks(
    chunkId: String,
    contentOpt: Option[String],
    toolCalls: Seq[ToolCall],
    finishReason: Option[FinishReason],
    accumulator: StreamingAccumulator,
    onChunk: StreamedChunk => Unit
  ): Unit = {
    def emit(chunk: StreamedChunk): Unit = {
      accumulator.addChunk(chunk)
      onChunk(chunk)
    }

    emit(StreamedChunk(id = chunkId, contentDelta = contentOpt, toolCallDelta = toolCalls.headOption, finishReason))
    toolCalls
      .drop(1)
      .foreach(tc =>
        emit(StreamedChunk(id = chunkId, contentDelta = None, toolCallDelta = Some(tc), finishReason = None))
      )
  }

  /**
   * Emits a completed completion as chunks (for fake streaming).
   */
  private def emitCompletionAsChunks(
    completion: Completion,
    onChunk: StreamedChunk => Unit
  ): Unit = {
    val contentOpt = if (completion.content.nonEmpty) Some(completion.content) else None

    onChunk(
      StreamedChunk(
        id = completion.id,
        contentDelta = contentOpt,
        toolCallDelta = completion.toolCalls.headOption,
        finishReason = Some(completion.finishReason) // the reply's own reason, not a made-up "stop"
      )
    )
    completion.toolCalls.drop(1).foreach { tc =>
      onChunk(StreamedChunk(id = completion.id, contentDelta = None, toolCallDelta = Some(tc), finishReason = None))
    }
  }

  override def contextWindow: Int = config.contextWindow

  override def reserveCompletion: Int = config.reserveCompletion

  /**
   * One request through the SDK client, with the credential a completion is sent with:
   *
   *  - '''OpenAI''': `GET /models/<model>`. `Right(())` means the endpoint answered, took the key and has the model;
   *    an unknown model is the `ServiceError` 404 a completion gets.
   *  - '''Requesty''': `GET /models`, the router's listing. `Right(())` means the endpoint answered and took the
   *    key; the model is not looked for.
   *  - '''Azure OpenAI''': the resource's model listing, `GET <endpoint>/openai/models?api-version=...` (the data
   *    plane's "Models - List"), or `GET <endpoint>/openai/v1/models` for a v1 endpoint, with the `api-key` or
   *    Entra ID token a completion carries. `Right(())` means the resource answered and took the credential. The
   *    deployment is not looked for: `model` is a deployment name, the listing holds the resource's base models,
   *    and the deployment listing is a management-plane request this credential does not authorise.
   */
  override def validate(): Result[Unit] = validateNotClosed.flatMap { _ =>
    if (provider == OpenAIProvider.id) call("model lookup")(transport.retrieveModel(model))
    else call("model listing")(transport.listModels())
  }

  /**
   * Whether this client's model is an OpenAI reasoning model, decided once: the registry
   * answers from static metadata, so the answer cannot change between calls.
   */
  private lazy val reasoningSupport: OpenAIReasoning.Support = OpenAIReasoning.support(model, registryService)

  /** This client's model's registry capabilities, decided once for the same reason as [[reasoningSupport]]. */
  private lazy val reasoningCapabilities = OpenAIReasoning.capabilities(model, registryService)

  /**
   * Whether `reasoning_effort` may be sent at all: never to a model known not to reason, which OpenAI would reject.
   * On Azure, `model` is a deployment name, which may say nothing about the model behind it: a deployment the
   * registry cannot resolve gets the parameter whenever it is asked for, since asking is the only sign the caller
   * has a reasoning model deployed.
   */
  private def sendsEffort: Boolean = reasoningSupport match {
    case OpenAIReasoning.Support.Reasoning    => true
    case OpenAIReasoning.Support.NonReasoning => false
    case OpenAIReasoning.Support.Unknown      => config.isInstanceOf[AzureConfig]
  }

  /** The `reasoning_effort` for `options` and what was not sent as asked (see [[OpenAIReasoning.plan]]). */
  private def effortPlan(options: CompletionOptions): OpenAIReasoning.EffortPlan =
    // forcedToolEffort is a Chat Completions rule: the Responses API takes the plan's effort as it is
    (if (api == OpenAIApi.Responses) None else OpenAIModelRules.forcedToolEffort(model, options)) match {
      case Some((effort, adjustments)) => OpenAIReasoning.EffortPlan(Some(effort), adjustments)
      case None                        => OpenAIReasoning.plan(model, options, reasoningCapabilities, sendsEffort)
    }

  /**
   * Everything reported for a request: the sampling a reasoning model leaves out, what `reasoning` and `thinking`
   * were sent as, and a `promptCache`, which OpenAI does not need asked for (RFC 0008).
   */
  private def openAIAdjustments(
    requested: CompletionOptions,
    transformed: TransformationResult
  ): Seq[RequestAdjustment] =
    withUnsentSampling(requested, transformed) ++ effortPlan(transformed.options).adjustments ++
      UnmappedOptions.promptCacheAutomatic("OpenAI", transformed.options) ++ serviceTierPlan(transformed.options)._2

  /** The `service_tier` to send for `options`, and what was not sent as asked (see [[OpenAIServiceTier]]). */
  private def serviceTierPlan(
    options: CompletionOptions
  ): (Option[ChatCompletionCreateParams.ServiceTier], Seq[RequestAdjustment]) =
    OpenAIServiceTier.plan(providerName, displayName, options)

  /** The `reasoning_effort` to send for `options`, if any. */
  private def reasoningEffortFor(options: CompletionOptions): Option[com.openai.models.ReasoningEffort] =
    effortPlan(options).effort

  /** Whether the request for `options` goes to a reasoning model: one the registry flags, or one sent an effort. */
  private def isReasoningRequest(options: CompletionOptions): Boolean =
    reasoningSupport == OpenAIReasoning.Support.Reasoning || reasoningEffortFor(options).isDefined

  /** Whether the request for `options` leaves out `temperature`, `top_p` and the penalties (see [[buildParams]]). */
  private def omitsSampling(options: CompletionOptions): Boolean =
    isReasoningRequest(options) && OpenAIReasoning.restrictsSampling(model)

  /**
   * `transformed`'s adjustments with the sampling options a reasoning-model request leaves out
   * (`temperature`, `top_p`, the penalties) reported as `Dropped` (RFC 0008), each when the caller set it,
   * whatever its value. `requested` is what the caller asked for, before the transformer moved anything, such
   * as the o-series temperature it adjusts to 1.0.
   *
   * An option the caller left unset is not reported, so a default call reports nothing and logs no warning: a
   * caller that treats any `Dropped` as a failure can still use these models without setting anything.
   *
   * Any report the transformer made for one of these options is replaced, because in the end nothing is sent
   * for it.
   */
  private def withUnsentSampling(
    requested: CompletionOptions,
    transformed: TransformationResult
  ): Seq[RequestAdjustment] =
    if (!omitsSampling(transformed.options)) transformed.adjustments
    else {
      val reason = s"$model is a reasoning model, which takes no sampling parameters"
      val sampling = List(
        RequestOption.Temperature      -> requested.temperature.isDefined,
        RequestOption.TopP             -> requested.topP.isDefined,
        RequestOption.PresencePenalty  -> requested.presencePenalty.isDefined,
        RequestOption.FrequencyPenalty -> requested.frequencyPenalty.isDefined
      )
      val unsent = sampling.collect { case (option, true) => option }
      transformed.adjustments.filterNot(a => sampling.exists(_._1 == a.option)) ++
        unsent.map(RequestAdjustment.Dropped(_, reason))
    }

  /**
   * Builds the chat-completions request from conversation and completion options.
   *
   * Applies temperature, token limits, penalties, reasoning effort, tools and response format.
   * Shared between complete() and streamComplete().
   *
   * For a reasoning model - one the registry flags as such, or an Azure deployment sent a
   * reasoning effort - the request follows OpenAI's reasoning-model rules: the token limit goes
   * in `max_completion_tokens` (`max_tokens` is rejected), and `temperature`, `top_p` and the
   * penalties are left out, since those models reject any non-default value.
   *
   * @param useMaxCompletionTokens if true, use max_completion_tokens instead of max_tokens
   * @param streaming if true, ask for token usage on the stream's final chunk
   */
  private def buildParams(
    conversation: Conversation,
    options: CompletionOptions,
    useMaxCompletionTokens: Boolean,
    streaming: Boolean
  ): Result[ChatCompletionCreateParams] =
    convertToOpenAIMessages(conversation).flatMap(messages =>
      buildParams(messages, options, useMaxCompletionTokens, streaming)
    )

  private def buildParams(
    messages: Seq[ChatCompletionMessageParam],
    options: CompletionOptions,
    useMaxCompletionTokens: Boolean,
    streaming: Boolean
  ): Result[ChatCompletionCreateParams] =
    Try {
      val effort         = reasoningEffortFor(options)
      val reasoningModel = isReasoningRequest(options)

      val builder = ChatCompletionCreateParams
        .builder()
        .model(model)
        .messages(messages.asJava)

      // reported on the Completion by withUnsentSampling
      if (omitsSampling(options))
        logger.debug(s"$displayName model $model is a reasoning model: not sending temperature, top_p or penalties")
      else {
        // only what the caller set is sent: unset, OpenAI's own defaults apply
        options.temperature.foreach(t => builder.temperature(t))
        options.presencePenalty.foreach(p => builder.presencePenalty(p))
        options.frequencyPenalty.foreach(p => builder.frequencyPenalty(p))
        options.topP.foreach(p => builder.topP(p))
      }

      effort.foreach(e => builder.reasoningEffort(e))
      serviceTierPlan(options)._1.foreach(t => builder.serviceTier(t))

      options.maxTokens.foreach { mt =>
        if (useMaxCompletionTokens || reasoningModel) builder.maxCompletionTokens(mt.toLong)
        else OpenAIClient.setMaxTokens(builder, mt.toLong)
      }

      if (streaming && OpenAIClient.acceptsStreamUsage(config))
        builder.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build())

      if (options.tools.nonEmpty) OpenAIToolHelper.addToolsToParams(options.tools, builder)

      options.responseFormat.foreach {
        case ResponseFormat.Json =>
          builder.responseFormat(ResponseFormatJsonObject.builder().build())
        case js: ResponseFormat.JsonSchema =>
          val schema = ObjectMappers
            .jsonMapper()
            .readValue(js.schema.render(), classOf[ResponseFormatJsonSchema.JsonSchema.Schema])
          builder.responseFormat(
            ResponseFormatJsonSchema
              .builder()
              .jsonSchema(
                ResponseFormatJsonSchema.JsonSchema.builder().name(js.name).schema(schema).strict(js.strict).build()
              )
              .build()
          )
      }

      builder.build()
    }.toEither.left.map(_.toLLMError)

  /**
   * The user parts Chat Completions takes: text, an image by URL or inline (`image_url`, inline as a
   * `data:` URL), and a PDF inline (`file`, `file_data`) or uploaded to this client's own provider
   * (`file_id`), and WAV or MP3 audio inline (`input_audio`, which the audio models take). Anything else fails the
   * request with an `UnsupportedContentPartError`, as audio does on the Responses API, which takes none.
   */
  private val userPart: PartialFunction[ContentPart, ChatCompletionContentPart] = {
    case ContentPart.Text(text) =>
      ChatCompletionContentPart.ofText(ChatCompletionContentPartText.builder().text(text).build())
    case ContentPart.Image(MediaSource.Url(uri), _) if PartEncoding.isWebUrl(uri) =>
      imageUrl(uri.toString)
    case ContentPart.Image(inline: MediaSource.Inline, mediaType) =>
      imageUrl(PartEncoding.dataUrl(inline, mediaType))
    case ContentPart.Document(inline: MediaSource.Inline, MediaType.Pdf) =>
      pdfFile(_.filename("document.pdf").fileData(PartEncoding.dataUrl(inline, MediaType.Pdf)))
    case ContentPart.Document(MediaSource.ProviderFile(owner, id), MediaType.Pdf) if owner == providerName =>
      pdfFile(_.fileId(id))
    case ContentPart.Audio(inline: MediaSource.Inline, MediaType.Wav) =>
      inputAudio(inline, ChatCompletionContentPartInputAudio.InputAudio.Format.WAV)
    case ContentPart.Audio(inline: MediaSource.Inline, MediaType.Mp3) =>
      inputAudio(inline, ChatCompletionContentPartInputAudio.InputAudio.Format.MP3)
  }

  private def inputAudio(
    inline: MediaSource.Inline,
    format: ChatCompletionContentPartInputAudio.InputAudio.Format
  ): ChatCompletionContentPart =
    ChatCompletionContentPart.ofInputAudio(
      ChatCompletionContentPartInputAudio
        .builder()
        .inputAudio(
          ChatCompletionContentPartInputAudio.InputAudio
            .builder()
            .data(PartEncoding.base64(inline))
            .format(format)
            .build()
        )
        .build()
    )

  private def imageUrl(url: String): ChatCompletionContentPart =
    ChatCompletionContentPart.ofImageUrl(
      ChatCompletionContentPartImage
        .builder()
        .imageUrl(ChatCompletionContentPartImage.ImageUrl.builder().url(url).build())
        .build()
    )

  private def pdfFile(
    set: ChatCompletionContentPart.File.FileObject.Builder => ChatCompletionContentPart.File.FileObject.Builder
  ): ChatCompletionContentPart =
    ChatCompletionContentPart.ofFile(
      ChatCompletionContentPart.File
        .builder()
        .file(set(ChatCompletionContentPart.File.FileObject.builder()).build())
        .build()
    )

  /**
   * Converts an llm4s Conversation to chat-completions request messages. A user message of one text
   * part goes as a string, as before parts; any other as an array of content parts. A tool result
   * takes text parts only.
   */
  private def convertToOpenAIMessages(conversation: Conversation): Result[Seq[ChatCompletionMessageParam]] =
    PartEncoding
      .check(provider, conversation.messages, userPart, PartEncoding.textOnly)
      // the SDK builders throw on malformed content (a null text): inside the Result, as buildParams is
      .flatMap(_ => Try(conversation.messages.map(toOpenAIMessage)).toEither.left.map(_.toLLMError))

  // one text part goes as a plain string, as every message did before content parts
  private def singleText(parts: Seq[ContentPart]): Boolean = parts match {
    case Seq(ContentPart.Text(_)) => true
    case _                        => false
  }

  private def toOpenAIMessage(message: Message): ChatCompletionMessageParam =
    message match {
      case um: UserMessage if singleText(um.parts) =>
        ChatCompletionMessageParam.ofUser(ChatCompletionUserMessageParam.builder().content(um.content).build())

      case um: UserMessage =>
        ChatCompletionMessageParam.ofUser(
          ChatCompletionUserMessageParam.builder().contentOfArrayOfContentParts(um.parts.map(userPart).asJava).build()
        )

      case SystemMessage(content) =>
        ChatCompletionMessageParam.ofSystem(ChatCompletionSystemMessageParam.builder().content(content).build())

      case AssistantMessage(content, toolCalls, _, _) => // chat completions has no field for earlier reasoning
        val msg = ChatCompletionAssistantMessageParam.builder().content(content.getOrElse(""))
        toolCalls.foreach { tc =>
          msg.addToolCall(
            ChatCompletionMessageFunctionToolCall
              .builder()
              .id(tc.id.asString)
              .function(
                ChatCompletionMessageFunctionToolCall.Function
                  .builder()
                  .name(tc.name)
                  .arguments(tc.arguments.render())
                  .build()
              )
              .build()
          )
        }
        ChatCompletionMessageParam.ofAssistant(msg.build())

      case tm: ToolMessage if singleText(tm.parts) =>
        ChatCompletionMessageParam.ofTool(
          ChatCompletionToolMessageParam.builder().content(tm.content).toolCallId(tm.toolCallId.asString).build()
        )

      case tm: ToolMessage =>
        val texts =
          tm.parts.map(PartEncoding.textOnly).map(t => ChatCompletionContentPartText.builder().text(t).build())
        ChatCompletionMessageParam.ofTool(
          ChatCompletionToolMessageParam
            .builder()
            .contentOfArrayOfContentParts(texts.asJava)
            .toolCallId(tm.toolCallId.asString)
            .build()
        )
    }

  /**
   * A reply the content filter stopped (`finish_reason` `content_filter`) as a `ContentFilteredError`, with the usage
   * it was billed; any other reply unchanged (RFC 0009).
   */
  private def filteredReply(c: Completion): Result[Completion] =
    ChatCompletionsFinishReason.filtered(provider, Some(c.finishReason), c.content.length, c.usage).toLeft(c)

  /**
   * Converts a chat-completions response to llm4s Completion format.
   *
   * Reads the first choice, including content, tool calls, token usage and estimated cost.
   * Fields are read leniently: a field the response omits is treated as absent rather than
   * failing the whole call. Tool calls are not: one that breaks RFC 0009's rules is a `Left`
   * ([[extractToolCalls]], `ToolCallRules.checked`).
   */
  private def convertFromOpenAIFormat(response: ChatCompletion): Result[Completion] = {
    val choice  = known(response._choices()).flatMap(_.asScala.headOption)
    val message = choice.flatMap(c => known(c._message()))
    val finishReason = choice
      .flatMap(c => known(c._finishReason()))
      .map(_.asString())
      .filter(_.nonEmpty)
      .map(ChatCompletionsFinishReason(_))
      .getOrElse(FinishReason.Unknown)
    // a filtered reply's calls are not read: the filter fails the reply (`filteredReply`)
    message
      .filterNot(_ => ChatCompletionsFinishReason.isFiltered(finishReason))
      .map(extractToolCalls(_, finishReason))
      .getOrElse(Right(Seq.empty))
      .map(completionOf(response, message, _, finishReason))
      .flatMap(ToolCallRules.checked)
  }

  private def estimatedCostOf(usage: Option[TokenUsage]): Option[BigDecimal] =
    usage.flatMap(u => CostEstimator.estimate(provider, modelName, u))

  private def completionOf(
    response: ChatCompletion,
    message: Option[ChatCompletionMessage],
    toolCalls: Seq[ToolCall],
    finishReason: FinishReason
  ): Completion = {
    // a refusal (`content: null`, `refusal: "..."`) is the model's answer, as on the Responses API
    val content =
      message.flatMap(m => known(m._content()).filter(_.nonEmpty).orElse(known(m._refusal()))).getOrElse("")
    val assistantMessage =
      AssistantMessage(text = if (content.isEmpty) None else Some(content), toolCalls = toolCalls)

    val usage = known(response._usage()).map(toTokenUsage)

    // Estimate cost using CostEstimator
    val cost = estimatedCostOf(usage)

    Completion(
      id = known(response._id()).getOrElse(""),
      created = known(response._created())
        .flatMap(s => Try(Instant.ofEpochSecond(s.longValue)).toOption)
        .getOrElse(Instant.EPOCH),
      model = known(response._model()).map(ModelName(_)).getOrElse(modelName),
      message = assistantMessage,
      usage = usage,
      estimatedCost = cost,
      citations = message.map(extractCitations).getOrElse(List.empty),
      finishReason = finishReason,
      servedTier = known(response._serviceTier()).flatMap(t => OpenAIServiceTier.served(t.asString()))
    )
  }

  /**
   * The sources the model cited: the `url_citation` annotations of the message, in the order sent
   * (OpenAI's Chat Completions search models return them with no request option: `gpt-5-search-api`
   * today, the retired `*-search-preview` models before 2026-07-23). Read as leniently as
   * the rest of the response: an annotation without a non-empty `url` is dropped (one is never
   * made up), and an index that is not at least zero and within `Int` is read as absent. If the
   * SDK cannot parse the `annotations` list at all (an element that is not an annotation object),
   * it reports the whole field as unknown and no citation is returned, but the answer is. OpenAI
   * does not return a passage with a citation, so `citedText` stays unset.
   * Streamed chunks are not read: the SDK's `Delta` has no annotations (#1216).
   */
  private def extractCitations(message: ChatCompletionMessage): List[Citation] =
    known(message._annotations()).map(_.asScala.toList).getOrElse(List.empty).flatMap { annotation =>
      known(annotation._urlCitation()).flatMap { cited =>
        OpenAIClient
          .citationOf(known(cited._url()), known(cited._title()), known(cited._startIndex()), known(cited._endIndex()))
      }
    }

  private def toTokenUsage(u: CompletionUsage): TokenUsage = {
    val promptTokens     = known(u._promptTokens()).fold(0)(_.intValue)
    val completionTokens = known(u._completionTokens()).fold(0)(_.intValue)
    val reasoningTokens  = known(u._completionTokensDetails()).flatMap(d => known(d._reasoningTokens())).map(_.intValue)
    TokenUsage(
      promptTokens = promptTokens,
      // OpenAI counts reasoning inside completion_tokens; TokenUsage.completionTokens never includes thinkingTokens
      completionTokens = math.max(0, completionTokens - reasoningTokens.fold(0)(math.max(0, _))),
      totalTokens = known(u._totalTokens()).fold(promptTokens + completionTokens)(_.intValue),
      thinkingTokens = reasoningTokens,
      cachedTokens = known(u._promptTokensDetails()).flatMap(d => known(d._cachedTokens())).map(_.intValue)
    )
  }

  /**
   * Extracts function tool calls from a response message, parsing each one's arguments once (RFC 0009, Part 3).
   * A call whose arguments are not a JSON object is a `Left`, the malformed-tool-call `ProcessingError`, never
   * dropped: dropped, a reply whose only call was cut came back as an answer with no call, and the caller could not
   * see why. Arguments nested more than 512 levels deep fail the same way, unparsed: they are model output, and a
   * value that deep overflows the stack of whatever renders it next (#1562). Absent or blank arguments are `{}` only
   * when the reply ended with `tool_calls` or `stop`.
   */
  private def extractToolCalls(message: ChatCompletionMessage, finishReason: FinishReason): Result[Seq[ToolCall]] =
    known(message._toolCalls())
      .map(_.asScala.toSeq)
      .getOrElse(Seq.empty)
      .filter(_.isFunction)
      .map(_.asFunction())
      .foldLeft[Result[Vector[ToolCall]]](Right(Vector.empty)) { (done, ftc) =>
        val function = known(ftc._function())
        val name     = function.flatMap(f => known(f._name())).getOrElse("")
        val raw      = function.flatMap(f => known(f._arguments())).getOrElse("")
        done.flatMap(calls =>
          OpenAIClient.toolCallOf(known(ftc._id()).getOrElse(""), name, raw, finishReason).map(calls :+ _)
        )
      }

  private def recordExchange(
    startedAt: Instant,
    requestBody: Option[String],
    responseBody: Option[String],
    result: Result[Completion]
  ): Unit =
    ProviderExchangeRecorder.record(
      exchangeLogging,
      ProviderExchangeCall(
        provider = provider,
        startedAt = startedAt,
        requestBody = requestBody.getOrElse(""),
        model = Some(modelName),
        responseBody = responseBody
      ),
      result
    )

  private def known[T](field: JsonField[T]): Option[T] = field.asKnown().toScala

  private def serializeParams(params: ChatCompletionCreateParams): String = serialize(params._body())

  private def serialize(value: AnyRef): String =
    Try(ObjectMappers.jsonMapper().writeValueAsString(value)).getOrElse("")
}

/**
 * Factory methods for creating OpenAIClient instances.
 *
 * Provides safe construction of OpenAI clients with error handling via Result type.
 */
object OpenAIClient {
  import org.llm4s.syntax.toResult

  /**
   * One tool call, its `raw` arguments parsed once as RFC 0009 asks (shared by Chat Completions and Responses): not
   * a JSON object is the malformed-tool-call error, blank arguments are `{}` only after a clean finish.
   */
  private[provider] def toolCallOf(
    id: String,
    name: String,
    raw: String,
    finishReason: FinishReason
  ): Result[ToolCall] =
    for {
      _         <- if (raw.trim.isEmpty) ToolCallRules.blankArguments(name, finishReason) else Right(())
      arguments <- ToolCallRules.parseArguments(name, raw)
    } yield ToolCall(id = ToolCallId(id), name = name, arguments = arguments)

  /**
   * A `url_citation` as a [[org.llm4s.llmconnect.model.Citation]]: none without a non-empty `url` (one is never made
   * up), an index not at least zero and within `Int` read as absent.
   */
  private[provider] def citationOf(
    url: Option[String],
    title: Option[String],
    startIndex: Option[java.lang.Long],
    endIndex: Option[java.lang.Long]
  ): Option[Citation] =
    url.filter(_.nonEmpty).map { u =>
      Citation(
        url = u,
        title = title,
        startIndex = startIndex.flatMap(citationIndex),
        endIndex = endIndex.flatMap(citationIndex)
      )
    }

  private def citationIndex(index: java.lang.Long): Option[Int] =
    Option(index).map(_.longValue).filter(i => i >= 0 && i <= Int.MaxValue).map(_.toInt)

  /**
   * Registers with `KnownSecrets` the workload-identity ids of an [[OpenAIConfig]] (identity provider, service
   * account, client id), which the SDK sends and its errors may quote. The keys are `Secret`s, registered already.
   */
  private[provider] def registerCredentials(config: ProviderConfig): Unit = config match {
    case openAI: OpenAIConfig =>
      openAI.workloadIdentity.foreach { wi =>
        (Seq(wi.identityProviderId, wi.serviceAccountId) ++ wi.clientId.map(_.reveal))
          .foreach(KnownSecrets.registerIdentifier)
      }
    case _ => ()
  }

  private[provider] def forTest(
    model: String,
    transport: OpenAIClientTransport,
    config: ProviderConfig,
    metrics: org.llm4s.metrics.MetricsCollector = org.llm4s.metrics.MetricsCollector.noop,
    exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled,
    provider: ProviderId = OpenAIProvider.id
  )(using ModelRegistryService): OpenAIClient =
    new OpenAIClient(model, transport, config, metrics, exchangeLogging, provider)

  /**
   * A client for an OpenAI-compatible `config` that labels its metrics, exchange log and errors
   * with `provider` rather than the config's `providerId`. Requesty builds its client through
   * this, so an [[OpenAIConfig]] built by hand - whose `providerId` is inferred from the base URL
   * and reads `openai` - is still labelled `requesty`.
   */
  private[provider] def forProvider(
    config: OpenAIConfig,
    provider: ProviderId,
    metrics: org.llm4s.metrics.MetricsCollector,
    exchangeLogging: ProviderExchangeLogging
  )(using ModelRegistryService): Result[OpenAIClient] =
    Try(
      new OpenAIClient(
        config.model.asString,
        OpenAIClientTransport.openAI(config),
        config,
        metrics,
        exchangeLogging,
        provider
      )
    ).toResult

  /** How log lines and the "already closed" error name the provider. */
  private def displayName(provider: ProviderId): String = provider.asString match {
    case "openai"   => "OpenAI"
    case "azure"    => "Azure OpenAI"
    case "requesty" => "Requesty"
    case other      => other
  }

  /**
   * Maps an SDK failure to an [[org.llm4s.error.LLMError LLMError]]. An HTTP error from the service keeps its status
   * code, body and headers, so a 401 becomes an `AuthenticationError`, a 429 a `RateLimitError`
   * carrying its `Retry-After`, and so on. A configured SDK call timeout is a `TimeoutError`; other I/O
   * failures are mapped by their cause.
   */
  private[provider] def mapError(e: Throwable, provider: ProviderId): LLMError =
    mapErrorWithin(e, provider, None, "completion")

  /** [[mapError]], with the section's configured timeout for `operation`: a call that runs into it is a `TimeoutError`. */
  private[provider] def mapErrorWithin(
    e: Throwable,
    provider: ProviderId,
    timeout: Option[scala.concurrent.duration.FiniteDuration],
    operation: String
  ): LLMError =
    OpenAIClientTransport
      .identityTokenFailure(e)
      .orElse(SdkErrorMapper.timeout(e, timeout, operation))
      .getOrElse(mapSdkError(e, provider))

  /**
   * A service reply's body is scrubbed of registered credentials and of credential JSON fields before `HttpErrorMapper`
   * extracts (and redacts) its detail; any other SDK exception's message - the workload-identity token
   * exchange puts the endpoint's reply in one - is redacted the same way, and truncated.
   */
  private def mapSdkError(e: Throwable, provider: ProviderId): LLMError = e match {
    // an `error` event in a stream, after the 200 status: read as OpenAICompatibleClient reads one
    case sse: SseException => streamError(sse, provider)
    case service: OpenAIServiceException if service.statusCode() == 400 && promptFiltered(service) =>
      // Azure OpenAI refuses a prompt its content filter blocks with a 400 whose code is `content_filter`
      ContentFilteredError.prompt(provider, ChatCompletionsFinishReason.ContentFilter)
    case service: OpenAIServiceException =>
      Left(
        HttpErrorMapper
          .toError(
            service.statusCode(),
            // Rendered as JSON: the SDK's `JsonValue.toString` is a Java map's (`{error={message=...}}`), which
            // `HttpErrorMapper` cannot parse, so the service's message never reached the error.
            Redaction.redact(Try(ObjectMappers.jsonMapper().writeValueAsString(service.body())).getOrElse("")),
            provider,
            Try(headerMap(service.headers())).getOrElse(Map.empty)
          )
      ).left
        .getOrElse(redactMessage(SdkErrorMapper(service, provider), service))
    case io: OpenAIIoException if io.getCause != null =>
      redactMessage(SdkErrorMapper(io.getCause, provider), io.getCause)
    case other => redactMessage(SdkErrorMapper(other, provider), other)
  }

  /**
   * The error a stream's `error` event reports. The SDK hands over the event's `error` value (or, should that change,
   * the whole event); [[OpenAICompatibleClient.streamedError]] maps it, keeping an HTTP failure status the error
   * states and otherwise making it a 502.
   */
  private def streamError(sse: SseException, provider: ProviderId): LLMError =
    streamErrorObject(sse)
      .flatMap(OpenAICompatibleClient.streamedError(_, provider))
      .getOrElse(ServiceError(502, provider, "the stream reported an error"))

  /** The `error` object an `SseException` carries (or, should the SDK change, the whole event). */
  private def streamErrorObject(sse: SseException): Option[ujson.Value] =
    Try(ObjectMappers.jsonMapper().writeValueAsString(sse.body())).toOption
      .flatMap(body => BoundedJson.read(body).toOption)
      .map(error => error.objOpt.flatMap(_.get("error")).getOrElse(error))

  /**
   * A failure of a Responses stream: the error object an `SseException` carries goes through the Responses error table
   * ([[OpenAIResponsesReply.errorOf]], as an `error` event's is); any other failure is mapped as [[mapError]] does.
   */
  private[provider] def mapResponsesStreamError(
    e: Throwable,
    provider: ProviderId,
    carriedReasoning: Boolean = false,
    timeout: Option[scala.concurrent.duration.FiniteDuration] = None,
    operation: String = "completion"
  ): LLMError = e match {
    case sse: SseException =>
      streamErrorObject(sse).fold(mapResponsesError(e, provider, carriedReasoning, timeout, operation)) { error =>
        explained(OpenAIResponsesReply.errorOf(error, provider), error, carriedReasoning)
      }
    case _ => mapResponsesError(e, provider, carriedReasoning, timeout, operation)
  }

  /** [[mapError]], with the hint for a rejected reasoning item when the request `carriesReasoning`. */
  private[provider] def mapResponsesError(
    e: Throwable,
    provider: ProviderId,
    carriesReasoning: Boolean,
    timeout: Option[scala.concurrent.duration.FiniteDuration] = None,
    operation: String = "completion"
  ): LLMError = {
    val mapped = mapErrorWithin(e, provider, timeout, operation)
    if (carriesReasoning) explained(mapped, errorObjectOf(e), carriesReasoning) else mapped
  }

  /** `mapped` with the rejected-reasoning hint, when the request carried reasoning and `error` is that rejection. */
  private def explained(mapped: LLMError, error: Option[ujson.Value], carriesReasoning: Boolean): LLMError =
    if (carriesReasoning && error.exists(OpenAIReasoningRejection.rejects)) OpenAIReasoningRejection.explain(mapped)
    else mapped

  private[provider] def explained(mapped: LLMError, error: ujson.Value, carriesReasoning: Boolean): LLMError =
    explained(mapped, Some(error), carriesReasoning)

  /** The `error` object of a service refusal (or, should the SDK hand over only that, its body), or of a stream's `error` event. */
  private def errorObjectOf(e: Throwable): Option[ujson.Value] = e match {
    case sse: SseException => streamErrorObject(sse)
    case service: OpenAIServiceException if service.statusCode() == 400 =>
      Try(ObjectMappers.jsonMapper().writeValueAsString(service.body())).toOption
        .flatMap(body => BoundedJson.read(body).toOption)
        .map(body => body.objOpt.flatMap(_.get("error").filter(_.objOpt.isDefined)).getOrElse(body))
    case _ => None
  }

  /**
   * A native stream that ended with no choice stating a `finish_reason`: cut off, so a retry may succeed (RFC 0009,
   * rule 1). OpenAI and Azure OpenAI send one before `[DONE]`, which the SDK reads and does not pass on.
   */
  private[provider] def unfinished(endpoint: String): NetworkError =
    NetworkError("stream ended without a finish_reason; the reply is incomplete", None, endpoint)

  /**
   * Whether a service error's body is `{"error":{"code":"content_filter",...}}`, a prompt the filter blocked. The SDK
   * may hand over the whole body or only its `error` object, so the code is read from either.
   */
  private def promptFiltered(service: OpenAIServiceException): Boolean =
    Try(ObjectMappers.jsonMapper().writeValueAsString(service.body())).toOption
      .flatMap(body => Try(ujson.read(body)).toOption)
      .flatMap(_.objOpt)
      .map(body => body.get("error").flatMap(_.objOpt).getOrElse(body))
      .flatMap(_.get("code"))
      .flatMap(_.strOpt)
      .contains(ChatCompletionsFinishReason.ContentFilter)

  /** `error` with its message redacted when it is the exception's own message, as `UnknownError`'s is. */
  private def redactMessage(error: LLMError, cause: Throwable): LLMError = error match {
    case unknown: UnknownError => UnknownError(Redaction.safeBody(unknown.message, 512), cause)
    case other                 => other
  }

  /** The SDK's response headers as the multi-valued map `HttpErrorMapper` reads. */
  private def headerMap(headers: com.openai.core.http.Headers): Map[String, Seq[String]] =
    headers.names().asScala.map(name => name -> headers.values(name).asScala.toSeq).toMap

  /**
   * Whether a streaming request may carry `stream_options.include_usage`, which makes the service
   * send token usage on a final chunk with no choices.
   *
   * OpenAI and OpenAI-compatible endpoints take it. Azure OpenAI takes it from api-version
   * `2024-09-01-preview` on, which includes the GA `2024-10-21`, the default
   * `2025-01-01-preview` and the unified v1 API; an older, date-versioned `apiVersion` rejects
   * the unknown parameter, so it is not sent there and a stream reports no usage, as before.
   */
  private[provider] def acceptsStreamUsage(config: ProviderConfig): Boolean = config match {
    case azure: AzureConfig =>
      val wire = OpenAIClientTransport.azureApiVersionWire(azure.apiVersion)
      !wire.matches("\\d{4}-\\d{2}-\\d{2}.*") || wire.take(10) >= OpenAIClient.FirstAzureStreamUsageVersion
    case _ => true
  }

  /** The first Azure OpenAI api-version to accept `stream_options`. */
  private val FirstAzureStreamUsageVersion = "2024-09-01"

  /** `max_tokens` is deprecated by OpenAI for o-series models, but it is what older models and Azure deployments take. */
  @nowarn("cat=deprecation")
  private def setMaxTokens(builder: ChatCompletionCreateParams.Builder, maxTokens: Long): Unit =
    builder.maxTokens(maxTokens)

  /**
   * A client for the OpenAI API (or Requesty, or another base URL the OpenAI SDK can call), or why one cannot be
   * built: a config `OpenAIConfig.validate` refuses, or anything the SDK client's construction fails on, is a
   * `Left`, never an exception. `options.httpClient` is ignored: this client sends its requests through the SDK.
   *
   * @param config  the API key or workload identity, model and base URL.
   * @param options the metrics collector and exchange logging of the client; neither by default.
   */
  def apply(config: OpenAIConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[OpenAIClient] =
    OpenAIConfig
      .validate(config)
      .flatMap(valid => Try(new OpenAIClient(valid, options.metrics, options.exchangeLogging)).toResult)

  /**
   * A client for an Azure OpenAI deployment, or why one cannot be built: anything the SDK client's construction
   * fails on is a `Left`, never an exception. `options.httpClient` is ignored: this client sends its requests
   * through the SDK.
   *
   * @param config  the key or credential, deployment, endpoint and API version.
   * @param options the metrics collector and exchange logging of the client; neither by default.
   */
  def azure(config: AzureConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[OpenAIClient] =
    Try(new OpenAIClient(config, options.metrics, options.exchangeLogging)).toResult
}

private[provider] object OpenAIClientTransport {

  /**
   * The SDK options carrying `timeout`, or none when the section sets no value, in which case the
   * SDK's own default applies, as before the `timeouts` block existed.
   *
   * The timeout goes on each call rather than on the SDK client, because the client's timeout is one
   * value for every call and covers a streamed response in full: a short `request` timeout set there
   * would also cut every stream, and `request` and `stream` are separate settings.
   */
  private[provider] def requestOptions(
    timeout: Option[scala.concurrent.duration.FiniteDuration]
  ): Option[RequestOptions] =
    timeout.map(t => RequestOptions.builder().timeout(java.time.Duration.ofNanos(t.toNanos)).build())

  /** `validate()`'s request waits ten seconds at most. */
  private val ValidationOptions: RequestOptions =
    RequestOptions.builder().timeout(java.time.Duration.ofSeconds(10)).build()

  /**
   * A transport over an `openai-java` client, closing it with the transport.
   *
   * @param timeouts the section's `timeouts`: `request` bounds a completion, `stream` a streamed one
   */
  def sdk(client: SdkClient, timeouts: ProviderTimeouts = ProviderTimeouts.default): OpenAIClientTransport =
    new OpenAIClientTransport {
      private val requestOpts = requestOptions(timeouts.request)
      private val streamOpts  = requestOptions(timeouts.stream)

      override def createChatCompletion(params: ChatCompletionCreateParams): ChatCompletion =
        requestOpts.fold(client.chat().completions().create(params))(o => client.chat().completions().create(params, o))

      override def createResponse(params: ResponseCreateParams): Response =
        requestOpts.fold(client.responses().create(params))(o => client.responses().create(params, o))

      override def createResponseStream(params: ResponseCreateParams): StreamResponse[ResponseStreamEvent] =
        streamOpts.fold(client.responses().createStreaming(params))(o => client.responses().createStreaming(params, o))

      override def createChatCompletionStream(
        params: ChatCompletionCreateParams
      ): StreamResponse[ChatCompletionChunk] =
        streamOpts.fold(client.chat().completions().createStreaming(params))(o =>
          client.chat().completions().createStreaming(params, o)
        )

      override def retrieveModel(model: String): Unit = client.models().retrieve(model, ValidationOptions): Unit

      override def listModels(): Unit = client.models().list(ValidationOptions): Unit

      override def close(): Unit = client.close()
    }

  /**
   * OpenAI, Requesty or any OpenAI-compatible base URL: a bearer API key, the configured
   * organisation, and requests to `<baseUrl>/chat/completions`.
   */
  def openAI(config: OpenAIConfig): OpenAIClientTransport = {
    // A config built with `apply` or a `with*` setter skipped `fromValues`: `OpenAIClient.apply` refuses it as a
    // ConfigurationError, and every constructor here, so an exchanged OpenAI token never goes to another provider.
    OpenAIConfig.validate(config).left.foreach(error => throw new IllegalArgumentException(error.message))
    config.workloadIdentity match {
      case Some(wi) => sdk(workloadIdentityClient(config, wi), config.timeouts)
      case None =>
        val builder = OpenAIOkHttpClient
          .builder()
          .baseUrl(config.baseUrl.asUrl)
          .organization(config.organization.orNull)
          // One attempt per call: retrying belongs to ReliableClient, whose policy, deadline, breaker and metrics
          // an SDK retry underneath would bypass (#3210).
          .maxRetries(0)
        config.apiKeyProvider match {
          case None => builder.apiKey(config.apiKey.reveal)
          // The SDK asks the credential for its token on each request (#2313).
          case Some(keys) => builder.credential(BearerTokenCredential.create(new RotatingKey(keys)))
        }
        sdk(withNetwork(builder, config.network, config.baseUrl.asUrl).build(), config.timeouts)
    }
  }

  /**
   * The SDK client for workload identity, assembled as `OpenAIOkHttpClient.build` assembles it, but over an HTTP
   * client that registers each request's bearer ([[RegisteringBearer]]). The SDK exchanges the identity token and
   * sends the access token itself; its workload-identity layer wraps the HTTP client given here, so the requests
   * this client sees already carry that token.
   *
   * Mirrored by hand from `OpenAIOkHttpClient.Builder.build()` in openai-java 4.69.3 (`Versions.openaiJava`): the
   * OkHttp client with the SDK's default `Timeout`, its proxy, proxy authenticator and SSL socket factory/trust
   * manager, then `ClientOptions` with the base URL, organization and workload identity. Re-check this against
   * `build()` whenever openai-java is bumped: a setting `build()` gains is silently missing here.
   */
  private def workloadIdentityClient(config: OpenAIConfig, wi: OpenAIWorkloadIdentity): SdkClient = {
    val http = OkHttpClient.builder().timeout(Timeout.default())
    applyNetwork(config.network, config.baseUrl.asUrl)(
      http.proxy(_),
      http.proxyAuthenticator(_),
      (factory, trust) => http.sslSocketFactory(factory).trustManager(trust)
    )
    workloadIdentitySdk(config, wi, http.build())
  }

  /** [[workloadIdentityClient]] over `base`, the HTTP client every request (the token exchange too) goes out on. */
  private[provider] def workloadIdentitySdk(
    config: OpenAIConfig,
    wi: OpenAIWorkloadIdentity,
    base: SdkHttpClient
  ): SdkClient =
    new OpenAIClientImpl(
      ClientOptions
        .builder()
        .httpClient(new RegisteringBearer(base))
        .baseUrl(config.baseUrl.asUrl)
        .organization(config.organization.orNull)
        .workloadIdentity(sdkWorkloadIdentity(wi))
        .maxRetries(0) // one attempt per call; ReliableClient retries (#3210)
        .build()
    )

  /**
   * Registers the bearer token of each request before passing it on, through its own [[TokenGenerations]], so an
   * error body echoing a workload-identity access token the SDK obtained is scrubbed.
   */
  final private[provider] class RegisteringBearer(next: SdkHttpClient) extends SdkHttpClient {
    private val generations = new TokenGenerations

    private def register(request: com.openai.core.http.HttpRequest): Unit =
      request
        .headers()
        .values("Authorization")
        .asScala
        .collect { case value if value.regionMatches(true, 0, "Bearer ", 0, 7) => value.drop(7).trim }
        .foreach(generations.rotate)

    override def execute(
      request: com.openai.core.http.HttpRequest,
      options: RequestOptions
    ): com.openai.core.http.HttpResponse = {
      register(request)
      next.execute(request, options)
    }

    override def executeAsync(
      request: com.openai.core.http.HttpRequest,
      options: RequestOptions
    ): CompletableFuture[com.openai.core.http.HttpResponse] = {
      register(request)
      next.executeAsync(request, options)
    }

    override def close(): Unit = next.close()
  }

  /**
   * Routes the SDK's OkHttp client as `network` says: through its proxy unless `baseUrl`'s host bypasses it,
   * answering the proxy's challenge with its Basic credentials, and trusting its extra CAs (with the JDK's) and
   * presenting its client certificate. [[HttpNetworkSettings.default]] leaves the builder as it was.
   *
   * TLS material that cannot be read is thrown as an `IllegalArgumentException`, which `OpenAIClient.apply`
   * returns as a `Left`; `Llm4sConfig` has already opened the stores of a config it loaded.
   */
  private[provider] def withNetwork(
    builder: OpenAIOkHttpClient.Builder,
    network: HttpNetworkSettings,
    baseUrl: String
  ): OpenAIOkHttpClient.Builder = {
    applyNetwork(network, baseUrl)(
      builder.proxy(_),
      builder.proxyAuthenticator(_),
      (factory, trust) => builder.sslSocketFactory(factory).trustManager(trust)
    )
    builder
  }

  /** [[withNetwork]] over any builder, given its proxy, proxy-authenticator and TLS setters. */
  private def applyNetwork(network: HttpNetworkSettings, baseUrl: String)(
    proxy: java.net.Proxy => Any,
    proxyAuthenticator: ProxyAuthenticator => Any,
    tls: (javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager) => Any
  ): Unit = {
    HttpNetwork.proxyForUrl(network, baseUrl).foreach { p =>
      proxy(p)
      network.proxy.flatMap(_.credentials).foreach { case (user, password) =>
        proxyAuthenticator(ProxyAuthenticator.basic(user, password.reveal))
      }
    }
    HttpNetwork
      .tlsMaterial(network.tls)
      .fold(
        error => throw new IllegalArgumentException(error.message),
        _.foreach(material => tls(material.sslContext.getSocketFactory, material.trustManager))
      )
  }

  /**
   * The key `keys` holds now, for each request (#2313). A failure to get it rides through the SDK in an
   * [[IdentityTokenException]], so it reaches the caller as the `LLMError` it was; a provider that throws fails the
   * request the same way, with an `AuthenticationError` naming the exception's class.
   */
  final private[provider] class RotatingKey(keys: ApiKeyProvider) extends java.util.function.Supplier[String] {
    override def get(): String =
      CachingAccessTokenProvider
        .guarded(keys.current())
        .fold(error => throw new IdentityTokenException(error), _.asKey)
  }

  /** Carries a failure to read the identity token through the SDK, which only understands exceptions. */
  final private class IdentityTokenException(val error: LLMError)
      extends RuntimeException(error.message, null, false, false)

  /** Starts each task on a new virtual thread; nothing to shut down. */
  private val IdentityTokenExecutor: Executor =
    (task: Runnable) => Thread.ofVirtual().name("llm4s-openai-identity-token").start(task): Unit

  /** The identity-token failure somewhere in `e`'s cause chain, if any; a cause cycle is walked once. */
  private[provider] def identityTokenFailure(e: Throwable): Option[LLMError] = {
    val seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Throwable, java.lang.Boolean]())
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(c => c != null && seen.add(c))
      .collectFirst { case failure: IdentityTokenException => failure.error }
  }

  /** The SDK's workload identity for `wi`: a JWT subject token read from `wi.identityToken` on each exchange. */
  private[provider] def sdkWorkloadIdentity(wi: OpenAIWorkloadIdentity): WorkloadIdentity = {
    val source = IdentityTokenProvider.from(wi.identityToken)
    // Each subject token is registered before the SDK sends it, so an exchange error quoting it is scrubbed.
    val subjects = new TokenGenerations
    val subject = new SubjectTokenProvider {
      override def tokenType(): SubjectTokenType = SubjectTokenType.JWT

      // The SDK's callback contract is exceptions. The error rides inside one, whatever the SDK wraps it
      // in, and `mapError` takes it back out, so a missing token file stays an AuthenticationError.
      override def getToken(httpClient: SdkHttpClient, jsonMapper: JsonMapper): String =
        source
          .current()
          .fold(
            error => throw new IdentityTokenException(error),
            token => {
              subjects.rotate(token.reveal)
              token.reveal
            }
          )

      // The read is blocking file I/O: it runs on a virtual thread, not on the common pool.
      override def getTokenAsync(httpClient: SdkHttpClient, jsonMapper: JsonMapper): CompletableFuture[String] =
        CompletableFuture.supplyAsync(() => getToken(httpClient, jsonMapper), IdentityTokenExecutor)
    }
    val builder = WorkloadIdentity
      .builder()
      .identityProviderId(wi.identityProviderId)
      .serviceAccountId(wi.serviceAccountId)
      .provider(subject)
    wi.clientId.foreach(id => builder.clientId(id.reveal))
    builder.build()
  }

  /**
   * Azure OpenAI: an `api-key` header - its key asked of `apiKeyProvider` per request when that is set - or, with
   * `tokenProvider` set, a Microsoft Entra ID bearer token - and requests to
   * `<endpoint>/openai/deployments/<model>/chat/completions?api-version=<apiVersion>`,
   * where `model` is the deployment name - the URL the Azure SDK built.
   *
   * The path mode is set rather than left to the SDK's host-name detection, so an endpoint on
   * a custom domain (an API Management gateway, a private endpoint) is still treated as Azure,
   * as it was before.
   *
   * An endpoint ending in `/openai/v1` is Azure's newer unified ("v1") API, which takes the
   * model in the request body and is not versioned by date: there the `api-version` parameter
   * is sent only when `apiVersion` was set to something other than the default.
   */
  def azure(config: AzureConfig): OpenAIClientTransport = {
    val pathMode = azureUrlPathMode(config.endpoint.asUrl)
    val builder = OpenAIOkHttpClient
      .builder()
      .baseUrl(config.endpoint.asUrl)
      .azureUrlPathMode(pathMode)
      .maxRetries(0) // one attempt per call; ReliableClient retries (#3210)
    if (pathMode == AzureUrlPathMode.LEGACY || config.apiVersion != AzureConfig.DEFAULT_API_VERSION)
      builder.azureServiceVersion(azureServiceVersion(config.apiVersion))
    // The bearer goes through the same OkHttp client as the key would: the section's proxy and TLS apply to both.
    def transport(): OpenAIClientTransport =
      sdk(withNetwork(builder, config.network, config.endpoint.asUrl).build(), config.timeouts)
    (config.tokenProvider, config.apiKeyProvider) match {
      case (None, None) =>
        builder.credential(AzureApiKeyCredential.create(config.apiKey.reveal))
        transport()
      case (None, Some(keys)) =>
        val key = new RotatingAzureKey(keys)
        builder.credential(key.credential)
        key.refreshing(transport())
      case (Some(tokens), _) =>
        val bearer = new EntraIdBearer(tokens)
        builder.credential(BearerTokenCredential.create(bearer))
        bearer.invalidatingOnRejection(transport())
    }
  }

  /**
   * Azure's `api-key` header from `keys`, asked before each request (#2477), so a rotated key is sent without
   * rebuilding the client. The SDK reads the header from an [[AzureApiKeyCredential]] when it prepares each request,
   * and takes no supplier for it, so the credential is updated - through the SDK's own `update` - before each call.
   * Updates are serialised and made only when the key differs, so a slower call never puts back a key the provider
   * has since replaced. A failure to get the key rides through the SDK in an [[IdentityTokenException]], so it
   * reaches the caller as the `LLMError` it was; a provider that throws fails the request with an
   * `AuthenticationError` naming the exception's class.
   */
  final private[provider] class RotatingAzureKey(keys: ApiKeyProvider) {
    // A non-blank placeholder (the SDK refuses a blank key); never sent, as each call sets the current key first.
    private val azureKey = AzureApiKeyCredential.create("llm4s-api-key-provider").asInstanceOf[AzureApiKeyCredential]

    /** The credential to give the SDK builder. */
    def credential: com.openai.credential.Credential = azureKey

    // Not `synchronized`: `keys` may fetch from a secret store, and a caller waiting behind that fetch must stay
    // interruptible, with no virtual thread's carrier pinned. An interrupt reaches the caller as a `CancelledError`.
    private val lock = new java.util.concurrent.locks.ReentrantLock()

    private def refresh(): Unit = {
      lock.lockInterruptibly()
      Using.resource((() => lock.unlock()): AutoCloseable) { _ =>
        val key = CachingAccessTokenProvider
          .guarded(keys.current())
          .fold(error => throw new IdentityTokenException(error), _.asKey)
        if (azureKey.apiKey() != key) azureKey.update(key): Unit
      }
    }

    def refreshing(underlying: OpenAIClientTransport): OpenAIClientTransport =
      new OpenAIClientTransport {
        override def createChatCompletion(params: ChatCompletionCreateParams): ChatCompletion = {
          refresh()
          underlying.createChatCompletion(params)
        }
        override def createChatCompletionStream(
          params: ChatCompletionCreateParams
        ): StreamResponse[ChatCompletionChunk] = {
          refresh()
          underlying.createChatCompletionStream(params)
        }
        override def createResponse(params: ResponseCreateParams): Response = {
          refresh()
          underlying.createResponse(params)
        }
        override def createResponseStream(params: ResponseCreateParams): StreamResponse[ResponseStreamEvent] = {
          refresh()
          underlying.createResponseStream(params)
        }
        override def retrieveModel(model: String): Unit = { refresh(); underlying.retrieveModel(model) }
        override def listModels(): Unit                 = { refresh(); underlying.listModels() }
        override def close(): Unit                      = underlying.close()
      }
  }

  /**
   * Microsoft Entra ID's bearer token for each request (#2274), from `tokens`, which caches and refreshes
   * it. A failure to get one rides through the SDK in an [[IdentityTokenException]], so it reaches the
   * caller as the `LLMError` it was. When the service answers 401 the token it rejected is reported
   * to `tokens`, so the next request fetches a new one rather than sending it again.
   */
  final private[provider] class EntraIdBearer(tokens: AccessTokenProvider) extends java.util.function.Supplier[String] {
    private val lastIssued = new java.util.concurrent.atomic.AtomicReference[String]()
    // The provider may be the caller's own code: each token is registered here, before the SDK sends it.
    private val generations = new TokenGenerations

    override def get(): String = {
      val token = tokens.current().fold(error => throw new IdentityTokenException(error), _.reveal)
      generations.rotate(token)
      lastIssued.set(token)
      token
    }

    private def rejected[A](call: => A): A =
      Try(call).fold(
        {
          case unauthorized: UnauthorizedException =>
            Option(lastIssued.get()).foreach(issued => tokens.invalidate(Secret.unregistered(issued)))
            throw unauthorized
          case other => throw other
        },
        identity
      )

    def invalidatingOnRejection(underlying: OpenAIClientTransport): OpenAIClientTransport =
      new OpenAIClientTransport {
        override def createChatCompletion(params: ChatCompletionCreateParams): ChatCompletion =
          rejected(underlying.createChatCompletion(params))
        override def createChatCompletionStream(
          params: ChatCompletionCreateParams
        ): StreamResponse[ChatCompletionChunk] =
          rejected(underlying.createChatCompletionStream(params))
        override def createResponse(params: ResponseCreateParams): Response = rejected(
          underlying.createResponse(params)
        )
        override def createResponseStream(params: ResponseCreateParams): StreamResponse[ResponseStreamEvent] =
          rejected(underlying.createResponseStream(params))
        override def retrieveModel(model: String): Unit = rejected(underlying.retrieveModel(model))
        override def listModels(): Unit                 = rejected(underlying.listModels())
        override def close(): Unit                      = underlying.close()
      }
  }

  private[provider] def azureUrlPathMode(endpoint: String): AzureUrlPathMode =
    if (endpoint.trim.stripSuffix("/").endsWith("/openai/v1")) AzureUrlPathMode.UNIFIED
    else AzureUrlPathMode.LEGACY

  /**
   * The `api-version` for an `apiVersion` setting, which may be in either of two forms: the
   * Azure SDK's enum-constant name (`V2025_01_01_PREVIEW`, the form `AzureConfig.DEFAULT_API_VERSION`
   * uses), or the wire value itself (`2025-01-01-preview`, the form the docs show). Both map to
   * the same version.
   */
  private[provider] def azureServiceVersion(apiVersion: String): AzureOpenAIServiceVersion =
    AzureOpenAIServiceVersion.fromString(azureApiVersionWire(apiVersion))

  /** The wire form of an `apiVersion` setting given in either form (see [[azureServiceVersion]]). */
  private[provider] def azureApiVersionWire(apiVersion: String): String = {
    val trimmed = apiVersion.trim
    if (trimmed.matches("(?i)v\\d{4}_\\d{2}_\\d{2}(_[a-z]+)?"))
      trimmed.drop(1).replace('_', '-').toLowerCase(java.util.Locale.ROOT)
    else trimmed
  }
}
