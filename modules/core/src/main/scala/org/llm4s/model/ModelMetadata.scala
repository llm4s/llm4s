package org.llm4s.model

import org.llm4s.types.ProviderModelTypes.ProviderId
import java.util.Locale
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.llmconnect.model.ReasoningEffort
import org.llm4s.types.Result
import org.llm4s.error.ValidationError
import upickle.default._

import java.time.LocalDate

/**
 * Comprehensive metadata for an LLM model.
 * Based on litellm's model_prices_and_context_window.json schema.
 *
 * This provides a centralized, type-safe representation of model capabilities,
 * pricing, and constraints that can be queried at runtime.
 *
 * @param modelId The unique identifier for this model (e.g., "gpt-4o", "claude-3-7-sonnet-latest")
 * @param provider The LLM provider (openai, anthropic, azure, etc.), as LiteLLM names it
 * @param mode The model mode (chat, embedding, image_generation, etc.)
 * @param maxInputTokens Maximum input tokens supported
 * @param maxOutputTokens Maximum output tokens supported
 * @param capabilities Model capabilities and features
 * @param pricing Prices, among them the per-token input and output costs
 * @param deprecationDate The date the model is deprecated from, when known
 * @param supportedEndpoints The API endpoints that serve the model (`/v1/chat/completions`, `/v1/responses`, ...), as
 *                           LiteLLM lists them; empty when the entry lists none
 */
@Stable
final case class ModelMetadata private (
  modelId: ModelName,
  provider: ProviderId,
  mode: ModelMode = ModelMode.Chat,
  maxInputTokens: Option[Int] = None,
  maxOutputTokens: Option[Int] = None,
  capabilities: ModelCapabilities = ModelCapabilities(),
  pricing: ModelPricing = ModelPricing(),
  deprecationDate: Option[LocalDate] = None,
  supportedEndpoints: Seq[String] = Seq.empty
) {
  def withModelId(modelId: ModelName): ModelMetadata                   = copy(modelId = modelId)
  def withProvider(provider: ProviderId): ModelMetadata                = copy(provider = provider)
  def withMode(mode: ModelMode): ModelMetadata                         = copy(mode = mode)
  def withMaxInputTokens(maxInputTokens: Int): ModelMetadata           = copy(maxInputTokens = Some(maxInputTokens))
  def withMaxInputTokens(maxInputTokens: Option[Int]): ModelMetadata   = copy(maxInputTokens = maxInputTokens)
  def withMaxOutputTokens(maxOutputTokens: Int): ModelMetadata         = copy(maxOutputTokens = Some(maxOutputTokens))
  def withMaxOutputTokens(maxOutputTokens: Option[Int]): ModelMetadata = copy(maxOutputTokens = maxOutputTokens)
  def withCapabilities(capabilities: ModelCapabilities): ModelMetadata = copy(capabilities = capabilities)
  def withPricing(pricing: ModelPricing): ModelMetadata                = copy(pricing = pricing)
  def withDeprecationDate(deprecationDate: LocalDate): ModelMetadata   = copy(deprecationDate = Some(deprecationDate))
  def withDeprecationDate(deprecationDate: Option[LocalDate]): ModelMetadata = copy(deprecationDate = deprecationDate)
  def withSupportedEndpoints(supportedEndpoints: Seq[String]): ModelMetadata =
    copy(supportedEndpoints = supportedEndpoints)

  /**
   * Get the effective context window size.
   * Prefers maxInputTokens, falls back to maxOutputTokens if available.
   */
  def contextWindow: Option[Int] = maxInputTokens.orElse(maxOutputTokens)

  /**
   * Get the reserve completion tokens (output capacity).
   */
  def reserveCompletion: Option[Int] = maxOutputTokens

  /**
   * Check if this model supports a specific capability (case-insensitive).
   *
   * Supported names (with aliases in parentheses): `function_calling` (`tools`), `parallel_function_calling`, `vision`
   * (`images`), `prompt_caching` (`caching`), `reasoning`, `response_schema` (`structured`), `system_messages`,
   * `pdf_input` (`pdf`), `audio_input`, `audio_output`, `web_search`, `computer_use`, `assistant_prefill` (`prefill`),
   * `tool_choice`, `native_streaming` (`streaming`), `adaptive_thinking`, `output_config`, `budget_thinking`, and
   * `none_reasoning_effort` (`thinking_off`). Unset flags count as `false`, except streaming (`true`).
   */
  def supports(capability: String): Boolean = capability.toLowerCase(Locale.ROOT) match {
    case "function_calling" | "tools"             => capabilities.supportsFunctionCalling.getOrElse(false)
    case "parallel_function_calling"              => capabilities.supportsParallelFunctionCalling.getOrElse(false)
    case "vision" | "images"                      => capabilities.supportsVision.getOrElse(false)
    case "prompt_caching" | "caching"             => capabilities.supportsPromptCaching.getOrElse(false)
    case "reasoning"                              => capabilities.supportsReasoning.getOrElse(false)
    case "response_schema" | "structured"         => capabilities.supportsResponseSchema.getOrElse(false)
    case "system_messages"                        => capabilities.supportsSystemMessages.getOrElse(false)
    case "pdf_input" | "pdf"                      => capabilities.supportsPdfInput.getOrElse(false)
    case "audio_input"                            => capabilities.supportsAudioInput.getOrElse(false)
    case "audio_output"                           => capabilities.supportsAudioOutput.getOrElse(false)
    case "web_search"                             => capabilities.supportsWebSearch.getOrElse(false)
    case "computer_use"                           => capabilities.supportsComputerUse.getOrElse(false)
    case "assistant_prefill" | "prefill"          => capabilities.supportsAssistantPrefill.getOrElse(false)
    case "tool_choice"                            => capabilities.supportsToolChoice.getOrElse(false)
    case "native_streaming" | "streaming"         => capabilities.supportsNativeStreaming.getOrElse(true)
    case "adaptive_thinking"                      => capabilities.supportsAdaptiveThinking.getOrElse(false)
    case "output_config"                          => capabilities.supportsOutputConfig.getOrElse(false)
    case "budget_thinking"                        => capabilities.supportsBudgetThinking.getOrElse(false)
    case "none_reasoning_effort" | "thinking_off" => capabilities.supportsThinkingOff.getOrElse(false)
    case _                                        => false
  }

  /** Whether the model is deprecated today, in the system clock's time zone. */
  def isDeprecated: Boolean = isDeprecatedOn(LocalDate.now())

  /** Whether the model is deprecated on `date`: its deprecation date is `date` or earlier. */
  def isDeprecatedOn(date: LocalDate): Boolean = deprecationDate.exists(d => !date.isBefore(d))

  /**
   * Get a human-readable description of the model.
   */
  def description: String = {
    val caps = List(
      if (capabilities.supportsFunctionCalling.getOrElse(false)) Some("function-calling") else None,
      if (capabilities.supportsVision.getOrElse(false)) Some("vision") else None,
      if (capabilities.supportsPromptCaching.getOrElse(false)) Some("caching") else None,
      if (capabilities.supportsReasoning.getOrElse(false)) Some("reasoning") else None
    ).flatten

    val capsStr = if (caps.nonEmpty) caps.mkString(", ") else "basic"
    val ctxStr  = contextWindow.map(c => s"${c / 1000}K").getOrElse("unknown")
    val deprStr = if (isDeprecated) " [DEPRECATED]" else ""
    s"$modelId ($provider, ${mode.name}, ${ctxStr} context, $capsStr)$deprStr"
  }
}

