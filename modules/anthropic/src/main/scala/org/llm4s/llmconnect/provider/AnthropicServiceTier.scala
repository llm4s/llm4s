package org.llm4s.llmconnect.provider

import com.anthropic.core.{ JsonString, JsonValue }
import com.anthropic.models.messages.{ MessageCreateParams, Usage }
import org.llm4s.llmconnect.model.{ CompletionOptions, RequestAdjustment, RequestOption, ServiceTier }

import org.llm4s.model.ModelCapabilities
import org.llm4s.types.ProviderModelTypes.ModelName

import scala.jdk.OptionConverters.*

/**
 * `CompletionOptions.serviceTier` as the Messages API's `service_tier` (#2726).
 *
 * Anthropic takes `auto` (the default: Priority Tier capacity when the organization has a commitment, else standard)
 * and `standard_only` (https://platform.claude.com/docs/en/api/service-tiers). There is no request value for Priority
 * Tier itself, which `auto` uses when it can, and no flex tier: `Priority` is sent as `auto` (`Adjusted`), and `Flex`
 * is not sent (`Dropped`). `Fast` requests inference speed instead of capacity, on models that support it.
 * `ServiceTier.Other` is sent as written.
 *
 * The reply's `usage.service_tier` names the tier that served the request, `standard`, `priority` or `batch`, read by
 * [[served]] onto `Completion.servedTier` (#2746): `standard` is `Default`, and `batch` is kept as `Other("batch")`.
 */
private[provider] object AnthropicServiceTier {

  // Claude API Messages availability, including which id still needs the preview header:
  // https://platform.claude.com/docs/en/build-with-claude/fast-mode#availability
  // A model can accept the speed field without actually offering Fast, so use exact supported model ids.
  private val FastPreviewModel = "claude-opus-5"
  private val FastModels       = Set(FastPreviewModel, "claude-opus-5-5", "claude-fable-5-2", "claude-mythos-5-2")

  /** Sets the requested tier or speed and returns any adjustments. */
  def applyTo(
    builder: MessageCreateParams.Builder,
    model: ModelName,
    options: CompletionOptions,
    capabilities: Option[ModelCapabilities],
    headers: Map[String, String]
  ): List[RequestAdjustment] =
    options.serviceTier match {
      case None => Nil
      case Some(ServiceTier.Auto) =>
        builder.serviceTier(MessageCreateParams.ServiceTier.AUTO)
        Nil
      case Some(ServiceTier.Default) =>
        builder.serviceTier(MessageCreateParams.ServiceTier.STANDARD_ONLY)
        Nil
      case Some(ServiceTier.Priority) =>
        builder.serviceTier(MessageCreateParams.ServiceTier.AUTO)
        List(
          RequestAdjustment.Adjusted(
            RequestOption.ServiceTier,
            "Priority",
            "auto",
            "Anthropic serves Priority Tier under auto, where the organization has a Priority Tier commitment"
          )
        )
      case Some(ServiceTier.Flex) =>
        List(RequestAdjustment.Dropped(RequestOption.ServiceTier, "Anthropic has no flex tier"))
      case Some(ServiceTier.Fast) if FastModels(model.asString) && !capabilities.exists(_.rejectsParam("speed")) =>
        // SDK 2.x exposes speed on its beta builder. Add just this field on the existing Messages path.
        builder.putAdditionalBodyProperty("speed", JsonValue.from("fast"))
        if (model.asString == FastPreviewModel) {
          val betas = headers.iterator.collect {
            case (name, value) if name.equalsIgnoreCase("anthropic-beta") => value
          }
          builder.putAdditionalHeader("anthropic-beta", (betas ++ Iterator("fast-mode-2026-02-01")).mkString(","))
        }
        Nil
      case Some(ServiceTier.Fast) =>
        List(RequestAdjustment.Dropped(RequestOption.ServiceTier, "This Anthropic model does not support Fast mode"))
      case Some(ServiceTier.Other(raw)) =>
        builder.serviceTier(MessageCreateParams.ServiceTier.of(raw))
        Nil
    }

  /** SDK 2.x keeps Messages API speed in the usage object's additional properties. */
  def reportedFast(properties: java.util.Map[String, JsonValue]): Option[Boolean] =
    Option(properties.get("speed")).collect { case speed: JsonString => speed.value() }.collect {
      case "fast"     => true
      case "standard" => false
    }

  /** The tier a reply's `usage.service_tier` names, `None` when it names none or is not a string. */
  def served(usage: Usage): Option[ServiceTier] =
    usage._serviceTier().asKnown().toScala.map(_.asString()).filter(_.nonEmpty).map {
      case "standard" => ServiceTier.Default
      case "priority" => ServiceTier.Priority
      case raw        => ServiceTier.Other(raw)
    }
}
