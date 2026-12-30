package org.llm4s.rag

import org.llm4s.chunking.ChunkMetadata
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, VectorRecord, VectorStore }

/**
 * Widens retrieved chunks to their neighbours, as [[ContextExpansion]] describes (#4641). Pure but for the one read
 * of the neighbours, which `fetch` makes.
 */
private[rag] object ContextWindows {

  /** Where a chunk [[RAG]] ingested sits: its document and its number in it. */
  final case class Position(docId: String, index: Int)

  /** One chunk of a window: its number, its text and its stored character offsets, when it has them. */
  final case class Piece(index: Int, text: String, start: Option[Int], end: Option[Int])

  private val DocIdKey      = "docId"
  private val ChunkIndexKey = "chunkIndex"

  private def chunkId(docId: String, index: Int): String = s"$docId-chunk-$index"

  /**
   * The position of a chunk RAG ingested; `None` for any other: its id must be `<docId>-chunk-<n>` of its own
   * metadata's `docId` and `chunkIndex`.
   */
  def position(id: String, metadata: Map[String, String]): Option[Position] =
    for {
      docId <- metadata.get(DocIdKey)
      index <- metadata.get(ChunkIndexKey).flatMap(_.toIntOption)
      if index >= 0 && id == chunkId(docId, index)
    } yield Position(docId, index)

  /** A refused expansion, when the pipeline is built: out of range, or on a pipeline with a `SearchIndex`. */
  def checked(config: RAGConfig): Result[Unit] =
    config.answerContext.expansion match {
      case ContextExpansion.Off => Right(())
      case ContextExpansion.Neighbours(before, after) =>
        val range = 0 to ContextExpansion.MaxNeighbours
        if (!range.contains(before))
          Left(ValidationError("expansion.before", s"must be from 0 to ${ContextExpansion.MaxNeighbours}, got $before"))
        else if (!range.contains(after))
          Left(ValidationError("expansion.after", s"must be from 0 to ${ContextExpansion.MaxNeighbours}, got $after"))
        else if (config.searchIndex.isDefined)
          Left(
            ConfigurationError(
              "Context expansion is not available on a RAG built with .withSearchIndex: the neighbouring chunks " +
                "would be read without the user's authorization (#4641)."
            )
          )
        else Right(())
    }

  /** [[expand]], reading the neighbours from `store` with `filter`. */
  def expand(
    contexts: Seq[RAGSearchResult],
    expansion: ContextExpansion,
    filter: Option[MetadataFilter],
    store: VectorStore
  ): Result[Seq[RAGSearchResult]] =
    expand(contexts, expansion, filter)((f, limit) => store.list(limit = limit, offset = 0, filter = Some(f)))

  /**
   * `contexts`, best first, each chunk RAG ingested widened to its neighbours: one passage per run of overlapping or
   * touching windows in a document, at the rank of its best hit. `fetch` reads the neighbours: given the filter that
   * selects them, the query's `filter` included, and how many there are at most, one call.
   */
  def expand(
    contexts: Seq[RAGSearchResult],
    expansion: ContextExpansion,
    filter: Option[MetadataFilter]
  )(fetch: (MetadataFilter, Int) => Result[Seq[VectorRecord]]): Result[Seq[RAGSearchResult]] =
    expansion match {
      case ContextExpansion.Neighbours(before, after) if (before > 0 || after > 0) && contexts.nonEmpty =>
        val hits = contexts.zipWithIndex.flatMap { case (ctx, rank) =>
          position(ctx.id, ctx.metadata).map(p => (p, rank, ctx))
        }
        // a chunk that is a hit and also a neighbour of another hit is read from the hit, not again
        val held = hits.map { case (p, _, ctx) => p -> ctx }.toMap
        val windows = hits
          .groupBy(_._1.docId)
          .toSeq
          .flatMap { case (_, inDoc) =>
            merged(inDoc.sortBy(_._1.index).map { case (p, rank, _) =>
              (p.docId, math.max(0, p.index - before), p.index + after, rank)
            })
          }
        val wanted = for {
          (docId, from, to, _) <- windows
          index                <- from to to
          if !held.contains(Position(docId, index))
        } yield Position(docId, index)

        neighbours(wanted, filter)(fetch).map { found =>
          val passages = windows.map { case (docId, from, to, rank) =>
            val pieces = (from to to).flatMap { index =>
              val p = Position(docId, index)
              held.get(p).map(ctx => piece(index, ctx.content, ctx.metadata)).orElse(found.get(p))
            }
            rank -> passage(contexts(rank), pieces)
          }.toMap
          val absorbed = hits.map(_._2).toSet -- passages.keySet
          contexts.indices.flatMap { rank =>
            passages.get(rank).orElse(if (absorbed.contains(rank)) None else Some(contexts(rank)))
          }
        }
      case _ => Right(contexts)
    }

  /**
   * The windows of one document's hits, sorted by chunk number, merged where they overlap or touch: each as its
   * document, first and last chunk number, and the best (lowest) rank of the hits it holds.
   */
  private def merged(windows: Seq[(String, Int, Int, Int)]): Seq[(String, Int, Int, Int)] =
    windows.foldLeft(Vector.empty[(String, Int, Int, Int)]) {
      case (done :+ ((docId, from, to, rank)), (_, nextFrom, nextTo, nextRank)) if nextFrom <= to + 1 =>
        done :+ ((docId, from, math.max(to, nextTo), math.min(rank, nextRank)))
      case (done, window) => done :+ window
    }

  /** The neighbours at `wanted`, read in one `fetch`; one that is missing, or is not RAG's chunk there, is absent. */
  private def neighbours(wanted: Seq[Position], filter: Option[MetadataFilter])(
    fetch: (MetadataFilter, Int) => Result[Seq[VectorRecord]]
  ): Result[Map[Position, Piece]] =
    if (wanted.isEmpty) Right(Map.empty)
    else {
      val byDoc = wanted.distinct.groupBy(_.docId).toSeq.sortBy(_._1).map { case (docId, ps) =>
        MetadataFilter.And(
          MetadataFilter.Equals(DocIdKey, docId),
          MetadataFilter.In(ChunkIndexKey, ps.map(_.index.toString).toSet)
        ): MetadataFilter
      }
      val selected = byDoc.reduceLeft[MetadataFilter](MetadataFilter.Or(_, _))
      val scoped   = filter.fold(selected)(MetadataFilter.And(selected, _))
      val asked    = wanted.toSet
      fetch(scoped, asked.size).map { records =>
        records.flatMap { record =>
          for {
            p <- position(record.id, record.metadata)
            if asked.contains(p)
            text <- record.content
          } yield p -> piece(p.index, text, record.metadata)
        }.toMap
      }
    }

  private def piece(index: Int, text: String, metadata: Map[String, String]): Piece = {
    val stored = ChunkMetadata.fromRecordMetadata(metadata)
    Piece(index, text, stored.startOffset, stored.endOffset)
  }

  /** The best hit, its content the window's pieces joined, and the chunk numbers the window spans. */
  private def passage(best: RAGSearchResult, pieces: Seq[Piece]): RAGSearchResult =
    if (pieces.isEmpty) best
    else
      best.copy(
        content = join(pieces),
        metadata = best.metadata +
          (ContextExpansion.FirstChunkKey -> pieces.head.index.toString) +
          (ContextExpansion.LastChunkKey  -> pieces.last.index.toString)
      )

  /**
   * The pieces' texts, in order, each once: where the next chunk's stored offsets start inside the text so far, the
   * overlap is dropped, if the text so far ends with it. Pieces that are not consecutive, or that have no offsets, or
   * whose overlap does not match, are joined with a blank line; consecutive pieces with text between them in the
   * document, with a line break.
   */
  def join(pieces: Seq[Piece]): String =
    pieces.headOption.fold("") { first =>
      pieces.tail
        .foldLeft((first.text, first)) { case ((text, previous), next) =>
          val consecutive = next.index == previous.index + 1
          val joined = (previous.end, next.start) match {
            case (Some(end), Some(start)) if consecutive && start < end =>
              val overlap = end - start
              if (overlap >= next.text.length) text // the next chunk lies within the text so far
              else if (text.endsWith(next.text.take(overlap))) text + next.text.drop(overlap)
              else s"$text\n\n${next.text}"
            case (Some(end), Some(start)) if consecutive =>
              if (start == end) text + next.text else s"$text\n${next.text}"
            case _ => s"$text\n\n${next.text}"
          }
          // the text so far reaches as far into the document as the further of the two
          (joined, next.copy(end = (previous.end ++ next.end).maxOption))
        }
        ._1
    }
}
