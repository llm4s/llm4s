package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.sql.{ DriverManager, ResultSet }
import scala.util.{ Try, Using }

/**
 * `PgVectorStore.createHnswIndex` builds on a table the store created, and search orders by the expression it
 * indexes (#3005). Through that index, a filter that matches under 1% of the records still gets `topK` of them (#4284).
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.vectorstore.PgVectorHnswIndexSpec"
 */
@Docker
class PgVectorHnswIndexSpec extends AnyFlatSpec with Matchers with EitherValues with Eventually {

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

  private def queryOne[A](sql: String)(read: ResultSet => A): A =
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        Using.resource(stmt.executeQuery(sql)) { rs =>
          rs.next() shouldBe true
          read(rs)
        }
      }
    }

  "search" should "return topK records through the HNSW index when the filter matches under 1% of them" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table = s"test_hnsw_filter_${System.nanoTime()}"
    // A connection per call, each with these settings: the planner cannot sort, so only the HNSW index gives the order,
    // and iterative scans start off, as before pgvector 1.0, so it is `search` that has to turn them on.
    val dataSource = new PGSimpleDataSource()
    dataSource.setURL(url.get)
    dataSource.setUser(user)
    dataSource.setPassword(password)
    dataSource.setOptions("-c enable_seqscan=off -c enable_sort=off -c hnsw.iterative_scan=off")

    val store = PgVectorStore(dataSource, table).value
    try {
      val version = queryOne("SELECT extversion FROM pg_extension WHERE extname = 'vector'")(_.getString(1))
      Tier.require(PgHnswSearch.atLeast(version, 0, 8), s"pgvector 0.8 or later is needed, found $version")

      // Record i is the i-th nearest to the query. 12 of 2,000 match (0.6%), the nearest of them at 150: past the 40
      // rows an HNSW scan reads by default.
      val records = (0 until 2000).map { i =>
        val angle = i * math.Pi / 4000
        val owner = if (i % 160 == 150) "rare" else "common"
        VectorRecord(s"r$i", Array(math.cos(angle).toFloat, math.sin(angle).toFloat), None, Map("owner" -> owner))
      }
      store.upsertBatch(records).value

      def nearest(): Seq[ScoredRecord] =
        store.search(Array(1f, 0f), 10, Some(MetadataFilter.Equals("owner", "rare"))).value

      // without an HNSW index the search is exact
      val exact = nearest().map(_.record.id)
      exact shouldBe (0 until 10).map(n => s"r${150 + 160 * n}")

      store.createHnswIndex().value
      val found = nearest()

      // the server counts a scan once the search's connection has ended
      eventually(timeout(Span(15, Seconds)), interval(Span(200, Millis))) {
        queryOne(s"SELECT idx_scan FROM pg_stat_user_indexes WHERE indexrelname = 'idx_${table}_hnsw_2'")(
          _.getLong(1)
        ) shouldBe 1L
      }
      found should have size 10
      found.map(_.record.metadata("owner")).distinct shouldBe Seq("rare")
      found.map(_.score) shouldBe found.map(_.score).sorted(Ordering[Double].reverse)
      withClue(s"found ${found.map(_.record.id)}, exact $exact: ") {
        found.map(_.record.id).intersect(exact).size should be >= 9
      }
    } finally {
      store.close()
      Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
        Using.resource(conn.createStatement())(_.execute(s"DROP TABLE IF EXISTS $table"))
      }
    }
  }
}
