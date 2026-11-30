package org.llm4s.agent.harness

/**
 * The fences the harness puts around text it did not write itself when it sends that text back to a model (#3407):
 * a transcript of tool results and messages, a summary, the model's own plan. The text is escaped (`&`, `<` and `>`
 * as `&amp;`, `&lt;` and `&gt;`), so it can neither close its block nor open another, and the prompt names the block
 * and says what it holds. `llm4s-memory` fences its prompts the same way, with a copy of its own: neither module
 * depends on the other.
 */
private[harness] object PromptFence:

  /** `body`, already escaped, inside a `<tag>` block. */
  def block(tag: String, body: String): String = s"<$tag>\n$body\n</$tag>"

  /** `s` with `&`, `<` and `>` escaped, so it cannot close or open a block. */
  def escape(s: String): String =
    val out = new java.lang.StringBuilder(s.length)
    s.foreach {
      case '&' => out.append("&amp;")
      case '<' => out.append("&lt;")
      case '>' => out.append("&gt;")
      case c   => out.append(c)
    }
    out.toString

  /**
   * `s` with each of its line breaks (`\r\n`, `\r`, `\n`, NEL, and the Unicode line and paragraph separators)
   * followed by an indent: its first line starts a line, and none of its other lines does.
   */
  def indented(s: String): String = LineBreak.replaceAllIn(s, "\n" + Indent)

  /** What starts every line of an entry after its first. */
  val Indent: String = "  "

  private val LineBreak = "\r\n|[\r\n\u0085  ]".r
