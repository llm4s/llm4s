package org.llm4s.vectorstore

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A limit of zero or less returns no rows from `SQLiteKeywordIndex` and `SQLiteVectorStore`, as `QdrantVectorStore`
 * does, instead of every row: SQLite reads `LIMIT -1` as no limit (#4098).
 */
class SQLiteNonPositiveLimitSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def withIndex[A](f: KeywordIndex => A): A = {
    val index = SQLiteKeywordIndex.inMemory().value
    try {
      index.indexBatch(Seq(KeywordDocument("d1", "hello world"), KeywordDocument("d2", "hello there"))).value
      f(index)
    } finally index.close()
  }

  private def withStore[A](f: VectorStore => A): A = {
    val store = SQLiteVectorStore.inMemory().value
    try {
      store
        .upsertBatch(
          Seq(
            VectorRecord("v1", Array(1.0f, 0.0f), Some("one"), Map.empty),
            VectorRecord("v2", Array(0.0f, 1.0f), Some("two"), Map.empty)
          )
        )
        .value
      f(store)
    } finally store.close()
  }

  "SQLiteKeywordIndex.search" should "return no results for a topK of zero or less" in withIndex { index =>
    index.search("hello", topK = -1).value shouldBe empty
    index.search("hello", topK = 0).value shouldBe empty
  }

  "SQLiteKeywordIndex.searchWithHighlights" should "return no results for a topK of zero or less" in withIndex {
    index =>
      index.searchWithHighlights("hello", topK = -1).value shouldBe empty
      index.searchWithHighlights("hello", topK = 0).value shouldBe empty
  }

  "SQLiteKeywordIndex" should "still return the matches for a positive topK" in withIndex { index =>
    index.search("hello", topK = 10).value.map(_.id).toSet shouldBe Set("d1", "d2")
    index.search("hello", topK = 1).value should have size 1
  }

  "SQLiteVectorStore.search" should "return no results for a topK of zero or less" in withStore { store =>
    store.search(Array(1.0f, 0.0f), topK = -1) shouldBe Right(Seq.empty)
    store.search(Array(1.0f, 0.0f), topK = 0) shouldBe Right(Seq.empty)
  }

  it should "still report dimension mismatch for a topK of zero or less" in withStore { store =>
    val queryVector = Array(1.0f)
    val error       = store.search(queryVector, topK = 1).left.value.formatted
    error should include("Dimension mismatch")
    store.search(queryVector, topK = -1).left.value.formatted shouldBe error
    store.search(queryVector, topK = 0).left.value.formatted shouldBe error
  }

  "SQLiteVectorStore.list" should "return no records for a limit of zero or less" in withStore { store =>
    store.list(limit = -1, offset = 0).value shouldBe empty
    store.list(limit = 0, offset = 0).value shouldBe empty
  }

  it should "still list the records for a positive limit" in withStore { store =>
    store.list(limit = 10, offset = 0).value.map(_.id).toSet shouldBe Set("v1", "v2")
    store.list(limit = 1, offset = 0).value should have size 1
  }
}
