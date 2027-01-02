package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.annotation.Stable
import org.llm4s.security.{ KnownSecrets, Secret, TokenGenerations }
import org.llm4s.error.{
  AuthenticationError,
  ConfigurationError,
  ContentFilteredError,
  LLMError,
  NetworkError,
  TroubleshootingLinks,
  ValidationError,
  ValidationUnsupportedError
}
import org.llm4s.http.HttpNetworkSettings
import org.llm4s.http.{ HttpFailures, Llm4sHttpClient }
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.auth.{
  AccessTokenProvider,
  ApiKeyProvider,
  CachingAccessTokenProvider,
  TokenExchange,
  TokenExchangeConfig
}
import org.llm4s.llmconnect.config.{ OpenAICompatibleConfig, ProviderConfig, ProviderTimeouts }
import org.llm4s.llmconnect.provider.OpenAICompatibleClient.StreamToolCalls
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.ProviderResultOps.*
import org.llm4s.llmconnect.streaming.{ SSEParser, StreamingAccumulator }
import org.llm4s.llmconnect.{ BaseLifecycleLLMClient, ProviderExchangeLogging }
import org.llm4s.metrics.MetricsCollector
import org.llm4s.model.{ AdjustmentLog, ModelCapabilities, ModelRegistryService, UnmappedOptions }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.util.{ BoundedJson, Redaction }

import java.io.{ BufferedReader, InputStream, InputStreamReader }
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.util.{ Try, Using }

/**
 * An [[org.llm4s.llmconnect.LLMClient]] for any endpoint speaking the OpenAI
 * `/chat/completions` API, with no SDK.
 *
 * This is the one implementation behind the generic `openai-compatible`
 * provider and behind `DeepSeekClient`, `ZaiClient` and `OpenRouterClient`,
 * which used to be three near-identical copies of it
 * ([[https://github.com/llm4s/llm4s/issues/1132 #1132]]). What differs between
 * providers is an [[OpenAICompatibleDialect]]; everything else is here:
 *
 *  - `complete`: POST `<baseUrl>/chat/completions`, Bearer auth when there is a
 *    key, `HttpErrorMapper` for non-2xx replies, cost estimation, and a
 *    two-minute timeout ([[OpenAICompatibleClient.RequestTimeout]]);
 *  - `streamComplete`: the same with `"stream": true`, read as server-sent
 *    events until `[DONE]`, each delta fanned out to one chunk per tool call,
 *    with a five-minute timeout ([[OpenAICompatibleClient.StreamTimeout]]). A stream
 *    that ends without a `finish_reason` or `[DONE]`, or carries an `error` event, is
 *    a `Left`: what was delivered is not a finished reply;
 *  - request building: role mapping, sampling parameters, tools and
 *    `response_format`;
 *  - one provider exchange recorded per call, success or failure; and the
 *    response body closed on every path, success or failure.
 *
 * Build one with the companion's `apply`: from an `OpenAICompatibleConfig`, or from [[OpenAICompatibleClient.Settings]]
 * and a dialect. The constructor is not public, so nothing outside this module extends the class: a vendor's
 * departures from the standard format are an [[OpenAICompatibleDialect]], never a subclass.
 *
 * @param settings        where to send requests and what to report.
 * @param dialect         how this provider departs from the standard format.
 * @param metrics         receives per-call latency and token-usage events.
 * @param exchangeLogging where raw request/response exchanges are recorded, if anywhere.
 * @param suppliedHttpClient the HTTP client to send requests through, which the caller keeps owning (#2341);
 *                        by default one built from `settings.network`, closed with this client.
 */
