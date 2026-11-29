package org.llm4s.chunking

import org.llm4s.llmconnect.utils.CodePointBoundary

/**
 * The last-resort split every chunker shares (#3009): text longer than `maxSize` cut into parts of at most `maxSize`
 * characters. Lines are packed first (for code and Markdown), then words, and a single word longer than `maxSize` is
 * cut at `maxSize`, never inside a surrogate pair. So no part a chunker emits through it exceeds `maxSize`.
 */
private[chunking] object ForceSplit {

  /** `text` in parts of at most `maxSize` characters (at least 1), packed by line, then by word. */
  def apply(text: String, maxSize: Int, byLine: Boolean = false): Seq[String] = {
    val limit = math.max(1, maxSize)
    if (text.length <= limit) Seq(text)
    else if (byLine) pack(text.split("\n", -1).toSeq, "\n", limit, line => apply(line, limit))
    else pack(text.split("""\s+""").toSeq.filter(_.nonEmpty), " ", limit, word => hardCut(word, limit))
  }

  /** Packs `units` joined by `joiner` into parts of at most `limit`; a unit too long alone goes through `split`. */
  private def pack(units: Seq[String], joiner: String, limit: Int, split: String => Seq[String]): Seq[String] = {
    val parts   = Vector.newBuilder[String]
    val current = new StringBuilder
    units.foreach { unit =>
      val added = if (current.isEmpty) unit.length else current.length + joiner.length + unit.length
      if (added <= limit) {
        if (current.nonEmpty) current.append(joiner)
        current.append(unit)
      } else {
        if (current.nonEmpty) {
          parts += current.toString
          current.clear()
        }
        if (unit.length <= limit) current.append(unit)
        else parts ++= split(unit)
      }
    }
    if (current.nonEmpty) parts += current.toString
    parts.result().filter(_.nonEmpty)
  }

  /** `word` cut every `limit` characters, each cut moved back off a surrogate pair. */
  private def hardCut(word: String, limit: Int): Seq[String] = {
    val parts = Vector.newBuilder[String]
    var start = 0
    while (start < word.length) {
      val raw = math.min(word.length, start + limit)
      // back off a surrogate pair; a limit too small for the pair keeps the pair whole rather than split it
      val floor = CodePointBoundary.floor(word, raw)
      val end   = if (raw >= word.length) raw else if (floor > start) floor else CodePointBoundary.ceil(word, raw)
      parts += word.substring(start, end)
      start = end
    }
    parts.result()
  }
}
