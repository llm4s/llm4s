package org.llm4s.rag

import org.llm4s.error.SimpleError
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion, TokenUsage }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

class QueryMeterSpec extends AnyFlatSpec with Matchers {

  private val answered = Completion(
    id = "answer-1",
    created = Instant.EPOCH,
    model = ModelName("m"),
    message = AssistantMessage("42"),
    usage = Some(TokenUsage(12, 34, 46))
  )

  "QueryMeter" should "report no optional stage, no tokens and no candidates before anything is recorded" in {
    val metrics = new QueryMeter().metrics(chunksUsed = 3)

    metrics.rerankDuration shouldBe None
    metrics.answerDuration shouldBe None
    metrics.embeddingTokens shouldBe None
    metrics.candidatesRetrieved shouldBe 0
    metrics.chunksUsed shouldBe 3
  }

  it should "add up embedding tokens, and keep the last retrieved count" in {
    val meter = new QueryMeter()
    meter.addEmbeddingTokens(5)
    meter.addEmbeddingTokens(7)
    meter.retrieved(4)
    meter.retrieved(9)

    val metrics = meter.metrics(chunksUsed = 0)
    metrics.embeddingTokens shouldBe Some(12)
    metrics.candidatesRetrieved shouldBe 9
  }

  it should "report a rerank and an answer duration once those stages ran" in {
    val meter = new QueryMeter()
    meter.rerank(Seq("a")) shouldBe Seq("a")
    meter.answering(Right(answered)) shouldBe Right(answered)

    val metrics = meter.metrics(chunksUsed = 0)
    metrics.rerankDuration shouldBe defined
    metrics.answerDuration shouldBe defined
  }

  it should "take the prompt and completion tokens from the answer's usage" in {
    val meter = new QueryMeter()
    meter.answering(Right(answered))

    val metrics = meter.metrics(chunksUsed = 0)
    metrics.promptTokens shouldBe Some(12)
    metrics.completionTokens shouldBe Some(34)
  }

  it should "return a failed answer unchanged and report no answer tokens" in {
    val meter                      = new QueryMeter()
    val failed: Result[Completion] = Left(SimpleError("model down"))

    meter.answering(failed) shouldBe failed

    val metrics = meter.metrics(chunksUsed = 0)
    metrics.promptTokens shouldBe None
    metrics.completionTokens shouldBe None
  }

  it should "not count an embedding done inside the search as search time" in {
    val meter = new QueryMeter()
    meter.search(meter.embedding(Thread.sleep(100)))

    val metrics = meter.metrics(chunksUsed = 0)
    metrics.embeddingDuration should be >= 90.millis
    metrics.searchDuration should be < 50.millis
    metrics.totalDuration should be >= metrics.embeddingDuration
  }
}
