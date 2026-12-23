package org.llm4s.rag.embed

import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/** [[EmbeddingBatching]] (#3886): how texts are split into requests, and how `embedAll` sends them. */
class EmbeddingBatchingSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val never: (LLMError, Int, Int) => LLMError = (e, _, _) => e

  "EmbeddingBatching.default" should "allow 64 texts and 200,000 characters a request" in {
    EmbeddingBatching.default.maxInputs shouldBe 64
    EmbeddingBatching.default.maxChars shouldBe 200000
    EmbeddingBatching.default shouldBe EmbeddingBatching()
  }

  "batches" should "make no batch of no texts" in {
    EmbeddingBatching.default.batches(Seq.empty) shouldBe empty
  }

  it should "close a batch at maxInputs texts, each batch with the index of its first text" in {
    EmbeddingBatching(maxInputs = 2).batches(Seq("a", "b", "c", "d", "e")) shouldBe
      Seq((0, Seq("a", "b")), (2, Seq("c", "d")), (4, Seq("e")))
    EmbeddingBatching(maxInputs = 1).batches(Seq("a", "b")) shouldBe Seq((0, Seq("a")), (1, Seq("b")))
  }

  it should "close a batch at whichever bound it reaches first" in {
    // the count first: three short texts reach maxInputs long before maxChars
    EmbeddingBatching(maxInputs = 3, maxChars = 100).batches(Seq("aa", "bb", "cc", "dd")) shouldBe
      Seq((0, Seq("aa", "bb", "cc")), (3, Seq("dd")))
    // the characters first: two texts of 4 fill maxChars 8, so the third starts a batch despite maxInputs 10
    EmbeddingBatching(maxInputs = 10, maxChars = 8).batches(Seq("aaaa", "bbbb", "cccc")) shouldBe
      Seq((0, Seq("aaaa", "bbbb")), (2, Seq("cccc")))
  }

  "EmbeddingBatching" should "refuse a bound below 1, naming it" in {
    (the[IllegalArgumentException] thrownBy EmbeddingBatching(maxInputs = 0) should have)
      .message("requirement failed: maxInputs must be at least 1, got 0")
    (the[IllegalArgumentException] thrownBy EmbeddingBatching(maxChars = 0) should have)
      .message("requirement failed: maxChars must be at least 1, got 0")
    EmbeddingBatching(maxInputs = 1, maxChars = 1).batches(Seq("ab")) shouldBe Seq((0, Seq("ab")))
  }

  "embedAll" should "embed batch by batch, once per batch, and return every result in input order" in {
    val sent = mutable.ArrayBuffer.empty[Seq[String]]
    val embed: Seq[String] => Result[Seq[String]] = batch => {
      sent += batch
      Right(batch.map(_.toUpperCase))
    }
    EmbeddingBatching(maxInputs = 2).embedAll(Seq("a", "b", "c", "d", "e"))(embed)(never).value shouldBe
      Seq("A", "B", "C", "D", "E")
    sent.toSeq shouldBe Seq(Seq("a", "b"), Seq("c", "d"), Seq("e"))
  }

  it should "stop at the first failed batch, describing it by its first index and size" in {
    val sent = mutable.ArrayBuffer.empty[Seq[String]]
    val embed: Seq[String] => Result[Seq[Int]] = batch => {
      sent += batch
      if (batch.contains("c")) Left(ProcessingError("embed", "refused")) else Right(batch.map(_.length))
    }
    val described = mutable.ArrayBuffer.empty[(Int, Int)]
    val describe: (LLMError, Int, Int) => LLMError = (error, from, size) => {
      described += ((from, size))
      ValidationError("texts", s"batch from $from of $size: ${error.message}")
    }

    val error = EmbeddingBatching(maxInputs = 2).embedAll(Seq("a", "b", "c", "d", "e"))(embed)(describe).left.value
    error.message should include("batch from 2 of 2")
    error.message should include("refused")
    described.toSeq shouldBe Seq((2, 2))
    sent.toSeq shouldBe Seq(Seq("a", "b"), Seq("c", "d"))
  }

  it should "embed nothing, and succeed, for no texts" in {
    val embed: Seq[String] => Result[Seq[String]] = _ => fail("no batch should be sent")
    EmbeddingBatching.default.embedAll(Seq.empty)(embed)(never).value shouldBe empty
  }
}
