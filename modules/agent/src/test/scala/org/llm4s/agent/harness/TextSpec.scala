package org.llm4s.agent.harness

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.UTF_8

class TextSpec extends AnyFlatSpec with Matchers:

  private val emoji    = "😀" // U+1F600, four bytes in UTF-8
  private val loneHigh = 0xd83d.toChar.toString

  /** What ujson writes for `s` inside a JSON string, quotes excluded. */
  private def ujsonBytes(s: String): Long = ujson.write(ujson.Str(s)).getBytes(UTF_8).length.toLong - 2

  "Text.lines" should "split on \\n with no line after a final \\n" in {
    Text.lines("") shouldBe Vector.empty
    Text.lines("a") shouldBe Vector("a")
    Text.lines("a\n") shouldBe Vector("a")
    Text.lines("a\n\n") shouldBe Vector("a", "")
    Text.lines("a\nb") shouldBe Vector("a", "b")
    Text.lines("\n") shouldBe Vector("")
  }

  it should "drop the \\r of a \\r\\n line ending" in {
    Text.lines("a\r\nb\r\n") shouldBe Vector("a", "b")
    Text.lines("a\r\nb") shouldBe Vector("a", "b")
    Text.lines("a\r\n\r\n") shouldBe Vector("a", "")
  }

  it should "keep a \\r that does not end a line" in {
    Text.lines("a\rb\nc") shouldBe Vector("a\rb", "c")
    Text.lines("\ra") shouldBe Vector("\ra")
  }

  "Text.binaryReason" should "accept text, an emoji included" in {
    Text.binaryReason(s"hello $emoji café") shouldBe None
    Text.binaryReason("") shouldBe None
  }

  it should "refuse content holding a NUL" in {
    Text.binaryReason("a\u0000").getOrElse("") should include("NUL")
  }

  it should "refuse a lone surrogate as not valid Unicode" in {
    Text.binaryReason(s"a${loneHigh}b") shouldBe Some("content is not valid Unicode text")
  }

  "Text.jsonBytes" should "count the bytes ujson writes for a string" in {
    val samples = Seq(
      "",
      "plain",
      "say \"hi\"",
      "back\\slash",
      "\n\r\t\b\f",
      "ctrl \u0001 and \u001f",
      "é",
      "中文",
      emoji,
      s"mixed \"é\" 中 $emoji \b\f\u0002\\"
    )
    samples.foreach(s => withClue(s"for ${ujson.write(ujson.Str(s))}: ")(Text.jsonBytes(s) shouldBe ujsonBytes(s)))
  }

  it should "count each short escape as two bytes and other control characters as six" in {
    Seq('"', '\\', '\n', '\r', '\t', '\b', '\f').foreach { c =>
      withClue(s"code point ${c.toInt}: ")(Text.jsonWidth(c.toInt) shouldBe 2)
    }
    Text.jsonWidth(0x01) shouldBe 6
    Text.jsonWidth(0x1f) shouldBe 6
    Text.jsonWidth(' '.toInt) shouldBe 1
  }

  it should "count a lone surrogate as six bytes, more than ujson writes" in {
    Text.jsonBytes(loneHigh) shouldBe 6
  }

  "Text.jsonBytesUpTo" should "give the full count when it is within max" in {
    Text.jsonBytesUpTo("abc", 10) shouldBe 3
    Text.jsonBytesUpTo("abc", 3) shouldBe 3
  }

  it should "stop counting once past max" in {
    val long  = "x" * 10000
    val count = Text.jsonBytesUpTo(long, 100)
    count should be > 100L
    count should be < Text.jsonBytes(long)
  }

  "Text.jsonBytesOver" should "be false at max and true one byte over" in {
    Text.jsonBytesOver("abc", 3) shouldBe false
    Text.jsonBytesOver("abc", 2) shouldBe true
    Text.jsonBytesOver("a\n", 3) shouldBe false
    Text.jsonBytesOver("a\n", 2) shouldBe true
    Text.jsonBytesOver(emoji, 4) shouldBe false
    Text.jsonBytesOver(emoji, 3) shouldBe true
    Text.jsonBytesOver("", 0) shouldBe false
  }

  "Text.oversized" should "be true when the content is longer than max, even for ASCII" in {
    Text.oversized("abcd", 3) shouldBe true
    Text.oversized("abc", 3) shouldBe false
  }

  it should "be true when multi-byte characters pass max though the length does not" in {
    val accents = "ééé" // 3 characters, 6 bytes
    accents.length shouldBe 3
    Text.oversized(accents, 5) shouldBe true
    Text.oversized(accents, 6) shouldBe false
  }

  "Text.checkPattern" should "accept a pattern of exactly MaxPatternChars characters" in {
    Text.MaxPatternChars shouldBe 1000
    Text.checkPattern("glob", "a" * 1000) shouldBe Right(())
  }

  it should "refuse a longer pattern, giving its length" in {
    Text.checkPattern("grep", "a" * 1001) match
      case Left(refused: BackendRefused) =>
        refused.operation shouldBe "grep"
        refused.reason shouldBe "the pattern is 1001 characters, longer than 1000"
        refused.message should include("1001 characters")
        refused.target should endWith("(1001 characters)")
      case other => fail(s"expected a BackendRefused, got $other")
  }
