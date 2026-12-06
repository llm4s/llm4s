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
 * upickle's own output orders neither a `Set` nor a `Map` with non-string keys, and JSON alone cannot tell an array
 * that was a `Set` from one that was a `List`, so a value is turned into JSON with [[writeJs]], which knows the value:
 * it writes every `Set` (RFC 0013 item 3) and every `Map` upickle writes as an array of pairs as an array sorted by
 * its elements' canonical text (`String.compareTo`).
 */
private[eval] object CanonicalJson {

  /**
   * `value` as upickle writes it, with each `Set`, and each `Map` written as an array of `[key, value]` pairs, sorted by
   * its elements' canonical text. The JSON is walked beside the value: inside a case class field by field, an `Option`,
   * an `Either`, a tuple, a `Map` and any other collection; an `Option` nested in an `Option`, which upickle writes as
   * a one-element array, is unwrapped at every depth. Limits: a case-class field is matched by its name, so a
   * field renamed with `@upickle.implicits.key` is not walked and a `Set` inside it keeps its iteration order; and a
   * value written by a custom `Writer` whose JSON does not mirror its shape is left as written.
   */
  private lazy val optionAsArray: Boolean = upickle.default.writeJs[Option[Int]](Some(0)).isInstanceOf[ujson.Arr]

  // upickle 4 writes an Option holding an Option as `[x]`; checked, like `optionAsArray`, rather than assumed.
  private lazy val nestedOptionAsArray: Boolean =
    upickle.default.writeJs[Option[Option[Int]]](Some(Some(0))) == ujson.Arr(ujson.Num(0))

  def writeJs[A: upickle.default.Writer](value: A): ujson.Value = sorted(value, upickle.default.writeJs(value))

  private def sorted(value: Any, json: ujson.Value): ujson.Value = (value, json) match {
    case (_: ujson.Value, _) => json // JSON already: it holds no Set
    // upickle 4 writes Some(x) as x; `[x]` is unwrapped only if this upickle writes an Option that way.
    case (Some(inner), arr: ujson.Arr) if optionAsArray && arr.value.size == 1 =>
      ujson.Arr(sorted(inner, arr.value.head))
    // An Option whose value is itself an Option is written as a one-element array, so Some(None) and None differ:
    // unwrap it, then walk the inner Option (bare again, unless it too holds an Option).
    case (Some(inner: Option[?]), arr: ujson.Arr) if nestedOptionAsArray && arr.value.size == 1 =>
      ujson.Arr(sorted(inner, arr.value.head))
    case (Some(inner), j) => sorted(inner, j)
    // Left(x) as [0, x], Right(x) as [1, x]
    case (Left(inner), arr: ujson.Arr) if arr.value.size == 2  => ujson.Arr(arr.value.head, sorted(inner, arr.value(1)))
    case (Right(inner), arr: ujson.Arr) if arr.value.size == 2 => ujson.Arr(arr.value.head, sorted(inner, arr.value(1)))
    case (set: scala.collection.Set[?], arr: ujson.Arr) if arr.value.size == set.size =>
      ujson.Arr.from(set.toSeq.zip(arr.value).map { case (v, j) => sorted(v, j) }.sortBy(write))
    case (map: scala.collection.Map[?, ?], obj: ujson.Obj) =>
      val byKey = map.iterator.map { case (k, v) => String.valueOf(k) -> v }.toMap
      ujson.Obj.from(obj.value.map { case (k, j) => k -> byKey.get(k).fold(j)(sorted(_, j)) })
    case (map: scala.collection.Map[?, ?], arr: ujson.Arr) if arr.value.size == map.size =>
      ujson.Arr.from(map.toSeq.zip(arr.value).map { case (pair, j) => sorted(pair, j) }.sortBy(write))
    case (items: Iterable[?], arr: ujson.Arr) if arr.value.size == items.size =>
      ujson.Arr.from(items.toSeq.zip(arr.value).map { case (v, j) => sorted(v, j) })
    case (tuple: Product, arr: ujson.Arr)
        if tuple.productPrefix.startsWith("Tuple") && arr.value.size == tuple.productArity =>
      ujson.Arr.from(tuple.productIterator.toSeq.zip(arr.value).map { case (v, j) => sorted(v, j) })
    case (product: Product, obj: ujson.Obj) =>
      val fields = product.productElementNames.zip(product.productIterator).toMap
      ujson.Obj.from(obj.value.map { case (k, j) => k -> fields.get(k).fold(j)(sorted(_, j)) })
    case _ => json
  }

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
