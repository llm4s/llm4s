package org.llm4s.imagegeneration

import java.nio.file.{ AtomicMoveNotSupportedException, Files, Path, StandardCopyOption }
import java.nio.file.attribute.PosixFileAttributeView
import java.util.UUID
import scala.util.Try

/** Writing an image file without truncating one in place (#3140); shared by generation and processing. */
private[llm4s] object ImageFiles {

  /**
   * Writes `bytes` to a temporary file beside `path` and moves it into place, so a failed write leaves no
   * partial file at `path`. Without `overwrite` an existing `path` is a `FileAlreadyExistsException` and is
   * left untouched; with it the move replaces the file, atomically where the file system can.
   *
   * The temporary file is made with `createFile`, not `createTempFile`, so a new image gets the permissions a plain
   * `Files.write` gives it (the umask's) rather than owner-only ones, and a replaced file keeps its POSIX permissions.
   */
  def writeAtomically(path: Path, bytes: Array[Byte], overwrite: Boolean): Either[Throwable, Unit] = {
    val target = path.toAbsolutePath.normalize()
    Try(Files.createFile(target.resolveSibling(s".${target.getFileName}.${UUID.randomUUID()}.tmp"))).toEither.flatMap {
      temp =>
        // Permissions are copied after the write: a read-only target would make the temporary file unwritable.
        val moved = Try(Files.write(temp, bytes))
          .flatMap(_ => Try(keepPermissions(target, temp)))
          .flatMap(_ => move(temp, target, overwrite))
          .toEither
        if (moved.isLeft) Try(Files.deleteIfExists(temp))
        moved
    }
  }

  /** Gives `temp` the POSIX permissions of an existing `target`, so replacing the file does not change who can read it. */
  private def keepPermissions(target: Path, temp: Path): Unit =
    if (Files.exists(target)) {
      Option(Files.getFileAttributeView(target, classOf[PosixFileAttributeView])).foreach { view =>
        Files.setPosixFilePermissions(temp, view.readAttributes().permissions())
      }
    }

  private def move(temp: Path, target: Path, overwrite: Boolean): Try[Unit] =
    if (!overwrite) Try(Files.move(temp, target)).map(_ => ())
    else
      Try(Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
        .recoverWith { case _: AtomicMoveNotSupportedException =>
          Try(Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING))
        }
        .map(_ => ())
}
