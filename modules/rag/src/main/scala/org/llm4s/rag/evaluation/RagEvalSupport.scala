package org.llm4s.rag.evaluation

import org.llm4s.error.{ CancelledError, LLMError, ProcessingError }
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import scala.util.Try

/** What [[RagTarget]], [[RagasScorer]] and [[RagDataset]] share: hashes, names, and calls that honour interrupts. */
private[evaluation] object RagEvalSupport {

  def sha256Hex(text: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(text.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** JSON with object keys sorted and no whitespace, so a hash over it does not depend on insertion order. */
  def canonical(json: ujson.Value): String = ujson.write(sorted(json))

  private def sorted(json: ujson.Value): ujson.Value = json match {
    case o: ujson.Obj => ujson.Obj.from(o.value.toSeq.sortBy(_._1).map { case (k, v) => k -> sorted(v) })
    case a: ujson.Arr => ujson.Arr.from(a.value.map(sorted))
    case other        => other
  }

  /**
   * Whether `text` is missing or holds nothing to read: `null`, empty, or only whitespace, Unicode's included.
   * `String.trim` strips only characters up to U+0020, and `isBlank` (`Character.isWhitespace`) leaves out the
   * no-break spaces U+00A0, U+2007 and U+202F, so both are read here as blank too.
   */
  def blank(text: String): Boolean = text == null || text.forall(space)

  /** `text` without the blank characters [[blank]] reads at either end. */
  def stripped(text: String): String = text.dropWhile(space).reverse.dropWhile(space).reverse

  private def space(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

  /** Text compared as a unit's identity: stripped, inner whitespace collapsed, lowercased. */
  def identity(text: String): String =
    if (text == null) "" else text.strip.split("\\s+").mkString(" ").toLowerCase(Locale.ROOT)

  /** A part of a scorer name: lowercased, every character outside `[a-z0-9_.-]` replaced by `_`. */
  def namePart(text: String): String =
    text
      .toLowerCase(Locale.ROOT)
      .map(c => if (c.isLetterOrDigit && c < 128 || c == '_' || c == '.' || c == '-') c else '_')

  /**
   * Runs `body` for `operation`: an exception it throws is a `Left` naming it, and an interrupt is a
   * `CancelledError` with the thread's interrupt flag set again, as is a `Left` returned while the thread is
   * interrupted. `Try` alone would not do: it lets an `InterruptedException` through (`NonFatal` excludes it), and
   * `CancelledError.attempt` catches only that, so both are used.
   */
  def guarded[A](operation: String, what: String)(body: => Result[A]): Result[A] =
    CancelledError.attempt(operation) {
      Try(body).toEither.left
        .map(e => ProcessingError(operation, s"$what threw ${LLMError.describeCause(e)}", Some(e)): LLMError)
        .flatten
    }
}