object ModelMetadata {

  /** Creates a [[ModelMetadata]]: a chat model with no limits, capabilities, prices, deprecation or endpoints unless given. */
  def apply(
    modelId: ModelName,
    provider: ProviderId,
    mode: ModelMode = ModelMode.Chat,
    maxInputTokens: Option[Int] = None,
    maxOutputTokens: Option[Int] = None,
    capabilities: ModelCapabilities = ModelCapabilities(),
    pricing: ModelPricing = ModelPricing(),
    deprecationDate: Option[LocalDate] = None,
    supportedEndpoints: Seq[String] = Seq.empty
  ): ModelMetadata =
    new ModelMetadata(
      modelId,
      provider,
      mode,
      maxInputTokens,
      maxOutputTokens,
      capabilities,
      pricing,
      deprecationDate,
      supportedEndpoints
    )

  /** The 1.0.0 signature, kept for source and binary compatibility; it lists no endpoints. */
  def apply(
    modelId: ModelName,
    provider: ProviderId,
    mode: ModelMode,
    maxInputTokens: Option[Int],
    maxOutputTokens: Option[Int],
    capabilities: ModelCapabilities,
    pricing: ModelPricing,
    deprecationDate: Option[LocalDate]
  ): ModelMetadata =
    apply(
      modelId,
      provider,
      mode,
      maxInputTokens,
      maxOutputTokens,
      capabilities,
      pricing,
      deprecationDate,
      Seq.empty
    )

  // ISO-8601 (YYYY-MM-DD), as litellm writes it
  implicit private val localDateRw: ReadWriter[LocalDate] =
    readwriter[String].bimap[LocalDate](_.toString, LocalDate.parse)

  implicit val rw: ReadWriter[ModelMetadata] = macroRW

  /**
   * Create ModelMetadata from raw JSON values. An entry whose `deprecation_date` is not a `YYYY-MM-DD` date is an
   * error, as is one whose fields have the wrong JSON type.
   */
  def fromJson(modelId: ModelName, data: ujson.Value): Result[ModelMetadata] = {
    import org.llm4s.syntax.toResult
    scala.util
      .Try {
        val obj      = data.obj
        val provider = ProviderId(obj.get("litellm_provider").map(_.str).getOrElse("unknown"))
        val mode     = obj.get("mode").map(v => ModelMode.fromString(v.str)).getOrElse(ModelMode.Chat)

        val maxInputTokens  = obj.get("max_input_tokens").flatMap(v => if (v.isNull) None else Some(v.num.toInt))
        val maxOutputTokens = obj.get("max_output_tokens").flatMap(v => if (v.isNull) None else Some(v.num.toInt))

        val capabilities = ModelCapabilities.fromJson(data)
        val pricing      = ModelPricing.fromJson(data)

        val deprecationDate =
          obj
            .get("deprecation_date")
            .flatMap(v => if (v.isNull || v.str.isEmpty) None else Some(LocalDate.parse(v.str)))

        val supportedEndpoints =
          obj
            .get("supported_endpoints")
            .collect { case ujson.Arr(items) => items.collect { case ujson.Str(endpoint) => endpoint }.toSeq }
            .getOrElse(Seq.empty)

        ModelMetadata(
          modelId = modelId,
          provider = provider,
          mode = mode,
          maxInputTokens = maxInputTokens,
          maxOutputTokens = maxOutputTokens,
          capabilities = capabilities,
          pricing = pricing,
          deprecationDate = deprecationDate,
          supportedEndpoints = supportedEndpoints
        )
      }
      .toResult
      .left
      .map(e => ValidationError("modelId", s"Failed to parse model metadata for $modelId: ${e.message}"))
  }
}

/**
 * Model operation mode.
 */
@Stable
sealed trait ModelMode {
  def name: String
}

