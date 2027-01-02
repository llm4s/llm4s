package org.llm4s.llmconnect

import org.llm4s.annotation.Stable
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

/**
 * The JSON in a model's reply, found the way llm4s itself finds it (#2952): `LLMClient.completeStructured`, an agent
 * built with `withOutput` and `AgentResult.decodeOutput` all read a reply through this, so an application that reads
 * one too - a middleware judging an answer before the agent accepts it, say - reads the same JSON they do. One
 * difference: the answer of `completeStructured` and of `withOutput` is always an object, so they also pass over an
 * array in the prose before it, such as the citation `[1]`, which [[JsonReply.extract]] returns.
 *
 * A reply is read leniently, because models wrap JSON in prose and fences: a surrounding Markdown code fence is
 * stripped and, when what is left is not JSON itself, the first balanced `{...}` or `[...]` block that parses is taken
 * (string and escape aware), skipping earlier bracket pairs in the prose and anything after the JSON. At most 16
 * candidate starts are tried, so the cost stays linear in practice. A document nested more than 512 levels deep is
 * refused: a value that deep overflows the stack of whatever reads it.
 */
@Stable
object JsonReply {

  /**
   * The JSON text in `reply`, trimmed; when none is found, the trimmed reply itself, so the caller that parses it
   * reports why it is not JSON.
   */
  def extract(reply: String): String = {
    val text = unfenced(reply)
    if (isJson(text)) text else firstBlock(text, Set('{', '[')).getOrElse(text)
  }

  /**
   * The JSON value in `reply`, read as [[extract]] finds it. A reply with no JSON in it, or whose JSON is `null`, is a
   * `ValidationError` for the field `output` whose one violation is the problem as an agent reports it to the model,
   * such as `$: the answer is not JSON: ...`.
   */
  def parse(reply: String): Result[ujson.Value] =
    problemOrJson(reply).left.map(problem => ValidationError("output", problem))

  /** [[parse]] with the problem as text: what an agent's output check reports. */
  private[llm4s] def problemOrJson(reply: String): Either[String, ujson.Value] = problemOrValue(extract(reply))

  /** [[problemOrJson]] for an answer that is always an object, found as [[extractObject]] finds it. */
  private[llm4s] def problemOrObject(reply: String): Either[String, ujson.Value] = problemOrValue(extractObject(reply))

  private def problemOrValue(json: String): Either[String, ujson.Value] =
    BoundedJson.read(json) match {
      case Left(e)           => Left(s"$$: the answer is not JSON: ${e.message}")
      case Right(ujson.Null) => Left("$: the answer is JSON null")
      case Right(json)       => Right(json)
    }

  /**
   * The JSON array in `reply` (`open = '['`) or object (`open = '{'`), found as [[extract]] finds JSON but looking past
   * blocks of the other kind in prose: the whole unfenced reply when it is JSON (of either kind, so a caller expecting
   * an object is not handed one nested in the array the reply is), else the first balanced block of that kind that
   * parses; the trimmed, unfenced reply when there is none.
   */
  private[llm4s] def extractOf(reply: String, open: Char): String = {
    val text = unfenced(reply)
    if (isJson(text)) text else firstBlock(text, Set(open)).getOrElse(text)
  }

  /**
   * The JSON in `reply` for a caller whose answer is always an object: as [[extract]], but an array in the prose before
   * the object, such as the citation `[1]`, is passed over. It is passed over whole, so an object inside an array is
   * never taken for the answer; when there is no other object, the result is [[extract]]'s.
   */
  private[llm4s] def extractObject(reply: String): String = {
    val text = unfenced(reply)
    if (isJson(text)) text else firstBlock(text, Set('{'), passOver = Set('[')).getOrElse(extract(reply))
  }

  /**
   * Finds an array in a reply without taking one from inside an unclosed JSON array of objects. A bracket in prose
   * can still be passed over. If the array is cut off, return the reply itself so the caller can report the parse error.
   */
  private[llm4s] def extractArray(reply: String): String = {
    val text = unfenced(reply)
    def startsWithObject(start: Int): Boolean = {
      val firstItem = text.indexWhere(c => !c.isWhitespace, start + 1)
      if (firstItem < 0 || text(firstItem) != '{') false
      else {
        val firstField = text.indexWhere(c => !c.isWhitespace, firstItem + 1)
        firstField >= 0 && (text(firstField) == '"' || text(firstField) == '}')
      }
    }

    if (isJson(text)) text
    else firstBlock(text, Set('['), stopAtUnbalanced = startsWithObject).getOrElse(text)
  }

  private val FencePattern = """(?s)^```[A-Za-z0-9_-]*[ \t]*\r?\n?(.*?)\r?\n?```\s*$""".r

  /** Upper bound on how many `{`/`[` start positions are tried, keeping extraction linear in practice. */
  private val MaxCandidateStarts = 16

  private def unfenced(reply: String): String = {
    val trimmed = reply.trim
    trimmed match {
      case FencePattern(inner) => inner.trim
      case _                   => trimmed
    }
  }

  // bounded, so a candidate too deep to be read is not "JSON" and is not parsed at all
  private def isJson(text: String): Boolean = BoundedJson.read(text).isRight

  /** The first block that parses and starts with one of `opens`; whole blocks starting with `passOver` are skipped. */
  private def firstBlock(
    text: String,
    opens: Set[Char],
    passOver: Set[Char] = Set.empty,
    stopAtUnbalanced: Int => Boolean = _ => false
  ): Option[String] = {
    val starts = opens ++ passOver
    @scala.annotation.tailrec
    def tryFrom(from: Int, attempts: Int): Option[String] =
      if (attempts >= MaxCandidateStarts) None
      else {
        val start = text.indexWhere(starts.contains, from)
        if (start < 0) None
        else {
          val balanced = balancedFrom(text, start)
          balanced.filter(isJson) match {
            // blocks passed over do not overlap, so they cost no attempt and the search stays linear
            case Some(block) if passOver.contains(block.head)        => tryFrom(start + block.length, attempts)
            case found @ Some(_)                                     => found
            case None if balanced.isEmpty && stopAtUnbalanced(start) => None
            case None                                                => tryFrom(start + 1, attempts + 1)
          }
        }
      }
    tryFrom(0, 0)
  }

  private def balancedFrom(text: String, start: Int): Option[String] = {
    @scala.annotation.tailrec
    def loop(i: Int, depth: Int, inString: Boolean, escaped: Boolean): Option[String] =
      if (i >= text.length) None
      else {
        val c = text.charAt(i)
        if (inString) {
          if (escaped) loop(i + 1, depth, inString = true, escaped = false)
          else if (c == '\\') loop(i + 1, depth, inString = true, escaped = true)
          else if (c == '"') loop(i + 1, depth, inString = false, escaped = false)
          else loop(i + 1, depth, inString = true, escaped = false)
        } else if (c == '"') loop(i + 1, depth, inString = true, escaped = false)
        else if (c == '{' || c == '[') loop(i + 1, depth + 1, inString = false, escaped = false)
        else if (c == '}' || c == ']') {
          if (depth == 1) Some(text.substring(start, i + 1))
          else loop(i + 1, depth - 1, inString = false, escaped = false)
        } else loop(i + 1, depth, inString = false, escaped = false)
      }
    loop(start, 0, inString = false, escaped = false)
  }
}
