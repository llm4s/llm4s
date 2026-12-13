package org.llm4s.agent.memory

import org.llm4s.error.{ LLMError, ProcessingError, SimpleError }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable.ListBuffer

class MemoryEmbeddingsEmbedSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** Records each batch it is asked for; by default embeds a text as its length, so the order can be read back. */
  final private class RecordingService(
    answer: Seq[String] => Result[Seq[Array[Float]]] = texts => Right(texts.map(t => Array(t.length.toFloat)))
  ) extends EmbeddingService {
    val batches: ListBuffer[Seq[String]] = ListBuffer.empty

    override def embed(text: String): Result[Array[Float]] = embedBatch(Seq(text)).map(_.head)

    override def embedBatch(texts: Seq[String]): Result[Seq[Array[Float]]] = {
      batches += texts
      answer(texts)
    }

    override def dimensions: Int = 1
  }

  private def memory(content: String): Memory =
    Memory(MemoryId.generate(), content, MemoryType.Conversation, Map.empty, Instant.EPOCH)

  private def vectors(memories: Seq[Memory]): Seq[Option[Seq[Float]]] = memories.map(_.embedding.map(_.toSeq))

  private def processingError(error: LLMError): ProcessingError = error match {
    case p: ProcessingError => p
    case other              => fail(s"expected a ProcessingError, got $other")
  }

  "MemoryEmbeddings.embedMissing" should "embed only the memories without an embedding, in their order" in {
    val service = new RecordingService()
    val stored  = memory("already").withEmbedding(Array(42f))
    val input   = Seq(memory("a"), stored, memory("bbb"), memory("cc"))

    val out = MemoryEmbeddings.embedMissing(service, input, "TestStore").value

    out.map(_.id) shouldBe input.map(_.id)
    vectors(out) shouldBe Seq(Some(Seq(1f)), Some(Seq(42f)), Some(Seq(3f)), Some(Seq(2f)))
    service.batches.toList shouldBe List(Seq("a", "bbb", "cc"))
  }

  it should "ask for at most batchSize texts per call" in {
    val service = new RecordingService()
    val input   = Seq("a", "bb", "ccc", "dddd", "eeeee").map(memory)

    val out = MemoryEmbeddings.embedMissing(service, input, "TestStore", batchSize = 2).value

    service.batches.toList shouldBe List(Seq("a", "bb"), Seq("ccc", "dddd"), Seq("eeeee"))
    vectors(out) shouldBe (1 to 5).map(n => Some(Seq(n.toFloat)))
  }

  it should "fail, naming both counts, when the service answers with one embedding too few" in {
    val service = new RecordingService(texts => Right(texts.drop(1).map(_ => Array(0f))))

    val error = processingError(
      MemoryEmbeddings.embedMissing(service, Seq(memory("a"), memory("b")), "TestStore").left.value
    )

    error.operation shouldBe "TestStore"
    error.message should include("returned 1 embeddings for 2 texts")
  }

  it should "turn a service that throws into a ProcessingError" in {
    val service = new RecordingService(_ => throw new IllegalStateException("provider exploded"))

    val error = processingError(MemoryEmbeddings.embedMissing(service, Seq(memory("a")), "TestStore").left.value)

    error.operation shouldBe "TestStore"
    error.message should include("provider exploded")
  }

  it should "pass on the error of a service that fails" in {
    val refusal = SimpleError("quota exceeded")
    val service = new RecordingService(_ => Left(refusal))

    MemoryEmbeddings.embedMissing(service, Seq(memory("a")), "TestStore") shouldBe Left(refusal)
  }

  it should "not call the service when nothing is missing" in {
    val service  = new RecordingService()
    val embedded = Seq(memory("a").withEmbedding(Array(1f)), memory("b").withEmbedding(Array(2f)))

    MemoryEmbeddings.embedMissing(service, Seq.empty, "TestStore").value shouldBe empty
    MemoryEmbeddings.embedMissing(service, embedded, "TestStore").value shouldBe embedded
    service.batches shouldBe empty
  }

  "MemoryEmbeddings.afterUpdate" should "drop an embedding left over from the old content" in {
    val existing = memory("old").withEmbedding(Array(1f))

    MemoryEmbeddings.afterUpdate(existing, existing.copy(content = "new")).embedding shouldBe None
  }

  it should "keep an embedding the update gave for the new content" in {
    val existing = memory("old").withEmbedding(Array(1f))
    val updated  = existing.copy(content = "new").withEmbedding(Array(2f))

    MemoryEmbeddings.afterUpdate(existing, updated).embedding.map(_.toSeq) shouldBe Some(Seq(2f))
  }

  it should "keep the embedding when the content did not change" in {
    val existing = memory("same").withEmbedding(Array(1f))
    val updated  = existing.withImportance(0.9)

    MemoryEmbeddings.afterUpdate(existing, updated) shouldBe updated
    MemoryEmbeddings.afterUpdate(existing, updated).embedding.map(_.toSeq) shouldBe Some(Seq(1f))
  }
}