@Stable
class OpenAICompatibleClient private[provider] (
  settings: OpenAICompatibleClient.Settings,
  dialect: OpenAICompatibleDialect,
  protected val metrics: MetricsCollector = MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled,
  suppliedHttpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
)(using val registryService: ModelRegistryService)
    extends BaseLifecycleLLMClient {

  // A refreshed bearer must reach the request: a dialect `Authorization` header would replace it, and a 401
  // would retry with the same stale header. `OpenAICompatibleConfig.validate` refuses the generic provider's
  // config; this covers settings and dialects built by hand.
  if (OpenAICompatibleClient.overridesDynamicBearer(settings.credential, dialect.headers))
    throw new IllegalArgumentException(OpenAICompatibleClient.AuthorizationHeaderRefusal)

  // A refreshed bearer is an exchanged or federated token: it goes only to an `https` base URL (plain `http`
  // only to a loopback host), and an exchange only to an `https` token endpoint - the rules
  // `OpenAICompatibleConfig.validate` applies to the generic provider's config, applied here to settings built
  // by hand, so no token is fetched or sent before they hold.
  OpenAICompatibleClient
    .insecureDynamicCredential(settings)
    .foreach(message => throw new IllegalArgumentException(message))

  // A blank static key would be sent as `Authorization: Bearer `: a server that needs no key takes
  // `Credential.Anonymous`, which sends no `Authorization` header at all.
  OpenAICompatibleClient
    .blankStaticKey(settings)
    .foreach(message => throw new IllegalArgumentException(message))

  // A key sent over plain http to a host that is not loopback travels in clear: warned once, not refused, since a
  // model server on a private network often runs without TLS (#3131).
  OpenAICompatibleClient
    .clearTextKey(settings)
    .foreach(message => org.slf4j.LoggerFactory.getLogger(classOf[OpenAICompatibleClient]).warn(message))

  // A configured credential header and the exchange's client id are scrubbed from any error built from a reply.
  OpenAICompatibleClient.registerCredentials(settings, dialect.headers)

  // Each dynamic bearer is registered before it is sent, so an error body echoing it is scrubbed; the generation
  // before the previous one is released. The provider may be the caller's own code, so it is registered here.
  private val bearers = new TokenGenerations

  // The supplied client, or one routed by the settings' proxy and TLS settings; scoped to the provider package so
  // specs can substitute one
  private[provider] val httpClient: Llm4sHttpClient = Llm4sHttpClient.resolve(suppliedHttpClient, settings.network)
  private val logger                                = org.slf4j.LoggerFactory.getLogger(getClass)
  private val endpoint = OpenAICompatibleUrls.endpoint(settings.baseUrl, "/chat/completions")

  protected def clientDescription: String = s"${settings.displayName} client for model ${settings.model}"
  protected def provider: ProviderId      = ProviderId(settings.providerName)
  protected def modelName: ModelName      = settings.model

  // sealed thinking is replayed only to the provider and model that produced it (see ReplayOrigin);
  // this is the origin a request is about to be sent to
  private val replayOrigin = ReplayOrigin(settings.providerName, settings.model.asString)

  // what the dialect could not send goes on every Completion; this warns once per model and option
  private lazy val adjustmentLog = new AdjustmentLog(settings.providerName)

  /** This client's model's registry capabilities, looked up once: under the provider's own ids first. */
  private lazy val capabilities: Option[ModelCapabilities] =
    registryService
      .lookup(ProviderId(settings.providerName), settings.model)
      .toOption
      .map(_.capabilities)

  override def complete(
    conversation: Conversation,
    options: CompletionOptions
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    renderRequest(conversation, options, stream = false).flatMap { (requestText, adjustments) =>
      withAuthRetry { headers =>
        httpClient
          .post(endpoint, headers, requestText, requestTimeout)
          .tapLeft(error => recordExchange(startedAt, requestText, None, Left(error)))
          .flatMap { response =>
            val body = response.body
            logger.debug(s"Response status: ${response.statusCode}")
            // a plain slf4j logger builds the message first: redact only for a line that is logged (#2631)
            if (logger.isDebugEnabled) logger.debug(s"Response body: ${Redaction.safeBody(body, 1000)}")
            val result =
              if (response.statusCode >= 200 && response.statusCode < 300)
                Try(parseCompletion(readReply(body))).toResult.flatten
                  .flatMap(filteredReply)
                  .flatMap(ToolCallRules.checked)
                  .map(bindThinking(_, conversation, options).withAdjustments(adjustments))
              else errorResponse(response.statusCode, body, response.headers)
            recordExchange(startedAt, requestText, Some(body), result)
            result
          }
      }
    }
  }

  override def streamComplete(conversation: Conversation, options: CompletionOptions = CompletionOptions())(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = completeWithMetrics {
    val startedAt = Instant.now()
    renderRequest(conversation, options, stream = true).flatMap { (requestText, adjustments) =>
      // Each attempt records its own exchange. A non-200 reply is mapped before any event is
      // read, so `onChunk` has not been called when an attempt is retried.
      withAuthRetry { headers =>
        val rawStream = new StringBuilder
        val result =
          httpClient
            .postStream(endpoint, headers, requestText, streamTimeout)
            .flatMap(response =>
              consumeStream(
                response.statusCode,
                response.body,
                rawStream,
                onChunk,
                response.headers
              )
            )
            .map(bindThinking(_, conversation, options).withAdjustments(adjustments))
        recordExchange(startedAt, requestText, Option.when(rawStream.nonEmpty)(rawStream.result()), result)
        result
      }
    }
  }

  /**
   * Turns a streaming response into a completion, closing `body` on every path: an error
   * status, a malformed event, an exception from `onChunk`, or success. (Two of the three
   * clients this replaced leaked the body on an error status.) Everything read is appended to
   * `rawStream` for the exchange log. An error body is scrubbed of registered credentials before it is
   * mapped to an error.
   */
  private[provider] def consumeStream(
    statusCode: Int,
    body: InputStream,
    rawStream: StringBuilder,
    onChunk: StreamedChunk => Unit,
    headers: Map[String, Seq[String]] = Map.empty
  ): Result[Completion] =
    if (statusCode != 200) {
      val errorBody =
        Try(Using.resource(body)(in => new String(in.readAllBytes(), StandardCharsets.UTF_8)))
          .getOrElse("<error body unreadable>")
      rawStream.append(errorBody)
      errorResponse(statusCode, errorBody, headers)
    } else
      // A failure while reading the open body is classified as a transport failure would be
      Try(Using.resource(body)(readStream(_, rawStream, onChunk))).toEither.left
        .map(HttpFailures.streamReadError(_, endpoint, streamTimeout))
        .flatten

  /**
   * Reads an SSE body to `[DONE]` or end of stream; the caller closes it. A `Right` means the model
   * finished: the stream said so with a `finish_reason` or `[DONE]` (a server may send only one), and
   * reported no `error` event. Reading stops at an `error` event. Chunks delivered before either
   * failure stay delivered.
   */
  private def readStream(
    body: InputStream,
    rawStream: StringBuilder,
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = {
    val accumulator = StreamingAccumulator(settings.model)
    val toolCalls   = new StreamToolCalls
    val details     = Vector.newBuilder[ujson.Value]
    val sseParser   = SSEParser.createStreamingParser()
    val reader      = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))
    var usage       = Option.empty[TokenUsage]
    var servedModel = Option.empty[String]
    var ended       = false
    var done        = false
    var failure     = Option.empty[LLMError]
    var filtered    = Option.empty[ContentFilteredError] // a content-filter finish: the stream's end
    var textLength  = 0                                  // characters of answer text delivered
    val lines =
      Iterator.continually(if (failure.isEmpty && !done) reader.readLine() else null).takeWhile(_ != null).map { line =>
        rawStream.append(line).append('\n')
        line + "\n"
      }
    // the end of the body ends an event that no blank line closed
    (lines ++ Iterator.single("\n").filter(_ => failure.isEmpty && !done)).foreach { chunk =>
      sseParser.addChunk(chunk)
      while (sseParser.hasEvents && failure.isEmpty && !done)
        sseParser.nextEvent().foreach { event =>
          if (event.data.contains("[DONE]")) {
            ended = true
            done = true
          }
          event.data.filter(_ != "[DONE]").foreach { data =>
            val json = readReply(data)
            failure = streamedError(json)
            // Usage arrives on the last event, alongside the final delta or on an event of its
            // own with no choices. A later report replaces an earlier one; one without both
            // counts is ignored rather than failing the stream.
            streamedUsage(json).foreach(u => usage = Some(u))
            // the model that served the request, which a router may choose; reported as `Completion.model`
            json.obj.get("model").flatMap(_.strOpt).filter(_.nonEmpty).foreach(m => servedModel = Some(m))
            details ++= streamedThinkingDetails(json)
            if (failure.isEmpty && filtered.isEmpty) {
              val chunks = parseStreamingChunks(json, toolCalls)
              // a content-filter finish fails the stream, as the same reply fails `complete`; the text already
              // delivered stays delivered, and the event that stopped it is not. Reading goes on to the end,
              // since the usage the call was billed may come on an event of its own.
              ChatCompletionsFinishReason.filtered(
                provider,
                chunks.flatMap(_.finishReason).headOption,
                textLength + chunks.flatMap(_.contentDelta).map(_.length).sum,
                None
              ) match {
                case Some(stopped) =>
                  ended = true
                  filtered = Some(stopped)
                case None =>
                  chunks.foreach { chunk =>
                    chunk.finishReason.foreach { reason =>
                      ended = true
                      ChatCompletionsFinishReason.failed(provider, Some(reason)).foreach(e => failure = Some(e))
                    }
                    textLength += chunk.contentDelta.map(_.length).getOrElse(0)
                    accumulator.addChunk(chunk)
                    onChunk(chunk)
                  }
              }
            }
          }
        }
    }
    // `StreamingAccumulator.toCompletion` puts the tool calls on the message only; a
    // non-streaming `complete` also reports them as `Completion.toolCalls`, so this does too.
    val opaqueThinking = dialect.decodeThinkingDetails(details.result())
    val unfinished = Option.when(!ended)(
      NetworkError(
        "stream ended without a finish_reason or [DONE]; the reply is incomplete",
        None,
        HttpFailures.safeEndpoint(endpoint)
      )
    )
    failure
      .orElse(filtered.map(_.withUsage(usage)))
      .orElse(unfinished)
      .toLeft(())
      .flatMap(_ => accumulator.toCompletion)
      .map { c =>
        val finalUsage = usage.orElse(c.usage)
        val message =
          if (opaqueThinking.isEmpty) c.message else c.message.withThinking(c.message.thinking ++ opaqueThinking)
        c.withMessage(message)
          .withModel(servedModel.map(ModelName(_)).getOrElse(settings.model))
          .withUsage(finalUsage)
          .withEstimatedCost(finalUsage.flatMap(u => CostEstimator.estimate(provider, settings.model, u)))
      }
  }

  /**
   * Parses a reply body or a stream event, throwing on one nested more than `BoundedJson`'s limit
   * as on malformed JSON; the caller turns either into a `Left`. Every reader of the value, and
   * `ujson.Value.InvalidData`'s message when a reader meets an unexpected shape, recurses once per
   * nesting level, so a 100,000-deep array overflowed the stack, and `Try` does not catch a
   * `StackOverflowError` ([[https://github.com/llm4s/llm4s/issues/1658 #1658]]).
   */
  private def readReply(text: String): ujson.Value =
    if (BoundedJson.exceedsDepth(text)) throw new IllegalArgumentException(BoundedJson.tooDeep().message)
    else ujson.read(text)

  /** The failure an event reports in an `error` field; see [[OpenAICompatibleClient.streamedError]]. */
  private def streamedError(json: ujson.Value): Option[LLMError] =
    json.objOpt.flatMap(_.get("error")).flatMap(OpenAICompatibleClient.streamedError(_, provider))

  /** The replay data on a streamed event's delta, if it has one. */
  private def streamedThinkingDetails(json: ujson.Value): Seq[ujson.Value] =
    json.obj
      .get("choices")
      .flatMap(_.arrOpt)
      .flatMap(_.headOption)
      .flatMap(_.obj.get("delta"))
      .toSeq
      .flatMap(dialect.thinkingDetails)

  /**
   * `completion` with any sealed thinking on its message bound to the request it answered, so that
   * it is replayed only while that request is unchanged (see [[ThinkingReplay]]). A completion with
   * no sealed thinking is returned as it is.
   *
   * The origin is the configured model, the one the next request is checked against, not the model
   * the response reports: a router (OpenRouter's `openrouter/auto`, model fallbacks) chooses the
   * serving model per request and reports it in `completion.model`, and OpenRouter requires the
   * complete `reasoning_details` sequence on a tool-call continuation, so binding to the served
   * model would unseal every routed turn and drop that sequence. Changing the configured model
   * still unseals every earlier turn.
   */
  private def bindThinking(completion: Completion, conversation: Conversation, options: CompletionOptions): Completion =
    if (!completion.message.hasSealedThinking) completion
    else completion.withMessage(ThinkingReplay.bind(replayOrigin, completion.message, conversation.messages, options))

  /** The rendered request and what the dialect could not send, which goes on the `Completion`. */
  private def renderRequest(
    conversation: Conversation,
    options: CompletionOptions,
    stream: Boolean
  ): Result[(String, Seq[RequestAdjustment])] =
    // An empty `messages` array is rejected by every chat-completions endpoint; saying so here
    // costs no round trip and names the problem. The check is on the messages that will be
    // sent, not the conversation: a dialect that drops empty assistant turns (Mistral) can
    // reduce a non-empty conversation to nothing.
    Either
      .cond(
        sendableMessages(conversation, options).nonEmpty,
        (),
        ValidationError("conversation", s"${settings.displayName} requires at least one message")
      )
      // a part the dialect cannot send fails here, typed, before anything is built or sent
      .flatMap(_ =>
        PartEncoding.check(
          provider,
          sendableMessages(conversation, options),
          dialect.encodeUserPart,
          PartEncoding.textOnly
        )
      )
      .flatMap { _ =>
        Try {
          val (body, adjustments) = buildRequest(conversation, options)
          if (stream) {
            body("stream") = true
            if (dialect.streamUsageOption) body("stream_options") = ujson.Obj("include_usage" -> true)
          }
          (body.render(), adjustments)
        }.toResult
      }
      .tapRight { (requestText, adjustments) =>
        adjustmentLog.record(settings.model.asString, adjustments)
        logger.debug(s"Sending request to ${settings.displayName} API at $endpoint")
        if (logger.isDebugEnabled) logger.debug(s"Request body: ${Redaction.safeBody(requestText, 1000)}")
      }
      .tapLeft(error => recordExchange(Instant.now(), "", None, Left(error)))

  /**
   * How long `complete` waits for a response before failing with a timeout. It used to wait
   * forever: `complete` set no timeout, as the old `DeepSeekClient`, `ZaiClient` and
   * `OpenRouterClient` had not (#912), so an endpoint that accepted the connection and never
   * answered hung the caller. Scoped to the provider package so specs can shorten it.
   */
  private[provider] def requestTimeout: FiniteDuration =
    settings.timeouts.requestOr(OpenAICompatibleClient.RequestTimeout)

  /** The timeout `streamComplete` sends with its request. See [[requestTimeout]]. */
  private[provider] def streamTimeout: FiniteDuration =
    settings.timeouts.streamOr(OpenAICompatibleClient.StreamTimeout)

  /**
   * Where a dynamic credential's tokens come from. An [[OpenAICompatibleClient.Credential.Exchange]]
   * exchanges through this client's own [[httpClient]] - lazily, so a spec's substitute is the one
   * used - which `releaseResources` closes with everything else - and with the section's request timeout
   * ([[requestTimeout]]), so a slow token endpoint is given up on when a slow completion would be.
   */
  private lazy val tokenProvider: Option[AccessTokenProvider] = settings.credential match
    case OpenAICompatibleClient.Credential.Dynamic(provider) => Some(provider)
    case OpenAICompatibleClient.Credential.Exchange(config) =>
      Some(new CachingAccessTokenProvider(TokenExchange.rfc8693(config, httpClient, timeout = requestTimeout)))
    case _ => None

  /** The current bearer value, if this client sends one. */
  private def bearer(): Result[Option[String]] = settings.credential match
    case OpenAICompatibleClient.Credential.Anonymous   => Right(None)
    case OpenAICompatibleClient.Credential.Static(key) => Right(Some(key.reveal))
    // Asked on every request, so a rotated key is sent from the next one on; like a Dynamic provider, the
    // caller's code: one that throws fails the request instead of escaping it.
    case OpenAICompatibleClient.Credential.Rotating(keys) =>
      CachingAccessTokenProvider.guarded(keys.current()).map(key => Some(key.asKey))
    // A Dynamic provider is the caller's code: one that throws fails the request instead of escaping it.
    case _ =>
      tokenProvider.fold[Result[Option[String]]](Right(None))(p =>
        CachingAccessTokenProvider.guarded(p.current()).map { token =>
          bearers.rotate(token.reveal)
          Some(token.reveal)
        }
      )

  /**
   * The headers every request carries, for bearer value `token`. A header the dialect repeats is
   * sent once, its values comma-joined in order, which HTTP defines as equivalent (RFC 9110
   * section 5.3). Scoped to the provider package so specs can inspect them.
   */
  private[provider] def requestHeaders(token: Option[String]): Map[String, String] = {
    // header names are case-insensitive: with a bearer to send, a configured `authorization` in any case is left out
    // rather than sent beside it as a second value (#3131)
    val configured = OpenAICompatibleClient
      .combineRepeated(dialect.headers)
      .filterNot((name, _) => token.isDefined && name.equalsIgnoreCase("Authorization"))
    Map("Content-Type" -> "application/json") ++ token.map(t => "Authorization" -> s"Bearer $t") ++ configured
  }

  /**
   * Sends with the current token; when the credential is dynamic and the reply is a 401, reports the
   * token rejected, fetches a fresh one and sends exactly once more. A 403 is not retried: the token
   * was accepted and it is the permission that is missing, which a new token does not change. A
   * failure to obtain a token is returned as is, never retried here. A retry that is rejected too
   * reports its token rejected as well before returning the 401, so the next call fetches afresh
   * rather than resending a token the server has already refused.
   */
  private def withAuthRetry[A](send: Map[String, String] => Result[A]): Result[A] = {
    def attempt(token: Option[String]): Result[A] = {
      // A refreshed token stays registered until this request's reply has been scrubbed and logged, however many
      // newer requests rotate past it meanwhile.
      val result = (token, tokenProvider) match
        case (Some(t), Some(_)) => bearers.holding(t)(send(requestHeaders(token)))
        case _                  => send(requestHeaders(token))
      (result, token) match
        case (Left(e: AuthenticationError), Some(rejected)) if e.code.contains("401") =>
          tokenProvider.foreach(p => Try(p.invalidate(Secret.unregistered(rejected))))
        case _ => ()
      result
    }
    bearer().flatMap { token =>
      attempt(token) match
        case Left(e: AuthenticationError) if e.code.contains("401") && tokenProvider.isDefined && token.isDefined =>
          bearer().flatMap(attempt)
        case result => result
    }
  }

  /**
   * The messages of `conversation` that go into a request, as they may be replayed: every assistant
   * turn whose sealed thinking no longer matches the conversation before it unsealed
   * ([[ThinkingReplay.replayable]]), and then all of them, except an assistant
   * turn with no text, no tool calls and no thinking the dialect encodes, when the dialect does
   * not send empty turns ([[OpenAICompatibleDialect.sendEmptyAssistantTurns]]). Both the request
   * body and the empty-conversation check use this, so they cannot disagree.
   *
   * A thinking-only turn - a generation that hit its token limit while still reasoning - is not
   * empty for a dialect that encodes thinking: Mistral asks for the full assistant message,
   * thinking chunks included, to be replayed, and its thinking chunk is `content`. For a dialect
   * that drops thinking ([[OpenAICompatibleDialect.encodeThinking]] adds nothing) the turn is
   * still empty and still left out.
   */
  private def sendableMessages(conversation: Conversation, options: CompletionOptions): Seq[Message] =
    ThinkingReplay.replayable(replayOrigin, conversation.messages, options).filterNot {
      case am: AssistantMessage =>
        !dialect.sendEmptyAssistantTurns && am.text.forall(_.isEmpty) && am.toolCalls.isEmpty &&
        !encodesThinking(am)
      case _ => false
    }

  /** Whether the dialect adds anything to an assistant message for `am`'s thinking. */
  private def encodesThinking(am: AssistantMessage): Boolean =
    am.hasThinking && {
      val probe = ujson.Obj("role" -> "assistant")
      dialect.encodeThinking(probe, am.thinking)
      probe.value.keySet != Set("role")
    }

  /**
   * Builds the request body for `conversation`, without the `stream` flag.
   * Scoped to the provider package so specs can inspect it.
   */
  private[provider] def createRequestBody(conversation: Conversation, options: CompletionOptions): ujson.Obj =
    buildRequest(conversation, options)._1

  /** The request body, as [[createRequestBody]] builds it, and what the dialect could not send (RFC 0008). */
  private def buildRequest(
    conversation: Conversation,
    options: CompletionOptions
  ): (ujson.Obj, Seq[RequestAdjustment]) = {
    val messages = sendableMessages(conversation, options).map {
      case um: UserMessage if !um.parts.exists(ContentPart.isMedia) =>
        ujson.Obj("role" -> "user", "content" -> dialect.encodeContent(um.content))
      case um: UserMessage =>
        // checked by renderRequest: every part is one the dialect encodes
        ujson.Obj("role" -> "user", "content" -> ujson.Arr.from(um.parts.map(dialect.encodeUserPart)))
      case SystemMessage(content) =>
        ujson.Obj("role" -> dialect.systemRole, "content" -> dialect.encodeContent(content))
      case am: AssistantMessage =>
        val content   = am.text
        val toolCalls = am.toolCalls
        val message   = ujson.Obj("role" -> "assistant")
        content.filter(_.nonEmpty) match {
          case Some(text) => message("content") = dialect.encodeContent(text)
          case None if dialect.alwaysSendAssistantContent =>
            message("content") = content.fold[ujson.Value](ujson.Null)(ujson.Str(_))
          case None => ()
        }
        if (toolCalls.nonEmpty) {
          message("tool_calls") = ujson.Arr.from(toolCalls.map { tc =>
            ujson.Obj(
              "id"       -> dialect.encodeToolCallId(tc.id.asString),
              "type"     -> "function",
              "function" -> ujson.Obj("name" -> tc.name, "arguments" -> tc.arguments.render())
            )
          })
        }
        if (am.hasThinking) dialect.encodeThinking(message, am.thinking)
        message
      case tm: ToolMessage =>
        // text only (checked by renderRequest); several text parts are sent as their text, joined
        ujson.Obj(
          "role"         -> "tool",
          "tool_call_id" -> dialect.encodeToolCallId(tm.toolCallId.asString),
          "content"      -> dialect.encodeContent(tm.content)
        )
    }

    val body = ujson.Obj(
      "model"    -> settings.model.asString,
      "messages" -> ujson.Arr.from(messages)
    )

    // the sampling options are sent only when the caller set them: unset, the provider's own defaults apply.
    // One the registry says the model rejects (`supports_sampling_params: false`) is not sent either (#2909).
    val (sampled, samplingAdjustments) = UnmappedOptions.sampling(settings.model.asString, options, capabilities)
    sampled.temperature.foreach(t => body("temperature") = t)
    sampled.topP.foreach(p => body("top_p") = p)
    options.maxTokens.foreach(mt => body("max_tokens") = mt)
    options.presencePenalty.foreach(p => body("presence_penalty") = p)
    options.frequencyPenalty.foreach(p => body("frequency_penalty") = p)
    if (options.tools.nonEmpty) body("tools") = ToolFunction.toolDefinitions(options.tools, strict = true)
    // after the messages: a dialect may add an instruction to them (#3066)
    val formatAdjustments = options.responseFormat.toList.flatMap(dialect.addResponseFormat(body, settings.model, _))
    val adjustments =
      samplingAdjustments ++ formatAdjustments ++ dialect.addReasoning(body, settings.model, options) ++ UnmappedOptions
        .promptCache(
          settings.model.asString,
          options
        ) ++
        UnmappedOptions.serviceTier(settings.displayName, options)
    (body, adjustments)
  }

  /**
   * A reply the content filter stopped (`finish_reason` `content_filter`) as a `ContentFilteredError`, with the
   * usage it was billed; any other reply unchanged.
   */
  private def filteredReply(c: Completion): Result[Completion] =
    ChatCompletionsFinishReason
      .filtered(provider, Some(c.finishReason), c.content.length, c.usage)
      // a reply the server failed partway is an error, as the same finish fails a stream (#3130)
      .orElse(ChatCompletionsFinishReason.failed(provider, Some(c.finishReason)))
      .toLeft(c)

  /**
   * Reads a non-streaming reply. Throws on a reply of the wrong shape; `complete` turns that into a `Left`. A tool
   * call whose arguments are not a JSON object, or that has none in a reply that did not end with `tool_calls` or
   * `stop`, is a `Left`, the malformed-tool-call `ProcessingError` (RFC 0009, Part 3).
   */
  private[provider] def parseCompletion(json: ujson.Value): Result[Completion] = {
    val choice       = json("choices")(0)
    val message      = choice("message")
    val finishReason = ChatCompletionsFinishReason.of(choice).getOrElse(FinishReason.Unknown)
    // a filtered reply's calls are not read: the filter fails the reply (`filteredReply`)
    val rawCalls =
      message.obj
        .get("tool_calls")
        .filterNot(_.isNull)
        .filterNot(_ => ChatCompletionsFinishReason.isFiltered(finishReason))
    for {
      toolCalls <- rawCalls.map(dialect.parseToolCalls).getOrElse(Right(Seq.empty))
      _ <- rawCalls.toSeq
        .flatMap(OpenAICompatibleDialect.blankArgumentCalls)
        .foldLeft[Result[Unit]](Right(()))((ok, name) =>
          ok.flatMap(_ => ToolCallRules.blankArguments(name, finishReason))
        )
    } yield parsedCompletion(json, choice, message, toolCalls, finishReason)
  }

  /**
   * The text of a `message` or `delta`: its `content`, else its `refusal` (OpenAI's, which gateways serving OpenAI
   * models pass on), the model's answer as `OpenAIClient` reads it.
   */
  private def replyText(reply: ujson.Value): Option[String] = {
    val content = reply.obj.get("content").flatMap(dialect.decodeContent)
    // an empty `content` stays as it was read when there is no refusal
    content.filter(_.nonEmpty).orElse(reply.obj.get("refusal").flatMap(_.strOpt)).orElse(content)
  }

  private def parsedCompletion(
    json: ujson.Value,
    choice: ujson.Value,
    message: ujson.Value,
    toolCalls: Seq[ToolCall],
    finishReason: FinishReason
  ): Completion = {
    val content = replyText(message)
    // a malformed usage report (`"usage": {}`) is dropped, as on a stream, not a failure of a delivered answer (#3130)
    val usage        = json.obj.get("usage").flatMap(u => Try(parseUsage(u)).toOption.flatten)
    val thinkingText = dialect.thinking(message).orElse(dialect.thinking(choice)).filter(_.nonEmpty)
    val thinking =
      thinkingText.map(ThinkingBlock.Text(_)).toSeq ++
        dialect.decodeThinkingDetails(dialect.thinkingDetails(message))

    Completion(
      id = json.obj.get("id").flatMap(_.strOpt).getOrElse(""),
      created = json.obj
        .get("created")
        .flatMap(_.numOpt)
        .flatMap(s => Try(Instant.ofEpochSecond(s.toLong)).toOption)
        .getOrElse(Instant.EPOCH),
      model = json.obj.get("model").flatMap(_.strOpt).map(ModelName(_)).getOrElse(settings.model),
      message = AssistantMessage(text = content, toolCalls = toolCalls.toList, thinking = thinking),
      usage = usage,
      estimatedCost = usage.flatMap(u => CostEstimator.estimate(provider, settings.model, u)),
      citations = parseCitations(message),
      finishReason = finishReason
    )
  }

  /**
   * The sources a reply cites: the `url_citation` entries of the message's `annotations`, in the
   * order sent, in the shape OpenAI documents for its search models and OpenRouter for `:online`
   * models, `{"type":"url_citation","url_citation":{"url","title","content","start_index","end_index"}}`.
   *
   * Lenient on purpose: a citation never fails a completion whose answer arrived. An entry of another
   * type, or without a non-empty `url`, is dropped (one is never made up), and a field of the wrong
   * type, or an index that is not a whole number of at least zero, is read as absent. Streamed events
   * are not read: neither provider documents where a stream carries them (#1216).
   */
  protected[provider] def parseCitations(message: ujson.Value): Seq[Citation] =
    message.objOpt
      .flatMap(_.get("annotations"))
      .flatMap(_.arrOpt)
      .map(_.toList.flatMap(parseCitation))
      .getOrElse(List.empty)

  private def parseCitation(annotation: ujson.Value): Option[Citation] =
    for {
      entry <- annotation.objOpt
      if entry.get("type").flatMap(_.strOpt).contains("url_citation")
      cited <- entry.get("url_citation").flatMap(_.objOpt)
      url   <- cited.get("url").flatMap(_.strOpt).filter(_.nonEmpty)
    } yield Citation(
      url = url,
      title = cited.get("title").flatMap(_.strOpt),
      citedText = cited.get("content").flatMap(_.strOpt),
      startIndex = citationIndex(cited, "start_index"),
      endIndex = citationIndex(cited, "end_index")
    )

  private def citationIndex(cited: collection.Map[String, ujson.Value], key: String): Option[Int] =
    cited.get(key).flatMap(_.numOpt).filter(n => n.isWhole && n >= 0 && n <= Int.MaxValue).map(_.toInt)

  /**
   * Token usage from a `usage` object, or from the first element of a `usage` array. Reasoning
   * tokens the provider counts inside `completion_tokens` ([[OpenAICompatibleDialect.reasoningInCompletion]])
   * are taken out of `completionTokens`, so they are counted once, as `thinkingTokens`.
   */
  private def parseUsage(usage: ujson.Value): Option[TokenUsage] =
    usage.objOpt.orElse(usage.arrOpt.flatMap(_.headOption).flatMap(_.objOpt)).map { u =>
      val prompt     = u("prompt_tokens").num.toInt
      val completion = u("completion_tokens").num.toInt
      val reasoning  = dialect.reasoningTokens(ujson.Obj.from(u))
      // TokenUsage.completionTokens never includes thinkingTokens: take them out where the provider counted them in
      val answer =
        if (dialect.reasoningInCompletion) math.max(0, completion - reasoning.fold(0)(math.max(0, _))) else completion
      TokenUsage(
        promptTokens = prompt,
        completionTokens = answer,
        totalTokens = u.get("total_tokens").flatMap(_.numOpt).map(_.toInt).getOrElse(prompt + completion),
        thinkingTokens = reasoning
      ).withCachedTokens(OpenAICompatibleClient.cachedTokens(u))
    }

  /**
   * The token usage a streamed event reports, if it reports a usable one.
   *
   * Providers that report usage on a stream do so on its last event - Mistral and DeepSeek
   * always, OpenAI and servers following it when asked with `stream_options.include_usage`
   * ([[OpenAICompatibleDialect.streamUsageOption]]) - either on the final delta or on an event
   * of its own with empty `choices`, and send `"usage": null` or omit it elsewhere. Unlike [[parseUsage]] on a completion, a malformed report here is
   * dropped rather than failing a stream whose text has already been delivered.
   */
  private def streamedUsage(json: ujson.Value): Option[TokenUsage] =
    json.objOpt.flatMap(_.get("usage")).flatMap(u => Try(parseUsage(u)).toOption.flatten)

  /**
   * One streamed event as chunks: one per tool call, the first also carrying the text, finish
   * reason and thinking. Scoped to the provider package so specs can inspect it.
   *
   * `toolCalls` is the state of the stream this event belongs to - see [[org.llm4s.llmconnect.provider.OpenAICompatibleClient.StreamToolCalls StreamToolCalls]]. The
   * default, a fresh one, is right only for an event read on its own.
   *
   * A tool call's arguments are its fragment verbatim, as a string (an empty fragment is the
   * empty-object sentinel), for the accumulator and `onChunk` alike: fragments are concatenated
   * to rebuild the arguments, and one that is itself valid JSON, such as `":"` or `"Paris"`,
   * would lose its quotes if parsed.
   */
  private[provider] def parseStreamingChunks(
    json: ujson.Value,
    toolCalls: StreamToolCalls = new StreamToolCalls
  ): Seq[StreamedChunk] =
    json.obj.get("choices").flatMap(_.arrOpt).flatMap(_.headOption) match {
      case None => Seq.empty
      case Some(choice) =>
        val delta        = choice.obj.getOrElse("delta", ujson.Obj())
        val content      = replyText(delta)
        val finishReason = ChatCompletionsFinishReason.of(choice)
        val thinking     = dialect.thinking(delta)
        val chunkId      = json.obj.get("id").flatMap(_.strOpt).getOrElse("")

        val calls = delta.obj.get("tool_calls").flatMap(_.arrOpt).toSeq.flatten.zipWithIndex.collect {
          case (call, position) if call.obj.contains("function") =>
            val function = call("function")
            val raw      = function.obj.get("arguments").flatMap(_.strOpt).getOrElse("")
            val (id, name) = toolCalls.resolve(
              index = call.obj.get("index").flatMap(_.numOpt).map(_.toInt).getOrElse(position),
              id = call.obj.get("id").flatMap(_.strOpt).filter(_.nonEmpty),
              name = function.obj.get("name").flatMap(_.strOpt).filter(_.nonEmpty)
            )
            ToolCall(ToolCallId(id), name, if (raw.isEmpty) ujson.Obj() else ujson.Str(raw))
        }

        StreamedChunk(chunkId, content, calls.headOption, finishReason, thinking) +:
          calls.drop(1).map(tc => StreamedChunk(chunkId, None, Some(tc), None, None))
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
        model = Some(settings.model),
        responseBody = responseBody
      ),
      result
    )

  override def contextWindow: Int = settings.contextWindow

  override def reserveCompletion: Int = settings.reserveCompletion

  /**
   * The error a response that is not 2xx maps to, its body scrubbed of registered credentials first: what
   * `HttpErrorMapper` makes of the status, except that a response the dialect says
   * [[OpenAICompatibleDialect.refusesCredential refuses the credential]] is an `AuthenticationError` whatever its
   * status.
   */
  private def errorResponse(statusCode: Int, body: String, headers: Map[String, Seq[String]]): Result[Nothing] = {
    val scrubbed = Redaction.redact(body)
    if (dialect.refusesCredential(statusCode, body))
      Left(
        TroubleshootingLinks.annotate(
          AuthenticationError(
            provider,
            HttpErrorMapper.extractErrorDetails(scrubbed, statusCode, provider),
            statusCode.toString
          ).withHttpStatus(statusCode)
        )
      )
    else
      Left(
        HttpErrorMapper.naming(
          HttpErrorMapper.toError(statusCode, scrubbed, provider, headers),
          settings.model.asString
        )
      )
  }

  /**
   * Sends one `GET` to the dialect's [[OpenAICompatibleDialect.validationUrl validationUrl]] - the model listing,
   * `<baseUrl>/models`, unless the dialect names another request - with the headers and the credential of a
   * completion, and returns the error a reply that is not 2xx maps to: an `AuthenticationError` for a refused key,
   * a `ServiceError` for an endpoint that is not this API. A dynamic credential's 401 is retried once with a fresh
   * token, as a completion's is.
   *
   * It shows that the endpoint answers and takes the credential. The standard request does not look for the
   * configured model in the listing: a gateway may serve a model it does not list, and an alias is often listed
   * under another id. A dialect with no such request ([[OpenAICompatibleDialect.validationUrl]] `None`) is
   * `Left(ValidationUnsupportedError)`.
   */
  override def validate(): Result[Unit] = validateNotClosed.flatMap { _ =>
    dialect.validationUrl(OpenAICompatibleUrls.apiBase(settings.baseUrl), settings.model) match
      case None => Left(ValidationUnsupportedError(clientDescription))
      case Some(url) =>
        withAuthRetry { headers =>
          httpClient
            .get(url, headers - "Content-Type", Map.empty, validationTimeout)
            .flatMap { response =>
              if (response.statusCode >= 200 && response.statusCode < 300) Right(())
              else errorResponse(response.statusCode, response.body, response.headers)
            }
        }
  }

  /** The timeout of [[validate]]'s request: the request timeout, and never more than ten seconds. */
  private def validationTimeout: FiniteDuration = requestTimeout.min(OpenAICompatibleClient.ValidationTimeout)

  // A client the caller supplied is the caller's to close (#2341).
  override protected def releaseResources(): Unit = Llm4sHttpClient.closeIfOwned(suppliedHttpClient, httpClient)
}

