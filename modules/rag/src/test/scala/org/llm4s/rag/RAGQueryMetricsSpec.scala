package org.llm4s.rag

import org.llm4s.trace.TraceEvent
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class RAGQueryMetricsSpec extends AnyFlatSpec with Matchers {

  /** Metrics with no field at its default, so a setter that resets another field shows. */
  private def metrics(
    totalDuration: FiniteDuration = 1.second,
    rewriteDuration: FiniteDuration = 2.seconds,
    embeddingDuration: FiniteDuration = 3.seconds,
    searchDuration: FiniteDuration = 4.seconds,
    rerankDuration: Option[FiniteDuration] = Some(5.seconds),
    answerDuration: Option[FiniteDuration] = Some(6.seconds),
    candidatesRetrieved: Int = 7,
    chunksUsed: Int = 8,
    embeddingTokens: Option[Int] = Some(9),
    promptTokens: Option[Int] = Some(10),
    completionTokens: Option[Int] = Some(11),
    costUsd: Option[Double] = Some(0.25)
  ): RAGQueryMetrics =
    RAGQueryMetrics(
      totalDuration,
      rewriteDuration,
      embeddingDuration,
      searchDuration,
      rerankDuration,
      answerDuration,
      candidatesRetrieved,
      chunksUsed,
      embeddingTokens,
      promptTokens,
      completionTokens,
      costUsd
    )

  private val full = metrics()

  // =========================================================================
  // Defaults
  // =========================================================================

  "RAGQueryMetrics.apply" should "default every field but the total duration" in {
    val defaults = RAGQueryMetrics(1.second)

    defaults.totalDuration shouldBe 1.second
    defaults.rewriteDuration shouldBe Duration.Zero
    defaults.embeddingDuration shouldBe Duration.Zero
    defaults.searchDuration shouldBe Duration.Zero
    defaults.rerankDuration shouldBe None
    defaults.answerDuration shouldBe None
    defaults.candidatesRetrieved shouldBe 0
    defaults.chunksUsed shouldBe 0
    defaults.embeddingTokens shouldBe None
    defaults.promptTokens shouldBe None
    defaults.completionTokens shouldBe None
    defaults.costUsd shouldBe None
  }

  // =========================================================================
  // Setters
  // =========================================================================

  "RAGQueryMetrics's with* setters" should "each change only their own field" in {
    full.withTotalDuration(21.seconds) shouldBe metrics(totalDuration = 21.seconds)
    full.withRewriteDuration(22.seconds) shouldBe metrics(rewriteDuration = 22.seconds)
    full.withEmbeddingDuration(23.seconds) shouldBe metrics(embeddingDuration = 23.seconds)
    full.withSearchDuration(24.seconds) shouldBe metrics(searchDuration = 24.seconds)
    full.withRerankDuration(25.seconds) shouldBe metrics(rerankDuration = Some(25.seconds))
    full.withAnswerDuration(26.seconds) shouldBe metrics(answerDuration = Some(26.seconds))
    full.withCandidatesRetrieved(27) shouldBe metrics(candidatesRetrieved = 27)
    full.withChunksUsed(28) shouldBe metrics(chunksUsed = 28)
    full.withEmbeddingTokens(29) shouldBe metrics(embeddingTokens = Some(29))
    full.withPromptTokens(30) shouldBe metrics(promptTokens = Some(30))
    full.withCompletionTokens(31) shouldBe metrics(completionTokens = Some(31))
    full.withCostUsd(0.5) shouldBe metrics(costUsd = Some(0.5))
  }

  it should "take an Option for each optional field, and clear it with None" in {
    full.withRerankDuration(Some(35.seconds)) shouldBe metrics(rerankDuration = Some(35.seconds))
    full.withRerankDuration(None) shouldBe metrics(rerankDuration = None)
    full.withAnswerDuration(Some(36.seconds)) shouldBe metrics(answerDuration = Some(36.seconds))
    full.withAnswerDuration(None) shouldBe metrics(answerDuration = None)
    full.withEmbeddingTokens(Some(39)) shouldBe metrics(embeddingTokens = Some(39))
    full.withEmbeddingTokens(None) shouldBe metrics(embeddingTokens = None)
    full.withPromptTokens(Some(40)) shouldBe metrics(promptTokens = Some(40))
    full.withPromptTokens(None) shouldBe metrics(promptTokens = None)
    full.withCompletionTokens(Some(41)) shouldBe metrics(completionTokens = Some(41))
    full.withCompletionTokens(None) shouldBe metrics(completionTokens = None)
    full.withCostUsd(Some(0.75)) shouldBe metrics(costUsd = Some(0.75))
    full.withCostUsd(None) shouldBe metrics(costUsd = None)
  }

  // =========================================================================
  // stageDurations
  // =========================================================================

  "RAGQueryMetrics.stageDurations" should "hold rewrite, embedding and search when nothing reranked or answered" in {
    full.withRerankDuration(None).withAnswerDuration(None).stageDurations shouldBe Map(
      "rewrite"   -> 2.seconds,
      "embedding" -> 3.seconds,
      "search"    -> 4.seconds
    )
  }

  it should "add rerank and answer when they ran" in {
    full.stageDurations shouldBe Map(
      "rewrite"   -> 2.seconds,
      "embedding" -> 3.seconds,
      "search"    -> 4.seconds,
      "rerank"    -> 5.seconds,
      "answer"    -> 6.seconds
    )
  }

  // =========================================================================
  // toTraceEvent
  // =========================================================================

  "RAGQueryMetrics.toTraceEvent" should "carry the operation, tokens, cost and stage durations" in {
    val event: TraceEvent.RAGOperationCompleted = full.toTraceEvent("query")

    event.operation shouldBe "query"
    event.duration shouldBe 1.second
    event.embeddingTokens shouldBe Some(9)
    event.llmPromptTokens shouldBe Some(10)
    event.llmCompletionTokens shouldBe Some(11)
    event.totalCostUsd shouldBe Some(0.25)
    event.stageDurations shouldBe full.stageDurations
  }
}
