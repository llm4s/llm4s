package org.llm4s.util

import scala.util.Try

/**
 * Layer B1 of the layered redaction design (#1932, `docs/superpowers/specs/2026-10-15-layered-redaction-design.md`):
 * redaction of what is known to be structure - a JSON value, a header map, a URL - which is exact for that structure.
 *
 * In a JSON value, the value under each sensitive key (`Redaction.isCredentialName`: `api_key`, `password`,
 * `Authorization`, `client_secrets`, ...), at any depth, is masked:
 *
 *  - a string or a number becomes the string `"[REDACTED]"`; an empty string, `true`, `false` and `null` are kept,
 *    since they hold no credential and say whether one was set;
 *  - an array or an object keeps its shape (its keys and its length) and has every leaf masked the same way.
 *
 * Every other string leaf, and every key, is free text, and goes through the text layer (`Redaction.redactScrubbed`:
 * B2, or B1 again where the leaf holds JSON). The output is valid JSON of the same shape.
 *
 * Layer A (`KnownSecrets`) is not applied here: the `Redaction` facade applies it before either layer.
 */
private[llm4s] object StructuredRedaction {

  /** Deepest nesting [[redact]] walks; anything deeper is replaced whole, failing closed. */
  private val MaxDepth: Int = BoundedJson.MaxDepth

  /**
   * `json` with the value under every sensitive key masked and every other string leaf redacted as text. A new value
   * is built: `json`, which a client may still send, is never changed.
   */
  def redact(json: ujson.Value, placeholder: String = Redaction.RedactionPlaceholder): ujson.Value = {
    val masked = Vector.newBuilder[String]
    collect(json, masked = false, depth = 0, masked)
    val text =
      echoes(masked.result(), placeholder).fold((s: String) => Redaction.redactScrubbed(s, placeholder))(echo =>
        // the echo runs last, after every key rule and detector, so it can never hide a key they need
        s => echo(Redaction.redactScrubbed(s, placeholder))
      )
    walk(json, masked = false, depth = 0, placeholder, text)
  }

  /** The string values under sensitive keys of `value`, which [[echoes]] masks wherever else they appear. */
  private def collect(
    value: ujson.Value,
    masked: Boolean,
    depth: Int,
    out: scala.collection.mutable.Growable[String]
  ): Unit =
    if (depth <= MaxDepth)
      value match {
        case ujson.Obj(fields) =>
          fields.foreach((key, v) => collect(v, masked || Redaction.isCredentialName(key), depth + 1, out))
        case ujson.Arr(items)       => items.foreach(collect(_, masked, depth + 1, out))
        case ujson.Str(s) if masked => out += s
        case _                      => ()
      }

  /** The shortest masked value that is also masked where it is echoed: shorter ones would mask common words. */
  private val MinEchoLength: Int = 8

  /**
   * A function that masks every occurrence of each of `values` (of [[MinEchoLength]] or more characters), as written or
   * JSON-escaped, in one linear scan; `None` when there are none. A document that masks a credential under its key
   * often repeats it in a message (`"token X for ...", "access_token": "X"`): B1 masks the repeat too.
   */
  private def echoes(values: Seq[String], placeholder: String): Option[String => String] = {
    val forms = values.iterator
      .map(_.trim)
      .filter(_.length >= MinEchoLength)
      .flatMap(v => Iterator(v, ExactMatcher.jsonEscaped(v)))
      .toSeq
      .distinct
    if (forms.isEmpty) None
    else {
      val matcher = ExactMatcher(forms)
      Some(s => matcher.replaceAll(s, placeholder))
    }
  }

  private def walk(
    value: ujson.Value,
    masked: Boolean,
    depth: Int,
    placeholder: String,
    text: String => String
  ): ujson.Value =
    if (depth > MaxDepth) ujson.Str(placeholder)
    else
      value match {
        case ujson.Obj(fields) =>
          val out = ujson.Obj()
          fields.foreach { (key, v) =>
            // a key is text too: the detectors (and B2) run over it, as they ran over it in the rendered text
            val shown = uniqueKey(out, text(key))
            out(shown) = walk(v, masked || Redaction.isCredentialName(key), depth + 1, placeholder, text)
          }
          out
        case ujson.Arr(items) => ujson.Arr.from(items.map(walk(_, masked, depth + 1, placeholder, text)))
        case ujson.Str(s) =>
          if (!masked) ujson.Str(text(s))
          else if (s.isEmpty) value
          else ujson.Str(placeholder)
        case ujson.Num(_) if masked => ujson.Str(placeholder)
        case other                  => other
      }

  /**
   * `key`, or, where `out` already holds it (two keys masked to the same text), `key` with `#2`, `#3`, ... appended,
   * so that no entry is lost and the object stays valid JSON.
   */
  private[util] def uniqueKey(out: ujson.Obj, key: String): String = uniqueIn(out.value.keySet, key)

  /** `key`, or `key#2`, `key#3`, ..., the first that `taken` does not hold. */
  private def uniqueIn(taken: scala.collection.Set[String], key: String): String =
    if (!taken.contains(key)) key
    else Iterator.from(2).map(n => s"$key#$n").find(k => !taken.contains(k)).getOrElse(key)

  /**
   * `headers` with the value of every credential-named header (`Authorization`, `Proxy-Authorization`, `Cookie`,
   * `x-api-key`, `X-Api-Keys`, `X-Proxy-Token`, ...) replaced by `placeholder`; other values are kept.
   */
  def redactHeaders(
    headers: Map[String, String],
    placeholder: String = Redaction.RedactionPlaceholder
  ): Map[String, String] =
    headers.map { case (name, value) => name -> (if (Redaction.isCredentialHeaderName(name)) placeholder else value) }

  /**
   * A URL fit for a `toString` or a log line: scheme, host, port and path are kept; userinfo (`user:password@`), the
   * query and the fragment, which may carry credentials or a signature, are replaced by `***`. A value that does not
   * parse as an absolute URL is `***` altogether.
   */
  def redactUrl(value: String): String =
    Try(new java.net.URI(value.trim)).toOption
      .filter(uri => uri.getScheme != null && (uri.getHost != null || uri.getRawAuthority != null))
      .fold("***") { uri =>
        val userInfo = Option(uri.getRawUserInfo).fold("")(_ => "***@")
        val host     = Option(uri.getHost).getOrElse("***")
        val port     = if uri.getPort >= 0 then s":${uri.getPort}" else ""
        val path     = Option(uri.getRawPath).getOrElse("")
        val query    = Option(uri.getRawQuery).fold("")(_ => "?***")
        val fragment = Option(uri.getRawFragment).fold("")(_ => "#***")
        s"${uri.getScheme}://$userInfo$host$port$path$query$fragment"
      }

  /**
   * `text` with the value under every sensitive key masked, if it is a JSON object or array (surrounding whitespace
   * allowed) nested at most `MaxDepth` deep; otherwise `None`. The text is patched in place, so its layout, its numbers
   * and every string left alone keep their exact spelling: a masked value becomes `"[REDACTED]"`, and a string leaf
   * that `leaf` changes is written back as a JSON string. The output is valid JSON of the same shape.
   *
   * `leaf` is applied to the decoded text of every other string value and of every key: the facade passes its own
   * text redaction, so a leaf is redacted by B2, or by B1 again where it holds JSON. A key that `leaf` changes is
   * written back too.
   */
  def redactJsonText(
    text: String,
    placeholder: String = Redaction.RedactionPlaceholder,
    leaf: String => String = identity
  ): Option[String] =
    if (!isJsonContainer(text)) None
    else {
      val masked = Vector.newBuilder[String]
      patch(text, placeholder, identity, Some(masked))
      // the echo runs last, after every key rule and detector, so it can never hide a key they need
      val shown = echoes(masked.result(), placeholder).fold(leaf)(echo => s => echo(leaf(s)))
      Some(patch(text, placeholder, shown, None))
    }

  /** Whether `text` parses as a JSON object or array no deeper than `MaxDepth`. One scan, then one parse that builds nothing. */
  private def isJsonContainer(text: String): Boolean = {
    var i = 0
    while (i < text.length && isWhitespace(text.charAt(i))) i += 1
    i < text.length && (text.charAt(i) == '{' || text.charAt(i) == '[') &&
    !BoundedJson.exceedsDepth(text, MaxDepth) &&
    Try(ujson.Readable.fromString(text).transform(upickle.core.NoOpVisitor)).isSuccess
  }

  private def isWhitespace(c: Char): Boolean = c == ' ' || c == '\n' || c == '\r' || c == '\t'

  /** One open container: whether it is an object, whether its values are masked, and, in an object, the state of its entry. */
  final private class Frame(val isObject: Boolean, val masked: Boolean) {
    var expectKey: Boolean = isObject
    var key: String        = ""
    // the keys written so far, so that two keys that redact alike are told apart as `uniqueKey` does
    val written: scala.collection.mutable.Set[String] = scala.collection.mutable.Set.empty
  }

  /** Patches valid JSON (checked by `isJsonContainer`) in one forward scan, with an explicit stack of open containers. */
  private def patch(
    text: String,
    placeholder: String,
    leaf: String => String,
    collected: Option[scala.collection.mutable.Growable[String]]
  ): String = {
    val out    = new java.lang.StringBuilder(text.length)
    val masked = "\"" + placeholder.flatMap(escapeChar) + "\""
    val stack  = scala.collection.mutable.Stack.empty[Frame]
    def valueMasked: Boolean =
      stack.headOption.exists(f => f.masked || (f.isObject && Redaction.isCredentialName(f.key)))
    var i = 0
    while (i < text.length) {
      val c = text.charAt(i)
      c match {
        case '{' | '[' =>
          stack.push(new Frame(c == '{', valueMasked))
          out.append(c)
          i += 1
        case '}' | ']' =>
          if (stack.nonEmpty) stack.pop()
          out.append(c)
          i += 1
        case ',' =>
          stack.headOption.foreach(f => if (f.isObject) f.expectKey = true)
          out.append(c)
          i += 1
        case ':' =>
          stack.headOption.foreach(_.expectKey = false)
          out.append(c)
          i += 1
        case '"' =>
          val end     = stringEnd(text, i)
          val literal = text.substring(i, end)
          stack.headOption match {
            case Some(f) if f.isObject && f.expectKey =>
              f.key = decode(literal)
              val shown = uniqueIn(f.written, leaf(f.key))
              f.written += shown
              if (shown == f.key) out.append(literal) else out.append(ujson.write(ujson.Str(shown)))
            case _ if valueMasked =>
              collected.foreach(_ += decode(literal))
              if (literal.length == 2) out.append(literal) else out.append(masked)
            case _ =>
              val decoded  = decode(literal)
              val redacted = leaf(decoded)
              if (redacted == decoded) out.append(literal) else out.append(ujson.write(ujson.Str(redacted)))
          }
          i = end
        case _ if isWhitespace(c) =>
          out.append(c)
          i += 1
        case _ =>
          // a number, `true`, `false` or `null`
          var end = i
          while (end < text.length && ",:]} \n\r\t".indexOf(text.charAt(end).toInt) < 0) end += 1
          val isNumber = c == '-' || (c >= '0' && c <= '9')
          if (isNumber && valueMasked) out.append(masked) else out.append(text, i, end)
          i = end
      }
    }
    out.toString
  }

  /** The index just past the closing quote of the string literal that opens at `start`. */
  private def stringEnd(text: String, start: Int): Int = {
    var i = start + 1
    while (i < text.length && text.charAt(i) != '"') i += (if (text.charAt(i) == '\\') 2 else 1)
    math.min(i + 1, text.length)
  }

  private def decode(literal: String): String = Try(ujson.read(literal).str).getOrElse(literal)

  private def escapeChar(c: Char): String = c match {
    case '"'          => "\\\""
    case '\\'         => "\\\\"
    case _ if c < ' ' => f"\\u${c.toInt}%04x"
    case _            => c.toString
  }
}
