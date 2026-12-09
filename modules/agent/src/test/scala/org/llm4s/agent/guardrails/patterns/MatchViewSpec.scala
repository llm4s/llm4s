package org.llm4s.agent.guardrails.patterns

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MatchViewSpec extends AnyFlatSpec with Matchers {

  private val Digits = "\\d+".r

  private def digitSpans(text: String): Iterator[(Int, Int)] =
    Digits.findAllMatchIn(text).map(m => (m.start, m.end))

  "MatchView" should "use pure ASCII text and indices unchanged" in {
    val original = "ascii-123"
    val view     = MatchView(original)

    view.isOriginal shouldBe true
    view.text shouldBe original
    (0 to original.length).foreach(i => view.start(i) shouldBe i)
    (0 to original.length).foreach { begin =>
      (begin to original.length).foreach(end => view.end(begin, end) shouldBe end)
    }
  }

  it should "map indices around a removed zero-width space" in {
    val view = MatchView("a\u200Bb")

    view.text shouldBe "ab"
    view.start(1) shouldBe 2
    view.end(0, 1) shouldBe 1
    view.end(0, 2) shouldBe 3
  }

  it should "normalise fullwidth digits and an en dash without changing their positions" in {
    val original = "\uFF11\uFF12\uFF13\u2013\uFF14\uFF15"
    val view     = MatchView(original)

    view.text shouldBe "123-45"
    view.isOriginal shouldBe false
    view.text.indices.foreach { i =>
      withClue(s"copy index $i: ") {
        view.start(i) shouldBe i
        view.end(i, i + 1) shouldBe i + 1
      }
    }
  }

  it should "drop a combining accent and include it only when it is inside a match" in {
    val view = MatchView("e\u0301x")

    view.text shouldBe "ex"
    view.start(1) shouldBe 2
    view.end(0, 1) shouldBe 1
    view.end(0, 2) shouldBe 3
  }

  it should "map every character of an NFKC expansion to its original character" in {
    val view = MatchView("\uFB01x")

    view.text shouldBe "fix"
    Seq(0, 1).foreach { i =>
      withClue(s"copy index $i: ") {
        view.start(i) shouldBe 0
        view.end(i, i + 1) shouldBe 1
      }
    }
    view.start(2) shouldBe 1
    view.end(0, 2) shouldBe 1
  }

  it should "map the copy's end and empty matches to the correct original indices" in {
    val original = "\uFB01a\u200Bb"
    val view     = MatchView(original)

    view.text shouldBe "fiab"
    view.start(view.text.length) shouldBe original.length
    (0 to view.text.length).foreach(i => view.end(i, i) shouldBe view.start(i))
  }

  it should "preserve UTF-16 boundaries when NFKC contracts a surrogate pair" in {
    val original = "a\uD835\uDFD7b"
    val view     = MatchView(original)

    view.text shouldBe "a9b"
    view.start(1) shouldBe 1
    view.end(1, 2) shouldBe 3
    view.start(2) shouldBe 3
    view.start(view.text.length) shouldBe original.length
    original.substring(view.start(1), view.end(1, 2)) shouldBe "\uD835\uDFD7"
  }

  it should "leave dropped characters before and after a match outside its span" in {
    val view = MatchView("\u200Ba\u200B")

    view.text shouldBe "a"
    view.start(0) shouldBe 1
    view.end(0, 0) shouldBe 1
    view.end(0, 1) shouldBe 2
    view.start(view.text.length) shouldBe 3
    view.end(1, 1) shouldBe 3
  }

  "MatchView.spans" should "map a match found only in the normalised copy to the original" in {
    MatchView.spans("a\u200Bb") {
      case "ab" => Iterator.single((0, 2))
      case _    => Iterator.empty
    } shouldBe Vector((0, 3))
  }

  it should "report a span found in both the original and the copy once" in {
    val original = "12\u200B"

    MatchView.spans(original)(digitSpans) shouldBe Vector((0, 2))
  }

  it should "merge overlapping spans" in {
    MatchView.spans("abcd")(_ => Iterator((2, 4), (0, 3))) shouldBe Vector((0, 4))
  }

  it should "keep adjacent spans separate" in {
    MatchView.spans("abcd")(_ => Iterator((0, 2), (2, 4))) shouldBe Vector((0, 2), (2, 4))
  }

  it should "sort disjoint spans by start" in {
    MatchView.spans("abcdef")(_ => Iterator((4, 5), (0, 1), (2, 3))) shouldBe
      Vector((0, 1), (2, 3), (4, 5))
  }
}
