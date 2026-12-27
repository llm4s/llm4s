package org.llm4s.chunking

/** The backtick fence to write around a code block, shared by everything that writes one for [[MarkdownChunker]]. */
private[llm4s] object CodeFence {

  /**
   * Three backticks, or one more than the longest line of backticks in `code`, since such a line would close a fence no
   * longer than itself (CommonMark 4.5). A page about Markdown shows a fenced block, whose own fences are such lines.
   */
  def around(code: String): String = "`" * math.max(3, longestBacktickLine(code) + 1)

  /**
   * The length of the longest line of `code` that is a closing backtick fence: backticks alone, indented by at most
   * three spaces, as [[MarkdownChunker]] reads one. 0 when there is none.
   */
  private def longestBacktickLine(code: String): Int =
    code
      .split("\n", -1)
      .iterator
      .map { line =>
        val unindented = line.dropWhile(_ == ' ')
        val run        = unindented.trim
        if (line.length - unindented.length <= 3 && run.nonEmpty && run.forall(_ == '`')) run.length else 0
      }
      .maxOption
      .getOrElse(0)
}
