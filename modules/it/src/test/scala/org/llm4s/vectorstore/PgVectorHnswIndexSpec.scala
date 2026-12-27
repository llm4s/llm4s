package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import com.zaxxer.hikari.HikariDataSource
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.sql.{ DriverManager, ResultSet }
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ Await, Future }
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

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, 100.millis)

  private val url      = sys.env.get("PGVECTOR_TEST_URL")
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", "")

  private def withStore(test: (PgVectorStore, String) => Unit): Unit = {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table = s"test_hnsw_${System.nanoTime()}"
    val store = PgVectorStore(url.get, user, Secret(password), table).fold(e => fail(e.formatted), identity)
    try test(store, table)
    finally {
      Try(store.clear())
      store.close()
    }
  }

  private def plan(table: String, dim: Int): String =
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        // on so few rows, another index and a sort are cheaper
        stmt.execute("SET enable_seqscan = off; SET enable_sort = off")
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
      store.createHnswIndex(dimensions = 4001, m = 16, efConstruction = 64).isLeft shouldBe true
    }

  it should "keep the old index, and leave none behind, when a build fails" in withStore { (store, table) =>
    Seq(false, true).foreach { concurrently =>
      store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64).value
      val before = indexes(table)
      // pgvector refuses an efConstruction below 2 * m
      store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 4, concurrently).isLeft shouldBe true
      indexes(table) shouldBe before
      // nor does it go on holding the lock on the build
      withPool(autoCommit = concurrently)(table) { other =>
        other.createHnswIndex(dimensions = 3, m = 16, efConstruction = 4, concurrently).isLeft shouldBe true
        store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently).value
      }
    }
  }

  it should "clear what a build that stopped before the swap, or in the middle of it, left" in withStore {
    (store, table) =>
      val (current, fresh) = (s"idx_${table}_hnsw_3", s"idx_${table}_hnsw_3_new")
      Seq(false, true).foreach { concurrently =>
        // before the swap: the old index and the new one, both valid
        store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently).value
        sql(
          s"CREATE INDEX $fresh ON $table USING hnsw ((embedding::vector(3)) vector_cosine_ops) WHERE embedding_dim = 3"
        )
        store.createHnswIndex(dimensions = 3, m = 8, efConstruction = 32, concurrently).value
        indexes(table).keySet shouldBe Set(current)
        indexes(table)(current) should include("m='8'")

        // in the middle of it: the old one dropped, the new one not renamed yet. Searches can use it, and a build that
        // fails keeps it
        sql(s"ALTER INDEX $current RENAME TO $fresh")
        store.hasHnswIndex(3).value shouldBe true
        store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 4, concurrently).isLeft shouldBe true
        indexes(table).keySet shouldBe Set(current)
        indexes(table)(current) should include("m='8'")
      }
  }

  it should "leave no invalid index behind when a concurrent build is cancelled" in withStore { (store, table) =>
    store.upsert(VectorRecord("a", Array(1f, 2f, 3f))).value
    store.createHnswIndex().value
    val before = indexes(table)
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      conn.setAutoCommit(false)
      Using.resource(conn.createStatement())(_.execute(s"UPDATE $table SET content = 'x' WHERE id = 'a'"))
      val build = Future(store.createHnswIndex(m = 8, efConstruction = 32, concurrently = true))
      eventually(waiting(table) shouldBe true)
      indexes(table).keySet should have size 2
      sql(s"SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE query LIKE 'CREATE INDEX CONCURRENTLY%$table%'")
      // dropping the invalid index waits for the open transaction, as building it did
      eventually(waiting(table) shouldBe false)
      conn.commit()
      Await.result(build, 30.seconds).isLeft shouldBe true
    }
    indexes(table) shouldBe before
  }

  it should "let one of two sessions build an index, and tell the other" in withStore { (store, table) =>
    store.upsert(VectorRecord("a", Array(1f, 2f, 3f))).value
    withPool(autoCommit = true)(table) { other =>
      withPool(autoCommit = false)(table) { manual =>
        Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
          conn.setAutoCommit(false)
          Using.resource(conn.createStatement())(_.execute(s"UPDATE $table SET content = 'x' WHERE id = 'a'"))
          val first = Future(store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently = true))
          eventually(waiting(table) shouldBe true)

          for {
            pool         <- Seq(other, manual)
            dimensions   <- Seq(3, 2)
            concurrently <- Seq(true, false)
          } {
            // in a Future, so that a build waiting for the open transaction fails the test instead of hanging it
            val second  = Future(pool.createHnswIndex(dimensions, m = 8, efConstruction = 32, concurrently))
            val refused = Await.result(second, 30.seconds).left.value.message
            refused should include(s"Another session is building an HNSW index of $table")
          }
          first.isCompleted shouldBe false
          conn.commit()
          Await.result(first, 30.seconds).value
        }
        indexes(table).values.head should include("m='16'")
        other.createHnswIndex(m = 8, efConstruction = 32, concurrently = true).value
        indexes(table).values.head should include("m='8'")
      }
    }
  }

  it should "drop the whole-column index of earlier versions, but not beside another session's build" in withStore {
    (store, table) =>
      sql(s"CREATE INDEX idx_${table}_hnsw ON $table (id)")
      withPool(autoCommit = true)(table) { other =>
        Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
          conn.setAutoCommit(false)
          Using.resource(conn.createStatement())(_.execute(s"LOCK TABLE $table IN ROW EXCLUSIVE MODE"))
          val first = Future(store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently = true))
          eventually(waiting(table) shouldBe true)
          // the table is empty, so that dropping the old index is all these have to do
          Seq(true, false).foreach { concurrently =>
            val second = Future(other.createHnswIndex(concurrently = concurrently))
            Await.result(second, 30.seconds).left.value.message should include("Another session is building")
          }
          conn.commit()
          Await.result(first, 30.seconds).value
        }
        indexes(table).keySet shouldBe Set(s"idx_${table}_hnsw", s"idx_${table}_hnsw_3")
        other.createHnswIndex(concurrently = true).value
        indexes(table).keySet shouldBe Set(s"idx_${table}_hnsw_3")
      }
  }

  it should "build concurrently, also over an index left invalid and with auto-commit off" in withStore {
    (store, table) =>
      store.upsertBatch((0 until 50).map(i => VectorRecord(s"a$i", Array(1f, i.toFloat, 0.5f)))).value
      store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64).value
      // what a server that stopped during a concurrent build leaves
      sql(s"CREATE INDEX idx_${table}_hnsw_3_new ON $table (id)")
      sql(s"UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'idx_${table}_hnsw_3_new'::regclass")

      withPool(autoCommit = false)(table)(_.createHnswIndex(m = 8, efConstruction = 32, concurrently = true).value)
      indexes(table).keySet shouldBe Set(s"idx_${table}_hnsw_3")
      indexes(table).values.head should include("m='8'")
      store.hasHnswIndex(3).value shouldBe true
  }

  it should "let writes go on while it builds concurrently" in withStore { (store, table) =>
    store.upsert(VectorRecord("a", Array(1f, 2f, 3f))).value
    // An open transaction that has written holds a lock a plain CREATE INDEX waits for, and a concurrent one waits
    // for the transaction itself: while it waits, another writer must get through.
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      conn.setAutoCommit(false)
      Using.resource(conn.createStatement())(_.execute(s"UPDATE $table SET content = 'x' WHERE id = 'a'"))
      val build = Future(store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently = true))
      eventually(waiting(table) shouldBe true)
      Using.resource(DriverManager.getConnection(url.get, user, password)) { writer =>
        Using.resource(writer.createStatement()) { stmt =>
          stmt.execute("SET lock_timeout = '2s'")
          stmt.executeUpdate(
            s"INSERT INTO $table (id, embedding, embedding_dim) VALUES ('b', '[1,2,4]', 3)"
          ) shouldBe 1
        }
      }
      build.isCompleted shouldBe false
      conn.commit()
      Await.result(build, 30.seconds).value
    }
    store.hasHnswIndex(3).value shouldBe true
  }

  it should "index 2,001 to 4,000 dimensions at half precision, and score from the full vectors" in withStore {
    (store, table) =>
      val dim = 3072
      def near(i: Int): Array[Float] =
        Array.tabulate(dim)(d => if (d == 0) 1f else if (d == i + 1) 0.1f * (i + 1) else 0f)
      store.upsertBatch((0 until 30).map(i => VectorRecord(s"v$i", near(i)))).value
      val query  = near(3)
      val before = store.search(query, 5).value

      store.hasHnswIndex(dim).value shouldBe false
      store.createHnswIndex(dimensions = dim, m = 16, efConstruction = 64).value
      store.hasHnswIndex(dim).value shouldBe true
      indexes(table).values.head should include("halfvec_cosine_ops")

      val after = store.search(query, 5).value
      after.map(r => r.record.id -> r.score) shouldBe before.map(r => r.record.id -> r.score)

      // so few rows are read and sorted unless the server is told not to
      val indexed = PgVectorStore(
        s"${url.get}?options=-c%20enable_seqscan=off%20-c%20enable_sort=off",
        user,
        Secret(password),
        table
      ).value
      Using
        .resource(indexed)(_.search(query, 5).value.map(_.record.id) shouldBe after.map(_.record.id))(using _.close())
      eventually(scans(table) should be > 0L)
  }

  it should "let another store open on the table while it builds concurrently" in withStore { (store, table) =>
    store.upsert(VectorRecord("a", Array(1f, 2f, 3f))).value
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      conn.setAutoCommit(false)
      Using.resource(conn.createStatement())(_.execute(s"UPDATE $table SET content = 'x' WHERE id = 'a'"))
      val build = Future(store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64, concurrently = true))
      eventually(waiting(table) shouldBe true)
      // waiting for a lock on the table here would be a deadlock with the build
      Await.result(Future(withPool(autoCommit = true)(table)(_.count().value)), 20.seconds) shouldBe 1L
      build.isCompleted shouldBe false
      conn.commit()
      Await.result(build, 30.seconds).value
    }
  }

  "hasHnswIndex" should "say no for a dimension without an index, or with an invalid one" in withStore {
    (store, table) =>
      store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64).value
      store.hasHnswIndex(3).value shouldBe true
      store.hasHnswIndex(4).value shouldBe false
      sql(s"UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'idx_${table}_hnsw_3'::regclass")
      store.hasHnswIndex(3).value shouldBe false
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
      val version = ask("SELECT extversion FROM pg_extension WHERE extname = 'vector'")(_.getString(1)).head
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
        scans(table) shouldBe 1L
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

  /** A store on the same table with sessions of its own. */
  private def withPool[A](autoCommit: Boolean)(table: String)(f: PgVectorStore => A): A =
    Using.resource(new HikariDataSource()) { pool =>
      pool.setJdbcUrl(url.get)
      pool.setUsername(user)
      pool.setPassword(password)
      pool.setAutoCommit(autoCommit)
      f(PgVectorStore(pool, table).value)
    }

  private def sql(statement: String): Unit =
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        stmt.execute(statement)
        ()
      }
    }

  private def ask[A](query: String)(read: ResultSet => A): Seq[A] =
    Using.resource(DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        Using.resource(stmt.executeQuery(query)) { rs =>
          Iterator.continually(rs.next()).takeWhile(identity).map(_ => read(rs)).toList
        }
      }
    }

  /** The table's HNSW indexes, or what is left under their names, with their definitions. */
  private def indexes(table: String): Map[String, String] =
    ask(s"SELECT indexname, indexdef FROM pg_indexes WHERE tablename = '$table' AND indexname LIKE '%hnsw%'")(rs =>
      rs.getString(1) -> rs.getString(2)
    ).filter(_._1.startsWith(s"idx_${table}_hnsw")).toMap

  /** How many searches used an HNSW index of the table. */
  private def scans(table: String): Long =
    ask(
      s"SELECT idx_scan FROM pg_stat_user_indexes WHERE relname = '$table' AND indexrelname LIKE 'idx_${table}_hnsw%'"
    )(_.getLong(1)).sum

  /** Whether an index build on the table waits for a transaction to end. */
  private def waiting(table: String): Boolean =
    ask(
      s"SELECT 1 FROM pg_stat_activity WHERE query LIKE 'CREATE INDEX CONCURRENTLY%$table%' AND wait_event_type = 'Lock'"
    )(_ => ()).nonEmpty
}
