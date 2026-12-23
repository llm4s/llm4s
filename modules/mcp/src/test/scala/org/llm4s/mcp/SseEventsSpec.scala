package org.llm4s.mcp

import org.llm4s.error.{ CancelledError, LLMError, UnknownError }
import org.scalatest.EitherValues
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration._
import scala.util.Using

class SseEventsSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private def withBody[A](text: String)(test: BoundedResponseBody => A): A =
    Using.resource(
      new BoundedResponseBody(
        new ByteArrayInputStream(text.getBytes(UTF_8)),
        Deadline.now + 5.seconds,
        5.seconds,
        "http://h/mcp",
        "GET",
        "mcp.sse"
      )
    )(test)

  /** An SSE event stream's body, read with the GET that opened it (#4083). */
  private def eventStream(stream: java.io.InputStream, deadline: Deadline, max: Int = 100) =
    new BoundedResponseBody(stream, deadline, 5.seconds, "http://h/sse", "GET", "mcp.sse", max)

  "An SSE event stream's body" should "name its GET when an event passes the bound (#4083)" in {
    val body =
      eventStream(new ByteArrayInputStream(("data: " + "x" * 200 + "\n\n").getBytes(UTF_8)), Deadline.now + 5.seconds)
    Using.resource(body)(_.readLine().left.value.message should startWith("GET http://h/sse: reply exceeds 100"))
  }

  it should "name its GET and its transport when the deadline passes mid-read (#4083)" in {
    // Blocks until it is closed, then fails, as a socket does: the deadline's timer closes it.
    val stalled = new java.io.InputStream {
      private val shut           = new java.util.concurrent.CountDownLatch(1)
      override def read(): Int   = { shut.await(); throw new java.io.IOException("Stream closed") }
      override def close(): Unit = shut.countDown()
    }
    val error = Using.resource(eventStream(stalled, Deadline.now + 200.millis))(_.readLine().left.value)
    error match {
      case timeout: org.llm4s.error.TimeoutError =>
        timeout.message should startWith("GET http://h/sse: response timed out")
        timeout.operation shouldBe "mcp.sse"
      case other => fail(s"expected a TimeoutError, got $other")
    }
  }

  it should "name its GET when the stream fails mid-read (#4083)" in {
    val failing = new java.io.InputStream {
      override def read(): Int = throw new java.io.IOException("connection reset")
    }
    val error = Using.resource(eventStream(failing, Deadline.now + 5.seconds))(_.readLine().left.value)
    error.message should startWith("GET http://h/sse: I/O error: connection reset")
  }

  /** The error of a read that throws `failure`, and whether the interrupt flag was left set (now cleared). */
  private def failedRead(failure: Exception): (LLMError, Boolean) = {
    val failing = new java.io.InputStream {
      override def read(): Int = throw failure
    }
    val error = Using.resource(eventStream(failing, Deadline.now + 5.seconds))(_.readLine().left.value)
    (error, Thread.interrupted())
  }

  it should "report an interrupted read as a cancelled GET and restore the interrupt flag (#4083)" in {
    val (error, interrupted) = failedRead(new InterruptedException("stop"))
    error shouldBe a[CancelledError]
    error.message shouldBe "http.GET was cancelled"
    interrupted shouldBe true
  }

  it should "report a failure caused by an interruption as a cancelled GET (#4083)" in {
    val (error, interrupted) = failedRead(new java.io.IOException("closed", new InterruptedException("stop")))
    error shouldBe a[CancelledError]
    error.message shouldBe "http.GET was cancelled"
    interrupted shouldBe false // the flag belongs to the thread that was interrupted
  }

  it should "keep a failure that is not I/O as an unknown error, not a failed request" in {
    val cause = new IllegalStateException("decoder broke")
    failedRead(cause)._1 shouldBe UnknownError("decoder broke", cause)
  }

  "SseEvents" should "remove at most one space after a data field's colon" in withBody(
    "data: x\n\ndata:x\n\ndata:  two-leading-spaces\n\n"
  ) { body =>
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "x"))
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "x"))
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, " two-leading-spaces"))
  }

  it should "join multiple data lines with a newline" in withBody("data: first\ndata:second\n\n") { body =>
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "first\nsecond"))
  }

  it should "ignore comments, id and retry lines, and skip an id-only event" in withBody(
    ": comment\nid: 7\nretry: 1000\ndata: first\n\nid: only\n\n: another comment\ndata: second\n\n"
  ) { body =>
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "first"))
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "second"))
  }

  it should "distinguish custom event types from message events" in withBody(
    "event: custom\ndata: custom data\n\ndata: default data\n\nevent: message\ndata: message data\n\n"
  ) { body =>
    val custom = SseEvents.next(body).value.value
    custom shouldBe SseEvents.Event(Some("custom"), "custom data")
    custom.isMessage shouldBe false

    val default = SseEvents.next(body).value.value
    default shouldBe SseEvents.Event(None, "default data")
    default.isMessage shouldBe true

    val message = SseEvents.next(body).value.value
    message shouldBe SseEvents.Event(Some("message"), "message data")
    message.isMessage shouldBe true
  }

  it should "return an unterminated final event at EOF, then no event" in withBody("data: last") { body =>
    SseEvents.next(body).value shouldBe Some(SseEvents.Event(None, "last"))
    SseEvents.next(body).value shouldBe None
  }

  it should "report unknown fields without reporting data lines" in withBody(
    "unknown: first\ndata: payload\nother\n\n"
  ) { body =>
    val ignored = List.newBuilder[String]

    SseEvents.next(body, ignored += _).value shouldBe Some(SseEvents.Event(None, "payload"))
    ignored.result() shouldBe List("unknown: first", "other")
  }

  it should "reject joined data over maxChars even when each data line fits" in withBody(
    "data: ab\ndata: cd\n\n"
  )(body => SseEvents.next(body, maxChars = 4).isLeft shouldBe true)
}