object OpenAICompatibleClient {

  /**
   * The failure a stream event reports in its `error` field, `error` being that field's value, which a server sends
   * once the 200 status is already out. The field is an object with a `message` or a plain string; an empty one,
   * which some proxies put on every event, is no failure. A `status_code` or numeric `code` that is an HTTP failure
   * status keeps its meaning, so a request that can't succeed is not retried: Groq reports a tool call cut by the
   * token limit this way, with a text `code` and `status_code` 400. Anything else is a 502, retried like a bad
   * gateway. `OpenAIClient` reads the SDK's stream error with it too.
   */
  private[provider] def streamedError(error: ujson.Value, provider: ProviderId): Option[LLMError] =
    Some(error)
      .filter(error => error != ujson.Null && error != ujson.Obj() && error != ujson.Str(""))
      .map { error =>
        val message =
          error.objOpt.flatMap(_.get("message")).flatMap(_.strOpt).orElse(error.strOpt).getOrElse(error.render())
        val status = error.objOpt.toSeq
          .flatMap(fields => Seq("status_code", "code").flatMap(fields.get))
          .flatMap(_.numOpt)
          .map(_.toInt)
          .find(code => code >= 400 && code <= 599)
          .getOrElse(502)
        HttpErrorMapper.mapStreamError(status, message, provider)
      }

