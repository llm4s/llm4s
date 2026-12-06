package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.{ Dataset, Example }
import upickle.default.Writer

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * The version of a dataset's content: the sha-256, in lowercase hex, of its examples' canonical JSONL.
 *
 * Each example is one line in the [[CanonicalJson canonical encoding]] of the object `id`, `input`, `metadata`,
 * `referenceOutput` (`null` for `None`) and `tags` (sorted), each line followed by `\n`, the lines sorted by id
 * (then by their text, should two examples share an id). So the version depends on the examples alone: not on their
 * order, the order of their tags, metadata or object keys, nor on the dataset's id, name, description, schemas or
 * timestamps. Numbers are read by value, so an `Int` 2 and a `Double` 2.0 give one version.
 *
 * A `Set` inside an input or reference output is hashed in the order upickle writes it, which is its iteration
 * order; give such a field a sorted collection for a version that is independent of it.
 *
 * @param value the 64-character lowercase hex digest
 */
@Experimental
final case class DatasetVersion(value: String) {
  override def toString: String = value
}

@Experimental
object DatasetVersion {

  /** The version of `dataset`'s examples; `I` and `R` are written with their upickle `Writer`. */
  def of[I: Writer, R: Writer](dataset: Dataset[I, R]): DatasetVersion = {
    val lines  = dataset.examples.map(e => (e.id.value, canonicalLine(e))).sorted
    val digest = MessageDigest.getInstance("SHA-256")
    lines.foreach { case (_, line) => digest.update((line + "\n").getBytes(StandardCharsets.UTF_8)) }
    DatasetVersion(digest.digest().map(b => f"${b & 0xff}%02x").mkString)
  }

  /** The canonical JSON of one example, as `DatasetVersion` hashes it and `DatasetFile` writes it. */
  private[eval] def canonicalLine[I: Writer, R: Writer](example: Example[I, R]): String =
    CanonicalJson.write(
      ujson.Obj(
        "id"              -> ujson.Str(example.id.value),
        "input"           -> upickle.default.writeJs(example.input),
        "metadata"        -> ujson.Obj.from(example.metadata.map { case (k, v) => k -> ujson.Str(v) }),
        "referenceOutput" -> example.referenceOutput.fold[ujson.Value](ujson.Null)(r => upickle.default.writeJs(r)),
        "tags"            -> ujson.Arr.from(example.tags.toSeq.sorted.map(ujson.Str(_)))
      )
    )
}
