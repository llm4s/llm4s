package org.llm4s.rag.loader.testkit

import org.llm4s.rag.loader.*
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets.UTF_8

/**
 * A source with a change log, such as a wiki: a full listing first, then only changes and deletions, with readers. When
 * an incremental round starts it goes back `overlap` entries, as a source with inexact change times does.
 */
class InMemorySource(pageSize: Int = 2, overlap: Int = 0) extends ConnectorFixture {
  private case class Doc(content: String, readers: Readers)

  private var docs = Map.empty[String, Doc]
  private var log  = Vector.empty[String]

  private def write(id: String, doc: Option[Doc]): Unit = {
    docs = docs.updatedWith(id)(_ => doc)
    log = log :+ id
  }

  def put(name: String, content: String): String = {
    write(name, Some(Doc(content, docs.get(name).fold[Readers](Readers.Unrestricted)(_.readers))))
    name
  }

  def delete(name: String): Unit = write(name, None)

  override def setReaders(name: String, readers: Readers): Boolean = {
    write(name, docs.get(name).map(_.copy(readers = readers)))
    true
  }

  private def ref(id: String, doc: Doc) = DocumentRef(id, id, etag = Some(doc.content.hashCode.toString))

  protected def change(id: String): Option[DocumentChange] =
    Some(docs.get(id).fold(DocumentChange.Deleted(id))(doc => DocumentChange.Present(ref(id, doc), doc.readers)))

  /** Where the incremental rounds after a full one start: the end of the log when that one began. */
  protected def startOfFullRound: Int = log.size

  private val FullPage = "full:(\\d+):(.*)".r
  private val LogPage  = "log:(\\d+)".r
  private val LogRound = "round:(\\d+)".r

  def connect(): SourceConnector = new SourceConnector {
    def description: String = "InMemorySource"

    def changes(cursor: Option[SyncCursor]): Result[ChangesResult] =
      Right(cursor.map(_.value) match {
        case None                       => full(startOfFullRound, "")
        case Some(FullPage(end, after)) => full(end.toInt, after)
        case Some(LogPage(from))        => incremental(from.toInt)
        case Some(LogRound(from))       => incremental(math.max(0, from.toInt - overlap))
        case Some(_)                    => ChangesResult.CursorExpired
      })

    private def page(changes: Seq[DocumentChange], cursor: String, listing: Listing, hasMore: Boolean) =
      ChangesResult.Page(ChangePage(changes, SyncCursor(cursor), listing, hasMore))

    private def full(logEnd: Int, after: String) = {
      val (ids, rest) = docs.keys.toVector.sorted.filter(_ > after).splitAt(pageSize)
      val cursor      = if (rest.isEmpty) s"round:$logEnd" else s"full:$logEnd:${ids.last}"
      page(ids.flatMap(change), cursor, Listing.Full, rest.nonEmpty)
    }

    private def incremental(from: Int) = {
      val end     = math.min(log.size, from + pageSize)
      val hasMore = end < log.size
      page(
        log.slice(from, end).flatMap(change),
        if (hasMore) s"log:$end" else s"round:$end",
        Listing.Incremental,
        hasMore
      )
    }

    def read(id: String): Result[ReadResult] =
      Right(docs.get(id).fold(ReadResult.Gone) { doc =>
        ReadResult.Found(RawDocument(ref(id, doc), doc.content.getBytes(UTF_8)))
      })
  }
}
