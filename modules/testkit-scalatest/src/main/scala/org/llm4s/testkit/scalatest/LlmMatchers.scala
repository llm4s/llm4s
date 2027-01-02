package org.llm4s.testkit.scalatest

import org.llm4s.annotation.Experimental
import org.llm4s.eval.{ OutputCheckResult, OutputChecks }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.schema.SchemaOf
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.Assertions
import org.scalatest.matchers.{ MatchResult, Matcher }

/**
 * Criteria and request options passed to [[LlmMatchers.satisfy]].
 *
 * @param criteria what the LLM judge evaluates, written in plain language
 * @param options  completion options forwarded to the judge call
 */
@Experimental
final case class JudgeCheck private (
  criteria: String,
  options: CompletionOptions
) {
  def withOptions(options: CompletionOptions): JudgeCheck = copy(options = options)
}

@Experimental
object JudgeCheck {
  def apply(criteria: String, options: CompletionOptions): JudgeCheck =
    new JudgeCheck(criteria, options)
}

/**
 * ScalaTest matchers for LLM outputs built over [[org.llm4s.eval.OutputChecks]].
 *
 * Mix into a ScalaTest suite or import from [[LlmMatchers$]]:
 * {{{
 * answer should meanSimilarTo("expected answer")(0.85)
 * answer should satisfy(judge("is polite and mentions the refund"))
 * json   should conformTo[Refund]
 * }}}
 */
@Experimental
trait LlmMatchers {

  /**
   * Matches an output whose embedding similarity to `expected` meets or exceeds `threshold` (in `[0, 1]`).
   */
  def meanSimilarTo(expected: String)(threshold: Double)(using
    client: EmbeddingClient,
    model: EmbeddingModelConfig
  ): Matcher[String] =
    fromResult(OutputChecks.semanticSimilarity(_, expected, threshold, client, model))

  /** Builds a judge criterion for [[satisfy]]. */
  def judge(criteria: String, options: CompletionOptions = CompletionOptions()): JudgeCheck =
    JudgeCheck(criteria, options)

  /**
   * Matches an output that satisfies the pass/fail LLM judge criteria in `check`.
   */
  def satisfy(check: JudgeCheck)(using
    client: LLMClient,
    model: ModelName
  ): Matcher[String] =
    fromResult(OutputChecks.satisfiesJudge(_, check.criteria, client, model, check.options))

  /**
   * Matches a JSON output conforming to the schema derived for `A` via `SchemaOf[A]`.
   */
  def conformTo[A](using schema: SchemaOf[A]): Matcher[String] =
    fromResult(OutputChecks.conformsToSchema(_, schema.typeName, schema.toJsonSchema()))

  private def fromResult(check: String => OutputCheckResult): Matcher[String] =
    (left: String) => {
      val result = check(left)
      result.error.foreach(Assertions.fail(_))
      MatchResult(result.passed, result.failureMessage, result.negatedFailureMessage)
    }
}

@Experimental
object LlmMatchers extends LlmMatchers
