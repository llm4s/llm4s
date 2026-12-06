package org.llm4s.knowledgegraph.extraction

/**
 * Splits a long document into pieces of at most `maxChars` characters for extraction (#2978): at blank lines when it
 * can, then at sentence ends, then at the last space, and only then mid-word. Pieces carry no overlap, so a reference
 * that spans two pieces is not resolved across them; entity linking merges an entity named in both.
 */
private[extraction] object TextChunks {

  private val SentenceEnd = """(?<=[.!?])\s+""".r

  def split(text: String, maxChars: Int): Vector[String] =
    if (text.length <= maxChars) Vector(text)
    else {
      val paragraphs = text.split("""\n\s*\n""").toVector.map(_.trim).filter(_.nonEmpty)
      val pieces     = paragraphs.flatMap(p => if (p.length <= maxChars) Vector(p) else sentences(p, maxChars))
      pack(pieces, maxChars, "\n\n")
    }

  private def sentences(paragraph: String, maxChars: Int): Vector[String] = {
    val parts = SentenceEnd.split(paragraph).toVector.filter(_.nonEmpty).flatMap { s =>
      if (s.length <= maxChars) Vector(s) else hardCut(s, maxChars)
    }
    pack(parts, maxChars, " ")
  }

  private def hardCut(s: String, maxChars: Int): Vector[String] = {
    val out  = Vector.newBuilder[String]
    var rest = s
    while (rest.length > maxChars) {
      val space = rest.lastIndexOf(' ', maxChars)
      val cut   = keepSurrogatePair(rest, if (space > maxChars / 2) space else maxChars)
      out += rest.substring(0, cut).trim
      rest = rest.substring(cut).trim
    }
    if (rest.nonEmpty) out += rest
    out.result()
  }

  /**
   * Moves a cut that falls between the two halves of a surrogate pair one character back, so neither piece holds a
   * lone surrogate (#3638). A cut at 1 takes the whole pair instead, so the loop always makes progress.
   */
  private def keepSurrogatePair(s: String, cut: Int): Int = {
    val splitsPair = cut > 0 && cut < s.length &&
      Character.isHighSurrogate(s.charAt(cut - 1)) && Character.isLowSurrogate(s.charAt(cut))
    if (!splitsPair) cut
    else if (cut > 1) cut - 1
    else cut + 1
  }

  /** Joins consecutive pieces with `sep` while the result stays within `maxChars`. */
  private def pack(pieces: Vector[String], maxChars: Int, sep: String): Vector[String] =
    pieces.foldLeft(Vector.empty[String]) { (acc, piece) =>
      acc.lastOption match {
        case Some(last) if last.length + sep.length + piece.length <= maxChars => acc.init :+ (last + sep + piece)
        case _                                                                 => acc :+ piece
      }
    }
}
