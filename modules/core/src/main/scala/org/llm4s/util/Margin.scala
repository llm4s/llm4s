package org.llm4s.util

/**
 * `margin"""..."""`: `s"""...""".stripMargin` with the margin stripped from the template's own lines only.
 *
 * `stripMargin` runs after interpolation, so it also strips the lines of every interpolated value: a document, a chat
 * turn or a model's answer holding a Markdown table reached the model with the leading `|` of each row cut off. Here
 * each value is put in as it is. The text after a value is on the value's line, so its first line keeps its text, as
 * it does with `stripMargin`.
 */
private[llm4s] object Margin:
  extension (sc: StringContext)
    def margin(args: Any*): String =
      StringContext.checkLengths(args, sc.parts)
      val parts = sc.parts.map(StringContext.processEscapes)
      val out   = new java.lang.StringBuilder(parts.head.stripMargin)
      args.zip(parts.tail).foreach { (arg, part) =>
        out.append(String.valueOf(arg))
        val lineEnd = part.indexOf('\n')
        if lineEnd < 0 then out.append(part)
        else out.append(part, 0, lineEnd + 1).append(part.substring(lineEnd + 1).stripMargin)
      }
      out.toString
