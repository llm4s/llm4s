package org.llm4s.llmconnect.provider

import org.llm4s.http.{ HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.{ GeminiConfig, VertexAIConfig }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.model.ModelRegistryTestSupport.priced
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A completion's `estimatedCost` is at the price of the API that was called, the Gemini API or Vertex AI. The model
 * registry lists their models as `gemini/model` and `vertex_ai/model`, and some by the bare id, which is Vertex AI's.
 */
final class GeminiCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:

  private val hello = Conversation(Seq(UserMessage("hello")))
  private val usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)

  /** Answers a call to either API with a reply that reports [[usage]], and any other request with an access token. */
  private object Http extends Llm4sHttpClient:
    private val reply =
      """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],""" +
        """"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5,"totalTokenCount":15}}"""

    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      val body =
        if request.url.contains(":streamGenerateContent") then s"data: $reply\n\n"
        else if request.url.contains(":generateContent") then reply
        else """{"access_token":"test-token","expires_in":3600}"""
      Right(HttpResponse(200, body).toStreaming)

  private def gemini(model: ModelName)(using ModelRegistryService): LLMClient =
    new GeminiClient(GeminiConfig(Secret("test-key"), model), httpClient = Http)

  private def vertex(model: ModelName)(using ModelRegistryService): LLMClient =
    new VertexAIClient(VertexAIConfig("my-gcp-project", model), httpClient = Http)

  /** The cost on a completion, and on a streamed one. */
  private def costs(client: LLMClient): Seq[Option[BigDecimal]] =
    Seq(
      client.complete(hello, CompletionOptions()).value.estimatedCost,
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
    )

  "a call to the Gemini API" should "cost what the registry lists for each of the gemini models it prices" in {
    given ModelRegistryService = ModelRegistryTestSupport.defaultService()
    val models                 = ModelRegistryTestSupport.pricedModels("gemini", usage)
    models should not be empty
    forEvery(models)((model, cost) => costs(gemini(model)) shouldBe Seq(Some(cost), Some(cost)))
  }

  "a call to Vertex AI" should "cost what the registry lists for each of the Gemini models it prices there" in {
    given ModelRegistryService = ModelRegistryTestSupport.defaultService()
    val models = ModelRegistryTestSupport.pricedModels("vertex_ai", usage).filter(_._1.asString.startsWith("gemini-"))
    models should not be empty
    forEvery(models)((model, cost) => costs(vertex(model)) shouldBe Seq(Some(cost), Some(cost)))
  }

  "a model the two APIs are listed for differently" should "cost the price of the one that was called" in {
    given ModelRegistryService = ModelRegistryService.fromModels(
      Seq(
        priced("gemini/both", "gemini", input = 0.000001, output = 0.000002),
        priced("vertex_ai/both", "vertex_ai", input = 0.000003, output = 0.000004),
        priced("gemini/bare", "gemini", input = 0.000001, output = 0.000002),
        priced("bare", "vertex_ai-language-models", input = 0.000005, output = 0.000006),
        priced("gemini/gemini-only", "gemini", input = 0.000001, output = 0.000002)
      )
    )
    val geminiPrice = Seq.fill(2)(Some(BigDecimal("0.00002")))
    forEvery(Seq("both", "bare", "gemini-only"))(model => costs(gemini(ModelName(model))) shouldBe geminiPrice)
    costs(vertex(ModelName("both"))) shouldBe Seq.fill(2)(Some(BigDecimal("0.00005")))
    costs(vertex(ModelName("bare"))) shouldBe Seq.fill(2)(Some(BigDecimal("0.00008")))
    // listed for the Gemini API only, which is where VertexAIConfig finds the context window too
    costs(vertex(ModelName("gemini-only"))) shouldBe geminiPrice
  }
