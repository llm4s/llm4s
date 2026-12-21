package org.llm4s.agent.guardrails.patterns

import org.llm4s.agent.guardrails.builtin.{ PIIDetector, PIIMasker }
import org.llm4s.agent.guardrails.patterns.PIIPatterns.PIIType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The card numbers `PIIType.CreditCard` documents (Visa, Mastercard, Amex, Discover) in the ranges and lengths the
 * networks issue (#4192): Discover's 644-649 and 622 ranges besides 6011 and 65, and the 19-digit numbers Visa and
 * Discover issue besides 16-digit ones.
 */
class PIIPatternsCardRangesSpec extends AnyFlatSpec with Matchers {

  private def found(text: String): Seq[String] = PIIType.CreditCard.findAll(text).map(_.value)

  "CreditCard" should "find a Discover card in the 644-649 range (#4192)" in {
    Seq("6445-6445-6445-6445", "6440 0000 0000 0004", "6499000000000004", "6475.1234.5678.9012").foreach { card =>
      withClue(card)(found(s"card $card ok") shouldBe Seq(card))
    }
  }

  it should "find a Discover card in the 622 range (#4192)" in {
    Seq("6221 2600 0000 0000", "6229-2500-0000-0000", "6225000000000000").foreach { card =>
      withClue(card)(found(s"card $card ok") shouldBe Seq(card))
    }
  }

  it should "find a 19-digit Visa or Discover number whole, with or without separators (#4192)" in {
    Seq(
      "4111111111111111123",
      "4111 1111 1111 1111 123",
      "4111-1111-1111-1111-123",
      "6011 0000 0000 0000 004",
      "6445000000000000004"
    ).foreach(card => withClue(card)(found(s"card $card ok") shouldBe Seq(card)))
  }

  it should "mask every digit of a 19-digit number, where it left the last three (#4192)" in {
    PIIPatterns.maskAll("pay with 4111 1111 1111 1111 123 today") shouldBe "pay with [REDACTED_CARD] today"
    PIIMasker().transform("card 4111111111111111123.") shouldBe "card [REDACTED_CARD]."
    PIIDetector().validate("my card is 6445 0000 0000 0004").isLeft shouldBe true
  }

  it should "still leave numbers outside the networks' ranges and lengths alone" in {
    Seq(
      "6430-0000-0000-0000", // 643 is not Discover's
      "6010-0000-0000-0000",
      "6230-0000-0000-0000",
      "41111111111111111",   // 17 digits
      "411111111111111111",  // 18 digits
      "41111111111111111234" // 20 digits
    ).foreach(text => withClue(text)(found(text) shouldBe empty))
  }

  it should "keep a 16-digit card's match at 16 digits when four digits follow it" in {
    found("4111 1111 1111 1111 1234") shouldBe Seq("4111 1111 1111 1111")
  }
}
