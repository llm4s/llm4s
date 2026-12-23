package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.config.{ ContextWindowResolver, OpenAIConfig }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, FinishReason, StreamedChunk, UserMessage }
import org.llm4s.llmconnect.provider.OpenAISdkFixtures.{ chunk, completion, stream, transport }
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable.ListBuffer

/**
 * A Chat Completions refusal (`content: null`, `refusal: "..."`) is the model's answer, as the Responses path reads
 * it: the completion's content, with the reply's own finish reason (#3923).
 */
final class OpenAIClientRefusalSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given mrs: ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
  private given ContextWindowResolver     = ContextWindowResolver(mrs)

  private val hi = Conversation(Seq(UserMessage("Hi")))

  private def configFor(model: String) =
    OpenAIConfig
      .fromValues(
        modelName = ModelName(model),
        apiKey = Secret("test-api-key"),
        baseUrl = BaseUrl("https://example.invalid/v1")
      )
      .value

  private val refused = completion(
    """{"id":"chatcmpl-1","created":0,"model":"gpt-4o","choices":[{"index":0,
      |"message":{"role":"assistant","content":null,"refusal":"I can't help with that."},
      |"finish_reason":"stop"}]}""".stripMargin
  )

  "OpenAIClient.complete" should "return a refusal as the completion's content" in {
    val result = OpenAIClient
      .forTest("gpt-4o", transport(complete = _ => refused), configFor("gpt-4o"))
      .complete(hi, CompletionOptions())
      .value
    result.content shouldBe "I can't help with that."
    result.finishReason shouldBe FinishReason.Stop
  }

  it should "keep the content when a reply carries both" in {
    val both = completion(
      """{"id":"chatcmpl-1","created":0,"model":"gpt-4o","choices":[{"index":0,
        |"message":{"role":"assistant","content":"Hello","refusal":"no"},"finish_reason":"stop"}]}""".stripMargin
    )
    OpenAIClient
      .forTest("gpt-4o", transport(complete = _ => both), configFor("gpt-4o"))
      .complete(hi, CompletionOptions())
      .value
      .content shouldBe "Hello"
  }

  "OpenAIClient.streamComplete" should "deliver refusal deltas as content" in {
    def delta(body: String) =
      chunk(s"""{"id":"chatcmpl-1","created":0,"choices":[{"index":0,$body}]}""")
    val chunks = ListBuffer.empty[StreamedChunk]
    val result = OpenAIClient
      .forTest(
        "gpt-4o",
        transport(streaming =
          _ =>
            stream(
              delta(""""delta":{"role":"assistant","content":null,"refusal":"I can't "}"""),
              delta(""""delta":{"content":null,"refusal":"help."}"""),
              delta(""""finish_reason":"stop","delta":{}""")
            )
        ),
        configFor("gpt-4o")
      )
      .streamComplete(hi, CompletionOptions())(chunks += _)
      .value
    chunks.flatMap(_.contentDelta).mkString shouldBe "I can't help."
    result.content shouldBe "I can't help."
    result.finishReason shouldBe FinishReason.Stop
  }

  it should "deliver a refusal on a faked stream (o1)" in {
    val chunks = ListBuffer.empty[StreamedChunk]
    val result = OpenAIClient
      .forTest("o1", transport(complete = _ => refused), configFor("o1"))
      .streamComplete(hi, CompletionOptions())(chunks += _)
      .value
    chunks.flatMap(_.contentDelta).toList shouldBe List("I can't help with that.")
    result.content shouldBe "I can't help with that."
  }
}
