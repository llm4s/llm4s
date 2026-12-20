package org.llm4s.util

import scala.util.matching.Regex

/**
 * Layer B2 of the layered redaction design (#1932, `docs/superpowers/specs/2026-10-15-layered-redaction-design.md`):
 * best-effort redaction of untrusted free text - a remote body that is not JSON, stderr, an exception message, model
 * output. It fails toward masking: the output may over-mask, and need not be valid JSON.
 *
 * '''The contract.''' These are the only promises:
 *
 *  1. '''Sensitive keys.''' A value that follows a sensitive key name (`Redaction.isCredentialName`) and a separator
 *     (`:` or `=`, after an optional closing quote and spaces) is masked up to the end of its segment: a newline, the
 *     end of the enclosing string literal (an unescaped `"`), or `&`, `;` or `,` outside quotes. A value that opens
 *     with a quote runs to its closing quote, or to the end of the line if it has none; one that opens with `[`, `{`
 *     or `(` runs to its matching bracket, or to the end of the line. The rule is applied to the text as written and
 *     to each level of its backslash escapes decoded (`\"`, `\\`, `\n`, `"`, ...), up to `MaxDepth` levels.
 *     Beyond that, the rest of the enclosing literal is masked (the rest of the text, if it has none).
 *  2. '''Token detectors.''' Every match of a `SecretPatterns` detector (`sk-...`, `sk-ant-...`, `AIza...`, `pa-...`,
 *     Langfuse keys, `AKIA...`/`ASIA...`, `sk-or-v1-...`, `xai-...`, `gsk_...`, `pplx-...`, GitHub tokens, JWTs, PEM
 *     private keys) is masked, as are `Bearer`/`Basic` tokens and the password of
 *     a URL's userinfo.
 *  3. '''Nothing else is promised.'''
 *
 * A `Cookie`/`Set-Cookie` value runs over `;` and `,` to the end of its line, since a cookie header holds several
 * pairs. Everything here takes time linear in the text times `MaxDepth`, and nothing throws on any input.
 */
