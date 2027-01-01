package org.llm4s.agent.guardrails.patterns

import java.text.Normalizer

import org.llm4s.annotation.Experimental
import scala.util.matching.Regex

/**
 * Regex patterns for detecting Personally Identifiable Information (PII).
 *
 * These patterns are designed for common US formats, plus international phone numbers written with a leading
 * `+`, 15-digit American Express and 19-digit card numbers, and can detect:
 * - Social Security Numbers (SSN)
 * - Credit Card Numbers
 * - Email Addresses
 * - Phone Numbers
 * - IP Addresses
 * - Passport Numbers
 * - Bank Account Numbers
 * - International Bank Account Numbers (IBAN)
 * - Dates of Birth
 *
 * There is no driver's licence or medical record number type: their formats differ by issuer (#4192).
 *
 * Note: These patterns favor recall over precision - they may have false
 * positives but minimize false negatives for security-sensitive use cases.
 *
 * The patterns match the text and a normalised copy of it, so look-alike spellings of a number or address are
 * found too (#3244), and nothing the text itself holds is lost to normalising: format characters (zero-width space, soft hyphen, joiners) and combining marks are removed, every dash
 * (a non-breaking hyphen, an en dash) reads as `-`, and everything else is in Unicode NFKC (fullwidth digits, a
 * fullwidth `@` or `.`). A match is reported, and masked, at the original text's indices, so an invisible
 * character inside a match is masked with it and the text around it is kept as it was.
 */
@Experimental
object PIIPatterns {

  /**
   * Represents a detected PII match with type and location.
   */
  final case class PIIMatch(
    piiType: PIIType,
    value: String,
    startIndex: Int,
    endIndex: Int
  ) {
    def maskedValue: String = piiType.mask(value)
  }

  /**
   * Types of PII that can be detected.
   */
  sealed trait PIIType {
    def name: String
    def pattern: Regex
    def mask(value: String): String

    /**
     * Find all matches of this PII type in text.
     *
     * The pattern runs on the text and on a normalised copy of it (see [[PIIPatterns]]); each match is reported at
     * the text's own indices, with `value` the text's own characters, and matches of the two that overlap are one.
     */
    def findAll(text: String): Seq[PIIMatch] =
      MatchView
        .spans(text)(t => pattern.findAllMatchIn(t).map(m => (m.start, m.end)))
        .map((start, end) => PIIMatch(this, text.substring(start, end), start, end))
  }

  object PIIType {

    /**
     * Social Security Number (US format: XXX-XX-XXXX)
     * Validates against known invalid SSNs (000, 666, 9XX prefix)
     *
     * The groups may be separated by a dash, a dot or horizontal whitespace (`\h`: a space, a tab, a no-break
     * space), never by a line break, so digits on separate lines are not joined into one number.
     */
    case object SSN extends PIIType {
      val name    = "SSN"
      val pattern = """(?<!\d)(?!000|666|9\d{2})\d{3}[-.\h]?(?!00)\d{2}[-.\h]?(?!0000)\d{4}(?!\d)""".r
      def mask(value: String): String = "[REDACTED_SSN]"
    }

    /**
     * Credit Card Numbers (major providers: Visa, MasterCard, Amex, Discover)
     * Supports common formats with spaces, dashes, dots, or no separators: 16 digits as 4-4-4-4, 19 digits as
     * 4-4-4-4-3 (Visa and Discover issue both lengths), and the 15-digit American Express layout 4-6-5 (prefix 34 or
     * 37). As for an SSN, groups on separate lines are not joined.
     *
     * The prefixes are Visa's `4`, Mastercard's `51`-`55` and `2221`-`2720`, American Express's `34` and `37`, and
     * Discover's `6011`, `644`-`649`, `65` and `622` (#4192). A 19-digit number is masked whole; four digits after a
     * 16-digit card are not taken as its last group, so `4111 1111 1111 1111 1234` masks the first 16.
     *
     * The check digit is not validated: a number shaped like a card is masked.
     */
    case object CreditCard extends PIIType {
      val name = "Credit Card"
      // Visa: 4xxx, MC: 51-55xx/2221-2720, Amex: 34/37xx, Discover: 6011/644-649/65xx/622x, 16 or 19 digits; then
      // the 15-digit Amex layout
      val pattern =
        ("""(?<!\d)(?:4\d{3}|5[1-5]\d{2}|2[2-7]\d{2}|3[47]\d{2}|6(?:011|4[4-9]\d|5\d{2}|22\d))""" +
          """[-.\h]?\d{4}[-.\h]?\d{4}[-.\h]?\d{4}(?:[-.\h]?\d{3})?(?!\d)""" +
          """|(?<!\d)3[47]\d{2}[-.\h]?\d{6}[-.\h]?\d{5}(?!\d)""").r
      def mask(value: String): String = "[REDACTED_CARD]"
    }

