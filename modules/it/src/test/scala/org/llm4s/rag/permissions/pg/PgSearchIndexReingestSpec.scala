package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.DriverManager
import scala.util.Using

/**
 * Re-ingesting a document into a `PgSearchIndex` (#2988): the new chunks replace the old ones, so a chunk the new
 * version no longer has, or the old version's permissions, never stays searchable; and `moveDocument` removes the
 * copy in the collection a document leaves. The same over a scripted connection is `PgSearchIndexIngestSpec`.
 *
 * Needs PostgreSQL with pgvector; set `PGVECTOR_TEST_URL` (CI's Docker tier provides it).
 */
@Docker
class PgSearchIndexReingestSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  // The pool would hide the detail of a server error; with it, the test of the collection errors sees what the store hides
  private val pgUrl = sys.env
    .get("PGVECTOR_TEST_URL")
    .map(url => s"$url${if (url.contains("?")) "&" else "?"}logServerErrorDetail=true")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val table                              = s"reingest_vectors_${System.currentTimeMillis()}"
  private val root                               = PgSuiteCleanup.runRoot("reingest")
  private def under(p: String): CollectionPath   = CollectionPath.unsafe(s"${root.value}/$p")
  private var searchIndex: Option[PgSearchIndex] = None

  private val hr       = PrincipalId.group(41)
  private val hrUser   = UserAuthorization.forUser(PrincipalId.user(41), Set(hr))
  private val outsider = UserAuthorization.forUser(PrincipalId.user(42), Set.empty)

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, table).foreach { index =>
        index.initializeSchema().flatMap(_ => index.collections.create(CollectionConfig.publicParent(root))) match {
          case Right(_) => searchIndex = Some(index)
          case Left(e)  => println(s"Failed to initialize schema: ${e.message}"); index.close()
        }
      }
    }
  }

  override def afterAll(): Unit = {
    for {
      index <- searchIndex
      url   <- pgUrl
    } PgSuiteCleanup.removeOwn(index, root, url, pgUser, pgPassword, Seq(table))
    searchIndex.foreach(_.close())
    super.afterAll()
  }

  private def index: PgSearchIndex = {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get
  }

  private val vector = Array(0.1f, 0.2f, 0.3f)

  private def chunks(n: Int, text: Int => String): Seq[ChunkWithEmbedding] =
    (0 until n).map(i => ChunkWithEmbedding(text(i), vector, i))

  private def search(auth: UserAuthorization, pattern: CollectionPattern): Seq[String] =
    index.query(auth, pattern, vector, topK = 50).toOption.get.flatMap(_.record.content)

  private def rows(docId: String): Long =
    Using.resource(DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      Using.resource(conn.prepareStatement(s"SELECT COUNT(*) FROM $table WHERE metadata->>'docId' = ?")) { stmt =>
        stmt.setString(1, docId)
        Using.resource(stmt.executeQuery()) { rs =>
          rs.next(); rs.getLong(1)
        }
      }
    }

  "A re-ingest" should "replace the document: fewer chunks, and the tightened readableBy on every one" in {
    val path = under("handbook")
    index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true

    index.ingest(path, "handbook", chunks(10, i => s"open section $i")).map(_.size) shouldBe Right(10)
    index.ingest(path, "handbook", chunks(6, i => s"hr section $i"), readableBy = Set(hr)).map(_.size) shouldBe
      Right(6)

    rows("handbook") shouldBe 6
    search(UserAuthorization.Anonymous, CollectionPattern.Exact(path)) shouldBe empty
    search(outsider, CollectionPattern.Exact(path)) shouldBe empty
    search(hrUser, CollectionPattern.Exact(path)).sorted shouldBe (0 until 6).map(i => s"hr section $i").sorted
    index
      .keywordQuery(UserAuthorization.Anonymous, CollectionPattern.Exact(path), "open section", 50, None)
      .map(_.size) shouldBe Right(0)
  }

  it should "keep the copy in another collection, which moveDocument removes" in {
    val public     = under("public")
    val restricted = under("restricted")
    index.collections.create(CollectionConfig.publicLeaf(public)).isRight shouldBe true
    index.collections.create(CollectionConfig.restrictedLeaf(restricted, Set(hr))).isRight shouldBe true

    index.ingest(public, "memo", chunks(3, i => s"memo $i")).isRight shouldBe true

    // ingest into another collection is a second copy
    index.ingest(restricted, "memo", chunks(2, i => s"memo $i")).isRight shouldBe true
    search(outsider, CollectionPattern.Exact(public)) should have size 3

    // moveDocument is a move: the public copy goes in the same transaction
    index.moveDocument(restricted, "memo", chunks(2, i => s"memo $i")).isRight shouldBe true
    rows("memo") shouldBe 2
    search(outsider, CollectionPattern.AllDescendants(root)) shouldBe empty
    search(hrUser, CollectionPattern.Exact(restricted)) should have size 2
  }

  it should "find the document's chunks through the metadata index, not a scan of the collection" in {
    val path = under("bulk")
    index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true
    index.ingest(path, "bulk-7", chunks(5, i => s"bulk 7 part $i")).isRight shouldBe true

    Using.resource(DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        val collectionId =
          Using.resource(stmt.executeQuery(s"SELECT id FROM llm4s_collections WHERE path = '${path.value}'")) { rs =>
            rs.next(); rs.getInt(1)
          }
        // A bulk-loaded collection, the rows as ingest writes them, large enough that a scan is the costly plan
        stmt.execute(s"""
          INSERT INTO $table (id, embedding, embedding_dim, content, metadata, collection_id, readable_by)
          SELECT 'coll-$collectionId-bulk-' || g || '-chunk-0', '[0.1,0.2,0.3]', 3, 'bulk',
                 jsonb_build_object('docId', 'bulk-' || g, 'chunkIndex', '0'), $collectionId, '{}'
          FROM generate_series(1000, 60999) AS g
        """)
        stmt.execute(s"ANALYZE $table")
        def plan(where: String): String =
          Using.resource(stmt.executeQuery(s"EXPLAIN DELETE FROM $table WHERE $where")) { rs =>
            Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).mkString("\n")
          }
        val doc = "metadata @> jsonb_build_object('docId', 'bulk-7'::text)"
        Seq(s"collection_id = $collectionId AND $doc", s"collection_id IS NOT NULL AND $doc").foreach { where =>
          val p = plan(where)
          withClue(p) {
            p should include(s"idx_${table}_metadata")
            (p should not).include("Seq Scan")
          }
        }
      }
    }
    index.ingest(path, "bulk-7", chunks(2, i => s"bulk 7 again $i")).isRight shouldBe true
    rows("bulk-7") shouldBe 2
  }

  it should "leave the old version in place when the new one fails to insert" in {
    val path = under("refused")
    index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true
    index.ingest(path, "kept", chunks(2, i => s"kept $i")).isRight shouldBe true

    // Postgres refuses a NUL in text, after the delete has run: it is rolled back with the insert
    index.ingest(path, "kept", chunks(1, _ => "bad \u0000 text")).isLeft shouldBe true

    rows("kept") shouldBe 2
    search(outsider, CollectionPattern.Exact(path)).sorted shouldBe Seq("kept 0", "kept 1")
  }

  "A failed ingest" should "report the server's error without the id, text or metadata of its row (#4367)" in {
    val path = under("failed")
    index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true

    def error(embedding: Array[Float] = vector, text: String = "CHUNKSECRET", owner: String = "METASECRET"): String =
      index
        .ingest(path, "IDSECRET", Seq(ChunkWithEmbedding(text, embedding, 0)), Map("owner" -> owner))
        .fold(_.formatted, _ => fail("expected the ingest to fail"))

    Seq(
      "NaN not allowed in vector"           -> error(embedding = Array(0.1f, Float.NaN, 0.3f)),
      "invalid byte sequence for encoding"  -> error(text = "CHUNKSECRET\u0000"),
      "unsupported Unicode escape sequence" -> error(owner = "METASECRET\u0000")
    ).foreach { case (serverError, message) =>
      message should include(serverError)
      Seq("IDSECRET", "CHUNKSECRET", "METASECRET").foreach(secret => (message should not).include(secret))
    }
  }

  "A failed write of a collection" should "report the server's error without its metadata (#4367)" in {
    val store = index.collections
    val path  = under("failed-metadata")
    store.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true

    def config(path: CollectionPath, owner: String): CollectionConfig =
      CollectionConfig.publicLeaf(path).copy(metadata = Map("owner" -> owner))

    Seq(
      "unsupported Unicode escape sequence" -> store.create(config(under("failed-create"), "METASECRET\u0000")),
      "violates check constraint"           -> store.create(config(CollectionPath.unsafe("not a path"), "METASECRET")),
      "unsupported Unicode escape sequence" -> store.updateMetadata(path, Map("owner" -> "METASECRET\u0000"))
    ).foreach { case (serverError, result) =>
      val message = result.fold(_.formatted, _ => fail("expected the write to fail"))
      message should include(serverError)
      (message should not).include("METASECRET")
    }
  }
}
