package org.llm4s.agent.memory

import org.llm4s.error.ConfigurationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** `MemoryEmbeddings.rank` and `rankIds`: scores, and which candidates are left out or refused. */
class MemoryEmbeddingsRankSpec extends AnyFlatSpec with Matchers with EitherValues {

  // Defined before any test is registered, so the class is fully initialised when the tests run
  private def memory(id: String): Memory = Memory(MemoryId(id), s"content of $id", MemoryType.Task)

  private val query = Array(1.0f, 0.0f, 0.0f)

  private def scores(result: Seq[ScoredMemory]): Map[String, Double] =
    result.map(s => s.memory.id.value -> s.score).toMap

  "MemoryEmbeddings.rank" should "score identical vectors 1.0, orthogonal 0.5 and opposite 0.0" in {
    val result = MemoryEmbeddings
      .rank(
        query,
        Seq(
          memory("same")       -> Array(2.0f, 0.0f, 0.0f),
          memory("orthogonal") -> Array(0.0f, 3.0f, 0.0f),
          memory("opposite")   -> Array(-1.0f, 0.0f, 0.0f)
        )
      )
      .value

    val byId = scores(result)
    byId.keySet shouldBe Set("same", "orthogonal", "opposite")
    byId("same") shouldBe 1.0 +- 1e-9
    byId("orthogonal") shouldBe 0.5 +- 1e-9
    byId("opposite") shouldBe 0.0 +- 1e-9
  }

  it should "find nothing for an empty query, even with candidates" in {
    MemoryEmbeddings.rank(Array.empty[Float], Seq(memory("m1") -> Array(1.0f, 0.0f))).value shouldBe empty
  }

  it should "skip a candidate of another dimension when others have the query's" in {
    val result = MemoryEmbeddings
      .rank(
        query,
        Seq(
          memory("a")     -> Array(1.0f, 0.0f, 0.0f),
          memory("wrong") -> Array(1.0f, 0.0f),
          memory("b")     -> Array(0.0f, 1.0f, 0.0f)
        )
      )
      .value

    scores(result).keySet shouldBe Set("a", "b")
  }

  it should "fail when no candidate has the query's dimension, naming both dimensions and the first candidate" in {
    val error = MemoryEmbeddings
      .rank(
        query,
        Seq(
          memory("m1") -> Array(1.0f, 0.0f, 0.0f, 0.0f, 0.0f),
          memory("m2") -> Array(1.0f, 0.0f)
        )
      )
      .left
      .value

    error shouldBe a[ConfigurationError]
    error.message should include("has 3 dimensions")
    error.message should include("memory m1 was stored with 5")
    error shouldBe MemoryEmbeddings.dimensionMismatch(3, MemoryId("m1"), 5)
  }

  "MemoryEmbeddings.dimensionMismatch" should "name both dimensions and the memory" in {
    val message = MemoryEmbeddings.dimensionMismatch(3, MemoryId("m1"), 5).message

    message should include("the query embedding has 3 dimensions")
    message should include("memory m1 was stored with 5")
  }

  "MemoryEmbeddings.rank" should "leave out a zero-vector candidate and ones containing NaN or an infinity" in {
    val result = MemoryEmbeddings
      .rank(
        query,
        Seq(
          memory("good") -> Array(1.0f, 1.0f, 0.0f),
          memory("zero") -> Array(0.0f, 0.0f, 0.0f),
          memory("nan")  -> Array(1.0f, Float.NaN, 0.0f),
          memory("inf")  -> Array(Float.PositiveInfinity, 0.0f, 0.0f)
        )
      )
      .value

    scores(result).keySet shouldBe Set("good")
  }

  it should "find nothing for a zero query, without failing" in {
    MemoryEmbeddings.rank(Array(0.0f, 0.0f, 0.0f), Seq(memory("a") -> Array(1.0f, 0.0f, 0.0f))).value shouldBe empty
  }

  it should "find nothing when there are no candidates" in {
    MemoryEmbeddings.rank(query, Seq.empty).value shouldBe empty
  }

  "MemoryEmbeddings.rankIds" should "give the same scores as rank, by memory id" in {
    val vectors = Seq(
      "same"     -> Array(2.0f, 0.0f, 0.0f),
      "diagonal" -> Array(1.0f, 1.0f, 0.0f),
      "opposite" -> Array(-1.0f, 0.0f, 0.0f)
    )

    val ranked = scores(MemoryEmbeddings.rank(query, vectors.map { case (id, v) => memory(id) -> v }).value)
    val byIds  = MemoryEmbeddings.rankIds(query, vectors.map { case (id, v) => MemoryId(id) -> v }).value

    byIds.map { case (id, score) => id.value -> score }.toMap shouldBe ranked
    byIds.map(_._1).toSet shouldBe vectors.map(v => MemoryId(v._1)).toSet
  }

  it should "fail with the same error as rank when no candidate has the query's dimension" in {
    MemoryEmbeddings.rankIds(query, Seq(MemoryId("m1") -> Array(1.0f))).left.value shouldBe
      MemoryEmbeddings.dimensionMismatch(3, MemoryId("m1"), 1)
  }
}
