package org.llm4s.chunking

import org.llm4s.llmconnect.utils.CodePointBoundary

/**
 * The last-resort split every chunker shares (#3009): text longer than `maxSize` cut into parts of at most `maxSize`
 * characters. Lines are packed first (for code and Markdown), then words, and a single word longer than `maxSize` is
 * cut at `maxSize`, never inside a surrogate pair. So no part a chunker emits through it exceeds `maxSize`.
 */
private[chunking] object ForceSplit {

  /** A part of a split text, and the span `[start, end)` of the text it was cut from (#3010). */
  final case class Part(text: String, start: Int, end: Int) {
    def shift(by: Int): Part = Part(text, start + by, end + by)
  }

  /** `text` in parts of at most `maxSize` characters (at least 1), packed by line, then by word. */
  def apply(text: String, maxSize: Int, byLine: Boolean = false): Seq[String] =
    parts(text, maxSize, byLine).map(_.text)

  /**
   * [[apply]]'s parts with the span of `text` each was cut from: lines are joined by `\n` and words by a space, so a
   * part is its span's text with the whitespace between its words made one space.
   */
  def parts(text: String, maxSize: Int, byLine: Boolean = false): Seq[Part] = {
    val limit = math.max(1, maxSize)
    if (text.length <= limit) Seq(Part(text, 0, text.length))
    else if (byLine) pack(lines(text), "\n", limit, line => parts(line.text, limit).map(_.shift(line.start)))
    else pack(words(text), " ", limit, word => hardCut(word.text, limit).map(_.shift(word.start)))
  }

  private def lines(text: String): Seq[Part] = {
    val out   = Vector.newBuilder[Part]
    var start = 0
    text.split("\n", -1).foreach { line =>
      out += Part(line, start, start + line.length)
      start += line.length + 1
    }
    out.result()
  }

  private val word = """\S+""".r

  private def words(text: String): Seq[Part] =
    word.findAllMatchIn(text).map(m => Part(m.matched, m.start, m.end)).toVector

  /** Packs `units` joined by `joiner` into parts of at most `limit`; a unit too long alone goes through `split`. */
  private def pack(units: Seq[Part], joiner: String, limit: Int, split: Part => Seq[Part]): Seq[Part] = {
    val out     = Vector.newBuilder[Part]
    val current = new StringBuilder
    var start   = 0
    var end     = 0
    def flush(): Unit =
      if (current.nonEmpty) {
        out += Part(current.toString, start, end)
        current.clear()
      }
    def add(unit: Part): Unit = {
      if (current.isEmpty) start = unit.start
      else current.append(joiner)
      current.append(unit.text)
      end = unit.end
    }
    units.foreach { unit =>
      val added = if (current.isEmpty) unit.text.length else current.length + joiner.length + unit.text.length
      if (added <= limit) add(unit)
      else {
        flush()
        if (unit.text.length <= limit) add(unit)
        else out ++= split(unit)
      }
    }
    flush()
    out.result().filter(_.text.nonEmpty)
  }

  /** `word` cut every `limit` characters, each cut moved back off a surrogate pair. */
  private def hardCut(word: String, limit: Int): Seq[Part] = {
    val out   = Vector.newBuilder[Part]
    var start = 0
    while (start < word.length) {
      val raw = math.min(word.length, start + limit)
      // back off a surrogate pair; a limit too small for the pair keeps the pair whole rather than split it
      val floor = CodePointBoundary.floor(word, raw)
      val end   = if (raw >= word.length) raw else if (floor > start) floor else CodePointBoundary.ceil(word, raw)
      out += Part(word.substring(start, end), start, end)
      start = end
    }
    out.result()
  }
}
