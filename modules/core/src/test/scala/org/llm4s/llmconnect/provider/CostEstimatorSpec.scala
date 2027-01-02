package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.llmconnect.model.{ Completion, TokenUsage }
import org.llm4s.model.{
  ModelCapabilities,
  ModelMetadata,
  ModelMode,
  ModelPricing,
  ModelRegistryService,
  ModelRegistryTestSupport
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import java.time.Instant

class CostEstimatorSpec extends AnyFlatSpec with Matchers {

  behavior.of("CostEstimator")

  private def assertBigDecimalClose(actual: BigDecimal, expected: BigDecimal, tolerance: BigDecimal): Unit =
    (actual - expected).abs should be <= tolerance

  val sampleUsage = TokenUsage(
    promptTokens = 100,
    completionTokens = 50,
    totalTokens = 150
  )

  val sampleUsageWithThinking = TokenUsage(
    promptTokens = 100,
    completionTokens = 50,
    totalTokens = 200,
    thinkingTokens = Some(50)
  )

  val pricedMetadata = ModelMetadata(
    modelId = ModelName("test-model"),
    provider = ProviderId("test-provider"),
    mode = ModelMode.Chat,
    maxInputTokens = Some(4096),
    maxOutputTokens = Some(4096),
    capabilities = ModelCapabilities(),
    pricing = ModelPricing(
      inputCostPerToken = Some(0.00001),
      outputCostPerToken = Some(0.00002)
    ),
    deprecationDate = None
  )

  val unpricedMetadata = ModelMetadata(
    modelId = ModelName("local-model"),
    provider = ProviderId("ollama"),
    mode = ModelMode.Chat,
    maxInputTokens = Some(4096),
    maxOutputTokens = Some(4096),
    capabilities = ModelCapabilities(),
    pricing = ModelPricing(),
    deprecationDate = None
  )

  it should "estimate cost from metadata with standard usage" in {
    val cost = CostEstimator.estimateFromMetadata(Some(pricedMetadata), sampleUsage)

    cost shouldBe defined
    // 100 * 0.00001 + 50 * 0.00002 = 0.001 + 0.001 = 0.002
    cost.get.toDouble shouldBe 0.002 +- 0.0001
  }

  it should "estimate cost from metadata with thinking tokens" in {
    val cost = CostEstimator.estimateFromMetadata(Some(pricedMetadata), sampleUsageWithThinking)

    cost shouldBe defined
    // 100 * 0.00001 + (50 + 50) * 0.00002 = 0.001 + 0.002 = 0.003
    cost.get.toDouble shouldBe 0.003 +- 0.0001
  }

  // #2807: a cost is a BigDecimal, so a micro-cost is exact and a sum of them does not drift as a Double's does
  it should "estimate exactly, where the same sum in Double is not exact" in {
    val usage = TokenUsage(promptTokens = 3, completionTokens = 0, totalTokens = 3)

    val priced = pricedMetadata.withPricing(ModelPricing(inputCostPerToken = Some(0.1), outputCostPerToken = Some(0.0)))
    CostEstimator.estimateFromMetadata(Some(priced), usage) shouldBe Some(BigDecimal("0.3"))
    (3 * 0.1) should not be 0.3 // the Double the estimator used to return
  }

  it should "return None when metadata is missing" in {
    val cost = CostEstimator.estimateFromMetadata(None, sampleUsage)
    cost shouldBe None
  }

  it should "return None when pricing is unavailable" in {
    val cost = CostEstimator.estimateFromMetadata(Some(unpricedMetadata), sampleUsage)
    cost shouldBe None
  }

  it should "price a zero cache count as no cache use, needing no cache price (#3130)" in {
    val usage = TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 150)
      .withCachedTokens(0)
      .withCacheCreationTokens(0)
    CostEstimator.estimateFromMetadata(Some(pricedMetadata), usage) shouldBe
      CostEstimator.estimateFromMetadata(
        Some(pricedMetadata),
        TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 150)
      )
    CostEstimator.estimateFromMetadata(Some(pricedMetadata), usage) shouldBe defined
  }

  it should "preserve legacy behavior when cache breakdown is absent" in {
    val pricing = ModelPricing(
      inputCostPerToken = Some(0.01),
      outputCostPerToken = Some(0.02),
      cacheReadInputTokenCost = Some(0.005),
      cacheCreationInputTokenCost = Some(0.007)
    )

    val metadata = ModelMetadata(
      modelId = ModelName("test-model"),
      provider = ProviderId("test-provider"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricing,
      deprecationDate = None
    )

    val usage = TokenUsage(
      promptTokens = 100,
      completionTokens = 50,
      totalTokens = 150
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadata), usage)
    cost shouldBe defined

    val expected = BigDecimal(100) * BigDecimal("0.01") + BigDecimal(50) * BigDecimal("0.02")
    assertBigDecimalClose(cost.get, expected, tolerance = BigDecimal("0.000000001"))
  }

  it should "price cache read tokens separately" in {
    val pricing = ModelPricing(
      inputCostPerToken = Some(0.01),
      outputCostPerToken = Some(0.02),
      cacheReadInputTokenCost = Some(0.005),
      cacheCreationInputTokenCost = Some(0.007)
    )

    val metadata = ModelMetadata(
      modelId = ModelName("test-model"),
      provider = ProviderId("test-provider"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricing,
      deprecationDate = None
    )

    val usage = TokenUsage(
      promptTokens = 100,
      completionTokens = 50,
      totalTokens = 150,
      cachedTokens = Some(30)
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadata), usage)
    cost shouldBe defined

    val expected =
      BigDecimal(70) * BigDecimal("0.01") +
        BigDecimal(30) * BigDecimal("0.005") +
        BigDecimal(50) * BigDecimal("0.02")

    assertBigDecimalClose(cost.get, expected, tolerance = BigDecimal("0.000000001"))
  }

  it should "price cache creation tokens separately" in {
    val pricing = ModelPricing(
      inputCostPerToken = Some(0.01),
      outputCostPerToken = Some(0.02),
      cacheReadInputTokenCost = Some(0.005),
      cacheCreationInputTokenCost = Some(0.007)
    )

    val metadata = ModelMetadata(
      modelId = ModelName("test-model"),
      provider = ProviderId("test-provider"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricing,
      deprecationDate = None
    )

    val usage = TokenUsage(
      promptTokens = 100,
      completionTokens = 50,
      totalTokens = 150,
      cacheCreationTokens = Some(20)
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadata), usage)
    cost shouldBe defined

    val expected =
      BigDecimal(80) * BigDecimal("0.01") +
        BigDecimal(20) * BigDecimal("0.007") +
        BigDecimal(50) * BigDecimal("0.02")

    assertBigDecimalClose(cost.get, expected, tolerance = BigDecimal("0.000000001"))
  }

  it should "price cache read and cache creation tokens separately when both are present" in {
    val pricing = ModelPricing(
      inputCostPerToken = Some(0.01),
      outputCostPerToken = Some(0.02),
      cacheReadInputTokenCost = Some(0.005),
      cacheCreationInputTokenCost = Some(0.007)
    )

    val metadata = ModelMetadata(
      modelId = ModelName("test-model"),
      provider = ProviderId("test-provider"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricing,
      deprecationDate = None
    )

    val usage = TokenUsage(
      promptTokens = 100,
      completionTokens = 50,
      totalTokens = 150,
      cachedTokens = Some(20),
      cacheCreationTokens = Some(10)
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadata), usage)
    cost shouldBe defined

    val expected =
      BigDecimal(70) * BigDecimal("0.01") +
        BigDecimal(20) * BigDecimal("0.005") +
        BigDecimal(10) * BigDecimal("0.007") +
        BigDecimal(50) * BigDecimal("0.02")

    assertBigDecimalClose(cost.get, expected, tolerance = BigDecimal("0.000000001"))
  }

  it should "clamp normal input tokens to zero when cache token totals exceed prompt tokens" in {
    val pricing = ModelPricing(
      inputCostPerToken = Some(0.01),
      outputCostPerToken = Some(0.02),
      cacheReadInputTokenCost = Some(0.005),
      cacheCreationInputTokenCost = Some(0.007)
    )

    val metadata = ModelMetadata(
      modelId = ModelName("test-model"),
      provider = ProviderId("test-provider"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricing,
      deprecationDate = None
    )

    val usage = TokenUsage(
      promptTokens = 50,
      completionTokens = 50,
      totalTokens = 100,
      cachedTokens = Some(40),
      cacheCreationTokens = Some(30)
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadata), usage)
    cost shouldBe defined

    val expected =
      BigDecimal(0) * BigDecimal("0.01") +
        BigDecimal(40) * BigDecimal("0.005") +
        BigDecimal(30) * BigDecimal("0.007") +
        BigDecimal(50) * BigDecimal("0.02")

    assertBigDecimalClose(cost.get, expected, tolerance = BigDecimal("0.000000001"))
  }

  it should "bill reasoning tokens separately without double counting" in {

    val pricingWithReasoning = ModelPricing(
      inputCostPerToken = Some(0.000001),
      outputCostPerToken = Some(0.000002),
      outputCostPerReasoningToken = Some(0.000004)
    )

    val metadataWithReasoning = ModelMetadata(
      modelId = ModelName("reasoning-model"),
      provider = ProviderId("test"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = pricingWithReasoning,
      deprecationDate = None
    )

    // completionTokens never includes thinkingTokens: 300 answer tokens, 200 thinking
    val usage = TokenUsage(
      promptTokens = 1000,
      completionTokens = 300,
      totalTokens = 1500,
      thinkingTokens = Some(200)
    )

    val cost = CostEstimator.estimateFromMetadata(Some(metadataWithReasoning), usage)

    cost shouldBe defined

    // Expected:
    // input = 1000 * 0.000001 = 0.001
    // normalOutput = 300 * 0.000002 = 0.0006
    // reasoningOutput = 200 * 0.000004 = 0.0008
    // total = 0.0024

    cost.get.toDouble shouldBe 0.0024 +- 1e-9
  }

  it should "preserve precision of micro-cost values" in {
    val precisePricing = ModelMetadata(
      modelId = ModelName("precise-model"),
      provider = ProviderId("test"),
      mode = ModelMode.Chat,
      maxInputTokens = Some(4096),
      maxOutputTokens = Some(4096),
      capabilities = ModelCapabilities(),
      pricing = ModelPricing(
        inputCostPerToken = Some(0.000001),
        outputCostPerToken = Some(0.000002)
      ),
      deprecationDate = None
    )

    val usage = TokenUsage(10, 5, 15)
    val cost  = CostEstimator.estimateFromMetadata(Some(precisePricing), usage)

    cost shouldBe defined
    // 10 * 0.000001 + 5 * 0.000002 = 0.00001 + 0.00001 = 0.00002
    cost.get.toDouble shouldBe 0.00002 +- 0.000001
  }

  it should "handle zero tokens" in {
    val usage = TokenUsage(0, 0, 0)
    val cost  = CostEstimator.estimateFromMetadata(Some(pricedMetadata), usage)

    cost shouldBe defined
    cost.get shouldBe 0.0
  }

  it should "handle large token counts" in {
    val largeUsage = TokenUsage(100000, 50000, 150000)
    val cost       = CostEstimator.estimateFromMetadata(Some(pricedMetadata), largeUsage)

    cost shouldBe defined
    // 100000 * 0.00001 + 50000 * 0.00002 = 1.0 + 1.0 = 2.0
    cost.get.toDouble shouldBe 2.0 +- 0.01
  }

  behavior.of("CostEstimator for a provider's model")

  // listed as the bundled registry lists models: under the provider only, by the bare id only, or both ways
  private def listedBothWays: ModelRegistryService = {
    import ModelRegistryTestSupport.priced
    ModelRegistryService.fromModels(
      Seq(
        priced("mistral/mistral-large", "mistral", input = 0.0000005, output = 0.0000015),
        priced("gpt-sol", "openai", input = 0.000005, output = 0.00003),
        priced("azure/gpt-sol", "azure", input = 0.000004, output = 0.00002),
        priced("ollama/llama", "ollama", input = 0, output = 0),
        unpricedMetadata.withModelId(ModelName("xai/grok")).withProvider(ProviderId("xai"))
      )
    )
  }

  private def cost(provider: String, model: String): Option[BigDecimal] = {
    given ModelRegistryService = listedBothWays
    CostEstimator.estimate(ProviderId(provider), ModelName(model), sampleUsage)
  }

  it should "find the price of a model listed only under its provider, which its bare id does not" in {
    cost("mistral", "mistral-large") shouldBe Some(BigDecimal("0.000125"))
    CostEstimator.estimate(ModelName("mistral-large"), sampleUsage)(using listedBothWays) shouldBe None
  }

  it should "use the price of the provider it is given when two providers list the model" in {
    cost("azure", "gpt-sol") shouldBe Some(BigDecimal("0.0014"))
    cost("openai", "gpt-sol") shouldBe Some(BigDecimal("0.002"))
  }

  it should "use the bare id's price for a provider with no entry of its own" in {
    cost("requesty", "gpt-sol") shouldBe Some(BigDecimal("0.002"))
  }

  it should "cost nothing for a free model, rather than being unknown" in {
    cost("ollama", "llama") shouldBe Some(BigDecimal(0))
  }

  it should "return None for a model the registry does not list or has no price for, whoever else has one" in {
    cost("mistral", "no-such-model") shouldBe None
    cost("xai", "grok") shouldBe None
    cost("openai", "mistral-large") shouldBe None
  }

  behavior.of("Completion with estimatedCost")

  it should "create Completion with estimated cost" in {
    val completion = Completion(
      id = "test-id",
      created = Instant.now(),
      model = ModelName("test-model"),
      message = org.llm4s.llmconnect.model.AssistantMessage("test content"),
      usage = Some(sampleUsage),
      estimatedCost = Some(0.002)
    )

    completion.estimatedCost shouldBe defined
    completion.estimatedCost.get shouldBe 0.002
  }

  it should "create Completion without estimated cost (backward compatibility)" in {
    val completion = Completion(
      id = "test-id",
      created = Instant.now(),
      model = ModelName("test-model"),
      message = org.llm4s.llmconnect.model.AssistantMessage("test content"),
      usage = Some(sampleUsage)
    )

    completion.estimatedCost shouldBe None
  }

  it should "handle None for estimatedCost by default" in {
    val completion = Completion(
      id = "test-id",
      created = Instant.now(),
      model = ModelName("test-model"),
      message = org.llm4s.llmconnect.model.AssistantMessage("test content")
    )

    completion.estimatedCost shouldBe None
  }
}
