package org.llm4s.error

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ContextErrorSpec extends AnyFlatSpec with Matchers {

  private val everyKind = Seq(
    ContextError.tokenBudgetExceeded(120, 100),
    ContextError.invalidTrimming("nothing fits"),
    ContextError.artifactStoreFailed("store", "tool-output-1", "disk full"),
    ContextError.schemaCompressionFailed("ToolOutputCompressor", "not JSON"),
    ContextError.llmCompressionFailed("digest", "timed out")
  )

  "ContextError.tokenBudgetExceeded" should "name both numbers in its message and details" in {
    val error = ContextError.tokenBudgetExceeded(120, 100)

    error.message shouldBe "Token budget exceeded: 120 tokens > 100 budget"
    error.contextType shouldBe "tokenBudget"
    error.details shouldBe Map("currentTokens" -> "120", "budget" -> "100")
    error.context shouldBe Map("contextType" -> "tokenBudget", "currentTokens" -> "120", "budget" -> "100")
  }

  "ContextError.invalidTrimming" should "carry the reason and no details" in {
    val error = ContextError.invalidTrimming("nothing fits")

    error.message shouldBe "Invalid trimming operation: nothing fits"
    error.contextType shouldBe "trimming"
    error.details shouldBe Map.empty
    error.context shouldBe Map("contextType" -> "trimming")
  }

  "ContextError.artifactStoreFailed" should "name the operation and key" in {
    val error = ContextError.artifactStoreFailed("store", "tool-output-1", "disk full")

    error.message shouldBe "Artifact store store failed for key 'tool-output-1': disk full"
    error.contextType shouldBe "artifactStore"
    error.details shouldBe Map("operation" -> "store", "key" -> "tool-output-1")
    error.context shouldBe Map("contextType" -> "artifactStore", "operation" -> "store", "key" -> "tool-output-1")
  }

  "ContextError.schemaCompressionFailed" should "name the schema" in {
    val error = ContextError.schemaCompressionFailed("ToolOutputCompressor", "not JSON")

    error.message shouldBe "Schema-aware compression failed for ToolOutputCompressor: not JSON"
    error.contextType shouldBe "schemaCompression"
    error.details shouldBe Map("schema" -> "ToolOutputCompressor")
    error.context shouldBe Map("contextType" -> "schemaCompression", "schema" -> "ToolOutputCompressor")
  }

  "ContextError.llmCompressionFailed" should "name the model" in {
    val error = ContextError.llmCompressionFailed("digest", "timed out")

    error.message shouldBe "LLM compression failed using model 'digest': timed out"
    error.contextType shouldBe "llmCompression"
    error.details shouldBe Map("modelName" -> "digest")
    error.context shouldBe Map("contextType" -> "llmCompression", "modelName" -> "digest")
  }

  "ContextError" should "not be retryable, whichever constructor built it" in {
    everyKind.map(_.isRetryable) shouldBe Seq.fill(everyKind.size)(false)
  }

  it should "match its extractor with the message, context type and details" in {
    ContextError.unapply(ContextError.tokenBudgetExceeded(120, 100)) shouldBe Some(
      (
        "Token budget exceeded: 120 tokens > 100 budget",
        "tokenBudget",
        Map("currentTokens" -> "120", "budget" -> "100")
      )
    )
    everyKind.map(ContextError.unapply) shouldBe everyKind.map(e => Some((e.message, e.contextType, e.details)))
  }
}
