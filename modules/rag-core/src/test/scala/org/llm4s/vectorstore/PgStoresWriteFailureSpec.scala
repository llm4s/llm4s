package org.llm4s.vectorstore

import org.llm4s.error.LLMError
import org.llm4s.rag.permissions.{ ChunkWithEmbedding, CollectionConfig, CollectionPath }
import org.llm4s.rag.permissions.pg.{ PgCollectionStore, PgSearchIndex }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{ BatchUpdateException, SQLException }

/**
 * A failed write reports the server's error and nothing of the row (#4367), over a scripted connection that fails as
 * pgjdbc does. The same against a real database is in the stores' specs in `modules/it` (`@Docker`).
 */
class PgStoresWriteFailureSpec extends AnyFlatSpec with Matchers {

  private val id       = "https://docs.example.com/a?token=IDSECRET"
  private val text     = "CHUNKSECRET"
  private val metadata = Map("owner" -> "METASECRET\u0000")
  private val vector   = Array(0.1f, 0.2f)

  private val serverError = "ERROR: unsupported Unicode escape sequence"

  private val single = new SQLException(
    s"$serverError\n  Detail: \\u0000 cannot be converted to text.\n" +
      "  Where: JSON data, line 1: {\"owner\":\"METASECRET\\u0000...",
    "22P05"
  )

  private val batch = {
    val e = new BatchUpdateException(
      s"Batch entry 0 INSERT INTO docs VALUES (('$id'), ('$text'), ('{\"owner\":\"METASECRET\"}')::jsonb) was " +
        s"aborted: ${single.getMessage}  Call getNextException to see other errors in the batch.",
      Array.empty[Int]
    )
    e.setNextException(single)
    e
  }

  private def db(failure: SQLException, rows: Seq[Map[String, Any]] = Seq.empty) =
    new ScriptedDb(
      _ => rows,
      sql => sql.contains("INSERT INTO") || sql.contains("UPDATE llm4s_collections"),
      failure = _ => failure
    )

  private def reportsNoRow(result: Result[Any]): Unit = {
    val error: LLMError = result.fold(identity, r => fail(s"expected a failure, got $r"))
    error.message should endWith(serverError)
    Seq("IDSECRET", "CHUNKSECRET", "METASECRET").foreach(secret => (error.formatted should not).include(secret))
  }

  private def vectors(failure: SQLException): PgVectorStore =
    PgVectorStore(db(failure).dataSource, "docs").fold(e => fail(e.message), identity)

  private val record = VectorRecord(id, vector, Some(text), metadata)

  "PgVectorStore" should "report no part of the row a write failed on" in {
    reportsNoRow(vectors(batch).upsertBatch(Seq(record)))
    reportsNoRow(vectors(single).upsert(record))
  }

  "PgKeywordIndex" should "report no part of the row a write failed on" in {
    val index = PgKeywordIndex(db(batch).dataSource, "docs").fold(e => fail(e.message), identity)

    reportsNoRow(index.indexBatch(Seq(KeywordDocument(id, text, metadata))))
    reportsNoRow(index.index(KeywordDocument(id, text, metadata)))
  }

  "PgSearchIndex" should "report no part of the row an ingest failed on" in {
    val leaf  = Map("id" -> Int.box(7), "path" -> "docs", "is_leaf" -> Boolean.box(true), "metadata" -> "{}")
    val index = PgSearchIndex.fromDataSource(db(batch, Seq(leaf)).dataSource).fold(e => fail(e.message), identity)

    reportsNoRow(
      index.ingest(CollectionPath.unsafe("docs"), id, Seq(ChunkWithEmbedding(text, vector, 0)), metadata, Set.empty)
    )
  }

  "PgCollectionStore" should "report no part of the row a write failed on" in {
    val store = new PgCollectionStore(() => db(single).dataSource.getConnection)
    val path  = CollectionPath.unsafe("docs")

    reportsNoRow(store.create(CollectionConfig.publicLeaf(path).copy(metadata = metadata)))
    reportsNoRow(store.updateMetadata(path, metadata))
  }
}
