package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.vectorstore.PgVectorStore
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A permission search over an HNSW-indexed table returns `topK` authorised rows when `topK` is above pgvector's
 * default scan budget (40) and the permission filter admits only some of the rows (#3005).
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgSearchIndexHnswSpec"
 */
@Docker
class PgSearchIndexHnswSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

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
          store <- PgVectorStore(url, pgUser, pgPassword, tableName)
          _     <- store.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64)
          _ = store.close()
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

  "A permission search" should "return topK authorised rows when topK is above the default scan budget" in {
    Tier.require(searchIndex.isDefined && reader.isDefined, "PostgreSQL with pgvector not available")
    val results =
      searchIndex.get.query(reader.get, CollectionPattern.AllDescendants(root), vector(0), topK = 100).toOption.get
    results should have size 100
    results.flatMap(_.record.metadata.get("docId")).foreach(id => (id.stripPrefix("doc-").toInt % 5) shouldBe 0)
    results.map(_.score) shouldBe results.map(_.score).sorted(Ordering[Double].reverse)
  }
}