    /**
     * Email addresses (RFC 5322 simplified)
     *
     * A match attempt starts only where a run of local-part characters starts, or where the previous match ended
     * (`\G`). Every attempt inside a run would scan to the same `@`, so this finds exactly the matches an
     * unanchored local part would, and scans each run once: the time is linear in the length of the text, where
     * an unanchored local part took quadratic time on a long run of letters or digits (#1713).
     */
    case object Email extends PIIType {
      val name = "Email"
      val pattern =
        """(?:\G|(?<![a-zA-Z0-9._%+\-]))[a-zA-Z0-9._%+\-]+@[a-zA-Z0-9.\-]+\.[a-zA-Z]{2,}""".r
      def mask(value: String): String = "[REDACTED_EMAIL]"
    }

    /**
     * Phone numbers: US formats ((XXX) XXX-XXXX, XXX-XXX-XXXX, XXX.XXX.XXXX, with an optional +1 or 1 prefix) and
     * international numbers written with a leading `+`: the country code and the rest, 8 to 15 digits in all (the
     * E.164 maximum), with spaces, dashes, dots or parentheses between digits (`+44 20 7946 0958`,
     * `+44 (0) 20 7946 0958`, `+81 3-1234-5678`).
     *
     * An international number needs its `+`: a plain run of digits is not treated as a phone number unless it has
     * the US shape. A `+` followed by more than 15 contiguous digits is not matched. With separators, a match ends
     * after at most 15 digits and leaves the rest: `+44 20 7946 0958 1234` masks `+44 20 7946 0958` and keeps
     * ` 1234`.
     *
     * A `+` right after `UTC` or `GMT`, with or without a space between (`UTC+5`, `GMT +1`, any case), is a
     * time-zone offset, not the start of an international number, so `UTC+5 2026-10-09 12:30` is left alone.
     */
    case object Phone extends PIIType {
      val name = "Phone"
      val pattern =
        ("""(?<!\d)(?:\+?1[-.\h]?)?(?:\(\d{3}\)|\d{3})[-.\h]?\d{3}[-.\h]?\d{4}(?!\d)""" +
          """|(?<!\d)(?<!(?i:UTC|GMT)\h?)\+\d(?:[-.\h()]{0,2}\d){7,14}(?!\d)""").r
      def mask(value: String): String = "[REDACTED_PHONE]"
    }

    /**
     * IP addresses, IPv4 and IPv6 (#4209).
     *
     * An IPv4 address is four dotted octets of 0 to 255. An IPv6 address is eight groups of one to four hex digits, or
     * fewer with `::` standing for the rest (`2001:db8::1`, `::1`), optionally ending in an IPv4 address
     * (`::ffff:192.168.1.10`) and a zone index (`fe80::1%eth0`); it is one match, masked whole. Its boundaries are
     * neither letters, digits nor `:`, though a `:` that starts no further group may follow it (`2001:db8::7: refused`),
     * and it must hold a digit, so `::` in code (`std::vector`, `x :: xs`) and hex words (`dead::beef`) are not
     * addresses. A run of colon-separated numbers that is not an address - a time, a ratio, a six-group MAC address - is
     * not matched.
     */
    case object IPAddress extends PIIType {
      val name = "IP Address"
      val pattern: Regex = {
        val octet = """(?:25[0-5]|2[0-4]\d|[01]?\d?\d)"""
        val v4    = s"""(?:$octet\\.){3}$octet"""
        val h     = "[0-9A-Fa-f]{1,4}"
        val v6 = Seq(
          s"(?:$h:){6}$v4",
          s"(?:$h(?::$h){0,5})?::(?:$h:){0,5}$v4",
          s"(?:$h:){7}$h",
          s"(?:$h(?::$h){0,6})?::(?:$h(?::$h){0,6})?"
        ).mkString("|")
        // an IPv6 address starts at no letter, digit or colon, holds a digit within its run of hex digits and colons,
        // and ends before no letter, digit, further group or IPv4 tail; the start is checked once per run, so a scan
        // takes linear time
        (s"""(?<!\\d)$v4(?!\\d)""" +
          s"""|(?<![0-9A-Za-z:])(?=[0-9A-Fa-f:]*\\d)(?:$v6)(?:%[0-9A-Za-z_-]+)?(?![0-9A-Za-z]|:[0-9A-Fa-f:]|\\.\\d)""").r
      }
      def mask(value: String): String = "[REDACTED_IP]"
    }

