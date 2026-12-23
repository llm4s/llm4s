package org.llm4s.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[CodePointBoundary]] is the one cut every module calls (#4056), so the cases its copies were tested with are here:
 * knowledgegraph's `TextCut` (#3909) and `HistoryCompressor.clip` (#4051). The property tests over generated text stay
 * with the chunkers, in rag's `SurrogatePairChunkingSpec`.
 */
class CodePointBoundarySpec extends AnyFlatSpec with Matchers:

  private val Emoji = "\uD83D\uDE00" // U+1F600: one code point, two UTF-16 units

  "CodePointBoundary.take" should "return text that fits whole" in {
    CodePointBoundary.take("abc", 3) shouldBe "abc"
    CodePointBoundary.take("short", 50) shouldBe "short"
    CodePointBoundary.take("ab" + Emoji, 4) shouldBe "ab" + Emoji
    CodePointBoundary.take("", 0) shouldBe ""
  }

  it should "cut text with no surrogates exactly at n" in {
    CodePointBoundary.take("abcdef", 4) shouldBe "abcd"
    CodePointBoundary.take("x" * 60, 50) shouldBe "x" * 50
  }

  it should "drop a pair whole when n falls inside it" in {
    CodePointBoundary.take("ab" + Emoji + "cd", 3) shouldBe "ab"

    val text = ("x" * 49) + Emoji + "tail" // the emoji's high half is char 49: a cut at 50 would split it
    CodePointBoundary.take(text, 50) shouldBe "x" * 49
  }

  it should "keep the pairs it reaches when n is just before or just after one" in {
    CodePointBoundary.take("ab" + Emoji + "cd", 2) shouldBe "ab"
    CodePointBoundary.take("ab" + Emoji + "cd", 4) shouldBe "ab" + Emoji

    val text = ("x" * 49) + Emoji + "tail"
    CodePointBoundary.take(text, 49) shouldBe "x" * 49
    CodePointBoundary.take(text, 51) shouldBe ("x" * 49) + Emoji
  }

  it should "be empty for an n of 0 or below, and for an n of 1 on a pair" in {
    CodePointBoundary.take("abc", 0) shouldBe ""
    CodePointBoundary.take("abc", -5) shouldBe ""
    CodePointBoundary.take(Emoji + "a", 1) shouldBe ""
  }

  it should "not end on a high surrogate that has no low half after it" in {
    // text that is already invalid: the unit at the limit is half a pair with nothing to pair with, so it is left out
    CodePointBoundary.take("ab\uD83Dcd", 3) shouldBe "ab"
  }

  it should "not repair text that is already malformed" in {
    // a surrogate with no other half is kept like any other unit, apart from the case above
    CodePointBoundary.take("ab\uD83D", 3) shouldBe "ab\uD83D"   // the text fits: returned as it is
    CodePointBoundary.take("a\uD83Dbcd", 3) shouldBe "a\uD83Db" // a high half before the cut
    CodePointBoundary.take("a\uDE00bcd", 2) shouldBe "a\uDE00"  // a low half as the last unit kept

    // the Long overload follows the same rule
    CodePointBoundary.take("ab\uD83Dcd", 3L) shouldBe "ab"
    CodePointBoundary.take("ab\uD83D", 10L) shouldBe "ab\uD83D"
  }

  it should "take a Long limit as it takes an Int one" in {
    CodePointBoundary.take("ab" + Emoji + "cd", 3L) shouldBe "ab"
    CodePointBoundary.take("ab" + Emoji + "cd", 4L) shouldBe "ab" + Emoji
    CodePointBoundary.take("abc", 10L) shouldBe "abc"
    CodePointBoundary.take("abc", Long.MaxValue) shouldBe "abc"
    CodePointBoundary.take("abc", 0L) shouldBe ""
    CodePointBoundary.take("abc", Long.MinValue) shouldBe ""
    // as an Int this limit would be 1: a negative Long is no room at all, whatever its low 32 bits are
    CodePointBoundary.take("abc", -4294967295L) shouldBe ""
  }

  "CodePointBoundary.floor and ceil" should "move only an index that sits between the two halves of a pair" in {
    val text = "ab" + Emoji + "cd" // the pair is chars 2 and 3

    CodePointBoundary.splitsPair(text, 3) shouldBe true
    CodePointBoundary.floor(text, 3) shouldBe 2
    CodePointBoundary.ceil(text, 3) shouldBe 4

    (0 to text.length).filterNot(_ == 3).foreach { i =>
      withClue(s"index $i: ") {
        CodePointBoundary.splitsPair(text, i) shouldBe false
        CodePointBoundary.floor(text, i) shouldBe i
        CodePointBoundary.ceil(text, i) shouldBe i
      }
    }
  }

  it should "leave an index outside the text, or beside a surrogate with no other half, where it is" in {
    CodePointBoundary.floor("abc", -1) shouldBe -1
    CodePointBoundary.ceil("abc", 7) shouldBe 7

    CodePointBoundary.splitsPair("a\uD83Db", 2) shouldBe false // a high half with no low half after it
    CodePointBoundary.splitsPair("a\uDE00b", 1) shouldBe false // a low half with no high half before it
    CodePointBoundary.floor("a\uD83Db", 2) shouldBe 2
    CodePointBoundary.ceil("a\uDE00b", 1) shouldBe 1
  }
