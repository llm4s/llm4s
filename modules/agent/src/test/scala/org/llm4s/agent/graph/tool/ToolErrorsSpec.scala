package org.llm4s.agent.graph.tool

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets

class ToolErrorsSpec extends AnyFlatSpec with Matchers {
  import AgentToolFixtures._

  private val marker = " ... (truncated)"

  /** The bytes of `{"error":"<marker>"}`, the smallest message a cut can leave. */
  private val markerOnly = """{"error":" ... (truncated)"}""".getBytes(StandardCharsets.UTF_8).length

  private val plain: AgentTool[Search] =
    AgentTool(AgentToolSpec[Search]("plain", "Searches", searchSchema))((_, _) =>
      ToolOutcome.success(ToolContent.Json(ujson.Null))
    )

  final private class LimitedTool(val maxErrorBytes: Int) extends AgentTool[Search] with BoundedErrors {
    val spec: AgentToolSpec[Search]                              = plain.spec
    def execute(args: Search, context: ToolContext): ToolOutcome = plain.execute(args, context)
  }

  private val longText = "x" * 500

  "wrapped" should "count the UTF-8 bytes of the stored {\"error\": text} message" in {
    ToolErrors.wrapped("abc") shouldBe """{"error":"abc"}""".getBytes(StandardCharsets.UTF_8).length
    ToolErrors.wrapped("") shouldBe 12
  }

  it should "count a JSON escape, not the character it stands for" in {
    ToolErrors.wrapped("a\"b") shouldBe ToolErrors.wrapped("abb") + 1
    ToolErrors.wrapped("a\nb") shouldBe ToolErrors.wrapped("abb") + 1
    ToolErrors.wrapped("a\\b") shouldBe ToolErrors.wrapped("abb") + 1
  }

  it should "count a multi-byte character by its UTF-8 bytes" in {
    ToolErrors.wrapped("é") shouldBe ToolErrors.wrapped("e") + 1
    ToolErrors.wrapped("😀") shouldBe ToolErrors.wrapped("e") + 3
  }

  "bounded" should "return text that fits unchanged" in {
    val text = "a short error"
    ToolErrors.bounded(text, ToolErrors.wrapped(text)) shouldBe text
    ToolErrors.bounded(text, 10000) shouldBe text
    ToolErrors.bounded(text, ToolErrors.wrapped(text) - 1) should not be text
  }

  it should "cut long ASCII text to the longest prefix whose marked message fits, for every max" in {
    (0 to 200).foreach { max =>
      val result = ToolErrors.bounded(longText, max)
      if (max < markerOnly) result shouldBe ""
      else {
        result shouldBe longText.take(max - markerOnly) + marker
        ToolErrors.wrapped(result) should be <= max
        ToolErrors.wrapped(longText.take(max - markerOnly + 1) + marker) should be > max
      }
    }
  }

  it should "cut two-byte text on a whole character" in {
    val text = "é" * 200
    (markerOnly to 200).foreach { max =>
      val result = ToolErrors.bounded(text, max)
      result shouldBe "é" * ((max - markerOnly) / 2) + marker
      ToolErrors.wrapped(result) should be <= max
    }
  }

  it should "never split a surrogate pair" in {
    val emoji = "😀"
    val text  = emoji * 100
    (0 to 200).foreach { max =>
      val result = ToolErrors.bounded(text, max)
      if (max < markerOnly) result shouldBe ""
      else {
        result should endWith(marker)
        val kept = result.stripSuffix(marker)
        if (kept.nonEmpty) Character.isHighSurrogate(kept.last) shouldBe false
        kept shouldBe emoji * (kept.length / 2)
        ToolErrors.wrapped(result) should be <= max
        ToolErrors.wrapped(kept + emoji + marker) should be > max
      }
    }
  }

  it should "be empty when not even the marker fits, and the marker alone when nothing more does" in {
    ToolErrors.bounded(longText, markerOnly - 1) shouldBe ""
    ToolErrors.bounded(longText, 0) shouldBe ""
    ToolErrors.bounded(longText, markerOnly) shouldBe marker
  }

  "storedText" should "store a non-blank JSON string as the bare string" in {
    ToolErrors.storedText(ujson.Str("hi")) shouldBe "hi"
    ToolErrors.storedText(ujson.Str("say \"hi\"")) shouldBe "say \"hi\""
  }

  it should "store a blank JSON string in its quoted form" in {
    ToolErrors.storedText(ujson.Str("  ")) shouldBe "\"  \""
    ToolErrors.storedText(ujson.Str("")) shouldBe "\"\""
  }

  it should "render any other JSON value" in {
    ToolErrors.storedText(ujson.Num(1)) shouldBe "1"
    ToolErrors.storedText(ujson.Null) shouldBe "null"
    ToolErrors.storedText(ujson.True) shouldBe "true"
    ToolErrors.storedText(ujson.Obj("a" -> ujson.Arr(1, "b"))) shouldBe """{"a":[1,"b"]}"""
  }

  "recorded" should "leave content unchanged when there is no tool" in {
    ToolErrors.recorded(None, longText, isError = true) shouldBe longText
  }

  it should "leave an error of a tool without BoundedErrors unchanged" in {
    ToolErrors.recorded(Some(plain), longText, isError = true) shouldBe longText
  }

  it should "leave a success of a BoundedErrors tool unchanged" in {
    ToolErrors.recorded(Some(new LimitedTool(64)), longText, isError = false) shouldBe longText
  }

  it should "cut an error of a BoundedErrors tool to its bound" in {
    val result = ToolErrors.recorded(Some(new LimitedTool(64)), longText, isError = true)
    result shouldBe ToolErrors.bounded(longText, 64)
    result should endWith(marker)
    ToolErrors.wrapped(result) should be <= 64
    ToolErrors.recorded(Some(new LimitedTool(64)), "short", isError = true) shouldBe "short"
  }
}
