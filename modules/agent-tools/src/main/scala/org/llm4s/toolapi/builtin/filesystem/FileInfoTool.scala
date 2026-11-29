package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.nio.file.{ Files, LinkOption, Paths }
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import scala.annotation.tailrec
import scala.util.{ Failure, Success, Try }

/**
 * Detailed information about a file.
 */
case class FileInfoResult(
  path: String,
  name: String,
  exists: Boolean,
  isFile: Boolean,
  isDirectory: Boolean,
  isSymlink: Boolean,
  size: Long,
  sizeHuman: String,
  createdAt: Long,
  lastModified: Long,
  lastAccessed: Long,
  isReadable: Boolean,
  isWritable: Boolean,
  isExecutable: Boolean,
  extension: Option[String]
)

object FileInfoResult {
  implicit val fileInfoResultRW: ReadWriter[FileInfoResult] = macroRW[FileInfoResult]
}

/**
 * Tool for getting detailed file information.
 *
 * Features:
 * - File metadata (size, timestamps)
 * - File type detection
 * - Permission checks
 * - Human-readable size formatting
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.filesystem._
 *
 * for {
 *   infoTool <- FileInfoTool.createSafe(FileConfig(allowedPaths = Some(Seq("/srv/agent-data"))))
 *   registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(infoTool))
 * } yield registry
 * }}}
 */
object FileInfoTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("File info parameters")
    .withProperty(
      Schema.property(
        "path",
        Schema.string("Absolute path to the file or directory")
      )
    )

  /**
   * Create a file info tool with the given configuration, returning a Result for safe error handling.
   */
  def createSafe(config: FileConfig = FileConfig()): Result[ToolFunction[FileInfoResult]] =
    ToolBuilder[FileInfoResult](
      name = "file_info",
      description = "Get detailed information about a file or directory including size, " +
        "timestamps, type, and permissions. " +
        s"Blocked paths: ${config.describedBlockedPaths}. " +
        config.describedAllowedPaths.map(p => s"Allowed paths: $p").getOrElse(""),
      schema = createSchema
    ).withHandler { extractor =>
      for {
        pathStr <- extractor.getString("path")
        result  <- getFileInfo(pathStr, config).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.ReadOnlyLocal)
      )

  /**
   * Default file info tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[FileInfoResult]] = createSafe()

  private def getFileInfo(
    pathStr: String,
    config: FileConfig
  ): Either[String, FileInfoResult] = {
    val path =
      Try(Paths.get(pathStr).toAbsolutePath.normalize()).toEither.left.map(e => s"Invalid path: ${e.getMessage}")

    path.flatMap { p =>
      // Security check: the policy judges the real location, and that location is what is described (#3056)
      config.resolve(p) match {
        case None       => Left(s"Access denied: path '$pathStr' is not allowed")
        case Some(real) =>
          // The filesystem root "/" or a drive such as C:\ has no file name: name it by its path (#2670)
          val name = Option(p.getFileName).fold(p.toString)(_.toString)
          PathPolicy.unfollowedRealPath(p).left.map(e => s"Failed to get file info: $e").flatMap { unfollowed =>
            // the link itself unless links are followed; the resolved target when they are
            val described = if (config.followSymlinks) real else unfollowed
            Try(Files.readAttributes(described, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)) match {
              // nothing there, or a parent that is not a directory: what Files.exists answered before
              case Failure(_) if !Files.exists(described, LinkOption.NOFOLLOW_LINKS) =>
                Right(
                  FileInfoResult(
                    path = p.toString,
                    name = name,
                    exists = false,
                    isFile = false,
                    isDirectory = false,
                    isSymlink = false,
                    size = 0,
                    sizeHuman = "0 B",
                    createdAt = 0,
                    lastModified = 0,
                    lastAccessed = 0,
                    isReadable = false,
                    isWritable = false,
                    isExecutable = false,
                    extension = extractExtension(name)
                  )
                )
              case Failure(e) => Left(s"Failed to get file info: ${reason(e)}")
              case Success(attrs) =>
                val size = if (attrs.isRegularFile) attrs.size() else 0L
                // a link described as itself has no permissions of its own: they would be its target's
                val permitted = !attrs.isSymbolicLink
                Right(
                  FileInfoResult(
                    path = p.toString,
                    name = name,
                    exists = true,
                    isFile = attrs.isRegularFile,
                    isDirectory = attrs.isDirectory,
                    // read apart from the attributes, which describe the target when the link is followed
                    isSymlink = Files.isSymbolicLink(unfollowed),
                    size = size,
                    sizeHuman = humanReadableSize(size),
                    createdAt = attrs.creationTime().toMillis,
                    lastModified = attrs.lastModifiedTime().toMillis,
                    lastAccessed = attrs.lastAccessTime().toMillis,
                    isReadable = permitted && Files.isReadable(described),
                    isWritable = permitted && Files.isWritable(described),
                    isExecutable = permitted && Files.isExecutable(described),
                    extension = extractExtension(name)
                  )
                )
            }
          }
      }
    }
  }

  private def extractExtension(name: String): Option[String] = {
    val dotIndex = name.lastIndexOf('.')
    if (dotIndex > 0 && dotIndex < name.length - 1) {
      Some(name.substring(dotIndex + 1))
    } else {
      None
    }
  }

  private val FileSizeUnits = Seq("KB", "MB", "GB", "TB", "PB")

  private def humanReadableSize(bytes: Long): String = {
    @tailrec
    def calculate(currentSize: Double, remainingUnits: Seq[String]): String =
      if (currentSize < 1024 || remainingUnits.tail.isEmpty) {
        // Locale.ROOT: the decimal separator is '.' whatever the JVM's default locale (#2669)
        String.format(Locale.ROOT, "%.1f %s", Double.box(currentSize), remainingUnits.head)
      } else {
        calculate(currentSize / 1024, remainingUnits.tail)
      }

    if (bytes < 1024) {
      s"$bytes B"
    } else {
      calculate(bytes.toDouble / 1024, FileSizeUnits)
    }
  }
}