object ModelMode {
  case object Chat               extends ModelMode { val name = "chat"                }
  case object Embedding          extends ModelMode { val name = "embedding"           }
  case object Completion         extends ModelMode { val name = "completion"          }
  case object ImageGeneration    extends ModelMode { val name = "image_generation"    }
  case object AudioTranscription extends ModelMode { val name = "audio_transcription" }
  case object AudioSpeech        extends ModelMode { val name = "audio_speech"        }
  case object Moderation         extends ModelMode { val name = "moderation"          }
  case object Rerank             extends ModelMode { val name = "rerank"              }
  case object Search             extends ModelMode { val name = "search"              }
  case object Responses          extends ModelMode { val name = "responses"           }
  case object Unknown            extends ModelMode { val name = "unknown"             }

  def fromString(s: String): ModelMode = s.toLowerCase(Locale.ROOT) match {
    case "chat"                => Chat
    case "embedding"           => Embedding
    case "completion"          => Completion
    case "image_generation"    => ImageGeneration
    case "audio_transcription" => AudioTranscription
    case "audio_speech"        => AudioSpeech
    case "moderation"          => Moderation
    case "rerank"              => Rerank
    case "search"              => Search
    case "responses"           => Responses
    case _                     => Unknown
  }

  implicit val rw: ReadWriter[ModelMode] = readwriter[String].bimap(_.name, fromString)
}

/**
 * Model capabilities and features.
 *
 * @param supportsFunctionCalling Whether the model supports function/tool calling
 * @param supportsParallelFunctionCalling Whether the model supports parallel tool calls
 * @param supportsVision Whether the model supports vision/image inputs
 * @param supportsPromptCaching Whether the model supports prompt caching
 * @param supportsReasoning Whether the model supports reasoning (O-series, Claude thinking)
 * @param supportsResponseSchema Whether the model supports structured response schemas
 * @param supportsSystemMessages Whether the model supports system messages (false for some O-series)
 * @param supportsPdfInput Whether the model supports PDF file inputs
 * @param supportsAudioInput Whether the model supports audio inputs
 * @param supportsAudioOutput Whether the model supports audio outputs
 * @param supportsWebSearch Whether the model supports web search
 * @param supportsComputerUse Whether the model supports computer use
 * @param supportsAssistantPrefill Whether the model supports assistant message prefill
 * @param supportsToolChoice Whether the model supports tool_choice parameter
 * @param supportsNativeStreaming Whether the model supports native streaming (false = needs fake streaming)
 * @param supportedRegions List of supported deployment regions
 * @param disallowedParams Set of parameter names that are not supported by this model
 * @param temperatureConstraint Temperature constraint: None = any, Some((min, max)) = restricted range
 * @param supportsAdaptiveThinking Whether the model takes adaptive thinking, where it decides how much to think
 *   (litellm `supports_adaptive_thinking`)
 * @param supportsOutputConfig Whether the model takes an effort level in `output_config` (litellm
 *   `supports_output_config`)
 * @param supportedReasoningEfforts The [[org.llm4s.llmconnect.model.ReasoningEffort]] levels the model accepts; see
 *   litellm's `supports_<level>_reasoning_effort` keys, read as the parser in this file documents
 * @param supportsThinkingOff Whether the model accepts a request to not think (litellm
 *   `supports_none_reasoning_effort`, or `Some(false)` when it has `thinking_always_on`)
 * @param supportsBudgetThinking Whether the model accepts a manual thinking budget. `Some(false)` for a model that
 *   rejects one; litellm has no key for this, so it is set only in `llm4s_model_overrides.json`
 *   (`supports_budget_thinking`), and `None` means unknown
 * @param supportsSamplingParams Whether the model takes the sampling parameters `temperature`, `top_p` and `top_k`
 *   (litellm `supports_sampling_params`). `Some(false)` for a model that rejects them, such as Claude Opus 4.7 and
 *   every Claude 5 model: no client then sends one, and one the caller set is reported dropped. `None` means unknown,
 *   and the parameters are sent as set
 */
