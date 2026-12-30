package org.llm4s.rag

import org.llm4s.chunking.ChunkMetadata
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.rag.ContextWindows.Piece
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, VectorRecord }
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/** Widening a retrieved chunk to its neighbours (#4641): which are read, how they are joined and merged. */
class ContextWindowsSpec extends AnyFlatSpec with Matchers with EitherValues with LoneElement {

  // "doc" cut into chunks of 10 characters overlapping by 3: chunk n is text(7n, 7n + 10)
  private val text                     = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJ"
  private def span(n: Int): (Int, Int) = (7 * n, math.min(text.length, 7 * n + 10))

  private def meta(docId: String, n: Int, extra: Map[String, String] = Map.empty): Map[String, String] = {
    val (start, end) = span(n)
    extra ++ ChunkMetadata.toRecordMetadata(ChunkMetadata.empty.withOffsets(start, end)) +
      ("docId" -> docId) + ("chunkIndex" -> n.toString)
  }
  private def content(n: Int): String = { val (s, e) = span(n); text.substring(s, e) }

  private def hit(n: Int, docId: String = "doc", score: Double = 1.0): RAGSearchResult =
    RAGSearchResult(id = s"$docId-chunk-$n", content = content(n), score = score, metadata = meta(docId, n))

  private def record(n: Int, docId: String = "doc"): VectorRecord =
    VectorRecord(s"$docId-chunk-$n", Array(1f), Some(content(n)), meta(docId, n))

  /** A store of `records`, recording each read; a read answers every record, as a store that ignored the filter. */
  private class Reads(records: Seq[VectorRecord]) {
    val asked: mutable.Buffer[(MetadataFilter, Int)] = mutable.Buffer.empty
    def fetch(filter: MetadataFilter, limit: Int): Result[Seq[VectorRecord]] = {
      asked += (filter -> limit)
      Right(records)
    }
  }

  private val all = (0 to 6).map(record(_))

  private def expand(
    contexts: Seq[RAGSearchResult],
    expansion: ContextExpansion,
    reads: Reads = new Reads(all),
    filter: Option[MetadataFilter] = None
  ): Seq[RAGSearchResult] =
    ContextWindows.expand(contexts, expansion, filter)(reads.fetch).value

  "ContextWindows" should "widen a hit to its neighbours, the overlap once, as the document reads" in {
    val widened = expand(Seq(hit(3)), ContextExpansion.neighbours(1)).loneElement
    widened.content shouldBe text.substring(span(2)._1, span(4)._2)
    widened.id shouldBe "doc-chunk-3"
    widened.metadata(ContextExpansion.FirstChunkKey) shouldBe "2"
    widened.metadata(ContextExpansion.LastChunkKey) shouldBe "4"
    widened.metadata("chunkIndex") shouldBe "3" // the hit's own metadata is kept
  }

  it should "widen by before and after separately, stopping at the document's start and end" in {
    expand(Seq(hit(1)), ContextExpansion.Neighbours(3, 0)).loneElement.content shouldBe
      text.substring(0, span(1)._2)
    expand(Seq(hit(5)), ContextExpansion.Neighbours(0, 4)).loneElement.content shouldBe
      text.substring(span(5)._1, text.length)
  }

  it should "read every neighbour in one call, by document and chunk number, within the query's filter" in {
    val reads  = new Reads(all ++ (0 to 2).map(record(_, "other")))
    val tenant = MetadataFilter.Equals("tenant", "a")
    expand(Seq(hit(3), hit(1, "other")), ContextExpansion.neighbours(1), reads, Some(tenant))
    val (filter, limit) = reads.asked.loneElement
    filter shouldBe MetadataFilter.And(
      MetadataFilter.Or(
        MetadataFilter.And(MetadataFilter.Equals("docId", "doc"), MetadataFilter.In("chunkIndex", Set("2", "4"))),
        MetadataFilter.And(MetadataFilter.Equals("docId", "other"), MetadataFilter.In("chunkIndex", Set("0", "2")))
      ),
      tenant
    )
    limit shouldBe 4
  }

