package org.llm4s.rag.evaluation

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.rag.benchmark.GroundTruthGenerator
import org.llm4s.reranker.{ LLMReranker, RerankRequest }
import org.llm4s.types.Result
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * How the RAG module reads the JSON in a judge's or generator's reply (#2952): `LLMReranker`, `GroundTruthGenerator`,
 * `TestDataset` and the RAGAS metrics' `Judge`. Written against their own extraction helpers before they moved to
 * `JsonReply`, so the replies they read stay read the same way: plain, fenced, fenced with prose after, prose around.
 */
class ReplyJsonExtractionSpec extends AnyFlatSpec with Matchers {

  private class Replying(reply: String) extends LLMClient {
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("id", Instant.now(), ModelName("m"), AssistantMessage(reply)))
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private val qa = """[{"question":"What is X?","answer":"Y"}]"""

  /** The shapes of reply every site reads, with `json` the JSON the model meant. */
  private def shapes(json: String): Seq[(String, String)] = Seq(
    "plain"                  -> json,
    "fenced"                 -> s"```json\n$json\n```",
    "bare fence"             -> s"```\n$json\n```",
    "fenced, prose after"    -> s"```json\n$json\n```\nThose are my answers.",
    "prose before and after" -> s"Here you are:\n$json\nHope that helps.",
    "surrounding whitespace" -> s"\n\n  $json  \n"
  )

  "LLMReranker" should "read the scores in each shape of reply" in {
    shapes("[0.9, 0.1]").foreach { case (shape, reply) =>
      withClue(shape) {
        val response = LLMReranker(new Replying(reply))
          .rerank(RerankRequest("q", Seq("a", "b")))
          .fold(e => fail(e.message), identity)
        response.results.map(r => r.document -> r.score) shouldBe Seq("a" -> 0.9, "b" -> 0.1)
      }
    }
  }

  it should "read scores past bracketed prose before them, which the old first-to-last bracket read refused" in {
    val reply    = "Scores [as asked]: [0.9, 0.1] - see {notes}"
    val response = LLMReranker(new Replying(reply)).rerank(RerankRequest("q", Seq("a", "b")))
    response.map(_.results.map(_.score)) shouldBe Right(Seq(0.9, 0.1))
  }

  "GroundTruthGenerator" should "read the QA pairs in each shape of reply" in {
    shapes(qa).foreach { case (shape, reply) =>
      withClue(shape) {
        val samples = new GroundTruthGenerator(new Replying(reply)).generateFromDocument("d", "content", 1)
        samples.map(_.map(s => s.question -> s.groundTruth)) shouldBe Right(Seq("What is X?" -> Some("Y")))
      }
    }
  }

  it should "read the single QA object of a multi-hop reply in each shape" in {
    shapes("""{"question":"Q?","answer":"A"}""").foreach { case (shape, reply) =>
      withClue(shape) {
        val samples = new GroundTruthGenerator(new Replying(reply)).generateMultiHop(Seq("a" -> "x", "b" -> "y"), 1)
        samples.map(_.map(_.question)) shouldBe Right(Seq("Q?"))
      }
    }
  }

  "TestDataset.generateFromDocuments" should "read the QA pairs in each shape of reply" in {
    shapes(qa).foreach { case (shape, reply) =>
      withClue(shape) {
        val dataset = TestDataset.generateFromDocuments(Seq("content"), new Replying(reply), 1)
        dataset.map(_.samples.map(_.question)) shouldBe Right(Seq("What is X?"))
      }
    }
  }

  "Judge.readArray" should "read the array in each shape of reply, bare or under its key" in {
    (shapes("""["a","b"]""") ++ shapes("""{"claims":["a","b"]}""")).foreach { case (shape, reply) =>
      withClue(shape) {
        Judge.readArray(reply, "claims") shouldBe Right(Seq(ujson.Str("a"), ujson.Str("b")))
      }
    }
  }
}
