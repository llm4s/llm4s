package org.llm4s.llmconnect.model

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable

import upickle.default.{ ReadWriter => RW, macroRW, readwriter }

/**
 * Accumulates token and cost statistics for a single model across one or more requests.
 *
 * `totalCost` is stored as [[BigDecimal]] to avoid floating-point accumulation drift
 * that would occur when summing many `Double` values; a [[Completion]]'s cost is a
 * `BigDecimal` too, so nothing is converted on the way in.
 *
 * @param requestCount   number of API calls attributed to this model
 * @param inputTokens    cumulative prompt tokens sent to the model
 * @param outputTokens   cumulative output tokens received from the model, thinking included: each
 *                       request's `TokenUsage.totalOutputTokens`, what the provider billed as output
 * @param thinkingTokens cumulative thinking/reasoning tokens, the part of `outputTokens` that was
 *                       thinking; zero where the provider reports none
 * @param totalCost      cumulative estimated cost in USD; `BigDecimal(0)` when cost data is unavailable
 * @param cachedTokens   cumulative input tokens served from the provider's prompt cache (cache reads), a part of
 *                       `inputTokens`; zero where the provider reports none
 * @param cacheCreationTokens cumulative input tokens written into the provider's prompt cache, a part of
 *                       `inputTokens`; zero where the provider reports none
 *
 * Build one with [[ModelUsage.apply]] and change it with the `with*` setters; the constructor and `copy` are
 * private, so a new field never breaks callers. The constructor keeps its defaults because the JSON codec fills a
 * missing key from them.
 */
@Stable
final case class ModelUsage private (
  requestCount: Long = 0L,
  inputTokens: Long = 0L,
  outputTokens: Long = 0L,
  thinkingTokens: Long = 0L,
  totalCost: BigDecimal = BigDecimal(0),
  cachedTokens: Long = 0L,
  cacheCreationTokens: Long = 0L
) {

  /** Sets the number of API calls attributed to this model. */
  def withRequestCount(requestCount: Long): ModelUsage = copy(requestCount = requestCount)

  /** Sets the cumulative prompt tokens. */
  def withInputTokens(inputTokens: Long): ModelUsage = copy(inputTokens = inputTokens)

  /** Sets the cumulative output tokens, thinking included. */
  def withOutputTokens(outputTokens: Long): ModelUsage = copy(outputTokens = outputTokens)

  /** Sets the cumulative thinking tokens, the part of `outputTokens` that was thinking. */
  def withThinkingTokens(thinkingTokens: Long): ModelUsage = copy(thinkingTokens = thinkingTokens)

  /** Sets the cumulative estimated cost in USD. */
  def withTotalCost(totalCost: BigDecimal): ModelUsage = copy(totalCost = totalCost)

  /** Sets the cumulative input tokens served from the provider's prompt cache. */
  def withCachedTokens(cachedTokens: Long): ModelUsage = copy(cachedTokens = cachedTokens)

  /** Sets the cumulative input tokens written into the provider's prompt cache. */
  def withCacheCreationTokens(cacheCreationTokens: Long): ModelUsage = copy(cacheCreationTokens = cacheCreationTokens)

  /**
   * Returns a new [[ModelUsage]] with `usage` and `cost` folded in.
   *
   * @param usage token-usage record from a [[org.llm4s.llmconnect.model.Completion]]
   * @param cost  optional estimated cost in USD; treated as zero when absent
   */
  def add(usage: TokenUsage, cost: Option[BigDecimal]): ModelUsage = {
    val thinking  = usage.thinkingTokens.getOrElse(0)
    val costValue = cost.getOrElse(BigDecimal(0))
    copy(
      requestCount = requestCount + 1L,
      inputTokens = inputTokens + usage.promptTokens.toLong,
      outputTokens = outputTokens + usage.totalOutputTokens.toLong, // thinking included
      thinkingTokens = thinkingTokens + thinking.toLong,
      totalCost = totalCost + costValue,
      cachedTokens = cachedTokens + usage.cachedTokens.getOrElse(0).toLong,
      cacheCreationTokens = cacheCreationTokens + usage.cacheCreationTokens.getOrElse(0).toLong
    )
  }

  /**
   * Combines two [[ModelUsage]] records by summing every field.
   *
   * Useful when aggregating per-model statistics from parallel agent runs or
   * multi-step pipelines where each step produces its own [[ModelUsage]].
   */
  def merge(other: ModelUsage): ModelUsage =
    ModelUsage(
      requestCount = requestCount + other.requestCount,
      inputTokens = inputTokens + other.inputTokens,
      outputTokens = outputTokens + other.outputTokens,
      thinkingTokens = thinkingTokens + other.thinkingTokens,
      totalCost = totalCost + other.totalCost,
      cachedTokens = cachedTokens + other.cachedTokens,
      cacheCreationTokens = cacheCreationTokens + other.cacheCreationTokens
    )

  def averageCostPerRequest: BigDecimal =
    if (requestCount == 0) BigDecimal(0)
    else totalCost / BigDecimal(requestCount)
}

