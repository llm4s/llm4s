package org.llm4s.model

import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result

object ModelRegistryTestSupport {
  def defaultServiceResult(): Result[ModelRegistryService] =
    ModelRegistryService.fromConfig(ModelRegistryConfig.default)

  def defaultService(): ModelRegistryService =
    defaultServiceResult().toOption.get

  /** A chat model listed as `id`, at these prices per token. */
  def priced(id: String, provider: String, input: Double, output: Double): ModelMetadata =
    ModelMetadata(
      modelId = ModelName(id),
      provider = ProviderId(provider),
      pricing = ModelPricing(inputCostPerToken = Some(input), outputCostPerToken = Some(output))
    )

  /**
   * The chat models the registry lists, with prices, as `provider/model`: each by the name that follows the provider,
   * with what `usage` costs at the prices of that entry. `usage` has no cached or reasoning tokens.
   */
  def pricedModels(provider: String, usage: TokenUsage)(using
    registry: ModelRegistryService
  ): Seq[(ModelName, BigDecimal)] =
    for {
      mode  <- Seq(ModelMode.Chat, ModelMode.Responses)
      entry <- registry.listByMode(mode).toOption.toSeq.flatten
      id = entry.modelId.asString if id.startsWith(s"$provider/")
      input  <- entry.pricing.inputCostPerToken
      output <- entry.pricing.outputCostPerToken
    } yield ModelName(id.drop(provider.length + 1)) ->
      (BigDecimal.decimal(input) * usage.promptTokens + BigDecimal.decimal(output) * usage.completionTokens)
}
