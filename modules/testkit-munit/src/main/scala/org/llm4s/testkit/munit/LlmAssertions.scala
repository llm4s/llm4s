package org.llm4s.testkit.munit

import munit.{ Assertions, Location }
import org.llm4s.annotation.Experimental
import org.llm4s.eval.{ OutputCheckResult, OutputChecks }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.schema.SchemaOf
import org.llm4s.types.ProviderModelTypes.ModelName

/**
 * MUnit assertions for LLM outputs built over [[org.llm4s.eval.OutputChecks]].
 *
 * Mix into a `FunSuite` or import from [[LlmAssertions$]]:
 * {{{
 * assertSemanticallySimilar(answer, "expected answer", threshold = 0.85)
 * assertSatisfiesJudge(answer, "is polite and mentions the refund")
 * assertConformsTo[Refund](json)
 * }}}
 */
@Experimental
trait LlmAssertions extends Assertions {

  /** Asserts that `actual` has embedding similarity to `expected` of at least `threshold` (in `[0, 1]`). */
  def assertSemanticallySimilar(actual: String, expected: String, threshold: Double)(using
    client: EmbeddingClient,
    model: EmbeddingModelConfig,
    loc: Location
  ): Unit =
    assertResult(OutputChecks.semanticSimilarity(actual, expected, threshold, client, model))

  /** Asserts that `actual` passes a pass/fail LLM judge check evaluating `criteria`. */
  def assertSatisfiesJudge(actual: String, criteria: String, options: CompletionOptions = CompletionOptions())(using
    client: LLMClient,
    model: ModelName,
    loc: Location
  ): Unit =
    assertResult(OutputChecks.satisfiesJudge(actual, criteria, client, model, options))

  /** Asserts that `actual` parses as JSON conforming to the schema derived for `A` via `SchemaOf[A]`. */
  def assertConformsTo[A](actual: String)(using
    schema: SchemaOf[A],
    loc: Location
  ): Unit =
    assertResult(OutputChecks.conformsToSchema(actual, schema.typeName, schema.toJsonSchema()))

  private def assertResult(result: OutputCheckResult)(using loc: Location): Unit =
    if (!result.passed) fail(result.failureMessage)
}

@Experimental
object LlmAssertions extends LlmAssertions