  private[provider] val AuthorizationHeaderRefusal: String =
    "an Authorization header cannot be sent with a Dynamic or Exchange credential: the request's Authorization " +
      "is the credential's token - remove the header"

  /**
   * A dialect client's bearer: the key `keys` holds at each request when the config carries an
   * `ApiKeyProvider` (a section's `apiKeyFile`, #2477), otherwise `apiKey`.
   */
  private[provider] def keyCredential(apiKey: Secret, keys: Option[ApiKeyProvider]): Credential =
    keys.fold(Credential.Static(apiKey))(Credential.Rotating(_))

  /** A dialect client's key check: `apiKey` must not be blank, unless an `ApiKeyProvider` supplies the key. */
  private[provider] def requireKey(displayName: String, apiKey: Secret, keys: Option[ApiKeyProvider]): Result[Unit] =
    if keys.isDefined then Right(()) else ProviderConfig.nonEmpty(displayName, "apiKey", apiKey.reveal)

  /** Whether `headers` set `Authorization` (in any case) over a `credential` whose token is refreshed. */
  /**
   * Registers with `KnownSecrets` what a client built from `settings` and `headers` must keep out of an error:
   * each header with a credential name (a static `Authorization`, an `x-api-key`), and an exchange's client id.
   */
  private[provider] def registerCredentials(settings: Settings, headers: Seq[(String, String)]): Unit = {
    KnownSecrets.registerHeaders(headers)
    settings.credential match {
      case Credential.Exchange(config) => config.clientId.foreach(KnownSecrets.registerIdentifier)
      case _                           => ()
    }
  }

