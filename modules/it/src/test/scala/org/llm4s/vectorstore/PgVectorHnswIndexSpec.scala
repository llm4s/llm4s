package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.DriverManager
import scala.util.{ Try, Using }

/**
 * `PgVectorStore.createHnswIndex` builds on a table the store created, and search orders by the expression it
 * indexes (#3005).
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.vectorstore.PgVectorHnswIndexSpec"
 */
@Docker
class PgVectorHnswIndexSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val url      = sys.env.get("PGVECTOR_TEST_URL")
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", "")

  private def withStore(test: (PgVectorStore, String) => Unit): Unit = {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table = s"test_hnsw_${System.nanoTime()}"
    val store = PgVectorStore(url.get, user, Secret(password), table).fold(e => fail(e.formatted), identity)
    Try(test(store, table))
      .recover { case failure =>
        Try(store.clear())
        store.close()
        throw failure
      }
      .foreach { _ =>
        Try(store.clear())
        store.close()
      }
  }

  private def plan(table: String, dim: Int): String =
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        stmt.execute("SET enable_seqscan = off")
        val vector = Seq.fill(dim)("0.1").mkString("[", ",", "]")
        Using.resource(
          stmt.executeQuery(
            s"EXPLAIN SELECT id FROM $table WHERE embedding_dim = $dim AND (TRUE) " +
              s"ORDER BY (embedding::vector($dim)) <=> '$vector'::vector($dim) LIMIT 5"
          )
        ) { rs =>
          val lines = scala.collection.mutable.ArrayBuffer.empty[String]
          while (rs.next()) lines += rs.getString(1)
          lines.mkString("\n")
        }
      }
    }

  "createHnswIndex" should "build an index per dimension on a table the store created, which search can use" in
    withStore { (store, table) =>
      store
        .upsertBatch(
          (0 until 50).map(i => VectorRecord(s"a$i", Array(1f, i.toFloat, 0.5f))) ++
            (0 until 50).map(i => VectorRecord(s"b$i", Array(1f, i.toFloat)))
        )
        .value
      store.createHnswIndex().value
      plan(table, 3) should include(s"idx_${table}_hnsw_3")
      plan(table, 2) should include(s"idx_${table}_hnsw_2")
      // a rebuild replaces the index rather than failing on it
      store.createHnswIndex(m = 8, efConstruction = 32).value
      store.search(Array(1f, 3f, 0.5f), 5).value.head.record.id shouldBe "a3"
    }

  it should "index a dimension the table does not hold yet, and refuse one pgvector cannot index" in
    withStore { (store, table) =>
      store.createHnswIndex(dimensions = 4, m = 16, efConstruction = 64).value
      plan(table, 4) should include(s"idx_${table}_hnsw_4")
      store.createHnswIndex(dimensions = 4096, m = 16, efConstruction = 64).isLeft shouldBe true
    }
}
