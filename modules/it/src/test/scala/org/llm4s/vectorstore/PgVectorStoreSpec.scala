package org.llm4s.vectorstore

import org.llm4s.security.Secret
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.BeforeAndAfterEach
import scala.util.Try
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker

/**
 * Tests for PgVectorStore.
 *
 * These tests require a running PostgreSQL database with pgvector extension.
 * Set environment variable PGVECTOR_TEST_URL to enable tests, e.g.:
 *   export PGVECTOR_TEST_URL="jdbc:postgresql://localhost:5432/postgres"
 *
 * To set up PostgreSQL for testing:
 *   1. Start PostgreSQL (e.g., Postgres.app or docker)
 *   2. Run: psql -c "CREATE EXTENSION IF NOT EXISTS vector;"
 *
 * To run locally:
 *   sbt "it/testOnly org.llm4s.vectorstore.PgVectorStoreSpec"
 */
@Docker
class PgVectorStoreSpec extends AnyWordSpec with Matchers with BeforeAndAfterEach {

  // Skip tests if no PostgreSQL available
  private val testUrl   = sys.env.get("PGVECTOR_TEST_URL")
  private val skipTests = testUrl.isEmpty

  private var store: PgVectorStore = _
  private val testTableName        = s"test_vectors_${System.currentTimeMillis()}"