  private[provider] def overridesDynamicBearer(credential: Credential, headers: Seq[(String, String)]): Boolean =
    credential match
      case Credential.Dynamic(_) | Credential.Exchange(_) | Credential.Rotating(_) =>
        headers.exists(_._1.equalsIgnoreCase("Authorization"))
      case _ => false

  /**
   * Why `settings` may not carry its credential, if it may not: a [[Credential.Dynamic]] or
   * [[Credential.Exchange]] credential needs a secure `baseUrl`, and an exchange a config
   * `TokenExchangeConfig.validate` accepts: a secure `tokenUrl` (`https`, or plain `http` to a loopback
   * host) and no blank identity token, `tokenUrl`, `clientId`, `scope` or `audience`.
   */
  private[provider] def insecureDynamicCredential(settings: Settings): Option[String] = {
    val baseUrl = TokenExchange.requireSecureUrl(settings.baseUrl.asUrl, "baseUrl", "the exchanged token")
    val checks = settings.credential match {
      case Credential.Dynamic(_)       => List(baseUrl)
      case Credential.Exchange(config) => List(TokenExchangeConfig.validate(config).map(_ => ()), baseUrl)
      case _                           => Nil
    }
    checks.collectFirst { case Left(error) => error.message }
  }

  /**
   * The warning for a [[Credential.Static]] or [[Credential.Rotating]] key sent to a plain-`http` `baseUrl` whose
   * host is not loopback, where it travels in clear (#3131); `None` otherwise.
   */
  private[provider] def clearTextKey(settings: Settings): Option[String] =
    settings.credential match
      case Credential.Static(_) | Credential.Rotating(_)
          if TokenExchange.requireSecureUrl(settings.baseUrl.asUrl, "baseUrl", "the API key").isLeft =>
        Some(
          s"${settings.displayName}: the API key is sent in clear to ${HttpFailures.safeEndpoint(settings.baseUrl.asUrl)}" +
            " over plain http; use an https baseUrl unless this host is on a network you trust"
        )
      case _ => None

