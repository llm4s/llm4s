package org.llm4s.testkit.scalatest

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
import org.scalatest.EitherValues
import org.scalatest.exceptions.TestFailedException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmMatchersSpec extends AnyFlatSpec with Matchers with LlmMatchers with EitherValues {

  final case class Refund(orderId: String, amount: Double) derives SchemaOf

  enum PaymentStatus derives SchemaOf {
    case Pending
    case Paid(reference: String)
  }

  enum RefundReason derives SchemaOf {
    case Damaged, Late
  }

  private given ModelRegistryService = ModelRegistryService.default().value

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

  "meanSimilarTo" should "pass when similarity meets threshold and include score/threshold on failure" in {
    given EmbeddingClient = EmbeddingClient(tableProvider)

    "your refund is ready" should meanSimilarTo("refund approved")(0.85)
    "weather is sunny today" should not(meanSimilarTo("refund approved")(0.85))

    val failure = intercept[TestFailedException] {
      "weather is sunny today" should meanSimilarTo("refund approved")(0.85)
    }
    failure.getMessage should include("0.500")
    failure.getMessage should include("0.85")

    val negatedFailure = intercept[TestFailedException] {
      "your refund is ready" should not(meanSimilarTo("refund approved")(0.85))
    }
    negatedFailure.getMessage should include("1.000")
    negatedFailure.getMessage should include("0.85")
  }

  it should "work offline with FixtureEmbeddingProvider via EmbeddingClient.from" in {
    given ProviderRegistry = ProviderRegistry.default
    val cfg = EmbeddingProviderConfig(
      FixtureEmbeddingProvider.id,
      BaseUrl(FixtureEmbeddingProvider.DefaultBaseUrl),
      ModelName("fixture-embed-small")
    )
    given EmbeddingClient = EmbeddingClient.from(cfg).value
    given EmbeddingModelConfig =
      EmbeddingModelConfig(ModelName("fixture-embed-small"), FixtureEmbeddingProvider.Dimensions)

    "your refund is ready" should meanSimilarTo("refund approved")(0.9)
  }

  it should "surface embedding provider errors clearly in both positive and negated assertions" in {
    given EmbeddingClient = EmbeddingClient(tableProvider)
    val failure = intercept[TestFailedException] {
      "missing key" should meanSimilarTo("refund approved")(0.85)
    }
    failure.getMessage should include("failed with error")
    failure.getMessage should include("unknown input")

    val negatedError = intercept[TestFailedException] {
      "missing key" should not(meanSimilarTo("refund approved")(0.85))
    }
    negatedError.getMessage should include("failed with error")
  }

  "satisfy(judge(...))" should "pass or fail based on the scripted judge verdict and options" in {
    given ModelName = ModelName("judge-model")
    val client = ScriptedLLMClient.sequence(
      Reply.text("""{"reasoning": "Polite tone and mentions the refund.", "score": 1}"""),
      Reply.text("""{"reasoning": "Does not mention any refund.", "score": 0}"""),
      Reply.text("""{"reasoning": "Does not mention any refund.", "score": 0}"""),
      Reply.text("""{"reasoning": "Polite tone and mentions the refund.", "score": 1}""")
    )
    given ScriptedLLMClient = client

    val check = judge("is polite and mentions the refund").withOptions(CompletionOptions().withMaxTokens(128))
    "Thank you, your refund has been issued." should satisfy(check)
    client.calls.head.options.maxTokens shouldBe Some(128)

    "Here is your receipt." should not(satisfy(judge("is polite and mentions the refund")))

    val failure = intercept[TestFailedException] {
      "Here is your receipt." should satisfy(judge("is polite and mentions the refund"))
    }
    failure.getMessage should include("0.000")
    failure.getMessage should include("Does not mention any refund.")

    val negatedFailure = intercept[TestFailedException] {
      "Thank you, your refund has been issued." should not(satisfy(judge("is polite and mentions the refund")))
    }
    negatedFailure.getMessage should include("1.000")
    negatedFailure.getMessage should include("Polite tone and mentions the refund.")
  }

  it should "fail rather than pass when a negated assertion encounters a judge error" in {
    given ModelName         = ModelName("judge-model")
    given ScriptedLLMClient = ScriptedLLMClient.always(Reply.text("not valid json"))

    val negatedError = intercept[TestFailedException] {
      "Thank you." should not(satisfy(judge("is polite")))
    }
    negatedError.getMessage should include("failed with error")
  }

  "conformTo[A]" should "validate JSON against derived SchemaOf[A] and report schema errors on failure" in {
    """{"orderId": "ord-1", "amount": 19.95}""" should conformTo[Refund]
    "plain text" should not(conformTo[Refund])

    val schemaFailure = intercept[TestFailedException] {
      """{"orderId": "ord-1"}""" should conformTo[Refund]
    }
    schemaFailure.getMessage should include("Refund")
    schemaFailure.getMessage should include("amount")

    val jsonFailure = intercept[TestFailedException] {
      "not json" should conformTo[Refund]
    }
    jsonFailure.getMessage should include("Refund")
    jsonFailure.getMessage should include("not JSON")

    val negatedFailure = intercept[TestFailedException] {
      """{"orderId": "ord-1", "amount": 19.95}""" should not(conformTo[Refund])
    }
    negatedFailure.getMessage should include("Refund")

    val extraFieldFailure = intercept[TestFailedException] {
      """{"orderId": "ord-1", "amount": 19.95, "extra": true}""" should conformTo[Refund]
    }
    extraFieldFailure.getMessage should include("extra")

    """"Pending"""" should conformTo[PaymentStatus]
    """{"$type": "Paid", "reference": "tx-1"}""" should conformTo[PaymentStatus]
    val sumFailure = intercept[TestFailedException] {
      "42" should conformTo[PaymentStatus]
    }
    sumFailure.getMessage should include("PaymentStatus")

    """"Late"""" should conformTo[RefundReason]
    intercept[TestFailedException] {
      "42" should conformTo[RefundReason]
    }.getMessage should include("RefundReason")
  }
}
