package org.llm4s.llmconnect.provider

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Try

/** The vectors of an embeddings reply in input order, or a refusal when they cannot be paired with the inputs. */
class EmbeddingVectorsSpec extends AnyFlatSpec with Matchers {

  private def item(embedding: Double, index: Option[Int] = None): ujson.Value =
    ujson.Obj.from(Seq("embedding" -> ujson.Arr(embedding)) ++ index.map(i => "index" -> ujson.Num(i)))

  private def aligned(items: ujson.Value*)(expected: Int) = Try(EmbeddingVectors.aligned(items, expected))

  "EmbeddingVectors.aligned" should "sort by index when every item has one" in {
    aligned(item(2, Some(2)), item(0, Some(0)), item(1, Some(1)))(3).get shouldBe
      Seq(Vector(0.0), Vector(1.0), Vector(2.0))
  }

  it should "keep array order when no item has an index" in {
    aligned(item(1), item(0))(2).get shouldBe Seq(Vector(1.0), Vector(0.0))
  }

  it should "refuse a count that does not match the inputs" in {
    aligned(item(0, Some(0)))(2).isFailure shouldBe true
    aligned(item(0, Some(0)), item(1, Some(1)), item(2, Some(2)))(2).isFailure shouldBe true
  }

  it should "refuse indices that repeat, fall outside the inputs or are given for only some items" in {
    aligned(item(0, Some(0)), item(1, Some(0)))(2).isFailure shouldBe true
    aligned(item(0, Some(0)), item(1, Some(2)))(2).isFailure shouldBe true
    aligned(item(0, Some(0)), item(1))(2).isFailure shouldBe true
  }

  it should "refuse an index that is not a whole number" in {
    val fractional = ujson.Obj("embedding" -> ujson.Arr(0.0), "index" -> 0.5)
    aligned(fractional, item(1, Some(1)))(2).isFailure shouldBe true
  }
}
