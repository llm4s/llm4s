package org.llm4s.llmconnect.provider

import org.llm4s.http.{ HttpBody, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.*
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer.{ openAICompletion, openAISseBody }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A completion's `estimatedCost` is at the price of the provider that was called. The model registry lists most models
 * only under their provider, as `mistral/mistral-large-latest`, and some under two providers at different prices, so
 * the model id alone finds no price, or another provider's.
 */
final class OpenAICompatibleCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private val hello  = Conversation(Seq(UserMessage("hello")))
  private val apiKey = Secret("test-key")

  // what LocalProviderTestServer's replies report
  private val usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)

  /** Answers a request for a stream with events, and any other with one JSON reply. */
  private object Http extends Llm4sHttpClient:
    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      val streamed = request.body match
        case HttpBody.Text(text) => ujson.read(text).obj.get("stream").exists(_.bool)
        case _                   => false
      Right(HttpResponse(200, if streamed then openAISseBody(Seq("ok")) else openAICompletion("ok")).toStreaming)

  /** The cost on a completion, and on a streamed one. */
  private def costs(client: LLMClient): Seq[Option[BigDecimal]] =
    Seq(
      client.complete(hello, CompletionOptions()).value.estimatedCost,
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
    )

  private val clients: Seq[(String, ModelName => LLMClient)] = Seq(
    "mistral"    -> (model => new MistralClient(MistralConfig(apiKey, model), httpClient = Http)),
    "xai"        -> (model => new XaiClient(XaiConfig(apiKey, model), httpClient = Http)),
    "zai"        -> (model => new ZaiClient(ZaiConfig(apiKey, model), httpClient = Http)),
    "deepseek"   -> (model => new DeepSeekClient(DeepSeekConfig(apiKey, model), httpClient = Http)),
    "openrouter" -> (model => new OpenRouterClient(OpenAIConfig(apiKey, model), httpClient = Http))
  )

  private def generic(model: String): LLMClient = new OpenAICompatibleClient(
    OpenAICompatibleClient.settings(OpenAICompatibleConfig(ModelName(model), BaseUrl("https://llm.example/v1"), None)),
    OpenAICompatibleDialect.Standard,
    suppliedHttpClient = Http
  )

  for (provider, client) <- clients do
    s"a call to $provider" should s"cost what the registry lists for each of the $provider models it prices" in {
      val models = ModelRegistryTestSupport.pricedModels(provider, usage)
      models should not be empty
      forEvery(models)((model, cost) => costs(client(model)) shouldBe Seq(Some(cost), Some(cost)))
    }

  "a model the registry lists by its bare id" should "cost the same as before, at its provider and at any endpoint" in {
    def listed(model: String) = CostEstimator.estimate(ModelName(model), usage)
    listed("command-r-08-2024") shouldBe defined
    listed("gpt-4o-mini") shouldBe defined
    costs(new CohereClient(CohereConfig(apiKey, ModelName("command-r-08-2024")), httpClient = Http)) shouldBe
      Seq(listed("command-r-08-2024"), listed("command-r-08-2024"))
    costs(generic("gpt-4o-mini")) shouldBe Seq(listed("gpt-4o-mini"), listed("gpt-4o-mini"))
  }

  "a generic endpoint" should "give no cost for a model listed only under a provider, which it may not be" in {
    costs(generic("mistral-large-latest")) shouldBe Seq(None, None)
  }
