package org.llm4s.vectorstore.redis

import java.lang.Character.UnicodeScript

/**
 * How [[RedisKeywordIndex]] cuts text into the terms it indexes and searches for. Documents and queries are cut the
 * same way, here, rather than by the server's tokenizer, which splits only at ASCII punctuation and whitespace: a word
 * in curly quotes, `“like this”`, would otherwise be indexed with its quotes and never found by the word alone.
 *
 *  - A '''word''' is a run of letters, digits, combining marks and `_`, outside the scripts below, holding at
 *    least one letter or digit (a lone `_` is no word); anything else separates words. Words are indexed with the
 *    server's English stemming, and matched without regard to case: a query's ASCII letters are lower-cased here,
 *    because the server folds a document's words but not a query word that reads as a number (`5E3`, `INF`), and the
 *    server folds every other letter itself.
 *  - Han, Hiragana, Katakana and Hangul are written without spaces between words, so a run of them is indexed as
 *    its overlapping '''bigrams''' (`日本語` as `日本 本語`), and a run in a query matches as the phrase of its bigrams:
 *    a word anywhere inside a run is found. A lone character is its own bigram.
 */
private[redis] object RedisKeywordText {

  private val Scripts: Set[UnicodeScript] =
    Set(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL)

  /** The prolonged sound mark (`ー`), Common script but written inside Katakana and Hiragana words. */
  private val ProlongedSoundMark = 0x30fc

  private def isUnsegmented(cp: Int): Boolean =
    cp == ProlongedSoundMark || (Character.isLetter(cp) && Scripts.contains(UnicodeScript.of(cp)))

  private def isWordChar(cp: Int): Boolean =
    cp == '_' || Character.isLetterOrDigit(cp) || Character.getType(cp) == Character.NON_SPACING_MARK ||
      Character.getType(cp) == Character.COMBINING_SPACING_MARK || Character.getType(cp) == Character.ENCLOSING_MARK

  private enum Kind {
    case Word, Unsegmented, Other
  }

  private def kindOf(cp: Int): Kind =
    if (isUnsegmented(cp)) Kind.Unsegmented
    else if (isWordChar(cp)) Kind.Word
    else Kind.Other

  /** The maximal runs of one kind in `text`, in order. */
  private def runs(text: String, kind: Kind): Seq[String] = {
    val out     = Seq.newBuilder[String]
    val current = new java.lang.StringBuilder
    text.codePoints().forEach { cp =>
      if (kindOf(cp) == kind) current.appendCodePoint(cp)
      else if (current.length > 0) {
        out += current.toString
        current.setLength(0)
      }
    }
    if (current.length > 0) out += current.toString
    out.result()
  }

  /** The words of `text`, in order. */
  def words(text: String): Seq[String] = runs(text, Kind.Word).filter(_.exists(Character.isLetterOrDigit))

  /**
   * `word` with its ASCII letters in lower case. The server leaves a word that reads as a number (`5E3`, `INF`) in its
   * case, so the query must lower-case those, and folds every other letter itself, both in documents and in queries.
   * Folding those here could give another form than the server's, which no document word folds to: Java lower-cases
   * the Turkish `İ` (U+0130) to `i̇`, two code points, and would end `ΣΟΦΟΣ` with a final sigma.
   */
  def lowerCase(word: String): String = {
    val lower = word.codePoints().map(cp => if (cp < 128) Character.toLowerCase(cp) else cp).toArray
    new String(lower, 0, lower.length)
  }

  /** The runs of `text` written without spaces between words, in order. */
  def unsegmented(text: String): Seq[String] = runs(text, Kind.Unsegmented)

  /** A run's overlapping bigrams, in order; a lone character is its own. */
  def bigrams(run: String): Seq[String] = {
    val cps = run.codePoints().toArray.toSeq.map(cp => new String(Character.toChars(cp)))
    if (cps.size < 2) cps else cps.sliding(2).map(_.mkString).toSeq
  }

  /** The `terms` field of a document: its words, separated by spaces. */
  def termsField(content: String): String = words(content).mkString(" ")

  /** The `grams` field of a document: the bigrams of its unsegmented runs, a run apart from the next. */
  def gramsField(content: String): String = unsegmented(content).map(bigrams(_).mkString(" ")).mkString(" , ")

  /**
   * The query matching a document that holds any of `text`'s words or unsegmented runs, `None` when it has neither
   * (a blank query, or one of punctuation only), which is never sent. Words and bigrams hold no query syntax, so they
   * need no escaping.
   */
  def query(text: String, termsField: String, gramsField: String): Option[String] = {
    val wordPart = words(text).map(lowerCase).distinct match {
      case Seq() => Seq.empty
      case found => Seq(s"@$termsField:(${found.mkString(" | ")})")
    }
    val runParts = unsegmented(text).distinct.map(run => s"@$gramsField:\"${bigrams(run).mkString(" ")}\"")
    (wordPart ++ runParts) match {
      case Seq()    => None
      case Seq(one) => Some(one)
      case parts    => Some(parts.map(p => s"($p)").mkString(" | "))
    }
  }
}
