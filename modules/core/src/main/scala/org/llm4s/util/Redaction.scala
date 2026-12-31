package org.llm4s.util

import java.util.Locale

import org.llm4s.security.KnownSecrets

/**
 * The facade of llm4s's layered redaction (#1932, #1965; `docs/superpowers/specs/2026-10-15-layered-redaction-design.md`
 * and `docs/reference/security.md`). Every diagnostic text llm4s builds from something it does not control - an error
 * body, an exception message, stderr, an exchange-log body - goes through it.
 *
 *  - '''Layer A''' (`KnownSecrets`), always first: every credential llm4s holds (`org.llm4s.security.Secret`) is
 *    removed by exact match, raw, JSON-escaped or URL-encoded, whatever the syntax around it. Guaranteed.
 *  - '''Layer B1''' (`StructuredRedaction`), for a JSON object or array: the value under every sensitive key is
 *    masked at any depth, a scalar or a whole subtree leaf by leaf; the output is valid JSON of the same shape. Every
 *    other string leaf is free text, redacted by B2 (and read as JSON again if it holds JSON). Exact.
 *  - '''Layer B2''' (`TextRedaction`), for anything else: the value after a sensitive key, to the end of its segment,
 *    at every escape level up to a cap; and the vendor-token detectors. Best effort, failing toward masking: the
 *    output may over-mask and need not be valid JSON. Its contract is the only promise it makes.
 *
 * Trace content gets layer A only ([[scrubKnown]]).
 *
 * @example
 * {{{
 * Redaction.redact("Authorization: Bearer abc123")    // "Authorization: [REDACTED]"
 * Redaction.safeBody(responseBody)                    // redacted, then cut to 2048 characters
 * }}}
 */
