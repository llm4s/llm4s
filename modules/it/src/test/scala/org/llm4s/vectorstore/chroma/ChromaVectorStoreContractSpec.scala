package org.llm4s.vectorstore.chroma

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, VectorRecord, VectorStore }
import org.llm4s.vectorstore.MetadataFilter.*
import org.llm4s.vectorstore.testkit.{ MetadataFilterMatrix, VectorStoreContract }
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `ChromaVectorStore` against a Chroma server (REST API v2) passes [[VectorStoreContract]] (#4496), except for the
 * metadata operators Chroma cannot express natively (`HasKey` and substring `Contains` on metadata). Every case has a
 * collection of its own, removed by `clear()` afterwards.
 *
 * To run:
 * {{{
 * docker run -p 8000:8000 chromadb/chroma:1.5.5
 * export CHROMA_TEST_URL=http://localhost:8000
 * sbt "it/testOnly org.llm4s.vectorstore.chroma.ChromaVectorStoreContractSpec"
 * }}}
 */
@Docker
class ChromaVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {

  protected def newStore(): VectorStore = {
    val url = sys.env.get("CHROMA_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "CHROMA_TEST_URL not set")
    val authToken = sys.env.get("CHROMA_TEST_AUTH_TOKEN").filter(_.nonEmpty).map(Secret(_))
    ChromaVectorStore(
      ChromaConfig(
        baseUrl = url.get,
        collection = s"llm4s-contract-${System.nanoTime()}",
        authToken = authToken
      )
    ).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }

  override protected def supportsContains: Boolean = false

  override protected def unsupported: Map[String, String] = Seq(
    "upsert of an existing id replaces its embedding, content and metadata",
    "the filter matrix selects the same records in list",
    "the filter matrix selects the same records in count",
    "the filter matrix selects the same records in search",
    "the filter matrix selects the same records in deleteByFilter",
    "filters select by keys holding a dot, a space or a colon"
  ).map(
    _ -> "Chroma REST API v2 has no $exists operator for HasKey metadata filters; the store refuses them with ValidationError"
  ).toMap

  // Real-server coverage for the six cancelled cases above, without HasKey or Contains.
  private def withChroma(name: String)(body: VectorStore => Unit): Unit =
    test(name) {
      val store  = newStore()
      val result = Try(body(store))
      releaseStore(store)
      result.get
    }

  private def ok[A](result: Result[A]): A =
    result.fold(e => fail(e.formatted), identity)

  private def unit(degrees: Double): Array[Float] = {
    val r = math.toRadians(degrees)
    Array(math.cos(r).toFloat, math.sin(r).toFloat, 0f)
  }

  private def usesHasKey(filter: MetadataFilter): Boolean = filter match {
    case _: HasKey => true
    case And(l, r) => usesHasKey(l) || usesHasKey(r)
    case Or(l, r)  => usesHasKey(l) || usesHasKey(r)
    case Not(f)    => usesHasKey(f)
    case _         => false
  }

  private val chromaMatrixCases: Seq[MetadataFilterMatrix.Case] =
    MetadataFilterMatrix.cases.filterNot(c => c.usesContains || usesHasKey(c.filter))

  private def chromaMatrixRecords: Seq[VectorRecord] =
    MetadataFilterMatrix.records.map { case (id, m) => VectorRecord(id, Array(1f, 0f, 0f), Some(id), m) }

  withChroma("chroma: upsert of an existing id replaces its embedding, content and metadata (without HasKey)") {
    store =>
      ok(store.upsert(VectorRecord("x", unit(0), Some("old"), Map("a" -> "1", "b" -> "2"))))
      ok(store.upsert(VectorRecord("x", unit(90), Some("new"), Map("a" -> "3"))))
      val got = ok(store.get("x")).get
      got.id shouldBe "x"
      got.content shouldBe Some("new")
      got.metadata shouldBe Map("a" -> "3")
      got.embedding.zip(unit(90)).foreach { case (a, e) => a.toDouble shouldBe e.toDouble +- 1e-4 }
      val hits = ok(store.search(unit(90), 5))
      hits.map(_.record.id) shouldBe Seq("x")
      hits.head.score shouldBe 1.0 +- 1e-3
      ok(store.search(unit(90), 5, Some(Equals("b", "2")))) shouldBe empty
      ok(store.search(unit(90), 5, Some(Equals("a", "1")))) shouldBe empty
      ok(store.search(unit(90), 5, Some(Equals("a", "3")))).map(_.record.id) shouldBe Seq("x")
  }

  withChroma("chroma: the supported filter matrix selects the same records in list") { store =>
    ok(store.upsertBatch(chromaMatrixRecords))
    chromaMatrixCases.foreach(c =>
      withClue(c.filter)(ok(store.list(limit = 100, filter = Some(c.filter))).map(_.id).toSet shouldBe c.expected)
    )
  }

  withChroma("chroma: the supported filter matrix selects the same records in count") { store =>
    ok(store.upsertBatch(chromaMatrixRecords))
    chromaMatrixCases.foreach(c => withClue(c.filter)(ok(store.count(Some(c.filter))) shouldBe c.expected.size.toLong))
  }

  withChroma("chroma: the supported filter matrix selects the same records in search") { store =>
    ok(store.upsertBatch(chromaMatrixRecords))
    chromaMatrixCases.foreach(c =>
      withClue(c.filter)(
        ok(store.search(Array(1f, 0f, 0f), 10, Some(c.filter))).map(_.record.id).toSet shouldBe c.expected
      )
    )
  }

  withChroma("chroma: the supported filter matrix selects the same records in deleteByFilter") { store =>
    chromaMatrixCases.foreach { c =>
      withClue(c.filter) {
        ok(store.upsertBatch(chromaMatrixRecords))
        ok(store.deleteByFilter(c.filter)) shouldBe c.expected.size.toLong
        ok(store.getBatch(MetadataFilterMatrix.allIds.toSeq)).map(_.id).toSet shouldBe
          MetadataFilterMatrix.allIds.diff(c.expected)
      }
    }
  }

  withChroma("chroma: Equals selects by keys holding a dot, a space or a colon") { store =>
    ok(
      store.upsertBatch(
        Seq(
          VectorRecord("k1", unit(0), Some("k1"), Map("a.b" -> "x", "with space" -> "y", "ns:key" -> "z")),
          VectorRecord("k2", unit(0), Some("k2"), Map("a" -> "x", "with" -> "y", "ns" -> "z"))
        )
      )
    )
    Seq[MetadataFilter](Equals("a.b", "x"), Equals("with space", "y"), Equals("ns:key", "z"))
      .foreach(f => withClue(f)(ok(store.search(unit(0), 10, Some(f))).map(_.record.id) shouldBe Seq("k1")))
  }
}
