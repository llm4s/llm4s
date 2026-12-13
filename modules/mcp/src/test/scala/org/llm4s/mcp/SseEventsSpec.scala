package org.llm4s.mcp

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
        "http://h/mcp"
      )
    )(test)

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
