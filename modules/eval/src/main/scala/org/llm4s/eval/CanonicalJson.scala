package org.llm4s.eval

/**
 * The one canonical JSON encoding that `DatasetVersion` and every hash of `llm4s-eval` read
 * (docs/design/llm4s-eval.md, "Canonical form").
 *
 *  - object keys sorted (by `String.compareTo`, UTF-16 code units), at every depth; array order kept;
 *  - no whitespace;
 *  - strings with JSON's minimal escaping: `"`, `\` and the control characters below U+0020, plus a lone surrogate
 *    (one that is not half of a pair), which has no UTF-8 encoding, as `\uXXXX`; so the text is UTF-8 when encoded
 *    as such, and two different strings never encode alike;
 *  - a number with an integral value below 1e21 in magnitude written without a fraction or exponent (`2`, not `2.0`),
 *    any other in the shortest decimal form that reads back to the same `Double` (the JDK's `Double.toString`, with a
 *    `.0` mantissa shortened: `1E-7`). Lossless, so nothing is rounded. `NaN` and the infinities, which JSON has no
 *    number for, are written as the strings upickle writes for them.
 *
 * upickle's own output orders neither a `Set` nor a `Map` with non-string keys, and this encoding cannot tell an
 * array that was a `Set` from one that was a `List`: a caller sorts a set before it gets here, as `DatasetVersion`
 * does with an example's tags.
 */
private[eval] object CanonicalJson {

  /** The canonical text of `value`. */
  def write(value: ujson.Value): String = {
    val sb = new java.lang.StringBuilder
    writeTo(value, sb)
    sb.toString
  }

  private def writeTo(value: ujson.Value, sb: java.lang.StringBuilder): Unit = value match {
    case ujson.Null   => sb.append("null")
    case ujson.True   => sb.append("true")
    case ujson.False  => sb.append("false")
    case ujson.Str(s) => writeString(s, sb)
    case ujson.Num(d) => writeNumber(d, sb)
    case arr: ujson.Arr =>
      sb.append('[')
      arr.value.zipWithIndex.foreach { case (v, i) =>
        if (i > 0) sb.append(',')
        writeTo(v, sb)
      }
      sb.append(']')
    case obj: ujson.Obj =>
      sb.append('{')
      obj.value.toSeq.sortBy(_._1).zipWithIndex.foreach { case ((k, v), i) =>
        if (i > 0) sb.append(',')
        writeString(k, sb)
        sb.append(':')
        writeTo(v, sb)
      }
      sb.append('}')
  }

  private def writeNumber(d: Double, sb: java.lang.StringBuilder): Unit =
    if (d.isNaN) writeString("NaN", sb)
    else if (d.isPosInfinity) writeString("Infinity", sb)
    else if (d.isNegInfinity) writeString("-Infinity", sb)
    else if (d == 0.0) sb.append(if (1.0 / d < 0) "-0" else "0")
    else if (d.isWhole && math.abs(d) < 1e21) sb.append(new java.math.BigDecimal(d).toBigInteger.toString)
    else {
      val text = java.lang.Double.toString(d)
      sb.append(text.replace(".0E", "E"))
    }

  private def writeString(s: String, sb: java.lang.StringBuilder): Unit = {
    sb.append('"')
    s.indices.foreach { i =>
      s.charAt(i) match {
        case '"'                        => sb.append("\\\"")
        case '\\'                       => sb.append("\\\\")
        case '\n'                       => sb.append("\\n")
        case '\r'                       => sb.append("\\r")
        case '\t'                       => sb.append("\\t")
        case '\b'                       => sb.append("\\b")
        case '\f'                       => sb.append("\\f")
        case c if c < ' '               => sb.append(f"\\u${c.toInt}%04x")
        case c if isLoneSurrogate(s, i) => sb.append(f"\\u${c.toInt}%04x")
        case c                          => sb.append(c)
      }
    }
    sb.append('"')
  }

  /** A surrogate that is not half of a high-then-low pair, which UTF-8 cannot encode. */
  private def isLoneSurrogate(s: String, i: Int): Boolean = {
    val c = s.charAt(i)
    if (Character.isHighSurrogate(c)) !(i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1)))
    else if (Character.isLowSurrogate(c)) !(i > 0 && Character.isHighSurrogate(s.charAt(i - 1)))
    else false
  }
}