  /**
   * Why `settings` may not carry its credential, if it is a [[Credential.Static]] whose key is blank:
   * it would be sent as `Authorization: Bearer `. A server that needs no key takes [[Credential.Anonymous]].
   */
  private[provider] def blankStaticKey(settings: Settings): Option[String] =
    settings.credential match
      case Credential.Static(key) if key.reveal.trim.isEmpty =>
        Some(
          s"${settings.displayName} apiKey must be non-empty: a blank key would be sent as an empty bearer token"
        )
      case _ => None

  /** `headers` with each repeated name (matched case-insensitively) sent once, its values comma-joined in order. */
  private[provider] def combineRepeated(headers: Seq[(String, String)]): Seq[(String, String)] =
    headers
      .groupBy(_._1.toLowerCase(java.util.Locale.ROOT))
      .values
      .map(group => group.head._1 -> group.map(_._2).mkString(", "))
      .toSeq

  /**
   * The timeout on `complete`'s request: two minutes, what the old `MistralClient` and
   * `CohereClient` used, and what `OllamaClient`, `GeminiClient` and `VertexAIClient` use. This is
   * the default: a section's `timeouts.request` replaces it
   * ([[https://github.com/llm4s/llm4s/issues/712 #712]]).
   */
  val RequestTimeout: FiniteDuration = 2.minutes

