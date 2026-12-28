package org.llm4s.llmconnect.provider
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.annotation.Stable

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.config.{
  AuthenticationConfig,
  AuthenticationType,
  IdentityTokenConfig,
  InMemoryProfileConfigProvider,
  ProfileConfig
}
import com.anthropic.core.{ ObjectMappers, RequestOptions }
import com.anthropic.core.http.ProxyAuthenticator
import com.anthropic.models.messages.{
  Base64ImageSource,
  Base64PdfSource,
  ContentBlock,
  ContentBlockParam,
  DocumentBlockParam,
  ImageBlockParam,
  PlainTextSource,
  Message,
  MessageCreateParams,
  MessageDeltaUsage,
  MessageParam,
  OutputConfig,
  RawMessageStreamEvent,
  RedactedThinkingBlockParam,
  StopReason,
  TextBlockParam,
  ThinkingBlockParam,
  ThinkingConfigAdaptive,
  ThinkingConfigDisabled,
  ThinkingConfigEnabled,
  Tool,
  ToolResultBlockParam,
  ToolUseBlockParam,
  UrlImageSource,
  UrlPdfSource,
  Usage,
  WebSearchTool20250305
}
import org.llm4s.media.{ ImageMediaType, MediaSource, MediaType }

import scala.collection.mutable
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.BaseLifecycleLLMClient
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.config.{ AnthropicConfig, AnthropicWorkloadIdentity, ProviderConfig }
import org.llm4s.llmconnect.model.*
import org.llm4s.llmconnect.auth.{ ApiKeyProvider, CachingAccessTokenProvider }
import org.llm4s.llmconnect.provider.ProviderResultOps.*
import org.llm4s.llmconnect.streaming.*
import org.llm4s.model.{
  AdjustmentLog,
  ModelCapabilities,
  ModelMetadata,
  ModelRegistryService,
  TransformationResult,
  UnmappedOptions
}
import org.llm4s.security.{ KnownSecrets, TokenGenerations }
import org.llm4s.toolapi.{ RawJsonSchema, ToolFunction }
import org.llm4s.types.Result
import org.llm4s.error.{
  AuthenticationError,
  ContentFilteredError,
  LLMError,
  NetworkError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  TroubleshootingLinks,
  UnknownError,
  ValidationError
}
import org.llm4s.util.{ BoundedJson, Redaction }
import org.llm4s.http.{ HttpNetwork, HttpNetworkSettings }

import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.{ Failure, Success, Try, Using }

/**
 * [[LLMClient]] implementation for Anthropic Claude models.
 *
 * Uses the official Anthropic Java SDK (`AnthropicOkHttpClient`) for all
 * API calls. SDK exceptions are mapped to the appropriate [[org.llm4s.error.LLMError]]
 * subtypes before being returned.
 *
 * == Message format adaptations ==
 *
 * The Anthropic Messages API differs from the OpenAI convention in several
 * ways that this client handles transparently:
 *
 *  - **Default system prompt**: if the conversation contains no
 *    `SystemMessage`, the client injects `"You are Claude, a helpful AI
 *    assistant."` automatically. Supply an explicit `SystemMessage` to
 *    override this.
 *
 *  - **Tool calls as content blocks**: an `AssistantMessage`'s tool calls
 *    are sent as `tool_use` blocks after its text, and each `ToolMessage`
 *    answering one as a `tool_result` block, consecutive results sharing
 *    one user turn. A tool call with no `ToolMessage` in the conversation
 *    is left out (Anthropic rejects an unanswered `tool_use`), and a
 *    `ToolMessage` whose call is not in the conversation - after pruning,
 *    say - is sent as user text prefixed `"[Tool result for <toolCallId>]: "`,
 *    followed by its media blocks.
 *
 *  - **Content parts**: user messages and tool results send text; PNG, JPEG,
 *    GIF and WebP images by URL or inline; PDFs by URL or inline; and inline
 *    plain text as a `text` document. Any other part - a provider file, another
 *    image or document type, plain text by URL - fails the request with
 *    `UnsupportedContentPartError` before anything is sent.
 *
 *  - **Thinking replayed**: an `AssistantMessage`'s signed thinking blocks
 *    and redacted thinking go back first in its turn, unchanged and in
 *    order, as extended thinking with tool use requires. Unsigned thinking
 *    (from another provider) is left out, since Anthropic rejects a thinking
 *    block without a signature. Returned sealed thinking is bound to the
 *    request, and replayed only while the conversation before it is unchanged
 *    (Anthropic rejects a block whose earlier history, system prompt or tools
 *    changed); otherwise it goes unsealed (see `ThinkingReplay`).
 *
 *  - **Schema sanitisation**: OpenAI-specific fields (`strict`,
 *    `additionalProperties`) are stripped from tool schemas before sending,
 *    because Anthropic's API rejects them.
 *
 * == Extended thinking ==
 *
 * `CompletionOptions.thinking` and `reasoning` become the request's `thinking`
 * (`disabled`, `adaptive` or a `budget_tokens` budget) and `output_config.effort`,
 * according to the model's registry capabilities (see `AnthropicThinking`); what
 * could not be sent as asked is reported on `Completion.adjustments`. A
 * `reasoning`-only request sends the level's budget as it always has, except to a
 * model that rejects a budget, which is sent adaptive thinking at that effort. A
 * budget is fitted to `[1024, maxTokens - 1]`, the Anthropic API's range. The
 * response's `thinking` and `redacted_thinking` blocks - streamed or not - become
 * the returned message's [[org.llm4s.llmconnect.model.AssistantMessage.thinking]],
 * each thinking block with its `signature`, so that a later request can send them back.
 *
 * == Output limit ==
 *
 * The Anthropic API requires `max_tokens`. An explicit `CompletionOptions.maxTokens` is sent as given. With none,
 * the default follows the model (`AnthropicMaxTokens`): a streamed request asks for the model's maximum output
 * tokens, from the model registry; a non-streamed one for the same capped at 16,000, which a reply can be
 * generated within the SDK's 10-minute request timeout; a model the registry does not know gets 8,192. It was 2048
 * for every model until 0.7.0.
 *
 * @param config  `AnthropicConfig` carrying the API key, model name, and base URL.
 * @param metrics Receives per-call latency and token-usage events.
 *                Defaults to `MetricsCollector.noop`.
 *
 * Build one with the companion's factory, or let `LLMConnect.getClient` build it from a named section: the
 * constructor is not public, so that an option can be added without breaking a caller, and the class is final.
 */
