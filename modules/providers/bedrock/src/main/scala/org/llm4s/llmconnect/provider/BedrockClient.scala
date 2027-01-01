package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.error.{
  AuthenticationError,
  CancelledError,
  ContentFilteredError,
  LLMError,
  ModelNotFoundError,
  NetworkError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  TimeoutError,
  ValidationError
}
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.{ BaseLifecycleLLMClient, ProviderExchangeLogging }
import org.llm4s.llmconnect.config.{ BedrockConfig, ProviderConfig }
import org.llm4s.llmconnect.model.*
import org.llm4s.media.{ DocumentMediaType, ImageMediaType, MediaSource, MediaType }
import org.llm4s.llmconnect.provider.ProviderResultOps.*
import org.llm4s.llmconnect.streaming.StreamingAccumulator
import org.llm4s.model.{
  AdjustmentLog,
  ModelCapabilities,
  ModelRegistryService,
  PromptCacheReport,
  TransformationResult,
  UnmappedOptions
}
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.llm4s.util.{ BoundedJson, Redaction }

import software.amazon.awssdk.auth.credentials.{
  AwsBasicCredentials,
  AwsCredentials,
  AwsCredentialsProvider,
  AwsSessionCredentials,
  DefaultCredentialsProvider,
  ProfileCredentialsProvider,
  StaticCredentialsProvider
}
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.bedrockruntime.{ BedrockRuntimeAsyncClient, BedrockRuntimeClient }
import software.amazon.awssdk.services.bedrockruntime.model.{
  AccessDeniedException,
  BedrockRuntimeException,
  CacheTTL,
  ContentBlock,
  ConversationRole,
  DocumentBlock,
  DocumentFormat,
  DocumentSource,
  ImageBlock,
  ImageFormat,
  ImageSource,
  S3Location,
  ConverseRequest,
  ConverseResponse,
  ConverseStreamRequest,
  ConverseStreamResponseHandler,
  InferenceConfiguration,
  Message => BedrockMessage,
  ModelTimeoutException,
  ReasoningContentBlock,
  ReasoningTextBlock,
  ResourceNotFoundException,
  ServiceQuotaExceededException,
  ServiceTierType,
  SystemContentBlock,
  ThrottlingException,
  Tool,
  ToolConfiguration,
  ToolInputSchema,
  ToolResultBlock,
  ToolResultContentBlock,
  ToolSpecification,
  ToolUseBlock,
  ValidationException
}

import org.llm4s.http.{ HttpNetwork, TlsMaterial }
import software.amazon.awssdk.http.Protocol
import software.amazon.awssdk.http.apache5.{ Apache5HttpClient, ProxyConfiguration => Apache5ProxyConfiguration }
import software.amazon.awssdk.http.nio.netty.{ NettyNioAsyncHttpClient, ProxyConfiguration => NettyProxyConfiguration }

import java.net.URI
import javax.net.ssl.TrustManager
import java.time.Instant
import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * [[org.llm4s.llmconnect.LLMClient]] for the AWS Bedrock Converse and ConverseStream APIs.
 *
 * Reaches the models Bedrock hosts - Anthropic Claude, Meta Llama, Mistral, Amazon Nova and Titan,
 * and others - through Bedrock's one Converse interface.
 *
 * == Authentication ==
 *
 * Explicit [[org.llm4s.llmconnect.config.BedrockCredentials]] when configured (with a session token
 * for temporary credentials); otherwise the config's `profile`; otherwise the AWS default
 * credential chain (environment variables, `~/.aws/credentials`, EC2 instance profile, ECS task
 * role, ...).
 *
 * == Streaming ==
 *
 * `streamComplete` uses `ConverseStream`, which the AWS SDK offers on its asynchronous client. Its
 * callbacks run on SDK threads; they only enqueue events, and the calling thread drains the queue,
 * so `onChunk` runs on the caller's thread, in order, and interrupting the caller cancels the
 * request and returns `Left(CancelledError)`.
 *
 * == Timeouts ==
 *
 * The section's `timeouts.request` becomes the SDK client's API-call timeout for `Converse`; without it the
 * AWS SDK keeps its defaults. `timeouts.stream` bounds a `ConverseStream` call from the request to the end
 * of the stream; without it a stream has no limit. Either expiry is a `TimeoutError`.
 *
 * == Errors ==
 *
 * `ThrottlingException` becomes a `RateLimitError`, `ServiceQuotaExceededException` (a hard quota) a
 * `ServiceError` that is not retried, `ResourceNotFoundException` and an invalid model identifier a
 * `ModelNotFoundError`, `ModelTimeoutException` a `TimeoutError`, `ValidationException` a `ValidationError`
 * (or a `ContextLengthError` for an input that does not fit), `AccessDeniedException` (and any 401/403)
 * `AuthenticationError`, other service errors `ServiceError`, and a failure to reach Bedrock at all
 * `NetworkError`. Each carries the service's HTTP status and request id where its type holds them.
 *
 * @param config          region, model, credentials and endpoint.
 * @param metrics         receives per-call latency and token-usage events.
 * @param exchangeLogging optional provider exchange logging.
 *
 * Build one with the companion's factory, or let `LLMConnect.getClient` build it from a named section: the
 * constructor is not public, so that an option can be added without breaking a caller, and the class is final.
 */