  /** The longest `validate()` waits for its one request: ten seconds, as the model listers wait. */
  val ValidationTimeout: FiniteDuration = 10.seconds

  /**
   * The timeout on `streamComplete`'s request: five minutes, as in the clients this one replaced. A
   * section's `timeouts.stream` replaces it.
   */
  val StreamTimeout: FiniteDuration = 5.minutes

  /**
   * The prompt tokens a usage object says were read from the provider's cache: OpenAI's
   * `prompt_tokens_details.cached_tokens` (OpenRouter, xAI, Groq, vLLM), else DeepSeek's `prompt_cache_hit_tokens`
   * (#3130). `None` when it names neither, so `CostEstimator` bills every prompt token at the input rate.
   */
  private[provider] def cachedTokens(usage: collection.Map[String, ujson.Value]): Option[Int] =
    usage
      .get("prompt_tokens_details")
      .flatMap(_.objOpt)
      .flatMap(_.get("cached_tokens"))
      .flatMap(_.numOpt)
      .orElse(usage.get("prompt_cache_hit_tokens").flatMap(_.numOpt))
      .filter(n => n >= 0 && n <= Int.MaxValue)
      .map(_.toInt)

  /**
   * The tool calls seen so far in one stream, by their `index`.
   *
   * A streamed tool call is split across deltas: the first carries its `id`, `name` and the
   * start of its arguments, and each continuation carries only its `index` and the next
   * argument fragment. Several calls can be interleaved, told apart by `index`. Continuations
   * are given the id and name their index was first seen with, so the chunks a caller receives
   * - and the ones `StreamingAccumulator`, which keys calls by id and skips a chunk with none,
   * accumulates - all name their call. (Before #1132 each client defaulted a missing id to `""`,
   * and every continuation's arguments were dropped.)
   */
  final class StreamToolCalls {
    private val byIndex = scala.collection.mutable.Map.empty[Int, (String, String)]

    /** The id and name for a call at `index`, recording what this delta supplies. */
    private[provider] def resolve(index: Int, id: Option[String], name: Option[String]): (String, String) = {
      val (knownId, knownName) = byIndex.getOrElse(index, ("", ""))
      // a server that sends no id at all (older llama.cpp builds) gets a stable one per index, so the call is not
      // dropped by StreamingAccumulator, which skips a chunk with no id (#3130)
      val resolved =
        (id.orElse(Option.when(knownId.nonEmpty)(knownId)).getOrElse(s"call_$index"), name.getOrElse(knownName))
      byIndex(index) = resolved
      resolved
    }
  }

  /** How a request authenticates. */
  enum Credential {

    /** No `Authorization` header, for servers that need none. */
    case Anonymous

    /** `Authorization: Bearer <key>`; `key` must not be blank - the client refuses an empty bearer. */
    case Static(key: Secret)

    /**
     * `Authorization: Bearer <token>`, the token fetched per request from `provider` and refreshed once
     * on a 401. The caller owns `provider`. A `token()` that throws fails the request with an
     * `AuthenticationError` naming the exception's class, and an `invalidate` that throws is ignored: neither
     * escapes `complete` or `streamComplete`.
     */
    case Dynamic(provider: AccessTokenProvider)

    /**
     * `Authorization: Bearer <token>`, the token obtained by the RFC 8693 exchange `config` describes,
     * cached until shortly before it expires and refreshed once on a 401. The exchange goes through the
     * client's own HTTP client, closed with the client.
     */
    case Exchange(config: TokenExchangeConfig)

    /**
     * `Authorization: Bearer <key>`, the key asked of `keys` for each request, so a key rotated by a secret
     * manager is sent without rebuilding the client (#2313). A `current()` that throws fails the request
     * with an `AuthenticationError` naming the exception's class.
     */
    case Rotating(keys: ApiKeyProvider)