private[llm4s] object Redaction {

  /** What a masked value becomes. */
  val RedactionPlaceholder: String = "[REDACTED]"

  // ============================================================
  // Structure: URLs
  // ============================================================

  /**
   * A URL fit for a `toString` or a log line: scheme, host, port and path are kept; userinfo (`user:password@`), the
   * query and the fragment, which may carry credentials or a signature, are replaced by `***`. A value that does not
   * parse as an absolute URL is `***` altogether.
   */
  def url(value: String): String =
    scrubKnown(StructuredRedaction.redactUrl(value))

  // ============================================================
  // Text
  // ============================================================

  /**
   * `input` redacted: layer A, then B1 if it is a JSON object or array, otherwise B2. `null` and `""` are returned as
   * they are. Never throws; linear in the input (times B2's escape-depth cap).
   */
  def redact(input: String, placeholder: String = RedactionPlaceholder): String =
    if (input == null || input.isEmpty) input
    else redactScrubbed(KnownSecrets.scrub(input, placeholder), placeholder)

  /**
   * A JSON value made fit for a log line: layer A over every string and key, then layer B1. The result is a new value
   * of the same shape; `json` is not changed. For a request or response body a client holds as ujson, redact it
   * before it is rendered.
   */
  def redact(json: ujson.Value): ujson.Value =
    StructuredRedaction.redact(scrubKnownTree(json, 0))

  private def scrubKnownTree(json: ujson.Value, depth: Int): ujson.Value =
    if (depth > BoundedJson.MaxDepth) ujson.Str(RedactionPlaceholder)
    else
      json match {
        case ujson.Str(s) => ujson.Str(scrubKnown(s))
        case ujson.Obj(fields) =>
          val out = ujson.Obj()
          fields.foreach((key, v) =>
            out(StructuredRedaction.uniqueKey(out, scrubKnown(key))) = scrubKnownTree(v, depth + 1)
          )
          out
        case ujson.Arr(items) => ujson.Arr.from(items.map(scrubKnownTree(_, depth + 1)))
        // a number is checked as it is written, as the rendered text would be: a numeric secret becomes the placeholder
        case n: ujson.Num =>
          val written = ujson.write(n)
          if (scrubKnown(written) == written) n else ujson.Str(RedactionPlaceholder)
        case other => other
      }

  /**
   * Text that layer A has already scrubbed, redacted by layer B: B1 where it is a JSON object or array (each string
   * leaf coming back here), B2 otherwise.
   */
  private[util] def redactScrubbed(text: String, placeholder: String): String =
    if (text == null || text.isEmpty) text
    else
      StructuredRedaction
        .redactJsonText(text, placeholder, leaf = redactScrubbed(_, placeholder))
        .getOrElse(TextRedaction.redact(text, placeholder))

  /** Layer A only: removes every credential registered with llm4s, by exact match. Used for trace content. */
  def scrubKnown(text: String): String = KnownSecrets.scrub(text, RedactionPlaceholder)

  // ============================================================
  // Bounded text for log lines and error messages
  // ============================================================

  /**
   * Cuts a string for a log line, with no redaction: the string if it is at most `maxLength` long, otherwise its first
   * `maxLength` characters and `... (truncated, original length: N)`. For text from outside the process use
   * [[safeBody]], which redacts first.
   */
  def truncateForLog(body: String, maxLength: Int = 2048): String =
    if (body.length <= maxLength) body
    else body.take(maxLength) + s"... (truncated, original length: ${body.length})"

  /**
   * A provider's response body (or any text from outside the process) made fit for a log line or an error message:
   * redacted ([[redact]]) in full, then cut with [[truncateForLog]]. `null` becomes `"null"`.
   *
   * Redaction runs before the cut, so a cut never splits a credential before it is matched. A body longer than
   * 128 KiB is not redacted whole (#1680): only a prefix of at most 64 KiB is read, by layer A (with enough past it
   * that a registered value the cut splits is still removed whole) and by B2, cut right after a letter or digit and right before a separator (whitespace or `"',;<>{}[]()`), so
   * no key, token or escape is cut in two. B2 masks a value still open at the end of its input, so redacting the prefix
   * hides everything within it that redacting the whole body would. The output says so: `... (truncated, original
   * length: N, redacted from its first K chars)`. A body with no such cut in the second half of the prefix is not
   * shown at all (`[response body not shown: ...]`).
   *
   * @param body The text to redact and cut
   * @param maxLength Maximum length of the redacted text before it is cut (default: 2048)
   */
  def safeBody(body: String, maxLength: Int = 2048): String =
    if (body == null) "null"
    else if (!cutsPrefix(body, maxLength)) truncateForLog(redact(body), maxLength)
    else {
      // only a window of the body is read, so the cost does not grow with the body (#1680)
      val window = scrubbedWindow(body)
      cutIn(window) match {
        case Some(cut) =>
          val redacted = TextRedaction.redactCut(window.substring(0, cut), RedactionPlaceholder)
          redacted.take(maxLength) +
            s"... (truncated, original length: ${body.length}, redacted from its first $cut chars)"
        case None => safeBodyOmitted(body)
      }
    }

  /**
   * Layer A over a window of a body that [[safeBody]] cuts: the first `SafeBodyPrefixLimit` characters and enough
   * after them that a registered value straddling the cut is scrubbed whole. A value reaches at most
   * `KnownSecrets.longestForm` characters past where it starts, so only the last `longestForm` characters of the
   * window, written back after any scrubbing in them, can hold one cut by the window's end; the window grows until
   * the cut's `SafeBodyPrefixLimit` characters lie before them.
   */
  private def scrubbedWindow(body: String): String = {
    val reach  = KnownSecrets.longestForm + RedactionPlaceholder.length
    var size   = SafeBodyPrefixLimit + reach + 1
    var window = ""
    var done   = false
    while (!done) {
      window = scrubKnown(body.substring(0, math.min(body.length, size)))
      done = size >= body.length || window.length - reach > SafeBodyPrefixLimit
      size *= 2
    }
    window
  }

  /** The longest body [[safeBody]] redacts whole. */
  private val SafeBodyWholeLimit: Int = 128 * 1024

  /** The longest prefix [[safeBody]] redacts in place of a longer body; the cut is in the second half of it. */
  private val SafeBodyPrefixLimit: Int = 64 * 1024

  /** Whether [[safeBody]] redacts a prefix of `body` rather than all of it. */
  private def cutsPrefix(body: String, maxLength: Int): Boolean =
    body.length > SafeBodyWholeLimit && maxLength >= 0 && maxLength <= SafeBodyPrefixLimit / 2

  /** Where [[safeBody]] cuts a body longer than 128 KiB, or `None` where it redacts it whole or shows none of it. */
  private[util] def safeBodyCut(body: String, maxLength: Int): Option[Int] =
    if (!cutsPrefix(body, maxLength)) None else cutIn(scrubbedWindow(body))

  /** The cut in `text` (scrubbed, at least `SafeBodyPrefixLimit` long): right after a letter or digit, before a separator. */
  private def cutIn(text: String): Option[Int] = {
    val floor = SafeBodyPrefixLimit / 2
    var cut   = math.min(SafeBodyPrefixLimit, text.length - 1)
    while (cut > floor && !(separatesPrefix(text.charAt(cut)) && text.charAt(cut - 1).isLetterOrDigit)) cut -= 1
    if (cut <= floor) None else Some(cut)
  }

  /** What [[safeBody]] writes in place of a body of which it shows nothing. */
  private[util] def safeBodyOmitted(body: String): String =
    "[response body not shown: too long to redact whole, and no prefix of it could be shown safely]" +
      s" (original length: ${body.length})"

  /** The characters [[safeBody]] ends a prefix before: whitespace and `"',;<>{}[]()`. */
  private def separatesPrefix(c: Char): Boolean = Character.isWhitespace(c) || "\"',;<>{}[]()".indexOf(c.toInt) >= 0

  // ============================================================
  // The sensitive key vocabulary
  // ============================================================

  /**
   * Names that mark a key as holding a credential, compared after lower-casing and dropping everything but letters
   * and digits, so `api_key`, `apiKey` and `x-api-key` are all `apikey`. A key is sensitive when it is one of these
   * words or ends with one of [[SensitiveKeySuffixes]] (`client_secret`, `refresh_token`, `db_password`). The match is
   * on the whole normalised key, never on a substring: `max_tokens`, `prompt_tokens`, `token_count` and
   * `next_page_token` are not credentials and appear in every provider exchange.
   *
   * The credential-bearing HTTP headers are keys too: `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`,
   * `X-Api-Key`, `Api-Key`, `X-Goog-Api-Key` (suffix `apikey`), `X-Auth-Token` (`authtoken`),
   * `X-Amz-Security-Token` (`securitytoken`) and Azure's `Ocp-Apim-Subscription-Key` (`subscriptionkey`). `cookie` is
   * a whole word: `cookie_policy` names a setting.
   *
   * The cloud vendors' key names are suffixes too (#3948): AWS's `SecretAccessKey` / `aws_secret_access_key` and
   * Azure's `SharedAccessKey` (`accesskey`), Azure Storage's `AccountKey` (`accountkey`) and `AZURE_SPEECH_KEY`, which
   * `llm4s-speech` binds (`speechkey`). A bare `key` is not one: `idempotency_key`, `cache_key` and `partition_key` are
   * in every log, and AWS's `AccessKeyId`, an identifier, ends in `id`.
   */
  private val SensitiveKeyWords: Set[String] =
    Set("token", "authorization", "proxyauthorization", "credential", "credentials", "cookie", "cookies", "setcookie")

  private val SensitiveKeySuffixes: Seq[String] = Seq(
    "apikey",
    "secret",
    "secretkey",
    "password",
    "passwd",
    "privatekey",
    "accesstoken",
    "refreshtoken",
    "idtoken",
    "authtoken",
    "sessiontoken",
    "securitytoken",
    "bearertoken",
    // OAuth 2.0 / RFC 8693 token-endpoint fields: `subject_token`, `actor_token`, `assertion`, `client_assertion`
    "subjecttoken",
    "actortoken",
    "assertion",
    // cloud vendors' keys (#3948): AWS `SecretAccessKey`, Azure `SharedAccessKey`, `Ocp-Apim-Subscription-Key`,
    // `AccountKey` and `AZURE_SPEECH_KEY`
    "accesskey",
    "subscriptionkey",
    "accountkey",
    "speechkey"
  )

  /**
   * The plural of a credential name, as the last word of a key (#1646): `api_keys`, `client_secrets`,
   * `db_passwords`. `tokens` is not one: `max_tokens` and `prompt_tokens` are counts.
   */
  private val SensitivePluralSuffixes: Seq[String] = Seq("secrets", "passwords", "apikeys")

  /**
   * Whether `key` (a field, header or parameter name) names a credential or credentials: one of the
   * [[SensitiveKeyWords]], a name ending in one of the [[SensitiveKeySuffixes]], or a plural of
   * [[SensitivePluralSuffixes]]. This is the key vocabulary of B1 and of B2's clause 1; `llm4s-agent-tools`' HTTP tool
   * reads it to withhold such headers on a cross-origin redirect, so what a log redacts and what a redirect withholds
   * stay one list.
   */
  private[llm4s] def isCredentialName(key: String): Boolean = {
    val normalised = normaliseName(key)
    SensitiveKeyWords.contains(normalised) || SensitiveKeySuffixes.exists(normalised.endsWith) ||
    SensitivePluralSuffixes.exists(normalised.endsWith)
  }

  /**
   * Whether HTTP header `name` names a credential: [[isCredentialName]], or a name ending in `token` (`X-Proxy-Token`,
   * `PRIVATE-TOKEN`). For header names only: a JSON key ending so is often no credential (`next_page_token`).
   */
  private[llm4s] def isCredentialHeaderName(name: String): Boolean =
    isCredentialName(name) || normaliseName(name).endsWith("token")

  private def normaliseName(name: String): String = name.toLowerCase(Locale.ROOT).filter(_.isLetterOrDigit)
}
