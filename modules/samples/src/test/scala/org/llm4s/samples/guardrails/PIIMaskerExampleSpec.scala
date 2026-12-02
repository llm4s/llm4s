package org.llm4s.samples.guardrails

import org.llm4s.agent.guardrails.builtin.PIIMasker
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Runs each step of the PII masker sample and checks what it masked and what it left alone. */
class PIIMaskerExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val masker = PIIMasker()

  "The default masker" should "leave a message with no PII as it was" in {
    PIIMaskerExample.mask(masker, PIIMaskerExample.CleanMessage) shouldBe PIIMaskerExample.CleanMessage
    masker.containsPII(PIIMaskerExample.CleanMessage) shouldBe false
    PIIMaskerExample.summary(masker, PIIMaskerExample.CleanMessage) shouldBe "none"
  }

  it should "mask the email, phone, SSN and card of the sample's messages" in {
    PIIMaskerExample.Messages.map(PIIMaskerExample.mask(masker, _)) shouldBe Seq(
      PIIMaskerExample.CleanMessage,
      "Please email the invoice to [REDACTED_EMAIL] or call me on [REDACTED_PHONE].",
      "My SSN is [REDACTED_SSN] and I paid with card [REDACTED_CARD].",
      "Reach me at [REDACTED_EMAIL], [REDACTED_EMAIL] or [REDACTED_PHONE]."
    )
  }

  it should "count what it found by type, in alphabetical order" in {
    PIIMaskerExample.Messages.map(PIIMaskerExample.summary(masker, _)) shouldBe Seq(
      "none",
      "Email x1, Phone x1",
      "Credit Card x1, SSN x1",
      "Email x2, Phone x1"
    )
    PIIMaskerExample.Messages.map(masker.containsPII) shouldBe Seq(false, true, true, true)
  }

  private def masked(preset: String): String =
    PIIMaskerExample.Presets.toMap.apply(preset).transform(PIIMaskerExample.MixedMessage)

  "A preset" should "mask only its own types" in {
    masked("contactInfo") shouldBe
      "Jane Doe, born 04/12/1988, passport X12345678, SSN 123-45-6789, account 000123456789, " +
      "[REDACTED_EMAIL], [REDACTED_PHONE], signed in from 203.0.113.42."

    masked("identity") shouldBe
      "Jane Doe, born [REDACTED_DOB], passport [REDACTED_PASSPORT], SSN [REDACTED_SSN], account 000123456789, " +
      "jane.doe@example.com, 415-555-0132, signed in from 203.0.113.42."
  }

  // the bank-account pattern is any run of 8 to 17 digits, so it takes the passport number's digits too
  it should "mask the account number, and any other long run of digits, only when it is financial" in {
    masked("financial") shouldBe
      "Jane Doe, born 04/12/1988, passport X[REDACTED_ACCOUNT], SSN [REDACTED_SSN], account [REDACTED_ACCOUNT], " +
      "jane.doe@example.com, 415-555-0132, signed in from 203.0.113.42."
    masked("all") should include("account 000123456789")
  }

  it should "mask every type but the account number when it is all" in {
    masked("all") shouldBe
      "Jane Doe, born [REDACTED_DOB], passport [REDACTED_PASSPORT], SSN [REDACTED_SSN], account 000123456789, " +
      "[REDACTED_EMAIL], [REDACTED_PHONE], signed in from [REDACTED_IP]."
  }

  "The masker on a model's reply" should "mask the card and the email" in {
    masker.transform(PIIMaskerExample.ModelReply) shouldBe
      "I found your record: the card on file is [REDACTED_CARD] and we will write to [REDACTED_EMAIL]."
  }

  "The masking agent" should "send the model the masked question, never the original" in {
    val client = PIIMaskerExample.script

    val result = PIIMaskerExample.ask(client, PIIMaskerExample.Question).value

    result.answer shouldBe Some("I have sent a reset link to the address on file.")
    PIIMaskerExample.questionsSent(client) shouldBe Seq(
      "I am locked out. My email is [REDACTED_EMAIL] and my phone is [REDACTED_PHONE]."
    )
  }
}