object ModelUsage {

  /**
   * Creates a [[ModelUsage]]; every field defaults to zero.
   *
   * @param requestCount   number of API calls attributed to this model
   * @param inputTokens    cumulative prompt tokens
   * @param outputTokens   cumulative output tokens, thinking included
   * @param thinkingTokens cumulative thinking tokens, the part of `outputTokens` that was thinking
   * @param totalCost      cumulative estimated cost in USD
   * @param cachedTokens   cumulative input tokens served from the provider's prompt cache
   * @param cacheCreationTokens cumulative input tokens written into the provider's prompt cache
   */
  def apply(
    requestCount: Long = 0L,
    inputTokens: Long = 0L,
    outputTokens: Long = 0L,
    thinkingTokens: Long = 0L,
    totalCost: BigDecimal = BigDecimal(0),
    cachedTokens: Long = 0L,
    cacheCreationTokens: Long = 0L
  ): ModelUsage =
    new ModelUsage(
      requestCount,
      inputTokens,
      outputTokens,
      thinkingTokens,
      totalCost,
      cachedTokens,
      cacheCreationTokens
    )

  implicit val rw: RW[ModelUsage] = macroRW
}

/**
 * Aggregates token and cost statistics across all models used in an agent run.
 *
 * The top-level fields (`requestCount`, `inputTokens`, etc.) are roll-ups across
 * every model.  The `byModel` map breaks the same figures down per model name
 * (e.g. `"claude-sonnet-4-5-latest"`, `"gpt-4o"`), allowing cost attribution
 * per provider in multi-model pipelines.
 *
 * `totalCost` uses [[BigDecimal]] rather than `Double` to keep cumulative sums
 * deterministic regardless of the number of requests.
 *
 * `AgentResult.usage` (`llm4s-agent`) carries one for its thread; `CostTracker`
 * (`llm4s-observability`) builds one from recorded metrics. It lives here, beside
 * [[TokenUsage]], so that neither needs the other (#1242).
 *
 * @param requestCount   total API calls across all models
 * @param inputTokens    total prompt tokens sent across all models
 * @param outputTokens   total output tokens received across all models, thinking included (each request's
 *                       `TokenUsage.totalOutputTokens`)
 * @param thinkingTokens total thinking/reasoning tokens, the part of `outputTokens` that was thinking; zero
 *                       where no provider reports any
 * @param totalCost      total estimated cost in USD; `BigDecimal(0)` when unavailable
 * @param byModel        per-model breakdown; keyed by the model identifier
 * @param cachedTokens   total input tokens served from a provider's prompt cache (cache reads), a part of
 *                       `inputTokens`; zero where no provider reports any
 * @param cacheCreationTokens total input tokens written into a provider's prompt cache, a part of `inputTokens`;
 *                       zero where no provider reports any
 *
 * Build one with [[UsageSummary.apply]] and change it with the `with*` setters; the constructor and `copy` are
 * private, so a new field never breaks callers. The constructor keeps its defaults because the JSON codec fills a
 * missing key from them.
 *
 * @see [[ModelUsage]] for the per-model record type
 */
