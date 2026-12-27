package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.error.ProcessingError
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ Await, Future }

/**
 * `PgSearchIndex.createHnswIndex` builds the partial per-dimension HNSW index (#3351), and a permission search over
 * the indexed table returns `topK` authorised rows when `topK` is above pgvector's default scan budget (40) and the
 * permission filter admits only some of the rows (#3005).
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgSearchIndexHnswSpec"
 */
@Docker
class PgSearchIndexHnswSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with Eventually {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, 100.millis)

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val tableName                          = "test_permission_hnsw_vectors"
  private var searchIndex: Option[PgSearchIndex] = None
  private var reader: Option[UserAuthorization]  = None

  private val root                             = PgSuiteCleanup.runRoot("permission-hnsw")
  private def under(p: String): CollectionPath = CollectionPath.unsafe(s"${root.value}/$p")

  private def vector(i: Int): Array[Float] = Array(1f, (i % 97).toFloat / 97f, (i % 13).toFloat / 13f)

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).foreach { index =>
        PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(tableName))
        val built = for {
          _       <- index.initializeSchema()
          allowed <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-allowed"))
          other   <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-other"))
          _       <- index.collections.create(CollectionConfig.publicParent(root))
          _       <- index.collections.create(CollectionConfig.restrictedLeaf(under("open"), Set(allowed)))
          _       <- index.collections.create(CollectionConfig.restrictedLeaf(under("closed"), Set(other)))
          _ <- (0 until 600).foldLeft[org.llm4s.types.Result[Unit]](Right(())) { (acc, i) =>
            acc.flatMap { _ =>
              val path = if (i % 5 == 0) under("open") else under("closed")
              index.ingest(path, s"doc-$i", Seq(ChunkWithEmbedding(s"text $i", vector(i), 0))).map(_ => ())
            }
          }
          _ <- index.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64)
        } yield UserAuthorization(Set(allowed))
        built match {
          case Right(auth) =>
            searchIndex = Some(index)
            reader = Some(auth)
          case Left(e) => println(s"Failed to set up: ${e.message}")
        }
      }
    }
  }

  override def afterAll(): Unit = {
    for {
      index <- searchIndex
      url   <- pgUrl
    } PgSuiteCleanup.removeOwn(index, root, url, pgUser, pgPassword, Seq(tableName))
    searchIndex.foreach(_.close())
    super.afterAll()
  }

  private def hnswIndexes(): Map[String, String] =
    scala.util.Using.resource(java.sql.DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      scala.util.Using.resource(
        conn.prepareStatement("SELECT indexname, indexdef FROM pg_indexes WHERE tablename = ?")
      ) { stmt =>
        stmt.setString(1, tableName)
        scala.util.Using.resource(stmt.executeQuery()) { rs =>
          val found = Map.newBuilder[String, String]
          while (rs.next()) found += rs.getString(1) -> rs.getString(2)
          found.result().filter(_._2.contains("USING hnsw"))
        }
      }
    }

  /**
   * Whether an index build on the table waits for a transaction to end. On a connection of its own: a transaction keeps
   * the `pg_stat_activity` of its first look.
   */
  private def waiting(): Boolean =
    scala.util.Using.resource(java.sql.DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      scala.util.Using.resource(conn.createStatement()) { stmt =>
        stmt
          .executeQuery(
            s"SELECT 1 FROM pg_stat_activity WHERE query LIKE 'CREATE INDEX CONCURRENTLY%$tableName%' " +
              "AND wait_event_type = 'Lock'"
          )
          .next()
      }
    }

  private def scans(indexName: String): Long =
    scala.util.Using.resource(java.sql.DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      scala.util.Using.resource(
        conn.prepareStatement("SELECT coalesce(sum(idx_scan), 0) FROM pg_stat_user_indexes WHERE indexrelname = ?")
      ) { stmt =>
        stmt.setString(1, indexName)
        scala.util.Using.resource(stmt.executeQuery()) { rs =>
          rs.next()
          rs.getLong(1)
        }
      }
    }

  "createHnswIndex" should "build a partial HNSW index for the rows of one dimension" in {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    val indexes = hnswIndexes()
    indexes.keySet shouldBe Set(s"idx_${tableName}_hnsw_3")
    indexes.values.head should include("(embedding)::vector(3)")
    indexes.values.head should include("WHERE (embedding_dim = 3)")
  }

  it should "rebuild one index per dimension the table holds, keeping the name" in {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get.createHnswIndex() shouldBe Right(())
    hnswIndexes().keySet shouldBe Set(s"idx_${tableName}_hnsw_3")
  }

  it should "refuse a dimension pgvector cannot index" in {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get.createHnswIndex(dimensions = 0, m = 16, efConstruction = 64).left.toOption.get shouldBe
      a[ProcessingError]
    searchIndex.get.createHnswIndex(dimensions = 4001, m = 16, efConstruction = 64).isLeft shouldBe true
  }

  it should "build concurrently, and say which dimensions have an index (#4283)" in {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get.createHnswIndex(concurrently = true) shouldBe Right(())
    hnswIndexes().keySet shouldBe Set(s"idx_${tableName}_hnsw_3")
    searchIndex.get.hasHnswIndex(3) shouldBe Right(true)
    searchIndex.get.hasHnswIndex(4) shouldBe Right(false)
  }

  it should "let the schema be initialised again while it builds concurrently (#4283)" in {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    scala.util.Using.resource(java.sql.DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      scala.util.Using.resource(conn.createStatement()) { stmt =>
        conn.setAutoCommit(false)
        stmt.execute(s"LOCK TABLE $tableName IN ROW EXCLUSIVE MODE")
        val build = Future(searchIndex.get.createHnswIndex(3, m = 16, efConstruction = 64, concurrently = true))
        eventually(waiting() shouldBe true)
        // waiting for a lock on the table here would be a deadlock with the build
        Await.result(Future(searchIndex.get.initializeSchema()), 20.seconds) shouldBe Right(())
        build.isCompleted shouldBe false
        conn.commit()
        Await.result(build, 30.seconds) shouldBe Right(())
      }
    }
  }

  it should "serve a permission search over 2,000 dimensions from a half-precision index (#4283)" in {
    Tier.require(searchIndex.isDefined && reader.isDefined, "PostgreSQL with pgvector not available")
    val dim = 2100
    def wide(i: Int): Array[Float] =
      Array.tabulate(dim)(d => if (d == 0) 1f else if (d == i + 1) 0.1f * (i + 1) else 0f)
    (0 until 10).foreach { i =>
      val path = if (i % 2 == 0) under("open") else under("closed")
      searchIndex.get.ingest(path, s"wide-$i", Seq(ChunkWithEmbedding(s"wide $i", wide(i), 0))).isRight shouldBe true
    }
    def found(index: PgSearchIndex) = index
      .query(reader.get, CollectionPattern.AllDescendants(root), wide(4), topK = 3)
      .map(_.map(r => r.record.metadata.get("docId") -> r.score))

    val before = found(searchIndex.get)
    searchIndex.get.createHnswIndex(dimensions = dim, m = 16, efConstruction = 64) shouldBe Right(())
    hnswIndexes()(s"idx_${tableName}_hnsw_$dim") should include("halfvec_cosine_ops")
    found(searchIndex.get) shouldBe before

    // so few rows are read and sorted unless the server is told not to
    val url = s"${pgUrl.get}?options=-c%20enable_seqscan=off%20-c%20enable_sort=off"
    scala.util.Using.resource(PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).toOption.get) { indexed =>
      found(indexed) shouldBe before
    }(using _.close())
    eventually(scans(s"idx_${tableName}_hnsw_$dim") should be > 0L)
    before.map(_.flatMap(_._1)) shouldBe Right(Seq("wide-4", "wide-0", "wide-2"))
  }

  "A permission search" should "return topK authorised rows when topK is above the default scan budget" in {
    Tier.require(searchIndex.isDefined && reader.isDefined, "PostgreSQL with pgvector not available")
    val results =
      searchIndex.get.query(reader.get, CollectionPattern.AllDescendants(root), vector(0), topK = 100).toOption.get
    results should have size 100
    results.flatMap(_.record.metadata.get("docId")).foreach(id => (id.stripPrefix("doc-").toInt % 5) shouldBe 0)
    results.map(_.score) shouldBe results.map(_.score).sorted(Ordering[Double].reverse)
  }
}
