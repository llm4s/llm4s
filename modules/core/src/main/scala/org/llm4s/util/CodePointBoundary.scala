package org.llm4s.util

/**
 * Cut points in a `String` that never fall inside a UTF-16 surrogate pair (#1711).
 *
 * Text is cut by UTF-16 index, so a cut between the high and the low half of an astral character (emoji, CJK
 * Extension B, ...) leaves a lone surrogate on each side. That is invalid text: an embedding API rejects it or
 * replaces it with U+FFFD, and the character is lost from both pieces.
 *
 * This is the one place the rule is written (#4056): the chunkers, the prompt and tool-result cuts and the error
 * excerpts all call it. Text without astral characters is cut exactly where the caller asked.
 *
 * The rule keeps a pair whole. It does not repair text that is already malformed: a surrogate with no other half is
 * handled as any other unit. `splitsPair`, `floor` and `ceil` do not move an index for one, and `take` returns text
 * that fits as it is, also when it ends on one. The one case `take` treats differently is a high surrogate with no
 * low half that would be the last unit kept after a cut: it is left out, as the first half of a pair is. A caller
 * that needs well-formed text has to check its input itself.
 */
private[llm4s] object CodePointBoundary {

  /** True when cutting `text` at `index` would separate the two halves of a surrogate pair. */
  def splitsPair(text: String, index: Int): Boolean =
    index > 0 && index < text.length &&
      Character.isHighSurrogate(text.charAt(index - 1)) &&
      Character.isLowSurrogate(text.charAt(index))

  /** `index`, moved back by one when it would split a surrogate pair. Never larger than `index`. */
  def floor(text: String, index: Int): Int =
    if (splitsPair(text, index)) index - 1 else index

  /** `index`, moved forward by one when it would split a surrogate pair. Never smaller than `index`. */
  def ceil(text: String, index: Int): Int =
    if (splitsPair(text, index)) index + 1 else index

  /**
   * At most `n` UTF-16 units from the start of `text`: all of it when it fits, nothing for an `n` below 1, and one
   * unit fewer than `n` when the last one kept would be a high surrogate, the first half of a pair. So the result is
   * never longer than `n`, and for well-formed text it never ends on half a pair.
   */
  def take(text: String, n: Int): String =
    if (n >= text.length) text
    else if (n <= 0) ""
    else text.substring(0, if (Character.isHighSurrogate(text.charAt(n - 1))) n - 1 else n)

  /** `take` for a limit worked out as a `Long`, such as a character budget less what is already used. */
  def take(text: String, n: Long): String =
    if (n >= text.length) text else take(text, math.max(0L, n).toInt)
}
