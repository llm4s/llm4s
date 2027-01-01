package org.llm4s.vectorstore

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable.ArrayBuffer

/**
 * `VectorStore.foreachPage` (#4419): the default pages by `list` offset, which a store that caps how far `list` reads
 * cannot finish and which skips records when others are deleted; a store's cursor does neither.
 */
class VectorStorePagesSpec extends AnyFlatSpec with Matchers {

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  private def records(n: Int, prefix: String = "r"): Seq[VectorRecord] =
    (1 to n).map(i => VectorRecord(f"$prefix$i%04d", Array(1f, i.toFloat), Some(s"text $i"), Map("n" -> i.toString)))

  private def sqlite(): SQLiteVectorStore = ok(SQLiteVectorStore.inMemory())

  private def collect(store: VectorStore, pageSize: Int): (Result[Long], Seq[Seq[VectorRecord]]) = {
    val pages = ArrayBuffer.empty[Seq[VectorRecord]]
    val total = store.foreachPage(pageSize) { page =>
      pages += page
      Right(())
    }
    (total, pages.toSeq)
  }

  "The default foreachPage" should "read list page after page by offset, every record once" in {
    val store = new OffsetOnlyVectorStore(sqlite())
    try {
      ok(store.upsertBatch(records(30)))
      val (total, pages) = collect(store, 7)
      total shouldBe Right(30L)
      pages.map(_.size) shouldBe Seq(7, 7, 7, 7, 2)
      pages.flatten.map(_.id) shouldBe records(30).map(_.id)
      store.offsets.toSeq shouldBe Seq(0, 7, 14, 21, 28)

      // a store of exactly whole pages reads one empty page to see the end, and visits nothing for it
      store.offsets.clear()
      val (exact, exactPages) = collect(store, 10)
      exact shouldBe Right(30L)
      exactPages.map(_.size) shouldBe Seq(10, 10, 10)
      store.offsets.toSeq shouldBe Seq(0, 10, 20, 30)
    } finally store.close()
  }

  it should "visit nothing on an empty store, and refuse a page size below one" in {
    val store = new OffsetOnlyVectorStore(sqlite())
    try {
      collect(store, 5) shouldBe ((Right(0L), Seq.empty))
      Seq(0, -1).foreach { size =>
        store.foreachPage(size)(_ => fail("no page")) match {
          case Left(e: ValidationError) => e.message should include("pageSize")
          case other                    => fail(s"expected a ValidationError, got $other")
        }
      }
      // one read at offset 0 found the store empty; a refused page size sent none
      store.offsets.toSeq shouldBe Seq(0)
    } finally store.close()
  }

  it should "stop at the first error, the store's or the visit's, with the pages before it visited" in {
    val store = new OffsetOnlyVectorStore(sqlite(), cap = 25)
    try {
      ok(store.upsertBatch(records(40)))
      val (total, pages) = collect(store, 10)
      total match {
        case Left(e: ValidationError) => e.message should include("Result window is too large")
        case other                    => fail(s"expected the store's error, got $other")
      }
      pages.map(_.size) shouldBe Seq(10, 10)

      val stop  = ProcessingError("visit", "stop")
      var calls = 0
      store.foreachPage(10) { _ =>
        calls += 1
        if (calls == 2) Left(stop) else Right(())
      } shouldBe Left(stop)
      calls shouldBe 2
    } finally store.close()
  }

  it should "skip records when records already visited are deleted during the walk, as its scaladoc says" in {
    val store = new OffsetOnlyVectorStore(sqlite())
    try {
      ok(store.upsertBatch(records(30)))
      val seen = ArrayBuffer.empty[String]
      ok(store.foreachPage(10) { page =>
        if (seen.isEmpty) ok(store.deleteBatch(page.take(5).map(_.id)))
        seen ++= page.map(_.id)
        Right(())
      })
      val survivors = records(30).map(_.id).drop(5)
      // the five deletions moved five survivors in front of offset 10, where no page reads them
      survivors.count(seen.contains) shouldBe 20
    } finally store.close()
  }

  "SQLiteVectorStore.foreachPage" should "read by id: past any offset cap, and skipping nothing when records are deleted" in {
    val store = sqlite()
    try {
      ok(store.upsertBatch(records(1234)))
      val (total, pages) = collect(store, 100)
      total shouldBe Right(1234L)
      pages.map(_.size) shouldBe (Seq.fill(12)(100) :+ 34)
      pages.flatten.map(_.id) shouldBe records(1234).map(_.id).sorted
      pages.flatten.find(_.id == "r0042").map(r => (r.content, r.metadata, r.embedding.toSeq)) shouldBe Some(
        (Some("text 42"), Map("n" -> "42"), Seq(1f, 42f))
      )

      val seen = ArrayBuffer.empty[String]
      ok(store.foreachPage(100) { page =>
        if (seen.isEmpty) ok(store.deleteBatch(page.take(50).map(_.id) ++ Seq("r0500", "r0900")))
        seen ++= page.map(_.id)
        Right(())
      })
      val survivors = records(1234).map(_.id).drop(50).filterNot(Set("r0500", "r0900"))
      survivors.filterNot(seen.contains) shouldBe empty
      seen.distinct.size shouldBe seen.size
    } finally store.close()
  }

  "A cursor walk" should "follow the cursor until the store has no more, and stop at the store's error" in {
    val pages = Map[Option[Int], (Seq[VectorRecord], Option[Int])](
      None    -> ((records(2), Some(2))),
      Some(2) -> ((Seq.empty, Some(3))),
      Some(3) -> ((records(1, "s"), None))
    )
    val asked   = ArrayBuffer.empty[Option[Int]]
    val visited = ArrayBuffer.empty[Seq[VectorRecord]]
    VectorStore.Cursor.walk[Int](None) { at =>
      asked += at
      Right(pages(at))
    } { page =>
      visited += page
      Right(())
    } shouldBe Right(3L)
    asked.toSeq shouldBe Seq(None, Some(2), Some(3))
    visited.map(_.size).toSeq shouldBe Seq(2, 1)

    // a cursor that does not move would read the same page forever
    VectorStore.Cursor.walk[Int](None)(_ => Right((records(1), Some(7))))(_ => Right(())) match {
      case Left(e: ProcessingError) => e.message should include("did not move past 7")
      case other                    => fail(s"expected a ProcessingError, got $other")
    }

    val broken = ProcessingError("store", "down")
    VectorStore.Cursor.walk[Int](None)(at => if (at.isEmpty) Right((records(1), Some(1))) else Left(broken))(_ =>
      Right(())
    ) shouldBe Left(broken)
  }
}
