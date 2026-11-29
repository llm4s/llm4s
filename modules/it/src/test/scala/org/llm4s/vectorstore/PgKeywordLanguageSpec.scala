package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{ Connection, DriverManager }
import java.util.concurrent.atomic.AtomicLong
import scala.util.{ Try, Using }

/**
 * `PgKeywordIndex`'s text search configuration (#3026): a custom one is accepted, an unknown one is refused, and a
 * table reopened with another than it was created with is refused rather than silently searched with the wrong one.
 *
 * To run:
 * {{{
 * export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 * export PGVECTOR_TEST_PASSWORD=postgres
 * sbt "it/testOnly org.llm4s.vectorstore.PgKeywordLanguageSpec"
 * }}}
 */
@Docker
class PgKeywordLanguageSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val url      = sys.env.get("PGVECTOR_TEST_URL").filter(_.nonEmpty)
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = Secret(sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", ""))
  private val run      = System.currentTimeMillis()
  private val counter  = new AtomicLong()

  private def name(label: String): String = s"lang_${label}_${run}_${counter.incrementAndGet()}"

  private def connect[A](f: Connection => A): A = {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    Using.resource(DriverManager.getConnection(url.get, user, password.reveal))(f)
  }

  private def execute(sql: String*): Unit =
    connect(conn => Using.resource(conn.createStatement())(stmt => sql.foreach(s => stmt.execute(s))))

  private def dataSource(): PGSimpleDataSource = {
    val ds = new PGSimpleDataSource()
    ds.setUrl(url.get)
    ds.setUser(user)
    ds.setPassword(password.reveal)
    ds
  }

  /** Runs `f` over `base`'s keyword index tables, dropping them afterwards. */
  private def withTables(base: String, extra: String*)(f: => Unit): Unit = {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val outcome = Try(f)
    Try(execute((s"DROP TABLE IF EXISTS ${base}_keyword" +: extra)*))
    outcome.get
  }

  private def open(base: String, language: String): Either[String, PgKeywordIndex] =
    PgKeywordIndex(PgKeywordIndex.Config.fromJdbc(url.get, user, password, base).withLanguage(language)).left
      .map(_.message)

  "PgKeywordIndex" should "refuse to reopen a table with another language than it was created with" in {
    val base = name("mismatch")
    withTables(base) {
      open(base, "english").value.close()
      val refused = open(base, "german").left.value
      refused should include("'english'")
      refused should include("'german'")
      open(base, "English").value.close() // the same configuration, however it is cased
    }
  }

  it should "check a differently cased table name against the table Postgres folds it to" in {
    val base = name("cased")
    withTables(base) {
      open(base, "english").value.close()
      val upper   = base.toUpperCase
      val refused = open(upper, "german").left.value
      refused should include("'english'")
      val same = open(upper, "english").value
      same.index(KeywordDocument("d", "cased names")).value
      same.close()
      open(base, "english").value.get("d").value.map(_.content) shouldBe Some("cased names")
    }
  }

  it should "refuse a language the database has no configuration for, naming it" in {
    val base = name("unknown")
    withTables(base) {
      open(base, "no_such_config").left.value should include("no text search configuration 'no_such_config'")
    }
  }

  it should "search with a custom configuration, schema-qualified or not" in {
    val base   = name("custom")
    val schema = name("schema")
    val config = name("cfg")
    val other  = name("othercfg")
    val ddl = Seq(
      s"CREATE SCHEMA $schema",
      s"CREATE TEXT SEARCH CONFIGURATION $config (COPY = pg_catalog.simple)",
      s"CREATE TEXT SEARCH CONFIGURATION $schema.$other (COPY = pg_catalog.english)"
    )
    val qualified = name("qualified")
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    execute(ddl*)
    val outcome = Try {
      withTables(base) {
        val index = open(base, config).value
        index.index(KeywordDocument("d", "the stopwords are kept by simple")).value
        index.search("the", 5).value.map(_.id) shouldBe Seq("d")
        index.close()
        open(base, "english").left.value should include(s"'$config'")
      }
      withTables(qualified) {
        val index = open(qualified, s"$schema.$other").value
        index.index(KeywordDocument("q", "running searches")).value
        index.search("run", 5).value.map(_.id) shouldBe Seq("q")
        index.close()
        open(qualified, s"$schema.$other").value.close()
      }
    }
    Try(execute(s"DROP TEXT SEARCH CONFIGURATION IF EXISTS $config", s"DROP SCHEMA IF EXISTS $schema CASCADE"))
    outcome.get
  }

  "HybridSearcher.pgvectorShared" should "open the keyword index with the language given" in {
    val keyword = name("hybrid")
    val vectors = name("hybridvec")
    withTables(keyword, vectors) {
      val german = HybridSearcher
        .pgvectorShared(url.get, user, password, vectors, keyword, language = "german")
        .fold(e => fail(e.formatted), identity)
      german.close()
      HybridSearcher.pgvectorShared(url.get, user, password, vectors, keyword).left.value.message should include(
        "'german'"
      )
      val ds = dataSource()
      HybridSearcher
        .pgvectorShared(ds, vectors, keyword, FusionStrategy.default, "german")
        .fold(e => fail(e.formatted), identity)
        .close()
      HybridSearcher.pgvectorShared(ds, vectors, keyword).isLeft shouldBe true
    }
  }
}
