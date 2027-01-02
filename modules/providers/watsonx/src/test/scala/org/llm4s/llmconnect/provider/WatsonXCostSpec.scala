package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A completion's `estimatedCost` from watsonx.ai, whose models the model registry lists only as `watsonx/model`. */
final class WatsonXCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:
  import StubHttp.{ bytes, chatReply, iamToken, streamOf }

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private val hello = Conversation(Seq(UserMessage("hello")))

  // what `chatReply` and the event below report
  private val usage = TokenUsage(promptTokens = 7, completionTokens = 2, totalTokens = 9)
  private val event =
    """data: {"id":"c-1","choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":"stop"}],""" +
      """"usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}"""

  private val http = new StubHttp(
    seen => Right(if seen.url.contains("/identity/token") then iamToken() else chatReply),
    seen => streamOf(bytes(s"$event\n\n"))(seen)
  )

  "a call to watsonx.ai" should "cost what the registry lists for each of the watsonx models it prices" in {
    val models = ModelRegistryTestSupport.pricedModels("watsonx", usage)
    models should not be empty
    forEvery(models) { (model, cost) =>
      val client = new WatsonXClient(WatsonXTestConfig.config.withModel(model), httpClient = http)
      client.complete(hello, CompletionOptions()).value.estimatedCost shouldBe Some(cost)
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost shouldBe Some(cost)
    }
  }

  it should "have no cost for a model the registry does not list" in {
    val client = new WatsonXClient(WatsonXTestConfig.config.withModel(ModelName("acme/own-model")), httpClient = http)
    client.complete(hello, CompletionOptions()).value.estimatedCost shouldBe None
  }
