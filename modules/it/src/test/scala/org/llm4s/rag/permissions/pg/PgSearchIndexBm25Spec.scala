package org.llm4s.rag.permissions.pg

import com.zaxxer.hikari.HikariDataSource
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.vectorstore._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ Await, Future }
import scala.util.Using

/**
 * BM25 through [[PgSearchIndex]]. Needs PostgreSQL 17+ with pgvector and pg_textsearch: set PGTEXTSEARCH_TEST_URL
 * (and PGVECTOR_USER, PGVECTOR_PASSWORD).
 */
@Docker
class PgSearchIndexBm25Spec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with Eventually {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, 100.millis)

  private val url      = sys.env.get("PGTEXTSEARCH_TEST_URL")
  private val user     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val password = sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres")
  private val table    = "test_bm25_vectors"
  private val root     = PgSuiteCleanup.runRoot("pg-bm25")

  // one connection, so that the test can look at what the searches left on it
  private val pool = new HikariDataSource()

  // any-word full-text search and BM25, over the same table
  private var indexes: Option[(PgSearchIndex, PgSearchIndex)] = None

  private def ok[A](result: org.llm4s.types.Result[A]): A = result.fold(e => fail(e.message), identity)

  override def beforeAll(): Unit = {
    super.beforeAll()
    url.foreach { u =>
      PgSuiteCleanup.dropOwnTables(u, user, Secret(password), Seq(table))
      pool.setJdbcUrl(u)
      pool.setUsername(user)
      pool.setPassword(password)
      pool.setMaximumPoolSize(1)
      // BM25 must not depend on the connection's configuration
      pool.setConnectionInitSql("SET default_text_search_config = 'simple'")

      val options  = PgKeywordSearchOptions().withMatching(KeywordMatch.AnyTerm)
      val fullText = ok(PgSearchIndex.fromDataSource(pool, table, options))
      ok(fullText.initializeSchema())
      ok(fullText.collections.create(CollectionConfig.publicParent(root)))
      // written before the BM25 index exists, as on an existing deployment
      val existing = CollectionPath.unsafe(s"${root.value}/existing")
      ok(fullText.collections.create(CollectionConfig.publicLeaf(existing)))
      ok(fullText.ingest(existing, "old", chunk("an older narwhal record")))

      val bm25 = ok(fullText.withKeywordEngine(PgKeywordEngine.Bm25()))
      ok(bm25.initializeSchema())
      indexes = Some((fullText, bm25))
    }
  }

  override def afterAll(): Unit = {
    for {
      (fullText, _) <- indexes
      u             <- url
    } PgSuiteCleanup.removeOwn(fullText, root, u, user, Secret(password), Seq(table))
    pool.close()
    super.afterAll()
  }

  private def both: (PgSearchIndex, PgSearchIndex) = {
    Tier.require(indexes.isDefined, "PGTEXTSEARCH_TEST_URL not set")
    indexes.get
  }
  private def index: PgSearchIndex = both._2

  private def chunk(text: String, vector: Array[Float] = Array(0.1f, 0.2f, 0.3f)) =
    Seq(ChunkWithEmbedding(text, vector, 0))

  private def leaf(name: String): CollectionPath = {
    val path = CollectionPath.unsafe(s"${root.value}/$name")
    ok(index.collections.create(CollectionConfig.publicLeaf(path)))
    path
  }

  private def search(
    path: CollectionPath,
    query: String,
    auth: UserAuthorization = UserAuthorization.Admin,
    filter: Option[MetadataFilter] = None,
    by: PgSearchIndex = index
  ) = ok(by.keywordQuery(auth, CollectionPattern.Exact(path), query, 10, filter))

  "BM25 keyword search" should "cover rows written before its index was built, stemmed as english" in {
    val path = CollectionPath.unsafe(s"${root.value}/existing")
    search(path, "narwhals").map(_.content) shouldBe Seq("an older narwhal record")
  }

  it should "give topK to a caller who may read few of the matching chunks" in {
    val path   = leaf("permissions")
    val reader = ok(index.principals.getOrCreate(ExternalPrincipal.User("bm25-reader@example.com")))
    val other  = ok(index.principals.getOrCreate(ExternalPrincipal.User("bm25-other@example.com")))
    (1 to 1000).foreach { i =>
      ok(index.ingest(path, s"hidden-$i", chunk("walrus walrus walrus"), Map.empty[String, String], Set(other)))
    }
    (1 to 10).foreach { i =>
      ok(
        index.ingest(
          path,
          s"mine-$i",
          chunk(s"a walrus seen near the harbour $i"),
          Map.empty[String, String],
          Set(reader)
        )
      )
    }

    val hits = search(path, "walrus", UserAuthorization.forUser(reader, Set.empty))
    hits should have size 10
    all(hits.map(_.content)) should startWith("a walrus")
    all(hits.map(_.score)) should be > 0.0
  }

  it should "give topK under a selective metadata filter" in {
    val path = leaf("filtered")
    (1 to 200).foreach(i => ok(index.ingest(path, s"de-$i", chunk("otter otter otter"), Map("lang" -> "de"))))
    (1 to 10).foreach { i =>
      ok(index.ingest(path, s"en-$i", chunk(s"an otter seen by the river $i"), Map("lang" -> "en")))
    }

    val hits = search(path, "otter", filter = Some(MetadataFilter.Equals("lang", "en")))
    hits should have size 10
    all(hits.map(_.content)) should startWith("an otter")
  }

  it should "match what any-word full-text search matches, phrases and exclusions included" in {
    val path = leaf("syntax")
    Seq(
      "the golden kestrel hunts",
      "a kestrel over a golden field",
      "an osprey fishing",
      "an osprey near a kestrel",
      "a state-of-the-art nest",
      "nothing relevant here"
    ).zipWithIndex.foreach { case (text, i) => ok(index.ingest(path, s"s-$i", chunk(text))) }

    Seq(
      "kestrel",
      "\"golden kestrel\"",
      "\"golden kestrel\" osprey",
      "kestrel -golden",
      "kestrel osprey -\"golden field\"",
      "kestrel or osprey -fishing",
      "state-of-the-art",
      "the \"golden kestrel",
      "-kestrel",
      "the"
    ).foreach { query =>
      withClue(s"query $query: ") {
        search(path, query).map(_.content).toSet shouldBe search(path, query, by = both._1).map(_.content).toSet
      }
    }
  }

  it should "apply every exclusion, however many there are" in {
    val path = leaf("exclusions")
    ok(index.ingest(path, "both", chunk("walrus zebra")))
    ok(index.ingest(path, "alone", chunk("walrus alone")))

    val excluded = (1 to 64).map(i => s"-w$i").mkString(" ")
    search(path, s"walrus $excluded -zebra").map(_.content) shouldBe Seq("walrus alone")
  }

  it should "rank the chunk with the rarer word higher" in {
    val path = leaf("rarity")
    ok(index.ingest(path, "rare", chunk("tamarind banana")))
    (1 to 9).foreach(i => ok(index.ingest(path, s"common-$i", chunk("quince banana"))))

    search(path, "quince tamarind").head.content shouldBe "tamarind banana"
  }

  it should "have its index removed by dropSchema" in {
    Tier.require(url.isDefined, "PGTEXTSEARCH_TEST_URL not set")
    // dropSchema drops the permission tables every suite shares, so this runs in a database of its own
    val database = s"llm4s_bm25_reset_${System.currentTimeMillis()}"
    val own      = url.get.replaceFirst("(//[^/]+/)[^?]+", "$1" + database)

    def run[A](jdbcUrl: String)(f: java.sql.Statement => A): A =
      Using.resource(java.sql.DriverManager.getConnection(jdbcUrl, user, password)) { conn =>
        Using.resource(conn.createStatement())(f)
      }
    def indexExists(): Boolean = run(own) { stmt =>
      Using.resource(stmt.executeQuery("SELECT to_regclass('idx_reset_vectors_content_bm25') IS NOT NULL")) { rs =>
        rs.next() && rs.getBoolean(1)
      }
    }

    run(url.get)(_.execute(s"CREATE DATABASE $database"))
    try {
      val base = ok(PgSearchIndex.fromJdbcUrl(own, user, Secret(password), "reset_vectors"))
      try {
        ok(ok(base.withKeywordEngine(PgKeywordEngine.Bm25())).initializeSchema())
        indexExists() shouldBe true
        ok(base.dropSchema())
        indexExists() shouldBe false
      } finally base.close()
    } finally {
      run(url.get)(_.execute(s"DROP DATABASE IF EXISTS $database WITH (FORCE)"))
      ()
    }
  }

  it should "let the schema be initialised again while an HNSW index builds concurrently (#4354)" in {
    val path = leaf("concurrent")
    ok(index.ingest(path, "doc", chunk("a plover")))

    // its own pool: the build and the initialisation need a connection each
    val base = ok(PgSearchIndex.fromJdbcUrl(url.get, user, Secret(password), table))
    try {
      val bm25 = ok(base.withKeywordEngine(PgKeywordEngine.Bm25()))
      Using.resource(java.sql.DriverManager.getConnection(url.get, user, password)) { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          conn.setAutoCommit(false)
          stmt.execute(s"LOCK TABLE $table IN ROW EXCLUSIVE MODE")
          val build = Future(base.createHnswIndex(3, m = 16, efConstruction = 64, concurrently = true))
          eventually(buildWaiting() shouldBe true)
          // waiting for a lock on the table here would be a deadlock with the build
          Await.result(Future(bm25.initializeSchema()), 20.seconds) shouldBe Right(())
          build.isCompleted shouldBe false
          conn.commit()
          Await.result(build, 30.seconds) shouldBe Right(())
        }
      }
    } finally base.close()
  }

  private def buildWaiting(): Boolean =
    Using.resource(java.sql.DriverManager.getConnection(url.get, user, password)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        Using.resource(
          stmt.executeQuery(
            "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = current_database() " +
              "AND query LIKE 'CREATE INDEX CONCURRENTLY%' AND wait_event_type = 'Lock')"
          )
        )(rs => rs.next() && rs.getBoolean(1))
      }
    }

  it should "follow a re-ingest, a move and a delete" in {
    val from = leaf("from")
    val to   = leaf("to")

    ok(index.ingest(from, "doc", chunk("first pelican draft")))
    ok(index.ingest(from, "doc", chunk("second flamingo draft")))
    search(from, "pelican") shouldBe empty
    search(from, "flamingo") should have size 1

    ok(index.moveDocument(to, "doc", chunk("second flamingo draft")))
    search(from, "flamingo") shouldBe empty
    search(to, "flamingo") should have size 1

    ok(index.deleteDocument(to, "doc"))
    search(to, "flamingo") shouldBe empty
  }

  it should "give scores that work with RRF and weighted fusion" in {
    val path  = leaf("fusion")
    val query = Array(1.0f, 0.0f, 0.0f)
    ok(index.ingest(path, "best", chunk("lynx lynx", query)))
    ok(index.ingest(path, "weak", chunk("a lynx among many other animals in the forest", Array(0.0f, 1.0f, 0.0f))))

    val keyword = search(path, "lynx")
    val vector  = ok(index.query(UserAuthorization.Admin, CollectionPattern.Exact(path), query, 10))

    Seq(FusionStrategy.RRF(), FusionStrategy.WeightedScore(0.5, 0.5)).foreach { strategy =>
      HybridFusion.fuse(strategy, vector, keyword, 10).head.content shouldBe "lynx lynx"
    }
  }

  it should "never become a server-side prepared statement, however often it runs" in {
    val path = leaf("prepared")
    ok(index.ingest(path, "doc", chunk("a heron")))
    (1 to 20).foreach(_ => search(path, "heron") should have size 1)

    Using.resource(pool.getConnection()) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        val sql = "SELECT count(*) FROM pg_prepared_statements WHERE statement LIKE '%<@>%' " +
          "AND statement NOT LIKE '%pg_prepared_statements%'"
        Using.resource(stmt.executeQuery(sql)) { rs =>
          rs.next()
          rs.getInt(1) shouldBe 0
        }
      }
    }
  }

  it should "refuse an existing index with other options, and options out of range" in {
    ok(both._1.withKeywordEngine(PgKeywordEngine.Bm25().withK1(2.0))).initializeSchema().isLeft shouldBe true
    both._1.withKeywordEngine(PgKeywordEngine.Bm25().withB(2.0)).isLeft shouldBe true
  }

  "The pg_textsearch version check" should "accept 1.6.1 and later only" in {
    Seq("1.6.1", "1.7.0", "2.0.0-dev").map(Bm25Backend.supported) shouldBe Seq(true, true, true)
    Seq("1.5.1", "1.6.0", "0.9.9", "unknown").map(Bm25Backend.supported) shouldBe Seq(false, false, false, false)
  }

  "A database without pg_textsearch" should "fail at startup with a message" in {
    val plain = sys.env.get("PGVECTOR_TEST_URL")
    assume(plain.isDefined, "PGVECTOR_TEST_URL is not set")
    val table = "test_bm25_missing_vectors"
    val base  = ok(PgSearchIndex.fromJdbcUrl(plain.get, user, Secret(password), table))
    try {
      val available = Using.resource(java.sql.DriverManager.getConnection(plain.get, user, password)) { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          Using.resource(stmt.executeQuery("SELECT 1 FROM pg_available_extensions WHERE name = 'pg_textsearch'"))(
            _.next()
          )
        }
      }
      assume(!available, "this database has pg_textsearch")
      ok(base.initializeSchema())
      val result = ok(base.withKeywordEngine(PgKeywordEngine.Bm25())).initializeSchema()
      result.left.map(_.message).left.getOrElse("") should include("BM25 keyword search is not available")
    } finally {
      base.close()
      PgSuiteCleanup.dropOwnTables(plain.get, user, Secret(password), Seq(table))
    }
  }
}
