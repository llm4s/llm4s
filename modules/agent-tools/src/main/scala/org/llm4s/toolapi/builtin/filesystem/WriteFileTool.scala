package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.nio.{ ByteBuffer, CharBuffer }
import java.nio.channels.{ FileChannel, WritableByteChannel }
import java.nio.charset.{ CharacterCodingException, Charset, CodingErrorAction }
import java.nio.file.attribute.{
  AclFileAttributeView,
  BasicFileAttributes,
  DosFileAttributeView,
  PosixFileAttributeView,
  PosixFileAttributes,
  PosixFilePermissions
}
import java.nio.file.{
  FileAlreadyExistsException,
  FileSystemException,
  Files,
  LinkOption,
  OpenOption,
  Path,
  Paths,
  StandardCopyOption,
  StandardOpenOption
}
import java.util.UUID
import scala.util.{ Failure, Success, Try, Using }

/**
 * Result from writing a file.
 */
case class WriteFileResult(
  path: String,
  bytesWritten: Long,
  created: Boolean,
  appended: Boolean
)

object WriteFileResult {
  implicit val writeFileResultRW: ReadWriter[WriteFileResult] = macroRW[WriteFileResult]
}

/**
 * Tool for writing file contents.
 *
 * IMPORTANT: This tool requires explicit path allowlisting for safety.
 * It will not write to any path that is not in the allowedPaths list.
 *
 * Features:
 * - Requires explicit path allowlist
 * - Optional append mode
 * - Auto-creates parent directories
 * - Size limits
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.filesystem._
 *
 * for {
 *   writeTool <- WriteFileTool.createSafe(WriteConfig(allowedPaths = Seq("/home/user/output")))
 *   registry  <- org.llm4s.toolapi.ToolRegistry.of(Seq(writeTool))
 * } yield registry
 * }}}
 */
object WriteFileTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("File write parameters")
    .withProperty(
      Schema.property(
        "path",
        Schema.string("Absolute path to the file to write")
      )
    )
    .withProperty(
      Schema.property(
        "content",
        Schema.string("Content to write to the file")
      )
    )
    .withProperty(
      Schema.property(
        "append",
        Schema.boolean("If true, append to existing file; if false, overwrite (default: false)"),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "encoding",
        Schema
          .string("Character encoding, any Java charset name such as UTF-8, ISO-8859-1 or UTF-16 (default: UTF-8)"),
        required = false
      )
    )

  /**
   * Create a write file tool with the given configuration, returning a Result for safe error handling.
   *
   * @param config Write configuration with required allowedPaths
   */
  def createSafe(config: WriteConfig): Result[ToolFunction[WriteFileResult]] =
    ToolBuilder[WriteFileResult](
      name = "write_file",
      description = s"Write content to a file. " +
        s"Allowed paths: ${config.describedAllowedPaths}. " +
        s"Blocked paths: ${config.describedBlockedPaths}. " +
        s"Maximum file size: ${config.maxFileSize / 1024}KB. " +
        s"Overwrite allowed: ${config.allowOverwrite}.",
      schema = createSchema
    ).withHandler { extractor =>
      for {
        pathStr <- extractor.getString("path")
        content <- extractor.getString("content")
        // absent or null is the default; a wrong type refuses the call, so `"append": "true"` never overwrites
        append   <- extractor.getOptionalBoolean("append").map(_.getOrElse(false))
        encoding <- extractor.getOptionalString("encoding").map(_.getOrElse("UTF-8"))
        result   <- writeFile(pathStr, content, append, encoding, config).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.write(config))
      )

  private def writeFile(
    pathStr: String,
    content: String,
    append: Boolean,
    encodingStr: String,
    config: WriteConfig
  ): Either[String, WriteFileResult] = {
    val pathResult =
      Try(Paths.get(pathStr).toAbsolutePath.normalize()).toEither.left.map(e => s"Invalid path: ${e.getMessage}")

    pathResult.flatMap { path =>
      // Security check - the real location must be in allowed paths, and the file is written there
      config.resolve(path) match {
        case None =>
          Left(
            s"Access denied: path '$pathStr' is not in allowed paths. Allowed: ${config.describedAllowedPaths}"
          )
        case Some(real) =>
          Try(Charset.forName(encodingStr)).toEither.left
            .map(_ => s"Unsupported encoding: $encodingStr")
            .flatMap(charset => encode(content, charset))
            .flatMap { contentBytes =>
              val fileExists = Files.exists(real, LinkOption.NOFOLLOW_LINKS)
              // the size the file will have: an append adds to what is already there
              val existing = if (append && fileExists) Try(Files.size(real)).getOrElse(0L) else 0L
              if (contentBytes.length > config.maxFileSize) {
                Left(s"Content too large: ${contentBytes.length} bytes (max: ${config.maxFileSize} bytes)")
              } else if (existing + contentBytes.length > config.maxFileSize) {
                Left(
                  s"File would be too large: $existing bytes plus ${contentBytes.length} appended " +
                    s"(max: ${config.maxFileSize} bytes)"
                )
              } else {
                if (fileExists && !append && !config.allowOverwrite) {
                  Left(s"File already exists and overwrite is not allowed: $pathStr")
                } else if (fileExists && !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
                  // a directory, a FIFO (whose open would block), a device: never written (#3056)
                  Left(s"Not a regular file: $pathStr")
                } else if (append && fileExists && !config.allowHardLinks && PathPolicy.hasOtherHardLinks(real)) {
                  // an append writes in place, so through a planted hard link it changes a file elsewhere (#3272)
                  Left(s"Access denied: '$pathStr' has other hard links, which are refused")
                } else {
                  parentDirectories(real, pathStr, config).flatMap { missing =>
                    Try {
                      val made = createInOrder(missing)
                      Try(writeResolved(real, contentBytes, append, config.allowOverwrite)) match {
                        case Success(created) => created
                        case Failure(e)       =>
                          // the directories this write made are removed again, deepest first (#3056)
                          made.reverse.foreach(d => Try(Files.delete(d)))
                          Failure(e).get
                      }
                    }.toEither.left.map(e => s"Failed to write file: ${reason(e)}").map { created =>
                      WriteFileResult(
                        path = path.toString,
                        bytesWritten = contentBytes.length,
                        created = created,
                        appended = append && !created
                      )
                    }
                  }
                }
              }
            }
      }
    }
  }

  /**
   * The parent directories of `real` that do not exist, outermost first, when they may be created (#3056): the
   * nearest existing ancestor must be a directory inside an allowed path, so a missing allowed directory is never
   * created, nor its ancestors outside the allowed area; and a missing allowed path is not created as a file.
   */
  private def parentDirectories(real: Path, pathStr: String, config: WriteConfig): Either[String, Seq[Path]] = {
    val roots = config.allowedRoots
    if (roots.contains(real) && !Files.exists(real, LinkOption.NOFOLLOW_LINKS))
      Left(s"Cannot write '$pathStr': it is an allowed path that does not exist, so it is not created as a file")
    else {
      val ancestors           = Iterator.iterate(real.getParent)(_.getParent).takeWhile(_ != null).toSeq
      val (missing, existing) = ancestors.span(p => !Files.exists(p, LinkOption.NOFOLLOW_LINKS))
      existing.headOption match {
        case None => Left(s"Cannot write '$pathStr': none of its parent directories exists")
        case Some(base) if !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) =>
          Left(s"Cannot write '$pathStr': '$base' is not a directory")
        case Some(base) if missing.nonEmpty && !roots.exists(root => base.startsWith(root)) =>
          Left(
            s"Cannot write '$pathStr': the allowed directory it is in does not exist, and it is not created " +
              "(create it first)"
          )
        case Some(_) if missing.nonEmpty && !config.createDirectories =>
          Left(s"Cannot write '$pathStr': its parent directory does not exist (createDirectories is off)")
        case Some(_) => Right(missing.reverse)
      }
    }
  }

  /** Creates `dirs` in order, outermost first, and returns the ones this call created. */
  private def createInOrder(dirs: Seq[Path]): Seq[Path] =
    dirs.foldLeft(Vector.empty[Path]) { (made, dir) =>
      Try(Files.createDirectory(dir)) match {
        case Success(_) => made :+ dir
        // made by someone else meanwhile: used, never removed
        case Failure(_: FileAlreadyExistsException) if Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) => made
        case Failure(e) =>
          made.reverse.foreach(d => Try(Files.delete(d)))
          throw e
      }
    }

  /** The content in `charset`, refused when a character has no encoding in it rather than written as `?`. */
  private def encode(content: String, charset: Charset): Either[String, Array[Byte]] =
    Try {
      val encoded = charset
        .newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(CharBuffer.wrap(content))
      val bytes = new Array[Byte](encoded.remaining())
      encoded.get(bytes)
      bytes
    }.toEither.left.map {
      case _: CharacterCodingException =>
        s"Content cannot be encoded as ${charset.name}: it contains characters ${charset.name} cannot represent"
      case e => s"Failed to encode content as ${charset.name}: ${e.getMessage}"
    }

  /**
   * Writes the checked final component without following a link inserted after resolution, and returns whether the
   * file was created.
   *
   *  - A new file is created with `CREATE_NEW`, so a file or link that appeared since the check is not written
   *    through. If the write fails, the partial file is removed.
   *  - An overwrite is staged: the content goes to a new temporary file in the same directory, which then replaces
   *    the target in one atomic rename. A failed or interrupted write leaves the original whole and no temporary
   *    file behind. The temporary file is owner-only while it is written (POSIX), and the replacement gets the
   *    original's owner, group and permissions (on Windows its owner and ACL); if one cannot be copied, nothing is
   *    replaced (see [[copyAccessRights]] for what NIO cannot carry over). A file that is not writable is refused, as
   *    an in-place write would be.
   *  - An append adds to the file in place (`APPEND`), so concurrent appends are not lost; it is not atomic.
   */
  private[builtin] def writeResolved(
    real: Path,
    content: Array[Byte],
    append: Boolean,
    allowOverwrite: Boolean
  ): Boolean =
    Try(
      Files.newByteChannel(real, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)
    ) match {
      case Success(channel) =>
        Try(Using.resource(channel)(writeAll(_, content))) match {
          case Success(_) => true
          case Failure(e) =>
            Try(Files.deleteIfExists(real))
            Failure(e).get
        }
      case Failure(_: FileAlreadyExistsException) if append =>
        Using.resource(
          Files.newByteChannel(real, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
        )(writeAll(_, content))
        false
      case Failure(_: FileAlreadyExistsException) if allowOverwrite =>
        replace(real, content).get
        false
      case Failure(e) => Failure(e).get
    }

  /** Replaces the regular file `real` with `content`: writes a temporary sibling and renames it over `real`. */
  private[builtin] def replace(
    real: Path,
    content: Array[Byte],
    copyAccess: (Path, Path) => Unit = copyAccessRights
  ): Try[Unit] =
    Try(Files.readAttributes(real, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)).flatMap { attributes =>
      if (!attributes.isRegularFile)
        Failure(new FileSystemException(real.toString, null, "not a regular file, so it is not replaced"))
      // a rename needs only the directory to be writable: a read-only file stays as refused as an in-place write was
      else if (!Files.isWritable(real))
        Failure(new java.nio.file.AccessDeniedException(real.toString, null, "the file is not writable"))
      else {
        val temp = stagingPath(real)
        val staged = Try {
          Using.resource(openStaging(temp)) { channel =>
            writeAll(channel, content)
            channel.force(true)
          }
          // the replacement gets the original's access rights, or the write fails: never wider ones
          copyAccess(real, temp)
          Files.move(temp, real, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
          ()
        }
        if (staged.isFailure) Try(Files.deleteIfExists(temp))
        staged
      }
    }

  /** A staging name in `real`'s directory whose length does not depend on `real`'s (a name may be up to 255 bytes). */
  private[builtin] def stagingPath(real: Path): Path =
    real.resolveSibling(s"$StagingPrefix${UUID.randomUUID()}$StagingSuffix")

  private val StagingPrefix = ".llm4s-write-"
  private val StagingSuffix = ".tmp"

  /** Whether `name` is a staging name [[stagingPath]] makes, which `list_directory` does not show. */
  private[builtin] def isStagingName(name: String): Boolean =
    name.startsWith(StagingPrefix) && name.endsWith(StagingSuffix) &&
      Try(UUID.fromString(name.drop(StagingPrefix.length).dropRight(StagingSuffix.length))).isSuccess

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  /**
   * Creates the staging file, owner-only from the moment it exists where the file system has POSIX permissions, so
   * no other user can open it while the content is written (the process umask can only narrow this further).
   */
  private[builtin] def openStaging(temp: Path): FileChannel = {
    val options = new java.util.HashSet[OpenOption]()
    options.add(StandardOpenOption.WRITE)
    options.add(StandardOpenOption.CREATE_NEW)
    options.add(LinkOption.NOFOLLOW_LINKS)
    if (supportsPosix(temp)) FileChannel.open(temp, options, PosixFilePermissions.asFileAttribute(OwnerOnly))
    else FileChannel.open(temp, options)
  }

  private def supportsPosix(path: Path): Boolean =
    path.getFileSystem.supportedFileAttributeViews().contains("posix")

  /**
   * Gives `temp` the access-relevant attributes of `original`, as an in-place write would have kept them, and throws
   * when one cannot be read or set, so the replace is refused rather than leaving a file anyone else can open.
   *
   *  - POSIX: the owner and the group, then the permission bits (in that order, since changing an owner may clear
   *    bits). An owner or group the process may not give a file (another user's file, a group it is not in) refuses
   *    the replace.
   *  - Windows (ACLs, no POSIX permissions): the owner, then the ACL.
   *
   *  - Everywhere: the DOS hidden and system flags (Windows, and Linux file systems that keep them in extended
   *    attributes), where the original has them (#3272).
   *
   * A file with a setuid, setgid or sticky bit is refused, since no portable API sets them and a replacement would
   * silently drop them (#3272). NIO does not show POSIX or macOS extended ACLs, extended attributes or security
   * labels (SELinux), so these are not carried over: the replacement has none of them. A hard link to the original
   * keeps the old content, since the replacement is a new file.
   */
  private def copyAccessRights(original: Path, temp: Path): Unit = {
    if (supportsPosix(original)) {
      if (hasSpecialBits(original))
        throw new FileSystemException(
          original.toString,
          null,
          "has a setuid, setgid or sticky bit, which a replacement cannot keep"
        )
      val from = Files.readAttributes(original, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)
      copyPosix(from, Files.getFileAttributeView(temp, classOf[PosixFileAttributeView], LinkOption.NOFOLLOW_LINKS))
    } else {
      Option(Files.getFileAttributeView(original, classOf[AclFileAttributeView], LinkOption.NOFOLLOW_LINKS))
        .zip(Option(Files.getFileAttributeView(temp, classOf[AclFileAttributeView], LinkOption.NOFOLLOW_LINKS)))
        .foreach { case (from, to) =>
          val owner = from.getOwner
          if (to.getOwner != owner) to.setOwner(owner)
          to.setAcl(from.getAcl)
        }
    }
    copyDosFlags(original, temp)
  }

  /** Whether `path`'s mode has a setuid, setgid or sticky bit, where the file system reports a mode. */
  private[builtin] def hasSpecialBits(path: Path): Boolean =
    Try(Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS)).toOption.exists {
      case mode: Integer => (mode.intValue & 0xe00) != 0
      case _             => false
    }

  /**
   * Sets on `temp` the DOS hidden and system flags `original` has. Only a flag that is set is written: a new file has
   * neither, and a file store with no DOS flags (no extended attributes) has none to lose.
   */
  private[builtin] def copyDosFlags(original: Path, temp: Path): Unit =
    Option(Files.getFileAttributeView(original, classOf[DosFileAttributeView], LinkOption.NOFOLLOW_LINKS))
      .flatMap(view => Try(view.readAttributes()).toOption)
      .filter(a => a.isHidden || a.isSystem)
      .foreach { flags =>
        val to = Files.getFileAttributeView(temp, classOf[DosFileAttributeView], LinkOption.NOFOLLOW_LINKS)
        if (to == null)
          throw new FileSystemException(temp.toString, null, "its hidden or system flag cannot be kept")
        if (flags.isHidden) to.setHidden(true)
        if (flags.isSystem) to.setSystem(true)
      }

  /** Sets `to`'s owner and group, where they differ, and then its permissions, to `from`'s. */
  private[builtin] def copyPosix(from: PosixFileAttributes, to: PosixFileAttributeView): Unit = {
    val current = to.readAttributes()
    if (current.owner != from.owner) to.setOwner(from.owner)
    if (current.group != from.group) to.setGroup(from.group)
    to.setPermissions(from.permissions)
  }

  private def writeAll(channel: WritableByteChannel, content: Array[Byte]): Unit = {
    val bytes = ByteBuffer.wrap(content)
    while (bytes.hasRemaining) channel.write(bytes)
  }
}
