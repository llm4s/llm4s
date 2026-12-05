package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import upickle.default.{ Reader, Writer }

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.util.Try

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
   * numbers), and `\r\n` line endings are read as `\n`. A missing or `null` `referenceOutput` is `None`; missing
   * `tags` and `metadata` are empty, but present ones must be an array of strings and an object of strings.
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
   * refused before anything is written, since `readJsonl` would refuse the file.
   */
  def writeJsonl[I: Writer, R: Writer](dataset: Dataset[I, R], path: Path): Result[Unit] = {
    val repeated = dataset.examples.groupBy(_.id.value).collect { case (id, es) if es.size > 1 => id }.toSeq.sorted
    if (repeated.nonEmpty)
      Left(ValidationError("dataset", s"ids must be unique; repeated: ${repeated.mkString(", ")}"))
    else {
      val text = dataset.examples.map(e => DatasetVersion.canonicalLine(e) + "\n").mkString
      Try(Files.write(path, text.getBytes(StandardCharsets.UTF_8))).toEither.left
        .map(e => ProcessingError("eval-dataset-write", s"cannot write $path: ${e.getMessage}", Some(e)))
        .map(_ => ())
    }
  }

  private def decodeLines[I: Reader, R: Reader](path: Path, text: String): Result[List[Example[I, R]]] = {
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
