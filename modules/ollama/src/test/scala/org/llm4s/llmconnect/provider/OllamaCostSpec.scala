package org.llm4s.llmconnect.provider

import org.llm4s.http.{ HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.config.OllamaConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A completion's `estimatedCost` from Ollama: the model registry lists Ollama's models, which are free, as `ollama/model`. */
final class OllamaCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private val hello = Conversation(Seq(UserMessage("hello")))
  private val usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)

  // one line is both a whole reply and the last of a stream
  private object Http extends Llm4sHttpClient:
    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      val reply = """{"message":{"content":"ok"},"done":true,"prompt_eval_count":10,"eval_count":5}"""
      Right(HttpResponse(200, reply + "\n").toStreaming)

  /** The cost on a completion, and on a streamed one. */
  private def costs(model: ModelName): Seq[Option[BigDecimal]] =
    val client = new OllamaClient(OllamaConfig(model, BaseUrl("http://localhost:11434"), 8192, 1024), httpClient = Http)
    Seq(
      client.complete(hello, CompletionOptions()).value.estimatedCost,
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
    )

  "a call to Ollama" should "cost what the registry lists for each of the ollama models it prices: nothing" in {
    val models = ModelRegistryTestSupport.pricedModels("ollama", usage)
    models should not be empty
    forEvery(models) { (model, cost) =>
      cost shouldBe BigDecimal(0)
      costs(model) shouldBe Seq(Some(cost), Some(cost))
    }
  }

  it should "have no cost for a model the registry does not list" in {
    costs(ModelName("my-own-model")) shouldBe Seq(None, None)
  }
