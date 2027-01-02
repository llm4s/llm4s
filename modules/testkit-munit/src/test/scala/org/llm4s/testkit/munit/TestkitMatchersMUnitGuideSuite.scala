package org.llm4s.testkit.munit

import munit.FunSuite
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.testkit.munit.LlmAssertions._
import org.llm4s.types.ProviderModelTypes.ModelName

/**
 * Runnable MUnit examples for `docs/guide/testing-with-the-testkit.md`.
 *
 * The guide drift test (`TestingWithTestkitGuideSpec`) checks that the MUnit assertion snippet in that guide appears
 * here word for word. Change the guide and this suite together.
 */
@org.llm4s.tags.DocsSpec
class TestkitMatchersMUnitGuideSuite extends FunSuite {

  final case class Refund(orderId: String, amount: Double) derives SchemaOf

  test("LlmAssertions checks semantic similarity, judge criteria and schema conformance offline") {
    given ModelRegistryService =
      ModelRegistryService.default().fold(e => fail(e.message), identity)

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

    assertSemanticallySimilar(answer, "Refund approved", threshold = 0.85)
    assertSatisfiesJudge(answer, "is polite and mentions the refund")
    assertConformsTo[Refund](json)
  }
}