@Stable
final case class ModelCapabilities private (
  supportsFunctionCalling: Option[Boolean] = None,
  supportsParallelFunctionCalling: Option[Boolean] = None,
  supportsVision: Option[Boolean] = None,
  supportsPromptCaching: Option[Boolean] = None,
  supportsReasoning: Option[Boolean] = None,
  supportsResponseSchema: Option[Boolean] = None,
  supportsSystemMessages: Option[Boolean] = None,
  supportsPdfInput: Option[Boolean] = None,
  supportsAudioInput: Option[Boolean] = None,
  supportsAudioOutput: Option[Boolean] = None,
  supportsWebSearch: Option[Boolean] = None,
  supportsComputerUse: Option[Boolean] = None,
  supportsAssistantPrefill: Option[Boolean] = None,
  supportsToolChoice: Option[Boolean] = None,
  supportsNativeStreaming: Option[Boolean] = None,
  supportedRegions: Option[List[String]] = None,
  disallowedParams: Option[Set[String]] = None,
  temperatureConstraint: Option[(Double, Double)] = None,
  supportsAdaptiveThinking: Option[Boolean] = None,
  supportsOutputConfig: Option[Boolean] = None,
  supportedReasoningEfforts: Option[Set[ReasoningEffort]] = None,
  supportsThinkingOff: Option[Boolean] = None,
  supportsBudgetThinking: Option[Boolean] = None,
  supportsSamplingParams: Option[Boolean] = None
) {
  def withSupportsFunctionCalling(supportsFunctionCalling: Boolean): ModelCapabilities =
    copy(supportsFunctionCalling = Some(supportsFunctionCalling))
  def withSupportsFunctionCalling(supportsFunctionCalling: Option[Boolean]): ModelCapabilities =
    copy(supportsFunctionCalling = supportsFunctionCalling)
  def withSupportsParallelFunctionCalling(supportsParallelFunctionCalling: Boolean): ModelCapabilities =
    copy(supportsParallelFunctionCalling = Some(supportsParallelFunctionCalling))
  def withSupportsParallelFunctionCalling(supportsParallelFunctionCalling: Option[Boolean]): ModelCapabilities =
    copy(supportsParallelFunctionCalling = supportsParallelFunctionCalling)
  def withSupportsVision(supportsVision: Boolean): ModelCapabilities = copy(supportsVision = Some(supportsVision))
  def withSupportsVision(supportsVision: Option[Boolean]): ModelCapabilities = copy(supportsVision = supportsVision)
  def withSupportsPromptCaching(supportsPromptCaching: Boolean): ModelCapabilities =
    copy(supportsPromptCaching = Some(supportsPromptCaching))
  def withSupportsPromptCaching(supportsPromptCaching: Option[Boolean]): ModelCapabilities =
    copy(supportsPromptCaching = supportsPromptCaching)
  def withSupportsReasoning(supportsReasoning: Boolean): ModelCapabilities =
    copy(supportsReasoning = Some(supportsReasoning))
  def withSupportsReasoning(supportsReasoning: Option[Boolean]): ModelCapabilities =
    copy(supportsReasoning = supportsReasoning)
  def withSupportsResponseSchema(supportsResponseSchema: Boolean): ModelCapabilities =
    copy(supportsResponseSchema = Some(supportsResponseSchema))
  def withSupportsResponseSchema(supportsResponseSchema: Option[Boolean]): ModelCapabilities =
    copy(supportsResponseSchema = supportsResponseSchema)
  def withSupportsSystemMessages(supportsSystemMessages: Boolean): ModelCapabilities =
    copy(supportsSystemMessages = Some(supportsSystemMessages))
  def withSupportsSystemMessages(supportsSystemMessages: Option[Boolean]): ModelCapabilities =
    copy(supportsSystemMessages = supportsSystemMessages)
  def withSupportsPdfInput(supportsPdfInput: Boolean): ModelCapabilities =
    copy(supportsPdfInput = Some(supportsPdfInput))
  def withSupportsPdfInput(supportsPdfInput: Option[Boolean]): ModelCapabilities =
    copy(supportsPdfInput = supportsPdfInput)
  def withSupportsAudioInput(supportsAudioInput: Boolean): ModelCapabilities =
    copy(supportsAudioInput = Some(supportsAudioInput))
  def withSupportsAudioInput(supportsAudioInput: Option[Boolean]): ModelCapabilities =
    copy(supportsAudioInput = supportsAudioInput)
  def withSupportsAudioOutput(supportsAudioOutput: Boolean): ModelCapabilities =
    copy(supportsAudioOutput = Some(supportsAudioOutput))
  def withSupportsAudioOutput(supportsAudioOutput: Option[Boolean]): ModelCapabilities =
    copy(supportsAudioOutput = supportsAudioOutput)
  def withSupportsWebSearch(supportsWebSearch: Boolean): ModelCapabilities =
    copy(supportsWebSearch = Some(supportsWebSearch))
  def withSupportsWebSearch(supportsWebSearch: Option[Boolean]): ModelCapabilities =
    copy(supportsWebSearch = supportsWebSearch)
  def withSupportsComputerUse(supportsComputerUse: Boolean): ModelCapabilities =
    copy(supportsComputerUse = Some(supportsComputerUse))
  def withSupportsComputerUse(supportsComputerUse: Option[Boolean]): ModelCapabilities =
    copy(supportsComputerUse = supportsComputerUse)
  def withSupportsAssistantPrefill(supportsAssistantPrefill: Boolean): ModelCapabilities =
    copy(supportsAssistantPrefill = Some(supportsAssistantPrefill))
  def withSupportsAssistantPrefill(supportsAssistantPrefill: Option[Boolean]): ModelCapabilities =
    copy(supportsAssistantPrefill = supportsAssistantPrefill)
  def withSupportsToolChoice(supportsToolChoice: Boolean): ModelCapabilities =
    copy(supportsToolChoice = Some(supportsToolChoice))
  def withSupportsToolChoice(supportsToolChoice: Option[Boolean]): ModelCapabilities =
    copy(supportsToolChoice = supportsToolChoice)
  def withSupportsNativeStreaming(supportsNativeStreaming: Boolean): ModelCapabilities =
    copy(supportsNativeStreaming = Some(supportsNativeStreaming))
  def withSupportsNativeStreaming(supportsNativeStreaming: Option[Boolean]): ModelCapabilities =
    copy(supportsNativeStreaming = supportsNativeStreaming)
  def withSupportedRegions(supportedRegions: List[String]): ModelCapabilities =
    copy(supportedRegions = Some(supportedRegions))
  def withSupportedRegions(supportedRegions: Option[List[String]]): ModelCapabilities =
    copy(supportedRegions = supportedRegions)
  def withDisallowedParams(disallowedParams: Set[String]): ModelCapabilities =
    copy(disallowedParams = Some(disallowedParams))
  def withDisallowedParams(disallowedParams: Option[Set[String]]): ModelCapabilities =
    copy(disallowedParams = disallowedParams)
  def withTemperatureConstraint(temperatureConstraint: (Double, Double)): ModelCapabilities =
    copy(temperatureConstraint = Some(temperatureConstraint))
  def withTemperatureConstraint(temperatureConstraint: Option[(Double, Double)]): ModelCapabilities =
    copy(temperatureConstraint = temperatureConstraint)
  def withSupportsAdaptiveThinking(supportsAdaptiveThinking: Boolean): ModelCapabilities =
    copy(supportsAdaptiveThinking = Some(supportsAdaptiveThinking))
  def withSupportsAdaptiveThinking(supportsAdaptiveThinking: Option[Boolean]): ModelCapabilities =
    copy(supportsAdaptiveThinking = supportsAdaptiveThinking)
  def withSupportsOutputConfig(supportsOutputConfig: Boolean): ModelCapabilities =
    copy(supportsOutputConfig = Some(supportsOutputConfig))
  def withSupportsOutputConfig(supportsOutputConfig: Option[Boolean]): ModelCapabilities =
    copy(supportsOutputConfig = supportsOutputConfig)
  def withSupportedReasoningEfforts(supportedReasoningEfforts: Set[ReasoningEffort]): ModelCapabilities =
    copy(supportedReasoningEfforts = Some(supportedReasoningEfforts))
  def withSupportedReasoningEfforts(supportedReasoningEfforts: Option[Set[ReasoningEffort]]): ModelCapabilities =
    copy(supportedReasoningEfforts = supportedReasoningEfforts)
  def withSupportsThinkingOff(supportsThinkingOff: Boolean): ModelCapabilities =
    copy(supportsThinkingOff = Some(supportsThinkingOff))
  def withSupportsThinkingOff(supportsThinkingOff: Option[Boolean]): ModelCapabilities =
    copy(supportsThinkingOff = supportsThinkingOff)
  def withSupportsBudgetThinking(supportsBudgetThinking: Boolean): ModelCapabilities =
    copy(supportsBudgetThinking = Some(supportsBudgetThinking))
  def withSupportsBudgetThinking(supportsBudgetThinking: Option[Boolean]): ModelCapabilities =
    copy(supportsBudgetThinking = supportsBudgetThinking)
  def withSupportsSamplingParams(supportsSamplingParams: Boolean): ModelCapabilities =
    copy(supportsSamplingParams = Some(supportsSamplingParams))
  def withSupportsSamplingParams(supportsSamplingParams: Option[Boolean]): ModelCapabilities =
    copy(supportsSamplingParams = supportsSamplingParams)

  /**
   * Whether the model is known to reject the request parameter `name` (`temperature`, `top_p`, ...): it is one of
   * [[disallowedParams]], or a sampling parameter of a model that takes none ([[supportsSamplingParams]]).
   */
  private[llm4s] def rejectsParam(name: String): Boolean =
    disallowedParams.exists(_.contains(name)) ||
      (supportsSamplingParams.contains(false) && ModelCapabilities.SamplingParams.contains(name))
}

