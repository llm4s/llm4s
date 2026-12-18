package org.llm4s.agent.guardrails.builtin

import org.llm4s.agent.guardrails.{ CompositeGuardrail, DefaultLocale }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ToneValidatorSpec extends AnyFlatSpec with Matchers {

  // ==========================================================================
  // 1. Professional tone passes professional validator
  // ==========================================================================

  "ToneValidator" should "accept professional tone with business language" in {
    val validator = ToneValidator.professionalOnly
    val text      = "Thank you for your inquiry. We will respond shortly."
    validator.validate(text) shouldBe Right(text)
  }

  it should "accept professional tone from 'please'" in {
    val validator = new ToneValidator(Set(Tone.Professional))
    val text      = "Please review the attached proposal at your earliest convenience."
    validator.validate(text) shouldBe Right(text)
  }

  it should "accept professional tone from 'sincerely'" in {
    val validator = new ToneValidator(Set(Tone.Professional))
    val text      = "Sincerely appreciate your prompt response on this matter"
    validator.validate(text) shouldBe Right(text)
  }

  it should "accept professional tone from 'kindly'" in {
    val validator = new ToneValidator(Set(Tone.Professional))
    val text      = "Kindly forward the document to the team"
    validator.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // 2. Short exclamatory text is detected as Excited
  // ==========================================================================

  // The validator has no notion of aggression: any short sentence with an exclamation mark is
  // Excited, whatever its wording, so a professional-only validator rejects it for that reason.
  it should "detect short exclamatory text as Excited, whatever its wording" in {
    val validator = ToneValidator.professionalOnly

    Seq("THIS IS COMPLETELY UNACCEPTABLE!", "STOP! NOW!", "No! Bad!").foreach { text =>
      val result = validator.validate(text)
      result.isLeft shouldBe true
      result.swap.toOption.get.message should include("Excited")
    }
  }

  it should "not detect aggression without an exclamation mark (known limitation)" in {
    // ALL CAPS alone carries no signal: this is Neutral, so only a Neutral-allowing validator accepts it
    val text = "THIS IS COMPLETELY UNACCEPTABLE"

    new ToneValidator(Set(Tone.Neutral)).validate(text) shouldBe Right(text)
    ToneValidator.professionalOnly.validate(text).swap.toOption.get.message should include("Neutral")
  }

  // ==========================================================================
  // 3. Friendly tone passes friendly validator
  // ==========================================================================

  it should "accept friendly tone with warm casual language" in {
    val validator = new ToneValidator(Set(Tone.Friendly))
    val text      = "Hello and thanks for reaching out to us"
    validator.validate(text) shouldBe Right(text)
  }

  it should "accept friendly tone from 'hi'" in {
    val validator = new ToneValidator(Set(Tone.Friendly))
    val text      = "Hi there, we appreciate your feedback"
    validator.validate(text) shouldBe Right(text)
  }

  it should "accept friendly tone from 'appreciate'" in {
    val validator = new ToneValidator(Set(Tone.Friendly))
    val text      = "We really appreciate your patience on this"
    validator.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // 4. Neutral factual text passes most tone validators
  // ==========================================================================

  it should "pass neutral factual text through a neutral-allowing validator" in {
    val validator = new ToneValidator(Set(Tone.Neutral))
    val text      = "The temperature is 72 degrees Fahrenheit."
    validator.validate(text) shouldBe Right(text)
  }

  it should "pass neutral factual text through an allowAll validator" in {
    val validator = ToneValidator.allowAll
    val text      = "Water boils at 100 degrees Celsius at sea level."
    validator.validate(text) shouldBe Right(text)
  }

  it should "reject neutral text when only professional is allowed" in {
    val validator = ToneValidator.professionalOnly
    val result    = validator.validate("The boiling point of water is 100C.")
    result.isLeft shouldBe true
  }

  // ==========================================================================
  // 5. Empty string — consistent behavior, no exception
  // ==========================================================================

  it should "detect empty string as neutral tone" in {
    val validator = new ToneValidator(Set(Tone.Neutral))
    validator.validate("") shouldBe Right("")
  }

  it should "reject empty string when neutral is not allowed" in {
    val validator = new ToneValidator(Set(Tone.Professional))
    val result    = validator.validate("")
    result.isLeft shouldBe true
  }

  // ==========================================================================
  // 6. Single punctuation string "!!!" — document expectation
  // ==========================================================================

  // "!!!" is detected as Neutral, NOT Excited.
  // Reason: detectTone splits on [.!?] — "!!!" produces an empty array (all chars
  // are delimiters with no content between them), so the "short sentence with !"
  // check finds no segments to evaluate and the text falls through to Neutral.
  it should "detect '!!!' as neutral tone because splitting on delimiters yields no segments" in {
    val validator = new ToneValidator(Set(Tone.Neutral))
    validator.validate("!!!") shouldBe Right("!!!")
  }

  it should "reject '!!!' when neutral is not allowed" in {
    val validator = ToneValidator.professionalOnly
    val result    = validator.validate("!!!")
    result.isLeft shouldBe true
    result.swap.toOption.get.message should include("Neutral")
  }

  // ==========================================================================
  // 7. Error message quality — Left result explains expected vs detected
  // ==========================================================================

  it should "name the detected tone in the error message" in {
    val validator = new ToneValidator(Set(Tone.Professional))
    val result    = validator.validate("Hey that's pretty cool")

    result.isLeft shouldBe true
    result.swap.toOption.get.message should include("Casual")
  }

  it should "list the allowed tones and say the tone is not allowed" in {
    val validator = new ToneValidator(Set(Tone.Professional, Tone.Formal))
    val msg       = validator.validate("Hey that's cool").swap.toOption.get.message

    msg should include("not allowed")
    msg should include("Professional")
    msg should include("Formal")
  }

  // ==========================================================================
  // 7b. Detection order — which tone wins when several signals are present
  // ==========================================================================

  it should "let a short exclamatory sentence win over keywords" in {
    // "thanks" is a Friendly keyword, but the exclamation mark is checked first
    new ToneValidator(Set(Tone.Excited)).validate("Thanks!") shouldBe Right("Thanks!")

    val result = new ToneValidator(Set(Tone.Friendly)).validate("Thanks!")
    result.isLeft shouldBe true
    result.swap.toOption.get.message should include("Excited")
  }

  it should "prefer Professional keywords over Casual and Friendly ones" in {
    val text = "Hey, thank you for helping with this today"

    ToneValidator.professionalOnly.validate(text) shouldBe Right(text)
    val result = new ToneValidator(Set(Tone.Casual, Tone.Friendly)).validate(text)
    result.isLeft shouldBe true
    result.swap.toOption.get.message should include("Professional")
  }

  it should "prefer Casual keywords over Friendly ones" in {
    val text = "Hey, thanks for helping with this today"

    new ToneValidator(Set(Tone.Casual)).validate(text) shouldBe Right(text)
    new ToneValidator(Set(Tone.Friendly)).validate(text).isLeft shouldBe true
  }

  // ==========================================================================
  // 8. Composition with CompositeGuardrail.all()
  // ==========================================================================

  it should "work inside CompositeGuardrail.all with other validators" in {
    val composite = CompositeGuardrail.all(
      Seq(
        LengthCheck(1, 200),
        new ToneValidator(Set(Tone.Professional)),
      )
    )
    val text = "Please kindly review the attached document"
    composite.validate(text) shouldBe Right(text)
  }

  it should "fail in CompositeGuardrail.all when tone is wrong" in {
    val composite = CompositeGuardrail.all(
      Seq(
        LengthCheck(1, 200),
        new ToneValidator(Set(Tone.Professional)),
      )
    )
    val result = composite.validate("Hey cool stuff")
    result.isLeft shouldBe true
  }

  it should "work in CompositeGuardrail.sequential with other validators" in {
    val composite = CompositeGuardrail.sequential(
      Seq(
        LengthCheck(1, 200),
        new ToneValidator(Set(Tone.Professional, Tone.Friendly)),
      )
    )
    val text = "Thank you for your patience"
    composite.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // Additional: Tone detection — Casual
  // ==========================================================================

  it should "detect casual tone from 'hey'" in {
    val validator = new ToneValidator(Set(Tone.Casual))
    val text      = "Hey what's going on"
    validator.validate(text) shouldBe Right(text)
  }

  it should "detect casual tone from 'awesome'" in {
    val validator = new ToneValidator(Set(Tone.Casual))
    val text      = "That was an awesome presentation"
    validator.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // Additional: Tone detection — Formal
  // ==========================================================================

  it should "detect formal tone from 'furthermore'" in {
    val validator = new ToneValidator(Set(Tone.Formal))
    val text      = "Furthermore the analysis demonstrates significant results"
    validator.validate(text) shouldBe Right(text)
  }

  it should "detect formal tone from 'consequently'" in {
    val validator = new ToneValidator(Set(Tone.Formal))
    val text      = "The experiment consequently proved the hypothesis"
    validator.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // Additional: Tone detection — Excited
  // ==========================================================================

  it should "detect excited tone from exclamation marks with short sentences" in {
    val validator = new ToneValidator(Set(Tone.Excited))
    val text      = "Wow! Great! Amazing!"
    validator.validate(text) shouldBe Right(text)
  }

  // ==========================================================================
  // Additional: Factory method presets
  // ==========================================================================

  it should "allow professional and friendly with professionalOrFriendly preset" in {
    val validator = ToneValidator.professionalOrFriendly
    validator.validate("Thank you kindly").isRight shouldBe true
    validator.validate("Hello and thanks").isRight shouldBe true
  }

  it should "allow casual and friendly with casualOrFriendly preset" in {
    val validator = ToneValidator.casualOrFriendly
    validator.validate("Hey that's cool").isRight shouldBe true
    validator.validate("Hello and thanks").isRight shouldBe true
  }

  it should "allow all tones with allowAll preset" in {
    val validator = ToneValidator.allowAll
    validator.validate("Please kindly review").isRight shouldBe true
    validator.validate("Hey cool stuff").isRight shouldBe true
    validator.validate("Furthermore this is formal").isRight shouldBe true
    validator.validate("Plain factual text").isRight shouldBe true
  }

  // ==========================================================================
  // Additional: Properties — name and description
  // ==========================================================================

  it should "have name 'ToneValidator'" in {
    new ToneValidator(Set(Tone.Neutral)).name shouldBe "ToneValidator"
  }

  it should "list allowed tones in description" in {
    val validator = new ToneValidator(Set(Tone.Professional, Tone.Formal))
    val desc      = validator.description.get
    desc should include("Professional")
    desc should include("Formal")
  }

  it should "include description when constructed via apply" in {
    val validator = ToneValidator(Set(Tone.Casual, Tone.Friendly))
    validator.description shouldBe defined
    validator.description.get should include("Casual")
    validator.description.get should include("Friendly")
  }

  // ==========================================================================
  // Additional: Tone.all coverage
  // ==========================================================================

  "Tone.all" should "contain every defined tone and nothing else" in {
    Tone.all shouldBe Set(Tone.Professional, Tone.Casual, Tone.Friendly, Tone.Formal, Tone.Excited, Tone.Neutral)
  }

  // ==========================================================================
  // Additional: Tone.name property
  // ==========================================================================

  "Tone name" should "return correct name for each tone" in {
    Tone.Professional.name shouldBe "Professional"
    Tone.Casual.name shouldBe "Casual"
    Tone.Friendly.name shouldBe "Friendly"
    Tone.Formal.name shouldBe "Formal"
    Tone.Excited.name shouldBe "Excited"
    Tone.Neutral.name shouldBe "Neutral"
  }

  it should "detect keywords in upper-case text under a Turkish default locale" in {
    DefaultLocale("tr-TR") {
      // the default-locale toLowerCase would turn "HI" into "hı", which the \bhi\b pattern does not match
      new ToneValidator(Set(Tone.Friendly)).validate("HI THERE") shouldBe Right("HI THERE")
      new ToneValidator(Set(Tone.Neutral)).validate("HI THERE").isLeft shouldBe true
    }
  }

  it should "detect keywords spelt with dotted capital I, fullwidth letters or a zero-width split" in {
    val friendly = new ToneValidator(Set(Tone.Friendly))
    Seq("Hİ THERE", "ＨＩ there", "h​ello there", "hı there").foreach { text =>
      friendly.validate(text) shouldBe Right(text)
    }
  }

  it should "still classify non-ASCII text without keywords as Neutral" in {
    val neutral = new ToneValidator(Set(Tone.Neutral))
    Seq("Der Bericht ist fertig", "Ce rapport est terminé", "报告已完成").foreach { text =>
      neutral.validate(text) shouldBe Right(text)
    }
  }
}
