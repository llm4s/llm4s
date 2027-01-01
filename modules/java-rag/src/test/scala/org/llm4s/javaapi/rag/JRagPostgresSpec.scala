package org.llm4s.javaapi.rag

import com.zaxxer.hikari.HikariDataSource
import org.llm4s.javaapi.{ LlmErrorKind, LlmResult }
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters.*

/**
 * The PostgreSQL store of `JRag` (#4501), without a server: the tables it creates, whose the connection pool is, and
 * what it refuses. What a pipeline stores and finds in a real database is `JRagPostgresIntegrationSpec` (`modules/it`).
 */
class JRagPostgresSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  import RagFakes.*

  private val Tables = List("docs", "docs_keyword", "docs_registry")

  private def build(store: JRagStore): LlmResult[JRag] = JRagPostgresCheck.build(embeddings(), store)

  "JRag.postgres" should "keep vectors, keywords and synced documents in three tables, and close the pool it opened" in {
    val db  = new StubPostgres("own")
    val rag = build(JRag.postgres(db.url, "ayla", "pw", "docs")).get()
    db.tables shouldBe Tables
    db.credentials shouldBe ("ayla", "pw")
    db.openConnections should be > 0
    rag.close()
    db.openConnections shouldBe 0
  }

  it should "use the application's DataSource and leave it open" in {
    val db = new StubPostgres("shared")
    db.withPool { pool =>
      build(JRag.postgres(pool, "docs")).get().close()
      db.tables shouldBe Tables
      pool.isClosed shouldBe false
    }
  }

  it should "refuse a DataSource with auto-commit off, before it creates a table" in {
    val db = new StubPostgres("no-auto-commit")
    db.withPool { pool =>
      pool.setAutoCommit(false)
      val error = build(JRag.postgres(pool, "docs")).getError()
      error.getKind shouldBe LlmErrorKind.CONFIGURATION
      error.getMessage should startWith("JRag.postgres needs a DataSource with auto-commit on, and this one has it off")
      db.statements shouldBe Nil
      // the connection it looked at went back to the pool
      pool.getHikariPoolMXBean.getActiveConnections shouldBe 0
      pool.isClosed shouldBe false
    }
  }

  it should "fit the third table's name into PostgreSQL's 63 characters" in {
    val (db, table) = (new StubPostgres("long"), "t" * 63)
    build(JRag.postgres(db.url, "u", "", table)).get().close()
    db.tables should have size 3
    db.tables.distinct should have size 3
    db.tables.foreach(_.length should be <= 63)
  }

  it should "close the pool it opened when a table cannot be created, or a later step of the build fails" in {
    val refusing = new StubPostgres("refusing", refuse = Some("docs_registry"))
    build(JRag.postgres(refusing.url, "u", "pw", "docs")).getError().getMessage should include("refused: docs_registry")
    refusing.connections should be > 0
    refusing.openConnections shouldBe 0

    val later = new StubPostgres("later")
    val store = JRag.postgres(later.url, "u", "pw", "docs")
    // a reranker that asks the chat client, and no chat client
    val built = JRag.builder().embeddings(embeddings()).store(store).reranker(JRagReranker.llm()).build()
    built.isSuccess shouldBe false
    later.tables shouldBe Tables
    later.openConnections shouldBe 0
  }

  it should "report a database it cannot reach, without the password its URL carries" in {
    val db    = new StubPostgres("down?password=url-pa55word", refuse = Some(""))
    val error = build(JRag.postgres(db.url, "u", "pw", "docs")).getError()
    error.getMessage should include("Failed to create connection pool")
    (error.getMessage should not).include("url-pa55word")

    new StubPostgres("shared-down", refuse = Some("")).withPool { pool =>
      build(JRag.postgres(pool, "docs")).getError().getMessage should include("Failed to connect to PostgreSQL: ")
    }
  }

  it should "refuse a missing value and a name that is not a table's, before it connects" in {
    val db = new StubPostgres("untouched")
    db.withPool { pool =>
      val log     = JRagPostgresCheck.invalidStores(embeddings(), db.url, pool).asScala.toList
      val missing = (field: String) => s"VALIDATION:Field 'store $field' is required"
      log.init shouldBe List(
        missing("jdbcUrl"),
        missing("jdbcUrl"),
        missing("user"),
        missing("password"),
        missing("table"),
        missing("dataSource"),
        missing("table")
      )
      log.last should startWith("VALIDATION:Field 'store table' is invalid: ")
    }
    db.connections shouldBe 0
  }

  "A PostgreSQL JRagStore" should "compare by value, and name only its table" in {
    val store = JRag.postgres("jdbc:postgresql://db/app?password=url-pa55word", "ayla", "pa55word", "docs")
    store shouldBe JRag.postgres("jdbc:postgresql://db/app?password=url-pa55word", "ayla", "pa55word", "docs")
    store.hashCode shouldBe JRag
      .postgres("jdbc:postgresql://db/app?password=url-pa55word", "ayla", "pa55word", "docs")
      .hashCode
    store should not be JRag.postgres("jdbc:postgresql://db/app?password=url-pa55word", "ayla", "pa55word", "other")
    store.toString shouldBe "JRagStore(postgres docs)"
    store.isInMemory shouldBe false
    store.file.isPresent shouldBe false

    val pool = new HikariDataSource()
    JRag.postgres(pool, "docs") shouldBe JRag.postgres(pool, "docs")
    JRag.postgres(pool, "docs") should not be store
    JRag.postgres(pool, "docs").toString shouldBe "JRagStore(postgres docs)"
  }
}
