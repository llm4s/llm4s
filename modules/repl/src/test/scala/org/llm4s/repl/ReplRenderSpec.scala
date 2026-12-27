package org.llm4s.repl

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The one-line previews the REPL prints for tool calls and results (#4359). */
class ReplRenderSpec extends AnyFlatSpec with Matchers {

  "A tool result's preview" should "be one line whatever the line breaks, so a carriage return never reaches the terminal" in {
    Render.toolResult("one\r\ntwo\rthree\nfour") shouldBe "<- one two three four"
    Render.toolFailure("failed\r\non Windows") shouldBe "<- error: failed on Windows"
  }

  it should "never cut an emoji in half when it is shortened" in {
    val text    = "a" * (Render.PreviewLength - 4) + "\uD83D\uDE00" + "b" * 50
    val preview = Render.toolResult(text)
    preview shouldBe "<- " + "a" * (Render.PreviewLength - 4) + "..."
    preview.exists(Character.isSurrogate) shouldBe false
  }

  it should "leave a short result as it is" in {
    Render.toolResult("ok \uD83D\uDE00") shouldBe "<- ok \uD83D\uDE00"
  }
}
