package org.llm4s.rag

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.permissions.pg.PgSuiteCleanup
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * On full Postgres hybrid (#3022): `documentCount`, `chunkCount` and `stats` read the tables, so a pipeline opened
 * again over them counts what an earlier one indexed, and a query's metadata filter and minimum score reach the
 * pgvector and full-text searches. The SQLite twin is `RAGQueryOptionsSpec` in `llm4s-rag`.
 *
 * Needs PostgreSQL with pgvector; set `PGVECTOR_TEST_URL` (CI's Docker tier provides it).
 */
@Docker
class RAGStoreCountsPgSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private given ModelRegistryService = ModelRegistryService.default().toOption.get

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val suffix   = System.currentTimeMillis().toString
  private val vectors  = s"rag_counts_vectors_$suffix"
  private val keywords = s"rag_counts_kw_$suffix"

  override def afterAll(): Unit = {
    pgUrl.foreach(url => PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(vectors, s"${keywords}_keyword")))
    super.afterAll()
  }

  private def url: String = {
    Tier.require(pgUrl.isDefined, "PGVECTOR_TEST_URL not set")
    pgUrl.get
  }

  /** One dimension per word, so texts that share words point the same way. */
  private val words = Vector("cat", "mat", "dog", "bone", "scala", "jvm")
  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val tokens = text.toLowerCase.split("[^a-z]+").toSeq
        words.map(w => tokens.count(_ == w).toDouble + 0.01)
      }))
  }

  private def pipeline(): RAG =
    RAG
      .buildWithClient(
        RAGConfig.default.withPgHybrid(url, pgUser, pgPassword, vectors, keywords),
        EmbeddingClient(provider)
      )
      .fold(e => fail(e.formatted), identity)

  "RAG's counts" should "read the Postgres tables, so a pipeline opened again counts what an earlier one indexed" in {
    val first = pipeline()
    try {
      first.ingestText("The cat sat on the mat.", "cats", Map("kind" -> "pet")).fold(e => fail(e.formatted), identity)
      first.ingestText("The dog chewed a bone.", "dogs", Map("kind" -> "pet")).fold(e => fail(e.formatted), identity)
      first.ingestText("Scala runs on the JVM.", "scala", Map("kind" -> "code")).fold(e => fail(e.formatted), identity)
      (first.documentCount, first.chunkCount) shouldBe ((3, 3))
    } finally first.close()

    val reopened = pipeline()
    try {
      (reopened.documentCount, reopened.chunkCount) shouldBe ((3, 3))
      reopened.stats.map(s => (s.documentCount, s.chunkCount, s.vectorCount)) shouldBe Right((3, 3, 3L))

      val pets = reopened
        .query("cat dog", RAGQueryOptions().withFilter(MetadataFilter.Equals("kind", "pet")))
        .fold(e => fail(e.formatted), identity)
      pets.map(_.metadata("docId")).toSet shouldBe Set("cats", "dogs")

      val close = reopened
        .query("cat mat", RAGQueryOptions().withMinScore(0.9))
        .fold(e => fail(e.formatted), identity)
      close.map(_.metadata("docId")) shouldBe Seq("cats")

      reopened.deleteDocument("dogs").fold(e => fail(e.formatted), identity)
      (reopened.documentCount, reopened.chunkCount) shouldBe ((2, 2))
    } finally reopened.close()
  }
}
