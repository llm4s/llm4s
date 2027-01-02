package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

/**
 * Outcome of an assertion-style output check built over the eval scorers.
 *
 * @param passed                whether the output satisfied the check
 * @param failureMessage        explanation used when `passed` is `false`
 * @param negatedFailureMessage explanation used when a negated assertion expects `passed` to be `false`
 * @param error                 error description when the underlying check errored rather than scoring an output
 */
@Experimental
final case class OutputCheckResult private[eval] (
  passed: Boolean,
  failureMessage: String,
  negatedFailureMessage: String,
  error: Option[String]
)

/**
 * Framework-agnostic assertion checks backed by [[EmbeddingSimilarity]], [[JudgeScorer]] and [[Scorers.jsonSchema]].
 *
 * Test framework bridges (`llm4s-testkit-scalatest` and `llm4s-testkit-munit`) delegate here so evaluation, error
 * handling and failure messages share one implementation.
 */
@Experimental
object OutputChecks {

  private val checkId: ExampleId        = ExampleId("check")
  private val checkContext: CaseContext = CaseContext(checkId)

  /** Checks that `actual` is at least `threshold` semantically similar to `expected` under `model`. */
  def semanticSimilarity(
    actual: String,
    expected: String,
    threshold: Double,
    client: EmbeddingClient,
    model: EmbeddingModelConfig
  ): OutputCheckResult = {
    val result = EmbeddingSimilarity[String](client, model, Some(threshold))
      .score(Example(checkId, "", Some(expected)), actual, checkContext)
    evaluate(
      "Semantic similarity check",
      result,
      onFail = score => s"Semantic similarity score ${formatScore(score)} was below threshold $threshold",
      onPass = score => s"Semantic similarity score ${formatScore(score)} met or exceeded threshold $threshold"
    )
  }

  /** Checks that `actual` satisfies a pass/fail LLM judge evaluating `criteria`. */
  def satisfiesJudge(
    actual: String,
    criteria: String,
    client: LLMClient,
    model: ModelName,
    options: CompletionOptions = CompletionOptions()
  ): OutputCheckResult = {
    val rubric = Rubric("output_check", criteria, JudgeScale.PassFail)
    val result = JudgeScorer
      .graded(client, model, rubric, options)
      .score(Example(checkId, "", None), actual, checkContext)
    evaluate(
      s"Judge check '$criteria'",
      result,
      onFail = score =>
        s"Output did not satisfy judge criteria '$criteria' (score ${formatScore(score)}: ${judgeReason(score)})",
      onPass = score =>
        s"Output unexpectedly satisfied judge criteria '$criteria' (score ${formatScore(score)}: ${judgeReason(score)})"
    )
  }

  /** Checks that `actual` parses as JSON conforming to `schema`. */
  def conformsToSchema(actual: String, typeName: String, schema: ujson.Value): OutputCheckResult = {
    val result = Scorers
      .jsonSchema[String, String](schema)
      .score(Example(checkId, "", None), actual, checkContext)
    evaluate(
      s"Schema check for $typeName",
      result,
      onFail = score => s"Output did not conform to schema $typeName: ${score.reason.getOrElse("validation failed")}",
      onPass = _ => s"Output unexpectedly conformed to schema $typeName"
    )
  }

  private def evaluate(
    label: String,
    result: Result[Score],
    onFail: Score => String,
    onPass: Score => String
  ): OutputCheckResult =
    result match {
      case Left(err) =>
        val msg = s"$label failed with error: ${err.message}"
        new OutputCheckResult(passed = false, failureMessage = msg, negatedFailureMessage = msg, error = Some(msg))
      case Right(score) if score.passed.contains(true) =>
        new OutputCheckResult(
          passed = true,
          failureMessage = s"$label passed",
          negatedFailureMessage = onPass(score),
          error = None
        )
      case Right(score) =>
        new OutputCheckResult(
          passed = false,
          failureMessage = onFail(score),
          negatedFailureMessage = s"$label did not pass",
          error = None
        )
    }

  private def formatScore(score: Score): String = f"${score.value}%.3f"

  private def judgeReason(score: Score): String = score.reason.getOrElse("no reasoning provided")
}
