package org.llm4s.vectorstore

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PgVectorTableSchemaSpec extends AnyFlatSpec with Matchers {

  private val statements = PgVectorTableSchema.statements("my_vectors")

  private def created(statements: Seq[String]): Seq[String] =
    statements.flatMap("CREATE INDEX IF NOT EXISTS (\\S+)".r.findFirstMatchIn(_).map(_.group(1)))

  private def indexOf(fragment: String): Int = {
    val i = statements.indexWhere(_.contains(fragment))
    withClue(s"no statement contains '$fragment': ") {
      i should be >= 0
    }
    i
  }

  "PgVectorTableSchema.statements" should "enable pgvector before creating the table" in {
    statements.head shouldBe "CREATE EXTENSION IF NOT EXISTS vector"
    indexOf("CREATE TABLE IF NOT EXISTS my_vectors") shouldBe 1
  }

  it should "define created_at in the table so a fresh table can be indexed on it" in {
    val create = PgVectorTableSchema.createTable("my_vectors")
    create should include("created_at TIMESTAMPTZ DEFAULT NOW()")
    create should include("embedding_dim INTEGER NOT NULL")
    create should include("content TEXT,")
    (create should not).include("content TEXT NOT NULL")
  }

  it should "add created_at to an existing table before indexing it" in {
    val add   = indexOf("ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ DEFAULT NOW()")
    val index = indexOf("idx_my_vectors_created ON my_vectors (created_at)")
    add should be < index
  }

  it should "only alter the table when the column is missing or constrained" in {
    val add = PgVectorTableSchema.addCreatedAt("my_vectors")
    add should include("to_regclass('my_vectors')")
    add should include("a.attname = 'created_at'")
    add should include("IF NOT FOUND THEN")
    // The catalog check can race between replicas; the ALTER itself must also be idempotent.
    add should include("ALTER TABLE my_vectors ADD COLUMN IF NOT EXISTS created_at")

    val relax = PgVectorTableSchema.dropContentNotNull("my_vectors")
    relax should include("a.attname = 'content'")
    relax should include("IF FOUND AND is_not_null THEN")
    relax should include("ALTER TABLE my_vectors ALTER COLUMN content DROP NOT NULL")
  }

  it should "emit PL/pgSQL blocks with single dollar-quote delimiters" in {
    val add = PgVectorTableSchema.addCreatedAt("my_vectors")
    add should startWith("DO $$\n")
    add should endWith("END $$")
    (add should not).include("$$$$")
  }

  it should "be idempotent: every statement is guarded" in {
    statements.foreach { sql =>
      withClue(sql) {
        (sql.contains("IF NOT EXISTS") || sql.startsWith("DO $$")) shouldBe true
      }
    }
  }

  it should "name every index after the table" in {
    created(statements) shouldBe Seq(
      "idx_my_vectors_dim",
      "idx_my_vectors_created",
      "idx_my_vectors_metadata"
    )
  }

  // #3374: the names come from core's PgIdentifiers
  "PgVectorTableSchema.statements" should "create three distinct indexes for a 63-character table" in {
    val names = created(PgVectorTableSchema.statements("t" * 63))
    names should have size 3
    names.distinct should have size 3
    all(names.map(_.length)) should be <= 63
  }
}
