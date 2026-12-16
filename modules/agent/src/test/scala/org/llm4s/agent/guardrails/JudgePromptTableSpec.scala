package org.llm4s.agent.guardrails

import org.llm4s.agent.guardrails.builtin.{ LLMFactualityGuardrail, LLMQualityGuardrail }
import org.llm4s.agent.guardrails.rag.{
  ContextRelevanceGuardrail,
  GroundingGuardrail,
  RAGContext,
  SourceAttributionGuardrail,
  TopicBoundaryGuardrail
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A judge sees the text it judges whole: a Markdown table in a chunk, a query or an answer keeps the `|` that starts
 * each row. The prompts were built with `s"""...""".stripMargin`, which also stripped the lines of the values.
 */
class JudgePromptTableSpec extends AnyFlatSpec with Matchers {

  private val table = "| Plan | Seats |\n|------|-------|\n| Pro  | 5     |"

  private def userPrompt(judge: ScoringJudgeClient): String =
    judge.lastConversation.fold(fail("the judge was not called"))(_.messages.last.content)

  "An LLM guardrail's prompt" should "keep a table in the reference text or the query whole" in {
    new LLMFactualityGuardrail(new ScoringJudgeClient("0.9"), table).evaluationPrompt should include(table)
    new LLMQualityGuardrail(new ScoringJudgeClient("0.9"), table).evaluationPrompt should include(table)
  }

  "A RAG guardrail's prompt" should "keep a table in a chunk, the query or the answer whole" in {
    val context = RAGContext(table, Seq(table))

    val grounding = new ScoringJudgeClient("SCORE: 0.9\nGROUNDED: YES")
    new GroundingGuardrail(grounding).validateWithContext(table, context)
    userPrompt(grounding).split(java.util.regex.Pattern.quote(table), -1).length shouldBe 4

    val relevance = new ScoringJudgeClient("OVERALL_SCORE: 0.9\nCHUNK_SCORES: 0.9")
    new ContextRelevanceGuardrail(relevance).validateWithContext("answer", context)
    userPrompt(relevance).split(java.util.regex.Pattern.quote(table), -1).length shouldBe 3

    val attribution = new ScoringJudgeClient("ATTRIBUTION_SCORE: 0.9")
    new SourceAttributionGuardrail(attribution)
      .validateWithContext(table, RAGContext.withSources("q", Seq(table), Seq("Plans")))
    userPrompt(attribution).split(java.util.regex.Pattern.quote(table), -1).length shouldBe 3

    val topic = new ScoringJudgeClient("SCORE: 0.9")
    new TopicBoundaryGuardrail(topic, Seq("billing")).validate(table)
    userPrompt(topic) should include(table)
  }
}