  override def beforeEach(): Unit =
    if (!skipTests) {
      store = PgVectorStore(
        testUrl.get,
        sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres"),
        Secret(sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", "")),
        testTableName
      ).fold(
        e => fail(s"Failed to create store: ${e.formatted}"),
        identity
      )
    }

  override def afterEach(): Unit =
    if (store != null) {
      Try {
        store.clear()
      }
      store.close()
    }

  private def skipIfNoPg(test: => Unit): Unit = {
    Tier.require(!skipTests, "PGVECTOR_TEST_URL not set")
    test
  }

  "PgVectorStore" should {

    "store and retrieve a single record" in skipIfNoPg {
      val record = VectorRecord(
        id = "test-1",
        embedding = Array(0.1f, 0.2f, 0.3f),
        content = Some("Test content"),
        metadata = Map("source" -> "test", "type" -> "document")
      )

      store.upsert(record) shouldBe Right(())

      val retrieved = store.get("test-1")
      retrieved.isRight shouldBe true
      retrieved.toOption.flatten.map(_.id) shouldBe Some("test-1")
      retrieved.toOption.flatten.map(_.content) shouldBe Some(Some("Test content"))
      retrieved.toOption.flatten.map(_.metadata) shouldBe Some(Map("source" -> "test", "type" -> "document"))
    }

    "store and read back metadata a hand-written JSON writer broke on (#2993)" in skipIfNoPg {
      val metadata = Map(
        "quote"     -> "say \"hi\"",
        "backslash" -> """C:\docs\""",
        "escape"    -> """a\nb""",
        "newline"   -> "line one\nline two",
        "tab"       -> "a\tb",
        "unicode"   -> "héllo 世界 🚀",
        "title"     -> """x","tenant":"other""",
        "tenant"    -> "acme"
      )
      store.upsertBatch(Seq(VectorRecord("tricky", Array(0.1f, 0.2f), metadata = metadata))) shouldBe Right(())
      store.get("tricky").map(_.map(_.metadata)) shouldBe Right(Some(metadata))
      store.search(Array(0.1f, 0.2f), 5, Some(MetadataFilter.Equals("tenant", "acme"))).map(_.map(_.record.id)) shouldBe
        Right(Seq("tricky"))
      store.search(Array(0.1f, 0.2f), 5, Some(MetadataFilter.Equals("tenant", "other"))) shouldBe Right(Seq.empty)
    }

    "return None for non-existent record" in skipIfNoPg {
      val result = store.get("non-existent")
      result shouldBe Right(None)
    }

    "upsert (replace) existing record" in skipIfNoPg {
      val record1 = VectorRecord("test-1", Array(0.1f, 0.2f), Some("Original"))
      val record2 = VectorRecord("test-1", Array(0.3f, 0.4f), Some("Updated"))

      store.upsert(record1) shouldBe Right(())
      store.upsert(record2) shouldBe Right(())

      val retrieved = store.get("test-1")
      retrieved.toOption.flatten.map(_.content) shouldBe Some(Some("Updated"))
    }

    "store multiple records in batch" in skipIfNoPg {
      val records = (1 to 10).map { i =>
        VectorRecord(s"batch-$i", Array(i.toFloat, (i * 2).toFloat), Some(s"Content $i"))
      }

      store.upsertBatch(records) shouldBe Right(())

      val count = store.count()
      count shouldBe Right(10L)
    }

    "delete a record" in skipIfNoPg {
      val record = VectorRecord("delete-me", Array(1.0f, 2.0f))
      store.upsert(record) shouldBe Right(())

      store.delete("delete-me") shouldBe Right(())

      store.get("delete-me") shouldBe Right(None)
    }

    "delete multiple records in batch" in skipIfNoPg {
      val records = (1 to 5).map(i => VectorRecord(s"del-$i", Array(i.toFloat)))
      store.upsertBatch(records) shouldBe Right(())

      store.deleteBatch(Seq("del-1", "del-2", "del-3")) shouldBe Right(())

      store.count() shouldBe Right(2L)
      store.get("del-4").toOption.flatten shouldBe defined
      store.get("del-5").toOption.flatten shouldBe defined
    }

    "clear all records" in skipIfNoPg {
      val records = (1 to 5).map(i => VectorRecord(s"clear-$i", Array(i.toFloat)))
      store.upsertBatch(records) shouldBe Right(())

      store.clear() shouldBe Right(())

      store.count() shouldBe Right(0L)
    }

    "search by vector similarity" in skipIfNoPg {
      val records = Seq(
        VectorRecord("similar-1", Array(1.0f, 0.0f, 0.0f), Some("Pointing right")),
        VectorRecord("similar-2", Array(0.9f, 0.1f, 0.0f), Some("Almost right")),
        VectorRecord("similar-3", Array(0.0f, 1.0f, 0.0f), Some("Pointing up")),
        VectorRecord("similar-4", Array(-1.0f, 0.0f, 0.0f), Some("Pointing left"))
      )
      store.upsertBatch(records) shouldBe Right(())

      val queryVector = Array(1.0f, 0.0f, 0.0f)
      val results     = store.search(queryVector, topK = 3)

      results.isRight shouldBe true
      val scored = results.toOption.get
      scored.size shouldBe 3
      scored.head.record.id shouldBe "similar-1"
      scored.head.score should be > 0.9
      scored(1).record.id shouldBe "similar-2"
      scored.map(_.record.id) should not contain "similar-4"
    }

    "filter records by metadata" in skipIfNoPg {
      val records = Seq(
        VectorRecord("doc-1", Array(1.0f), metadata = Map("type" -> "document", "lang" -> "en")),
        VectorRecord("doc-2", Array(2.0f), metadata = Map("type" -> "document", "lang" -> "es")),
        VectorRecord("code-1", Array(3.0f), metadata = Map("type" -> "code", "lang" -> "scala"))
      )
      store.upsertBatch(records) shouldBe Right(())

      val docFilter = MetadataFilter.Equals("type", "document")
      val docs      = store.list(filter = Some(docFilter))
      docs.toOption.get.size shouldBe 2

      val enFilter = MetadataFilter.Equals("lang", "en")
      val enDocs   = store.list(filter = Some(enFilter))
      enDocs.toOption.get.size shouldBe 1
      enDocs.toOption.get.head.id shouldBe "doc-1"
    }

    "combine filters with AND/OR" in skipIfNoPg {
      val records = Seq(
        VectorRecord("r1", Array(1.0f), metadata = Map("a" -> "1", "b" -> "x")),
        VectorRecord("r2", Array(2.0f), metadata = Map("a" -> "1", "b" -> "y")),
        VectorRecord("r3", Array(3.0f), metadata = Map("a" -> "2", "b" -> "x"))
      )
      store.upsertBatch(records) shouldBe Right(())

      val andFilter = MetadataFilter.Equals("a", "1").and(MetadataFilter.Equals("b", "x"))
      val andResult = store.list(filter = Some(andFilter))
      andResult.toOption.get.size shouldBe 1
      andResult.toOption.get.head.id shouldBe "r1"

      val orFilter = MetadataFilter.Equals("a", "2").or(MetadataFilter.Equals("b", "y"))
      val orResult = store.list(filter = Some(orFilter))
      orResult.toOption.get.size shouldBe 2
    }

    "return correct statistics" in skipIfNoPg {
      val records = Seq(
        VectorRecord("s1", Array(1.0f, 2.0f, 3.0f)),
        VectorRecord("s2", Array(4.0f, 5.0f, 6.0f)),
        VectorRecord("s3", Array(1.0f, 2.0f))
      )
      store.upsertBatch(records) shouldBe Right(())

      val stats = store.stats()
      stats.isRight shouldBe true
      stats.toOption.get.totalRecords shouldBe 3
      stats.toOption.get.dimensions should contain(3)
      stats.toOption.get.dimensions should contain(2)
    }

    "report a failed write without the id, text or metadata of its row (#4367)" in skipIfNoPg {
      val good = VectorRecord("IDSECRET", Array(0.1f, 0.2f, 0.3f), Some("CHUNKSECRET"), Map("owner" -> "METASECRET"))
      val bad = Seq(
        "NaN not allowed in vector"           -> good.copy(embedding = Array(0.1f, Float.NaN, 0.3f)),
        "invalid byte sequence for encoding"  -> good.copy(content = Some("CHUNKSECRET\u0000")),
        "unsupported Unicode escape sequence" -> good.copy(metadata = Map("owner" -> "METASECRET\u0000"))
      )

      bad.foreach { case (serverError, record) =>
        Seq(store.upsertBatch(Seq(record)), store.upsert(record)).foreach { result =>
          val error = result.fold(_.formatted, _ => fail("expected the write to fail"))
          error should include(serverError)
          Seq("IDSECRET", "CHUNKSECRET", "METASECRET").foreach(secret => (error should not).include(secret))
        }
      }
    }
  }
}