@Stable
final case class UsageSummary private (
  requestCount: Long = 0L,
  inputTokens: Long = 0L,
  outputTokens: Long = 0L,
  thinkingTokens: Long = 0L,
  totalCost: BigDecimal = BigDecimal(0),
  byModel: Map[ModelName, ModelUsage] = Map.empty[ModelName, ModelUsage],
  cachedTokens: Long = 0L,
  cacheCreationTokens: Long = 0L
) {

  /** Sets the total API calls across all models. */
  def withRequestCount(requestCount: Long): UsageSummary = copy(requestCount = requestCount)

  /** Sets the total prompt tokens across all models. */
  def withInputTokens(inputTokens: Long): UsageSummary = copy(inputTokens = inputTokens)

  /** Sets the total completion tokens across all models. */
  def withOutputTokens(outputTokens: Long): UsageSummary = copy(outputTokens = outputTokens)

  /** Sets the total extended-thinking tokens across all models. */
  def withThinkingTokens(thinkingTokens: Long): UsageSummary = copy(thinkingTokens = thinkingTokens)

  /** Sets the total estimated cost in USD. */
  def withTotalCost(totalCost: BigDecimal): UsageSummary = copy(totalCost = totalCost)

  /** Sets the per-model breakdown, keyed by model identifier. */
  def withByModel(byModel: Map[ModelName, ModelUsage]): UsageSummary = copy(byModel = byModel)

  /** Sets the total input tokens served from a provider's prompt cache. */
  def withCachedTokens(cachedTokens: Long): UsageSummary = copy(cachedTokens = cachedTokens)

  /** Sets the total input tokens written into a provider's prompt cache. */
  def withCacheCreationTokens(cacheCreationTokens: Long): UsageSummary =
    copy(cacheCreationTokens = cacheCreationTokens)

  /**
   * Returns a new [[UsageSummary]] with the given usage record folded in.
   *
   * Creates a new [[ModelUsage]] entry for `model` if one does not yet exist.
   *
   * @param model model identifier string (e.g. `"gpt-4o"`)
   * @param usage token-usage record from a [[org.llm4s.llmconnect.model.Completion]]
   * @param cost  optional estimated cost in USD; treated as zero when absent
   */
  def add(model: ModelName, usage: TokenUsage, cost: Option[BigDecimal]): UsageSummary = {
    val thinking = usage.thinkingTokens.getOrElse(0)

    val costValue = cost.getOrElse(BigDecimal(0))

    val updatedModelUsage =
      byModel.getOrElse(model, ModelUsage()).add(usage, cost)

    copy(
      requestCount = requestCount + 1L,
      inputTokens = inputTokens + usage.promptTokens.toLong,
      outputTokens = outputTokens + usage.totalOutputTokens.toLong, // thinking included
      thinkingTokens = thinkingTokens + thinking.toLong,
      totalCost = totalCost + costValue,
      byModel = byModel.updated(model, updatedModelUsage),
      cachedTokens = cachedTokens + usage.cachedTokens.getOrElse(0).toLong,
      cacheCreationTokens = cacheCreationTokens + usage.cacheCreationTokens.getOrElse(0).toLong
    )
  }

  /**
   * Combines two [[UsageSummary]] records by summing every field and merging
   * the per-model maps.
   *
   * Use this when aggregating results from parallel sub-agents or separate
   * pipeline stages into a single top-level summary.
   */
  def merge(other: UsageSummary): UsageSummary = {
    val mergedByModel = other.byModel.foldLeft(byModel) { case (acc, (model, usage)) =>
      val merged = acc.getOrElse(model, ModelUsage()).merge(usage)
      acc.updated(model, merged)
    }

    UsageSummary(
      requestCount = requestCount + other.requestCount,
      inputTokens = inputTokens + other.inputTokens,
      outputTokens = outputTokens + other.outputTokens,
      thinkingTokens = thinkingTokens + other.thinkingTokens,
      totalCost = totalCost + other.totalCost,
      byModel = mergedByModel,
      cachedTokens = cachedTokens + other.cachedTokens,
      cacheCreationTokens = cacheCreationTokens + other.cacheCreationTokens
    )
  }

  /** Average cost per request (USD). */
  def averageCostPerRequest: BigDecimal =
    if (requestCount == 0) BigDecimal(0)
    else totalCost / BigDecimal(requestCount)

  /** Average input tokens per request. */
  def averageInputTokensPerRequest: BigDecimal =
    if (requestCount == 0) BigDecimal(0)
    else BigDecimal(inputTokens) / BigDecimal(requestCount)

  /** Average output tokens per request. */
  def averageOutputTokensPerRequest: BigDecimal =
    if (requestCount == 0) BigDecimal(0)
    else BigDecimal(outputTokens) / BigDecimal(requestCount)

  /** Cost per 1K total tokens (input + output). */
  def costPer1KTokens: BigDecimal = {
    val totalTokens = inputTokens + outputTokens
    if (totalTokens == 0) BigDecimal(0)
    else (totalCost / BigDecimal(totalTokens)) * BigDecimal(1000)
  }

  /**
   * Human-readable summary string for logging/CLI usage.
   *
   * Reports request count, input tokens, cached input tokens, cache write tokens, output tokens, thinking tokens, total
   * cost (USD), average cost per request, and cost per 1K tokens.
   */
  def formattedSummary: String = {
    val avgCost =
      averageCostPerRequest.setScale(6, BigDecimal.RoundingMode.HALF_UP)
    val cost1k =
      costPer1KTokens.setScale(6, BigDecimal.RoundingMode.HALF_UP)
    val totalCostFmt =
      totalCost.setScale(6, BigDecimal.RoundingMode.HALF_UP)

    s"""Requests: $requestCount
     |Input tokens: $inputTokens
     |Cached input tokens: $cachedTokens
     |Cache write tokens: $cacheCreationTokens
     |Output tokens: $outputTokens
     |Thinking tokens: $thinkingTokens
     |Total cost (USD): $$${totalCostFmt}
     |Average cost/request: $$${avgCost}
     |Cost per 1K tokens: $$${cost1k}
     |""".stripMargin
  }
}