object ModelCapabilities {

  /** The request parameters `supportsSamplingParams = Some(false)` rules out, by their wire names. */
  private[llm4s] val SamplingParams: Set[String] = Set("temperature", "top_p", "top_k")

  /** Creates a [[ModelCapabilities]]. Named arguments are the supported way to construct one. */
  def apply(
    supportsFunctionCalling: Option[Boolean] = None,
    supportsParallelFunctionCalling: Option[Boolean] = None,
    supportsVision: Option[Boolean] = None,
    supportsPromptCaching: Option[Boolean] = None,
    supportsReasoning: Option[Boolean] = None,
    supportsResponseSchema: Option[Boolean] = None,
    supportsSystemMessages: Option[Boolean] = None,
    supportsPdfInput: Option[Boolean] = None,
    supportsAudioInput: Option[Boolean] = None,
    supportsAudioOutput: Option[Boolean] = None,
    supportsWebSearch: Option[Boolean] = None,
    supportsComputerUse: Option[Boolean] = None,
    supportsAssistantPrefill: Option[Boolean] = None,
    supportsToolChoice: Option[Boolean] = None,
    supportsNativeStreaming: Option[Boolean] = None,
    supportedRegions: Option[List[String]] = None,
    disallowedParams: Option[Set[String]] = None,
    temperatureConstraint: Option[(Double, Double)] = None,
    supportsAdaptiveThinking: Option[Boolean] = None,
    supportsOutputConfig: Option[Boolean] = None,
    supportedReasoningEfforts: Option[Set[ReasoningEffort]] = None,
    supportsThinkingOff: Option[Boolean] = None,
    supportsBudgetThinking: Option[Boolean] = None,
    supportsSamplingParams: Option[Boolean] = None
  ): ModelCapabilities =
    new ModelCapabilities(
      supportsFunctionCalling,
      supportsParallelFunctionCalling,
      supportsVision,
      supportsPromptCaching,
      supportsReasoning,
      supportsResponseSchema,
      supportsSystemMessages,
      supportsPdfInput,
      supportsAudioInput,
      supportsAudioOutput,
      supportsWebSearch,
      supportsComputerUse,
      supportsAssistantPrefill,
      supportsToolChoice,
      supportsNativeStreaming,
      supportedRegions,
      disallowedParams,
      temperatureConstraint,
      supportsAdaptiveThinking,
      supportsOutputConfig,
      supportedReasoningEfforts,
      supportsThinkingOff,
      supportsBudgetThinking,
      supportsSamplingParams
    )

  implicit val rw: ReadWriter[ModelCapabilities] = macroRW

