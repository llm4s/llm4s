package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.nio.file.{ FileSystems, Files, LinkOption, Path, PathMatcher, Paths }
import java.nio.file.attribute.BasicFileAttributes
import scala.jdk.CollectionConverters._
import scala.collection.mutable
import scala.util.{ Try, Using }

/**
 * Information about a single file or directory entry.
 */
case class FileEntry(
  name: String,
  path: String,
  isDirectory: Boolean,
  isFile: Boolean,
  isSymlink: Boolean,
  size: Long,
  lastModified: Long
)

object FileEntry {
  implicit val fileEntryRW: ReadWriter[FileEntry] = macroRW[FileEntry]
}

/**
 * Result from listing a directory.
 *
 * @param totalFiles the regular files among `entries`, the page returned, not the whole directory
 * @param totalDirectories the directories among `entries`, the page returned, not the whole directory
 * @param truncated whether the directory has more entries the listing would show than `entries` holds
 */
case class ListDirectoryResult(
  path: String,
  entries: Seq[FileEntry],
  totalFiles: Int,
  totalDirectories: Int,
  truncated: Boolean
)

object ListDirectoryResult {
  implicit val listDirectoryResultRW: ReadWriter[ListDirectoryResult] = macroRW[ListDirectoryResult]
}

/**
 * Tool for listing directory contents.
 *
 * Features:
 * - List files and directories
 * - File metadata (size, modified time)
 * - Configurable max entries
 * - Optional name pattern (a glob over entry names)
 * - Path restrictions
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.filesystem._
 *
 * // a directory reached through a link (`/tmp` on macOS) is refused unless followSymlinks is set
 * for {
 *   listTool <- ListDirectoryTool.createSafe(FileConfig(allowedPaths = Some(Seq("/srv/agent-data"))))
 *   registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(listTool))
 * } yield registry
 * }}}
 */
object ListDirectoryTool {

  private val MaxEntries = 100

  private def createSchema = Schema
    .`object`[Map[String, Any]]("Directory listing parameters")
    .withProperty(
      Schema.property(
        "path",
        Schema.string("Absolute path to the directory to list")
      )
    )
    .withProperty(
      Schema.property(
        "max_entries",
        Schema.integer(s"Maximum number of entries to return, 1 to $MaxEntries (default: $MaxEntries)"),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "include_hidden",
        Schema.boolean("Include hidden files (starting with .) (default: false)"),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "pattern",
        Schema.string(
          "Optional glob matched against entry names in this directory, not paths, so '*.scala' lists the Scala " +
            "files and a name pattern cannot contain '/'. An absent or null pattern lists every name"
        ),
        required = false
      )
    )

  /**
   * Create a list directory tool with the given configuration, returning a Result for safe error handling.
   */
  def createSafe(config: FileConfig = FileConfig()): Result[ToolFunction[ListDirectoryResult]] =
    ToolBuilder[ListDirectoryResult](
      name = "list_directory",
      description = s"List contents of a directory. Returns file names, sizes, and types. " +
        s"Maximum entries: $MaxEntries. " +
        s"Optional glob 'pattern' lists only the entry names it matches (e.g. '*.scala'). " +
        s"Blocked paths: ${config.describedBlockedPaths}. " +
        config.describedAllowedPaths.map(p => s"Allowed paths: $p").getOrElse(""),
      schema = createSchema
    ).withHandler { extractor =>
      for {
        pathStr <- extractor.getString("path")
        // absent or null is the default; a wrong type refuses the call
        maxEntries <- extractor
          .getOptionalInt("max_entries")
          .map(_.getOrElse(MaxEntries).max(1).min(MaxEntries))
        includeHidden <- extractor.getOptionalBoolean("include_hidden").map(_.getOrElse(false))
        pattern       <- extractor.getOptionalString("pattern")
        result <- listDirectory(pathStr, maxEntries, includeHidden, pattern, config).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.ReadOnlyLocal)
      )

  /**
   * Default list directory tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[ListDirectoryResult]] = createSafe()

  private def listDirectory(
    pathStr: String,
    maxEntries: Int,
    includeHidden: Boolean,
    pattern: Option[String],
    config: FileConfig
  ): Either[String, ListDirectoryResult] = {
    val pathResult =
      Try(Paths.get(pathStr).toAbsolutePath.normalize()).toEither.left.map(e => s"Invalid path: ${e.getMessage}")

    patternMatcher(pattern).flatMap { nameMatcher =>
      pathResult.flatMap { path =>
        // the entries are resolved once, for the directory and every child judged below
        val entries = config.entries
        // Security check: the policy judges the real location, and the directory is listed from that resolved path
        PathPolicy.resolve(path, entries) match {
          case None =>
            Left(s"Access denied: path '$pathStr' is not allowed")
          case Some(real) =>
            // Without followSymlinks, a directory that is itself a symbolic link is refused, as read_file refuses a
            // linked file. The policy above has already judged where the path really is; this is the final-component rule.
            val directoryLinkOptions =
              if (config.followSymlinks) Array.empty[LinkOption] else Array(LinkOption.NOFOLLOW_LINKS)
            if (!Files.exists(path, directoryLinkOptions: _*)) {
              Left(s"Directory not found: $pathStr")
            } else if (!config.followSymlinks && Files.isSymbolicLink(path)) {
              Left(s"Not a directory: '$pathStr' is a symbolic link, which is not followed (followSymlinks is off)")
            } else if (!Files.isDirectory(path, directoryLinkOptions: _*)) {
              Left(s"Not a directory: $pathStr")
            } else {
              listResolved(path, real, maxEntries, includeHidden, nameMatcher, config, entries)
            }
        }
      }
    }
  }

  /**
   * The matcher for a `pattern`, or `None` when there is no pattern. The tool lists one directory, so a pattern
   * matches a name in it and never a path: one holding `/` is refused with the pattern named, and so is a malformed
   * glob, instead of a [[java.util.regex.PatternSyntaxException]] reaching the caller.
   */
  private def patternMatcher(pattern: Option[String]): Either[String, Option[PathMatcher]] =
    pattern match {
      case None => Right(None)
      case Some(p) if p.contains("/") =>
        Left(
          s"Invalid pattern '$p': a pattern matches an entry name in this directory, not a path, so it cannot contain '/'"
        )
      case Some(p) =>
        Try(FileSystems.getDefault.getPathMatcher("glob:" + p)).toEither.left
          .map(e => s"Invalid pattern '$p': ${oneLine(e)}")
          .map(Some(_))
    }

