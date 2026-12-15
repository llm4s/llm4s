package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.FinishReason
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A `refusal` beside a null `content` is the model's answer, as `OpenAIClient` reads it (#3923). */
class OpenAICompatibleRefusalSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val client = new OpenAICompatibleClient(
    OpenAICompatibleClient.settings(OpenAICompatibleConfig(ModelName("m"), BaseUrl("http://localhost:1/v1"), None)),
    OpenAICompatibleDialect.Standard
  )

  private def reply(message: String): ujson.Value =
    ujson.read(
      s"""{"id":"c1","created":1,"model":"m","choices":[{"index":0,"message":$message,"finish_reason":"stop"}]}"""
    )

  "complete" should "return a refusal as the completion's content" in {
    val completion =
      client.parseCompletion(reply("""{"role":"assistant","content":null,"refusal":"I can't help."}""")).value
    completion.content shouldBe "I can't help."
    completion.finishReason shouldBe FinishReason.Stop
  }

  it should "keep the content when a reply carries both, and an empty content with no refusal" in {
    client
      .parseCompletion(reply("""{"role":"assistant","content":"Hi","refusal":"no"}"""))
      .value
      .message
      .text shouldBe Some("Hi")
    client
      .parseCompletion(reply("""{"role":"assistant","content":"","refusal":null}"""))
      .value
      .message
      .text shouldBe Some("")
  }

  "a stream" should "deliver a refusal delta as content" in {
    val chunks = client.parseStreamingChunks(
      ujson.read("""{"id":"c1","choices":[{"index":0,"delta":{"content":null,"refusal":"I can't "}}]}""")
    )
    chunks.flatMap(_.contentDelta) shouldBe Seq("I can't ")
  }
}