  /**
   * Reads a model's capabilities from its litellm metadata entry.
   *
   * `supportedReasoningEfforts` follows litellm's convention: a model with `supports_reasoning: true` accepts `low`,
   * `medium` and `high` unless its entry says `supports_<level>_reasoning_effort: false`, and accepts `minimal`,
   * `xhigh` and `max` only when its entry says `supports_<level>_reasoning_effort: true`. It is `None` when
   * `supports_reasoning` is absent, and empty when it is `false`. `none` is not a level: it is `supportsThinkingOff`.
   */
  private[model] def fromJson(data: ujson.Value): ModelCapabilities = {
    val obj = data.obj

    def getBool(key: String): Option[Boolean] =
      obj.get(key).flatMap(v => if (v.isNull) None else Some(v.bool))

    // Like getBool, these throw on a present value of the wrong shape, so ModelMetadata.fromJson
    // reports the entry as invalid instead of loading it as if the field were absent.
    def getStringList(key: String): Option[List[String]] =
      obj.get(key).flatMap(v => if (v.isNull) None else Some(v.arr.map(_.str).toList))

    def getStringSet(key: String): Option[Set[String]] =
      obj.get(key).flatMap(v => if (v.isNull) None else Some(v.arr.map(_.str).toSet))

    def getDoubleRange(key: String): Option[(Double, Double)] =
      obj.get(key).flatMap { v =>
        if (v.isNull) None
        else
          v.arr.toList match {
            case List(lower, upper) => Some((lower.num, upper.num))
            case _                  => throw ujson.Value.InvalidData(v, s"Expected $key to be exactly two numbers")
          }
      }

    ModelCapabilities(
      supportsFunctionCalling = getBool("supports_function_calling"),
      supportsParallelFunctionCalling = getBool("supports_parallel_function_calling"),
      supportsVision = getBool("supports_vision"),
      supportsPromptCaching = getBool("supports_prompt_caching"),
      supportsReasoning = getBool("supports_reasoning"),
      supportsResponseSchema = getBool("supports_response_schema"),
      supportsSystemMessages = getBool("supports_system_messages"),
      supportsPdfInput = getBool("supports_pdf_input"),
      supportsAudioInput = getBool("supports_audio_input"),
      supportsAudioOutput = getBool("supports_audio_output"),
      supportsWebSearch = getBool("supports_web_search"),
      supportsComputerUse = getBool("supports_computer_use"),
      supportsAssistantPrefill = getBool("supports_assistant_prefill"),
      supportsToolChoice = getBool("supports_tool_choice"),
      supportsNativeStreaming = getBool("supports_native_streaming"),
      supportedRegions = getStringList("supported_regions"),
      disallowedParams = getStringSet("disallowed_params"),
      temperatureConstraint = getDoubleRange("temperature_constraint"),
      supportsAdaptiveThinking = getBool("supports_adaptive_thinking"),
      supportsOutputConfig = getBool("supports_output_config"),
      supportedReasoningEfforts = reasoningEfforts(getBool("supports_reasoning"), getBool),
      // a model that always thinks cannot be asked not to, whether or not the entry also says so by effort level
      supportsThinkingOff = getBool("supports_none_reasoning_effort")
        .orElse(Option.when(getBool("thinking_always_on").contains(true))(false)),
      supportsBudgetThinking = getBool("supports_budget_thinking"),
      supportsSamplingParams = getBool("supports_sampling_params")
    )
  }

  /** The levels litellm implies for a reasoning model, less any its entry turns off. */
  private val impliedReasoningEfforts: List[ReasoningEffort] =
    List(ReasoningEffort.Low, ReasoningEffort.Medium, ReasoningEffort.High)

  /** The levels a reasoning model accepts only when its entry says so. */
  private val optInReasoningEfforts: List[ReasoningEffort] =
    List(ReasoningEffort.Minimal, ReasoningEffort.XHigh, ReasoningEffort.Max)

  private def reasoningEfforts(
    supportsReasoning: Option[Boolean],
    getBool: String => Option[Boolean]
  ): Option[Set[ReasoningEffort]] =
    supportsReasoning.map { reasons =>
      if (!reasons) Set.empty
      else {
        def flag(level: ReasoningEffort) = getBool(s"supports_${level.name}_reasoning_effort")
        (impliedReasoningEfforts.filterNot(flag(_).contains(false)) ++
          optInReasoningEfforts.filter(flag(_).contains(true))).toSet
      }
    }
}

/**
 * Detailed pricing information for a model, in USD per unit; `None` where the model's metadata gives no price.
 *
 * Build one with [[ModelPricing.apply]] and change it with the `with*` setters, each of which takes the value or an
 * `Option`; the constructor and `copy` are private, so a new field never breaks callers. The constructor keeps its
 * defaults because the JSON codec fills a missing key from them.
 */
