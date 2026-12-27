package org.llm4s.testkit

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The one-line previews a ScriptedLLMClient's mismatch messages quote (#4359). */
class ScriptedLLMClientPreviewSpec extends AnyFlatSpec with Matchers {

  // ScriptedLLMClient.PreviewLength, which is private
  private val PreviewLength = 80

  "ScriptedLLMClient.preview" should "be one line whatever the line breaks" in {
    ScriptedLLMClient.preview("one\r\ntwo\rthree\nfour") shouldBe "one two three four"
  }

  it should "never cut an emoji in half when it is shortened" in {
    val text    = "a" * (PreviewLength - 4) + "\uD83D\uDE00" + "b" * 50
    val preview = ScriptedLLMClient.preview(text)
    preview shouldBe "a" * (PreviewLength - 4) + "..."
    preview.exists(Character.isSurrogate) shouldBe false
  }
}
