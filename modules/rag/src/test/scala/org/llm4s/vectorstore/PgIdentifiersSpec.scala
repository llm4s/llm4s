package org.llm4s.vectorstore

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The names derived from a Postgres table name fit in 63 bytes and stay distinct (#3374). */
class PgIdentifiersSpec extends AnyFlatSpec with Matchers {

  private val longest = "t" * 63

  /** Every name the Postgres stores derive from one table name, as they derive them. */
  private def derivedNames(table: String): Seq[String] = {
    val keyword = PgIdentifiers.derived("", table, "_keyword")
    Seq(
      PgIdentifiers.index(table, "_dim"),
      PgIdentifiers.index(table, "_created"),
      PgIdentifiers.index(table, "_metadata"),
      PgIdentifiers.index(table, "_hnsw"),
      PgIdentifiers.index(table, "_hnsw_768"),
      PgIdentifiers.index(table, "_hnsw_768_new"),
      PgIdentifiers.index(table, "_hnsw_1536"),
      PgIdentifiers.index(table, "_collection"),
      PgIdentifiers.index(table, "_readable_by"),
      PgIdentifiers.index(table, "_content_fts"),
      PgIdentifiers.index(table, "_source"),
      PgIdentifiers.derived("fk_", table, "_collection"),
      keyword,
      PgIdentifiers.index(keyword, "_tsv"),
      PgIdentifiers.index(keyword, "_metadata"),
      PgIdentifiers.index(keyword, "_created")
    )
  }

  "PgIdentifiers.derived" should "keep a name that fits, so existing indexes are still found" in {
    PgIdentifiers.index("documents", "_dim") shouldBe "idx_documents_dim"
    PgIdentifiers.derived("", "documents", "_keyword") shouldBe "documents_keyword"
    val fits = "a" * 55
    PgIdentifiers.index(fits, "_dim") shouldBe s"idx_${fits}_dim"
    PgIdentifiers.index(fits, "_dim").length shouldBe 63
  }

  it should "fit every name derived from a 63-character table name, each one distinct" in {
    val names = derivedNames(longest)
    all(names.map(_.length)) should be <= 63
    names.distinct shouldBe names
    names.foreach(_ should fullyMatch.regex("[a-z_][a-z0-9_]*"))
  }

  it should "fit and keep apart the names of every table length up to 63" in {
    (1 to 63).foreach { n =>
      val names = derivedNames("x" * n)
      withClue(s"table of $n characters: ") {
        all(names.map(_.length)) should be <= 63
        names.distinct shouldBe names
        // nor do they collide once Postgres truncates them: they are already within its limit
        names.map(_.take(63)).distinct shouldBe names
      }
    }
  }

  it should "keep the suffix whole and name the table by a prefix and a hash" in {
    val name = PgIdentifiers.index(longest, "_metadata")
    name should startWith("idx_ttt")
    name should endWith("_metadata")
    name should fullyMatch.regex("idx_t+_[0-9a-f]{8}_metadata")
  }

  it should "give two long tables that share a prefix different names" in {
    val a = "shared_prefix_" + "a" * 49
    val b = "shared_prefix_" + "a" * 48 + "b"
    PgIdentifiers.index(a, "_dim") should not be PgIdentifiers.index(b, "_dim")
    PgIdentifiers.derived("", a, "_keyword") should not be PgIdentifiers.derived("", b, "_keyword")
  }

  it should "derive one name for a table however its unquoted name is cased, as Postgres folds it" in {
    val upper = "Docs_" + "x" * 58
    PgIdentifiers.index(upper, "_dim").toLowerCase shouldBe PgIdentifiers.index(upper.toLowerCase, "_dim")
  }

  it should "be stable across releases: the hash is the first 8 hex digits of the table name's SHA-256" in {
    // pinned: a change here would leave every long table's indexes behind under their old names
    PgIdentifiers.index(longest, "_dim") shouldBe "idx_" + "t" * 46 + "_fe60147e_dim"
  }

  "PgVectorTableSchema.statements" should "create three distinct indexes for a 63-character table" in {
    val created = PgVectorTableSchema
      .statements(longest)
      .collect { case s if s.startsWith("CREATE INDEX IF NOT EXISTS ") => s.split(' ')(5) }
    created should have size 3
    created.distinct should have size 3
    all(created.map(_.length)) should be <= 63
  }
}
