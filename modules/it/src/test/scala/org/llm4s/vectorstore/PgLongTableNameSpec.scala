package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.loader.PgDocumentRegistry
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.security.Secret
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{ Connection, DriverManager }
import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Try, Using }

/**
 * Every Postgres store keeps all of its indexes for a table name of 63 characters, the longest Postgres takes:
 * the derived names fit in its identifiers and stay distinct (#3374).
 *
 * To run:
 * {{{
 * export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 * export PGVECTOR_TEST_PASSWORD=postgres
 * sbt "it/testOnly org.llm4s.vectorstore.PgLongTableNameSpec"
 * }}}
 */
@Docker
class PgLongTableNameSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val url      = sys.env.get("PGVECTOR_TEST_URL").filter(_.nonEmpty)
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = Secret(sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", ""))
  private val counter  = new AtomicLong()

  /** A fresh table name of exactly 63 characters. */
  private def longName(label: String): String = {
    val base = s"lt_${label}_${System.currentTimeMillis()}_${counter.incrementAndGet()}_"
    (base + "x" * 63).take(63)
  }

  private def connect[A](f: Connection => A): A = {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    Using.resource(DriverManager.getConnection(url.get, user, password.reveal))(f)
  }

  private def dataSource(): PGSimpleDataSource = {
    val ds = new PGSimpleDataSource()
    ds.setUrl(url.get)
    ds.setUser(user)
    ds.setPassword(password.reveal)
    ds
  }

  /** The names of `table`'s indexes, as the catalog holds them. */
  private def indexes(table: String): Set[String] =
    connect { conn =>
      Using.resource(conn.prepareStatement("SELECT indexname FROM pg_indexes WHERE tablename = ?")) { stmt =>
        stmt.setString(1, table.toLowerCase)
        Using.resource(stmt.executeQuery()) { rs =>
          val found = ArrayBuffer.empty[String]
          while (rs.next()) found += rs.getString(1)
          found.toSet
        }
      }
    }

  private def tableExists(table: String): Boolean =
    connect { conn =>
      Using.resource(conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) { stmt =>
        stmt.setString(1, table)
        Using.resource(stmt.executeQuery())(rs => rs.next() && rs.getBoolean(1))
      }
    }

  private def drop(tables: String*): Unit =
    Try(
      connect(conn =>
        Using.resource(conn.createStatement())(s => tables.foreach(t => s.execute(s"DROP TABLE IF EXISTS $t CASCADE")))
      )
    )

  "PgVectorStore" should "create every index on a 63-character table, the HNSW ones included" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table = longName("v")
    val store = PgVectorStore(url.get, user, password, table).fold(e => fail(e.formatted), identity)
    val outcome = Try {
      store.upsertBatch(Seq(VectorRecord("a", Array(0.1f, 0.2f, 0.3f)), VectorRecord("b", Array(0.1f, 0.2f)))).value
      store.createHnswIndex().value
      store.createHnswIndex().value // a rebuild replaces each index under the same name
      val names = indexes(table)
      (names should contain).allOf(
        PgIdentifiers.index(table, "_dim"),
        PgIdentifiers.index(table, "_created"),
        PgIdentifiers.index(table, "_metadata"),
        PgIdentifiers.index(table, "_hnsw_3"),
        PgIdentifiers.index(table, "_hnsw_2")
      )
      all(names.map(_.length)) should be <= 63
      store.search(Array(0.1f, 0.2f, 0.3f), 1).value.map(_.record.id) shouldBe Seq("a")
    }
    store.close()
    drop(table)
    outcome.get
  }

  "PgKeywordIndex" should "create its own table and every index for a 63-character base name" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table   = longName("k")
    val keyword = PgIdentifiers.derived("", table, "_keyword")
    val index   = PgKeywordIndex(url.get, user, password, table).fold(e => fail(e.formatted), identity)
    val outcome = Try {
      keyword should not be table
      tableExists(table) shouldBe false // the keyword table is not truncated onto the base name
      index.index(KeywordDocument("d", "long table names keep their indexes")).value
      index.search("indexes", 5).value.map(_.id) shouldBe Seq("d")
      (indexes(keyword) should contain).allOf(
        PgIdentifiers.index(keyword, "_tsv"),
        PgIdentifiers.index(keyword, "_metadata"),
        PgIdentifiers.index(keyword, "_created")
      )
    }
    index.close()
    drop(keyword)
    outcome.get
  }

  it should "open the same tables for a 63-character base name however it is cased" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table   = longName("c")
    val keyword = PgIdentifiers.derived("", table, "_keyword")
    val lower   = PgKeywordIndex(url.get, user, password, table).fold(e => fail(e.formatted), identity)
    val outcome = Try {
      lower.index(KeywordDocument("d", "folded names")).value
      val upper = PgKeywordIndex(url.get, user, password, table.toUpperCase).fold(e => fail(e.formatted), identity)
      Try(upper.get("d").value.map(_.content) shouldBe Some("folded names"))
        .fold(e => { upper.close(); throw e }, _ => upper.close())
      PgKeywordIndex(
        PgKeywordIndex.Config.fromJdbc(url.get, user, password, table.toUpperCase).withLanguage("german")
      ).isLeft shouldBe true
      indexes(keyword).size shouldBe 4 // the primary key and the three, not a second set
    }
    lower.close()
    drop(keyword)
    outcome.get
  }

  it should "move a keyword table Postgres truncated before #3374 to the fitted name, keeping its documents" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table  = longName("m").take(58)
    val legacy = s"${table}_keyword".take(63)
    val fitted = PgIdentifiers.derived("", table, "_keyword")
    legacy should not be fitted
    connect { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        stmt.execute(
          s"CREATE TABLE $legacy (id TEXT PRIMARY KEY, content TEXT NOT NULL, " +
            "content_tsv TSVECTOR GENERATED ALWAYS AS (to_tsvector('english', content)) STORED, " +
            "metadata JSONB DEFAULT '{}', created_at TIMESTAMPTZ DEFAULT NOW())"
        )
        stmt.execute(s"INSERT INTO $legacy (id, content) VALUES ('old', 'written before the fix')")
      }
    }
    val index = PgKeywordIndex(url.get, user, password, table).fold(e => fail(e.formatted), identity)
    val outcome = Try {
      index.get("old").value.map(_.content) shouldBe Some("written before the fix")
      tableExists(legacy) shouldBe false
      tableExists(fitted) shouldBe true
    }
    index.close()
    drop(legacy, fitted)
    outcome.get
  }

  "PgSearchIndex" should "extend a 63-character vectors table with every index and its foreign key, twice" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table = longName("p")
    val ds    = dataSource()
    val index = PgSearchIndex.fromDataSource(ds, table).fold(e => fail(e.formatted), identity)
    val outcome = Try {
      index.initializeSchema().value
      index.initializeSchema().value // the foreign key is found again, not added twice
      (indexes(table) should contain).allOf(
        PgIdentifiers.index(table, "_dim"),
        PgIdentifiers.index(table, "_created"),
        PgIdentifiers.index(table, "_metadata"),
        PgIdentifiers.index(table, "_collection"),
        PgIdentifiers.index(table, "_readable_by"),
        PgIdentifiers.index(table, "_content_fts")
      )
      connect { conn =>
        Using.resource(conn.prepareStatement("SELECT conname FROM pg_constraint WHERE conrelid = to_regclass(?)")) {
          stmt =>
            stmt.setString(1, table)
            Using.resource(stmt.executeQuery()) { rs =>
              val found = ArrayBuffer.empty[String]
              while (rs.next()) found += rs.getString(1)
              found should contain(PgIdentifiers.derived("fk_", table, "_collection"))
            }
        }
      }
    }
    index.close()
    drop(table)
    outcome.get
  }

  "PgDocumentRegistry" should "index a 63-character registry table" in {
    Tier.require(url.isDefined, "PGVECTOR_TEST_URL not set")
    val table    = longName("r")
    val registry = PgDocumentRegistry(url.get, user, password, table).fold(e => fail(e.formatted), identity)
    val outcome  = Try(indexes(table) should contain(PgIdentifiers.index(table, "_source")))
    registry.close()
    drop(table)
    outcome.get
  }
}