@Stable
final case class ModelPricing private (
  inputCostPerToken: Option[Double] = None,
  outputCostPerToken: Option[Double] = None,
  cacheCreationInputTokenCost: Option[Double] = None,
  cacheReadInputTokenCost: Option[Double] = None,
  inputCostPerTokenBatches: Option[Double] = None,
  outputCostPerTokenBatches: Option[Double] = None,
  inputCostPerTokenPriority: Option[Double] = None,
  outputCostPerTokenPriority: Option[Double] = None,
  outputCostPerReasoningToken: Option[Double] = None,
  inputCostPerAudioToken: Option[Double] = None,
  outputCostPerAudioToken: Option[Double] = None,
  inputCostPerImage: Option[Double] = None,
  outputCostPerImage: Option[Double] = None,
  inputCostPerPixel: Option[Double] = None,
  outputCostPerPixel: Option[Double] = None,
  cacheCreationInputTokenCostAbove1hr: Option[Double] = None
) {

  /** Sets the `inputCostPerToken` price. */
  def withInputCostPerToken(inputCostPerToken: Double): ModelPricing = copy(inputCostPerToken = Some(inputCostPerToken))

  /** Sets, or with `None` clears, the `inputCostPerToken` price. */
  def withInputCostPerToken(inputCostPerToken: Option[Double]): ModelPricing =
    copy(inputCostPerToken = inputCostPerToken)

  /** Sets the `outputCostPerToken` price. */
  def withOutputCostPerToken(outputCostPerToken: Double): ModelPricing =
    copy(outputCostPerToken = Some(outputCostPerToken))

  /** Sets, or with `None` clears, the `outputCostPerToken` price. */
  def withOutputCostPerToken(outputCostPerToken: Option[Double]): ModelPricing =
    copy(outputCostPerToken = outputCostPerToken)

  /** Sets the `cacheCreationInputTokenCost` price. */
  def withCacheCreationInputTokenCost(cacheCreationInputTokenCost: Double): ModelPricing =
    copy(cacheCreationInputTokenCost = Some(cacheCreationInputTokenCost))

  /** Sets, or with `None` clears, the `cacheCreationInputTokenCost` price. */
  def withCacheCreationInputTokenCost(cacheCreationInputTokenCost: Option[Double]): ModelPricing =
    copy(cacheCreationInputTokenCost = cacheCreationInputTokenCost)

  /** Sets the `cacheReadInputTokenCost` price. */
  def withCacheReadInputTokenCost(cacheReadInputTokenCost: Double): ModelPricing =
    copy(cacheReadInputTokenCost = Some(cacheReadInputTokenCost))

  /** Sets, or with `None` clears, the `cacheReadInputTokenCost` price. */
  def withCacheReadInputTokenCost(cacheReadInputTokenCost: Option[Double]): ModelPricing =
    copy(cacheReadInputTokenCost = cacheReadInputTokenCost)

  /** Sets the `inputCostPerTokenBatches` price. */
  def withInputCostPerTokenBatches(inputCostPerTokenBatches: Double): ModelPricing =
    copy(inputCostPerTokenBatches = Some(inputCostPerTokenBatches))

  /** Sets, or with `None` clears, the `inputCostPerTokenBatches` price. */
  def withInputCostPerTokenBatches(inputCostPerTokenBatches: Option[Double]): ModelPricing =
    copy(inputCostPerTokenBatches = inputCostPerTokenBatches)

  /** Sets the `outputCostPerTokenBatches` price. */
  def withOutputCostPerTokenBatches(outputCostPerTokenBatches: Double): ModelPricing =
    copy(outputCostPerTokenBatches = Some(outputCostPerTokenBatches))

  /** Sets, or with `None` clears, the `outputCostPerTokenBatches` price. */
  def withOutputCostPerTokenBatches(outputCostPerTokenBatches: Option[Double]): ModelPricing =
    copy(outputCostPerTokenBatches = outputCostPerTokenBatches)

  /** Sets the `inputCostPerTokenPriority` price. */
  def withInputCostPerTokenPriority(inputCostPerTokenPriority: Double): ModelPricing =
    copy(inputCostPerTokenPriority = Some(inputCostPerTokenPriority))

  /** Sets, or with `None` clears, the `inputCostPerTokenPriority` price. */
  def withInputCostPerTokenPriority(inputCostPerTokenPriority: Option[Double]): ModelPricing =
    copy(inputCostPerTokenPriority = inputCostPerTokenPriority)

  /** Sets the `outputCostPerTokenPriority` price. */
  def withOutputCostPerTokenPriority(outputCostPerTokenPriority: Double): ModelPricing =
    copy(outputCostPerTokenPriority = Some(outputCostPerTokenPriority))

  /** Sets, or with `None` clears, the `outputCostPerTokenPriority` price. */
  def withOutputCostPerTokenPriority(outputCostPerTokenPriority: Option[Double]): ModelPricing =
    copy(outputCostPerTokenPriority = outputCostPerTokenPriority)

  /** Sets the `outputCostPerReasoningToken` price. */
  def withOutputCostPerReasoningToken(outputCostPerReasoningToken: Double): ModelPricing =
    copy(outputCostPerReasoningToken = Some(outputCostPerReasoningToken))

  /** Sets, or with `None` clears, the `outputCostPerReasoningToken` price. */
  def withOutputCostPerReasoningToken(outputCostPerReasoningToken: Option[Double]): ModelPricing =
    copy(outputCostPerReasoningToken = outputCostPerReasoningToken)

  /** Sets the `inputCostPerAudioToken` price. */
  def withInputCostPerAudioToken(inputCostPerAudioToken: Double): ModelPricing =
    copy(inputCostPerAudioToken = Some(inputCostPerAudioToken))

  /** Sets, or with `None` clears, the `inputCostPerAudioToken` price. */
  def withInputCostPerAudioToken(inputCostPerAudioToken: Option[Double]): ModelPricing =
    copy(inputCostPerAudioToken = inputCostPerAudioToken)

  /** Sets the `outputCostPerAudioToken` price. */
  def withOutputCostPerAudioToken(outputCostPerAudioToken: Double): ModelPricing =
    copy(outputCostPerAudioToken = Some(outputCostPerAudioToken))

  /** Sets, or with `None` clears, the `outputCostPerAudioToken` price. */
  def withOutputCostPerAudioToken(outputCostPerAudioToken: Option[Double]): ModelPricing =
    copy(outputCostPerAudioToken = outputCostPerAudioToken)

  /** Sets the `inputCostPerImage` price. */
  def withInputCostPerImage(inputCostPerImage: Double): ModelPricing = copy(inputCostPerImage = Some(inputCostPerImage))

  /** Sets, or with `None` clears, the `inputCostPerImage` price. */
  def withInputCostPerImage(inputCostPerImage: Option[Double]): ModelPricing =
    copy(inputCostPerImage = inputCostPerImage)

  /** Sets the `outputCostPerImage` price. */
  def withOutputCostPerImage(outputCostPerImage: Double): ModelPricing =
    copy(outputCostPerImage = Some(outputCostPerImage))

  /** Sets, or with `None` clears, the `outputCostPerImage` price. */
  def withOutputCostPerImage(outputCostPerImage: Option[Double]): ModelPricing =
    copy(outputCostPerImage = outputCostPerImage)

  /** Sets the `inputCostPerPixel` price. */
  def withInputCostPerPixel(inputCostPerPixel: Double): ModelPricing = copy(inputCostPerPixel = Some(inputCostPerPixel))

  /** Sets, or with `None` clears, the `inputCostPerPixel` price. */
  def withInputCostPerPixel(inputCostPerPixel: Option[Double]): ModelPricing =
    copy(inputCostPerPixel = inputCostPerPixel)

  /** Sets the `outputCostPerPixel` price. */
  def withOutputCostPerPixel(outputCostPerPixel: Double): ModelPricing =
    copy(outputCostPerPixel = Some(outputCostPerPixel))

  /** Sets, or with `None` clears, the `outputCostPerPixel` price. */
  def withOutputCostPerPixel(outputCostPerPixel: Option[Double]): ModelPricing =
    copy(outputCostPerPixel = outputCostPerPixel)

  /** Sets the `cacheCreationInputTokenCostAbove1hr` price: a cache write with the 1-hour lifetime. */
  def withCacheCreationInputTokenCostAbove1hr(cacheCreationInputTokenCostAbove1hr: Double): ModelPricing =
    copy(cacheCreationInputTokenCostAbove1hr = Some(cacheCreationInputTokenCostAbove1hr))

  /** Sets, or with `None` clears, the `cacheCreationInputTokenCostAbove1hr` price. */
  def withCacheCreationInputTokenCostAbove1hr(cacheCreationInputTokenCostAbove1hr: Option[Double]): ModelPricing =
    copy(cacheCreationInputTokenCostAbove1hr = cacheCreationInputTokenCostAbove1hr)

  /**
   * Estimate the cost of a completion given token counts.
   *
   * @param inputTokens Number of input tokens
   * @param outputTokens Number of output tokens
   * @return Estimated cost in dollars
   */
  def estimateCost(inputTokens: Int, outputTokens: Int): Option[Double] =
    for {
      inCost  <- inputCostPerToken
      outCost <- outputCostPerToken
    } yield (inputTokens * inCost) + (outputTokens * outCost)
}