    override def toString: String = this match
      case Anonymous        => "Anonymous"
      case Static(_)        => "Static(***)"
      case Dynamic(_)       => "Dynamic"
      case Exchange(config) => s"Exchange($config)"
      case Rotating(keys)   => s"Rotating($keys)"
  }

  /**
   * Where an [[OpenAICompatibleClient]] sends requests, and how it describes itself.
   *
   * @param providerName      metrics and exchange-log label, and the provider named in mapped HTTP errors, e.g. `"deepseek"`.
   * @param displayName       human-readable name used in log lines and the "already closed" error, e.g. `"DeepSeek"`.
   * @param model             model identifier sent in every request.
   * @param baseUrl           API base URL; requests go to `<baseUrl>/chat/completions`.
   * @param credential        how requests authenticate; [[Credential.Anonymous]] sends no `Authorization` header.
   * @param contextWindow     the model's total token capacity.
   * @param reserveCompletion tokens held back from the prompt for the reply.
   * @param timeouts          how long a request and a stream may take; absent values keep this client's defaults.
   * @param network           the proxy and TLS settings every request, and every token exchange, goes through.
   */
  final case class Settings private (
    providerName: String,
    displayName: String,
    model: ModelName,
    baseUrl: BaseUrl,
    credential: Credential,
    contextWindow: Int,
    reserveCompletion: Int,
    timeouts: ProviderTimeouts,
    network: HttpNetworkSettings
  ) {
    def withProviderName(providerName: String): Settings        = copy(providerName = providerName)
    def withDisplayName(displayName: String): Settings          = copy(displayName = displayName)
    def withModel(model: ModelName): Settings                   = copy(model = model)
    def withBaseUrl(baseUrl: BaseUrl): Settings                 = copy(baseUrl = baseUrl)
    def withCredential(credential: Credential): Settings        = copy(credential = credential)
    def withContextWindow(contextWindow: Int): Settings         = copy(contextWindow = contextWindow)
    def withReserveCompletion(reserveCompletion: Int): Settings = copy(reserveCompletion = reserveCompletion)
    def withTimeouts(timeouts: ProviderTimeouts): Settings      = copy(timeouts = timeouts)
    def withNetwork(network: HttpNetworkSettings): Settings     = copy(network = network)

    override def toString: String =
      s"Settings(providerName=$providerName, displayName=$displayName, model=$model, " +
        s"baseUrl=${HttpFailures.safeEndpoint(baseUrl.asUrl)}, " +
        s"credential=$credential, contextWindow=$contextWindow, reserveCompletion=$reserveCompletion)"
  }

  object Settings {

    /** Creates [[Settings]]. Named arguments are the supported way to construct one. */
    def apply(
      providerName: String,
      displayName: String,
      model: ModelName,
      baseUrl: BaseUrl,
      credential: Credential,
      contextWindow: Int,
      reserveCompletion: Int,
      timeouts: ProviderTimeouts = ProviderTimeouts.default,
      network: HttpNetworkSettings = HttpNetworkSettings.default
    ): Settings =
      new Settings(
        providerName,
        displayName,
        model,
        baseUrl,
        credential,
        contextWindow,
        reserveCompletion,
        timeouts,
        network
      )

  }

  /** The settings the generic `openai-compatible` provider derives from its config. */
  def settings(config: OpenAICompatibleConfig): Settings =
    Settings(
      providerName = OpenAICompatibleConfig.ProviderIdName,
      displayName = "OpenAI-compatible",
      model = config.model,
      baseUrl = config.baseUrl,
      credential = config.tokenExchange match {
        case Some(exchange) => Credential.Exchange(exchange)
        case None =>
          config.apiKeyProvider match {
            case Some(keys) => Credential.Rotating(keys)
            // A blank key is no key, as `fromValues` treats it: never an empty bearer.
            case None => config.apiKey.filter(_.reveal.trim.nonEmpty).fold(Credential.Anonymous)(Credential.Static(_))
          }
      },
      contextWindow = config.contextWindow,
      reserveCompletion = config.reserveCompletion,
      timeouts = config.timeouts,
      network = config.network
    )

  /**
   * Why a client may not be built from `settings` and `dialect`, as a `ConfigurationError`: an `Authorization`
   * header over a refreshed bearer, a refreshed bearer or an exchange over an insecure URL, or a blank static key.
   * The constructor refuses the same three by throwing, for a client built inside this module without the check.
   */
  private[provider] def check(settings: Settings, dialect: OpenAICompatibleDialect): Result[Unit] =
    val refusal =
      Option
        .when(overridesDynamicBearer(settings.credential, dialect.headers))(AuthorizationHeaderRefusal)
        .orElse(insecureDynamicCredential(settings))
        .orElse(blankStaticKey(settings))
    refusal.map(ConfigurationError(_)).toLeft(())

  /**
   * A client for a generic OpenAI-compatible endpoint: the standard dialect,
   * plus `config.headers` on every request, asking for streamed usage unless
   * `config.streamUsage` is off. A config `OpenAICompatibleConfig.validate` refuses is a `Left`.
   *
   * @param config  the endpoint, model and credential.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   *                `options.httpClient`, when set, carries every request and stays the caller's to close.
   */
  def apply(config: OpenAICompatibleConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[OpenAICompatibleClient] =
    // A config built with `apply` or the `with*` setters skipped `fromValues`; its rules are applied here too.
    OpenAICompatibleConfig
      .validate(config)
      .flatMap(valid =>
        apply(settings(valid), OpenAICompatibleDialect.standard(valid.headers.toSeq, valid.streamUsage), options)
      )

  /**
   * A client that sends requests where `settings` says, in the format `dialect` describes. Settings that cannot
   * carry their credential are a `Left(ConfigurationError)`: an `Authorization` header in the dialect over a
   * refreshed bearer, a refreshed bearer or a token exchange over a URL that is not secure, or a blank static key.
   *
   * @param settings where to send requests and what to report.
   * @param dialect  how this provider departs from the standard format.
   * @param options  the metrics collector, exchange logging and HTTP client of the client.
   */
  def apply(settings: Settings, dialect: OpenAICompatibleDialect, options: LlmClientOptions)(using
    ModelRegistryService
  ): Result[OpenAICompatibleClient] =
    check(settings, dialect).flatMap(_ =>
      Try(
        new OpenAICompatibleClient(
          settings,
          dialect,
          options.metrics,
          options.exchangeLogging,
          Llm4sHttpClient.suppliedOrFromConfig(options.httpClient)
        )
      ).toResult
    )

  /**
   * A dialect client for `config`, built by `make` from the collector, exchange logging and HTTP client of
   * `options`, once its key is known not to be blank; anything `make` throws is a `Left`.
   */
  private[provider] def keyed[C](displayName: String, apiKey: Secret, keys: Option[ApiKeyProvider])(
    options: LlmClientOptions
  )(make: (MetricsCollector, ProviderExchangeLogging, Llm4sHttpClient) => C): Result[C] =
    requireKey(displayName, apiKey, keys).flatMap(_ =>
      Try(
        make(options.metrics, options.exchangeLogging, Llm4sHttpClient.suppliedOrFromConfig(options.httpClient))
      ).toResult
    )
}
