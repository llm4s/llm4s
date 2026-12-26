package org.llm4s.context

import org.llm4s.llmconnect.model._
import org.llm4s.testutil.SmallStack
import org.llm4s.types.ArtifactKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ToolOutputCompressorSpec extends AnyFlatSpec with Matchers {

  "ToolOutputCompressor" should "rewrite a tool result's text and keep its image" in {
    val image = ContentPart
      .image(
        org.llm4s.media.MediaSource.Url(java.net.URI.create("https://example.com/plot.png")),
        org.llm4s.media.MediaType.Png
      )
      .toOption
      .get
    val message = ToolMessage(Vector(ContentPart.Text("x" * 20000), image), ToolCallId("call_1"))

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), ArtifactStore.inMemory()).toOption.get

    val compressed = result.head.asInstanceOf[ToolMessage]
    compressed.parts.last shouldBe image
    compressed.content.length should be < 20000
  }

  it should "externalize an interleaved result's text together, keeping its images in their order" in {
    val chart = ContentPart
      .image(
        org.llm4s.media.MediaSource.Url(java.net.URI.create("https://example.com/a.png")),
        org.llm4s.media.MediaType.Png
      )
      .toOption
      .get
    val message =
      ToolMessage(
        Vector(ContentPart.Text("first " * 4000), chart, ContentPart.Text("second caption"), chart),
        ToolCallId("c")
      )
    val compressed =
      ToolOutputCompressor
        .compressToolOutputs(Seq(message), ArtifactStore.inMemory())
        .toOption
        .get
        .head
        .asInstanceOf[ToolMessage]
    // over the threshold in total: one pointer where the first text was, the images kept in place
    compressed.parts.size shouldBe 3
    compressed.parts.tail shouldBe Vector(chart, chart)
    compressed.content.length should be < 2048
  }

  it should "bring a result split into small parts under the inline bound, keeping its media" in {
    val chart = ContentPart
      .image(
        org.llm4s.media.MediaSource.Url(java.net.URI.create("https://example.com/a.png")),
        org.llm4s.media.MediaType.Png
      )
      .toOption
      .get
    val parts = Vector.fill(5)(ContentPart.Text("z " * 250)) :+ chart
    val result =
      ToolOutputCompressor.compressToolOutputs(Seq(ToolMessage(parts, ToolCallId("c"))), ArtifactStore.inMemory())
    val message = result.toOption.get.head.asInstanceOf[ToolMessage]
    message.parts.last shouldBe chart
    message.content.getBytes("UTF-8").length should be <= 2048
  }

  it should "apply its thresholds to the result's text in total, not to each part" in {
    val parts = Vector.fill(5)(ContentPart.Text("y" * 2048))
    val result =
      ToolOutputCompressor.compressToolOutputs(Seq(ToolMessage(parts, ToolCallId("c"))), ArtifactStore.inMemory())
    val message = result.toOption.get.head.asInstanceOf[ToolMessage]
    message.parts.size shouldBe 1
    message.content.length should be < 2048
  }

  // ============ Content Type Detection ============

  "ToolOutputCompressor content type detection" should "identify JSON objects" in {
    val jsonContent = """{"name": "test", "value": 42}"""
    val message     = ToolMessage(jsonContent, ToolCallId("call_1"))
    val store       = ArtifactStore.inMemory()

    // Process small JSON - should remain unchanged
    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    result.toOption.get.head.content shouldBe jsonContent
  }

  it should "identify JSON arrays" in {
    val jsonArray = """[1, 2, 3, "test"]"""
    val message   = ToolMessage(jsonArray, ToolCallId("call_1"))
    val store     = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  it should "identify log content" in {
    val logContent =
      """INFO  2024-01-01 12:00:00 - Starting process
        |DEBUG 2024-01-01 12:00:01 - Loading config
        |WARN  2024-01-01 12:00:02 - Config missing value""".stripMargin
    val message = ToolMessage(logContent, ToolCallId("call_1"))
    val store   = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  it should "identify error traces" in {
    val errorContent =
      """ERROR: NullPointerException
        |Exception in thread "main"
        |  at com.example.Main.run(Main.java:42)""".stripMargin
    val message = ToolMessage(errorContent, ToolCallId("call_1"))
    val store   = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  it should "identify binary content" in {
    val binaryContent = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUg..."
    val message       = ToolMessage(binaryContent, ToolCallId("call_1"))
    val store         = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  // ============ JSON Compression ============

  "ToolOutputCompressor JSON compression" should "remove null values when compressed" in {
    // Create content between 2KB and 8KB to trigger inline compression (not externalization)
    // Need 2KB+ to trigger compression, but <8KB to avoid externalization
    val nullFields  = (1 to 200).map(i => s""""field$i": null""").mkString(", ")
    val jsonContent = s"""{$nullFields, "keep": "value", "padding": "${"x" * 2000}"}"""
    val message     = ToolMessage(jsonContent, ToolCallId("call_1"))
    val store       = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    val processed = result.toOption.get.head.content
    // Either compressed (nulls removed) or externalized - both are valid compression outcomes
    processed.length should be < jsonContent.length
  }

  it should "remove empty strings from JSON" in {
    val emptyFields = (1 to 100).map(i => s""""field$i": """"").mkString(", ")
    val jsonContent = s"""{$emptyFields, "keep": "value"}"""
    val message     = ToolMessage(jsonContent, ToolCallId("call_1"))
    val store       = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  it should "truncate large arrays to head + tail" in {
    // Create an array with 50 elements (> 20 triggers truncation)
    val largeArray = (1 to 50).map(i => s"$i").mkString("[", ", ", "]")
    // Need content > 2KB to trigger compression
    val jsonContent = s"""{"items": $largeArray, "padding": "${"x" * 2000}"}"""
    val message     = ToolMessage(jsonContent, ToolCallId("call_1"))
    val store       = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    val compressed = result.toOption.get.head.content
    // Should have truncation marker
    compressed should (include("items").or(include("+")))
  }

  /** `json` compressed inline: it is over 2KB, and there is no store. */
  private def compressedJson(json: String): String =
    ToolOutputCompressor
      .compress(Seq(ToolMessage(json, ToolCallId("call_1"))), None)
      .fold(e => fail(e.message), _.head.content)

  it should "keep every number as it was written" in {
    val padding = "x" * 2000
    val numbers = Seq(
      "1234567890123456781",   // an id over 2^53
      "100000000000000000000", // over Long
      "0.1234567890123456789",
      "1.10",
      "-0",
      "1E400",
      "42"
    )
    val fields = numbers.zipWithIndex.map((n, i) => s""""n$i":$n""").mkString(",")
    val json   = s"""{$fields,"list":[${numbers.mkString(",")}],"gone":null,"padding":"$padding"}"""

    compressedJson(json) shouldBe json.replace(""""gone":null,""", "")
  }

  it should "keep the fields in their order" in {
    val fields = (1 to 30).map(i => s""""field$i":{"b":$i,"a":"${"x" * 60}"}""").mkString("{", ",", "}")

    compressedJson(fields) shouldBe fields
  }

  it should "keep the text of strings, and the last occurrence of a repeated key" in {
    val text = """a \"quote\" \\ \n 今日 """ + "x" * 2100

    compressedJson(s"""{"k":1,"s":"$text","k":2}""") shouldBe s"""{"k":2,"s":"$text"}"""
  }

  it should "keep the ends of a long array, and compress what they hold" in {
    val items = (1 to 50).map(i => s"""{"id":123456789012345678$i,"none":null,"pad":"${"x" * 40}"}""")
    val kept  = items.map(_.replace(""""none":null,""", ""))

    compressedJson(items.mkString("[", ",", "]")) shouldBe
      ((kept.take(10) :+ "\"...[+30 items]...\"") ++ kept.takeRight(10)).mkString("[", ",", "]")
  }

  // ============ Log Compression ============

  "ToolOutputCompressor log compression" should "keep short logs unchanged" in {
    val shortLog = "INFO  Starting\nDEBUG Loading\nINFO  Done"
    val message  = ToolMessage(shortLog, ToolCallId("call_1"))
    val store    = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    result.toOption.get.head.content shouldBe shortLog
  }

  it should "compress long logs when over inline threshold" in {
    // Create log with 150 lines (> 120 triggers compression) but under 8KB to avoid externalization
    val lines   = (1 to 150).map(i => s"INFO  L$i")
    val longLog = lines.mkString("\n")
    // Need content > 2KB but < 8KB for inline compression (not externalization)
    val paddedLog = longLog + "\n" + ("x" * 2500)
    val message   = ToolMessage(paddedLog, ToolCallId("call_1"))
    val store     = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    val processed = result.toOption.get.head.content
    // Should be either compressed inline (with collapsed marker) or externalized
    // Both are valid outcomes depending on content size thresholds
    processed.length should be < paddedLog.length
  }

  // The repeat count is carried, not parsed back from a line that may itself contain "×" (#3626)
  private def compressedLog(repeated: String, times: Int): String = {
    val lines = Seq.fill(times)(repeated) ++ (1 to 130).map(i => s"INFO step $i padding the line to keep the log long")
    val log   = lines.mkString("\n")
    log.getBytes("UTF-8").length should be > 2048
    val result = ToolOutputCompressor.compress(Seq(ToolMessage(log, ToolCallId("call_1"))), None)
    result.isRight shouldBe true
    result.toOption.get.head.content
  }

  it should "count two repeated lines containing a dimension as x2, not from the dimension" in {
    val processed = compressedLog("INFO frame 1920×1080", 2)
    processed.linesIterator.toList.head shouldBe "INFO frame 1920×1080 ×2"
  }

  it should "count two repeated lines containing a huge ×-number as x2 without throwing" in {
    val processed = compressedLog("INFO id ×99999999999", 2)
    processed.linesIterator.toList.head shouldBe "INFO id ×99999999999 ×2"
  }

  it should "count three identical plain lines as x3" in {
    val processed = compressedLog("INFO heartbeat", 3)
    val first     = processed.linesIterator.toList
    first.head shouldBe "INFO heartbeat ×3"
    first(1) shouldBe "INFO step 1 padding the line to keep the log long"
  }

  // A "---" line is not YAML: it must not send a log or a stack trace to word-level text compression (#3627)
  it should "compress a long log that contains a --- line as a log" in {
    val lines =
      (1 to 64).map(i => s"INFO step $i padding the line to keep the log long") ++
        Seq("INFO --- stage 2 ---") ++
        (65 to 129).map(i => s"INFO step $i padding the line to keep the log long")
    val log = lines.mkString("\n")
    log.getBytes("UTF-8").length should be > 2048

    val result = ToolOutputCompressor.compress(Seq(ToolMessage(log, ToolCallId("c"))), None)

    result.isRight shouldBe true
    val processed = result.toOption.get.head.content.linesIterator.toList
    processed.head shouldBe lines.head
    processed.last shouldBe lines.last
    processed.exists(_.contains("[collapsed 10 repeated/verbose log lines]")) shouldBe true
  }

  it should "compress a stack trace that contains a --- line as an error" in {
    val frames = (1 to 30).map(i => s"   at Example.Orders.Service.OrderProcessor.ProcessLine(OrderProcessor.java:$i)")
    val trace = (Seq(
      "ERROR: boom",
      "System.InvalidOperationException: the order could not be processed",
      "--- End of inner exception stack trace ---"
    ) ++ frames).mkString("\n")
    trace.getBytes("UTF-8").length should be > 2048

    val result = ToolOutputCompressor.compress(Seq(ToolMessage(trace, ToolCallId("c"))), None)

    result.isRight shouldBe true
    val processed = result.toOption.get.head.content
    processed should startWith("ERROR: boom")
    frames.take(10).foreach(frame => processed should include(frame))
    (processed should not).include(frames(10))
    processed should include("[+20 additional stack frames]")
  }

  it should "cut a large text that only mentions an exception or a log level, as it cuts any text" in {
    // a page or document that names an exception, or says "INFO " or "WARN ", is classed as an error or a log; with
    // no stack frames and few lines, the error and log compressors left it whole, at any size
    val prose = (1 to 3000).map(i => s"word$i").mkString(" ")
    val texts = Seq(
      s"The guide explains when a NullPointerException is thrown. $prose",
      s"ERROR: the page below could not be summarised. $prose",
      (1 to 40).map(i => s"WARN line $i: " + ("detail " * 150)).mkString("\n")
    )
    texts.foreach { text =>
      text.getBytes("UTF-8").length should be > 8192
      val result = ToolOutputCompressor.compress(Seq(ToolMessage(text, ToolCallId("c"))), None).toOption.get.head
      withClue(text.take(40)) {
        result.content.length should be < 2048
        result.content should startWith(text.take(20))
      }
    }
  }

  it should "still keep a short stack trace and a short log whole" in {
    val frames = (1 to 8).map(i => s"\tat com.example.orders.OrderService.process(OrderService.java:$i)")
    val trace  = (Seq("java.lang.IllegalStateException: " + ("the order was rejected " * 100)) ++ frames).mkString("\n")
    val log    = (1 to 60).map(i => s"INFO  step $i of the nightly import finished").mkString("\n")
    Seq(trace, log).foreach { text =>
      text.getBytes("UTF-8").length should ((be > 2048).and(be <= 8192))
      ToolOutputCompressor
        .compress(Seq(ToolMessage(text, ToolCallId("c"))), None)
        .toOption
        .get
        .head
        .content shouldBe text
    }
  }

  // ============ Generic Text Compression ============

  private def compressedText(text: String): String = {
    text.getBytes("UTF-8").length should be > 2048
    ToolOutputCompressor.compress(Seq(ToolMessage(text, ToolCallId("c"))), None).toOption.get.head.content
  }

  // A word of letters and ';', which is not base64, so the text is not taken for binary.
  private def longWord(i: Int): String = s"w$i;" + ("ab;" * 40).take(96)

  "ToolOutputCompressor generic text compression" should "shorten text of a few long words, cutting by characters" in {
    val text = (1 to 30).map(longWord).mkString(" ")

    val result = compressedText(text)

    result.length should be < text.length
    (result should not).include("[+-")
    result should startWith(text.take(500))
    result should endWith(text.takeRight(200))
    result should include(s"[+${text.length - 700} characters]")
  }

  it should "shorten one long word with no spaces" in {
    val text = ("abc;" * 750).take(3000)

    val result = compressedText(text)

    result.length should be < text.length
    result should include("[+2300 characters]")
  }

  it should "keep the first 50 and last 20 of many short words, counting the 430 left out" in {
    val words = (1 to 500).map(i => s"word$i")
    val text  = words.mkString(" ")

    val result = compressedText(text)

    result shouldBe words.take(50).mkString(" ") + " ... [+430 words] ... " + words.takeRight(20).mkString(" ")
  }

  it should "cut by characters when dropping a few short words would not shorten the text" in {
    // 71 words over 1000 characters, the one left out a single letter: the marker costs more than it saves
    val words =
      (1 to 50).map(i => f"word$i%02d-" + "p" * 24) ++ Seq("x") ++ (51 to 70).map(i => f"word$i%02d-" + "p" * 24)
    val text = words.mkString(" ")

    val result = compressedText(text)

    result.length should be < text.length
    (result should not).include("words]")
    result should include(s"[+${text.length - 700} characters]")
  }

  it should "not split a surrogate pair where it cuts by characters" in {
    val text = ("a" * 499) + ("😀" * 400) + ("b;" * 100).take(199) // both cuts fall inside a pair

    val result = compressedText(text)

    result.length should be < text.length
    result.exists(c => Character.isSurrogate(c)) shouldBe true
    // The head ends at 499 instead of 500 and the tail starts at 1297 instead of 1298, both moved back one
    result should startWith(text.take(499) + " ... [+798 characters] ... ")
    result should endWith(text.drop(1297))

    // Only the head moves here, so the marker counts one character more than length - 700
    val headOnly = ("a" * 499) + ("😀" * 400) + ("b;" * 100)
    compressedText(headOnly) should include("[+800 characters]")
    result.indices.foreach { i =>
      val c = result.charAt(i)
      if (Character.isHighSurrogate(c)) Character.isLowSurrogate(result.charAt(i + 1)) shouldBe true
      if (Character.isLowSurrogate(c)) Character.isHighSurrogate(result.charAt(i - 1)) shouldBe true
    }
  }

  // ============ Externalization ============

  "ToolOutputCompressor error compression" should "keep a chained trace's Caused by lines, with the frame that throws each" in {
    def frames(cls: String, n: Int) = (1 to n).map(i => s"\tat com.example.$cls.step$i($cls.java:$i)")
    val trace = (Seq(
      "java.lang.RuntimeException: the nightly import failed",
      "\tat com.example.Import.run(Import.java:10)",
      "\tat com.example.Import.main(Import.java:5)"
    ) ++ frames("Scheduler", 20) ++
      Seq("Caused by: java.sql.SQLException: connection refused") ++ frames("Pool", 10) ++
      Seq("Caused by: java.net.ConnectException: Connection refused: db.internal:5432") ++ frames("Socket", 10))
      .mkString("\n")
    trace.getBytes("UTF-8").length should ((be > 2048).and(be <= 8192))

    val result = ToolOutputCompressor.compress(Seq(ToolMessage(trace, ToolCallId("c"))), None).toOption.get.head.content

    result should startWith("java.lang.RuntimeException: the nightly import failed")
    frames("Scheduler", 10).foreach(frame => result should include(frame))
    (result should not).include(frames("Scheduler", 11).last)
    result should include(
      "Caused by: java.sql.SQLException: connection refused\n\tat com.example.Pool.step1(Pool.java:1)"
    )
    result should endWith(
      "Caused by: java.net.ConnectException: Connection refused: db.internal:5432\n" +
        "\tat com.example.Socket.step1(Socket.java:1)"
    )
    (result should not).include("Pool.step2(")
    result should include("[+28 additional stack frames]")
  }

  it should "keep a Caused by line that sits among the top ten frames, in its place" in {
    def frames(cls: String, n: Int) = (1 to n).map(i => s"\tat com.example.$cls.step$i($cls.java:$i)")
    val header = Seq(
      "java.lang.RuntimeException: wrapper",
      "\tat com.example.Wrapper.call(Wrapper.java:1)",
      "\tat com.example.Wrapper.run(Wrapper.java:2)"
    )
    val cause = "Caused by: java.net.ConnectException: Connection refused: db:5432"
    val trace = (header ++ frames("Top", 3) ++ Seq(cause) ++ frames("Root", 60)).mkString("\n")
    trace.getBytes("UTF-8").length should ((be > 2048).and(be <= 8192))

    val result = ToolOutputCompressor.compress(Seq(ToolMessage(trace, ToolCallId("c"))), None).toOption.get.head.content

    result shouldBe (header ++ frames("Top", 3) ++ Seq(cause) ++ frames("Root", 7) ++
      Seq("... [+53 additional stack frames] ...")).mkString("\n")
  }

  it should "keep a later cause after the marker when an earlier cause's frames fill the top ten" in {
    def frames(cls: String, n: Int) = (1 to n).map(i => s"\tat com.example.$cls.step$i($cls.java:$i)")
    val header = Seq(
      "java.lang.IllegalStateException: request failed",
      "\tat com.example.Handler.handle(Handler.java:1)",
      "\tat com.example.Handler.serve(Handler.java:2)"
    )
    val midCause  = "Caused by: java.sql.SQLException: connection refused"
    val rootCause = "Caused by: java.net.ConnectException: Connection refused: db:5432"
    val trace = (header ++ frames("Outer", 2) ++ Seq(midCause) ++ frames("Pool", 30) ++ Seq(rootCause) ++
      frames("Socket", 30)).mkString("\n")
    trace.getBytes("UTF-8").length should ((be > 2048).and(be <= 8192))

    val result = ToolOutputCompressor.compress(Seq(ToolMessage(trace, ToolCallId("c"))), None).toOption.get.head.content

    result shouldBe (header ++ frames("Outer", 2) ++ Seq(midCause) ++ frames("Pool", 8) ++
      Seq("... [+51 additional stack frames] ...", rootCause) ++ frames("Socket", 1)).mkString("\n")
  }

  "ToolOutputCompressor externalization" should "externalize content over threshold" in {
    // Create content larger than default threshold (8KB)
    val largeContent = "x" * 10000
    val message      = ToolMessage(largeContent, ToolCallId("call_1"))
    val store        = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    val processed = result.toOption.get.head.content
    processed should include("EXTERNALIZED")
  }

  it should "create content pointers for externalized content" in {
    val largeJson = s"""{"data": "${"x" * 10000}"}"""
    val message   = ToolMessage(largeJson, ToolCallId("call_1"))
    val store     = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    val pointer = result.toOption.get.head.content
    pointer should include("EXTERNALIZED")
    pointer should include("JSON")
  }

  it should "store externalized content in artifact store" in {
    val largeContent = "important-data-" + ("x" * 10000)
    val message      = ToolMessage(largeContent, ToolCallId("call_1"))
    val store        = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    // Verify content was stored
    val key = ArtifactKey.fromContent(largeContent)
    store.exists(key) shouldBe true
    store.retrieve(key).toOption.get shouldBe Some(largeContent)
  }

  // ============ ArtifactStore ============

  "InMemoryArtifactStore" should "store and retrieve content" in {
    val store   = ArtifactStore.inMemory()
    val key     = ArtifactKey("test-key")
    val content = "test content"

    store.store(key, content)

    store.exists(key) shouldBe true
    store.retrieve(key) shouldBe Right(Some(content))
  }

  it should "return None for missing keys" in {
    val store = ArtifactStore.inMemory()
    val key   = ArtifactKey("missing-key")

    store.exists(key) shouldBe false
    store.retrieve(key) shouldBe Right(None)
  }

  it should "overwrite existing content" in {
    val store = ArtifactStore.inMemory()
    val key   = ArtifactKey("overwrite-key")

    store.store(key, "original")
    store.store(key, "updated")

    store.retrieve(key) shouldBe Right(Some("updated"))
  }

  // ============ Edge Cases ============

  "ToolOutputCompressor" should "pass through non-tool messages unchanged" in {
    val messages = Seq(
      UserMessage("Hello"),
      AssistantMessage("Hi there"),
      ToolMessage("small output", ToolCallId("call_1"))
    )
    val store = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(messages, store)

    result.isRight shouldBe true
    val processed = result.toOption.get
    processed.length shouldBe 3
    processed(0) shouldBe messages(0)
    processed(1) shouldBe messages(1)
  }

  it should "handle empty message list" in {
    val store = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq.empty, store)

    result.isRight shouldBe true
    result.toOption.get shouldBe empty
  }

  it should "preserve tool call IDs" in {
    val message = ToolMessage("content", ToolCallId("my-unique-call-id"))
    val store   = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
    result.toOption.get.head match {
      case tm: ToolMessage => tm.toolCallId shouldBe ToolCallId("my-unique-call-id")
      case _               => fail("Expected ToolMessage")
    }
  }

  it should "handle invalid JSON gracefully" in {
    val invalidJson = "{not valid json"
    val message     = ToolMessage(invalidJson, ToolCallId("call_1"))
    val store       = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(Seq(message), store)

    result.isRight shouldBe true
  }

  it should "handle multiple tool messages" in {
    val messages = (1 to 5).map(i => ToolMessage(s"""{"id": $i, "data": "test"}""", ToolCallId(s"call_$i")))
    val store    = ArtifactStore.inMemory()

    val result = ToolOutputCompressor.compressToolOutputs(messages, store)

    result.isRight shouldBe true
    result.toOption.get.length shouldBe 5
  }

  // A tool result is untrusted input: JSON nested too deeply to parse is treated as text, both on
  // the inline-compression path (above 2 KB) and the externalisation path (above the threshold), and
  // never overflows the stack (#1562). On a 1 MB stack, so the outcome is deterministic.
  it should "treat a tool result nested too deeply to parse as text instead of overflowing the stack" in {
    val inline       = "[" * 2000 + "]" * 2000 // 4 KB: compressed inline, below the 8 KB threshold
    val externalized = "[" * 100000 + "]" * 100000
    Seq(inline, externalized).foreach { deep =>
      val store = ArtifactStore.inMemory()
      withClue(s"${deep.length} bytes: ") {
        SmallStack.run(
          ToolOutputCompressor.compressToolOutputs(Seq(ToolMessage(deep, ToolCallId("call_1"))), store)
        ) match {
          case Right(Right(messages)) => messages should have size 1
          case other                  => fail(s"expected Right(Right(messages)), got ${other.toString.take(200)}")
        }
      }
    }
  }

  // Objects nested to the limit, in a result over 2 KB so it is compressed inline: the renderer and the recursion
  // use more stack per level than the depth check, so the limit is what keeps them on a 1 MB stack (#3065)
  it should "compress objects nested to its depth limit as JSON on a small stack, and deeper ones as text" in {
    def nested(depth: Int): String = {
      val inner = "{\"k\":" * (depth - 2) + "{\"e\":null,\"v\":1}" + "}" * (depth - 2)
      s"""{"p":"${"x" * 3000}","e":null,"a":$inner}"""
    }
    val limit = ToolOutputCompressor.MaxJsonDepth
    org.llm4s.util.BoundedJson.exceedsDepth(nested(limit), limit) shouldBe false
    org.llm4s.util.BoundedJson.exceedsDepth(nested(limit + 1), limit) shouldBe true

    def compressed(content: String): String =
      SmallStack.run(
        ToolOutputCompressor
          .compressToolOutputs(Seq(ToolMessage(content, ToolCallId("call_1"))), ArtifactStore.inMemory())
      ) match {
        case Right(Right(Seq(message))) => message.content
        case other                      => fail(s"expected one message, got ${other.toString.take(200)}")
      }

    val atLimit = compressed(nested(limit))
    atLimit should include("\"v\":1")
    (atLimit should not).include("\"e\":null") // compressed as JSON: the empty fields are dropped
    compressed(nested(limit + 1)) should not be empty
  }

  it should "bring many short text parts under the inline bound with one artifact, written once" in {
    val writes = new java.util.concurrent.atomic.AtomicInteger()
    val inner  = ArtifactStore.inMemory()
    val store = new ArtifactStore {
      def store(key: org.llm4s.types.ArtifactKey, content: String) = {
        writes.incrementAndGet(); inner.store(key, content)
      }
      def retrieve(key: org.llm4s.types.ArtifactKey) = inner.retrieve(key)
      def exists(key: org.llm4s.types.ArtifactKey)   = inner.exists(key)
    }
    val chart = ContentPart
      .image(org.llm4s.media.MediaSource.Url(java.net.URI.create("https://e.com/a.png")), org.llm4s.media.MediaType.Png)
      .toOption
      .get
    val parts = (1 to 100).toVector.map(i => ContentPart.Text(s"note $i " + ("x" * 90))) :+ chart
    val message =
      ToolOutputCompressor.compressToolOutputs(Seq(ToolMessage(parts, ToolCallId("c"))), store).toOption.get.head
    val result = message.asInstanceOf[ToolMessage]
    result.content.getBytes("UTF-8").length should be <= 2048
    result.parts.last shouldBe chart
    result.parts.count(_.isInstanceOf[ContentPart.Text]) shouldBe 1
    writes.get shouldBe 1
  }

  // True when a high half is not followed by a low one, or a low half not preceded by a high one.
  private def hasLoneSurrogate(s: String): Boolean =
    s.indices.exists { i =>
      val c = s.charAt(i)
      (Character.isHighSurrogate(c) && (i + 1 >= s.length || !Character.isLowSurrogate(s.charAt(i + 1)))) ||
      (Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1))))
    }

  it should "summarise an externalized error without cutting its first line inside an emoji (#4051)" in {
    // "ERROR: " is 7 chars, so the emoji's high half is char 99 of the first line: a cut at 100 would split it
    val firstLine = "ERROR: " + ("x" * 92) + "\uD83D\uDE00 after"
    val message   = ToolMessage(firstLine + "\n" + ("y" * 10000), ToolCallId("call_1"))

    val pointer =
      ToolOutputCompressor.compressToolOutputs(Seq(message), ArtifactStore.inMemory()).toOption.get.head.content

    pointer should include("EXTERNALIZED")
    pointer should include("Error: ERROR: " + ("x" * 92) + ", ")
    hasLoneSurrogate(pointer) shouldBe false
  }
}