object UsageSummary {

  /**
   * Creates a [[UsageSummary]]; every field defaults to zero or empty.
   *
   * @param requestCount   total API calls across all models
   * @param inputTokens    total prompt tokens across all models
   * @param outputTokens   total completion tokens across all models
   * @param thinkingTokens total extended-thinking tokens
   * @param totalCost      total estimated cost in USD
   * @param byModel        per-model breakdown, keyed by model identifier
   * @param cachedTokens   total input tokens served from a provider's prompt cache
   * @param cacheCreationTokens total input tokens written into a provider's prompt cache
   */
  def apply(
    requestCount: Long = 0L,
    inputTokens: Long = 0L,
    outputTokens: Long = 0L,
    thinkingTokens: Long = 0L,
    totalCost: BigDecimal = BigDecimal(0),
    byModel: Map[ModelName, ModelUsage] = Map.empty[ModelName, ModelUsage],
    cachedTokens: Long = 0L,
    cacheCreationTokens: Long = 0L
  ): UsageSummary =
    new UsageSummary(
      requestCount,
      inputTokens,
      outputTokens,
      thinkingTokens,
      totalCost,
      byModel,
      cachedTokens,
      cacheCreationTokens
    )

  /**
   * `totalCost`'s codec: written as a string, read from a string or a number. Private, so a wildcard import of
   * `UsageSummary._` does not pick up a `ReadWriter[BigDecimal]` (#2356); [[rw]] still uses it.
   */
  implicit private val bigDecimalRw: RW[BigDecimal] = readwriter[ujson.Value].bimap[BigDecimal](
    bd => ujson.Str(bd.toString),
    {
      case ujson.Num(n) => BigDecimal.decimal(n)
      case ujson.Str(s) => BigDecimal(s)
      case _            => BigDecimal(0)
    }
  )

  implicit val rw: RW[UsageSummary] = macroRW
}