  it should "send a neighbour the store does not return as missing, never one it was not asked for" in {
    // the filter left chunk 4 out; the store also returned chunk 6, which no window asked for
    val reads   = new Reads(Seq(record(2), record(6)))
    val widened = expand(Seq(hit(3)), ContextExpansion.neighbours(1), reads).loneElement
    widened.content shouldBe text.substring(span(2)._1, span(3)._2)
    widened.metadata(ContextExpansion.LastChunkKey) shouldBe "3"
  }

  it should "merge the hits of one document whose windows overlap or touch, at the best hit's rank" in {
    // ranks: 0 doc-5, 1 elsewhere, 2 doc-3; their windows (4-6 and 2-4) overlap
    val elsewhere = RAGSearchResult("plain", "not RAG's", 0.9)
    val widened   = expand(Seq(hit(5), elsewhere, hit(3)), ContextExpansion.neighbours(1))
    widened.map(_.id) shouldBe Seq("doc-chunk-5", "plain")
    widened.head.content shouldBe text.substring(span(2)._1, span(6)._2)
    // touching windows (0-1 and 2-3) merge too; separate ones (0-1 and 4-5) do not
    expand(Seq(hit(1), hit(2)), ContextExpansion.Neighbours(1, 0)).loneElement.content shouldBe
      text.substring(0, span(2)._2)
    expand(Seq(hit(5), hit(1)), ContextExpansion.Neighbours(1, 0)).map(_.id) shouldBe
      Seq("doc-chunk-5", "doc-chunk-1")
  }

  it should "read a neighbour that is also a hit from the hit, and not ask for it" in {
    val reads = new Reads(all)
    expand(Seq(hit(3), hit(4)), ContextExpansion.neighbours(1), reads)
    reads.asked.loneElement._1 shouldBe MetadataFilter.And(
      MetadataFilter.Equals("docId", "doc"),
      MetadataFilter.In("chunkIndex", Set("2", "5"))
    )
  }

  it should "send a result RAG did not ingest as retrieved, and read nothing when none is RAG's" in {
    val reads = new Reads(all)
    val mine  = RAGSearchResult("doc-chunk-3", "x", 1.0, Map("docId" -> "doc", "chunkIndex" -> "4")) // id disagrees
    val other = RAGSearchResult("a", "y", 1.0, Map("docId" -> "a"))
    expand(Seq(mine, other), ContextExpansion.neighbours(2), reads) shouldBe Seq(mine, other)
    reads.asked shouldBe empty
  }

  it should "change nothing and read nothing when off, at zero, or with no contexts" in {
    val reads = new Reads(all)
    expand(Seq(hit(3)), ContextExpansion.Off, reads) shouldBe Seq(hit(3))
    expand(Seq(hit(3)), ContextExpansion.Neighbours(0, 0), reads) shouldBe Seq(hit(3))
    expand(Seq.empty, ContextExpansion.neighbours(1), reads) shouldBe empty
    reads.asked shouldBe empty
  }

  it should "fail with the store's error" in {
    val failing = ContextWindows.expand(Seq(hit(3)), ContextExpansion.neighbours(1), None)((_, _) =>
      Left(ProcessingError("list", "down"))
    )
    failing.left.value.message should include("down")
  }

  "join" should "write a chunk inside the text so far once, and separate what does not line up" in {
    ContextWindows.join(Seq(Piece(0, "abcdefghij", Some(0), Some(10)), Piece(1, "cde", Some(2), Some(5)))) shouldBe
      "abcdefghij"
    // offsets that say the chunks overlap, but the texts do not: kept whole, apart
    ContextWindows.join(Seq(Piece(0, "abcdef", Some(0), Some(6)), Piece(1, "xyz123", Some(4), Some(10)))) shouldBe
      "abcdef\n\nxyz123"
    // a gap between consecutive chunks (a chunker that trimmed it), a missing chunk, a chunk without offsets
    ContextWindows.join(Seq(Piece(0, "abc", Some(0), Some(3)), Piece(1, "def", Some(4), Some(7)))) shouldBe "abc\ndef"
    ContextWindows.join(Seq(Piece(0, "abc", Some(0), Some(3)), Piece(2, "ghi", Some(6), Some(9)))) shouldBe
      "abc\n\nghi"
    ContextWindows.join(Seq(Piece(0, "abc", None, None), Piece(1, "def", None, None))) shouldBe "abc\n\ndef"
    ContextWindows.join(Seq(Piece(0, "abc", Some(0), Some(3)), Piece(1, "def", Some(3), Some(6)))) shouldBe "abcdef"
    ContextWindows.join(Seq.empty) shouldBe ""
  }