object ModelPricing {

  /** Creates a [[ModelPricing]]; every price defaults to `None`. Named arguments are the supported way to build one. */
  def apply(
    inputCostPerToken: Option[Double] = None,
    outputCostPerToken: Option[Double] = None,
    cacheCreationInputTokenCost: Option[Double] = None,
    cacheReadInputTokenCost: Option[Double] = None,
    inputCostPerTokenBatches: Option[Double] = None,
    outputCostPerTokenBatches: Option[Double] = None,
    inputCostPerTokenPriority: Option[Double] = None,
    outputCostPerTokenPriority: Option[Double] = None,
    outputCostPerReasoningToken: Option[Double] = None,
    inputCostPerAudioToken: Option[Double] = None,
    outputCostPerAudioToken: Option[Double] = None,
    inputCostPerImage: Option[Double] = None,
    outputCostPerImage: Option[Double] = None,
    inputCostPerPixel: Option[Double] = None,
    outputCostPerPixel: Option[Double] = None,
    cacheCreationInputTokenCostAbove1hr: Option[Double] = None
  ): ModelPricing =
    new ModelPricing(
      inputCostPerToken,
      outputCostPerToken,
      cacheCreationInputTokenCost,
      cacheReadInputTokenCost,
      inputCostPerTokenBatches,
      outputCostPerTokenBatches,
      inputCostPerTokenPriority,
      outputCostPerTokenPriority,
      outputCostPerReasoningToken,
      inputCostPerAudioToken,
      outputCostPerAudioToken,
      inputCostPerImage,
      outputCostPerImage,
      inputCostPerPixel,
      outputCostPerPixel,
      cacheCreationInputTokenCostAbove1hr
    )

  implicit val rw: ReadWriter[ModelPricing] = macroRW

  private[model] def fromJson(data: ujson.Value): ModelPricing = {
    val obj = data.obj

    def getDouble(key: String): Option[Double] =
      obj.get(key).flatMap(v => if (v.isNull) None else Some(v.num))

    ModelPricing(
      inputCostPerToken = getDouble("input_cost_per_token"),
      outputCostPerToken = getDouble("output_cost_per_token"),
      cacheCreationInputTokenCost = getDouble("cache_creation_input_token_cost"),
      cacheReadInputTokenCost = getDouble("cache_read_input_token_cost"),
      inputCostPerTokenBatches = getDouble("input_cost_per_token_batches"),
      outputCostPerTokenBatches = getDouble("output_cost_per_token_batches"),
      inputCostPerTokenPriority = getDouble("input_cost_per_token_priority"),
      outputCostPerTokenPriority = getDouble("output_cost_per_token_priority"),
      outputCostPerReasoningToken = getDouble("output_cost_per_reasoning_token"),
      inputCostPerAudioToken = getDouble("input_cost_per_audio_token"),
      outputCostPerAudioToken = getDouble("output_cost_per_audio_token"),
      inputCostPerImage = getDouble("input_cost_per_image"),
      outputCostPerImage = getDouble("output_cost_per_image"),
      inputCostPerPixel = getDouble("input_cost_per_pixel"),
      outputCostPerPixel = getDouble("output_cost_per_pixel"),
      cacheCreationInputTokenCostAbove1hr = getDouble("cache_creation_input_token_cost_above_1hr")
    )
  }
}
