package org.llm4s.testkit.munit

import munit.{ FailException, FunSuite }
import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ CompletionOptions, EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.ModelRegistryService
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.testutil.FixtureEmbeddingProvider
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result

class LlmAssertionsSuite extends FunSuite with LlmAssertions {

  final case class Refund(orderId: String, amount: Double) derives SchemaOf

  enum PaymentStatus derives SchemaOf {
    case Pending
    case Paid(reference: String)
  }

  enum RefundReason derives SchemaOf {
    case Damaged, Late
  }

  private given ModelRegistryService =
    ModelRegistryService.default().fold(e => fail(e.message), identity)

  private val vectors = Map(
    "refund approved"        -> Seq(1.0, 0.0),
    "your refund is ready"   -> Seq(1.0, 0.0),
    "weather is sunny today" -> Seq(0.0, 1.0)
  )

  private val tableProvider: EmbeddingProvider = new EmbeddingProvider {
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      val unknown = request.input.filterNot(vectors.contains)
      if (unknown.isEmpty) Right(EmbeddingResponse(request.input.map(vectors)))
      else Left(ProcessingError("embed", s"unknown input: ${unknown.mkString(", ")}"))
    }
  }

  private given EmbeddingModelConfig = EmbeddingModelConfig(ModelName("fixture-embed-small"), 2)

  test("assertSemanticallySimilar passes above threshold and reports score and threshold on failure") {
    given EmbeddingClient = EmbeddingClient(tableProvider)

    assertSemanticallySimilar("your refund is ready", "refund approved", 0.85)

    val failure = intercept[FailException] {
      assertSemanticallySimilar("weather is sunny today", "refund approved", 0.85)
    }
    assert(failure.getMessage.contains("0.500"), failure.getMessage)
    assert(failure.getMessage.contains("0.85"), failure.getMessage)

    val error = intercept[FailException] {
      assertSemanticallySimilar("missing text", "refund approved", 0.85)
    }
    assert(error.getMessage.contains("failed with error"), error.getMessage)
  }

  test("assertSemanticallySimilar works offline with FixtureEmbeddingProvider via EmbeddingClient.from") {
    given ProviderRegistry = ProviderRegistry.default
    val cfg = EmbeddingProviderConfig(
      FixtureEmbeddingProvider.id,
      BaseUrl(FixtureEmbeddingProvider.DefaultBaseUrl),
      ModelName("fixture-embed-small")
    )
    val client            = EmbeddingClient.from(cfg).fold(e => fail(e.message), identity)
    given EmbeddingClient = client
    given EmbeddingModelConfig =
      EmbeddingModelConfig(ModelName("fixture-embed-small"), FixtureEmbeddingProvider.Dimensions)

    assertSemanticallySimilar("your refund is ready", "refund approved", 0.9)
  }

  test("assertSatisfiesJudge passes or fails with judge score, reasoning and options") {
    given ModelName = ModelName("judge-model")
    val client = ScriptedLLMClient.sequence(
      Reply.text("""{"reasoning": "Polite and covers refund.", "score": 1}"""),
      Reply.text("""{"reasoning": "Missing refund details.", "score": 0}""")
    )
    given ScriptedLLMClient = client

    assertSatisfiesJudge(
      "Thank you, your refund is approved.",
      "is polite and mentions the refund",
      CompletionOptions().withMaxTokens(64)
    )
    assertEquals(client.calls.head.options.maxTokens, Some(64))

    val failure = intercept[FailException] {
      assertSatisfiesJudge("Hello.", "is polite and mentions the refund")
    }
    assert(failure.getMessage.contains("0.000"), failure.getMessage)
    assert(failure.getMessage.contains("Missing refund details."), failure.getMessage)
  }

  test("assertConformsTo validates JSON against derived SchemaOf[A] and reports errors") {
    assertConformsTo[Refund]("""{"orderId": "ord-1", "amount": 19.95}""")

    val schemaFailure = intercept[FailException] {
      assertConformsTo[Refund]("""{"orderId": "ord-1"}""")
    }
    assert(schemaFailure.getMessage.contains("Refund"), schemaFailure.getMessage)
    assert(schemaFailure.getMessage.contains("amount"), schemaFailure.getMessage)

    val jsonFailure = intercept[FailException] {
      assertConformsTo[Refund]("not json")
    }
    assert(jsonFailure.getMessage.contains("Refund"), jsonFailure.getMessage)
    assert(jsonFailure.getMessage.contains("not JSON"), jsonFailure.getMessage)

    val extraFieldFailure = intercept[FailException] {
      assertConformsTo[Refund]("""{"orderId": "ord-1", "amount": 19.95, "extra": true}""")
    }
    assert(extraFieldFailure.getMessage.contains("extra"), extraFieldFailure.getMessage)

    assertConformsTo[PaymentStatus](""""Pending"""")
    assertConformsTo[PaymentStatus]("""{"$type": "Paid", "reference": "tx-1"}""")
    val sumFailure = intercept[FailException] {
      assertConformsTo[PaymentStatus]("42")
    }
    assert(sumFailure.getMessage.contains("PaymentStatus"), sumFailure.getMessage)

    assertConformsTo[RefundReason](""""Damaged"""")
    val enumFailure = intercept[FailException] {
      assertConformsTo[RefundReason]("42")
    }
    assert(enumFailure.getMessage.contains("RefundReason"), enumFailure.getMessage)
  }
}
