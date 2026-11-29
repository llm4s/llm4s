package org.llm4s.agent.memory

import org.llm4s.agent.memory.testkit.MemoryContractCases
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.vectorstore.PgIdentifiers
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicLong

/**
 * `PostgresMemoryStore` keeps every index and companion table for a table name of 63 characters, the longest
 * PostgreSQL takes: the derived names fit in its identifiers and stay distinct (#3382). An index an older release
 * created under a name PostgreSQL truncated is renamed to its fitted name, not duplicated.
 *
 * Tier 2 (`@Docker`), enabled as `PostgresMemoryStoreSpec` is: `POSTGRES_TEST_ENABLED=true`.
 */
@Docker
class PostgresMemoryStoreLongTableNameSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val db = PostgresContractDb

  private val counter = new AtomicLong()

  /** A fresh table name of exactly `length` characters. */
  private def name(length: Int): String = {
    val base = s"mlt_${System.currentTimeMillis()}_${counter.incrementAndGet()}_"
    (base + "x" * length).take(length)
  }

  private def indexes(table: String): Set[String] =
    db.query(
      table,
      s"SELECT string_agg(indexname, ',') FROM pg_indexes WHERE tablename = '${table.toLowerCase}' " +
        "AND indexname LIKE 'idx%'"
    ).fold(Set.empty[String])(_.split(',').toSet)

  private def exists(table: String): Boolean =
    db.query(table, s"SELECT to_regclass('${table.toLowerCase}')::text").isDefined

  private val suffixes = Seq("_type", "_created", "_metadata", "_conversation", "_embedding")

  private def dropAll(table: String): Unit = {
    db.drop(table)
    Seq(PgIdentifiers.derived("", table, "_applied"), PgIdentifiers.derived("", table, "_fences"))
      .foreach(t => scala.util.Try(db.execute(table, s"DROP TABLE IF EXISTS $t")))
  }

  "A PostgresMemoryStore on a 63-character table" should "create every index and companion table, all distinct" in {
    Tier.require(db.isEnabled, "POSTGRES_TEST_ENABLED=true not set")
    val table = name(63)
    table.length shouldBe 63
    MemoryContractCases.after(dropAll(table)) {
      val store = PostgresMemoryStore(db.config(table, dimensions = Some(3))).fold(e => fail(e.message), identity)
      MemoryContractCases.after(store.close()) {
        indexes(table) shouldBe suffixes.map(s => PgIdentifiers.index(table, s).toLowerCase).toSet
        indexes(table).foreach(_.length should be <= PgIdentifiers.MaxLength)
        exists(PgIdentifiers.derived("", table, "_applied")) shouldBe true
        exists(PgIdentifiers.derived("", table, "_fences")) shouldBe true
        val write = store.applyAtomically(
          AppliedWriteKey("s", "k"),
          1,
          Seq(Memory.userFact("fact").withEmbedding(Array(1f, 0f, 0f))),
          Nil,
          MemoryBounds(maxMemories = 5)
        )
        write.value._2.added should have size 1
        store.appliedWriteCount.value shouldBe 1
      }
      // and opening it again changes nothing
      val again = PostgresMemoryStore(db.config(table, dimensions = Some(3))).fold(e => fail(e.message), identity)
      MemoryContractCases.after(again.close())(indexes(table) should have size suffixes.size.toLong)
    }
  }

  "A table whose index names PostgreSQL truncated" should "have its indexes renamed to the fitted names, once" in {
    Tier.require(db.isEnabled, "POSTGRES_TEST_ENABLED=true not set")
    // 50 characters: `idx_<table>_conversation` is 67, which an older release left to PostgreSQL to truncate
    val table = name(50)
    MemoryContractCases.after(dropAll(table)) {
      val first = PostgresMemoryStore(db.config(table)).fold(e => fail(e.message), identity)
      first.close()
      // put the conversation index back under the name an older release gave it
      val fitted = PgIdentifiers.index(table, "_conversation")
      db.execute(
        table,
        s"DROP INDEX $fitted",
        s"CREATE INDEX idx_${table}_conversation ON $table ((metadata->>'conversation_id'))"
      )
      indexes(table) should contain(PgIdentifiers.truncated(s"idx_${table}_conversation").toLowerCase)
      val again = PostgresMemoryStore(db.config(table)).fold(e => fail(e.message), identity)
      MemoryContractCases.after(again.close()) {
        indexes(table) shouldBe suffixes.init.map(s => PgIdentifiers.index(table, s).toLowerCase).toSet
      }
    }
  }

  "A name that fits" should "be the plain name, as before" in {
    PgIdentifiers.index("agent_memories", "_conversation") shouldBe "idx_agent_memories_conversation"
    PgIdentifiers.derived("", "agent_memories", "_applied") shouldBe "agent_memories_applied"
    PostgresMemoryStore.renameTruncatedIndex("agent_memories", "_type") shouldBe "SELECT 1"
  }
}
