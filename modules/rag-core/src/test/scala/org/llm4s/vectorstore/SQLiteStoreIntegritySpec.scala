package org.llm4s.vectorstore

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.{ Executors, TimeUnit }
import scala.concurrent.duration.*
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.Using

/**
 * #3007: the SQLite stores serialise their one connection, drop the FTS table nothing read, score only rows of the
 * query's dimension, and bind id lists in chunks. Runs on Windows with the rest of `rag` (SQLite files and locks).
 */
class SQLiteStoreIntegritySpec extends AnyFlatSpec with Matchers with EitherValues {

  private def rec(id: String, embedding: Array[Float]) = VectorRecord(id, embedding, Some(s"text of $id"))

  "SQLiteVectorStore" should "keep every batch whole when several threads write at once" in {
    val store              = SQLiteVectorStore.inMemory().value
    val pool               = Executors.newFixedThreadPool(8)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    val writes = (0 until 40).map { batch =>
      Future(store.upsertBatch((0 until 25).map(i => rec(s"b$batch-$i", Array(1f, i.toFloat, 0f)))))
    }
    val results = Await.result(Future.sequence(writes), 60.seconds)
    pool.shutdown()
    pool.awaitTermination(10, TimeUnit.SECONDS)
    results.foreach(_ shouldBe Right(()))
    store.count().value shouldBe 1000L
    store.close()
  }

  it should "drop the FTS table an earlier version created, and write no copy of the content" in {
    val dir  = Files.createTempDirectory("llm4s-sqlite-integrity")
    val path = dir.resolve("old.db").toString
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$path")) { conn =>
      Using.resource(conn.createStatement())(
        _.execute("CREATE VIRTUAL TABLE vectors_fts USING fts5(id UNINDEXED, content)")
      )
    }
    val store = SQLiteVectorStore(path).value
    store.upsert(rec("a", Array(1f, 0f))).value
    store.close()
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$path")) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        Using.resource(stmt.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name = 'vectors_fts'")) { rs =>
          rs.next()
          rs.getInt(1) shouldBe 0
        }
      }
    }
  }

  it should "score only the rows of the query's dimension, and refuse a dimension no row has" in {
    val store = SQLiteVectorStore.inMemory().value
    store.upsertBatch(Seq(rec("three", Array(1f, 0f, 0f)), rec("two", Array(1f, 0f)))).value
    store.search(Array(1f, 0f, 0f), 10).value.map(_.record.id) shouldBe Seq("three")
    store.search(Array(1f, 0f), 10).value.map(_.record.id) shouldBe Seq("two")
    store.search(Array(1f, 0f, 0f, 0f), 10).isLeft shouldBe true
    store.close()
  }

  it should "score a zero vector 0 rather than 0.5" in {
    val store = SQLiteVectorStore.inMemory().value
    store.upsertBatch(Seq(rec("zero", Array(0f, 0f)), rec("same", Array(1f, 0f)))).value
    store.search(Array(1f, 0f), 10).value.map(r => r.record.id -> r.score) shouldBe Seq("same" -> 1.0, "zero" -> 0.0)
    store.close()
  }

  it should "get and delete more ids than SQLite binds in one statement" in {
    val store = SQLiteVectorStore.inMemory().value
    val ids   = (0 until 2500).map(i => s"id-$i")
    store.upsertBatch(ids.map(id => rec(id, Array(1f, 0f)))).value
    store.getBatch(ids).value should have size 2500
    store.deleteBatch(ids.take(2000)).value
    store.count().value shouldBe 500L
    store.deleteByPrefix("id-").value shouldBe 500L
    store.close()
  }

  "SQLiteKeywordIndex" should "keep autocommit on after a failed batch, so a later delete is not lost" in {
    val dir   = Files.createTempDirectory("llm4s-sqlite-integrity")
    val path  = dir.resolve("kw.db").toString
    val index = SQLiteKeywordIndex(path).value
    index.indexBatch(Seq(KeywordDocument("keep", "alpha"), KeywordDocument("drop", "beta"))).value
    // a batch that fails (a null content violates NOT NULL) rolls back and restores autocommit
    index.indexBatch(Seq(KeywordDocument("bad", null))).isLeft shouldBe true
    index.deleteByPrefix("drop").value shouldBe 1L
    index.close()
    val reopened = SQLiteKeywordIndex(path).value
    reopened.get("drop").value shouldBe None
    reopened.get("keep").value.map(_.content) shouldBe Some("alpha")
    reopened.close()
  }

  it should "delete more ids than SQLite binds in one statement" in {
    val index = SQLiteKeywordIndex.inMemory().value
    val ids   = (0 until 2500).map(i => s"doc-$i")
    index.indexBatch(ids.map(id => KeywordDocument(id, s"word $id"))).value
    index.deleteBatch(ids).value
    index.count().value shouldBe 0L
    index.close()
  }
}