    /**
     * US Passport Numbers (9 alphanumeric characters)
     */
    case object Passport extends PIIType {
      val name                        = "Passport"
      val pattern                     = """(?<![A-Za-z0-9])[A-Z]?\d{8,9}(?![A-Za-z0-9])""".r
      def mask(value: String): String = "[REDACTED_PASSPORT]"
    }

    /**
     * Bank Account Numbers (8-17 digits, simple pattern)
     */
    case object BankAccount extends PIIType {
      val name                        = "Bank Account"
      val pattern                     = """(?<!\d)\d{8,17}(?!\d)""".r
      def mask(value: String): String = "[REDACTED_ACCOUNT]"
    }

    /**
     * International Bank Account Numbers (ISO 13616)
     *
     * Two letters of country code, two check digits and then up to 30 letters and digits: 15 to 34 characters in
     * all, written as one run (`DE89370400440532013000`) or in groups of four separated by single horizontal
     * spaces (`DE89 3704 0044 0532 0130 00`), never across a line break, as for an SSN.
     *
     * The check digits are validated, so unlike [[BankAccount]] a bare run of letters and digits is not enough: a
     * match is reported only when moving the first four characters to the end, reading each letter as 10 to 35, and
     * taking the number mod 97 leaves 1. The remainder is computed a piece at a time, so no `BigInt` is built.
     */
    case object Iban extends PIIType {
      val name = "IBAN"
      // The compact form, then the grouped one: groups of four separated by a single `\h`, as for a card number,
      // and a last group of one to three. Both are bounded, so a scan is linear in the length of the text.
      val pattern =
        ("""(?<![A-Za-z0-9])[A-Z]{2}\d{2}[A-Z0-9]{11,30}(?![A-Za-z0-9])""" +
          """|(?<![A-Za-z0-9])[A-Z]{2}\d{2}(?:\h[A-Z0-9]{4}){2,7}(?:\h[A-Z0-9]{1,3})?(?![A-Za-z0-9])""").r
      def mask(value: String): String = "[REDACTED_IBAN]"

      /**
       * Every match the trait finds whose check digits pass. The pattern cannot tell a grouped number from the word
       * after it (`DE89 3704 0044 0532 0130 00 ABCD` is one match), so a match that fails is cut back to the longest
       * prefix that ends at a group boundary and passes, and dropped when there is none.
       */
      override def findAll(text: String): Seq[PIIMatch] =
        MatchView
          .spans(text)(acceptedSpans)
          .map((start, end) => PIIMatch(this, text.substring(start, end), start, end))

      /**
       * The spans of `text` whose check digits pass, each the longest valid prefix of a match.
       *
       * The scan never resumes after a match's end, accepted or not: the grouped shape runs into the account that
       * follows, and a longer span passes the check digits by chance about once in 97 times, so resuming at its end
       * would leave the account it ran over partly unmasked. Both cases resume just after the first group instead,
       * and `MatchView.spans` merges the spans that then overlap, so the scan always moves forward, every account is
       * found whole, and the time stays linear in the length of the text: a match is at most 43 characters long
       * (#4562).
       */
      private def acceptedSpans(text: String): Iterator[(Int, Int)] = {
        val matcher = pattern.pattern.matcher(text)
        // A region boundary would hide the character before it from the pattern's lookbehind, so an account inside a
        // longer word would look like an account of its own.
        matcher.useTransparentBounds(true)
        val found = Vector.newBuilder[(Int, Int)]
        var pos   = 0
        while (pos < text.length) {
          matcher.region(pos, text.length)
          if (matcher.find()) {
            validated(text, matcher.start, matcher.end).foreach(m => found += ((m.startIndex, m.endIndex)))
            pos = matcher.start + 4
          } else pos = text.length
        }
        found.result().iterator
      }

      private def validated(text: String, start: Int, end: Int): Option[PIIMatch] =
        (end to (start + 15) by -1)
          .find(e => (e == end || !text.charAt(e).isLetterOrDigit) && isValid(text.substring(start, e)))
          .map(e => PIIMatch(this, text.substring(start, e), start, e))

      /** `true` when `value` is 15 to 34 characters and its mod-97 check leaves 1. */
      private def isValid(value: String): Boolean = {
        val iban = compact(value)
        iban.length >= 15 && iban.length <= 34 && remainder(iban) == 1
      }

      /** The IBAN's characters with the separators, and any look-alike spelling, taken out. */
      private def compact(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).filter(_.isLetterOrDigit)

      /** The check digits' remainder: the first four characters moved to the end, each letter read as 10 to 35. */
      private def remainder(iban: String): Int =
        (iban.substring(4) + iban.substring(0, 4)).foldLeft(0) { (rem, ch) =>
          val digit = if (ch.isDigit) ch - '0' else ch - 'A' + 10
          if (digit < 10) (rem * 10 + digit) % 97 else (rem * 100 + digit) % 97
        }
    }

