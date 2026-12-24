package org.llm4s.eval

import cats.syntax.all.*
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import upickle.default.{ Reader, Writer }

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.nio.file.{ AtomicMoveNotSupportedException, Files, Path, StandardCopyOption, StandardOpenOption }
import java.time.Instant
import java.util.UUID
import scala.util.{ Try, Using }

/**
 * A golden set on disk, as JSONL: one example per line, the format `JsonlCodec` reads and writes (`id`, `input`,
 * `referenceOutput`, `tags`, `metadata`), with `input` and `referenceOutput` decoded to typed values.
 *
 * `DatasetStore.importJsonl` skips a line it cannot read and counts it, which suits an interactive store. In a golden
 * set a skipped case is a silent hole, so `readJsonl` refuses the whole file instead and names the line.
 */
@Experimental
object DatasetFile {

  /**
   * Reads the dataset in `path`. Every line must decode, its `input` as `I` and its `referenceOutput` as `R`, and ids
   * must be unique; a failure names the file and the line. A blank line is skipped (it still counts in line
   * numbers), and `\r\n` line endings are read as `\n`. A file that starts with a byte order mark is refused, with a
   * message that says so. A missing or `null` `referenceOutput` is `None`; missing `tags` and `metadata` are empty,
   * but present ones must be an array of strings and an object of strings.
   *
   * A `null` `input` is refused, since upickle would read it as a Java `null` (a `String`) or as `0` (an `Int`): a
   * case with no input. An `I` that is an `Option` reads it as `None`, and an `I` that is `ujson.Value` as
   * `ujson.Null`; both are kept.
   *
   * Decoding is upickle's `Reader`, as lenient as upickle is: a JSON number or boolean reads into a `String`
   * (`5` as `"5"`), and a numeric string into a number (`"5"` as `5`). A file that must hold one JSON type per field
   * declares `I` and `R` as `ujson.Value` and checks it; such an input also accepts a JSON `null`.
   *
   * The dataset gets a fresh id, an empty description and the current time; its examples, and so its
   * [[DatasetVersion]], come from the file alone.
   *
   * @param path the JSONL file, UTF-8
   * @param name the dataset's name
   */
  def readJsonl[I: Reader, R: Reader](path: Path, name: String): Result[Dataset[I, R]] =
    for {
      bytes <- Try(Files.readAllBytes(path)).toEither.left
        .map(e => ProcessingError("eval-dataset-read", s"cannot read $path: ${e.getMessage}", Some(e)))
      // A decoder that reports a malformed sequence, where `new String(bytes, UTF_8)` would replace it silently.
      text <- Try(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString).toEither.left
        .map(e => ProcessingError("eval-dataset-read", s"$path is not UTF-8: ${e.getMessage}", Some(e)))
      examples <- decodeLines[I, R](path, text)
    } yield Dataset[I, R](
      id = DatasetId.generate(),
      name = name,
      description = "",
      examples = examples,
      createdAt = Instant.now()
    )

  /**
   * Writes `dataset`'s examples to `path`, replacing it: one line per example in the dataset's order, each in the
   * canonical form [[DatasetVersion]] hashes and ending in `\n` on every platform. A dataset with a repeated id is
   * refused before anything is written, since `readJsonl` would refuse the file; so is one with an example whose
   * `Writer` throws, and the error names the example.
   *
   * The text goes to a new file beside the target first, is forced to disk, and is then moved onto the target
   * (atomically where the file system can), so a write that fails leaves an existing golden file as it was. If `path`
   * is a symbolic link, the file it points to is replaced and the link is kept; an existing file keeps its POSIX
   * permissions. The directory itself is not forced, so after a crash the file may still hold the old content.
   */
  def writeJsonl[I: Writer, R: Writer](dataset: Dataset[I, R], path: Path): Result[Unit] = {
    val repeated = dataset.examples.groupBy(_.id.value).collect { case (id, es) if es.size > 1 => id }.toSeq.sorted
    if (repeated.nonEmpty)
      Left(ValidationError("dataset", s"ids must be unique; repeated: ${repeated.mkString(", ")}"))
    else
      for {
        lines <- dataset.examples.traverse(encodeLine(path, _))
        _ <- replaceAtomically(path, lines.mkString.getBytes(StandardCharsets.UTF_8)).left
          .map(e => ProcessingError("eval-dataset-write", s"cannot write $path: ${e.getMessage}", Some(e)))
      } yield ()
  }

  /** `example`'s line, with its `\n`. A `Writer` is the caller's code, so one that throws is a `Left` too. */
  private def encodeLine[I: Writer, R: Writer](path: Path, example: Example[I, R]): Result[String] =
    Try(DatasetVersion.canonicalLine(example) + "\n").toEither.left.map { e =>
      val why = s"example '${example.id.value}' does not encode: ${LLMError.describeCause(e)}"
      ProcessingError("eval-dataset-write", s"cannot write $path: $why", Some(e))
    }

