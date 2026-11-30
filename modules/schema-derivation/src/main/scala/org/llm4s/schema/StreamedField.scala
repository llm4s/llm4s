package org.llm4s.schema

import org.llm4s.annotation.Experimental

/**
 * One string field of a structured answer, read as the answer streams (#2921): feed it each piece of text as it
 * arrives - an agent's `AgentEvents.TextDelta`, a client's `StreamedChunk` - and it returns what the field gained, so
 * an application can show, say, a `narration` field as the model writes it without parsing incomplete JSON itself.
 *
 * {{{
 * val narration = StreamedField("narration")
 * agent.stream(threadId, query) {
 *   case AgentEvents.ModelCallStarted(_) => narration.reset()
 *   case AgentEvents.TextDelta(d)        => print(narration.feed(d.text))
 *   case _                               => ()
 * }
 * }}}
 *
 * The text so far is read with [[PartialJson]], from its first `{` or `[` (`"` for a string answer), so a code fence or prose before the JSON is
 * skipped. An escape split across two pieces is held back until it is whole. The field's text only grows: what
 * [[feed]] returns is always the text after what it returned before. A `path` of more than one key reads a nested
 * field (`StreamedField("scene", "description")`); the field of a union answer is under its `answer` envelope.
 *
 * '''A new answer.''' Each model call streams an answer of its own: a corrected answer after a failed output check, a
 * retry, the next step after a tool call. Call [[reset]] on each `AgentEvents.ModelCallStarted`; or pass each delta's
 * `attempt` to [[feed]], and the field starts over when it changes, with [[restarted]] saying so, so an application can
 * clear what it showed.
 *
 * Each [[feed]] parses the text so far again, so the work for an answer is quadratic in its length: fine for an answer
 * of a few tens of kilobytes. Not thread-safe: feed it from the one thread that receives the stream.
 *
 * @param path the keys from the answer's root to the string field
 */
@Experimental
final class StreamedField private (path: Seq[String]) {

  private val text                 = new StringBuilder
  private var shown                = ""
  private var complete             = false
  private var attempt: Option[Int] = None
  private var restartedNow         = false

  /**
   * Adds `delta` to the answer so far and returns what the field gained with it: empty when it gained nothing (the
   * field has not started, is complete, or the delta was elsewhere in the answer).
   */
  def feed(delta: String): String = {
    restartedNow = false
    text.append(delta)
    if (complete) ""
    else {
      // the JSON starts at its first `{` or `[` (or, for an answer that is a string, its first quote)
      val start = text.indexWhere(c => c == '{' || c == '[' || (path.isEmpty && c == '"'))
      val node =
        if (start < 0) None
        else path.foldLeft(PartialJson.parseTree(text.substring(start)))((n, key) => n.flatMap(_.field(key)))
      node match {
        case Some(PartialJson.Node.Str(value, done)) if value.startsWith(shown) =>
          val gained = value.substring(shown.length)
          shown = value
          complete = done
          gained
        case _ => ""
      }
    }
  }

  /**
   * [[feed]] for a piece of the answer of `attempt` (an agent's `TextDelta.attempt`): a higher attempt than the last
   * is a corrected answer, and the field starts over for it, with [[restarted]] `true` until the next feed.
   */
  def feed(delta: String, attempt: Int): String = {
    val newer = this.attempt.exists(_ != attempt)
    if (newer) reset()
    this.attempt = Some(attempt)
    val gained = feed(delta)
    restartedNow = newer
    gained
  }

  /** The field's text so far; empty before it starts. */
  def value: String = shown

  /** Whether the field's closing quote has arrived, so its text is final. */
  def isComplete: Boolean = complete

  /** Whether the last [[feed]] started a new attempt, discarding the text of the one before. */
  def restarted: Boolean = restartedNow

  /** Forgets the answer so far, for a new answer. */
  def reset(): Unit = {
    text.clear()
    shown = ""
    complete = false
    restartedNow = false
  }
}

@Experimental
object StreamedField {

  /**
   * The string field at `path`: one key for a field of the answer object, more for a nested one, none for an answer
   * that is itself a JSON string.
   */
  def apply(path: String*): StreamedField = new StreamedField(path)
}
