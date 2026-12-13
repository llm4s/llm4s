package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.ThreadId
import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets

/**
 * [[Submission]]'s priority and bounds (#3095, #3370): their defaults and setters, what [[Submission.sameAs]] ignores,
 * [[Submission.inputBytes]] and the rules `apply` and `of` enforce.
 */
class SubmissionSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val agent    = AgentId.of("assistant").value
  private val thread   = ThreadId("queued")
  private val input    = QueuedInput.query("hi")
  private val retryKey = SubmissionKey.of("k").value

  private def jsonBytes(input: QueuedInput): Long =
    ujson.write(QueuedInput.toJson(input)).getBytes(StandardCharsets.UTF_8).length.toLong

  "Submission" should "default to the default priority and the run queue's default bounds" in {
    val submission = Submission(thread, agent, input)
    submission.priority shouldBe Submission.DefaultPriority
    submission.maxOpenPerThread shouldBe RunQueueSettings.DefaultMaxOpenPerThread
    submission.maxInputBytes shouldBe RunQueueSettings.DefaultMaxInputBytes
  }

  it should "change only its own field through withPriority, withMaxOpenPerThread and withMaxInputBytes" in {
    val submission = Submission(thread, agent, input)
    submission.withPriority(-3) shouldBe Submission(thread, agent, input, priority = -3)
    submission.withMaxOpenPerThread(2) shouldBe Submission(thread, agent, input, maxOpenPerThread = 2)
    submission.withMaxInputBytes(64L) shouldBe Submission(thread, agent, input, maxInputBytes = 64L)
  }

  it should "be sameAs a retry with another priority or other bounds, but not one for another thread or key" in {
    val submission = Submission(thread, agent, input, submissionKey = Some(retryKey))
    Seq(
      submission.withPriority(7),
      submission.withMaxOpenPerThread(2),
      submission.withMaxInputBytes(64L),
      submission.withPriority(7).withMaxOpenPerThread(2).withMaxInputBytes(64L)
    ).foreach(retry => submission.sameAs(retry) shouldBe true)

    submission.sameAs(submission.withThreadId(ThreadId("other"))) shouldBe false
    submission.sameAs(submission.withSubmissionKey(SubmissionKey.of("other").value)) shouldBe false
    submission.sameAs(submission.withSubmissionKey(None)) shouldBe false
  }

  it should "measure its input as the UTF-8 length of the input's stored JSON" in {
    Submission(thread, agent, input).inputBytes shouldBe jsonBytes(input)

    val ascii    = Submission(thread, agent, QueuedInput.query("hello"))
    val nonAscii = Submission(thread, agent, QueuedInput.query("héllo"))
    nonAscii.inputBytes shouldBe jsonBytes(QueuedInput.query("héllo"))
    nonAscii.inputBytes should be > ascii.inputBytes
  }

  it should "refuse no room per thread, no input bytes and an unreadable input" in {
    Submission.of(thread, agent, input, maxOpenPerThread = 0).left.value shouldBe a[ValidationError]
    Submission.of(thread, agent, input, maxInputBytes = 0L).left.value shouldBe a[ValidationError]
    Submission.of(thread, agent, QueuedInput.Unreadable("x")).left.value shouldBe a[ValidationError]
    Submission.of(thread, agent, input, maxOpenPerThread = 1, maxInputBytes = 1L).value.maxInputBytes shouldBe 1L

    an[IllegalArgumentException] should be thrownBy Submission(thread, agent, input, maxOpenPerThread = 0)
    an[IllegalArgumentException] should be thrownBy Submission(thread, agent, QueuedInput.Unreadable("x"))
    an[IllegalArgumentException] should be thrownBy Submission(thread, agent, input).withMaxInputBytes(0L)
  }
}
