package org.llm4s.agent.service

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Try

/** The run queue ids' JSON readers refuse what their `of` refuses (#4073). */
class QueueIdsSpec extends AnyFlatSpec with Matchers with EitherValues {

  /**
   * Every message in the failure's cause chain: upickle reports the path (`$`) and keeps the reader's `Abort` as the
   * cause.
   */
  private def refusal[A: upickle.default.Reader](json: String): String =
    Iterator
      .iterate(Try(upickle.default.read[A](json)).toEither.left.value)(_.getCause)
      .takeWhile(_ != null)
      .map(_.getMessage)
      .mkString(" | ")

  "EntryId's reader" should "read a positive number, and write it back unchanged" in {
    upickle.default.read[EntryId]("1") shouldBe EntryId.of(1).value
    upickle.default.read[EntryId](Long.MaxValue.toString) shouldBe EntryId.of(Long.MaxValue).value
    upickle.default.write(upickle.default.read[EntryId]("42")) shouldBe "42"
  }

  it should "refuse 0 and a negative number, naming the field" in {
    Seq("0", "-1", Long.MinValue.toString).foreach { json =>
      withClue(s"$json: ")(refusal[EntryId](json) should (include("entryId").and(include("positive"))))
    }
  }

  "SubmissionKey's reader" should "read a key of 1 to MaxLength characters, and write it back unchanged" in {
    val longest = "k" * SubmissionKey.MaxLength
    upickle.default.read[SubmissionKey]("\"k\"") shouldBe SubmissionKey.of("k").value
    upickle.default.read[SubmissionKey](s"\"$longest\"") shouldBe SubmissionKey.of(longest).value
    upickle.default.write(upickle.default.read[SubmissionKey]("\"order-7\"")) shouldBe "\"order-7\""
  }

  it should "refuse an empty key and one longer than MaxLength, naming the field" in {
    Seq("\"\"", "\"" + ("k" * (SubmissionKey.MaxLength + 1)) + "\"").foreach { json =>
      withClue(s"${json.length} characters: ") {
        refusal[SubmissionKey](json) should (include("submissionKey").and(include("characters")))
      }
    }
  }
}