  it should "drop an overlap the chunker wrote with other spacing than the document, once" in {
    // SentenceChunker writes its overlap words with single spaces; the document has a paragraph break and two spaces
    val doc   = "alpha beta.\n\ngamma  delta. epsilon zeta."
    val start = doc.indexOf("gamma")
    val first = Piece(0, doc.take(start + 13), Some(0), Some(start + 13))
    ContextWindows.join(Seq(first, Piece(1, "gamma delta. epsilon zeta.", Some(start), Some(doc.length)))) shouldBe
      doc.take(start + 13) + " epsilon zeta."
  }

  it should "keep a chunk whose text is shorter than the span it shares with the text so far" in {
    // the span holds runs of spaces the chunk's text does not: the chunk goes on past the text so far
    val joined = ContextWindows.join(
      Seq(Piece(0, "one two three four", Some(0), Some(100)), Piece(1, "three four Total 4,310", Some(10), Some(120)))
    )
    joined shouldBe "one two three four Total 4,310"
  }

  it should "keep both whole where only a few characters match without whitespace" in {
    // the stored overlap ("de ") is not how the text so far ends; "de" alone is too little to count as the overlap
    ContextWindows.join(Seq(Piece(0, "abc de", Some(0), Some(6)), Piece(1, "de fgh", Some(3), Some(9)))) shouldBe
      "abc de\n\nde fgh"
    // an overlap as stored needs no minimum
    ContextWindows.join(
      Seq(Piece(0, "It is here.", Some(0), Some(11)), Piece(1, "here. Next", Some(6), Some(16)))
    ) shouldBe
      "It is here. Next"
  }

  "balanced" should "nest the documents' filters by the log of their number" in {
    def depth(f: MetadataFilter): Int = f match {
      case MetadataFilter.Or(l, r)  => 1 + math.max(depth(l), depth(r))
      case MetadataFilter.And(l, r) => 1 + math.max(depth(l), depth(r))
      case _                        => 0
    }
    val filters = (1 to 1000).map(i => MetadataFilter.Equals("docId", s"d$i"): MetadataFilter)
    depth(ContextWindows.balanced(filters)) shouldBe 10
    ContextWindows.balanced(filters.take(1)) shouldBe filters.head
    def leaves(f: MetadataFilter): Seq[MetadataFilter] = f match {
      case MetadataFilter.Or(l, r) => leaves(l) ++ leaves(r)
      case other                   => Seq(other)
    }
    leaves(ContextWindows.balanced(filters)) shouldBe filters
  }

  "checked" should "refuse a count out of range and a pipeline with a SearchIndex" in {
    def config(e: ContextExpansion) = RAGConfig.default.withAnswerContext(RAGAnswerContext.default.withExpansion(e))
    ContextWindows.checked(config(ContextExpansion.Off)) shouldBe Right(())
    ContextWindows.checked(config(ContextExpansion.Neighbours(0, ContextExpansion.MaxNeighbours))) shouldBe Right(())
    ContextWindows.checked(config(ContextExpansion.Neighbours(-1, 1))).left.value shouldBe a[ValidationError]
    ContextWindows
      .checked(config(ContextExpansion.Neighbours(1, ContextExpansion.MaxNeighbours + 1)))
      .left
      .value
      .shouldBe(a[ValidationError])
  }
}
