package org.llm4s.javaapi.rag

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.javaapi.{ JEmbeddingClient, Llm4s }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * `JRag` on a real PostgreSQL with pgvector (#4501), from Java: a pipeline that is closed and opened again finds its
 * vectors, its keywords and what it synced. The same without a server is `JRagPostgresSpec` (`modules/java-rag`).
 *
 * Tier 2 (`@Docker`): needs `PGVECTOR_TEST_URL` (and `PGVECTOR_TEST_USER`, `PGVECTOR_TEST_PASSWORD`), as CI's
 * `Integration Tests` job sets against its pgvector service container.
 */
@Docker
class JRagPostgresIntegrationSpec extends AnyFlatSpec with Matchers {

  private val testUrl  = sys.env.get("PGVECTOR_TEST_URL")
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", "")

  private def requirePg(): String = {
    Tier.require(testUrl.isDefined, "PGVECTOR_TEST_URL not set")
    testUrl.get
  }

  private def dataSource(): PGSimpleDataSource = {
    val ds = new PGSimpleDataSource()
    ds.setURL(requirePg())
    ds.setUser(user)
    ds.setPassword(password)
    ds
  }

  private val vocabulary = Vector("cat", "dog", "bird", "garden")

  /** Embeds a text as how often each word of the vocabulary occurs in it, plus one so no vector is zero. */
  private object WordCounts extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(request.input.map { text =>
        val words = text.toLowerCase.split("[^a-z]+").toSeq
        1.0 +: vocabulary.map(w => words.count(_ == w).toDouble * 3)
      }))
  }

  private val embeddings: JEmbeddingClient =
    Llm4s.wrapEmbeddingClient(
      EmbeddingClient(WordCounts)(using ModelRegistryService.fromModels(Nil)),
      EmbeddingModelConfig(ModelName("word-count"), vocabulary.size + 1)
    )

  /** `body` with a table name of its own, whose three tables are dropped afterwards, and an empty directory. */
  private def withTableAndDir[A](body: (String, Path) => A): A = {
    val table = s"jrag_${System.nanoTime()}"
    val dir   = Files.createTempDirectory("jrag-postgres")
    try body(table, dir)
    finally {
      Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p): Unit)
      Using.resource(dataSource().getConnection) { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          Seq(table, s"${table}_keyword", s"${table}_registry").foreach(t => stmt.execute(s"DROP TABLE IF EXISTS $t"))
        }
      }
    }
  }

  private val expected = Seq(
    "first:2 added, 0 updated, 0 deleted, 0 unchanged, 0 failed",
    "keywords:[dogs.txt]",
    "reopened:2/2/2",
    "vectors:[cats.txt]",
    "again:0 added, 0 updated, 0 deleted, 2 unchanged, 0 failed",
    "changed:1 added, 1 updated, 1 deleted, 0 unchanged, 0 failed",
    "garden:[cats.txt]",
    "cleared:0/0",
    "after clear:2 added, 0 updated, 0 deleted, 0 unchanged, 0 failed"
  )

  "A JRag on PostgreSQL" should "find everything again after a restart, over pools of its own" in {
    val url = requirePg()
    withTableAndDir { (table, dir) =>
      val store = JRag.postgres(url, user, password, table)
      JRagPostgresRestartCheck.restart(embeddings, store, store, dir).asScala shouldBe expected
    }
  }

  it should "read the same tables through the application's DataSource" in {
    val url = requirePg()
    withTableAndDir { (table, dir) =>
      val own    = JRag.postgres(url, user, password, table)
      val shared = JRag.postgres(dataSource(), table)
      JRagPostgresRestartCheck.restart(embeddings, own, shared, dir).asScala shouldBe expected
    }
  }

  it should "keep two pipelines with different table names apart" in {
    requirePg()
    withTableAndDir { (cats, _) =>
      withTableAndDir { (dogs, _) =>
        Using.resources(open(cats), open(dogs)) { (first, second) =>
          first.ingestText("The cat sat on the mat.", "cats").get()
          (first.documentCount, second.documentCount) shouldBe (1, 0)
        }
      }
    }
  }

  private def open(table: String): JRag =
    JRag.builder().embeddings(embeddings).store(JRag.postgres(dataSource(), table)).build().get()
}
