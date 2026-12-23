package org.llm4s.rag.loader

import org.llm4s.error.ProcessingError
import org.llm4s.extract.TikaDocumentExtractor

import java.io.File
import scala.util.Try
import java.nio.file.Path
import scala.jdk.CollectionConverters.*

/**
 * Load a single file as a document.
 *
 * Supports all file types handled by TikaDocumentExtractor:
 * - Text files (.txt, .md, .json, .xml, .html)
 * - PDF documents
 * - Word documents (.docx)
 *
 * Automatically detects appropriate chunking hints based on file extension.
 * Includes version information (content hash + file timestamp) for sync operations.
 *
 * The document's id is the file's absolute, normalised path (`/cwd/docs/a.md` for `docs/a.md`, `./docs/a.md` and
 * `docs/../docs/a.md` alike), so one file is one document however it was named (#3027). A `..` after a symbolic link
 * is resolved through the link, as the read is, so the id always names the file that is read. The `path` metadata is the
 * same. The file is read by its exact name: one ending in whitespace is not trimmed.
 *
 * @param path Path to the file
 * @param metadata Additional metadata to attach
 */
final case class FileLoader(
  path: Path,
  metadata: Map[String, String] = Map.empty
) extends DocumentLoader {

  def load(): Iterator[LoadResult] = {
    val file = path.toFile

    // A missing path, or one that is not a file, names no document (so RAG.sync skips its
    // deletion pass for the run, the safe default); a file that exists but cannot be extracted
    // names the document it is indexed as, so sync keeps that document's indexed version.
    if (!file.exists()) {
      Iterator(
        LoadResult.failure(
          path.toString,
          ProcessingError("load", s"File not found: $path")
        )
      )
    } else if (!file.isFile) {
      Iterator(
        LoadResult.failure(
          path.toString,
          ProcessingError("load", s"Not a file: $path")
        )
      )
    } else {
      Iterator(loadFile(file))
    }
  }

  /**
   * Loads the document named by `path`, reading its bytes from `real`, the link-free real path a caller has already
   * checked. Used by [[DirectoryLoader]] so that a link retargeted after the check is never followed again: the
   * read goes to the checked target, and fails if `real` no longer resolves to itself (a component was replaced by
   * a link) or is no longer a regular file.
   */
  private[loader] def loadFrom(real: Path): Iterator[LoadResult] = loadFrom(real, FileLoader.idOf(path))

  /** [[loadFrom]], the document indexed as `docId` (a [[DirectoryLoader]]'s root-relative id). */
  private[loader] def loadFrom(real: Path, docId: String): Iterator[LoadResult] =
    if (
      Try(real.toRealPath()).toOption.contains(real) &&
      java.nio.file.Files.isRegularFile(real, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    ) Iterator(loadFile(path.toFile, real.toFile, docId))
    else
      Iterator(
        LoadResult.failure(
          path.toString,
          ProcessingError("load", s"Changed since it was listed: $path")
        )
      )

  private def loadFile(file: File): LoadResult = loadFile(file, file, FileLoader.idOf(path))

  /**
   * `file` names the document; `content` is where its bytes, size and modification time are read; `docId` is the id
   * it is indexed under.
   */
  private def loadFile(file: File, content: File, docId: String): LoadResult = {
    val absolute = FileLoader.idOf(file.toPath)
    // the exact file, never a trimmed or unquoted form of its name (#3027)
    TikaDocumentExtractor.extractFromFile(content.getAbsoluteFile) match {
      case Left(error) =>
        LoadResult.failure(
          absolute,
          ProcessingError("extract", error.message),
          documentId = docId // the id loadFile gives the document on success
        )

      case Right(document) =>
        val text = document.text
        val version = DocumentVersion.fromContent(
          text,
          Some(content.lastModified())
        )

        val doc = Document(
          id = docId,
          content = text,
          metadata = metadata ++ Map(
            "source"       -> file.getName,
            "path"         -> absolute,
            "extension"    -> getExtension(file.getName),
            "lastModified" -> content.lastModified().toString,
            "size"         -> content.length().toString
          ),
          hints = Some(detectHints(file)),
          version = Some(version)
        )
        LoadResult.success(doc)
    }
  }

  private def detectHints(file: File): DocumentHints = {
    val ext = getExtension(file.getName).toLowerCase(java.util.Locale.ROOT)
    ext match {
      case "md" | "markdown"                                                               => DocumentHints.markdown
      case "scala" | "java" | "py" | "js" | "ts" | "go" | "rs" | "c" | "cpp" | "h" | "hpp" => DocumentHints.code
      case _                                                                               => DocumentHints.prose
    }
  }

  private def getExtension(name: String): String =
    name.lastIndexOf('.') match {
      case -1 => ""
      case i  => name.substring(i + 1)
    }

  override def estimatedCount: Option[Int] = Some(1)

  def description: String = s"FileLoader($path)"
}

object FileLoader {

  /**
   * The id a file is indexed under (#3027): its absolute path with `.` removed and each `..` resolved as the file system
   * resolves it. A `..` after a symbolic link climbs out of the link's target, not out of the link's directory:
   * `docs/link/../a.md` with `docs/link -> archive/sub` is `archive/a.md`, so the link is replaced by its real path
   * before the `..` applies. Every other `..` is lexical (`docs/../docs/a.md` is `docs/a.md`), and a path with no `..`
   * keeps its links, so a tree reached through a linked root keeps the ids it is named by. On Windows, which resolves
   * every `..` lexically before following links, the id is lexical too: it names the file Windows reads.
   */
  private[rag] def idOf(path: Path): String = {
    val absolute = path.toAbsolutePath
    // Windows collapses `..` in a path before it follows any link (GetFullPathName), so there the read, and the id,
    // are lexical
    val lexicalDotDot = absolute.getFileSystem.getSeparator == "\\"
    val root          = Option(absolute.getRoot)
    val resolved = absolute.iterator().asScala.foldLeft(root.getOrElse(absolute.getFileSystem.getPath(""))) {
      case (prefix, name) if name.toString == "." => prefix
      case (prefix, name) if name.toString == ".." =>
        val real =
          if (!lexicalDotDot && java.nio.file.Files.isSymbolicLink(prefix))
            scala.util.Try(prefix.toRealPath()).getOrElse(prefix)
          else prefix
        Option(real.getParent).getOrElse(real)
      case (prefix, name) => prefix.resolve(name.toString)
    }
    resolved.toString
  }

  def apply(path: String): FileLoader =
    FileLoader(new File(path).toPath)

  def apply(path: String, metadata: Map[String, String]): FileLoader =
    FileLoader(new File(path).toPath, metadata)

  def apply(file: File): FileLoader =
    FileLoader(file.toPath)
}