final class BedrockClient private[provider] (
  config: BedrockConfig,
  protected val metrics: org.llm4s.metrics.MetricsCollector = org.llm4s.metrics.MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  import BedrockClient.*

  private val providerConfig: ProviderConfig = config

  private val credentialsProvider: AwsCredentialsProvider = credentialsFor(config)

  private val sdkClient: BedrockRuntimeClient = syncClient(config, credentialsProvider, requestTimeout)

  // Only streaming needs it, and it brings a Netty event loop, so it is built on first use.
  private lazy val asyncClient: BedrockRuntimeAsyncClient = {
    val builder = BedrockRuntimeAsyncClient
      .builder()
      .region(Region.of(config.region))
      .credentialsProvider(credentialsProvider)
    config.endpointUrl.foreach(url => builder.endpointOverride(URI.create(url.asUrl)))
    BedrockNetwork.asyncHttpClient(config).foreach(builder.httpClientBuilder)
    builder.overrideConfiguration(
      ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
    )
    builder.build()
  }

  @volatile private var asyncClientStarted = false

  protected def clientDescription: String = s"Bedrock client for model ${config.model}"
  protected def provider: ProviderId      = ProviderId("bedrock")
  private def providerName: String        = provider.asString
  protected def modelName: ModelName      = config.model

  /** How long a `Converse` call may take: the section's `timeouts.request`, else the AWS SDK's default. */
  private[provider] def requestTimeout: Option[FiniteDuration] = config.timeouts.request

  /**
   * How long a `ConverseStream` call may take, from the request to the end of the stream: the section's
   * `timeouts.stream`, else no limit.
   */
  private[provider] def streamTimeout: Option[FiniteDuration] = config.timeouts.stream

  // sealed thinking is replayed only to the provider and model id it was produced by (see ReplayOrigin)
  private val replayOrigin = ReplayOrigin(providerName, config.model.asString)

  // what the transformer dropped, and a `reasoning` this client does not send (no model-specific reasoning
  // field is mapped yet), goes on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(providerName)

  // the model's registry entry, for whether it takes cache checkpoints (see BedrockPromptCache)
  private lazy val capabilities = registryService.lookup(config.model).toOption.map(_.capabilities)

  private def cachePlan(options: CompletionOptions): BedrockPromptCache.Plan =
    BedrockPromptCache.plan(config.model.asString, options, capabilities)

  // a request that sent a cache checkpoint and neither read nor wrote the cache is reported (RFC 0008, Part 3)
  private def answeredCache(options: CompletionOptions, usage: Option[TokenUsage]): List[RequestAdjustment] =
    PromptCacheReport.uncached(cachePlan(options).scope.nonEmpty, usage)

  override def complete(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[Completion] = completeWithMetrics {
    transformed(conversation, options, streaming = false).flatMap { (conv, opts, adjustments, thinking) =>
      val startedAt   = Instant.now()
      val requestJson = serializeRequestForLogging(conv, opts, thinking)
      buildConverseRequest(conv, opts, thinking).flatMap { request =>
        adjustmentLog.record(
          config.model.asString,
          adjustments
        ) // once the request is built, so a failed build spends no warning
        val outcome = Try(sdkClient.converse(request)).toEither.left.map(mapException)
        outcome
          .flatMap { response =>
            // RFC 0009, Part 3: a tool call whose input is not an object, or in a reply `max_tokens` cut, never runs
            parseConverseResponse(response).flatMap(ToolCallRules.checked).map { parsed =>
              // sealed thinking is bound to the request it answers, so it is replayed only while that holds
              val completion =
                parsed
                  .withMessage(ThinkingReplay.bind(replayOrigin, parsed.message, conv.messages, opts))
                  .withAdjustments(adjustments ++ answeredCache(opts, parsed.usage))
              recordExchange(startedAt, requestJson, Some(serializeResponseForLogging(response)), Right(completion))
              completion
            }
          }
          .tapLeft(err => recordExchange(startedAt, requestJson, None, Left(err)))
      }
    }
  }

  override def streamComplete(conversation: Conversation, options: CompletionOptions = CompletionOptions())(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = completeWithMetrics {
    transformed(conversation, options, streaming = true).flatMap { (conv, opts, adjustments, thinking) =>
      val startedAt   = Instant.now()
      val requestJson = serializeRequestForLogging(conv, opts, thinking)
      val raw         = new StringBuilder()
      buildConverseStreamRequest(conv, opts, thinking)
        .flatMap { request =>
          adjustmentLog.record(
            config.model.asString,
            adjustments
          ) // once the request is built, so a failed build spends no warning
          runStream(request, onChunk, raw)
        }
        .map(c =>
          c.withMessage(ThinkingReplay.bind(replayOrigin, c.message, conv.messages, opts))
            .withAdjustments(adjustments ++ answeredCache(opts, c.usage))
        )
        .tapRight(c => recordExchange(startedAt, requestJson, Some(raw.result()), Right(c)))
        .tapLeft(e => recordExchange(startedAt, requestJson, Option.when(raw.nonEmpty)(raw.result()), Left(e)))
    }
  }

  override def contextWindow: Int     = providerConfig.contextWindow
  override def reserveCompletion: Int = providerConfig.reserveCompletion

  override protected def releaseResources(): Unit = {
    sdkClient.close()
    if (asyncClientStarted) asyncClient.close()
    // The SDK does not close a credentials provider it was handed; the profile and default chains hold
    // refresh threads and STS/SSO clients of their own.
    credentialsProvider match {
      case closeable: AutoCloseable => closeable.close()
      case _                        => ()
    }
  }

  /**
   * The conversation and options as this model takes them, what was not sent as asked, and the thinking plan of a
   * Claude model that thinks (#3129). For one, `maxTokens` is set (the budget must fit below it) and `temperature` and
   * `topP` are dropped, as `llm4s-anthropic` drops them for a request that thinks.
   */
  private def transformed(
    conversation: Conversation,
    options: CompletionOptions,
    streaming: Boolean
  ): Result[(Conversation, CompletionOptions, Seq[RequestAdjustment], Option[ClaudeThinking.Plan])] =
    TransformationResult
      .transform(
        config.model,
        options,
        conversation.messages,
        // the registry's capabilities, and the Claude models it does not know by name (BedrockClaudeRules)
        BedrockClaudeRules.transformer(registryService),
        dropUnsupported = true
      )
      .flatMap { t =>
        claudeThinking(t.options, streaming).map { thinking =>
          val (opts, thinkingAdjustments) = thinking match {
            case Some((plan, maxTokens)) =>
              val sampling =
                if (plan.thinks) BedrockClient.droppedWhenThinking(config.model.asString, t.options)
                else Nil
              val sent =
                if (plan.thinks) t.options.withTemperature(None).withTopP(None).withMaxTokens(maxTokens)
                else t.options.withMaxTokens(maxTokens)
              (sent, plan.adjustments ++ sampling)
            case None => (t.options, UnmappedOptions.reasoningAndThinking(config.model.asString, t.options))
          }
          val (sampled, samplingAdjustments) = BedrockClaudeRules.sampling(config.model.asString, opts)
          val adjustments = t.adjustments ++ thinkingAdjustments ++ samplingAdjustments ++
            cachePlan(sampled).adjustments ++ BedrockClient.serviceTier(sampled)._2 ++
            BedrockClient.responseFormatReport(sampled) ++
            // Converse's inferenceConfig is maxTokens, temperature, topP and stopSequences: it has no penalty
            UnmappedOptions.penalties("the Bedrock Converse API's inferenceConfig has no penalty parameters", sampled)
          (conversation.withMessages(t.messages), sampled, adjustments, thinking.map(_._1))
        }
      }

  /** The registry's maximum output tokens for this client's model; `None` for a model it does not know. */
  private lazy val modelMaxOutput: Option[Int] =
    registryService.lookup(config.model).toOption.flatMap(_.maxOutputTokens)

  /**
   * For a Claude model that thinks, and a request that sets `thinking` or `reasoning`, the plan
   * `ClaudeThinking` makes and the `maxTokens` it is made for: the caller's, else the model's maximum output
   * (capped at 16,000 for a call that is not streamed, as `llm4s-anthropic` caps it). `None` for any other request.
   */
  private def claudeThinking(
    options: CompletionOptions,
    streaming: Boolean
  ): Result[Option[(ClaudeThinking.Plan, Int)]] =
    if (
      (options.thinking.isEmpty && options.reasoning.isEmpty) ||
      !BedrockClaudeRules.takesThinking(config.model.asString, capabilities)
    ) Right(None)
    else {
      val modelMax  = modelMaxOutput.filter(_ > 0).getOrElse(BedrockClient.UnknownModelMaxTokens)
      val maxTokens = options.maxTokens.getOrElse(if (streaming) modelMax else math.min(modelMax, 16000))
      // what the name says fills in where the registry is silent, or does not know the id
      val caps =
        if (BedrockClaudeRules.rejectsSampling(config.model.asString))
          Some(BedrockClaudeRules.adjust(config.model.asString, capabilities.getOrElse(ModelCapabilities())))
        else capabilities
      ClaudeThinking
        .belowMaxTokens(ClaudeThinking.plan(config.model.asString, options, maxTokens, caps), maxTokens)
        .map(plan => Some((plan, maxTokens)))
    }

  // ---- streaming ----

  /**
   * Runs one ConverseStream request to completion on the calling thread.
   *
   * The SDK delivers events on its own threads; each is put on a queue and handled here, so the
   * accumulator and `onChunk` are only ever touched by the caller. A thread interrupt while
   * waiting cancels the request.
   */
  private def runStream(
    request: ConverseStreamRequest,
    onChunk: StreamedChunk => Unit,
    raw: StringBuilder
  ): Result[Completion] = {
    val queue = new LinkedBlockingQueue[StreamSignal]()

    val visitor = ConverseStreamResponseHandler.Visitor
      .builder()
      .onContentBlockStart { e =>
        Option(e.start().toolUse()).foreach { tu =>
          queue.put(StreamSignal.ToolStart(e.contentBlockIndex(), tu.toolUseId(), tu.name()))
        }
      }
      .onContentBlockDelta { e =>
        val delta = e.delta()
        Option(delta.text()).filter(_.nonEmpty).foreach(t => queue.put(StreamSignal.Text(t)))
        Option(delta.toolUse()).flatMap(tu => Option(tu.input())).filter(_.nonEmpty).foreach { fragment =>
          queue.put(StreamSignal.ToolArgs(e.contentBlockIndex(), fragment))
        }
        Option(delta.reasoningContent()).foreach { reasoning =>
          Option(reasoning.text()).filter(_.nonEmpty).foreach { t =>
            queue.put(StreamSignal.Reasoning(e.contentBlockIndex(), t))
          }
          Option(reasoning.signature()).filter(_.nonEmpty).foreach { sig =>
            queue.put(StreamSignal.ReasoningSignature(e.contentBlockIndex(), sig))
          }
          Option(reasoning.redactedContent()).map(_.asByteArray()).filter(_.nonEmpty).foreach { bytes =>
            queue.put(StreamSignal.ReasoningRedacted(e.contentBlockIndex(), BedrockClient.encodeRedacted(bytes)))
          }
        }
      }
      .onMessageStop(e => queue.put(StreamSignal.Stop(e.stopReasonAsString())))
      .onMetadata { e =>
        Option(e.usage()).foreach(u => queue.put(StreamSignal.Usage(BedrockClient.tokenUsage(u))))
        BedrockClient.servedTier(e.serviceTier()).foreach(t => queue.put(StreamSignal.Tier(t)))
      }
      .build()

    val handler = ConverseStreamResponseHandler
      .builder()
      .subscriber(visitor)
      .onComplete(() => queue.put(StreamSignal.Finished(None)))
      .onError(t => queue.put(StreamSignal.Finished(Some(t))))
      .build()

    asyncClientStarted = true
    val future = asyncClient.converseStream(request, handler)
    // A request that fails before the event stream starts fails the future without reaching
    // the visitor; a Finished already queued by the handler makes this one a no-op.
    future.whenComplete((_, error) => if (error != null) queue.put(StreamSignal.Finished(Some(error))))

    val accumulator = StreamingAccumulator(config.model)
    val messageId   = java.util.UUID.randomUUID().toString
    val toolIds     = scala.collection.mutable.Map.empty[Int, String]
    // reasoning blocks by content-block index, so each keeps its own text and signature
    val reasoning = scala.collection.mutable.TreeMap.empty[Int, BedrockClient.StreamedReasoning]

    def emit(chunk: StreamedChunk): Unit = {
      accumulator.addChunk(chunk)
      onChunk(chunk)
    }

    var stopped    = false
    var filtered   = Option.empty[ContentFilteredError] // a guardrail or filter stop: the stream fails with it
    var textLength = 0                                  // characters of answer text delivered
    var usage      = Option.empty[TokenUsage]           // the usage the metadata event reported
    var servedTier = Option.empty[ServiceTier]          // the tier the metadata event reported (#2746)

    // The stream timeout bounds the whole call, so it is a deadline rather than a per-event wait.
    val deadline = streamTimeout.map(t => (t, System.nanoTime() + t.toNanos))

    def next(): Option[StreamSignal] =
      deadline match {
        case None                => Some(queue.take())
        case Some((_, deadline)) => Option(queue.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
      }

    def drain(): Result[Completion] =
      CancelledError.catchInterrupt(next()) match {
        case Left(interrupted) =>
          future.cancel(true)
          Thread.currentThread().interrupt()
          Left(CancelledError("bedrock.streamComplete", Some(interrupted)))
        case Right(None) =>
          future.cancel(true)
          val timeout = deadline.fold(FiniteDuration(0, TimeUnit.SECONDS))(_._1)
          Left(
            TimeoutError(
              s"Bedrock ConverseStream did not finish within ${timeout.toMillis}ms",
              timeout,
              "bedrock.streamComplete"
            ).withContext("endpoint", endpointLabel)
          )
        case Right(Some(signal)) =>
          raw.append(signal.toString).append('\n')
          signal match {
            case StreamSignal.Text(text) =>
              textLength += text.length
              emit(StreamedChunk(messageId, Some(text), None, None))
              drain()
            case StreamSignal.Reasoning(index, text) =>
              reasoning.getOrElseUpdate(index, BedrockClient.StreamedReasoning()).text.append(text)
              emit(StreamedChunk(messageId, None, None, None, thinkingDelta = Some(text)))
              drain()
            case StreamSignal.ReasoningSignature(index, signature) =>
              reasoning.getOrElseUpdate(index, BedrockClient.StreamedReasoning()).signature = Some(signature)
              drain()
            case StreamSignal.ReasoningRedacted(index, data) =>
              reasoning.getOrElseUpdate(index, BedrockClient.StreamedReasoning()).redacted = Some(data)
              drain()
            case StreamSignal.ToolStart(index, id, name) =>
              toolIds(index) = id
              emit(StreamedChunk(messageId, None, Some(ToolCall(ToolCallId(id), name, ujson.Obj())), None))
              drain()
            case StreamSignal.ToolArgs(index, fragment) =>
              toolIds.get(index).foreach { id =>
                emit(StreamedChunk(messageId, None, Some(ToolCall(ToolCallId(id), "", ujson.Str(fragment))), None))
              }
              drain()
            case StreamSignal.Stop(reason) =>
              stopped = true
              // a guardrail or filter stop fails the stream once it ends, with its usage, as it fails `complete`;
              // the text already delivered stays delivered
              filtered = BedrockClient.filtered(reason, textLength, None)
              if (filtered.isEmpty)
                emit(StreamedChunk(messageId, None, None, Some(BedrockClient.finishReason(reason))))
              drain()
            case StreamSignal.Usage(reported) =>
              usage = Some(reported)
              accumulator.updateUsage(reported)
              drain()
            case StreamSignal.Tier(tier) =>
              servedTier = Some(tier)
              drain()
            case StreamSignal.Finished(Some(error))      => Left(mapStreamException(error))
            case StreamSignal.Finished(None) if !stopped =>
              // The connection ended cleanly but the model never said it was done: what was
              // delivered is a truncated answer, and a truncated tool call is worse.
              Left(NetworkError("ConverseStream ended before messageStop", None, endpointLabel))
            case StreamSignal.Finished(None) =>
              filtered.map(_.withUsage(usage)).toLeft(()).flatMap(_ => accumulator.toCompletion).map { c =>
                // the accumulator knows only the reasoning text; the blocks carry their signatures
                val message =
                  if (reasoning.isEmpty) c.message
                  else c.message.withThinking(reasoning.values.map(_.toBlock).toSeq)
                c
                  .withMessage(message)
                  .withEstimatedCost(c.usage.flatMap(u => CostEstimator.estimate(provider, config.model, u)))
                  .withServedTier(servedTier)
              }
          }
      }

    // a listener that throws cancels the request, so the model stops generating, and fails the call (#3128)
    Try(drain()).toEither.left.map { error =>
      future.cancel(true)
      SdkErrorMapper(error, BedrockProvider.id)
    }.flatten
  }

  // ---- request building ----

  private def partitionMessages(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[(Seq[String], Seq[BedrockMessage])] = {
    // a structured-output request's instruction goes last: Converse has no format field every model takes (#3128)
    val systemTexts =
      conversation.messages.collect { case SystemMessage(content) => content } ++
        BedrockClient.jsonInstruction(options)
    // sealed thinking goes back only while the history before it is the one it was produced after;
    // any other is unsealed here, before the system messages are lifted out (see ThinkingReplay)
    val replayable = ThinkingReplay.replayable(replayOrigin, conversation.messages, options)
    // a part Converse cannot take fails the request here, before anything is sent
    BedrockClient.checkParts(provider, replayable).flatMap { _ =>
      val messages = mergeAdjacentRoles(
        convertMessages(replayable.filterNot(_.isInstanceOf[SystemMessage]), nativeTools = options.tools.nonEmpty)
      )
      if (messages.isEmpty)
        Left(
          ValidationError(
            "messages",
            "Bedrock needs at least one user or assistant message; a system-only conversation has none"
          )
        )
      else
        Right((systemTexts, messages))
    }
  }

  private def inferenceConfig(options: CompletionOptions): InferenceConfiguration = {
    // Only what the caller set is sent: unset, the model's own default applies, and some models reject
    // temperature and top-p together. A model that takes neither has had them dropped (see `transformed`).
    val cfg = InferenceConfiguration.builder()
    options.temperature.foreach(t => cfg.temperature(t.floatValue()))
    options.maxTokens.foreach(m => cfg.maxTokens(m))
    options.topP.foreach(p => cfg.topP(p.floatValue()))
    cfg.build()
  }

  private def toolConfig(options: CompletionOptions, cache: BedrockPromptCache.Plan): Option[ToolConfiguration] =
    Option.when(options.tools.nonEmpty) {
      val checkpoint = Option.when(cache.covers(PromptCache.Scope.Tools))(Tool.fromCachePoint(cache.point))
      ToolConfiguration.builder().tools((options.tools.map(convertTool) ++ checkpoint).asJava).build()
    }

  /** The system blocks, with a cache checkpoint after them when the plan covers the system prompt. */
  private def systemBlocks(systemTexts: Seq[String], cache: BedrockPromptCache.Plan): Seq[SystemContentBlock] =
    if (systemTexts.isEmpty) Seq.empty
    else
      systemTexts.map(SystemContentBlock.fromText) ++
        Option.when(cache.covers(PromptCache.Scope.System))(SystemContentBlock.fromCachePoint(cache.point))

  /** The messages, with a cache checkpoint at the end of the last when the plan covers the conversation. */
  private def withConversationCheckpoint(
    messages: Seq[BedrockMessage],
    cache: BedrockPromptCache.Plan
  ): Seq[BedrockMessage] =
    if (!cache.covers(PromptCache.Scope.Conversation)) messages
    else
      messages.lastOption.fold(messages) { last =>
        val content = last.content().asScala.toSeq :+ ContentBlock.fromCachePoint(cache.point)
        messages.init :+ last.toBuilder.content(content.asJava).build()
      }

  private def buildConverseRequest(
    conversation: Conversation,
    options: CompletionOptions,
    thinking: Option[ClaudeThinking.Plan]
  ): Result[ConverseRequest] =
    partitionMessages(conversation, options).map { (systemTexts, messages) =>
      val cache = cachePlan(options)
      val builder =
        ConverseRequest
          .builder()
          .modelId(config.model.asString)
          .messages(withConversationCheckpoint(messages, cache).asJava)
      if (systemTexts.nonEmpty) builder.system(systemBlocks(systemTexts, cache).asJava)
      builder.inferenceConfig(inferenceConfig(options))
      toolConfig(options, cache).foreach(builder.toolConfig)
      BedrockClient.serviceTier(options)._1.foreach(builder.serviceTier)
      thinking.flatMap(BedrockClient.thinkingFields).map(ujsonToDocument).foreach(builder.additionalModelRequestFields)
      builder.build()
    }

  private def buildConverseStreamRequest(
    conversation: Conversation,
    options: CompletionOptions,
    thinking: Option[ClaudeThinking.Plan]
  ): Result[ConverseStreamRequest] =
    partitionMessages(conversation, options).map { (systemTexts, messages) =>
      val cache = cachePlan(options)
      val builder =
        ConverseStreamRequest
          .builder()
          .modelId(config.model.asString)
          .messages(withConversationCheckpoint(messages, cache).asJava)
      if (systemTexts.nonEmpty) builder.system(systemBlocks(systemTexts, cache).asJava)
      builder.inferenceConfig(inferenceConfig(options))
      toolConfig(options, cache).foreach(builder.toolConfig)
      BedrockClient.serviceTier(options)._1.foreach(builder.serviceTier)
      thinking.flatMap(BedrockClient.thinkingFields).map(ujsonToDocument).foreach(builder.additionalModelRequestFields)
      builder.build()
    }

  /**
   * Converse needs user and assistant turns to alternate. llm4s keeps one message per tool result,
   * so an assistant turn with parallel tool calls is followed by several user messages (and an
   * empty assistant message is dropped between two user ones); each run of same-role messages
   * becomes one turn carrying all their content blocks, in order - except that a user turn's tool
   * results come first, since Converse rejects a tool result after text in the same turn.
   */
  private def mergeAdjacentRoles(messages: Seq[BedrockMessage]): Seq[BedrockMessage] =
    messages.foldLeft(Vector.empty[BedrockMessage]) { (acc, next) =>
      acc.lastOption match {
        case Some(prev) if prev.role() == next.role() =>
          val blocks = prev.content().asScala.toSeq ++ next.content().asScala
          val ordered =
            if (prev.role() == ConversationRole.USER) {
              val (results, rest) = blocks.partition(_.toolResult() != null)
              results ++ rest
            } else blocks
          acc.init :+ BedrockMessage.builder().role(prev.role()).content(ordered.asJava).build()
        case _ => acc :+ next
      }
    }

  /**
   * A tool call goes out only if its result is in the run of tool messages straight after it, and
   * that result as a native tool result; Converse rejects a call without its result and a result not
   * right after its call. Any other tool result goes as user text (see [[ToolResultPairing]]).
   */
  private def convertMessages(messages: Seq[Message], nativeTools: Boolean): Seq[BedrockMessage] = {
    // Converse rejects toolUse and toolResult blocks in a request without a toolConfig, so a request that sends no
    // tools (a summary of an agent's history, a judge) pairs nothing: each call and result goes as text (#3128)
    val pairing = if (nativeTools) ToolResultPairing.of(messages) else ToolResultPairing(Map.empty, Set.empty)
    // each document needs a name unique in the request: numbered in conversation order, so stable
    var documents          = 0
    def nextName(): String = { documents += 1; s"document-$documents" }
    messages.zipWithIndex.flatMap {
      case (um: UserMessage, _) =>
        val blocks = PartEncoding.withoutBlankText(um.parts).map(BedrockClient.userPart(nextName()))
        Some(BedrockMessage.builder().role(ConversationRole.USER).content(blocks.asJava).build())

      case (original: AssistantMessage, index) =>
        // only the paired calls; dropping one unseals the thinking (see ToolResultPairing.replayable)
        val msg = pairing.replayable(index, original)
        // signed and redacted reasoning goes back first, unchanged; unsigned reasoning (from
        // another provider, or unsealed above) is left out, since Bedrock's Claude models reject it
        val reasoningBlocks = msg.thinking.collect {
          case ThinkingBlock.Text(text, Some(signature)) if signature.nonEmpty =>
            ContentBlock.fromReasoningContent(
              ReasoningContentBlock
                .builder()
                .reasoningText(ReasoningTextBlock.builder().text(text).signature(signature).build())
                .build()
            )
          case ThinkingBlock.Redacted(data) =>
            ContentBlock.fromReasoningContent(
              ReasoningContentBlock.builder().redactedContent(BedrockClient.decodeRedacted(data)).build()
            )
        }
        // without tools in the request, the calls go as text beside the answer
        val callTexts =
          if (nativeTools) Seq.empty
          else original.toolCalls.map(tc => s"[Tool call ${tc.id} to ${tc.name}]: ${tc.arguments.render()}")
        val textBlocks = (msg.text.filter(_.nonEmpty).toSeq ++ callTexts).map(ContentBlock.fromText)
        val toolBlocks = msg.toolCalls.map { tc =>
          ContentBlock.fromToolUse(
            ToolUseBlock.builder().toolUseId(tc.id.asString).name(tc.name).input(ujsonToDocument(tc.arguments)).build()
          )
        }
        val blocks = reasoningBlocks ++ textBlocks ++ toolBlocks
        // a reasoning-only turn (one cut off mid-thought) is left out: Converse's Claude models
        // reject an assistant message whose final block is reasoning, as Anthropic's API does
        Option.when(textBlocks.nonEmpty || toolBlocks.nonEmpty)(
          BedrockMessage.builder().role(ConversationRole.ASSISTANT).content(blocks.asJava).build()
        )

      case (msg: ToolMessage, index) if !pairing.resultPaired(index) =>
        // no call to answer here, so it goes as text, followed by its media
        // its parts follow in their own order, so each caption stays beside its media
        val blocks =
          if (!msg.parts.exists(ContentPart.isMedia))
            Seq(ContentBlock.fromText(s"[Tool result for ${msg.toolCallId}]: ${msg.content}"))
          else
            ContentBlock.fromText(s"[Tool result for ${msg.toolCallId}]:") +:
              PartEncoding.withoutBlankText(msg.parts).map(BedrockClient.userPart(nextName()))
        Some(BedrockMessage.builder().role(ConversationRole.USER).content(blocks.asJava).build())

      case (msg: ToolMessage, _) =>
        val resultBlock = ToolResultBlock
          .builder()
          .toolUseId(msg.toolCallId.asString)
          .content(PartEncoding.withoutBlankText(msg.parts).map(BedrockClient.toolPart(nextName())).asJava)
          .build()
        Some(
          BedrockMessage.builder().role(ConversationRole.USER).content(ContentBlock.fromToolResult(resultBlock)).build()
        )

      case (_: SystemMessage, _) => None
    }
  }

  private def convertTool(toolFunction: ToolFunction[?]): Tool = {
    // whatever the schema is: a `Schema.raw` one goes as written (#2903)
    val schemaDoc = ujsonToDocument(toolFunction.schema.toJsonSchema(false))
    val toolSpec = ToolSpecification
      .builder()
      .name(toolFunction.name)
      .description(toolFunction.description)
      .inputSchema(ToolInputSchema.builder().json(schemaDoc).build())
      .build()
    Tool.builder().toolSpec(toolSpec).build()
  }

  // ---- response parsing ----

  /** A `Left` when a tool call's input is nested too deeply to handle (see [[BedrockClient.toolCallArguments]]). */
  private def parseConverseResponse(response: ConverseResponse): Result[Completion] = {
    val blocks = response.output().message().content().asScala.toList

    val textContent = blocks
      .filter(_.`type`() == ContentBlock.Type.TEXT)
      .flatMap(b => Option(b.text()).filter(_.nonEmpty))
      .mkString

    // every reasoning block with its signature, and redacted reasoning, in order
    val thinking: Seq[ThinkingBlock] = blocks
      .filter(_.`type`() == ContentBlock.Type.REASONING_CONTENT)
      .flatMap(b => Option(b.reasoningContent()))
      .flatMap { r =>
        Option(r.reasoningText())
          .map(t => ThinkingBlock.Text(Option(t.text()).getOrElse(""), Option(t.signature()).filter(_.nonEmpty)))
          .orElse(
            Option(r.redactedContent())
              .map(bytes => ThinkingBlock.Redacted(BedrockClient.encodeRedacted(bytes.asByteArray())))
          )
      }

    // the input is the model's own JSON: one nested too deeply is a malformed call, and the reply fails
    val toolCalls: Result[List[ToolCall]] = blocks
      .filter(_.`type`() == ContentBlock.Type.TOOL_USE)
      .foldLeft[Result[List[ToolCall]]](Right(Nil)) { (acc, block) =>
        acc.flatMap { calls =>
          val tu = block.toolUse()
          BedrockClient
            .toolCallArguments(tu.input())
            .map(arguments =>
              calls :+ ToolCall(id = ToolCallId(tu.toolUseId()), name = tu.name(), arguments = arguments)
            )
        }
      }

    toolCalls.flatMap { toolCalls =>
      val message =
        AssistantMessage(
          text = Option(textContent).filter(_.nonEmpty),
          toolCalls = toolCalls,
          thinking = thinking
        )

      val usage = Option(response.usage()).map(BedrockClient.tokenUsage)

      val stopReason = Option(response.stopReasonAsString()).filter(_.nonEmpty)
      // a guardrail or filter stop is an error, whatever text came first (RFC 0009)
      stopReason.flatMap(BedrockClient.filtered(_, textContent.length, usage)).toLeft {
        Completion(
          id = java.util.UUID.randomUUID().toString,
          created = Instant.now(),
          model = config.model,
          message = message,
          usage = usage,
          estimatedCost = usage.flatMap(u => CostEstimator.estimate(provider, config.model, u)),
          finishReason = stopReason.fold(FinishReason.Unknown)(BedrockClient.finishReason),
          servedTier = BedrockClient.servedTier(response.serviceTier())
        )
      }
    }
  }

  // ---- errors ----

  private def endpointLabel: String = BedrockClient.endpointLabel(config)

  private def mapException(throwable: Throwable): LLMError =
    toError(throwable, config, config.model, "bedrock.complete", requestTimeout)

  private def mapStreamException(throwable: Throwable): LLMError =
    toError(throwable, config, config.model, "bedrock.streamComplete", streamTimeout)

  // ---- exchange logging ----

  private def serializeRequestForLogging(
    conversation: Conversation,
    options: CompletionOptions,
    thinking: Option[ClaudeThinking.Plan]
  ): String = {
    val msgs = conversation.messages.map {
      case SystemMessage(content) => ujson.Obj("role" -> "system", "content" -> content)
      // the text, each media part named by its kind (null-safe): the log never carries the bytes
      case msg: UserMessage => ujson.Obj("role" -> "user", "content" -> Message.textWithMedia(msg))
      case msg: AssistantMessage =>
        val logged = ujson.Obj("role" -> "assistant", "content" -> msg.content)
        if (msg.toolCalls.nonEmpty)
          logged("toolCalls") =
            ujson.Arr(msg.toolCalls.map(tc => ujson.Obj("id" -> tc.id.asString, "name" -> tc.name))*)
        logged
      case msg: ToolMessage =>
        ujson.Obj("role" -> "tool", "toolCallId" -> msg.toolCallId.asString, "content" -> Message.textWithMedia(msg))
    }
    val logged = ujson.Obj("modelId" -> config.model.asString, "region" -> config.region)
    // the same fields on both paths (#3128): everything the request was built from, the content as above
    options.temperature.foreach(t => logged("temperature") = t)
    options.topP.foreach(p => logged("topP") = p)
    options.maxTokens.foreach(m => logged("maxTokens") = m)
    if (options.tools.nonEmpty) logged("tools") = ujson.Arr(options.tools.map(t => ujson.Str(t.name))*)
    options.responseFormat.foreach(f => logged("responseFormat") = f.getClass.getSimpleName.stripSuffix("$"))
    options.promptCache.foreach(c => logged("promptCache") = c.scope.map(_.toString).mkString(","))
    options.serviceTier.foreach(t => logged("serviceTier") = t.toString)
    thinking.flatMap(BedrockClient.thinkingFields).foreach(f => logged("additionalModelRequestFields") = f)
    logged("messages") = ujson.Arr(msgs*)
    logged.render()
  }

  private def serializeResponseForLogging(response: ConverseResponse): String = {
    val text = response
      .output()
      .message()
      .content()
      .asScala
      .filter(_.`type`() == ContentBlock.Type.TEXT)
      .flatMap(b => Option(b.text()))
      .mkString
    val blocks = response.output().message().content().asScala.toSeq
    val logged = ujson.Obj("stopReason" -> response.stopReasonAsString(), "content" -> text)
    val calls  = blocks.flatMap(b => Option(b.toolUse()))
    if (calls.nonEmpty)
      logged("toolCalls") = ujson.Arr(calls.map(tu => ujson.Obj("id" -> tu.toolUseId(), "name" -> tu.name()))*)
    val reasoning = blocks.flatMap(b => Option(b.reasoningContent())).flatMap(r => Option(r.reasoningText()))
    if (reasoning.nonEmpty) logged("reasoning") = reasoning.flatMap(r => Option(r.text())).mkString
    Option(response.usage()).foreach { u =>
      logged("usage") = ujson.Obj(
        "inputTokens"  -> Option(u.inputTokens()).fold(0)(_.intValue),
        "outputTokens" -> Option(u.outputTokens()).fold(0)(_.intValue)
      )
    }
    BedrockClient.servedTier(response.serviceTier()).foreach(t => logged("serviceTier") = t.toString)
    logged.render()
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
}

object BedrockClient {

  /** The `maxTokens` a thinking request to a model whose maximum output the registry does not state gets. */
  private[provider] val UnknownModelMaxTokens: Int = 8192

  /** What a Claude request that thinks drops, as `llm4s-anthropic` does: no sampling parameter goes with thinking. */
  private[provider] def droppedWhenThinking(model: String, options: CompletionOptions): List[RequestAdjustment] =
    options.temperature.toList.map(_ =>
      RequestAdjustment.Dropped(RequestOption.Temperature, s"$model takes no temperature in a request that thinks")
    ) ++ options.topP.toList.map(_ =>
      RequestAdjustment.Dropped(RequestOption.TopP, s"$model takes no top_p in a request that thinks")
    )

  /**
   * A thinking plan as Converse's `additionalModelRequestFields` for Claude (#3129): `thinking` as the Messages API
   * takes it (`{"type": "enabled", "budget_tokens": n}`, `{"type": "adaptive"}` or `{"type": "disabled"}`) and the
   * effort as `output_config.effort`. `None` when the plan sends neither.
   */
  private[provider] def thinkingFields(plan: ClaudeThinking.Plan): Option[ujson.Obj] = {
    val fields = ujson.Obj()
    plan.thinking.foreach {
      case ClaudeThinking.Mode.Disabled => fields("thinking") = ujson.Obj("type" -> "disabled")
      case ClaudeThinking.Mode.Adaptive => fields("thinking") = ujson.Obj("type" -> "adaptive")
      case ClaudeThinking.Mode.Enabled(budget) =>
        fields("thinking") = ujson.Obj("type" -> "enabled", "budget_tokens" -> budget)
    }
    plan.effort.foreach(effort => fields("output_config") = ujson.Obj("effort" -> effort))
    Option.when(fields.value.nonEmpty)(fields)
  }

  /**
   * The system-prompt instruction a structured-output request adds, as `llm4s-anthropic` adds it to a model without
   * `output_config.format`: Converse has no format field every model takes (#3128).
   */
  private[provider] def jsonInstruction(options: CompletionOptions): Option[String] =
    options.responseFormat.map {
      case ResponseFormat.Json =>
        "You MUST respond with valid JSON only. No prose, no markdown, no explanation — only the raw JSON object."
      case js: ResponseFormat.JsonSchema =>
        s"You MUST respond with valid JSON only, conforming exactly to this schema:\n${js.schema.render()}\n" +
          "No prose, no markdown, no explanation — only the raw JSON object."
    }

  /** The report of a structured-output request: sent as an instruction, which nothing enforces (RFC 0008). */
  private[provider] def responseFormatReport(options: CompletionOptions): List[RequestAdjustment] =
    options.responseFormat.toList.map { format =>
      val requested = format match {
        case ResponseFormat.Json          => "Json"
        case _: ResponseFormat.JsonSchema => "JsonSchema"
      }
      RequestAdjustment.Adjusted(
        RequestOption.ResponseFormat,
        requested,
        "a system-prompt instruction",
        "Converse has no response format every model takes; nothing enforces the format"
      )
    }

  // ---- service tier ----

  /**
   * `CompletionOptions.serviceTier` as Converse's `serviceTier.type`: `default`, `flex` or `priority`
   * (https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_ServiceTier.html, and "Service tiers for
   * inference" in the user guide), and what is reported (#2726). `Auto` is not sent: Bedrock picks no tier on its own,
   * and a request that names none is served at the standard tier. Which tiers a model offers is on its model card.
   * `ServiceTier.Other` is sent as written.
   */
  private[provider] def serviceTier(
    options: CompletionOptions
  ): (Option[software.amazon.awssdk.services.bedrockruntime.model.ServiceTier], List[RequestAdjustment]) = {
    def tier(t: ServiceTierType) =
      Some(software.amazon.awssdk.services.bedrockruntime.model.ServiceTier.builder().`type`(t).build())
    options.serviceTier match {
      case None                       => (None, Nil)
      case Some(ServiceTier.Default)  => (tier(ServiceTierType.DEFAULT), Nil)
      case Some(ServiceTier.Flex)     => (tier(ServiceTierType.FLEX), Nil)
      case Some(ServiceTier.Priority) => (tier(ServiceTierType.PRIORITY), Nil)
      case Some(ServiceTier.Other(raw)) =>
        (Some(software.amazon.awssdk.services.bedrockruntime.model.ServiceTier.builder().`type`(raw).build()), Nil)
      case Some(ServiceTier.Fast) => (None, UnmappedOptions.fastTier("Bedrock"))
      case Some(ServiceTier.Auto) =>
        (
          None,
          List(
            RequestAdjustment.NotNeeded(
              RequestOption.ServiceTier,
              "Bedrock serves a request that names no tier at its standard tier"
            )
          )
        )
    }
  }

  /**
   * The tier a Converse response or `ConverseStream` metadata event names in `serviceTier.type` (#2746): `default`,
   * `flex` or `priority`, or another kept as `ServiceTier.Other`. `None` when it names none.
   */
  private[provider] def servedTier(
    tier: software.amazon.awssdk.services.bedrockruntime.model.ServiceTier
  ): Option[ServiceTier] =
    Option(tier).flatMap(t => Option(t.typeAsString())).filter(_.nonEmpty).map {
      case "default"  => ServiceTier.Default
      case "flex"     => ServiceTier.Flex
      case "priority" => ServiceTier.Priority
      case raw        => ServiceTier.Other(raw)
    }

  // ---- usage ----

  /**
   * Converse's usage in llm4s's terms. Converse's `inputTokens` counts only the input neither read from nor written to
   * the prompt cache, and AWS gives the whole input as `inputTokens + cacheReadInputTokens + cacheWriteInputTokens`
   * (https://docs.aws.amazon.com/bedrock/latest/userguide/prompt-caching.html), which is `promptTokens` here, as
   * `CostEstimator` reads it. A `cacheDetails` entry with the `1h` TTL counts the writes priced at the 1-hour rate.
   */
  private[provider] def tokenUsage(u: software.amazon.awssdk.services.bedrockruntime.model.TokenUsage): TokenUsage = {
    def count(n: Integer): Int = Option(n).fold(0)(_.intValue)
    // a zero count is no count: `CostEstimator` asks for cache prices only for a usage with cache counts, and a model
    // without them (Nova) would otherwise lose its estimate on every reply that cached nothing
    val reads  = Option(u.cacheReadInputTokens()).map(_.intValue).filter(_ > 0)
    val writes = Option(u.cacheWriteInputTokens()).map(_.intValue).filter(_ > 0)
    val longWrites =
      Option
        .when(u.hasCacheDetails)(u.cacheDetails().asScala.filter(_.ttl() == CacheTTL.VALUE_1_H))
        .filter(_.nonEmpty)
        .map(_.map(d => count(d.inputTokens())).sum)
    TokenUsage(
      promptTokens = count(u.inputTokens()) + reads.getOrElse(0) + writes.getOrElse(0),
      completionTokens = count(u.outputTokens()),
      totalTokens = count(u.totalTokens()),
      cachedTokens = reads,
      cacheCreationTokens = writes,
      longCacheCreationTokens = longWrites
    )
  }

  // ---- finish reasons ----

  /** The `stopReason`s of a reply a guardrail or content filter stopped: a `ContentFilteredError` (RFC 0009). */
  private val FilterStops = Set("guardrail_intervened", "content_filtered")

  /**
   * Converse's `stopReason` as a [[FinishReason]] (RFC 0009): `end_turn` and `stop_sequence` are `Stop`, `tool_use`
   * is `ToolCalls`, `max_tokens` and `model_context_window_exceeded` are `Length`; any other is kept as `Other`. A
   * guardrail or filter stop never reaches a `Completion`: [[filtered]] makes it an error.
   */
  private[provider] def finishReason(raw: String): FinishReason = raw match {
    case "end_turn" | "stop_sequence"                   => FinishReason.Stop
    case "tool_use"                                     => FinishReason.ToolCalls
    case "max_tokens" | "model_context_window_exceeded" => FinishReason.Length
    case ""                                             => FinishReason.Unknown
    case other                                          => FinishReason.Other(other)
  }

  /**
   * The error for a reply a guardrail or content filter stopped after `cutAfterChars` characters of text, with the
   * usage it billed; `None` for any other `stopReason`.
   */
  private[provider] def filtered(
    stopReason: String,
    cutAfterChars: Int,
    usage: Option[TokenUsage]
  ): Option[ContentFilteredError] =
    Option.when(FilterStops.contains(stopReason))(
      ContentFilteredError.reply(BedrockProvider.id, stopReason, cutAfterChars).withUsage(usage)
    )

  // ---- content parts ----

  private def imageFormat(mt: ImageMediaType): Option[ImageFormat] = mt match {
    case MediaType.Png  => Some(ImageFormat.PNG)
    case MediaType.Jpeg => Some(ImageFormat.JPEG)
    case MediaType.Gif  => Some(ImageFormat.GIF)
    case MediaType.WebP => Some(ImageFormat.WEBP)
    case _              => None
  }

  private def documentFormat(mt: DocumentMediaType): DocumentFormat = mt match {
    case MediaType.Pdf       => DocumentFormat.PDF
    case MediaType.PlainText => DocumentFormat.TXT
    case MediaType.Markdown  => DocumentFormat.MD
    case MediaType.Html      => DocumentFormat.HTML
    case MediaType.Csv       => DocumentFormat.CSV
  }

  private def isS3(source: MediaSource): Boolean = source match {
    case MediaSource.Url(uri) => PartEncoding.hasScheme(uri, "s3")
    case _                    => false
  }

  // Converse reads media from bytes or from S3; it fetches no other URL and takes no provider file
  private def readable(source: MediaSource): Boolean = source.isInstanceOf[MediaSource.Inline] || isS3(source)

  private def s3(source: MediaSource): S3Location =
    S3Location.builder().uri(source.asInstanceOf[MediaSource.Url].uri.toString).build()

  private def imageSource(source: MediaSource): ImageSource = source match {
    case inline: MediaSource.Inline => ImageSource.fromBytes(SdkBytes.fromByteArray(PartEncoding.bytes(inline)))
    case other                      => ImageSource.fromS3Location(s3(other))
  }

  private def documentSource(source: MediaSource): DocumentSource = source match {
    case inline: MediaSource.Inline => DocumentSource.fromBytes(SdkBytes.fromByteArray(PartEncoding.bytes(inline)))
    case other                      => DocumentSource.fromS3Location(s3(other))
  }

  /**
   * The media Converse takes, in a user turn and in a tool result alike: a PNG, JPEG, GIF or WebP image
   * and a PDF, text, Markdown, HTML or CSV document, from inline bytes or an `s3://` URL. A document
   * is sent under `name`, which Converse requires.
   */
  private def media(name: => String): PartialFunction[ContentPart, Either[ImageBlock, DocumentBlock]] = {
    case ContentPart.Image(source, mt) if readable(source) && imageFormat(mt).isDefined =>
      Left(ImageBlock.builder().format(imageFormat(mt).get).source(imageSource(source)).build())
    case ContentPart.Document(source, mt) if readable(source) =>
      Right(DocumentBlock.builder().format(documentFormat(mt)).name(name).source(documentSource(source)).build())
  }

  /** A part of a user turn as a content block; `name` names a document. */
  private[provider] def userPart(name: => String): PartialFunction[ContentPart, ContentBlock] = {
    case ContentPart.Text(text) => ContentBlock.fromText(text)
    case part if media(name).isDefinedAt(part) =>
      media(name)(part).fold(ContentBlock.fromImage, ContentBlock.fromDocument)
  }

  /** A part of a tool result as a tool-result content block; `name` names a document. */
  private[provider] def toolPart(name: => String): PartialFunction[ContentPart, ToolResultContentBlock] = {
    case ContentPart.Text(text) => ToolResultContentBlock.fromText(text)
    case part if media(name).isDefinedAt(part) =>
      media(name)(part).fold(ToolResultContentBlock.fromImage, ToolResultContentBlock.fromDocument)
  }

  /** `Right` when every part of `messages` is one Converse takes, else the error naming the first that is not. */
  private[provider] def checkParts(provider: ProviderId, messages: Seq[Message]): Result[Unit] =
    PartEncoding
      .check(provider, messages, userPart("document"), toolPart("document"))

  import org.llm4s.syntax.toResult

  /** What the SDK's stream callbacks hand to the thread that is waiting on the stream. */
  private[provider] enum StreamSignal {
    case Text(text: String)
    case Reasoning(index: Int, text: String)
    case ReasoningSignature(index: Int, signature: String)
    case ReasoningRedacted(index: Int, data: String)
    case ToolStart(index: Int, id: String, name: String)
    case ToolArgs(index: Int, fragment: String)
    case Stop(reason: String)
    case Usage(usage: TokenUsage)
    case Tier(tier: ServiceTier)
    case Finished(error: Option[Throwable])
  }

  /** A reasoning block being assembled from a stream. */
  final private[provider] case class StreamedReasoning(
    text: StringBuilder = new StringBuilder,
    var signature: Option[String] = None,
    var redacted: Option[String] = None
  ) {
    def toBlock: ThinkingBlock =
      redacted.fold[ThinkingBlock](ThinkingBlock.Text(text.toString, signature))(ThinkingBlock.Redacted(_))
  }

  /** Redacted reasoning is bytes on the wire; [[org.llm4s.llmconnect.model.ThinkingBlock.Redacted ThinkingBlock.Redacted]] holds them base64-encoded. */
  private[provider] def encodeRedacted(bytes: Array[Byte]): String =
    java.util.Base64.getEncoder.encodeToString(bytes)

  /** The bytes of a [[org.llm4s.llmconnect.model.ThinkingBlock.Redacted ThinkingBlock.Redacted]]; data that is not base64 is sent as its UTF-8 bytes. */
  private[provider] def decodeRedacted(data: String): SdkBytes =
    SdkBytes.fromByteArray(
      Try(java.util.Base64.getDecoder.decode(data)).getOrElse(data.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    )

  /**
   * A [[BedrockClient]] for `config`, or why one cannot be built: a config its provider refuses, or anything the
   * client's construction fails on, is a `Left`, never an exception.
   * `options.httpClient` is ignored: this client sends its requests through the vendor's SDK.
   *
   * @param config  the provider's configuration.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   */
  def apply(config: BedrockConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[BedrockClient] =
    Try(new BedrockClient(config, options.metrics, options.exchangeLogging)).toResult

  /**
   * The SDK client for calls that return one response, over the config's region, endpoint and network settings.
   *
   * One attempt per call: retrying belongs to ReliableClient, whose policy, deadline, breaker and metrics an SDK
   * retry underneath would bypass (#3210). Without `callTimeout` the SDK keeps its default.
   */
  private[provider] def syncClient(
    config: BedrockConfig,
    credentials: AwsCredentialsProvider,
    callTimeout: Option[FiniteDuration]
  ): BedrockRuntimeClient = {
    val builder = BedrockRuntimeClient
      .builder()
      .region(Region.of(config.region))
      .credentialsProvider(credentials)
    config.endpointUrl.foreach(url => builder.endpointOverride(URI.create(url.asUrl)))
    BedrockNetwork.syncHttpClient(config).foreach(builder.httpClientBuilder)
    val overrides = ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry())
    callTimeout.foreach(timeout => overrides.apiCallTimeout(java.time.Duration.ofNanos(timeout.toNanos)))
    builder.overrideConfiguration(overrides.build())
    builder.build()
  }

  private def endpointLabel(config: BedrockConfig): String =
    config.endpointUrl.map(_.asUrl).getOrElse(s"bedrock-runtime.${config.region}.amazonaws.com")

  /**
   * An AWS exception's message, redacted and capped: the service's message can echo request text, and the SDK
   * appends it to whatever it read from the response body.
   */
  private def safeMessage(e: Throwable): String = Option(e.getMessage).fold("")(Redaction.safeBody(_))

  /**
   * An AWS failure as an [[org.llm4s.error.LLMError]], with the service's HTTP status and request id wherever the
   * error type holds them (#3132): `ThrottlingException` a retryable `RateLimitError`, `ServiceQuotaExceededException`
   * (a hard account quota) a `ServiceError` that is not retried, `ResourceNotFoundException` and an invalid model
   * identifier a `ModelNotFoundError` naming the model, and `ModelTimeoutException` a `TimeoutError`.
   *
   * @param model         the model the failed call asked for
   * @param operation     the call, as a `TimeoutError` names it
   * @param configuredFor how long the call was allowed to take, when a limit was set
   */
  private[provider] def toError(
    throwable: Throwable,
    config: BedrockConfig,
    model: ModelName,
    operation: String,
    configuredFor: Option[FiniteDuration]
  ): LLMError = {
    val timeout = configuredFor.getOrElse(FiniteDuration(0, TimeUnit.SECONDS))
    unwrap(throwable) match {
      case e: BedrockRuntimeException =>
        val status  = e.statusCode()
        val message = safeMessage(e)
        val mapped: LLMError = e match {
          case _: ThrottlingException => RateLimitError(BedrockProvider.id).withDetail(message).withHttpStatus(status)
          case _: ServiceQuotaExceededException => ServiceError(status, BedrockProvider.id, message)
          case _: ResourceNotFoundException => ModelNotFoundError(BedrockProvider.id, message).withHttpStatus(status)
          case _: ModelTimeoutException =>
            TimeoutError(message, timeout, operation, Some(e)).withContext("endpoint", endpointLabel(config))
          case _: ValidationException =>
            // "Input is too long for requested model" is the typed context-length error, "The provided model
            // identifier is invalid" the model-not-found one
            HttpErrorMapper
              .typed(400, Set.empty, message, BedrockProvider.id)
              .getOrElse(ValidationError("request", message).withHttpStatus(400))
          case _: AccessDeniedException            => AuthenticationError(BedrockProvider.id, message, status.toString)
          case _ if status == 401 || status == 403 => AuthenticationError(BedrockProvider.id, message, status.toString)
          case _                                   => ServiceError(status, BedrockProvider.id, message)
        }
        HttpErrorMapper.naming(
          HttpErrorMapper.withRequestId(mapped, Option(e.requestId()).filter(_.nonEmpty)),
          model.asString
        )
      case e: ApiCallTimeoutException =>
        TimeoutError(safeMessage(e), timeout, operation, Some(e)).withContext("endpoint", endpointLabel(config))
      // The SDK reports "no credentials" as a client exception; retrying cannot fix it.
      case e: SdkClientException
          if Option(e.getMessage).exists(_.toLowerCase(java.util.Locale.ROOT).contains("credentials")) =>
        AuthenticationError(BedrockProvider.id, safeMessage(e))
      case e: SdkClientException =>
        NetworkError(safeMessage(e), Some(e), endpointLabel(config))
      case e => SdkErrorMapper(e, BedrockProvider.id)
    }
  }

  /** The async client reports failures wrapped in `CompletionException`. */
  private def unwrap(t: Throwable): Throwable =
    t match {
      case e: java.util.concurrent.CompletionException if e.getCause != null => unwrap(e.getCause)
      case other                                                             => other
    }

  private[provider] def credentialsFor(config: BedrockConfig): AwsCredentialsProvider =
    config.credentials match {
      case Some(c) =>
        // An empty AWS_SESSION_TOKEN is "no token", not a token of "".
        val credentials: AwsCredentials = c.sessionToken.map(_.reveal).filter(_.trim.nonEmpty) match {
          case Some(token) => AwsSessionCredentials.create(c.accessKeyId.reveal, c.secretAccessKey.reveal, token)
          case None        => AwsBasicCredentials.create(c.accessKeyId.reveal, c.secretAccessKey.reveal)
        }
        StaticCredentialsProvider.create(credentials)
      case None =>
        config.profile match {
          case Some(profile) => ProfileCredentialsProvider.create(profile)
          case None          => DefaultCredentialsProvider.builder().build()
        }
    }

  /**
   * The arguments of a `toolUse` block, converted from the SDK's `Document`. The input is the model's
   * own JSON. The SDK's bundled Jackson parser admits it up to about 1,000 levels of nesting, about
   * twice the 512 the library handles (#1562), and `documentToUjson`, `ujsonToDocument` and every
   * traversal of the value in between - the agent loop's rendering, the next turn's request body -
   * recurse once per level; a `StackOverflowError` is not an `Exception`, so it escapes every `Result`.
   * The depth is therefore measured first, iteratively, and an input over the limit is a malformed
   * tool call - never converted, never sent back - as it is for Anthropic and Ollama (#1648). Within
   * the limit the recursion is shallow enough for a 1 MB thread stack.
   */
  private[provider] def toolCallArguments(input: Document): Result[ujson.Value] =
    if (exceedsDepth(input, BoundedJson.MaxDepth))
      Left(
        ProcessingError(
          "bedrock-tool-calls",
          s"malformed tool call: arguments are nested more than ${BoundedJson.MaxDepth} levels deep"
        )
      )
    else Right(documentToUjson(input))

  /**
   * Whether `doc` nests lists and maps more than `maxDepth` levels deep (a scalar is 0 deep, `[1]` is
   * 1). Walked with an explicit stack, not the recursive visitor, so a document of any depth can be
   * measured, and the walk stops as soon as the limit is passed.
   */
  private[provider] def exceedsDepth(doc: Document, maxDepth: Int): Boolean = {
    @tailrec
    def walk(pending: List[(Document, Int)]): Boolean =
      pending match {
        case Nil => false
        case (d, depth) :: rest =>
          val container = d.isList || d.isMap
          if (!container) walk(rest)
          else if (depth + 1 > maxDepth) true
          else {
            val children = if (d.isList) d.asList().asScala.toList else d.asMap().values().asScala.toList
            walk(children.map(child => (child, depth + 1)) ::: rest)
          }
      }
    walk(List((doc, 0)))
  }

  private[provider] def ujsonToDocument(value: ujson.Value): Document =
    value match {
      case ujson.Str(s) => Document.fromString(s)
      case ujson.Num(n) =>
        // Whole numbers go as integers: a tool schema of `integer` rejects "3.0".
        if (n.isWhole && math.abs(n) < 1e15) Document.fromNumber(java.math.BigDecimal.valueOf(n.toLong))
        else Document.fromNumber(java.math.BigDecimal.valueOf(n))
      case ujson.Bool(b) => Document.fromBoolean(b)
      case ujson.Null    => Document.fromNull()
      case ujson.Arr(arr) =>
        Document.fromList(arr.map(ujsonToDocument).toList.asJava)
      case ujson.Obj(obj) =>
        val m = new java.util.LinkedHashMap[String, Document]()
        obj.foreach { case (k, v) => m.put(k, ujsonToDocument(v)) }
        Document.fromMap(m)
    }

  private[provider] def documentToUjson(doc: Document): ujson.Value = {
    val visitor = new software.amazon.awssdk.core.document.DocumentVisitor[ujson.Value] {
      override def visitNull(): ujson.Value = ujson.Null
      override def visitBoolean(b: java.lang.Boolean): ujson.Value =
        ujson.Bool(b.booleanValue())
      override def visitNumber(n: software.amazon.awssdk.core.SdkNumber): ujson.Value =
        ujson.Num(n.doubleValue())
      override def visitString(s: String): ujson.Value = ujson.Str(s)
      override def visitList(list: java.util.List[Document]): ujson.Value =
        ujson.Arr(list.asScala.map(_.accept(this)).toSeq*)
      override def visitMap(map: java.util.Map[String, Document]): ujson.Value =
        ujson.Obj.from(map.asScala.map { case (k, v) => k -> v.accept(this) })
    }
    doc.accept(visitor)
  }
}

/**
 * The AWS SDK HTTP clients for a [[BedrockConfig]]'s `network`: its proxy and TLS material on the
 * synchronous Apache client `Converse` uses and the Netty client `ConverseStream` uses.
 *
 * With no proxy and no TLS material the SDK keeps its own default clients, which read the JVM's proxy
 * properties and the `HTTPS_PROXY` variables themselves, as before the setting existed. Once llm4s
 * configures a proxy, the SDK's own proxy discovery is turned off, so the llm4s setting - including a
 * `nonProxyHosts` entry that sends the endpoint direct - is the only one in force. The endpoint is the
 * configured `endpointUrl`, else `bedrock-runtime.<region>.amazonaws.com`.
 *
 * The AWS credential providers (instance metadata, STS) build their own clients and are not routed here.
 */
private[provider] object BedrockNetwork {

  /** The host the client calls: the endpoint override's, else the regional Bedrock runtime endpoint. */
  def endpointHost(config: BedrockConfig): String =
    config.endpointUrl
      .flatMap(url => Try(URI.create(url.asUrl.trim)).toOption.flatMap(u => Option(u.getHost)))
      .getOrElse(s"bedrock-runtime.${config.region}.amazonaws.com")

  private def isPlainHttp(config: BedrockConfig): Boolean =
    config.endpointUrl.exists(_.asUrl.trim.regionMatches(true, 0, "http://", 0, 7))

  private def tls(config: BedrockConfig): Option[TlsMaterial] =
    HttpNetwork.tlsMaterial(config.network.tls).fold(e => throw new IllegalArgumentException(e.message), identity)

  /** The synchronous client for `config`, or `None` to keep the SDK's default. */
  def syncHttpClient(config: BedrockConfig): Option[Apache5HttpClient.Builder] =
    if (config.network.isDefault) None
    else {
      val builder = Apache5HttpClient.builder()
      config.network.proxy.foreach { _ =>
        val proxy =
          Apache5ProxyConfiguration.builder().useSystemPropertyValues(false).useEnvironmentVariableValues(false)
        config.network.proxyFor(endpointHost(config)).foreach { p =>
          proxy.endpoint(URI.create(s"http://${p.host}:${p.port}"))
          p.credentials.foreach { case (user, password) => proxy.username(user).password(password.reveal) }
        }
        builder.proxyConfiguration(proxy.build())
      }
      tls(config).foreach { material =>
        builder.tlsTrustManagersProvider(() => Array[TrustManager](material.trustManager))
        if (material.keyManagers.nonEmpty) builder.tlsKeyManagersProvider(() => material.keyManagers.toArray)
      }
      Some(builder)
    }

  /**
   * The streaming client for `config`, or `None` to keep the SDK's default.
   *
   * The SDK's async client speaks HTTP/2, which over a cleartext URL means h2c with prior knowledge: an
   * HTTP/1.1-only proxy or stub server cannot answer it. TLS endpoints negotiate the protocol, so only a
   * plain `http` override is pinned to HTTP/1.1.
   */
  def asyncHttpClient(config: BedrockConfig): Option[NettyNioAsyncHttpClient.Builder] =
    if (config.network.isDefault && !isPlainHttp(config)) None
    else {
      val builder = NettyNioAsyncHttpClient.builder()
      if (isPlainHttp(config)) builder.protocol(Protocol.HTTP1_1)
      config.network.proxy.foreach { _ =>
        val proxy = NettyProxyConfiguration.builder().useSystemPropertyValues(false).useEnvironmentVariableValues(false)
        config.network.proxyFor(endpointHost(config)).foreach { p =>
          proxy.scheme("http").host(p.host).port(p.port)
          p.credentials.foreach { case (user, password) => proxy.username(user).password(password.reveal) }
        }
        builder.proxyConfiguration(proxy.build())
      }
      tls(config).foreach { material =>
        builder.tlsTrustManagersProvider(() => Array[TrustManager](material.trustManager))
        if (material.keyManagers.nonEmpty) builder.tlsKeyManagersProvider(() => material.keyManagers.toArray)
      }
      Some(builder)
    }
}
