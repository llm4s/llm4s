package org.llm4s.agent.graph.toolloop

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets

class OutputFormatTruncationSpec extends AnyFlatSpec with Matchers {

  private val emoji = "\uD83D\uDE00"

  private def roundTrips(s: String): Boolean =
    new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8) == s

  "OutputFormat.echoed" should "return a short answer unchanged" in {
    OutputFormat.echoed("short") shouldBe "short"
  }

  it should "cut a long answer to the limit" in {
    OutputFormat.echoed("a" * (OutputFormat.MaxEchoedAnswerChars + 10)) shouldBe "a" * OutputFormat.MaxEchoedAnswerChars
  }

  it should "not split an emoji that straddles the limit" in {
    val answer = "a" * (OutputFormat.MaxEchoedAnswerChars - 1) + emoji + "tail"
    val echoed = OutputFormat.echoed(answer)

    roundTrips(echoed) shouldBe true
    echoed shouldBe "a" * (OutputFormat.MaxEchoedAnswerChars - 1)
  }

  "OutputFormat.truncate" should "not split an emoji that straddles the limit" in {
    val cutAt   = OutputFormat.MaxErrorChars - 3
    val problem = "a" * (cutAt - 1) + emoji + "tail"
    val result  = OutputFormat.truncate(problem)

    roundTrips(result) shouldBe true
    result shouldBe "a" * (cutAt - 1) + "..."
  }

  it should "leave a short problem unchanged" in {
    OutputFormat.truncate("bad") shouldBe "bad"
  }
}
