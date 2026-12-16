package org.llm4s.tapir

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[Text.truncate]] quotes an endpoint's body or argument back to the model, so it must never cut between the two halves
 * of a surrogate pair (#3910): an unpaired surrogate is not valid Unicode.
 */
class TextSpec extends AnyFlatSpec with Matchers {

  private val Emoji = "\uD83D\uDE00" // U+1F600: one code point, two UTF-16 units

  private def unpaired(s: String): Boolean =
    s.indices.exists { i =>
      val c = s.charAt(i)
      (Character.isHighSurrogate(c) && (i + 1 >= s.length || !Character.isLowSurrogate(s.charAt(i + 1)))) ||
      (Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1))))
    }

  "Text.truncate" should "leave text at or under the limit unchanged" in {
    Text.truncate("short") shouldBe "short"
    val exact = "a" * (Text.Limit - 2) + Emoji
    Text.truncate(exact) shouldBe exact
  }

  it should "drop a surrogate pair the limit falls inside whole, leaving no unpaired surrogate" in {
    val straddling = "a" * (Text.Limit - 1) + Emoji + "tail"
    val cut        = Text.truncate(straddling)
    unpaired(cut) shouldBe false
    cut shouldBe "a" * (Text.Limit - 1) + "... (6 more characters)"
  }

  it should "keep a surrogate pair that ends exactly at the limit" in {
    val ending = "a" * (Text.Limit - 2) + Emoji + "tail"
    Text.truncate(ending) shouldBe "a" * (Text.Limit - 2) + Emoji + "... (4 more characters)"
  }

  it should "count, in its suffix, the characters it cut" in {
    Text.truncate("b" * (Text.Limit + 10)) shouldBe "b" * Text.Limit + "... (10 more characters)"
  }

  it should "never leave an unpaired surrogate, wherever the emoji falls" in {
    (Text.Limit - 3 to Text.Limit + 1).foreach { at =>
      val text = "a" * at + Emoji + "z" * 5
      withClue(s"emoji at $at: ")(unpaired(Text.truncate(text)) shouldBe false)
    }
  }
}
