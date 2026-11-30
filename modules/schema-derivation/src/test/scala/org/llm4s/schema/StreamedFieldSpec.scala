package org.llm4s.schema

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[StreamedField]] (#2921): one string field of a structured answer, read as the answer streams in pieces.
 */
class StreamedFieldSpec extends AnyFlatSpec with Matchers {

  private val answer =
    """{"narration":"You enter a \"dark\" room.\nIt is cold.","exits":["north"],"scene":{"title":"Hall"}}"""

  /** Feeds `text` in pieces of `size` and returns what each feed returned. */
  private def streamed(field: StreamedField, text: String, size: Int): Seq[String] =
    text.grouped(size).map(field.feed).toSeq

  "StreamedField" should "yield the field's text as it arrives, in any piece size, unescaped" in {
    Seq(1, 2, 3, 7, 50, answer.length).foreach { size =>
      withClue(s"pieces of $size: ") {
        val field = StreamedField("narration")
        streamed(field, answer, size).mkString shouldBe "You enter a \"dark\" room.\nIt is cold."
        field.isComplete shouldBe true
      }
    }
  }

  it should "never show half an escape" in {
    val field = StreamedField("narration")
    field.feed("""{"narration":"a\""") shouldBe "a"
    field.feed("""nb"}""") shouldBe "\nb"
    field.isComplete shouldBe true
  }

  it should "yield nothing before the field starts, and nothing for the rest of the answer once it is complete" in {
    val pieces = streamed(StreamedField("narration"), answer, 4)
    pieces.head shouldBe ""
    pieces.last shouldBe ""
  }

  it should "read a nested field, and a field after others" in {
    streamed(StreamedField("scene", "title"), answer, 5).mkString shouldBe "Hall"
  }

  it should "skip a code fence or prose before the JSON" in {
    streamed(StreamedField("narration"), "Here:\n```json\n" + answer + "\n```", 6).mkString shouldBe
      "You enter a \"dark\" room.\nIt is cold."
  }

  it should "read each model call's answer after a reset, as on every ModelCallStarted" in {
    val field = StreamedField("narration")
    // one model call's answer, complete; then the next call (after a tool step, or the next turn), also attempt 1
    streamed(field, """{"narration":"First."}""", 4).mkString shouldBe "First."
    field.feed("more text of the next call") shouldBe "" // without a reset, the old answer is kept
    field.reset()
    streamed(field, """{"narration":"Second."}""", 4).mkString shouldBe "Second."
    field.value shouldBe "Second."
  }

  it should "yield nothing for a field that is not a string, or absent" in {
    streamed(StreamedField("exits"), answer, 3).mkString shouldBe ""
    streamed(StreamedField("missing"), answer, 3).mkString shouldBe ""
  }

  it should "read an answer that is itself a string, with no path" in {
    streamed(StreamedField(), "\"hello there\"", 2).mkString shouldBe "hello there"
  }
}