  /** An exception's message on one line, since a glob error's spans several. */
  private def oneLine(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.getClass.getName).linesIterator.mkString("; ")

  /**
   * Lists the directory at `real`, the resolved location of `path` (#3054):
   *
   *  - a child the policy refuses is left out, as the runner leaves it out, so a blocked `.ssh` is not described;
   *  - a name the `pattern` does not match is left out before the cap, so `truncated` means more matching names exist;
   *  - the stream is closed, and only the first `maxEntries` names (by name) are kept while the directory is read,
   *    so a directory of millions of entries costs one pass and `maxEntries` entries of memory;
   *  - a child whose attributes cannot be read (deleted while listed) is left out rather than failing the call;
   *  - `real` is read without following a link, before and after the listing, and the listing is refused when it is
   *    not the same directory both times, so a link swapped in for it is not listed through (#3056).
   */
  private def listResolved(
    path: Path,
    real: Path,
    maxEntries: Int,
    includeHidden: Boolean,
    nameMatcher: Option[PathMatcher],
    config: FileConfig,
    entries: PathPolicy.Entries
  ): Either[String, ListDirectoryResult] = {
    def visible(name: String): Boolean =
      (includeHidden || !name.startsWith(".")) &&
        // a write_file staging file a crash left behind is not an entry of the directory (#3272)
        !WriteFileTool.isStagingName(name) &&
        // a pattern matches a name in this directory, not a path (#4563)
        nameMatcher.forall(_.matches(Paths.get(name)))
    def allowed(name: String): Boolean = PathPolicy.resolve(real.resolve(name), entries).isDefined
    def directoryKey(): Try[Option[AnyRef]] =
      Try(Files.readAttributes(real, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)).flatMap { attrs =>
        if (attrs.isDirectory) scala.util.Success(Option(attrs.fileKey))
        else scala.util.Failure(new java.nio.file.NotDirectoryException(real.toString))
      }

    val listed = for {
      before <- directoryKey()
      names <- Try(Using.resource(Files.newDirectoryStream(real)) { stream =>
        // a max-heap of the smallest names seen, so its head is the one to drop when a smaller name arrives
        val kept = mutable.PriorityQueue.empty[String]
        var more = false
        stream.iterator().asScala.foreach { child =>
          val name = child.getFileName.toString
          if (visible(name)) {
            if (kept.size < maxEntries) { if (allowed(name)) kept.enqueue(name) }
            else if (name < kept.head) {
              if (allowed(name)) { kept.dequeue(); kept.enqueue(name); more = true }
            } else if (!more && allowed(name)) more = true
          }
        }
        (kept.dequeueAll.reverse.toSeq, more)
      })
      after <- directoryKey()
      _ <-
        if (before == after) scala.util.Success(())
        else
          scala.util.Failure(new java.nio.file.FileSystemException(real.toString, null, "changed while it was listed"))
    } yield names

    listed.toEither.left.map(e => s"Failed to list directory: ${reason(e)}").map { case (names, truncated) =>
      val described = names.flatMap { name =>
        val entryPath = real.resolve(name)
        // a link is followed only with followSymlinks, and only an allowed one is listed at all
        val linkOptions = if (config.followSymlinks) Array.empty[LinkOption] else Array(LinkOption.NOFOLLOW_LINKS)
        Try(Files.readAttributes(entryPath, classOf[BasicFileAttributes], linkOptions: _*)).toOption.map { attrs =>
          FileEntry(
            name = name,
            path = path.resolve(name).toString,
            isDirectory = attrs.isDirectory,
            isFile = attrs.isRegularFile,
            // read apart from the attributes, which describe the target when the link is followed (#3056)
            isSymlink = Files.isSymbolicLink(entryPath),
            size = if (attrs.isRegularFile) attrs.size() else 0L,
            lastModified = attrs.lastModifiedTime().toMillis
          )
        }
      }
      ListDirectoryResult(
        path = path.toString,
        entries = described,
        totalFiles = described.count(_.isFile),
        totalDirectories = described.count(_.isDirectory),
        truncated = truncated
      )
    }
  }
}
