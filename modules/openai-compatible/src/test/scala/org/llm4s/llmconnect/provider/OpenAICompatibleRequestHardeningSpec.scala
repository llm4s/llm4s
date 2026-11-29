package org.llm4s.llmconnect.provider

import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * #3131: a reasoning setting a dialect does not send is reported, OpenRouter maps an effort for an o-series model
 * and finds one by its name segment, a key over plain http is warned about, an `authorization` header in any case is
 * never sent beside the key, and a base URL's user info stays out of what is printed.
 */
class OpenAICompatibleRequestHardeningSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val high = CompletionOptions().withReasoning(ReasoningEffort.High)

  private def droppedReasoning(adjustments: Seq[RequestAdjustment]): Boolean =
    adjustments.exists {
      case RequestAdjustment.Dropped(RequestOption.Reasoning, _) => true
      case _                                                     => false
    }

  "A reasoning effort a dialect does not send" should "be reported Dropped on OpenRouter, xAI and Z.ai" in {
    droppedReasoning(OpenRouterDialect.addReasoning(ujson.Obj(), ModelName("google/gemini-2.5-pro"), high)) shouldBe
      true
    droppedReasoning(XaiDialect.addReasoning(ujson.Obj(), ModelName("grok-4"), high)) shouldBe true
    droppedReasoning(ZaiDialect.addReasoning(ujson.Obj(), ModelName("glm-4.6"), high)) shouldBe true
    droppedReasoning(ZaiDialect.addReasoning(ujson.Obj(), ModelName("not-a-glm"), high)) shouldBe true
  }

  "OpenRouter" should "send an o-series model the nearest effort it takes, reported" in {
    val body = ujson.Obj()
    val report = OpenRouterDialect.addReasoning(
      body,
      ModelName("openai/o3-mini"),
      CompletionOptions().withReasoning(ReasoningEffort.Max)
    )
    body("reasoning_effort").str shouldBe "high"
    report.collect { case a: RequestAdjustment.Adjusted => a.option } should contain(RequestOption.Reasoning)
  }

  it should "take an o-series id with an OpenRouter variant suffix for one" in {
    Seq("openai/o3:online", "openai/o1:free", "openai/o4-mini:nitro", "openai/o3-mini").foreach { id =>
      withClue(id)(OpenRouterDialect.OSeries.findFirstIn(id) should not be empty)
    }
    Seq("sao10k/l3-euryale-70b", "openai/gpt-4o", "anthropic/claude-opus-4:online").foreach { id =>
      withClue(id)(OpenRouterDialect.OSeries.findFirstIn(id) shouldBe empty)
    }
  }

  it should "not take a model whose name merely contains o1 for an o-series one" in {
    val body = ujson.Obj()
    OpenRouterDialect.addReasoning(body, ModelName("sao10k/l3-euryale-70b"), high)
    body.obj.contains("reasoning_effort") shouldBe false
  }

  private def config(baseUrl: String, apiKey: Option[String]) =
    OpenAICompatibleConfig(ModelName("m"), BaseUrl(baseUrl), apiKey.map(Secret(_)))

  "A static key" should "be warned about over plain http to a host that is not loopback, and not to loopback" in {
    OpenAICompatibleClient.clearTextKey(
      OpenAICompatibleClient.settings(config("http://api.example.com/v1", Some("k")))
    ) should not be empty
    OpenAICompatibleClient.clearTextKey(
      OpenAICompatibleClient.settings(config("http://127.0.0.1:8080/v1", Some("k")))
    ) shouldBe empty
    OpenAICompatibleClient.clearTextKey(
      OpenAICompatibleClient.settings(config("https://api.example.com/v1", Some("k")))
    ) shouldBe empty
  }

  "An Authorization header" should "be refused beside an apiKey, whatever its case" in {
    val refused = OpenAICompatibleConfig.validate(
      config("https://api.example.com/v1", Some("k")).withHeader("authorization", "Bearer x")
    )
    refused.left.value shouldBe a[ConfigurationError]
  }

  it should "never be sent as a second value beside the bearer" in {
    val dialect = OpenAICompatibleDialect.standard(Seq("authorization" -> "Bearer other"))
    val client = new OpenAICompatibleClient(
      OpenAICompatibleClient.settings(config("https://api.example.com/v1", Some("k"))),
      dialect
    )
    val headers = client.requestHeaders(Some("k"))
    headers.keys.count(_.equalsIgnoreCase("Authorization")) shouldBe 1
    headers("Authorization") shouldBe "Bearer k"
  }

  "A base URL's user info" should "stay out of the config's and the settings' toString" in {
    val withUser = config("https://user:pass-secret@api.example.com/v1", None)
    (withUser.toString should not).include("pass-secret")
    (OpenAICompatibleClient.settings(withUser).toString should not).include("pass-secret")
  }
}
