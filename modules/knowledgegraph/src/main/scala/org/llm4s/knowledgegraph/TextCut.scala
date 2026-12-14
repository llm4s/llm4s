package org.llm4s.knowledgegraph

/**
 * Cuts text that the knowledge-graph code sends to a model (#3909): never between the two halves of a surrogate pair
 * (an emoji), which would leave an unpaired surrogate, text that is not valid Unicode. `TextChunks` keeps pairs whole
 * when it chunks for extraction (#3638); this is the same rule for prompt and tool-result text.
 */
private[llm4s] object TextCut {

  /**
   * At most `max` UTF-16 units of `s`: all of `s` when it fits, else its first `max`, one fewer when the last would be
   * the first half of a pair. Empty for a `max` below 1.
   */
  def prefix(s: String, max: Int): String =
    if (s.length <= max) s
    else if (max <= 0) ""
    else s.substring(0, if (Character.isHighSurrogate(s.charAt(max - 1))) max - 1 else max)
}
