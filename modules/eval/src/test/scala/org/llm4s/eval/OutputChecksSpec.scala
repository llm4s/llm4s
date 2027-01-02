package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OutputChecksSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryService.default().value

  private val embedModel = EmbeddingModelConfig(ModelName("test-embed"), 2)
  private val judgeModel = ModelName("judge-model")

  private val vectors = Map(
    "refund approved"          -> Seq(1.0, 0.0),
    "your refund is processed" -> Seq(1.0, 0.0),
    "unrelated answer"         -> Seq(0.0, 1.0)
  )

  private val okProvider: EmbeddingProvider = new EmbeddingProvider {
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      val missing = request.input.filterNot(vectors.contains)
      if (missing.isEmpty) Right(EmbeddingResponse(request.input.map(vectors)))
      else Left(ProcessingError("embed", s"unknown input: ${missing.mkString(", ")}"))
    }
  }

  private val embedClient = EmbeddingClient(okProvider)

  "OutputChecks.semanticSimilarity" should "pass when similarity meets or exceeds the threshold" in {
    val res =
      OutputChecks.semanticSimilarity("your refund is processed", "refund approved", 0.85, embedClient, embedModel)
    res.passed shouldBe true
    res.error shouldBe None
    res.negatedFailureMessage should include("1.000")
    res.negatedFailureMessage should include("0.85")
  }

  it should "fail with score and threshold when similarity is below the threshold" in {
    val res = OutputChecks.semanticSimilarity("unrelated answer", "refund approved", 0.85, embedClient, embedModel)
    res.passed shouldBe false
    res.error shouldBe None
    res.failureMessage should include("0.500")
    res.failureMessage should include("0.85")
  }

  it should "fail cleanly with the error message when embedding fails or threshold is out of range" in {
    val errRes = OutputChecks.semanticSimilarity("unknown", "refund approved", 0.85, embedClient, embedModel)
    errRes.passed shouldBe false
    errRes.error shouldBe Some(errRes.failureMessage)
    errRes.failureMessage should include("failed with error")
    errRes.failureMessage should include("unknown input")

    val badThreshold =
      OutputChecks.semanticSimilarity("refund approved", "refund approved", 1.5, embedClient, embedModel)
    badThreshold.passed shouldBe false
    badThreshold.failureMessage should include("passAt")
  }

  "OutputChecks.satisfiesJudge" should "pass when the pass/fail judge scores 1" in {
    val client = ScriptedLLMClient.always(Reply.text("""{"reasoning": "Polite and clear.", "score": 1}"""))
    val res    = OutputChecks.satisfiesJudge("Thank you, your refund is approved.", "is polite", client, judgeModel)
    res.passed shouldBe true
    res.negatedFailureMessage should include("1.000")
    res.negatedFailureMessage should include("Polite and clear.")
  }

  it should "pass completion options to the judge client and report score and reason on failure" in {
    val client  = ScriptedLLMClient.always(Reply.text("""{"reasoning": "No mention of refund.", "score": 0}"""))
    val options = CompletionOptions().withMaxTokens(100)
    val res     = OutputChecks.satisfiesJudge("Hello.", "mentions the refund", client, judgeModel, options)
    res.passed shouldBe false
    res.failureMessage should include("0.000")
    res.failureMessage should include("No mention of refund.")
    client.calls.head.options.maxTokens shouldBe Some(100)
  }

  it should "report judge failures cleanly without throwing" in {
    val client = ScriptedLLMClient.always(Reply.text("not valid json"))
    val res    = OutputChecks.satisfiesJudge("Hello.", "is polite", client, judgeModel)
    res.passed shouldBe false
    res.error shouldBe Some(res.failureMessage)
    res.failureMessage should include("failed with error")
  }

  "OutputChecks.conformsToSchema" should "pass valid JSON and fail non-JSON or schema mismatches" in {
    val schema = ujson.Obj(
      "type"                 -> "object",
      "required"             -> ujson.Arr("amount"),
      "properties"           -> ujson.Obj("amount" -> ujson.Obj("type" -> "number")),
      "additionalProperties" -> false
    )

    val ok = OutputChecks.conformsToSchema("""{"amount": 42}""", "Refund", schema)
    ok.passed shouldBe true
    ok.negatedFailureMessage should include("Refund")

    val notJson = OutputChecks.conformsToSchema("not json at all", "Refund", schema)
    notJson.passed shouldBe false
    notJson.failureMessage should include("Refund")
    notJson.failureMessage should include("not JSON")

    val wrongField = OutputChecks.conformsToSchema("""{"amount": "forty-two"}""", "Refund", schema)
    wrongField.passed shouldBe false
    wrongField.failureMessage should include("Refund")
    wrongField.failureMessage should include("amount")
  }
}
