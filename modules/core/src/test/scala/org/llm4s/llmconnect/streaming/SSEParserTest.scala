package org.llm4s.llmconnect.streaming

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class SSEParserTest extends AnyFunSuite with Matchers {

  test("parseEvent should parse simple SSE event") {
    val eventString = "data: {\"test\": \"value\"}\n"
    val event       = SSEParser.parseEvent(eventString)

    event.data shouldBe Some("{\"test\": \"value\"}")
    event.event shouldBe None
    event.id shouldBe None
    event.retry shouldBe None
  }

  test("parseEvent should parse event with multiple fields") {
    val eventString = """event: message
                         |data: {"content": "hello"}
                         |id: msg-123
                         |retry: 1000
                         |""".stripMargin

    val event = SSEParser.parseEvent(eventString)

    event.event shouldBe Some("message")
    event.data shouldBe Some("{\"content\": \"hello\"}")
    event.id shouldBe Some("msg-123")
    event.retry shouldBe Some(1000.millis)
  }

  test("parseEvent should handle comments") {
    val eventString = """: This is a comment
                         |data: test data
                         |: Another comment
                         |""".stripMargin

    val event = SSEParser.parseEvent(eventString)

    event.data shouldBe Some("test data")
    event.event shouldBe None
  }

  test("parseEvent should handle multi-line data with newline joins") {
    val eventString = """data: line 1
                         |data: line 2
                         |data: line 3
                         |""".stripMargin

    val event = SSEParser.parseEvent(eventString)

    event.data shouldBe Some("line 1\nline 2\nline 3")
  }

  test("parseEvent should keep an empty first data line as an empty line") {
    SSEParser.parseEvent("data:\ndata: x\n").data shouldBe Some("\nx")
    SSEParser.parseEvent("data:\ndata:\ndata: x\n").data shouldBe Some("\n\nx")
  }

  test("parseEvent should keep an empty data line between two others") {
    SSEParser.parseEvent("data: a\ndata:\ndata: b\n").data shouldBe Some("a\n\nb")
  }

  test("parseEvent should read a lone empty data line as empty data") {
    SSEParser.parseEvent("data:\n").data shouldBe Some("")
  }

  test("parseEvent should keep empty data lines with CRLF line endings") {
    SSEParser.parseEvent("data:\r\ndata: x\r\n").data shouldBe Some("\nx")
    SSEParser.parseEvent("data: a\r\ndata:\r\ndata: b\r\n").data shouldBe Some("a\n\nb")
    SSEParser.parseEvent("data:\r\n").data shouldBe Some("")
  }

  test("StreamingParser should keep an empty first data line when the event arrives in two chunks") {
    val parser = SSEParser.createStreamingParser()
    parser.addChunk("data:\nda")
    parser.hasEvents shouldBe false
    parser.addChunk("ta: x\n\n")
    parser.nextEvent().flatMap(_.data) shouldBe Some("\nx")
    parser.hasEvents shouldBe false

    // the same block with CRLF line endings, split between the CR and LF of the first one
    val crlf = SSEParser.createStreamingParser()
    crlf.addChunk("data:\r")
    crlf.addChunk("\ndata: x\r\n\r\n")
    crlf.nextEvent().flatMap(_.data) shouldBe Some("\nx")
    crlf.hasEvents shouldBe false
  }

  test("StreamingParser should accumulate chunks") {
    val parser = SSEParser.createStreamingParser()

    parser.addChunk("data: part")
    parser.hasEvents shouldBe false

    parser.addChunk("ial data\n\n")
    parser.hasEvents shouldBe true

    val event = parser.nextEvent()
    event.isDefined shouldBe true
    event.get.data shouldBe Some("partial data")
  }

  test("StreamingParser should handle incomplete events") {
    val parser = SSEParser.createStreamingParser()

    parser.addChunk("data: {\"content\": ")
    parser.addChunk("\"hello world\"")
    parser.addChunk("}\n")
    parser.addChunk("\n")

    parser.hasEvents shouldBe true
    val event = parser.nextEvent()
    event.isDefined shouldBe true
    event.get.data shouldBe Some("{\"content\": \"hello world\"}")
  }

  test("StreamingParser should handle OpenAI [DONE] message") {
    val parser = SSEParser.createStreamingParser()

    parser.addChunk("data: [DONE]\n\n")

    parser.hasEvents shouldBe true
    val event = parser.nextEvent()
    event.isDefined shouldBe true
    event.get.data shouldBe Some("[DONE]")
  }

  test("StreamingParser should flush remaining data") {
    val parser = SSEParser.createStreamingParser()

    parser.addChunk("data: incomplete")
    parser.hasEvents shouldBe false

    val flushed = parser.flush()
    flushed.isDefined shouldBe true
    flushed.get.data shouldBe Some("incomplete")
  }

  private val threeEvents = List(
    "event: message\ndata: {\"a\":1}\nid: 1\n\n",
    ": keep-alive\ndata: line 1\ndata: line 2\n\n",
    "data: [DONE]\n\n"
  ).mkString

  private def eventsOf(stream: String, chunkSizes: Iterator[Int]): Vector[SSEParser.SSEEvent] = {
    val parser = SSEParser.createStreamingParser()
    val out    = Vector.newBuilder[SSEParser.SSEEvent]
    var rest   = stream
    while (rest.nonEmpty) {
      val (chunk, tail) = rest.splitAt(chunkSizes.next())
      parser.addChunk(chunk)
      while (parser.hasEvents) parser.nextEvent().foreach(out += _)
      rest = tail
    }
    parser.flush().foreach(out += _)
    out.result()
  }

  private val expected = eventsOf(threeEvents, Iterator.continually(threeEvents.length))

  test("StreamingParser should read the three events of an LF stream") {
    expected.map(_.data) shouldBe Vector(Some("{\"a\":1}"), Some("line 1\nline 2"), Some("[DONE]"))
    expected.head.event shouldBe Some("message")
    expected.head.id shouldBe Some("1")
  }

  test("StreamingParser should end an event only at a blank line, however an LF stream is chunked") {
    (1 to threeEvents.length).foreach(size => eventsOf(threeEvents, Iterator.continually(size)) shouldBe expected)
  }

  test("StreamingParser should read a CRLF stream fed in arbitrary chunks as the LF stream") {
    val crlf = threeEvents.replace("\n", "\r\n")
    val rnd  = new scala.util.Random(2813)
    (1 to crlf.length).foreach(size => eventsOf(crlf, Iterator.continually(size)) shouldBe expected)
    (1 to 50).foreach(_ => eventsOf(crlf, Iterator.continually(1 + rnd.nextInt(7))) shouldBe expected)
  }

  test("StreamingParser should read a CR-only stream fed in arbitrary chunks as the LF stream") {
    val cr = threeEvents.replace("\n", "\r")
    (1 to cr.length).foreach(size => eventsOf(cr, Iterator.continually(size)) shouldBe expected)
  }

  test("StreamingParser should emit each CRLF event as soon as its blank line arrives") {
    val parser = SSEParser.createStreamingParser()
    parser.addChunk("data: one\r\n\r")
    parser.nextEvent().flatMap(_.data) shouldBe Some("one")
    parser.addChunk("\ndata: two\r\n\r\n")
    parser.nextEvent().flatMap(_.data) shouldBe Some("two")
    parser.hasEvents shouldBe false
    parser.flush() shouldBe None
  }

  test("StreamingParser.clear should drop a half-fed event") {
    val flushed = SSEParser.createStreamingParser()
    flushed.addChunk("data: par")
    flushed.clear()
    flushed.flush() shouldBe None

    val continued = SSEParser.createStreamingParser()
    continued.addChunk("data: par")
    continued.clear()
    continued.addChunk("data: whole\n\n")
    continued.nextEvent() shouldBe Some(SSEParser.SSEEvent(data = Some("whole")))
  }

  test("StreamingParser.clear should drop a complete event that was not read") {
    val parser = SSEParser.createStreamingParser()
    parser.addChunk("data: one\n\n")
    parser.hasEvents shouldBe true
    parser.clear()

    parser.hasEvents shouldBe false
    parser.nextEvent() shouldBe None
  }

  test("StreamingParser should read after clear as a new parser does") {
    val crlfEvent = "event: message\r\ndata: hi\r\nid: 7\r\n\r\n"
    def feed(parser: SSEParser.StreamingParser): Vector[SSEParser.SSEEvent] = {
      crlfEvent.foreach(c => parser.addChunk(c.toString))
      Iterator.continually(parser.nextEvent()).takeWhile(_.isDefined).flatten.toVector
    }
    val reused = SSEParser.createStreamingParser()
    reused.addChunk("data: junk\n\ndata: half")
    reused.clear()

    val fromReused = feed(reused)
    fromReused shouldBe feed(SSEParser.createStreamingParser())
    fromReused shouldBe Vector(SSEParser.SSEEvent(data = Some("hi"), event = Some("message"), id = Some("7")))
  }

  test("StreamingParser should give nothing to flush or read when nothing was fed") {
    val parser = SSEParser.createStreamingParser()
    parser.flush() shouldBe None
    parser.nextEvent() shouldBe None
  }

  test("StreamingParser should give no event for a comment-only block") {
    val parser = SSEParser.createStreamingParser()
    parser.addChunk(": ping\n\n")

    parser.hasEvents shouldBe false
    parser.flush() shouldBe None
    SSEParser.parseEvent(": ping").isEmpty shouldBe true
  }

  test("SSEEvent should be empty only with no field, and complete only with data or an event type") {
    val none      = SSEParser.SSEEvent()
    val onlyId    = SSEParser.SSEEvent(id = Some("1"))
    val onlyRetry = SSEParser.SSEEvent(retry = Some(1.second))
    val onlyEvent = SSEParser.SSEEvent(event = Some("message"))
    val onlyData  = SSEParser.SSEEvent(data = Some("x"))

    Seq(none, onlyId, onlyRetry, onlyEvent, onlyData).map(_.isEmpty) shouldBe Seq(true, false, false, false, false)
    Seq(none, onlyId, onlyRetry, onlyEvent, onlyData).map(_.isComplete) shouldBe Seq(false, false, false, true, true)
  }

  test("parseEvent should read CRLF and CR line endings") {
    SSEParser.parseEvent("event: e\r\ndata: a\r\ndata: b\r\n").data shouldBe Some("a\nb")
    SSEParser.parseEvent("event: e\rdata: a\rdata: b\r").event shouldBe Some("e")
    SSEParser.parseEvent("event: e\rdata: a\rdata: b\r").data shouldBe Some("a\nb")
  }

  test("parseEvent should read retry as a duration in milliseconds") {
    SSEParser.parseEvent("retry: 1500\n").retry shouldBe Some(1500.millis)
    SSEParser.parseEvent("retry: soon\n").retry shouldBe None
    SSEParser.parseEvent("retry: -5\n").retry shouldBe None
  }
}