private[llm4s] object TextRedaction {

  /** How many levels of backslash escapes are decoded below the text as written. */
  val MaxDepth: Int = 6

  /** Text redacted by the contract's two clauses; `null` and `""` are returned as they are. */
  def redact(text: String, placeholder: String = Redaction.RedactionPlaceholder): String =
    redactText(text, placeholder, cut = false)

  /**
   * [[redact]] for a prefix cut from a longer text (`Redaction.safeBody`): a URL's userinfo still open at the end may
   * close with an `@` past the cut, so its password is masked too.
   */
  def redactCut(text: String, placeholder: String = Redaction.RedactionPlaceholder): String =
    redactText(text, placeholder, cut = true)

  private def redactText(text: String, placeholder: String, cut: Boolean): String =
    if (text == null || text.isEmpty) text
    else mask(text, merge(keyMasks(text) ++ detected(text, cut)), placeholder)

  // ---------------------------------------------------------------------------------------------------------------
  // Clause 1: sensitive keys, at every escape level
  // ---------------------------------------------------------------------------------------------------------------

  /** One level of the text: its characters and, for each, the range of the original text it was decoded from. */
  final private class Level(val text: String, val from: Array[Int], val until: Array[Int])

  /** The original ranges to mask under clause 1, merged and sorted. */
  private def keyMasks(original: String): Vector[(Int, Int)] = {
    val spans = Vector.newBuilder[(Int, Int)]
    var level = new Level(original, Array.tabulate(original.length)(identity), Array.tabulate(original.length)(_ + 1))
    var depth = 0
    var more  = true
    while (more) {
      spans ++= levelMasks(level.text).map((a, b) => (level.from(a), level.until(b - 1)))
      if (!hasEscape(level.text)) more = false
      else if (depth == MaxDepth) {
        spans ++= beyondCap(level.text).map((a, b) => (level.from(a), level.until(b - 1)))
        more = false
      } else {
        level = decode(level)
        depth += 1
      }
    }
    merge(spans.result())
  }

  /** Whether a backslash in `text` starts an escape that [[decode]] decodes. */
  private def hasEscape(text: String): Boolean = {
    var i     = text.indexOf('\\')
    var found = false
    while (!found && i >= 0) {
      found = escapeLength(text, i) > 0
      i = text.indexOf('\\', i + 2)
    }
    found
  }

  /**
   * The length of the escape that starts at the backslash at `i`: 2 for `\"`, `\'`, `\\`, `\/`, `\n`, `\r`, `\t`,
   * `\b`, `\f`; 6 for `\uXXXX`; 0 for anything else, which is kept as written.
   */
  private def escapeLength(text: String, i: Int): Int =
    if (i + 1 >= text.length) 0
    else
      text.charAt(i + 1) match {
        case '"' | '\'' | '\\' | '/' | 'n' | 'r' | 't' | 'b' | 'f'                         => 2
        case 'u' if i + 5 < text.length && (2 to 5).forall(k => isHex(text.charAt(i + k))) => 6
        case _                                                                             => 0
      }

  private def isHex(c: Char): Boolean = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

  /** `level` with one level of escapes decoded, every character still mapped to the original range it came from. */
  private def decode(level: Level): Level = {
    val text  = level.text
    val out   = new java.lang.StringBuilder(text.length)
    val from  = Array.newBuilder[Int]
    val until = Array.newBuilder[Int]
    var i     = 0
    while (i < text.length) {
      val c   = text.charAt(i)
      val len = if (c == '\\') escapeLength(text, i) else 0
      if (len == 0) {
        out.append(c)
        from += level.from(i)
        until += level.until(i)
        i += 1
      } else {
        val decoded = text.charAt(i + 1) match {
          case 'n' => '\n'
          case 'r' => '\r'
          case 't' => '\t'
          case 'b' => '\b'
          case 'f' => '\f'
          case 'u' => Integer.parseInt(text.substring(i + 2, i + 6), 16).toChar
          case d   => d
        }
        out.append(decoded)
        from += level.from(i)
        until += level.until(i + len - 1)
        i += len
      }
    }
    new Level(out.toString, from.result(), until.result())
  }

  /**
   * At the depth cap: from each escape that is still undecoded, the rest of its enclosing literal (up to the next
   * unescaped `"`), or of the text if there is none.
   */
  private def beyondCap(text: String): Vector[(Int, Int)] = {
    val out = Vector.newBuilder[(Int, Int)]
    var i   = 0
    while (i < text.length)
      if (text.charAt(i) == '\\' && escapeLength(text, i) > 0) {
        var end = i + escapeLength(text, i)
        while (end < text.length && !(text.charAt(end) == '"' && !escaped(text, end)))
          end += (if (text.charAt(end) == '\\') 2 else 1)
        end = math.min(end, text.length)
        out += ((i, end))
        i = end
      } else i += 1
    out.result()
  }

  /** Whether the character at `i` follows an odd run of backslashes. */
  private def escaped(text: String, i: Int): Boolean = {
    var n = 0
    var j = i - 1
    while (j >= 0 && text.charAt(j) == '\\') { n += 1; j -= 1 }
    n % 2 == 1
  }

  private def isKeyChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'

  private def isSpace(c: Char): Boolean = c == ' ' || c == '\t'

  private def isLineEnd(c: Char): Boolean = c == '\n' || c == '\r'

  /**
   * The ranges of one level to mask: the value after each sensitive key. Linear: the end of a quoted value comes
   * from tables built in one backward scan, an unquoted one's from hops over those tables that are each made once
   * (`unquotedEnd`), and a bracketed value is scanned only where it does not lie inside one already scanned.
   */
  private def levelMasks(text: String): Vector[(Int, Int)] = {
    val n = text.length
    // Per position: whether it follows an odd run of backslashes, and whether it lies inside a double-quoted literal
    // (toggled by each unescaped `"`, reset at a line end).
    val escapedAt = new Array[Boolean](n)
    val inDouble  = new Array[Boolean](n + 1)
    var run       = 0
    var open      = false
    var i         = 0
    while (i < n) {
      val c = text.charAt(i)
      escapedAt(i) = run % 2 == 1
      inDouble(i) = open
      if (isLineEnd(c)) open = false
      else if (c == '"' && !escapedAt(i)) open = !open
      run = if (c == '\\') run + 1 else 0
      i += 1
    }
    inDouble(n) = open
    // Per position, the next line end, unescaped `"`, unescaped `'`, and `&`, `;` or `,`; `n` when there is none.
    val lineEnd    = new Array[Int](n + 1)
    val nextDouble = new Array[Int](n + 1)
    val nextSingle = new Array[Int](n + 1)
    val nextSep    = new Array[Int](n + 1)
    lineEnd(n) = n; nextDouble(n) = n; nextSingle(n) = n; nextSep(n) = n
    i = n - 1
    while (i >= 0) {
      val c = text.charAt(i)
      lineEnd(i) = if (isLineEnd(c)) i else lineEnd(i + 1)
      nextDouble(i) = if (c == '"' && !escapedAt(i)) i else nextDouble(i + 1)
      nextSingle(i) = if (c == '\'' && !escapedAt(i)) i else nextSingle(i + 1)
      nextSep(i) = if (c == '&' || c == ';' || c == ',') i else nextSep(i + 1)
      i -= 1
    }

    // The end of an unquoted value from each position, for a value inside a double-quoted literal and for one
    // outside, filled as values are read: every position a read passes through is given the end it reached, so no
    // position is read twice and all reads together stay linear.
    val ends   = Array.fill(4)(Array.fill(n + 1)(-1)) // by (inside, cookie)
    val passed = scala.collection.mutable.ArrayBuffer.empty[Int]

    /**
     * Where an unquoted value from `from` ends (clause 1): at a line end; inside a literal, at its closing `"`;
     * and at `&`, `;` or `,` outside a quoted section. A quote in the value opens a section - a `'` inside a literal,
     * either quote outside one - that runs to its matching quote, or, unclosed, to the end of the literal or line.
     */
    def unquotedEnd(from: Int, inside: Boolean, cookie: Boolean): Int = {
      val memo = ends((if (inside) 1 else 0) + (if (cookie) 2 else 0))
      passed.clear()
      var at  = from
      var end = -1
      while (end < 0)
        if (memo(at) >= 0) end = memo(at)
        else {
          passed += at
          val stop  = if (inside) math.min(lineEnd(at), nextDouble(at)) else lineEnd(at)
          val sep   = if (cookie) stop else nextSep(at)
          val quote = if (inside) nextSingle(at) else math.min(nextSingle(at), nextDouble(at))
          if (math.min(sep, quote) >= stop) end = stop
          else if (sep < quote) end = sep
          else {
            val close = if (text.charAt(quote) == '"') nextDouble(quote + 1) else nextSingle(quote + 1)
            val limit = if (inside) math.min(lineEnd(quote), nextDouble(quote + 1)) else lineEnd(quote)
            if (close >= limit) end = limit
            else at = close + 1
          }
        }
      passed.foreach(p => memo(p) = end)
      end
    }

    val out         = Vector.newBuilder[(Int, Int)]
    var bracketedTo = -1 // the end of the last bracketed value scanned
    i = 0
    while (i < n)
      if (!isKeyChar(text.charAt(i))) i += 1
      else {
        var j = i
        while (j < n && isKeyChar(text.charAt(j))) j += 1
        // every word is read once, whatever its length, so a long key name is never skipped
        val key = text.substring(i, j)
        if (Redaction.isCredentialName(key)) {
          valueStart(text, j).foreach { start =>
            val end =
              if (start >= n) start
              else
                text.charAt(start) match {
                  case '"' if !escapedAt(start)  => quotedEnd(nextDouble(start + 1), lineEnd(start + 1))
                  case '\'' if !escapedAt(start) => quotedEnd(nextSingle(start + 1), lineEnd(start + 1))
                  case '[' | '{' | '(' =>
                    if (start < bracketedTo) start // inside a bracketed value already masked whole
                    else {
                      val e = bracketEnd(text, start, escapedAt, lineEnd)
                      bracketedTo = e
                      e
                    }
                  case _ => unquotedEnd(start, inDouble(start), isCookie(key))
                }
            if (end > start) {
              // a quoted value closed on its own line keeps its quotes
              val closed = end < n && end - start >= 2 && (text.charAt(start) == '"' || text.charAt(start) == '\'') &&
                text.charAt(end - 1) == text.charAt(start)
              if (closed) { if (end - 1 > start + 1) out += ((start + 1, end - 1)) }
              else out += ((start, end))
            }
          }
        }
        i = j
      }
    out.result()
  }

  /** The end (exclusive) of a quoted value whose closing quote is at `close`, or the end of its line, `line`, if that comes first. */
  private def quotedEnd(close: Int, line: Int): Int =
    if (close < line) close + 1 else line

  /**
   * Where the value after a key ending at `keyEnd` starts: after an optional closing quote (`"`, `'`, or one behind
   * backslashes), spaces, a `:` or `=`, and spaces. `None` if no separator follows.
   */
  private def valueStart(text: String, keyEnd: Int): Option[Int] = {
    val n = text.length
    var i = keyEnd
    if (i < n && (text.charAt(i) == '"' || text.charAt(i) == '\'')) i += 1
    while (i < n && isSpace(text.charAt(i))) i += 1
    if (i < n && (text.charAt(i) == ':' || text.charAt(i) == '=')) {
      i += 1
      while (i < n && isSpace(text.charAt(i))) i += 1
      Some(i)
    } else None
  }

  /**
   * The end (exclusive) of a value that opens with a bracket at `start`: after its matching bracket, quoted strings
   * skipped; or the end of the line, when it closes on no line.
   */
  private def bracketEnd(text: String, start: Int, escapedAt: Array[Boolean], lineEnd: Array[Int]): Int = {
    val line  = lineEnd(start)
    var depth = 0
    var quote = 0.toChar
    var end   = -1
    var i     = start
    while (i < line && end < 0) {
      val c = text.charAt(i)
      if (quote != 0) {
        if (c == quote && !escapedAt(i)) quote = 0
      } else if ((c == '"' || c == '\'') && !escapedAt(i)) quote = c
      else if (c == '[' || c == '{' || c == '(') depth += 1
      else if (c == ']' || c == '}' || c == ')') {
        depth -= 1
        if (depth == 0) end = i + 1
      }
      i += 1
    }
    if (end >= 0) end else line
  }

  private def isCookie(key: String): Boolean = {
    val k = key.toLowerCase(java.util.Locale.ROOT).filter(_.isLetterOrDigit)
    k == "cookie" || k == "cookies" || k == "setcookie"
  }

  /** Sorted, merged ranges; overlapping or touching ranges become one. */
  private def merge(spans: Vector[(Int, Int)]): Vector[(Int, Int)] =
    spans.filter((a, b) => b > a).sortBy(_._1).foldLeft(Vector.empty[(Int, Int)]) {
      case (acc :+ ((a, b)), (c, d)) if c <= b => acc :+ ((a, math.max(b, d)))
      case (acc, span)                         => acc :+ span
    }

  private def mask(text: String, spans: Vector[(Int, Int)], placeholder: String): String =
    if (spans.isEmpty) text
    else {
      val out = new java.lang.StringBuilder(text.length)
      var at  = 0
      spans.foreach { (a, b) =>
        out.append(text, at, a).append(placeholder)
        at = b
      }
      out.append(text, at, text.length).toString
    }

  // ---------------------------------------------------------------------------------------------------------------
  // Clause 2: token detectors
  // ---------------------------------------------------------------------------------------------------------------

  /** `Bearer`/`Basic` followed by a token. */
  private val AuthScheme: Regex = """(?i)\b(?:Bearer|Basic)\s++([A-Za-z0-9\-_.~+/]++=*+)""".r

  /**
   * The passwords of URL userinfo, `scheme://user:password@` (the `//` also as JSON's `\/\/`), found by one forward
   * scan with no length bound: a password runs to the last `@` before the authority ends (a space, `/`, `?`, `#`,
   * `"`, `<` or `>`), so one holding `@`, `,` or `;` is masked whole; at worst a host and an e-mail address after it
   * are masked with it. With `cut`, for a prefix cut from a longer text, a password still open at the end of the text
   * is masked too, since its `@` may lie past the cut. Linear: each scan stops at the next `/`, which ends the scan of
   * any URL before the next one's `//`.
   */
  private def userinfoPasswords(text: String, cut: Boolean): Vector[(Int, Int)] = {
    val n   = text.length
    val out = Vector.newBuilder[(Int, Int)]
    def slashes(at: Int): Int = // the index after `//` or `\/\/` at `at`, or -1
      if (text.startsWith("//", at)) at + 2
      else if (text.startsWith("\\/\\/", at)) at + 4
      else -1
    // a user name may hold every userinfo character but `:` (RFC 3986: unreserved, `%XX` and the sub-delims
    // `!$&'()*+,;=`), so only what cannot be in userinfo ends it
    def endsUser(c: Char): Boolean     = Character.isWhitespace(c) || "/:@?#\"<>".indexOf(c.toInt) >= 0
    def endsPassword(c: Char): Boolean = Character.isWhitespace(c) || "/?#\"<>".indexOf(c.toInt) >= 0
    // RFC 3986: scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ), so a scheme may end in any of them
    def isSchemeChar(c: Char): Boolean = c.isLetterOrDigit || c == '+' || c == '-' || c == '.'
    var colon                          = text.indexOf(':')
    while (colon >= 0) {
      val after = slashes(colon + 1)
      if (after > 0 && colon > 0 && isSchemeChar(text.charAt(colon - 1))) {
        var i = after
        while (i < n && !endsUser(text.charAt(i))) i += 1
        if (i < n && text.charAt(i) == ':') {
          val start  = i + 1
          var lastAt = -1
          i = start
          while (i < n && !endsPassword(text.charAt(i))) {
            if (text.charAt(i) == '@') lastAt = i
            i += 1
          }
          if (lastAt > start) out += ((start, lastAt))
          else if (cut && i == n && i > start) out += ((start, n))
        }
      }
      colon = text.indexOf(':', colon + 1)
    }
    out.result()
  }

  /**
   * A URL query parameter that carries a credential under a name the key vocabulary does not hold: Google's `key`, a
   * signed URL's `sig`, `signature`, `X-Amz-Signature`, `X-Amz-Credential` and `X-Goog-Signature`, and an OAuth 2.0
   * authorization `code`. Its value runs to the next `&`, `#`, quote or space.
   */
  private val QueryCredential: Regex =
    """(?i)[?&](?:key|sig|signature|x-amz-signature|x-amz-credential|x-goog-signature|x-goog-credential|code)=([^&#\s"'<>]++)""".r

  /** The regex detectors of clause 2; URL userinfo passwords are found by [[userinfoPasswords]]. */
  private[util] val Detectors: Vector[Regex] =
    SecretPatterns.default ++ Vector(SecretPatterns.PrivateKeyPem, AuthScheme, QueryCredential)

  /** The ranges of `text` that a detector matches (clause 2), each the secret group of its pattern. */
  private def detected(text: String, cut: Boolean): Vector[(Int, Int)] =
    userinfoPasswords(text, cut) ++ Detectors.flatMap { pattern =>
      val group = SecretPatterns.secretGroup(pattern)
      pattern.findAllMatchIn(text).map(m => (m.start(group), m.end(group))).filter((a, b) => b > a)
    }
}
