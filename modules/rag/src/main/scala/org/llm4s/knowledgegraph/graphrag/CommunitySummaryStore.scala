package org.llm4s.knowledgegraph.graphrag

import org.llm4s.annotation.Experimental
import org.llm4s.error.ProcessingError
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets
import java.nio.file.{ AtomicMoveNotSupportedException, Files, Path, StandardCopyOption }
import scala.collection.concurrent.TrieMap
import scala.util.Try

/**
 * Where `GraphRAG` keeps the community summaries it has paid for, so another `GraphRAG` over the same graph, in this
 * process or after a restart, reuses them instead of asking the model again (#2981).
 *
 * A summary is stored under its community's key: a hash of the community's members, their labels and properties and
 * the edges among them. A community whose members or their content change gets a new key and is summarised again; one
 * that is unchanged keeps its key even when the hierarchy numbers it differently. A stored summary may be blank: that
 * community was summarised, and the model said nothing. The store is never the user's `GraphStore` (#2965).
 *
 * An implementation must be safe to call from several threads.
 */
@Experimental
trait CommunitySummaryStore {

  /** The stored summaries among `keys`, by key; a key with no summary is absent from the map. */
  def get(keys: Set[String]): Result[Map[String, String]]

  /** Stores `summaries` by key, replacing any summary already stored under a key. */
  def putAll(summaries: Map[String, String]): Result[Unit]
}

object CommunitySummaryStore {

  /** A store in memory, for sharing summaries between `GraphRAG` instances of one process. */
  def inMemory(): CommunitySummaryStore = new InMemoryCommunitySummaryStore

  /**
   * A store in one JSON file, so summaries survive a restart. A missing file is an empty store; each `putAll`
   * rewrites the file whole, written beside it and moved over it, so a crash leaves the previous file. It assumes it
   * is the file's only writer.
   */
  def json(path: Path): CommunitySummaryStore = new JsonCommunitySummaryStore(path)
}

final private class InMemoryCommunitySummaryStore extends CommunitySummaryStore {
  private val summaries = TrieMap.empty[String, String]

  override def get(keys: Set[String]): Result[Map[String, String]] =
    Right(keys.iterator.flatMap(k => summaries.get(k).map(k -> _)).toMap)

  override def putAll(entries: Map[String, String]): Result[Unit] = Right(summaries.addAll(entries): Unit)
}

final private class JsonCommunitySummaryStore(path: Path) extends CommunitySummaryStore {

  /** The file's content once read; every call holds the lock, so a read and a rewrite never interleave. */
  private var loaded: Option[Map[String, String]] = None

  override def get(keys: Set[String]): Result[Map[String, String]] = synchronized {
    all().map(stored => keys.iterator.flatMap(k => stored.get(k).map(k -> _)).toMap)
  }

  override def putAll(entries: Map[String, String]): Result[Unit] = synchronized {
    if (entries.isEmpty) Right(())
    else
      for {
        stored <- all()
        merged = stored ++ entries
        _ <- write(merged)
      } yield loaded = Some(merged)
  }

  private def all(): Result[Map[String, String]] =
    loaded match {
      case Some(stored) => Right(stored)
      case None =>
        read().map { stored =>
          loaded = Some(stored)
          stored
        }
    }

  private def read(): Result[Map[String, String]] =
    if (!Files.exists(path)) Right(Map.empty)
    else
      Try {
        val json = ujson.read(new String(Files.readAllBytes(path), StandardCharsets.UTF_8))
        json("summaries").obj.iterator.map { case (k, v) => k -> v.str }.toMap
      }.toResult.left.map(e =>
        ProcessingError("community_summary_store", s"cannot read community summaries from $path: ${e.message}")
      )

  private def write(summaries: Map[String, String]): Result[Unit] =
    Try {
      val json = ujson.Obj(
        "version"   -> 1,
        "summaries" -> ujson.Obj.from(summaries.toSeq.sortBy(_._1).map { case (k, v) => k -> ujson.Str(v) })
      )
      val target = path.toAbsolutePath
      Option(target.getParent).foreach(Files.createDirectories(_))
      val tmp = target.resolveSibling(s".${target.getFileName}.${java.util.UUID.randomUUID()}.tmp")
      val moved = Try {
        Files.write(tmp, json.render(indent = 2).getBytes(StandardCharsets.UTF_8))
        Try(Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)).recover {
          case _: AtomicMoveNotSupportedException => Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }.get
      }
      if (moved.isFailure) Files.deleteIfExists(tmp)
      moved.get: Unit
    }.toResult.left.map(e =>
      ProcessingError("community_summary_store", s"cannot write community summaries to $path: ${e.message}")
    )
}
