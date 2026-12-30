package org.llm4s.agent.guardrails.patterns

import org.llm4s.agent.guardrails.builtin.PIIMasker
import org.llm4s.agent.guardrails.patterns.PIIPatterns.PIIType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `PIIType.Iban` finds International Bank Account Numbers (#4562): an account written as one run or in groups of
 * four is one match, masked whole, while a number whose mod-97 check digits are wrong, groups split across a line,
 * and text that only looks like an account are left alone.
 */
class PIIPatternsIbanSpec extends AnyFlatSpec with Matchers {

  private def found(text: String): Seq[String] = PIIType.Iban.findAll(text).map(_.value)

  "PIIType.Iban" should "find an IBAN written as one run" in {
    found("pay to DE89370400440532013000 today") shouldBe Seq("DE89370400440532013000")
  }

  it should "find an IBAN written in groups of four" in {
    found("pay to DE89 3704 0044 0532 0130 00 today") shouldBe Seq("DE89 3704 0044 0532 0130 00")
    found("GB82 WEST 1234 5698 7654 32") shouldBe Seq("GB82 WEST 1234 5698 7654 32")
  }

  it should "find both forms of the same account, and both accounts in one text" in {
    found("DE89370400440532013000 then GB82WEST12345698765432") shouldBe Seq(
      "DE89370400440532013000",
      "GB82WEST12345698765432"
    )
  }

  it should "mask the whole IBAN and keep the text around it" in {
    PIIMasker(Seq(PIIType.Iban)).transform("iban DE89 3704 0044 0532 0130 00 thanks") shouldBe
      "iban [REDACTED_IBAN] thanks"
    PIIMasker(Seq(PIIType.Iban)).transform("iban DE89370400440532013000 thanks") shouldBe
      "iban [REDACTED_IBAN] thanks"
  }

  it should "find an account that a group of four before it would have swallowed" in {
    // A grouped match takes up to seven more groups, so it can run into the account after it. None of these may be
    // left unmasked (#4562).
    found("ES91 2100 0418 4502 0005 1332 DE89 3704 0044 0532 0130 00") shouldBe Seq(
      "ES91 2100 0418 4502 0005 1332",
      "DE89 3704 0044 0532 0130 00"
    )
    found("ES91 2100 0418 4502 0005 1332 ES91 2100 0418 4502 0005 1332 ES91 2100 0418 4502 0005 1332") shouldBe Seq(
      "ES91 2100 0418 4502 0005 1332",
      "ES91 2100 0418 4502 0005 1332",
      "ES91 2100 0418 4502 0005 1332"
    )
    found("AB12 3456 DE89 3704 0044 0532 0130 00") shouldBe Seq("DE89 3704 0044 0532 0130 00")
    found("ES91 2100 0418 4502 0005 1332\tDE89 3704 0044 0532 0130 00") shouldBe Seq(
      "ES91 2100 0418 4502 0005 1332",
      "DE89 3704 0044 0532 0130 00"
    )
  }

  it should "mask the account a longer valid prefix ran over, whole" in {
    // The first match is `ES17 3877 9096 1822 8576 2536 ES02 0714`: it passes the check digits by chance and takes
    // the start of the second account with it, so the scan goes on after the first group and finds that account too.
    val text = "ES17 3877 9096 1822 8576 2536 ES02 0714 8978 3446 6829 1012"
    // The two spans overlap, so they are masked as one: what matters is that nothing of either account is left.
    found(text) shouldBe Seq(text)
    PIIMasker(Seq(PIIType.Iban)).transform(text) shouldBe "[REDACTED_IBAN]"
  }

  it should "not find an IBAN whose check digits are wrong" in {
    found("DE88 3704 0044 0532 0130 00") shouldBe empty
    found("DE88370400440532013000") shouldBe empty
  }

  it should "not join groups across a line break" in {
    found("DE89 3704 0044\n0532 0130 00") shouldBe empty
    found("DE8937040044\n0532013000") shouldBe empty
  }

  it should "not find text that only looks like an account" in {
    found("order AB12 CDEF") shouldBe empty
    found("order AB12 CDEF GHJK LMNO") shouldBe empty
  }

  it should "not find an IBAN inside a longer word or number" in {
    found("ref XDE89370400440532013000Y") shouldBe empty
    found("ref 1DE89370400440532013000") shouldBe empty
    // The lookbehind has to see the letters before the scan's own region boundary, not only the start of the text.
    found("AB12DE89370400440532013000") shouldBe empty
  }

  it should "find an IBAN that ends a sentence, or is followed by a word" in {
    found("pay to DE89370400440532013000.") shouldBe Seq("DE89370400440532013000")
    found("DE89 3704 0044 0532 0130 00 ABCD") shouldBe Seq("DE89 3704 0044 0532 0130 00")
  }

  it should "find an IBAN written with fullwidth digits" in {
    found("pay to DE\uff18\uff19 3704 0044 0532 0130 00 now") shouldBe Seq(
      "DE\uff18\uff19 3704 0044 0532 0130 00"
    )
  }

  it should "be in all and sensitive, but not in default" in {
    PIIType.all should contain(PIIType.Iban)
    PIIType.sensitive should contain(PIIType.Iban)
    PIIType.default should not contain (PIIType.Iban)
  }
}
