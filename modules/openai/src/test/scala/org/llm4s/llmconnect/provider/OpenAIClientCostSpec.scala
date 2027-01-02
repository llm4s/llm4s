package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.{ AzureConfig, OpenAIConfig }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer.{ openAICompletion, sendJsonResponse, withServer }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A completion's `estimatedCost` is at the price of the service that was called. The model registry lists OpenAI's
 * models by their bare id and Azure's as `azure/model`, at prices that differ for some, so an Azure deployment priced
 * by its model id alone costs what OpenAI charges, or nothing.
 */
final class OpenAIClientCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:
  import OpenAISdkFixtures.{ chunk, completion, stream, transport }

  private val hello = Conversation(Seq(UserMessage("hello")))
  private val usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)

  // replies that report `usage`, as the SDK reads them
  private val sdk = transport(
    complete = _ => completion(openAICompletion("ok")),
    streaming = _ =>
      stream(
        chunk("""{"id":"c","created":0,"model":"m","choices":[{"index":0,"delta":{"content":"ok"}}]}"""),
        chunk("""{"id":"c","created":0,"model":"m","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""),
        chunk(
          """{"id":"c","created":0,"model":"m","choices":[],
            |"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""".stripMargin
        )
      )
  )

  private def azureConfig(model: ModelName, endpoint: String = "https://r.openai.azure.com"): AzureConfig =
    AzureConfig(BaseUrl(endpoint), Secret("azure-key"), model)

  private def azure(model: ModelName)(using ModelRegistryService): LLMClient =
    OpenAIClient.forTest(model.asString, sdk, azureConfig(model), provider = AzureProvider.id)

  private def openAI(model: ModelName)(using ModelRegistryService): LLMClient =
    OpenAIClient.forTest(model.asString, sdk, OpenAIConfig(Secret("sk-test"), model))

  /** The cost on a completion, and on a streamed one. */
  private def costs(client: LLMClient): Seq[Option[BigDecimal]] =
    Seq(
      client.complete(hello, CompletionOptions()).value.estimatedCost,
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
    )

  "a call to Azure" should "cost what the registry lists for each of the Azure models it prices" in {
    given ModelRegistryService = ModelRegistryTestSupport.defaultService()
    // `azure/eu/gpt-4o` is a region's price, not a deployment's name
    val models =
      ModelRegistryTestSupport.pricedModels("azure", usage).filterNot((model, _) => model.asString.contains("/"))
    models should not be empty
    forEvery(models)((model, cost) => costs(azure(model)) shouldBe Seq(Some(cost), Some(cost)))
  }

  it should "cost Azure's price, and a call to OpenAI its own, for a model they charge differently for" in {
    import ModelRegistryTestSupport.priced
    given ModelRegistryService = ModelRegistryService.fromModels(
      Seq(
        priced("gpt-sol", "openai", input = 0.000005, output = 0.00003),
        priced("azure/gpt-sol", "azure", input = 0.000004, output = 0.00002)
      )
    )
    val atAzure  = Some(BigDecimal("0.00014"))
    val atOpenAI = Some(BigDecimal("0.0002"))
    costs(azure(ModelName("gpt-sol"))) shouldBe Seq(atAzure, atAzure)
    costs(openAI(ModelName("gpt-sol"))) shouldBe Seq(atOpenAI, atOpenAI)
  }

  it should "cost OpenAI's price for a model the registry does not list for Azure" in {
    given ModelRegistryService =
      ModelRegistryService.fromModels(Seq(ModelRegistryTestSupport.priced("gpt-new", "openai", 0.000005, 0.00003)))
    costs(azure(ModelName("gpt-new"))) shouldBe Seq.fill(2)(Some(BigDecimal("0.0002")))
  }

  it should "be priced so on the client that LLMConnect builds" in {
    given ModelRegistryService =
      ModelRegistryService.fromModels(Seq(ModelRegistryTestSupport.priced("azure/gpt-sol", "azure", 0.000004, 0.00002)))
    withServer("/")(sendJsonResponse(_, 200, openAICompletion("ok"))) { url =>
      val client = OpenAIClient.azure(azureConfig(ModelName("gpt-sol"), url)).value
      client.complete(hello, CompletionOptions()).value.estimatedCost shouldBe Some(BigDecimal("0.00014"))
      client.close()
    }
  }