    /**
     * Date of Birth (common formats: MM/DD/YYYY, YYYY-MM-DD)
     */
    case object DateOfBirth extends PIIType {
      val name = "Date of Birth"
      val pattern =
        """(?<!\d)(?:(?:0?[1-9]|1[0-2])[/\-](?:0?[1-9]|[12]\d|3[01])[/\-](?:19|20)\d{2}|(?:19|20)\d{2}[/\-](?:0?[1-9]|1[0-2])[/\-](?:0?[1-9]|[12]\d|3[01]))(?!\d)""".r
      def mask(value: String): String = "[REDACTED_DOB]"
    }

    /**
     * Every PII type but [[BankAccount]], whose bare run of 8 to 17 digits matches most long numbers: add it, or use
     * [[sensitive]], to scan for account numbers too (#4192).
     */
    val all: Seq[PIIType] = Seq(SSN, CreditCard, Email, Phone, IPAddress, Passport, DateOfBirth, Iban)

    /**
     * Default set of high-confidence PII types (lower false positive rate).
     * Excludes BankAccount which has high false positive rate with random numbers.
     */
    val default: Seq[PIIType] = Seq(SSN, CreditCard, Email, Phone)

    /**
     * Sensitive set including financial information.
     */
    val sensitive: Seq[PIIType] = Seq(SSN, CreditCard, Email, Phone, BankAccount, Iban)
  }

  /**
   * Detect all PII matches in text using specified patterns.
   *
   * The types are matched independently, so text that two types match (a nine-digit run is both SSN- and
   * passport-shaped) is returned, and counted, once per type. A finding is one match of one type: the number of
   * findings is not the number of distinct stretches of PII, and [[maskAll]] writes one placeholder for an
   * overlapping stretch. Derive distinct stretches from the indices when that is what you need.
   *
   * @param text Text to scan
   * @param types PII types to detect (default: SSN, CreditCard, Email, Phone)
   * @return Sequence of matches with type and location
   */
  def detect(text: String, types: Seq[PIIType] = PIIType.default): Seq[PIIMatch] =
    types.flatMap(_.findAll(text))

  /**
   * Check if text contains any PII.
   *
   * @param text Text to scan
   * @param types PII types to detect
   * @return True if any PII found
   */
  def containsPII(text: String, types: Seq[PIIType] = PIIType.default): Boolean =
    types.exists(_.findAll(text).nonEmpty)

  /**
   * Mask all PII in text with redaction placeholders.
   *
   * The types are matched independently, so two of them can match overlapping stretches of the text (a plain
   * 15-digit card number is also a bank-account-shaped run of digits, and a phone number can run into the email
   * address that follows it). Matches that overlap are merged into one stretch that is replaced once, so no
   * character of either survives; it takes the placeholder of the match that starts first, the longest on a tie
   * and the earlier of `types` after that.
   *
   * @param text Text to scan and mask
   * @param types PII types to mask
   * @return Text with PII replaced by [REDACTED_*] placeholders
   */
  def maskAll(text: String, types: Seq[PIIType] = PIIType.default): String = {
    // sortBy is stable, so equal starts and ends keep the order of `types`
    val ordered = detect(text, types).sortBy(m => (m.startIndex, -m.endIndex))
    val merged = ordered.foldLeft(Vector.empty[PIIMatch]) { (acc, m) =>
      acc.lastOption match {
        case Some(last) if m.startIndex < last.endIndex =>
          if (m.endIndex > last.endIndex)
            acc
              .dropRight(1)
              .appended(last.copy(value = text.substring(last.startIndex, m.endIndex), endIndex = m.endIndex))
          else acc
        case _ => acc.appended(m)
      }
    }
    val out = new java.lang.StringBuilder(text.length)
    val end = merged.foldLeft(0) { (position, m) =>
      out.append(text, position, m.startIndex).append(m.maskedValue)
      m.endIndex
    }
    out.append(text, end, text.length).toString
  }

  /**
   * Get a summary of PII found in text.
   *
   * Counts [[detect]]'s matches by type, so text that two types match counts once for each (see [[detect]]): the sum
   * of the counts is how often the patterns fired, not how many placeholders [[maskAll]] would write.
   *
   * @param text Text to scan
   * @param types PII types to detect
   * @return Map of PII type name to count
   */
  def summarize(text: String, types: Seq[PIIType] = PIIType.default): Map[String, Int] =
    detect(text, types).groupBy(_.piiType.name).map { case (k, v) => k -> v.size }
}
