package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.model.{ CompletionOptions, RequestAdjustment }
import org.llm4s.model.ModelCapabilities
import org.llm4s.types.Result

/**
 * Maps `CompletionOptions.thinking` and `reasoning` onto Anthropic's `thinking` and `output_config.effort`
 * (RFC 0008), from the model's registry capabilities. The rules are core's `ClaudeThinking`, which `llm4s-bedrock`
 * applies to Claude on Converse too (#3129); this object keeps the types `AnthropicClient` plans with.
 */
private[provider] object AnthropicThinking {

  /** What goes in the request's `thinking`. */
  enum Mode {
    case Disabled, Adaptive
    case Enabled(budgetTokens: Int)
  }

  /** The request's `thinking` and `output_config.effort`, and what was not sent as asked. */
  final case class Plan(thinking: Option[Mode], effort: Option[String], adjustments: List[RequestAdjustment]) {

    /** Whether the request asks the model to think, so that it must not set a temperature. */
    def thinks: Boolean = thinking.exists(_ != Mode.Disabled)
  }

  /** The smallest `budget_tokens` Anthropic takes. */
  val MinBudget: Int = ClaudeThinking.MinBudget

  /**
   * `plan`, or a `ValidationError` when it thinks within a budget that is not below `maxTokens`: with `maxTokens` of
   * 1024 or less no budget is, and Anthropic answers 400.
   */
  def belowMaxTokens(plan: Plan, maxTokens: Int): Result[Plan] =
    ClaudeThinking.belowMaxTokens(toClaude(plan), maxTokens).map(_ => plan)

  def plan(model: String, options: CompletionOptions, maxTokens: Int, caps: Option[ModelCapabilities]): Plan =
    fromClaude(ClaudeThinking.plan(model, options, maxTokens, caps))

  private def toClaude(plan: Plan): ClaudeThinking.Plan =
    ClaudeThinking.Plan(
      plan.thinking.map {
        case Mode.Disabled        => ClaudeThinking.Mode.Disabled
        case Mode.Adaptive        => ClaudeThinking.Mode.Adaptive
        case Mode.Enabled(budget) => ClaudeThinking.Mode.Enabled(budget)
      },
      plan.effort,
      plan.adjustments
    )

  private def fromClaude(plan: ClaudeThinking.Plan): Plan =
    Plan(
      plan.thinking.map {
        case ClaudeThinking.Mode.Disabled        => Mode.Disabled
        case ClaudeThinking.Mode.Adaptive        => Mode.Adaptive
        case ClaudeThinking.Mode.Enabled(budget) => Mode.Enabled(budget)
      },
      plan.effort,
      plan.adjustments
    )
}
