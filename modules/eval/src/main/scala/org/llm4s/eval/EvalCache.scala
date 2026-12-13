package org.llm4s.eval

import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.util.Try

/**
 * The output and judge caches on disk (docs/design/llm4s-eval.md, "The runner", "Output cache").
 *
 * One file per entry, `<dir>/<kind>/<first 2 hex digits>/<sha-256 of the key>.json`, holding
 * `{"key": ..., "llm4sEvalCache": 1, "value": ...}` in [[CanonicalJson]]; `kind` is `outputs` or `scores`. An entry is
 * written atomically (a temporary file moved over the old one), so a reader never sees half of one and two runs
 * writing one key leave one whole entry. An entry that cannot be read, is of another format or holds another key is a
 * miss, logged, and the run writes it again; an entry that cannot be written is logged and the run goes on, since the
 * result it holds is already in the record.
 */
final private[eval] class EvalCache private (dir: Path) {
  import EvalCache.*

  private def file(kind: String, key: ujson.Value): Path = {
    val hash = Hashing.sha256Hex(key)
    dir.resolve(kind).resolve(hash.take(2)).resolve(s"$hash.json")
  }

  /** The value stored under `key`, if a whole entry of this format holds exactly that key. */
  def get(kind: String, key: ujson.Value): Option[ujson.Value] = {
    val path = file(kind, key)
    if (!Files.isRegularFile(path)) None
    else
      Try(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).toEither.left
        .map(e => s"cannot read it: ${LLMError.describeCause(e)}")
        .flatMap(text => BoundedJson.read(text).left.map(e => s"not JSON: ${e.message}"))
        .flatMap {
          case entry: ujson.Obj
              if entry.value.get("llm4sEvalCache").contains(ujson.Num(FormatVersion.toDouble)) &&
                entry.value.get("key").exists(k => CanonicalJson.write(k) == CanonicalJson.write(key)) =>
            entry.value.get("value").toRight("it has no value")
          case _ => Left("not an entry of this format for this key")
        } match {
        case Right(value) => Some(value)
        case Left(why) =>
          logger.warn(s"llm4s-eval: ignoring the cache entry $path, $why; it is written again")
          None
      }
  }

  /** Stores `value` under `key`, replacing an entry already there. */
  def put(kind: String, key: ujson.Value, value: ujson.Value): Unit = {
    val path  = file(kind, key)
    val entry = ujson.Obj("llm4sEvalCache" -> FormatVersion, "key" -> key, "value" -> value)
    val bytes = (CanonicalJson.write(entry) + "\n").getBytes(StandardCharsets.UTF_8)
    Try(Files.createDirectories(path.getParent)).toEither
      .flatMap(_ => DatasetFile.replaceAtomically(path, bytes))
      .left
      .foreach(e => logger.warn(s"llm4s-eval: cannot write the cache entry $path: ${LLMError.describeCause(e)}"))
  }
}

private[eval] object EvalCache {

  private val logger = LoggerFactory.getLogger(classOf[EvalCache])

  val FormatVersion = 1

  val Outputs = "outputs"
  val Scores  = "scores"

  /** The cache in `dir`, created if missing; a `Left` when it cannot be. */
  def open(dir: Path): Result[EvalCache] =
    Try(Files.createDirectories(dir)).toEither
      .map(_ => new EvalCache(dir))
      .left
      .map(e =>
        ProcessingError(
          "eval-cache",
          s"cannot create the output cache directory $dir: ${LLMError.describeCause(e)}",
          Some(e)
        )
      )
}