@Stable
final class AnthropicClient private[provider] (
  config: AnthropicConfig,
  protected val metrics: org.llm4s.metrics.MetricsCollector = org.llm4s.metrics.MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  // Store config for budget calculations
  private val providerConfig: ProviderConfig = config

  // The workload-identity ids, which an error built from a remote reply must not repeat; the key is a Secret.
  AnthropicClient.registerCredentials(config)

  // A config built with `apply` or a `with*` setter skipped `fromValues`: `apply` refuses it as a
  // ConfigurationError, and the constructor here, so a plain-http baseUrl never receives the identity token.
  AnthropicConfig.validate(config).left.foreach(error => throw new IllegalArgumentException(error.message))
  AnthropicClient.checkTokenFile(config).left.foreach(error => throw new IllegalArgumentException(error.message))

  // Initialize Anthropic client
  private val client = {
    // One attempt per call: retrying belongs to ReliableClient, whose policy, deadline, breaker and metrics an SDK
    // retry underneath would bypass (#3210).
    val builder = AnthropicOkHttpClient.builder().baseUrl(config.baseUrl.asUrl).maxRetries(0)
    config.workloadIdentity match {
      case None =>
        config.apiKeyProvider match {
          case None => builder.apiKey(config.apiKey.reveal)
          // The SDK sends a fixed key; the interceptor replaces it with the provider's on each request (#2313).
          case Some(keys) =>
            builder
              .apiKey(AnthropicClient.RotatingKey.Placeholder)
              .addInterceptor(new AnthropicClient.RotatingKey(keys))
        }
      case Some(wi) =>
        val auth = AuthenticationConfig
          .builder()
          .`type`(AuthenticationType.OIDC_FEDERATION)
          .federationRuleId(wi.federationRuleId)
          .identityToken(IdentityTokenConfig.builder().source("file").path(wi.identityTokenFile.toString).build())
        wi.serviceAccountId.foreach(auth.serviceAccountId)
        val profile = ProfileConfig
          .builder()
          .authentication(auth.build())
          .baseUrl(config.baseUrl.asUrl)
          .organizationId(wi.organizationId)
        wi.workspaceId.foreach(profile.workspaceId)
        builder
          .configurationProvider(InMemoryProfileConfigProvider.of(profile.build()))
          // The SDK exchanges the identity token and sends the access token itself: this sees each request after
          // the SDK has added its bearer, and registers it before it is sent.
          .addInterceptor(new AnthropicClient.RegisteringBearer)
    }
    // the section's extra headers (#3133); AnthropicConfig.validate has refused one that carries the credential
    config.headers.foreach((name, value) => builder.putHeader(name, value))
    AnthropicClient.withNetwork(builder, config.network, config.baseUrl.asUrl).build()
  }

  // The timeout goes on each call, not on the SDK client: the client's timeout is one value for every
  // call and covers a streamed response in full, so a short `request` there would cut every stream.
  // With no `request` in the section the SDK's own default applies, as before the `timeouts` block existed.
  private val requestOptions: Option[RequestOptions] =
    config.timeouts.request.map(t => RequestOptions.builder().timeout(java.time.Duration.ofNanos(t.toNanos)).build())
  // With no `stream` in the section a stream has no overall limit, only the SDK's idle (read) timeout between two
  // events: the SDK's default call timeout (10 minutes) would cut a long generation partway (#3133).
  private val streamOptions: RequestOptions =
    config.timeouts.stream.fold(AnthropicClient.UnboundedStream)(t =>
      RequestOptions.builder().timeout(java.time.Duration.ofNanos(t.toNanos)).build()
    )

  protected def clientDescription: String = s"Anthropic client for model ${config.model}"
  protected def provider: ProviderId      = ProviderId("anthropic")
  private def providerName: String        = provider.asString
  protected def modelName: ModelName      = config.model

  // sealed thinking is replayed only to the provider and model id it was produced by (see ReplayOrigin)
  private val replayOrigin = ReplayOrigin(providerName, config.model.asString)

  // an SDK failure as an LLMError; a model-not-found error names the model this client asked for (#3132)
  private def failure(
    e: Throwable,
    timeout: Option[scala.concurrent.duration.FiniteDuration] = None,
    operation: String = "completion"
  ): LLMError =
    HttpErrorMapper.naming(AnthropicClient.mapErrorWithin(e, timeout, operation), config.model.asString)

  // what the transformer dropped goes on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(providerName)

  override def complete(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    // Transform options and messages for model-specific constraints
    TransformationResult
      .transform(
        config.model,
        options,
        conversation.messages,
        AnthropicModelRules.transformer(registryService),
        dropUnsupported = true
      )
      // a part Anthropic cannot take fails the request here, before anything is sent
      .flatMap(t => AnthropicClient.checkParts(provider, t.messages).map(_ => t))
      // a tool schema Anthropic cannot take fails the request here too (#2903)
      .flatMap(t => anthropicTools(t.options).map(tools => (t, tools)))
      .flatMap { (transformed, tools) =>
        // Create message parameters builder
        val paramsBuilder = MessageCreateParams
          .builder()
          .model(config.model.asString)

        // max_tokens is required by the API: the caller's, or the model's default (AnthropicMaxTokens)
        val maxTokens = transformed.options.maxTokens.getOrElse(defaultMaxTokens(streaming = false))
        paramsBuilder.maxTokens(maxTokens)

        // thinking and effort, from the model's capabilities (RFC 0008; see AnthropicThinking)
        AnthropicThinking
          .belowMaxTokens(
            AnthropicThinking.plan(config.model.asString, transformed.options, maxTokens, capabilities),
            maxTokens
          )
          .map(thinkingPlan => (transformed, tools, paramsBuilder, thinkingPlan))
      }
      .flatMap { (transformed, tools, paramsBuilder, thinkingPlan) =>
        val transformedConversation = conversation.withMessages(transformed.messages)
        val formatPlan              = AnthropicStructuredOutput.plan(config.model.asString, transformed.options)
        applyThinking(paramsBuilder, thinkingPlan, formatPlan)
        val samplingAdjustments = applySamplingParameters(paramsBuilder, transformed.options, thinkingPlan.thinks)
        val tierAdjustments =
          AnthropicServiceTier.applyTo(paramsBuilder, config.model, transformed.options, capabilities, config.headers)
        val adjustments =
          transformed.adjustments ++ samplingAdjustments ++ thinkingPlan.adjustments ++ formatPlan.adjustments ++
            AnthropicPromptCache.requested(transformed.options) ++ tierAdjustments ++
            UnmappedOptions.penalties(AnthropicClient.NoPenalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        // the conversation so far, through the top-level breakpoint Anthropic places on the last block it can cache
        AnthropicPromptCache
          .control(transformed.options, PromptCache.Scope.Conversation)
          .foreach(paramsBuilder.cacheControl)

        // Add tools if specified
        addTools(paramsBuilder, tools, transformed.options)
        addWebSearch(paramsBuilder)

        // Add messages from conversation
        // a format sent natively needs no instruction in the system prompt
        addMessagesToParams(
          transformedConversation,
          paramsBuilder,
          if (formatPlan.native) transformed.options.withResponseFormat(None) else transformed.options
        )

        // Build the parameters: a conversation with no turn to send is a Left, not the SDK's exception (#3125)
        AnthropicClient.built(paramsBuilder).map(params => (transformed, adjustments, params))
      }
      .flatMap { (transformed, adjustments, messageParams) =>
        val requestBody = serializeRequestBody(messageParams)

        val messageService = client.messages()
        // Make API call; a turn the service paused (a long web search) is resumed, its replies joined (#3133)
        val attempt = AnthropicClient
          .throughPauses(messageParams) { params =>
            Try(requestOptions.fold(messageService.create(params))(messageService.create(params, _))).toEither.left
              .map(failure(_, config.timeouts.request, "completion"))
          }
          .map(rounds => (AnthropicClient.joined(rounds), rounds))
        // sealed thinking is bound to the request it answers, so it is replayed only while that holds
        val result = attempt
          .flatMap { (response, rounds) =>
            convertFromAnthropicResponse(response).map { completion =>
              completion.withEstimatedCost(completion.usage.flatMap(usage => estimatedRoundCost(rounds, usage)))
            }
          }
          .flatMap(AnthropicClient.refused)
          // RFC 0009, Part 3: a reply `max_tokens` cut while it made a call runs no call
          .flatMap(ToolCallRules.checked)
          .map(c =>
            c.withMessage(ThinkingReplay.bind(replayOrigin, c.message, transformed.messages, transformed.options))
              .withAdjustments(adjustments ++ answeredCache(transformed.options, c.usage))
          )
        val responseBody = attempt.toOption.map((response, _) => serializeResponseBody(response))
        recordingExchange(startedAt, requestBody)(result)(responseBody)
      }
  }

  /*
curl https://api.anthropic.com/v1/messages \
     --header "x-api-key: $ANTHROPIC_API_KEY" \
     --header "anthropic-version: 2023-06-01" \
     --header "content-type: application/json" \
     --data \
'{
    "model": "claude-3-7-sonnet-20250219",
    "max_tokens": 1024,
    "tools": [{
        "name": "get_weather",
        "description": "Get the current weather in a given location",
        "input_schema": {
          "type":"object",
          "properties":{
            "location":{"type":"string","description":"City and country e.g. Bogotá, Colombia"},
            "units":{"type":"string","description":"Units the temperature will be returned in.","enum":["celsius","fahrenheit"]}
          },
          "additionalProperties": {}
        }
    }],
    "messages": [{"role": "user", "content": "What is the weather like in San Francisco?"}]
}'
   */
  override def streamComplete(conversation: Conversation, options: CompletionOptions = CompletionOptions())(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    // Transform options and messages for model-specific constraints
    TransformationResult
      .transform(
        config.model,
        options,
        conversation.messages,
        AnthropicModelRules.transformer(registryService),
        dropUnsupported = true
      )
      // a part Anthropic cannot take fails the request here, before anything is sent
      .flatMap(t => AnthropicClient.checkParts(provider, t.messages).map(_ => t))
      // a tool schema Anthropic cannot take fails the request here too (#2903)
      .flatMap(t => anthropicTools(t.options).map(tools => (t, tools)))
      .flatMap { (transformed, tools) =>
        // Build parameters
        val paramsBuilder = MessageCreateParams
          .builder()
          .model(config.model.asString)

        // max_tokens is required by the API: the caller's, or the model's default (AnthropicMaxTokens)
        val maxTokens = transformed.options.maxTokens.getOrElse(defaultMaxTokens(streaming = true))
        paramsBuilder.maxTokens(maxTokens)

        // thinking and effort, from the model's capabilities (RFC 0008; see AnthropicThinking)
        AnthropicThinking
          .belowMaxTokens(
            AnthropicThinking.plan(config.model.asString, transformed.options, maxTokens, capabilities),
            maxTokens
          )
          .map(thinkingPlan => (transformed, tools, paramsBuilder, thinkingPlan))
      }
      .flatMap { (transformed, tools, paramsBuilder, thinkingPlan) =>
        val transformedConversation = conversation.withMessages(transformed.messages)
        val formatPlan              = AnthropicStructuredOutput.plan(config.model.asString, transformed.options)
        applyThinking(paramsBuilder, thinkingPlan, formatPlan)
        val samplingAdjustments = applySamplingParameters(paramsBuilder, transformed.options, thinkingPlan.thinks)
        val tierAdjustments =
          AnthropicServiceTier.applyTo(paramsBuilder, config.model, transformed.options, capabilities, config.headers)
        val adjustments =
          transformed.adjustments ++ samplingAdjustments ++ thinkingPlan.adjustments ++ formatPlan.adjustments ++
            AnthropicPromptCache.requested(transformed.options) ++ tierAdjustments ++
            UnmappedOptions.penalties(AnthropicClient.NoPenalties, transformed.options)
        adjustmentLog.record(config.model.asString, adjustments)
        // the conversation so far, through the top-level breakpoint Anthropic places on the last block it can cache
        AnthropicPromptCache
          .control(transformed.options, PromptCache.Scope.Conversation)
          .foreach(paramsBuilder.cacheControl)

        // Add tools if specified
        addTools(paramsBuilder, tools, transformed.options)
        addWebSearch(paramsBuilder)
        // Add messages from conversation
        // a format sent natively needs no instruction in the system prompt
        addMessagesToParams(
          transformedConversation,
          paramsBuilder,
          if (formatPlan.native) transformed.options.withResponseFormat(None) else transformed.options
        )
        // Build the parameters: a conversation with no turn to send is a Left, not the SDK's exception (#3125)
        AnthropicClient.built(paramsBuilder).map(params => (transformed, adjustments, params))
      }
      .flatMap { (transformed, adjustments, messageParams) =>
        val requestBody = serializeRequestBody(messageParams)

        // Create accumulator for building the final completion
        val accumulator = StreamingAccumulator(config.model)
        // the sources the streamed text blocks cite, each once, in order
        val citations                        = mutable.LinkedHashSet.empty[Citation]
        var currentMessageId: Option[String] = None
        // keyed by the round (a paused turn resumed is a further round, #3133) and the content-block index in it
        val blockIndexToToolId = mutable.Map.empty[(Int, Long), String]
        // thinking blocks by round and content-block index, so each keeps its own text and signature
        val thinkingBlocks = mutable.TreeMap.empty[(Int, Long), AnthropicClient.StreamedThinking]
        val rawStream      = StringBuilder()
        // the stop_reason `message_delta` reported, and the characters of answer text streamed
        var stopReason = Option.empty[String]
        var textLength = 0
        // whether `message_stop` came: a stream without it was cut off, and is no reply (RFC 0009, rule 1)
        var stopped = false
        // the input counts reported so far, so promptTokens stays the whole input when a delta repeats only some
        var streamedInput = AnthropicClient.StreamedInput()
        // the tier `message_start`'s usage names (#2746)
        var servedTier = Option.empty[ServiceTier]
        // the model `message_start` names, as `complete` reports the reply's (#3133)
        var servedModel = Option.empty[ModelName]
        // A turn the service paused (`pause_turn`, a long web search) is resumed by a further request, a round,
        // that sends the paused content back (#3133): the round, the content of the paused rounds, the usage they
        // billed, and this round's output and 1-hour cache-write counts
        var round          = 0
        var pausedContent  = Vector.empty[ContentBlock]
        var earlierUsage   = Option.empty[TokenUsage]
        var earlierCost    = Option(BigDecimal(0))
        var earlierFast    = false
        var roundFast      = false
        var roundOutput    = 0
        var roundLongCache = Option.empty[Int]
        // this round's usage in full, for the sum over rounds
        def roundUsage: TokenUsage =
          TokenUsage(
            promptTokens = streamedInput.total,
            completionTokens = roundOutput,
            totalTokens = 0,
            cachedTokens = Some(streamedInput.cacheRead).filter(_ > 0),
            cacheCreationTokens = Some(streamedInput.cacheWrite).filter(_ > 0),
            longCacheCreationTokens = roundLongCache
          )

        // Process the stream
        val attempt = Try {
          val messageService = client.messages()
          var params         = messageParams
          var resuming       = true
          while (resuming) {
            stopped = false
            stopReason = None
            streamedInput = AnthropicClient.StreamedInput()
            roundOutput = 0
            roundFast = false
            roundLongCache = None
            // the round's reply as the SDK assembles it, whose content a paused round sends back
            val roundMessage = com.anthropic.helpers.MessageAccumulator.create()
            var assembled    = true
            var pausedRound  = Option.empty[Message]
            Using.resource(
              messageService.createStreaming(params, streamOptions)
            ) { streamResponse =>
              import scala.jdk.StreamConverters._
              val stream: Iterator[RawMessageStreamEvent] = streamResponse.stream().toScala(Iterator)
              stream.foreach { event =>
                rawStream.append(serializeStreamEvent(event)).append('\n')
                if (assembled) assembled = Try(roundMessage.accumulate(event)).isSuccess
                // Process different event types using the event's accessor methods
                // Check for message start event
                val messageStartOpt = event.messageStart()
                if (messageStartOpt != null && messageStartOpt.isPresent) {
                  val msgStart = messageStartOpt.get()
                  currentMessageId = Some(msgStart.message().id())
                  val usage = msgStart.message().usage()
                  servedTier = AnthropicServiceTier.served(usage)
                  AnthropicServiceTier.reportedFast(usage._additionalProperties()).foreach(fast => roundFast = fast)
                  servedModel = Try(msgStart.message().model().asString()).toOption.filter(_.nonEmpty).map(ModelName(_))
                }

                // Check for content block delta event
                val contentDeltaOpt = event.contentBlockDelta()
                if (contentDeltaOpt != null && contentDeltaOpt.isPresent) {
                  val contentDelta = contentDeltaOpt.get()
                  val delta        = contentDelta.delta()

                  // Handle text content delta
                  Try(delta.text()).foreach { textOpt =>
                    if (textOpt != null && textOpt.isPresent) {
                      val textDelta = textOpt.get()
                      val text      = textDelta.text()
                      if (text != null && text.nonEmpty) {
                        textLength += text.length
                        val chunk = StreamedChunk(
                          id = currentMessageId.getOrElse(""),
                          contentDelta = Some(text),
                          toolCallDelta = None,
                          finishReason = None
                        )
                        accumulator.addChunk(chunk)
                        onChunk(chunk)
                      }
                    }
                  }

                  // Handle thinking content delta
                  Try(delta.thinking()).foreach { thinkingOpt =>
                    if (thinkingOpt != null && thinkingOpt.isPresent) {
                      val thinkingDelta = thinkingOpt.get()
                      val thinkingText  = thinkingDelta.thinking()
                      if (thinkingText != null && thinkingText.nonEmpty) {
                        thinkingBlocks
                          .getOrElseUpdate((round, contentDelta.index()), AnthropicClient.StreamedThinking())
                          .text
                          .append(thinkingText)
                        val chunk = StreamedChunk(
                          id = currentMessageId.getOrElse(""),
                          contentDelta = None,
                          toolCallDelta = None,
                          finishReason = None,
                          thinkingDelta = Some(thinkingText)
                        )
                        accumulator.addChunk(chunk)
                        onChunk(chunk)
                      }
                    }
                  }

                  // The signature closes a thinking block; it is needed to send the block back
                  Try(delta.signature()).foreach { signatureOpt =>
                    if (signatureOpt != null && signatureOpt.isPresent) {
                      val signature = signatureOpt.get().signature()
                      if (signature != null && signature.nonEmpty)
                        thinkingBlocks
                          .getOrElseUpdate((round, contentDelta.index()), AnthropicClient.StreamedThinking())
                          .signature = Some(signature)
                    }
                  }

                  // A citation of the text block being streamed, from a web search the model ran
                  Try(delta.citations()).foreach { citationsOpt =>
                    if (citationsOpt != null && citationsOpt.isPresent) {
                      val c = citationsOpt.get().citation()
                      AnthropicWebSearch
                        .citation(c.webSearchResultLocation(), c.searchResultLocation())
                        .foreach(citations += _)
                    }
                  }

                  // Handle input_json_delta for tool call arguments
                  Try(delta.inputJson()).foreach { inputJsonOpt =>
                    if (inputJsonOpt != null && inputJsonOpt.isPresent) {
                      val fragment   = inputJsonOpt.get().partialJson()
                      val toolCallId = blockIndexToToolId.getOrElse((round, contentDelta.index()), "")
                      if (fragment != null && fragment.nonEmpty && toolCallId.nonEmpty) {
                        val chunk = StreamedChunk(
                          id = currentMessageId.getOrElse(""),
                          contentDelta = None,
                          toolCallDelta =
                            Some(ToolCall(id = ToolCallId(toolCallId), name = "", arguments = ujson.Str(fragment))),
                          finishReason = None
                        )
                        accumulator.addChunk(chunk)
                        onChunk(chunk)
                      }
                    }
                  }
                }

                val contentStartOpt = event.contentBlockStart()
                if (contentStartOpt != null && contentStartOpt.isPresent) {
                  val contentStart = contentStartOpt.get()
                  val block        = contentStart.contentBlock()
                  if (block.isThinking) {
                    thinkingBlocks.getOrElseUpdate((round, contentStart.index()), AnthropicClient.StreamedThinking())
                  } else if (block.isRedactedThinking) {
                    thinkingBlocks((round, contentStart.index())) =
                      AnthropicClient.StreamedThinking(redacted = Some(block.asRedactedThinking().data()))
                  }
                  if (block.isToolUse) {
                    val toolUse = block.asToolUse()
                    blockIndexToToolId((round, contentStart.index())) = toolUse.id()
                    val chunk = StreamedChunk(
                      id = currentMessageId.getOrElse(""),
                      contentDelta = None,
                      toolCallDelta =
                        Some(ToolCall(id = ToolCallId(toolUse.id()), name = toolUse.name(), arguments = ujson.Obj())),
                      finishReason = None
                    )
                    accumulator.addChunk(chunk)
                    onChunk(chunk)
                  }
                }

                // `message_delta` carries the stop_reason; `message_stop` ends the message
                event
                  .messageDelta()
                  .toScala
                  .foreach { delta =>
                    Try(delta.usage()).toOption
                      .flatMap(usage => AnthropicServiceTier.reportedFast(usage._additionalProperties()))
                      .foreach(fast => roundFast = fast)
                    AnthropicClient
                      .rawStopReason(delta.delta().stopReason())
                      .foreach(reason => stopReason = Some(reason))
                  }

                val messageStopOpt = event.messageStop()
                if (messageStopOpt != null && messageStopOpt.isPresent) {
                  stopped = true
                  // a paused turn is resumed while continuations remain and the SDK could assemble the round's content
                  if (stopReason.contains(AnthropicClient.PauseTurn) && round < AnthropicClient.MaxPauseContinuations)
                    pausedRound = Option.when(assembled)(Try(roundMessage.message()).toOption).flatten
                }
                // a refusal ends in an error, not a finish: no chunk says the reply finished; nor does a round resumed
                if (
                  messageStopOpt != null && messageStopOpt.isPresent && !stopReason.contains(AnthropicClient.Refusal) &&
                  pausedRound.isEmpty
                ) {
                  val chunk = StreamedChunk(
                    id = currentMessageId.getOrElse(""),
                    contentDelta = None,
                    toolCallDelta = None,
                    finishReason = Some(stopReason.fold(FinishReason.Unknown)(AnthropicClient.finishReason))
                  )
                  accumulator.addChunk(chunk)
                  onChunk(chunk)
                }

                AnthropicClient.streamedUsage(event) match {
                  case Success(usage) =>
                    usage.foreach { u =>
                      streamedInput = streamedInput.update(u)
                      if (u.completionTokens > 0) roundOutput = u.completionTokens
                      u.longCacheCreationTokens.foreach(c => roundLongCache = Some(c))
                      earlierUsage match {
                        case None => accumulator.updateUsage(u.withPromptTokens(streamedInput.total))
                        // a resumed round: every round's usage so far, each continuation billing the input again
                        case Some(earlier) => accumulator.updateUsage(AnthropicClient.plus(earlier, roundUsage))
                      }
                    }
                  case Failure(e) =>
                    logger.warn(
                      s"Keeping the streamed usage counts so far: ${e.getClass.getSimpleName}: ${e.getMessage}"
                    )
                }
              }
            }
            pausedRound match {
              case Some(paused) if stopped =>
                pausedContent = pausedContent ++ paused.content().asScala
                earlierUsage = Some(earlierUsage.fold(roundUsage)(AnthropicClient.plus(_, roundUsage)))
                earlierCost = earlierCost.flatMap(total => estimatedCost(roundUsage, roundFast).map(total + _))
                earlierFast = earlierFast || roundFast
                params = AnthropicClient.resumed(messageParams, pausedContent)
                round += 1
              case _ => resuming = false
            }
          }
        }.toEither.left
          .map(failure(_, config.timeouts.stream, "stream"))
          // an `error` event throws in the SDK, mapped above; a stream that ends with neither is cut off
          .filterOrElse(_ => stopped, AnthropicClient.unfinished(config.baseUrl.asUrl))

        // Return the accumulated completion; a refusal fails the stream, as it fails `complete`, the text already
        // delivered staying delivered
        val result = attempt.flatMap(_ =>
          accumulator.toCompletion
            .flatMap(c =>
              stopReason
                .filter(_ == AnthropicClient.Refusal)
                .map(reason => AnthropicClient.filtered(reason, textLength, c.usage))
                .toLeft(c)
            )
            .map { c =>
              val cost = c.usage.flatMap { usage =>
                if (!earlierFast && !roundFast) estimatedCost(usage, fast = false)
                else
                  for {
                    earlier <- earlierCost
                    last    <- estimatedCost(if (round == 0) usage else roundUsage, roundFast)
                  } yield earlier + last
              }
              // the accumulator knows only the thinking text; the blocks carry their signatures
              val message =
                if (thinkingBlocks.isEmpty) c.message
                else c.message.withThinking(thinkingBlocks.values.map(_.toBlock).toSeq)
              c
                .withMessage(ThinkingReplay.bind(replayOrigin, message, transformed.messages, transformed.options))
                .withEstimatedCost(cost)
                .withCitations(citations.toList)
                .withAdjustments(adjustments ++ answeredCache(transformed.options, c.usage))
                .withServedTier(servedTier)
                .withModel(servedModel.getOrElse(c.model))
            }
        )

        recordingExchange(startedAt, requestBody)(result)(
          successResponse = Some(rawStream.result()),
          failureResponse = Option.when(rawStream.nonEmpty)(rawStream.result())
        )
      }
  }

  override def contextWindow: Int = providerConfig.contextWindow

  override def reserveCompletion: Int = providerConfig.reserveCompletion

  /**
   * Asks for the configured model with the Models API (`GET /v1/models/<model>`), through the SDK client and with
   * the credential a message is sent with. `Right(())` means the endpoint answered, took the credential and has
   * the model. A refused key is an `AuthenticationError` and an unknown model the `ServiceError` 404 a message
   * gets.
   */
  override def validate(): Result[Unit] = validateNotClosed.flatMap { _ =>
    Try(client.models().retrieve(config.model.asString, AnthropicClient.ValidationOptions)).toEither.left
      .map(failure(_))
      .map(_ => ())
  }

  private lazy val modelMetadata: Option[ModelMetadata] = registryService.lookup(config.model).toOption
  private lazy val fastMultiplier: Option[Double] =
    modelMetadata.flatMap(metadata => ModelRegistryService.fastMultiplier(registryService, metadata.modelId))

  private def estimatedCost(usage: TokenUsage, fast: Boolean): Option[BigDecimal] = {
    val standard = CostEstimator.estimateFromMetadata(modelMetadata, usage)
    if (fast)
      for {
        cost       <- standard
        multiplier <- fastMultiplier
      } yield cost * BigDecimal.decimal(multiplier)
    else standard
  }

  private def estimatedRoundCost(rounds: Vector[Message], usage: TokenUsage): Option[BigDecimal] = {
    // The original aggregate estimate applies when none of the rounds reports Fast.
    val roundUsages = rounds.map { round =>
      Try(round.usage()).toOption.map { reported =>
        (reported, AnthropicServiceTier.reportedFast(reported._additionalProperties()).contains(true))
      }
    }
    if (!roundUsages.exists(_.exists(_._2))) estimatedCost(usage, fast = false)
    else
      roundUsages.foldLeft(Option(BigDecimal(0))) { (earlier, round) =>
        for {
          total <- earlier
          pair  <- round
          (reported, fast) = pair
          tokens <- Try(AnthropicClient.tokenUsage(reported)).toOption
          cost   <- estimatedCost(tokens, fast)
        } yield total + cost
      }
  }

  /**
   * This client's model's capabilities, looked up once (the registry is a static snapshot): the registry's, with
   * what the model's name says where the registry is silent or does not know the id ([[AnthropicModelRules]]).
   */
  private lazy val capabilities: Option[ModelCapabilities] =
    AnthropicModelRules.capabilities(
      config.model.asString,
      modelMetadata.map(_.capabilities)
    )

  /** The registry's maximum output tokens for this client's model, looked up once; `None` for a model it does not know. */
  private lazy val modelMaxOutput: Option[Int] =
    modelMetadata.flatMap(_.maxOutputTokens)

  /** The `max_tokens` of a request whose caller set none: see [[AnthropicMaxTokens]]. */
  private def defaultMaxTokens(streaming: Boolean): Int =
    AnthropicMaxTokens.default(modelMaxOutput, streaming)

  /** Puts `plan`'s `thinking`, and its `output_config.effort` with `format`'s `output_config.format`, on the request. */
  private def applyThinking(
    builder: MessageCreateParams.Builder,
    plan: AnthropicThinking.Plan,
    format: AnthropicStructuredOutput.Plan
  ): Unit = {
    plan.thinking.foreach {
      case AnthropicThinking.Mode.Disabled => builder.thinking(ThinkingConfigDisabled.builder().build())
      case AnthropicThinking.Mode.Adaptive => builder.thinking(ThinkingConfigAdaptive.builder().build())
      case AnthropicThinking.Mode.Enabled(budgetTokens) =>
        builder.thinking(ThinkingConfigEnabled.builder().budgetTokens(budgetTokens.toLong).build())
    }
    if (plan.effort.isDefined || format.native) {
      val outputConfig = OutputConfig.builder()
      plan.effort.foreach(effort => outputConfig.effort(OutputConfig.Effort.of(effort)))
      format.format.foreach(f => outputConfig.format(f))
      builder.outputConfig(outputConfig.build())
    }
  }

  // Add messages from conversation to the parameters builder
  private[provider] def addMessagesToParams(
    conversation: Conversation,
    paramsBuilder: MessageCreateParams.Builder,
    options: CompletionOptions
  ): Unit = {
    // every system message, in order: each is its own system block (#3125)
    val systems = mutable.ListBuffer.empty[String]

    // a tool_use goes out only with its tool_result, in the user turn straight after it, and a
    // tool_result only right after its tool_use: Anthropic rejects either without the other, and a
    // result that a user message or a later turn separates from its call
    // sealed thinking goes back only while the history before it is the one it was produced after;
    // any other is unsealed here (see ThinkingReplay)
    val messages = ThinkingReplay.replayable(replayOrigin, conversation.messages, options)
    val pairing  = ToolResultPairing.of(messages)

    // a run of tool messages becomes one user turn: the paired results first, as Anthropic requires,
    // then any unpaired ones as text
    val pendingResults = mutable.ListBuffer.empty[ContentBlockParam]
    val pendingTexts   = mutable.ListBuffer.empty[ContentBlockParam]
    def flushResults(): Unit =
      if (pendingResults.nonEmpty || pendingTexts.nonEmpty) {
        val blocks = (pendingResults ++ pendingTexts).toList
        paramsBuilder.addMessage(
          MessageParam.builder().role(MessageParam.Role.USER).contentOfBlockParams(blocks.asJava).build()
        )
        pendingResults.clear()
        pendingTexts.clear()
      }

    // Process messages in order
    messages.zipWithIndex.foreach {
      case (SystemMessage(content), _) =>
        systems += content

      case (um: UserMessage, _) =>
        flushResults()
        um.parts match {
          case Seq(ContentPart.Text(text)) => paramsBuilder.addUserMessage(text)
          case parts =>
            paramsBuilder.addMessage(
              MessageParam
                .builder()
                .role(MessageParam.Role.USER)
                .contentOfBlockParams(PartEncoding.withoutBlankText(parts).map(AnthropicClient.userPart).asJava)
                .build()
            )
        }

      case (original: AssistantMessage, index) =>
        flushResults()
        // only the paired calls; dropping one unseals the thinking, which then stays out
        val am             = pairing.replayable(index, original)
        val calls          = am.toolCalls
        val text           = am.text.filter(_.nonEmpty)
        val sealedThinking = AnthropicClient.thinkingBlockParams(am.thinking)
        if (calls.isEmpty && text.isEmpty) {
          // nothing to send: every tool call went unanswered, and thinking cannot stand alone
        } else if (sealedThinking.isEmpty && calls.isEmpty) {
          // a plain text turn; one whose every tool call went unanswered keeps only its text
          text.foreach(t => paramsBuilder.addAssistantMessage(t))
        } else {
          val blocks = sealedThinking ++
            text.map(t => ContentBlockParam.ofText(TextBlockParam.builder().text(t).build())).toList ++
            calls.map(AnthropicClient.toolUseBlockParam)
          paramsBuilder.addMessage(
            MessageParam.builder().role(MessageParam.Role.ASSISTANT).contentOfBlockParams(blocks.asJava).build()
          )
        }

      case (tm: ToolMessage, index) if pairing.resultPaired(index) =>
        val result = ToolResultBlockParam.builder().toolUseId(tm.toolCallId.asString)
        tm.parts match {
          case Seq(ContentPart.Text(text)) => result.content(text)
          case parts =>
            result.contentOfBlocks(PartEncoding.withoutBlankText(parts).map(AnthropicClient.toolPart).asJava)
        }
        pendingResults += ContentBlockParam.ofToolResult(result.build())

      case (tm: ToolMessage, _) =>
        // no tool_use it can answer here (pruned, or not straight before it), so it goes as text,
        // followed by its media as blocks of the same user turn
        // followed by its parts in their own order, so each caption stays beside its media
        if (!tm.parts.exists(ContentPart.isMedia))
          pendingTexts += ContentBlockParam.ofText(
            TextBlockParam.builder().text(s"[Tool result for ${tm.toolCallId}]: ${tm.content}").build()
          )
        else {
          pendingTexts += ContentBlockParam.ofText(
            TextBlockParam.builder().text(s"[Tool result for ${tm.toolCallId}]:").build()
          )
          pendingTexts ++= PartEncoding.withoutBlankText(tm.parts).map(AnthropicClient.userPart)
        }
    }
    flushResults()

    // No system prompt is sent when the conversation has none (#3125), except a structured-output request's JSON
    // instruction, which is appended once, to the last system block.
    val blocks = systems.toList match {
      case Nil  => jsonInstruction(options).toList
      case some => some.init :+ appendJsonInstruction(some.last, options)
    }
    setSystem(paramsBuilder, blocks, options)
  }

  /**
   * Sets the system prompt: each of `blocks` as its own text block, the last with a `cache_control` breakpoint when
   * `options` caches the system prompt. A single uncached block is sent as a plain string, and no blocks send none.
   */
  private def setSystem(
    paramsBuilder: MessageCreateParams.Builder,
    blocks: List[String],
    options: CompletionOptions
  ): Unit = {
    val control = AnthropicPromptCache.control(options, PromptCache.Scope.System)
    (blocks, control) match {
      case (Nil, _)           => ()
      case (List(only), None) => paramsBuilder.system(only)
      case _ =>
        val params = blocks.zipWithIndex.map { (text, index) =>
          val block = TextBlockParam.builder().text(text)
          control.filter(_ => index == blocks.size - 1).foreach(block.cacheControl)
          block.build()
        }
        paramsBuilder.systemOfTextBlockParams(params.asJava)
    }
  }

  /** `options`' tools as Anthropic's, or the first that cannot be one. */
  private def anthropicTools(options: CompletionOptions): Result[Seq[Tool]] =
    options.tools.foldLeft[Result[Vector[Tool]]](Right(Vector.empty)) { (acc, tool) =>
      acc.flatMap(tools => convertToolToAnthropicTool(tool).map(tools :+ _))
    }

  /** Adds the tools, the last with a `cache_control` breakpoint when `options` caches the tools. */
  private def addTools(
    paramsBuilder: MessageCreateParams.Builder,
    tools: Seq[Tool],
    options: CompletionOptions
  ): Unit = {
    val control = AnthropicPromptCache.control(options, PromptCache.Scope.Tools)
    tools.zipWithIndex.foreach { (tool, index) =>
      val last = index == tools.size - 1
      paramsBuilder.addTool(control.filter(_ => last).fold(tool)(c => tool.toBuilder().cacheControl(c).build()))
    }
  }

  /** The after-the-call report of a prompt cache that cached nothing, logged once like the rest. */
  private def answeredCache(options: CompletionOptions, usage: Option[TokenUsage]): List[RequestAdjustment] = {
    val report = AnthropicPromptCache.answered(options, usage)
    adjustmentLog.record(config.model.asString, report)
    report
  }

  private[provider] def appendJsonInstruction(system: String, options: CompletionOptions): String =
    jsonInstruction(options).fold(system)(instruction => s"$system\n\n$instruction")

  /** The instruction a structured-output request adds to the system prompt, if `options` asks for JSON. */
  private def jsonInstruction(options: CompletionOptions): Option[String] =
    options.responseFormat.map {
      case ResponseFormat.Json =>
        "You MUST respond with valid JSON only. No prose, no markdown, no explanation — only the raw JSON object."
      case js: ResponseFormat.JsonSchema =>
        val schemaStr = js.schema.render()
        s"You MUST respond with valid JSON only, conforming exactly to this schema:\n$schemaStr\nNo prose, no markdown, no explanation — only the raw JSON object."
    }

  /**
   * Convert a ToolFunction to Anthropic's Tool format: the tool's whole JSON schema becomes `input_schema`, its
   * `required` lists and every other keyword with it (#2903).
   *
   * A derived schema has the OpenAI-only `strict` and `additionalProperties` stripped, at every level. A
   * `Schema.raw` one is sent as written. Anthropic takes only an object schema (`"type": "object"`); any other
   * is a `ValidationError` naming the tool, and nothing is sent.
   */
  private[provider] def convertToolToAnthropicTool(toolFunction: ToolFunction[_]): Result[Tool] = {
    val schema: ujson.Value = toolFunction.schema match {
      case raw: RawJsonSchema => raw.json
      case derived            =>
        // a copy: the rendering is sanitised in place
        val json = ujson.copy(derived.toJsonSchema(false))
        json.objOpt.foreach { obj =>
          obj.remove("strict")
          obj.remove("additionalProperties")
        }
        stripAdditionalProperties(json)
        json
    }
    schema match {
      case obj: ujson.Obj if obj.value.get("type").contains(ujson.Str("object")) =>
        Try {
          val inputSchema = ObjectMappers.jsonMapper().readValue(obj.render(), classOf[Tool.InputSchema]).validate()
          Tool.builder().name(toolFunction.name).description(toolFunction.description).inputSchema(inputSchema).build()
        }.toEither.left.map(e =>
          ValidationError(
            "tools",
            s"tool '${toolFunction.name}': its schema is not a valid input_schema: ${e.getMessage}"
          )
        )
      case _ =>
        Left(
          ValidationError(
            "tools",
            s"tool '${toolFunction.name}': Anthropic takes only an object schema (\"type\": \"object\") as a tool's input_schema"
          )
        )
    }
  }

  /**
   * Recursively strip 'additionalProperties' from all levels of a JSON schema.
   * This ensures compatibility with providers that don't support OpenAI-specific schema extensions.
   */
  private[provider] def stripAdditionalProperties(json: ujson.Value): Unit =
    json match {
      case obj: ujson.Obj =>
        obj.value.remove("additionalProperties")
        obj.value.get("properties").foreach(props => props.obj.values.foreach(stripAdditionalProperties))
        obj.value.get("items").foreach(stripAdditionalProperties)
        Seq("anyOf", "oneOf", "allOf").foreach { key =>
          obj.value.get(key).foreach(arr => arr.arr.foreach(stripAdditionalProperties))
        }
      case _ =>
    }

  // Convert Anthropic response to our model; a Left when a tool_use block's input cannot be taken
  private def convertFromAnthropicResponse(response: Message): Result[Completion] = extractToolCalls(response).map {
    toolCalls =>
      val contentBlocks = response.content().asScala.toList

      // Extract text content
      val textContent: Option[String] = {
        val texts = contentBlocks.filter(_.isText).map(_.asText().text())
        if (texts.nonEmpty) Some(texts.mkString) else None
      }

      // Extended thinking: every thinking block with its signature, and redacted thinking, in order
      val thinking: Seq[ThinkingBlock] = contentBlocks.flatMap { block =>
        if (block.isThinking) {
          val t = block.asThinking()
          Some(ThinkingBlock.Text(t.thinking(), Try(t.signature()).toOption.filter(_.nonEmpty)))
        } else if (block.isRedactedThinking) Some(ThinkingBlock.Redacted(block.asRedactedThinking().data()))
        else None
      }

      val message = AssistantMessage(text = textContent, toolCalls = toolCalls, thinking = thinking)

      // Extract token usage, including thinking tokens if available
      val usage = response.usage()

      val tokenUsage = AnthropicClient.tokenUsage(usage)

      // Create completion
      Completion(
        id = response.id(),
        model = ModelName(response.model().asString()),
        created = Instant.now(),
        message = message,
        usage = Some(tokenUsage),
        citations = AnthropicWebSearch.citations(contentBlocks),
        servedTier = AnthropicServiceTier.served(usage),
        finishReason = AnthropicClient
          .rawStopReason(response.stopReason())
          .fold(FinishReason.Unknown)(
            AnthropicClient.finishReason
          )
      )
  }

  /** Anthropic's server-side web search tool, on every request when the config's `webSearch` is set. */
  private def addWebSearch(paramsBuilder: MessageCreateParams.Builder): Unit =
    if (config.webSearch) paramsBuilder.addTool(WebSearchTool20250305.builder().build()): Unit

  private def malformedToolCall(detail: String): ProcessingError =
    ProcessingError("anthropic-tool-calls", s"malformed tool call: $detail")

  /**
   * The tool calls of a response, in order: one per `tool_use` block, or a Left for the first whose input
   * cannot be taken. The block's `input` is the model's own JSON. The SDK's parser admits it up to about
   * 1,000 levels of nesting, which is past the 512 the library handles: an object that deep would overflow
   * the stack when it is rendered back to Anthropic in the next turn, or into a log line or error message,
   * once per level (#1562). So the input is measured against the same bound as every other model-written
   * JSON before it is parsed, and one over it is a malformed call, as it is for the Ollama client.
   */
  private def extractToolCalls(response: Message): Result[Seq[ToolCall]] =
    response.content().asScala.toList.filter(_.isToolUse).foldLeft[Result[Vector[ToolCall]]](Right(Vector.empty)) {
      (calls, cb) =>
        val toolUse = cb.asToolUse()
        val input   = ObjectMappers.jsonMapper().writeValueAsString(toolUse._input())
        calls.flatMap { taken =>
          BoundedJson.read(input) match {
            case Right(arguments: ujson.Obj) =>
              Right(taken :+ ToolCall(id = ToolCallId(toolUse.id()), name = toolUse.name(), arguments = arguments))
            // an input that is not an object is never passed on (RFC 0009, Part 3)
            case Right(_) => Left(malformedToolCall(s"'${toolUse.name()}': the input is not a JSON object"))
            case Left(BoundedJson.TooDeep()) =>
              Left(malformedToolCall(s"arguments are nested more than ${BoundedJson.MaxDepth} levels deep"))
            case Left(e) => Left(malformedToolCall(e.message))
          }
        }
    }

  private def serializeStreamEvent(event: RawMessageStreamEvent): String =
    ObjectMappers.jsonMapper().writeValueAsString(event)

  // The sampling parameters. A model that takes none (Claude Opus 4.7 and later, every Claude 5 model: the
  // registry's `supports_sampling_params`, or the model's name, see AnthropicModelRules) has had a set
  // temperature dropped and reported by the request transformer, so `options` carries none for it.
  //
  // Thinking accepts no temperature other than 1, so when the request thinks (a budget or adaptive) a set
  // temperature is left out too (the API then uses its default, 1), and reported.
  //
  // `top_p` is never sent: Anthropic rejects a request that sets both it and a temperature, so the temperature
  // is this client's one sampling control, and a `top_p` the caller set is reported. `top_k` has no option.
  //
  // anthropic-java 2.42 deprecated `temperature`; the models that still take it need it, hence the suppression.
  @scala.annotation.nowarn("cat=deprecation")
  private def applySamplingParameters(
    builder: MessageCreateParams.Builder,
    options: CompletionOptions,
    thinks: Boolean
  ): List[RequestAdjustment] = {
    val temperature = options.temperature match {
      case Some(_) if thinks =>
        val reason = s"${config.model} takes no temperature in a request that thinks"
        List(RequestAdjustment.Dropped(RequestOption.Temperature, reason))
      case Some(t) =>
        builder.temperature(t.doubleValue())
        Nil
      case None => Nil
    }
    val topP = options.topP.toList.map { _ =>
      RequestAdjustment.Dropped(
        RequestOption.TopP,
        "llm4s-anthropic sends no top_p: temperature is its sampling control"
      )
    }
    temperature ++ topP
  }

  override protected def releaseResources(): Unit =
    client.close()

  private[provider] def serializeRequestBody(params: MessageCreateParams): String =
    ObjectMappers.jsonMapper().writeValueAsString(params._body())

  private[provider] def serializeResponseBody(message: Message): String =
    ObjectMappers.jsonMapper().writeValueAsString(message)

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
   * success and failure share the same response body (the body is captured
   * from the SDK call before conversion, so it's available for either outcome).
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
}

object AnthropicClient {

  /** The `stop_reason` of a reply Anthropic's safety classifiers stopped: a `ContentFilteredError` (RFC 0009). */
  private[provider] val Refusal = "refusal"

  /** Why a penalty is reported `Dropped`: the Messages API has no such parameter. */
  private val NoPenalties = "Anthropic's Messages API has no penalty parameters"

  /**
   * A stream's options when the section sets no `timeouts.stream`: no call timeout (OkHttp's `callTimeout(0)`), and
   * the SDK's default read timeout (10 minutes) as the longest wait between two bytes, so a stalled stream still ends.
   */
  private[provider] val UnboundedStream: RequestOptions =
    RequestOptions
      .builder()
      .timeout(
        com.anthropic.core.Timeout
          .builder()
          .request(java.time.Duration.ZERO)
          .read(com.anthropic.core.Timeout.default().read())
          .build()
      )
      .build()

  /** `validate()`'s request waits ten seconds at most. */
  private val ValidationOptions: RequestOptions =
    RequestOptions.builder().timeout(java.time.Duration.ofSeconds(10)).build()

  /**
   * Anthropic's `stop_reason` as a [[FinishReason]] (RFC 0009): `end_turn` and `stop_sequence` are `Stop`, `tool_use`
   * is `ToolCalls`, `max_tokens` and `model_context_window_exceeded` are `Length`, and so is `pause_turn`: the service
   * paused a long server-tool turn (a web search). The client resumes a paused turn itself ([[throughPauses]]), so a
   * reply finishes `pause_turn` only when it was still paused after [[MaxPauseContinuations]] continuations; its text
   * is partial, and an agent reports the run truncated rather than complete (#3133). Any other is kept as `Other`. `refusal` never reaches a `Completion`:
   * [[refused]] makes it an error.
   */
  private[provider] def finishReason(raw: String): FinishReason = raw match {
    case "end_turn" | "stop_sequence"                                  => FinishReason.Stop
    case "tool_use"                                                    => FinishReason.ToolCalls
    case "max_tokens" | "model_context_window_exceeded" | "pause_turn" => FinishReason.Length
    case ""                                                            => FinishReason.Unknown
    case other                                                         => FinishReason.Other(other)
  }

  /** The `stop_reason` as the service sent it, when it sent one. */
  private[provider] def rawStopReason(reason: java.util.Optional[StopReason]): Option[String] =
    Try(reason.toScala.map(_.asString())).toOption.flatten.filter(_.nonEmpty)

  /** The `stop_reason` of a turn the service paused in its server-tool loop (a long web search). */
  private[provider] val PauseTurn = "pause_turn"

  /**
   * How many times one call continues a paused turn before it gives up and returns the turn so far, finished `Length`.
   * Anthropic's guidance is a small fixed limit (5), so a turn that keeps pausing cannot loop for ever.
   */
  private[provider] val MaxPauseContinuations = 5

  /** Whether `message` is a turn the service paused (`stop_reason` `pause_turn`), which a further request resumes. */
  private[provider] def paused(message: Message): Boolean = rawStopReason(message.stopReason()).contains(PauseTurn)

  /**
   * `params` with the paused turn's content so far sent back, unchanged and in order, as the assistant's: the service
   * sees the trailing `server_tool_use` and resumes the turn where it paused. No user message is added.
   */
  private[provider] def resumed(params: MessageCreateParams, pausedContent: Seq[ContentBlock]): MessageCreateParams =
    params.toBuilder
      .addMessage(
        MessageParam
          .builder()
          .role(MessageParam.Role.ASSISTANT)
          .contentOfBlockParams(pausedContent.map(_.toParam()).asJava)
          .build()
      )
      .build()

  /**
   * Calls `call` with `params`, then, while the reply is a paused turn and fewer than [[MaxPauseContinuations]]
   * continuations were made, again with the paused content sent back ([[resumed]]). Returns the replies in order.
   * The first `Left` is returned as it is.
   */
  private[provider] def throughPauses[E](params: MessageCreateParams)(
    call: MessageCreateParams => Either[E, Message]
  ): Either[E, Vector[Message]] = {
    @scala.annotation.tailrec
    def loop(rounds: Vector[Message], next: MessageCreateParams): Either[E, Vector[Message]] =
      call(next) match {
        case Right(m) if paused(m) && rounds.size < MaxPauseContinuations =>
          val all = rounds :+ m
          loop(all, resumed(params, all.flatMap(_.content().asScala)))
        case Right(m)    => Right(rounds :+ m)
        case Left(error) => Left(error)
      }
    loop(Vector.empty, params)
  }

  /**
   * The replies of one turn, paused and resumed, as one reply: every reply's content in order, their usage summed
   * (each continuation bills the whole input again), and the last reply's id, model and `stop_reason`.
   */
  private[provider] def joined(rounds: Seq[Message]): Message =
    if (rounds.size == 1) rounds.head
    else
      rounds.last.toBuilder
        .content(rounds.flatMap(_.content().asScala).asJava)
        // a count the SDK cannot read (it throws on a missing one) leaves the last reply's usage as it is
        .usage(Try(rounds.map(_.usage()).reduce(sumUsage)).getOrElse(rounds.last.usage()))
        .build()

  // two replies' usage added: tokens, prompt-cache reads and writes (and their 5-minute and 1-hour split), and the
  // server-tool requests; the other fields are the later reply's
  private def sumUsage(a: Usage, b: Usage): Usage = {
    // a count the reply leaves out, which the SDK's accessor throws on, as none
    def count(read: => Long): Long = Try(read).getOrElse(0L)
    def opt(x: java.util.Optional[java.lang.Long], y: java.util.Optional[java.lang.Long]): Option[Long] =
      (x.toScala, y.toScala) match {
        case (None, None) => None
        case (p, q)       => Some(p.fold(0L)(_.longValue) + q.fold(0L)(_.longValue))
      }
    val builder = b.toBuilder
      .inputTokens(a.inputTokens() + b.inputTokens())
      .outputTokens(a.outputTokens() + b.outputTokens())
    opt(a.cacheReadInputTokens(), b.cacheReadInputTokens()).foreach(builder.cacheReadInputTokens(_))
    opt(a.cacheCreationInputTokens(), b.cacheCreationInputTokens()).foreach(builder.cacheCreationInputTokens(_))
    (Try(a.cacheCreation().toScala).toOption.flatten, Try(b.cacheCreation().toScala).toOption.flatten) match {
      case (Some(x), Some(y)) =>
        builder.cacheCreation(
          y.toBuilder
            .ephemeral1hInputTokens(count(x.ephemeral1hInputTokens()) + count(y.ephemeral1hInputTokens()))
            .ephemeral5mInputTokens(count(x.ephemeral5mInputTokens()) + count(y.ephemeral5mInputTokens()))
            .build()
        )
      case (Some(x), None) => builder.cacheCreation(x)
      case _               =>
    }
    (Try(a.serverToolUse().toScala).toOption.flatten, Try(b.serverToolUse().toScala).toOption.flatten) match {
      case (Some(x), Some(y)) =>
        builder.serverToolUse(
          y.toBuilder
            .webSearchRequests(count(x.webSearchRequests()) + count(y.webSearchRequests()))
            .webFetchRequests(count(x.webFetchRequests()) + count(y.webFetchRequests()))
            .build()
        )
      case (Some(x), None) => builder.serverToolUse(x)
      case _               =>
    }
    builder.build()
  }

  /** Two counts of one call added, for the rounds of a paused turn resumed; an absent optional count is none. */
  private[provider] def plus(a: TokenUsage, b: TokenUsage): TokenUsage = {
    def opt(x: Option[Int], y: Option[Int]): Option[Int] =
      if (x.isEmpty && y.isEmpty) None else Some(x.getOrElse(0) + y.getOrElse(0))
    TokenUsage(
      promptTokens = a.promptTokens + b.promptTokens,
      completionTokens = a.completionTokens + b.completionTokens,
      totalTokens = a.totalTokens + b.totalTokens,
      thinkingTokens = opt(a.thinkingTokens, b.thinkingTokens),
      cachedTokens = opt(a.cachedTokens, b.cachedTokens),
      cacheCreationTokens = opt(a.cacheCreationTokens, b.cacheCreationTokens),
      longCacheCreationTokens = opt(a.longCacheCreationTokens, b.longCacheCreationTokens)
    )
  }

  /** The error for a reply Anthropic refused after `cutAfterChars` characters of text, with the usage it billed. */
  private[provider] def filtered(reason: String, cutAfterChars: Int, usage: Option[TokenUsage]): ContentFilteredError =
    ContentFilteredError.reply(AnthropicProvider.id, reason, cutAfterChars).withUsage(usage)

  /** A reply whose `stop_reason` is `refusal` as a `ContentFilteredError`; any other reply unchanged. */
  /**
   * The request, or a `ValidationError` when the SDK refuses to build it: a conversation of system messages alone has
   * no `messages`, which the SDK requires (`IllegalStateException`).
   */
  private[provider] def built(builder: MessageCreateParams.Builder): Result[MessageCreateParams] =
    Try(builder.build()).toEither.left.map(e =>
      ValidationError(
        "messages",
        s"Anthropic needs at least one user, assistant or tool message to send (${e.getMessage})"
      )
    )

  private[provider] def refused(c: Completion): Result[Completion] =
    c.finishReason match {
      case FinishReason.Other(Refusal) => Left(filtered(Refusal, c.content.length, c.usage))
      case _                           => Right(c)
    }

  /**
   * Registers the bearer token of each request it passes on, through its own [[TokenGenerations]], so an error
   * body echoing a workload-identity access token the SDK obtained is scrubbed. The SDK's interceptors sit beneath
   * its authorizing layer, so they see the `Authorization` header it adds.
   */
  /**
   * Replaces the `X-Api-Key` the SDK sets with the key `keys` holds now, on every request and retry, so a rotated key
   * is sent without rebuilding the client (#2313). A failure to get the key fails the request with that error
   * ([[RotatingKey.failure]]); a provider that throws fails it with an `AuthenticationError` naming the exception's
   * class.
   */
  final private[provider] class RotatingKey(keys: ApiKeyProvider) extends com.anthropic.core.http.Interceptor {
    private def keyed(request: com.anthropic.core.http.HttpRequest): com.anthropic.core.http.HttpRequest =
      CachingAccessTokenProvider
        .guarded(keys.current())
        .fold(
          error => throw new RotatingKey.KeyFailure(error),
          key => request.toBuilder().replaceHeaders("X-Api-Key", key.asKey).build()
        )

    override def intercept(next: com.anthropic.core.http.HttpClient): com.anthropic.core.http.HttpClient =
      new com.anthropic.core.http.HttpClient {
        override def execute(
          request: com.anthropic.core.http.HttpRequest,
          options: RequestOptions
        ): com.anthropic.core.http.HttpResponse = next.execute(keyed(request), options)
        override def executeAsync(
          request: com.anthropic.core.http.HttpRequest,
          options: RequestOptions
        ): java.util.concurrent.CompletableFuture[com.anthropic.core.http.HttpResponse] =
          Try(keyed(request)).fold(
            java.util.concurrent.CompletableFuture.failedFuture[com.anthropic.core.http.HttpResponse](_),
            next.executeAsync(_, options)
          )
        override def close(): Unit = next.close()
      }
  }

  private[provider] object RotatingKey {

    /** The key the SDK is built with, never sent: [[RotatingKey]] replaces it on every request. */
    val Placeholder: String = "llm4s-api-key-provider"

    /** Carries a failure to get the key through the SDK, which only understands exceptions. */
    final class KeyFailure(val error: LLMError) extends RuntimeException(error.message, null, false, false)

    /** The key failure somewhere in `e`'s cause chain, if any; a cause cycle is walked once. */
    def failure(e: Throwable): Option[LLMError] = {
      val seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Throwable, java.lang.Boolean]())
      Iterator
        .iterate(e)(_.getCause)
        .takeWhile(c => c != null && seen.add(c))
        .collectFirst { case f: KeyFailure => f.error }
    }
  }

  final private[provider] class RegisteringBearer extends com.anthropic.core.http.Interceptor {
    private val generations = new TokenGenerations

    private def register(request: com.anthropic.core.http.HttpRequest): Unit =
      request
        .headers()
        .values("Authorization")
        .asScala
        .collect { case value if value.regionMatches(true, 0, "Bearer ", 0, 7) => value.drop(7).trim }
        .foreach(generations.rotate)

    override def intercept(next: com.anthropic.core.http.HttpClient): com.anthropic.core.http.HttpClient =
      new com.anthropic.core.http.HttpClient {
        override def execute(
          request: com.anthropic.core.http.HttpRequest,
          options: RequestOptions
        ): com.anthropic.core.http.HttpResponse = {
          register(request)
          next.execute(request, options)
        }
        override def executeAsync(
          request: com.anthropic.core.http.HttpRequest,
          options: RequestOptions
        ): java.util.concurrent.CompletableFuture[com.anthropic.core.http.HttpResponse] = {
          register(request)
          next.executeAsync(request, options)
        }
        override def close(): Unit = next.close()
      }
  }

  /**
   * Registers with `KnownSecrets` the workload-identity ids of `config` (federation rule, organisation, service
   * account, workspace), which the SDK sends and its errors may quote. The API key is a `Secret`, registered already.
   */
  private[provider] def registerCredentials(config: AnthropicConfig): Unit =
    config.workloadIdentity.foreach { wi =>
      (Seq(wi.federationRuleId, wi.organizationId) ++ wi.serviceAccountId ++ wi.workspaceId)
        .foreach(KnownSecrets.registerIdentifier)
    }

  /**
   * Routes the SDK's OkHttp client as `network` says: through its proxy unless `baseUrl`'s host bypasses it,
   * answering the proxy's challenge with its Basic credentials, and trusting its extra CAs (with the JDK's) and
   * presenting its client certificate. [[HttpNetworkSettings.default]] leaves the builder as it was.
   *
   * TLS material that cannot be read is thrown as an `IllegalArgumentException`, as the constructor's other
   * refusals are; `Llm4sConfig` has already opened the stores of a config it loaded.
   */
  private[provider] def withNetwork(
    builder: AnthropicOkHttpClient.Builder,
    network: HttpNetworkSettings,
    baseUrl: String
  ): AnthropicOkHttpClient.Builder = {
    HttpNetwork.proxyForUrl(network, baseUrl).foreach { proxy =>
      builder.proxy(proxy)
      network.proxy.flatMap(_.credentials).foreach { case (user, password) =>
        builder.proxyAuthenticator(ProxyAuthenticator.basic(user, password.reveal))
      }
    }
    HttpNetwork
      .tlsMaterial(network.tls)
      .fold(
        error => throw new IllegalArgumentException(error.message),
        _.foreach(tls => builder.sslSocketFactory(tls.sslContext.getSocketFactory).trustManager(tls.trustManager))
      )
    builder
  }

  // ---- content parts ----

  private def imageMediaType(mt: ImageMediaType): Option[Base64ImageSource.MediaType] = mt match {
    case MediaType.Png  => Some(Base64ImageSource.MediaType.IMAGE_PNG)
    case MediaType.Jpeg => Some(Base64ImageSource.MediaType.IMAGE_JPEG)
    case MediaType.Gif  => Some(Base64ImageSource.MediaType.IMAGE_GIF)
    case MediaType.WebP => Some(Base64ImageSource.MediaType.IMAGE_WEBP)
    case _              => None
  }

  /**
   * The media blocks Anthropic takes, in a user turn and in a tool result alike: a PNG, JPEG, GIF or WebP
   * image by URL or inline; a PDF by URL or inline; plain text inline, as its UTF-8 text. A provider file
   * needs the beta Files API, so it is not covered.
   */
  private val media: PartialFunction[ContentPart, Either[ImageBlockParam, DocumentBlockParam]] = {
    case ContentPart.Image(MediaSource.Url(uri), mt) if imageMediaType(mt).isDefined && PartEncoding.isWebUrl(uri) =>
      Left(ImageBlockParam.builder().source(UrlImageSource.builder().url(uri.toString).build()).build())
    case ContentPart.Image(inline: MediaSource.Inline, mt) if imageMediaType(mt).isDefined =>
      Left(
        ImageBlockParam
          .builder()
          .source(
            Base64ImageSource.builder().data(PartEncoding.base64(inline)).mediaType(imageMediaType(mt).get).build()
          )
          .build()
      )
    case ContentPart.Document(MediaSource.Url(uri), MediaType.Pdf) if PartEncoding.isWebUrl(uri) =>
      Right(DocumentBlockParam.builder().source(UrlPdfSource.builder().url(uri.toString).build()).build())
    case ContentPart.Document(inline: MediaSource.Inline, MediaType.Pdf) =>
      Right(
        DocumentBlockParam.builder().source(Base64PdfSource.builder().data(PartEncoding.base64(inline)).build()).build()
      )
    // checkParts has refused bytes that are not UTF-8, so this decodes them exactly
    case ContentPart.Document(inline: MediaSource.Inline, MediaType.PlainText) =>
      val text = new String(PartEncoding.bytes(inline), java.nio.charset.StandardCharsets.UTF_8)
      Right(DocumentBlockParam.builder().source(PlainTextSource.builder().data(text).build()).build())
  }

  /** A part of a user turn as a content block. */
  private[provider] val userPart: PartialFunction[ContentPart, ContentBlockParam] = {
    case ContentPart.Text(text)          => ContentBlockParam.ofText(TextBlockParam.builder().text(text).build())
    case part if media.isDefinedAt(part) => media(part).fold(ContentBlockParam.ofImage, ContentBlockParam.ofDocument)
  }

  /** A part of a tool result as a `tool_result` content block. */
  private[provider] val toolPart: PartialFunction[ContentPart, ToolResultBlockParam.Content.Block] = {
    case ContentPart.Text(text) =>
      ToolResultBlockParam.Content.Block.ofText(TextBlockParam.builder().text(text).build())
    case part if media.isDefinedAt(part) =>
      media(part).fold(ToolResultBlockParam.Content.Block.ofImage, ToolResultBlockParam.Content.Block.ofDocument)
  }

  /** `Right` when every part of `messages` is one Anthropic takes, else the error naming the first that is not. */
  private[provider] def checkParts(
    provider: ProviderId,
    messages: Seq[org.llm4s.llmconnect.model.Message]
  ): Result[Unit] =
    PartEncoding
      .check(provider, messages, userPart, toolPart)
      .flatMap(_ => utf8Documents(messages))

  /**
   * A plain-text document is sent as text, decoded as UTF-8: bytes that are not valid UTF-8 are refused, rather than
   * sent with each malformed sequence replaced, which would change the document.
   */
  private def utf8Documents(messages: Seq[org.llm4s.llmconnect.model.Message]): Result[Unit] =
    messages
      .flatMap {
        case um: UserMessage => um.parts
        case tm: ToolMessage => tm.parts
        case _               => Vector.empty
      }
      .collectFirst {
        case part @ ContentPart.Document(inline: MediaSource.Inline, MediaType.PlainText)
            if scala.util
              .Try(
                java.nio.charset.StandardCharsets.UTF_8
                  .newDecoder()
                  .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                  .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                  .decode(java.nio.ByteBuffer.wrap(PartEncoding.bytes(inline)))
              )
              .isFailure =>
          Left(org.llm4s.error.ValidationError("parts", s"a ${part.kind} part is not valid UTF-8 text"))
      }
      .getOrElse(Right(()))

  /**
   * An SDK failure as an [[org.llm4s.error.LLMError]]. The SDK's exception messages carry the service's
   * reply - or, with workload identity, the federation token endpoint's - which may repeat a credential:
   * every message that becomes part of the error is scrubbed of registered credentials and of credential JSON fields,
   * passed through the general redactor and truncated.
   */
  private[provider] def mapError(e: Throwable): LLMError = mapErrorWithin(e, None, "completion")

  /** [[mapError]], with the section's configured timeout for `operation`: a call that runs into it is a `TimeoutError`. */
  private[provider] def mapErrorWithin(
    e: Throwable,
    timeout: Option[scala.concurrent.duration.FiniteDuration],
    operation: String
  ): LLMError =
    // A failure to get the key from an API key provider is returned as the error it was.
    RotatingKey
      .failure(e)
      .getOrElse(
        SdkErrorMapper
          .timeout(e, timeout, operation)
          .getOrElse(
            // A 401/403, 429 or 404 says the next step and links its troubleshooting entry (#2285).
            TroubleshootingLinks.annotate(mapSdkError(e))
          )
      )

  private def mapSdkError(e: Throwable): LLMError = e match {
    // a reply from the service: the error its type maps to, carrying the reply's status and request id
    case service: com.anthropic.errors.AnthropicServiceException
        if !service.isInstanceOf[com.anthropic.errors.SseException] =>
      HttpErrorMapper.withRequestId(
        mapException(service),
        Try(headerMap(service.headers())).toOption.flatMap(org.llm4s.http.HttpHeaders.requestId)
      )
    case other => mapException(other)
  }

  /** The machine-readable codes of a service reply's body (`not_found_error`, `invalid_request_error`). */
  private def errorCodes(e: com.anthropic.errors.AnthropicServiceException): Set[String] =
    Try(ObjectMappers.jsonMapper().writeValueAsString(e.body())).toOption
      .map(HttpErrorMapper.errorCodes)
      .getOrElse(Set.empty)

  private def mapException(e: Throwable): LLMError = {
    def safe(message: String): String = Redaction.safeBody(Option(message).getOrElse(""), 512)
    e match {
      case e: com.anthropic.errors.UnauthorizedException =>
        AuthenticationError(AnthropicProvider.id, safe(e.getMessage)).withHttpStatus(401)
      // a 403 `permission_error` is the AuthenticationError a streamed one is, and HttpErrorMapper's 403 (#3132)
      case e: com.anthropic.errors.PermissionDeniedException =>
        AuthenticationError(AnthropicProvider.id, safe(e.getMessage), "403")
      // the service's Retry-After, as HttpErrorMapper reads it for the other providers, so ReliableClient waits that long
      case e: com.anthropic.errors.RateLimitException =>
        Left(
          HttpErrorMapper
            .toError(429, "", AnthropicProvider.id, Try(headerMap(e.headers())).getOrElse(Map.empty))
        ).left
          .getOrElse(RateLimitError(AnthropicProvider.id))
      case e: com.anthropic.errors.AnthropicInvalidDataException => ValidationError("input", safe(e.getMessage))
      // the service refused the request - a vendor limit (an image count, a request size) among others: typed, with
      // its message, as HttpErrorMapper maps the other providers' responses
      // except "prompt is too long", which is the typed context-length error a caller reacts to
      case e: com.anthropic.errors.BadRequestException =>
        HttpErrorMapper
          .typed(400, errorCodes(e), safe(e.getMessage), AnthropicProvider.id)
          .getOrElse(ValidationError("request", safe(e.getMessage)).withHttpStatus(400))
      // an `error` event in a stream, after the 200 status: the status its error type stands for, and its message
      case e: com.anthropic.errors.SseException => streamError(e.body())
      // a 404 `not_found_error` naming the model is the typed model-not-found error; any other reply keeps its
      // status, with the Retry-After a 529 or 503 may carry
      case e: com.anthropic.errors.AnthropicServiceException =>
        HttpErrorMapper.typed(e.statusCode(), errorCodes(e), safe(e.getMessage), AnthropicProvider.id).getOrElse {
          val error = ServiceError(e.statusCode(), AnthropicProvider.id, safe(e.getMessage))
          Try(headerMap(e.headers())).toOption
            .flatMap(org.llm4s.http.HttpHeaders.retryAfter(_, java.time.Clock.systemUTC()))
            .fold(error)(error.withRetryAfter)
        }
      // the SDK wraps every I/O failure - a refused connection, a timeout - in one exception: map it by its
      // cause, as OpenAIClient does, so it is a recoverable NetworkError or TimeoutError, not an UnknownError
      case io: com.anthropic.errors.AnthropicIoException if io.getCause != null => mapException(io.getCause)
      case e =>
        SdkErrorMapper(e, AnthropicProvider.id) match {
          case unknown: UnknownError => UnknownError(safe(unknown.message), e)
          case other                 => other
        }
    }
  }

  /**
   * The error a stream's `error` event reports (`{"type":"error","error":{"type":"overloaded_error","message":...}}`;
   * the SDK may hand over the whole event or only its `error` object), mapped as the HTTP status its type stands for
   * would be, so `overloaded_error` is a retryable 529. An unknown type is a 502, retried like a bad gateway.
   */
  private def streamError(body: com.anthropic.core.JsonValue): LLMError = {
    val error = Try(ObjectMappers.jsonMapper().writeValueAsString(body)).toOption
      .flatMap(json => BoundedJson.read(json).toOption)
      .flatMap(_.objOpt)
      .map(event => event.get("error").flatMap(_.objOpt).getOrElse(event))
    val message = error.flatMap(_.get("message")).flatMap(_.strOpt).getOrElse("the stream reported an error")
    val status  = error.flatMap(_.get("type")).flatMap(_.strOpt).flatMap(StreamErrorStatus.get).getOrElse(502)
    HttpErrorMapper.mapStreamError(status, message, AnthropicProvider.id)
  }

  /** The HTTP status each of Anthropic's documented error types stands for. */
  private val StreamErrorStatus: Map[String, Int] = Map(
    "invalid_request_error" -> 400,
    "authentication_error"  -> 401,
    "permission_error"      -> 403,
    "not_found_error"       -> 404,
    "request_too_large"     -> 413,
    "rate_limit_error"      -> 429,
    "api_error"             -> 500,
    "overloaded_error"      -> 529
  )

  /** A stream that ended without `message_stop`: cut off, so a retry may succeed (RFC 0009, rule 1). */
  private[provider] def unfinished(baseUrl: String): NetworkError =
    NetworkError("stream ended without message_stop; the reply is incomplete", None, s"$baseUrl/v1/messages")

  /** The SDK's response headers as the multi-valued map `HttpErrorMapper` reads. */
  private def headerMap(headers: com.anthropic.core.http.Headers): Map[String, Seq[String]] =
    headers.names().asScala.map(name => name -> headers.values(name).asScala.toSeq).toMap

  import org.llm4s.syntax.toResult

  /** A thinking or redacted-thinking block being assembled from a stream. */
  final private[provider] case class StreamedThinking(
    text: StringBuilder = new StringBuilder,
    var signature: Option[String] = None,
    redacted: Option[String] = None
  ) {
    def toBlock: ThinkingBlock =
      redacted.fold[ThinkingBlock](ThinkingBlock.Text(text.toString, signature))(ThinkingBlock.Redacted(_))
  }

  /** A token count the SDK reports as optional (absent, or JSON null) as an `Option[Int]`. */
  /**
   * The input counts a stream has reported so far: Anthropic's `input_tokens`, which leaves out the
   * prompt cache, and the cache reads and writes. `total` is the whole input, what
   * `TokenUsage.promptTokens` means. A count an event leaves out (`0` or `None`) keeps its value.
   */
  final private[provider] case class StreamedInput(input: Int = 0, cacheRead: Int = 0, cacheWrite: Int = 0) {
    def total: Int = input + cacheRead + cacheWrite

    /** These counts updated from `usage`, whose `promptTokens` is Anthropic's raw `input_tokens`. */
    def update(usage: TokenUsage): StreamedInput =
      StreamedInput(
        input = if (usage.promptTokens > 0) usage.promptTokens else input,
        cacheRead = usage.cachedTokens.getOrElse(cacheRead),
        cacheWrite = usage.cacheCreationTokens.getOrElse(cacheWrite)
      )
  }

  private[provider] def optionalCount(count: java.util.Optional[java.lang.Long]): Option[Int] =
    count.toScala.map(_.intValue)

  /**
   * The usage a streamed `message_start` or `message_delta` reports, for
   * `StreamingAccumulator.updateUsage` once [[StreamedInput]] has made `promptTokens` the whole
   * input (here it is Anthropic's raw `input_tokens`), or `None` for any other event. Anthropic sends the input
   * and prompt-cache counts on `message_start`, and the cumulative output count on
   * `message_delta`, which repeats the others only when they changed. A count an event leaves out
   * is `0` or `None`, which `updateUsage` reads as unchanged, and no event states a total. A
   * `Failure` when the SDK cannot read the event's usage (it throws on a missing required count),
   * so the caller decides what an unreadable count costs the stream.
   */
  private[provider] def streamedUsage(event: RawMessageStreamEvent): Try[Option[TokenUsage]] =
    event
      .messageStart()
      .toScala
      .map(start => Try(startUsage(start.message().usage())))
      .orElse(event.messageDelta().toScala.map(delta => Try(deltaUsage(delta.usage())))) match {
      case Some(usage) => usage.map(Some(_))
      case None        => Success(None)
    }

  private def tokenUsage(usage: Usage): TokenUsage = {
    val raw = startUsage(usage)
    // Anthropic's input_tokens leaves out cache reads and writes; promptTokens is the whole input.
    val promptTokens = raw.promptTokens + raw.cachedTokens.getOrElse(0) + raw.cacheCreationTokens.getOrElse(0)
    raw.withPromptTokens(promptTokens).withTotalTokens(promptTokens + raw.completionTokens)
  }

  private def startUsage(usage: Usage): TokenUsage =
    TokenUsage(
      promptTokens = usage.inputTokens().toInt,
      completionTokens = usage.outputTokens().toInt,
      totalTokens = 0,
      cachedTokens = optionalCount(usage.cacheReadInputTokens()),
      cacheCreationTokens = optionalCount(usage.cacheCreationInputTokens()),
      longCacheCreationTokens = longCacheWrites(usage)
    )

  /** The prompt-cache writes with the 1-hour lifetime, billed at their own rate, when the usage breaks them out. */
  private[provider] def longCacheWrites(usage: Usage): Option[Int] =
    Try(usage.cacheCreation().toScala.map(_.ephemeral1hInputTokens().toInt)).toOption.flatten

  private def deltaUsage(usage: MessageDeltaUsage): TokenUsage =
    TokenUsage(
      promptTokens = optionalCount(usage.inputTokens()).getOrElse(0),
      completionTokens = usage.outputTokens().toInt,
      totalTokens = 0,
      cachedTokens = optionalCount(usage.cacheReadInputTokens()),
      cacheCreationTokens = optionalCount(usage.cacheCreationInputTokens())
    )

  /**
   * The thinking blocks of an assistant turn that Anthropic takes back: signed thinking and
   * redacted thinking, unchanged and in order. Unsigned thinking - from another provider, or
   * written by hand - is left out, because Anthropic rejects a thinking block without its signature.
   */
  private[provider] def thinkingBlockParams(thinking: Seq[ThinkingBlock]): List[ContentBlockParam] =
    thinking.toList.collect {
      case ThinkingBlock.Text(text, Some(signature)) if signature.nonEmpty =>
        ContentBlockParam.ofThinking(ThinkingBlockParam.builder().thinking(text).signature(signature).build())
      case ThinkingBlock.Redacted(data) =>
        ContentBlockParam.ofRedactedThinking(RedactedThinkingBlockParam.builder().data(data).build())
    }

  /** A tool call as a `tool_use` block. Arguments that are not a JSON object are sent as `{}`. */
  private[provider] def toolUseBlockParam(call: ToolCall): ContentBlockParam = {
    val arguments = call.arguments match {
      case obj: ujson.Obj => obj
      case _              => ujson.Obj()
    }
    val input = ObjectMappers.jsonMapper().readValue(arguments.render(), classOf[ToolUseBlockParam.Input])
    ContentBlockParam.ofToolUse(ToolUseBlockParam.builder().id(call.id.asString).name(call.name).input(input).build())
  }

  /**
   * A [[AnthropicClient]] for `config`, or why one cannot be built: a config its provider refuses, or anything the
   * client's construction fails on, is a `Left`, never an exception.
   * `options.httpClient` is ignored: this client sends its requests through the vendor's SDK.
   *
   * @param config  the provider's configuration.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   */
  def apply(config: AnthropicConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[AnthropicClient] =
    AnthropicConfig
      .validate(config)
      .flatMap(checkTokenFile)
      .flatMap(valid => Try(new AnthropicClient(valid, options.metrics, options.exchangeLogging)).toResult)

  /**
   * The identity token file checks of [[org.llm4s.llmconnect.config.AnthropicWorkloadIdentity.checkTokenFile AnthropicWorkloadIdentity.checkTokenFile]], for a config with workload
   * identity; a config without one passes.
   */
  private[llm4s] def checkTokenFile(config: AnthropicConfig): Result[AnthropicConfig] =
    config.workloadIdentity.fold[Result[AnthropicConfig]](Right(config))(wi =>
      AnthropicWorkloadIdentity.checkTokenFile(wi).map(_ => config)
    )
}
