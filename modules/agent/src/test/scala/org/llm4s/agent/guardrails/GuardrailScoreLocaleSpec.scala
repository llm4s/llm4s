package org.llm4s.agent.guardrails

import org.llm4s.agent.guardrails.rag._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A judge guardrail's block reason states the score and threshold with a `.` decimal separator whatever the JVM's
 * default locale (#4072). Under `tr-TR` or `de-DE`, `"%.2f".format(0.42)` gives `0,42`, which nothing that
 * parses the reason or the log reads as a number.
 */
class GuardrailScoreLocaleSpec extends AnyFlatSpec with Matchers {

  private val context = RAGContext("What is photosynthesis?", Seq("Plants convert sunlight to energy."))
  private val sourced = RAGContext.withSources("q", Seq("Content from doc A"), Seq("Document A"))

  /** Each guardrail blocked by a judge that answers a score of 0.42, below its threshold. */
  private val blocked: Seq[(String, () => Result[String])] = Seq(
    "LLMGuardrail" -> (() =>
      LLMGuardrail(new ScoringJudgeClient("0.42"), "Rate the quality", 0.7, "TestGuardrail").validate("text")
    ),
    "GroundingGuardrail" -> (() =>
      new GroundingGuardrail(
        new ScoringJudgeClient("SCORE: 0.42\nGROUNDED: NO\nUNGROUNDED_CLAIMS: NONE"),
        threshold = 0.7
      ).validateWithContext("Plants convert sunlight.", context)
    ),
    "ContextRelevanceGuardrail" -> (() =>
      ContextRelevanceGuardrail(new ScoringJudgeClient("OVERALL_SCORE: 0.42\nCHUNK_SCORES: 0.42"), threshold = 0.7)
        .validateWithContext("answer", context)
    ),
    "SourceAttributionGuardrail" -> (() =>
      SourceAttributionGuardrail(
        new ScoringJudgeClient("HAS_ATTRIBUTIONS: YES\nATTRIBUTION_SCORE: 0.42"),
        minAttributionScore = 0.7
      ).validateWithContext("According to Document A", sourced)
    ),
    "TopicBoundaryGuardrail" -> (() =>
      TopicBoundaryGuardrail(
        new ScoringJudgeClient("IS_ON_TOPIC: YES\nRELEVANCE_SCORE: 0.42\nDETECTED_TOPIC: cooking"),
        Seq("scala"),
        threshold = 0.7
      ).validate("pattern matching?")
    )
  )

  Seq("tr-TR", "de-DE").foreach { tag =>
    blocked.foreach { case (guardrail, run) =>
      guardrail should s"state its score with a '.' under the $tag default locale (#4072)" in {
        val reason = DefaultLocale(tag)(run()).swap.toOption.map(_.message).getOrElse(fail(s"$guardrail passed"))
        reason should include("0.42")
        (reason should not).include("0,")
      }
    }
  }
}