  /**
   * Writes `bytes` to a new file beside the file `path` names, forces them to disk, then moves the new file onto it;
   * the new file never outlives a failure.
   *
   *  - A `path` that exists is resolved with `toRealPath` first, so a symbolic link stays a link and the file it points
   *    to gets the content. (A link whose target does not exist yet is replaced by a regular file.)
   *  - An existing file's POSIX permissions are copied onto the new file, where the file system has them. A new file
   *    is created as `Files.write` creates one, so it gets the permissions a plain write would give it (a
   *    `Files.createTempFile` would make it readable by its owner only). Owner and group are not copied.
   */
  private[eval] def replaceAtomically(path: Path, bytes: Array[Byte]): Either[Throwable, Unit] =
    (for {
      target <- Try(if (Files.exists(path)) path.toRealPath() else path.toAbsolutePath)
      tmp = target.resolveSibling(s".${target.getFileName}.${UUID.randomUUID()}.tmp")
      _ <- writeForced(tmp, bytes)
        .flatMap(_ => copyPosixPermissions(target, tmp))
        .flatMap(_ => moveOnto(tmp, target))
        .recoverWith { case e =>
          val _ = Try(Files.deleteIfExists(tmp))
          scala.util.Failure(e)
        }
    } yield ()).toEither

  private def writeForced(file: Path, bytes: Array[Byte]): Try[Unit] =
    Using(FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) { channel =>
      val buffer = ByteBuffer.wrap(bytes)
      while (buffer.hasRemaining) { val _ = channel.write(buffer) }
      channel.force(true)
    }

  private def copyPosixPermissions(from: Path, to: Path): Try[Unit] =
    if (Files.exists(from) && from.getFileSystem.supportedFileAttributeViews.contains("posix"))
      Try(Files.setPosixFilePermissions(to, Files.getPosixFilePermissions(from))).map(_ => ())
    else scala.util.Success(())

  private def moveOnto(tmp: Path, target: Path): Try[Unit] =
    Try(Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
      .recoverWith { case _: AtomicMoveNotSupportedException =>
        Try(Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING))
      }
      .map(_ => ())

  private def decodeLines[I: Reader, R: Reader](path: Path, text: String): Result[List[Example[I, R]]] =
    if (text.startsWith("\uFEFF"))
      Left(
        ValidationError(
          s"$path line 1",
          "the file starts with a UTF-8 byte order mark (U+FEFF); save it as UTF-8 without one"
        )
      )
    else decodeText[I, R](path, text)

  private def decodeText[I: Reader, R: Reader](path: Path, text: String): Result[List[Example[I, R]]] = {
    val numbered = text
      .split("\n", -1)
      .toList
      .zipWithIndex
      .map { case (line, i) => (i + 1, line.stripSuffix("\r")) }
      .filter { case (_, line) => line.trim.nonEmpty }

    def invalid(lineNo: Int, reason: String) = ValidationError(s"$path line $lineNo", reason)

    val decoded = numbered.foldLeft[Result[List[(Int, Example[I, R])]]](Right(Nil)) {
      case (Right(acc), (lineNo, line)) =>
        decodeLine[I, R](line).left.map(invalid(lineNo, _)).map(e => (lineNo, e) :: acc)
      case (left, _) => left
    }

    decoded.flatMap { reversed =>
      val examples = reversed.reverse
      val repeated = examples.groupBy(_._2.id.value).toSeq.filter(_._2.size > 1).sortBy(_._2.head._1)
      repeated.headOption match {
        case Some((id, at)) =>
          Left(invalid(at.head._1, s"id '$id' is repeated: ${at.map("line " + _._1).mkString(", ")}"))
        case None => Right(examples.map(_._2))
      }
    }
  }

  private def decodeLine[I: Reader, R: Reader](line: String): Either[String, Example[I, R]] =
    for {
      json <- Try(ujson.read(line)).toEither.left.map(e => s"not valid JSON: ${e.getMessage}")
      obj  <- json.objOpt.toRight("not a JSON object")
      id   <- obj.get("id").flatMap(_.strOpt).toRight("no string 'id'")
      inJs <- obj.get("input").toRight("no 'input'")
      input <- Try(upickle.default.read[I](inJs)).toEither.left
        .map(e => s"'input' does not decode: ${e.getMessage}")
        // `I` is erased here, so an Int that upickle read from null is still a null box, not yet 0
        .filterOrElse(_ != null, "'input' is null; a case needs an input")
      reference <- obj.get("referenceOutput").filterNot(_.isNull) match {
        case None => Right(None)
        case Some(js) =>
          Try(upickle.default.read[R](js)).toEither.left
            .map(e => s"'referenceOutput' does not decode: ${e.getMessage}")
            .map(Some(_))
      }
      tags     <- tagsOf(obj.get("tags"))
      metadata <- metadataOf(obj.get("metadata"))
    } yield Example[I, R](ExampleId(id), input, reference, tags, metadata)

  private def tagsOf(js: Option[ujson.Value]): Either[String, Set[String]] = js match {
    case None                                                         => Right(Set.empty)
    case Some(ujson.Arr(values)) if values.forall(_.strOpt.isDefined) => Right(values.flatMap(_.strOpt).toSet)
    case Some(_)                                                      => Left("'tags' is not an array of strings")
  }

  private def metadataOf(js: Option[ujson.Value]): Either[String, Map[String, String]] = js match {
    case None => Right(Map.empty)
    case Some(ujson.Obj(values)) if values.values.forall(_.strOpt.isDefined) =>
      Right(values.map { case (k, v) => k -> v.str }.toMap)
    case Some(_) => Left("'metadata' is not an object of strings")
  }
}
