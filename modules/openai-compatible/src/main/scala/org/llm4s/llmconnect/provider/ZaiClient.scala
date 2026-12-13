package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.LlmClientOptions
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.config.ZaiConfig
import org.llm4s.llmconnect.model.{
  CompletionOptions,
  ReasoningEffort,
  RequestAdjustment,
  RequestOption,
  ResponseFormat,
  Thinking,
  ThinkingBlock
}
import org.llm4s.metrics.MetricsCollector
import org.llm4s.model.{ EffortMapping, ModelRegistryService }
import org.llm4s.types.Result

/**
 * LLM client for the Z.ai API.
 *
 * Z.ai uses an OpenAI-compatible `/chat/completions` endpoint with one important
 * difference: message content is always an array of typed objects
 * (`[{"type":"text","text":"..."}]`) rather than a plain string.  This applies
 * to user, system, assistant, and tool messages alike.  Sending a plain string
 * causes a rejection from the Z.ai API.
 *
 * Both non-streaming (`complete`) and streaming (`streamComplete`) are supported.
 * Tool calling follows the standard OpenAI function-calling format.
 *
 * An [[OpenAICompatibleClient]] with [[ZaiDialect]].
 *
 * @param config  Z.ai connection configuration (API key, model, base URL, context window)
 * @param metrics records per-call latency and token-usage events;
 *                use [[org.llm4s.metrics.MetricsCollector.noop]] when metrics are not needed
 * @param exchangeLogging where raw request/response exchanges are recorded, if anywhere
 *
 * The class is private to this module: it is an [[OpenAICompatibleClient]] with this vendor's settings and
 * dialect, and the companion's factory returns it as one. Outside the module, build it with that factory, or
 * let `LLMConnect.getClient` build it from a named section.
 */
final private[provider] class ZaiClient(
  config: ZaiConfig,
  metrics: MetricsCollector = MetricsCollector.noop,
  exchangeLogging: ProviderExchangeLogging = ProviderExchangeLogging.Disabled,
  httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
)(using ModelRegistryService)
    extends OpenAICompatibleClient(
      OpenAICompatibleClient.Settings(
        providerName = "zai",
        displayName = "Z.ai",
        model = config.model,
        baseUrl = config.baseUrl,
        credential = OpenAICompatibleClient.keyCredential(config.apiKey, config.apiKeyProvider),
        contextWindow = config.contextWindow,
        reserveCompletion = config.reserveCompletion,
        timeouts = config.timeouts,
        network = config.network
      ),
      ZaiDialect,
      metrics,
      exchangeLogging,
      httpClient
    )

@Stable
object ZaiClient {

  /**
   * The Z.ai client for `config`, an [[OpenAICompatibleClient]], or why one cannot be built: a blank `apiKey` with no `ApiKeyProvider` is a
   * `Left(ConfigurationError)`, and nothing is thrown.
   *
   * @param config  the provider's configuration.
   * @param options the metrics collector, exchange logging and HTTP client of the client; none of them by default.
   *                `options.httpClient`, when set, carries every request and stays the caller's to close.
   */
  def apply(config: ZaiConfig, options: LlmClientOptions = LlmClientOptions())(using
    ModelRegistryService
  ): Result[OpenAICompatibleClient] =
    OpenAICompatibleClient.keyed("Z.ai", config.apiKey, config.apiKeyProvider)(options)(
      new ZaiClient(config, _, _, _)
    )
}

/**
 * Z.ai's departures from the standard format: every message's text is sent as
 * an array of text parts, and a reply's `content` - in a completion or a
 * streamed delta - may come back either as a string or as such an array. A GLM thinking
 * model's reasoning is its `reasoning_content`, read as thinking and sent back unchanged on the
 * assistant turn, as Z.ai's thinking-mode guide asks (preserved thinking, and tool calls). A
 * request that replays it also sets `thinking.clear_thinking` to `false`: the standard endpoint
 * otherwise drops earlier turns' `reasoning_content`. `CompletionOptions.reasoning` goes out as
 * `thinking.type` or `reasoning_effort`, whichever the GLM model accepts (see [[addReasoning]]).
 * `ResponseFormat.JsonSchema` goes out as `json_object` with the schema in a system message (see [[addResponseFormat]]).
 */
