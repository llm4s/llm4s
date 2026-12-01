package org.llm4s.knowledgegraph

import org.llm4s.prompt.{ prompt, Untrusted }

/**
 * Builds the user prompts of the knowledge graph code with every untrusted text fenced (#2982).
 *
 * Document text, user questions and everything derived from documents (entity names, labels, relationship types,
 * property values, community summaries) reach these prompts. Each is fenced as `llm4s-prompt` fences an [[Untrusted]]
 * value: escaped, inside a numbered `<untrusted>` block, with a closing notice that the blocks are data. The
 * instructions stay outside the blocks. Fencing makes a prompt injection harder; it does not prevent one.
 */
private[llm4s] object PromptFence {

  /** Says how the escaping reads, so the model writes names and text back unescaped. */
  val EscapingNote: String =
    "Inside <untrusted> blocks, &lt; &gt; and &amp; stand for < > and &; write them back as < > and &."

  /**
   * One user message: `instructions`, then each `(heading, text)` with the text fenced, then `closing` and the notice.
   *
   * @param instructions What the model is asked to do; trusted text, never fenced
   * @param data         Each block's heading (trusted) and text (untrusted, fenced)
   * @param closing      A last trusted instruction, after the data
   */
  def render(instructions: String, data: Seq[(String, String)], closing: String = ""): String = {
    val blocks = data.foldLeft(prompt"$instructions") { case (acc, (heading, text)) =>
      val fenced = Untrusted.text(text)
      acc ++ prompt"$heading\n$fenced"
    }
    val tail = if (closing.trim.isEmpty) EscapingNote else s"$EscapingNote\n\n$closing"
    (blocks ++ prompt"$tail").text
  }

  /**
   * Undoes the escaping in a reply that echoes fenced text, such as a coreference rewrite. When `original` already
   * holds an escape sequence, the reply is returned as is, since it cannot be told apart from the escaping.
   */
  def unescape(reply: String, original: String): String =
    if (Seq("&lt;", "&gt;", "&amp;").exists(original.contains)) reply
    else reply.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
