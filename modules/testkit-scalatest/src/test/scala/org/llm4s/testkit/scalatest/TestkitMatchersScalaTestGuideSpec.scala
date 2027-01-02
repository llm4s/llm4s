package org.llm4s.testkit.scalatest

import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.testkit.scalatest.LlmMatchers._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Runnable ScalaTest examples for `docs/guide/testing-with-the-testkit.md`.
 *
 * The guide drift test (`TestingWithTestkitGuideSpec`) checks that the matcher snippet in that guide appears here word
 * for word. Change the guide and this spec together.
 */
@org.llm4s.tags.DocsSpec
class TestkitMatchersScalaTestGuideSpec extends AnyFlatSpec with Matchers with EitherValues {

  final case class Refund(orderId: String, amount: Double) derives SchemaOf

  "LlmMatchers" should "check semantic similarity, judge criteria and schema conformance offline" in {
    given ModelRegistryService = ModelRegistryService.default().value

    val vectors = Map(
      "Your refund has been approved." -> Seq(1.0, 0.0),
      "Refund approved"                -> Seq(1.0, 0.0)
    )
    given EmbeddingClient = EmbeddingClient(new EmbeddingProvider {
      def embed(request: EmbeddingRequest) = Right(EmbeddingResponse(request.input.map(vectors)))
    })
    given EmbeddingModelConfig = EmbeddingModelConfig(ModelName("embed-test"), 2)

    given ScriptedLLMClient =
      ScriptedLLMClient.always(Reply.text("""{"reasoning": "Polite and mentions the refund.", "score": 1}"""))
    given ModelName = ModelName("judge-model")

    val answer = "Your refund has been approved."
    val json   = """{"orderId": "ord-42", "amount": 19.95}"""

    answer should meanSimilarTo("Refund approved")(0.85)
    answer should satisfy(judge("is polite and mentions the refund"))
    json should conformTo[Refund]
  }
}