private[llm4s] object ZaiDialect extends OpenAICompatibleDialect:
  override val headers: Seq[(String, String)] = Seq("User-Agent" -> "llm4s-coding-assistant/1.0")

  // Z.ai's API reference (https://docs.z.ai/llms.txt, read 2026-11-24) documents no model listing, and its other
  // requests generate, search or bill: there is no cheap authenticated request to validate with
  override def validationUrl(baseUrl: BaseUrl, model: ModelName): Option[String] = None

  /**
   * Not sent. Z.ai's chat-completion reference has no `stream_options` parameter; it documents
   * `usage` as returned when the call ends.
   */
  override val streamUsageOption: Boolean = false

  override def encodeContent(text: String): ujson.Value =
    ujson.Arr(ujson.Obj("type" -> "text", "text" -> ujson.Str(text)))

  override def decodeContent(content: ujson.Value): Option[String] =
    // every text part, joined, as Mistral's are (#3130): the first alone dropped the rest of the answer
    content.strOpt.orElse(content.arrOpt.flatMap { parts =>
      val text = parts.iterator.flatMap(_.objOpt).flatMap(_.get("text")).flatMap(_.strOpt).mkString
      Option.when(text.nonEmpty)(text)
    })

  /**
   * `ResponseFormat.JsonSchema` as Z.ai's structured-output guide documents it: `response_format` `json_object`, and
   * the schema in a system message (#3066). Z.ai's chat-completion reference documents only `text` and `json_object`,
   * and every GLM model tried answered a `json_schema` request in prose, or with JSON that does not fit, with HTTP 200.
   * The instruction is appended to the conversation's first message when that is a system message, else sent as a new
   * first message. Reported `Adjusted`: the schema is an instruction to the model, which nothing on Z.ai's side
   * enforces. `ResponseFormat.Json` is sent as `json_object`, as standard.
   */
  override def addResponseFormat(body: ujson.Obj, model: ModelName, format: ResponseFormat): Seq[RequestAdjustment] =
    format match {
      case schema: ResponseFormat.JsonSchema =>
        body("response_format") = ujson.Obj("type" -> "json_object")
        addSystemInstruction(body, ZaiDialect.schemaInstruction(schema))
        List(
          RequestAdjustment.Adjusted(
            RequestOption.ResponseFormat,
            "JsonSchema",
            "json_object, with the schema in a system message",
            "Z.ai documents no json_schema response format; nothing enforces the schema"
          )
        )
      case other => super.addResponseFormat(body, model, other)
    }

  /** Appends `instruction` to the first message when it is a system message, else adds one before the rest. */
  private def addSystemInstruction(body: ujson.Obj, instruction: String): Unit = {
    val messages = body.value.get("messages").flatMap(_.arrOpt).getOrElse(ujson.Arr().value)
    val existing = messages.headOption
      .flatMap(_.objOpt)
      .filter(_.get("role").flatMap(_.strOpt).contains(systemRole))
      .map(first => first.get("content").flatMap(decodeContent).getOrElse(""))
    val system = existing match {
      case Some(text) if text.nonEmpty => s"$text\n\n$instruction"
      case _                           => instruction
    }
    val message = ujson.Obj("role" -> systemRole, "content" -> encodeContent(system))
    body("messages") =
      if (existing.isDefined) ujson.Arr.from(message +: messages.drop(1))
      else ujson.Arr.from(message +: messages)
  }

  /** The system-message text that asks for a reply fitting `format`'s schema. */
  private[provider] def schemaInstruction(format: ResponseFormat.JsonSchema): String =
    "Respond with a single JSON object that conforms to this JSON Schema, and nothing else: no prose, no markdown " +
      s"code fence.\n${format.schema.render()}"

  override def thinking(obj: ujson.Value): Option[String] =
    OpenAICompatibleDialect.firstString(obj, "reasoning_content").filter(_.nonEmpty)

  override def encodeThinking(message: ujson.Obj, thinking: Seq[ThinkingBlock]): Unit =
    ThinkingBlock.text(thinking).foreach(text => message("reasoning_content") = text)

  /**
   * Maps `CompletionOptions.reasoning` onto what the configured GLM model accepts, then sets
   * `thinking.clear_thinking` to `false` when an assistant turn in `body` carries
   * `reasoning_content`, keeping any other field of the `thinking` object.
   *
   * The reasoning mapping follows Z.ai's chat-completion reference and thinking-mode guide, in
   * which thinking is on by default and `reasoning_effort`, where accepted, defaults to `max`. The
   * mapping is monotonic and `High` is Z.ai's maximum, so it never reasons less than the default:
   *  - GLM-5.3 and its Flash variants always think, and reject `thinking.type: disabled`. They
   *    accept `reasoning_effort` `low`, `high` or `max` only. `Minimal` and `Low` send `low`,
   *    `Medium` sends `high`, and `High` and above send `max`. `Thinking.Off` sends `low`, the least
   *    they allow, which is Z.ai's own advice for a caller that disabled thinking, reported
   *    `Adjusted` because the model still thinks and its thinking tokens are still billed.
   *  - GLM-5.2 accepts `none`, `low`, `medium`, `high` and `max` (`none` skips thinking).
   *    `Thinking.Off` sends `none`; `Minimal` sends `low`, `Low` and `Medium` send their own name,
   *    and `High` and above send `max`. Z.ai currently treats `low` and `medium` as `high` on this
   *    model; the requested level is still sent, so a later change on Z.ai's side takes effect
   *    without a change here.
   *  - GLM-5.1, GLM-5, GLM-4.7, GLM-4.6 and GLM-4.5 (with their variants) document no
   *    `reasoning_effort`. `Thinking.Off` sends `thinking.type: disabled`; a level sends nothing and
   *    leaves the model's default.
   *  - Any other model is sent nothing: `thinking` is documented only for GLM-4.5 and later.
   *
   * A level is reported `Adjusted` only where llm4s's level has no Z.ai level of its own (`Minimal`,
   * `XHigh`), not for the scale above, which is the mapping. `Thinking.Off` wins over a `reasoning`
   * also set. `Thinking.Adaptive` is `NotNeeded` on a GLM model (thinking is on by default) and
   * `Thinking.Budget` is `Dropped`. With neither set nothing is sent for them, as before.
   *
   * Preserved thinking is disabled by default on Z.ai's standard endpoint (`clear_thinking`
   * defaults to `true`, removing earlier turns' `reasoning_content`) and enabled on the Coding Plan
   * endpoint; `false` is correct on both. A request that neither replays reasoning nor disables
   * thinking gets no `thinking` field.
   */
  override def addReasoning(body: ujson.Obj, model: ModelName, options: CompletionOptions): Seq[RequestAdjustment] = {
    val family = ZaiDialect.family(model.asString)
    val off    = options.thinking.contains(Thinking.Off)
    // what llm4s's own level is called on Z.ai's scale, where it has one; Minimal and XHigh have none
    def unscaled(effort: ReasoningEffort, sent: String) =
      if (effort == ReasoningEffort.Minimal || effort == ReasoningEffort.XHigh)
        EffortMapping.level(model.asString, effort, sent)
      else Nil
    val reasoningReport: List[RequestAdjustment] = family match {
      case ZaiDialect.Family.ForcedThinking =>
        if (off) {
          body("reasoning_effort") = "low"
          RequestAdjustment.Adjusted(RequestOption.Thinking, "Off", "low", s"$model always thinks") ::
            EffortMapping.overriddenByOff(options, "low")
        } else
          options.reasoning.toList.flatMap { effort =>
            val sent = effort match {
              case ReasoningEffort.Minimal | ReasoningEffort.Low                      => "low"
              case ReasoningEffort.Medium                                             => "high"
              case ReasoningEffort.High | ReasoningEffort.XHigh | ReasoningEffort.Max => "max"
            }
            body("reasoning_effort") = sent
            unscaled(effort, sent)
          }
      case ZaiDialect.Family.Effort =>
        if (off) {
          body("reasoning_effort") = "none"
          EffortMapping.overriddenByOff(options, "none")
        } else
          options.reasoning.toList.flatMap { effort =>
            val sent = effort match {
              case ReasoningEffort.Minimal                                            => "low"
              case ReasoningEffort.Low | ReasoningEffort.Medium                       => effort.name
              case ReasoningEffort.High | ReasoningEffort.XHigh | ReasoningEffort.Max => "max"
            }
            body("reasoning_effort") = sent
            unscaled(effort, sent)
          }
      case ZaiDialect.Family.Toggle =>
        if (off) {
          mergeThinking(body, "type", ujson.Str("disabled"))
          EffortMapping.overriddenByOff(options, "thinking disabled")
        } else
          // a level this family is not sent is reported (#3131)
          options.reasoning.toList.map(_ =>
            RequestAdjustment.Dropped(RequestOption.Reasoning, s"Z.ai documents no reasoning effort for $model")
          )
      case ZaiDialect.Family.Unknown =>
        options.reasoning.toList.map(_ =>
          RequestAdjustment.Dropped(RequestOption.Reasoning, s"Z.ai documents no reasoning setting for $model")
        )
    }
    val thinkingReport = (options.thinking, family) match {
      case (Some(Thinking.Off), f) if f != ZaiDialect.Family.Unknown => Nil
      case (Some(Thinking.Adaptive), f) if f != ZaiDialect.Family.Unknown =>
        List(RequestAdjustment.NotNeeded(RequestOption.Thinking, s"$model thinks by default"))
      case (Some(_), _) =>
        List(RequestAdjustment.Dropped(RequestOption.Thinking, s"Z.ai takes no such thinking setting for $model"))
      case (None, _) => Nil
    }
    if (replaysReasoning(body)) mergeThinking(body, "clear_thinking", ujson.False)
    reasoningReport ++ thinkingReport
  }

  /** Sets one field of the request's `thinking` object, creating it if absent and keeping its other fields. */
  private def mergeThinking(body: ujson.Obj, field: String, value: ujson.Value): Unit = {
    val thinking = body.value.get("thinking").flatMap(_.objOpt).fold(ujson.Obj())(ujson.Obj.from(_))
    thinking(field) = value
    body("thinking") = thinking
  }

  /** How a GLM model takes a reasoning setting. */
  private[provider] enum Family:
    case ForcedThinking, Effort, Toggle, Unknown

  private val ForcedThinkingModel = """glm-5\.[34](?:-.*)?""".r
  private val EffortModel         = """glm-5\.2(?:-.*)?""".r
  private val ToggleModel         = """glm-(?:5|5\.1|4\.[567]v?)(?:-.*)?""".r

  /** The family of a configured model id, matched case-insensitively. */
  private[provider] def family(model: String): Family =
    model.toLowerCase(java.util.Locale.ROOT) match {
      case ForcedThinkingModel() => Family.ForcedThinking
      case EffortModel()         => Family.Effort
      case ToggleModel()         => Family.Toggle
      case _                     => Family.Unknown
    }

  private def replaysReasoning(body: ujson.Obj): Boolean =
    body.value
      .get("messages")
      .flatMap(_.arrOpt)
      .exists(_.exists { m =>
        m.objOpt.exists(o => o.get("role").flatMap(_.strOpt).contains("assistant") && o.contains("reasoning_content"))
      })
