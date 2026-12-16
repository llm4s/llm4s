package org.llm4s.knowledgegraph

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** [[TextCut.prefix]] never leaves half a surrogate pair (#3909). */
class TextCutSpec extends AnyFunSuite with Matchers {

  private val Emoji = "\uD83D\uDE00" // U+1F600: one code point, two UTF-16 units

  test("text that fits is returned whole") {
    TextCut.prefix("abc", 3) shouldBe "abc"
    TextCut.prefix("ab" + Emoji, 4) shouldBe "ab" + Emoji
    TextCut.prefix("", 0) shouldBe ""
  }

  test("text with no surrogates is cut at max") {
    TextCut.prefix("abcdef", 4) shouldBe "abcd"
  }

  test("a cut inside a pair drops the pair whole") {
    TextCut.prefix("ab" + Emoji + "cd", 3) shouldBe "ab"
  }

  test("a cut just before or just after a pair keeps the pairs it reaches") {
    TextCut.prefix("ab" + Emoji + "cd", 2) shouldBe "ab"
    TextCut.prefix("ab" + Emoji + "cd", 4) shouldBe "ab" + Emoji
  }

  test("a max of 0 or below is empty, and a max of 1 on a pair is empty too") {
    TextCut.prefix("abc", 0) shouldBe ""
    TextCut.prefix("abc", -5) shouldBe ""
    TextCut.prefix(Emoji + "a", 1) shouldBe ""
  }
}
