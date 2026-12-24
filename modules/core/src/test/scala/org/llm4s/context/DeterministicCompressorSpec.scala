package org.llm4s.context

import org.llm4s.llmconnect.model._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class DeterministicCompressorSpec extends AnyFlatSpec with Matchers {

  val counter: ConversationTokenCounter = ContextTestFixtures.createSimpleCounter()

  // ============ Basic Compression ============

  "DeterministicCompressor.compressToCap" should "return messages unchanged when under cap" in {
    val messages = Seq(
      UserMessage("Hello"),
      AssistantMessage("Hi there!")
    )
    val cap = 1000 // Large cap

    val result = DeterministicCompressor.compressToCap(messages, counter, cap)

    result.isRight shouldBe true
    result.toOption.get shouldBe messages
  }

  it should "apply tool compaction by default" in {
    // Create tool message with large JSON output
    val largeJson = s"""{"data": "${"x" * 10000}"}"""
    val messages = Seq(
      UserMessage("Get data"),
      AssistantMessage("Fetching..."),
      ToolMessage(largeJson, ToolCallId("call_1")),
      AssistantMessage("Here's the data.")
    )
    val cap = 500

    val result = DeterministicCompressor.compressToCap(messages, counter, cap)

    result.isRight shouldBe true
    val processed = result.toOption.get
    // Tool message should be externalized/compressed
    processed(2).content should not be largeJson
  }

  it should "skip subjective edits when disabled (default)" in {
    val messages = Seq(
      UserMessage("Question"),
      AssistantMessage("Um, well, you know, basically the answer is 42.")
    )
    val cap = 10 // Very small cap

    val result = DeterministicCompressor.compressToCap(
      messages,
      counter,
      cap,
      enableSubjectiveEdits = false
    )

    result.isRight shouldBe true
    // Content should remain unchanged (no filler word removal)
    val content = result.toOption.get(1).content
    content should include("well")
    content should include("you know")
  }

  it should "apply subjective rules when enabled and over cap" in {
    val fillerContent = "Um, well, you know, basically, like, the answer is 42. Well, you know what I mean."
    val messages = Seq(
      UserMessage("Question"),
      AssistantMessage(fillerContent)
    )
    val startTokens = counter.countConversation(Conversation(messages))
    val cap         = startTokens - 5 // Just under to trigger compression

    val result = DeterministicCompressor.compressToCap(
      messages,
      counter,
      cap,
      enableSubjectiveEdits = true
    )

    result.isRight shouldBe true
  }

  // ============ CompressionRule.removeFillerWords ============

  "CompressionRule.removeFillerWords" should "clean transcript-like content" in {
    val messages = Seq(
      AssistantMessage("Um, well, you know, basically I think, like, the answer is 42.")
    )

    val result = CompressionRule.removeFillerWords.transform(messages)

    // Some fillers should be removed from transcript-like content
    result.length shouldBe 1
    // Note: the rule is conservative and only applies to "transcript-like" content
  }

  it should "leave an ordinary reply alone, whose words only contain fillers" in {
    // "um" is inside "document" and "number", "like" inside "likely": as substrings they made this reply
    // "transcript-like", and the rule then cut "well" from "works well" and joined the list into one line
    val reply =
      """The document lists a number of options.
        |
        |- Option A works well with Postgres.
        |- You would likely prefer B.""".stripMargin
    CompressionRule.removeFillerWords.transform(Seq(AssistantMessage(reply))).head.content shouldBe reply
    val phrase = "Hawaii means a lot to her, and the summary is short. It works well."
    CompressionRule.removeFillerWords.transform(Seq(AssistantMessage(phrase))).head.content shouldBe phrase
  }

  it should "leave a reply alone that uses \"well\" and \"like\" as ordinary words" in {
    // "well" and "like" were counted as filler evidence, so these read as transcripts and lost both words (#4110)
    Seq(
      "Scala works well for tools like this.\n\n- one\n- two",
      "It is fast as well. I like it.",
      "A well-known, like-minded team.",
      "um\u0301, uh, we start." // "u", "m" and a combining accent: not the word "um"
    ).foreach { reply =>
      withClue(reply) {
        CompressionRule.removeFillerWords.transform(Seq(AssistantMessage(reply))).head.content shouldBe reply
      }
    }
  }

  it should "still clean a reply with two whole filler words" in {
    val cleaned =
      CompressionRule.removeFillerWords.transform(Seq(AssistantMessage("Um, uh, the answer is, like, 42.")))
    cleaned.head.content shouldBe "the answer is, 42."
  }

  it should "clean whole words only, as detection reads them, in a transcript" in {
    // the cleaner's ASCII-only \b cut "um" out of "éum"; a hyphenated compound keeps its parts
    val cleaned = CompressionRule.removeFillerWords.transform(
      Seq(AssistantMessage("Um, uh, éum like a well-known team."))
    )
    cleaned.head.content shouldBe "éum a well-known team."
  }

  it should "preserve code blocks unchanged" in {
    val codeContent =
      """```scala
        |def well = "you know"
        |val basically = 42
        |```""".stripMargin
    val messages = Seq(AssistantMessage(codeContent))

    val result = CompressionRule.removeFillerWords.transform(messages)

    result.head.content shouldBe codeContent
  }

  it should "preserve JSON content unchanged" in {
    val jsonContent = """{"well": "you know", "basically": {"like": 42}}"""
    val messages    = Seq(AssistantMessage(jsonContent))

    val result = CompressionRule.removeFillerWords.transform(messages)

    result.head.content shouldBe jsonContent
  }

  it should "never modify user messages" in {
    val userContent = "Um, well, you know, I need help"
    val messages    = Seq(UserMessage(userContent))

    val result = CompressionRule.removeFillerWords.transform(messages)

    result.head.content shouldBe userContent
  }

  // ============ CompressionRule.compressRepetitiveContent ============

  "CompressionRule.compressRepetitiveContent" should "deduplicate repeated sentences" in {
    val repetitive = "The answer is 42. The answer is 42. The answer is 42."
    val messages   = Seq(AssistantMessage(repetitive))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.length shouldBe 1
    // Should mark repetitions
    val content = result.head.content
    content should include("×")
  }

  it should "handle single sentence content" in {
    val single   = "Just one sentence here"
    val messages = Seq(AssistantMessage(single))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe single
  }

  it should "keep a sentence that sits between two copies of a repeated one" in {
    val messages = Seq(AssistantMessage("Run the tests. Check the logs. Run the tests."))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe "Run the tests [×2]. Check the logs."
  }

  it should "count interleaved repeats on the first occurrence of each sentence" in {
    val messages = Seq(AssistantMessage("A. B. A. B. A."))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe "A [×3]. B [×2]."
  }

  it should "still collapse adjacent repeats into one sentence" in {
    val messages = Seq(AssistantMessage("The answer is 42. The answer is 42. The answer is 42."))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe "The answer is 42 [×3]."
  }

  it should "leave text without repeats as it is" in
    Seq(
      "First step. Second step. Third step",
      "It is done. Is it ok?",
      "First step. Second step.\n",
      "To install:\n1. Open the file.\n2. Save it.\n\nTo remove:\n1. Close the app.\n 2. Delete the file."
    ).foreach { reply =>
      val messages = Seq(AssistantMessage(reply))

      CompressionRule.compressRepetitiveContent.transform(messages) shouldBe messages
    }

  it should "add no full stop to a last sentence without one, and keep the number of a list item with its text" in {
    val messages = Seq(AssistantMessage("Save it.\n1. Open the file.\n2. Save it.\nSave it. Is it ok?"))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe "Save it [×2].\n1. Open the file.\n2. Save it.\nIs it ok?"
  }

  it should "keep the line breaks between the sentences it keeps, and end with one full stop" in {
    val messages = Seq(
      AssistantMessage("Stop the server.\n\n- Copy the files.\n- Check the disk.\n\nStop the server. Start it again.")
    )

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe
      "Stop the server [×2].\n\n- Copy the files.\n- Check the disk.\n\nStart it again."
  }

  it should "still end a paragraph whose last sentence was a dropped copy" in {
    val messages = Seq(AssistantMessage("Run the tests. Check the logs. Run the tests.\n\nThen deploy."))

    val result = CompressionRule.compressRepetitiveContent.transform(messages)

    result.head.content shouldBe "Run the tests [×2]. Check the logs.\n\nThen deploy."
  }

  it should "leave a reply with a code block as it is" in {
    val reply    = "Run this.\n\n```bash\ncd app\nnpm start\n```\n\nRun this. Then open the page."
    val messages = Seq(AssistantMessage(reply))

    CompressionRule.compressRepetitiveContent.transform(messages) shouldBe messages
  }

  // ============ CompressionRule.truncateVerboseResponses ============

  "CompressionRule.truncateVerboseResponses" should "truncate very long assistant responses" in {
    // Create content that's very long (> 400 estimated tokens)
    val longContent = (1 to 100).map(i => s"Sentence number $i is about topic $i.").mkString(" ")
    val messages    = Seq(AssistantMessage(longContent))

    val result = CompressionRule.truncateVerboseResponses.transform(messages)

    result.length shouldBe 1
    // Should be summarized/truncated
    result.head.content.length should be <= longContent.length
  }

  // #4076: a shortened reply comes back within the cap truncateAtWordBoundary applies (400 tokens at 4 characters each,
  // plus the marker), a summary ends with a single full stop, and no cut falls inside an emoji.
  private def truncateReply(content: String): String =
    CompressionRule.truncateVerboseResponses.transform(Seq(AssistantMessage(content))).head.content

  private def cappedMarker: String = "...[content capped for length]"

  private def capChars: Int = 400 * 4 + cappedMarker.length

  private def hasUnpairedSurrogate(s: String): Boolean =
    s.indices.exists { i =>
      val c = s.charAt(i)
      (Character.isHighSurrogate(c) && (i + 1 >= s.length || !Character.isLowSurrogate(s.charAt(i + 1)))) ||
      (Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1))))
    }

  it should "cap a reply of two or three long sentences (#4076)" in {
    val sentence = ("word " * 600).trim // 2,999 characters
    for (count <- 2 to 3) {
      val content = Seq.fill(count)(sentence).mkString(". ") + "."

      val result = truncateReply(content)

      result.length should be <= capChars
      result should endWith(cappedMarker)
    }
  }

  it should "end a summary with a single full stop (#4076)" in {
    val content = (1 to 100).map(i => s"Sentence number $i is about topic $i.").mkString(" ")

    truncateReply(content) shouldBe
      "Sentence number 1 is about topic 1. ...[summarized 98 sentences]... Sentence number 100 is about topic 100."
  }

  it should "cap a summary whose first and last sentences are long (#4076)" in {
    val long    = ("word " * 600).trim
    val content = (long +: (1 to 5).map(i => s"Short sentence $i") :+ long).mkString(". ") + "."

    val result = truncateReply(content)

    result.length should be <= capChars
    result should startWith(long.take(100))
    result should endWith(cappedMarker)
  }

  it should "never cut inside an emoji (#4076)" in {
    // The 1,600-character cut falls between two pairs in the first reply and inside one in the second.
    for (content <- Seq("😀" * 2000, "x" + "😀" * 2000)) {
      val result = truncateReply(content)

      result should endWith(cappedMarker)
      hasUnpairedSurrogate(result) shouldBe false
    }
  }

  it should "unseal a signed response it truncates, so the provider never sees a modified signed turn" in {
    val longContent = (1 to 100).map(i => s"Sentence number $i is about topic $i.").mkString(" ")
    val signed = AssistantMessage(longContent).withThinking(
      Seq(ThinkingBlock.Text("reasoning", Some("sig")), ThinkingBlock.Redacted("opaque"))
    )

    val result = CompressionRule.truncateVerboseResponses.transform(Seq(signed))

    val truncated = result.collect { case a: AssistantMessage => a }.head
    (truncated.content should not).be(longContent)
    truncated.hasSealedThinking shouldBe false
    truncated.thinking shouldBe Seq(ThinkingBlock.Text("reasoning"))
  }

  it should "leave a signed response it does not change untouched" in {
    val signed = AssistantMessage("This is a short answer.").withThinking(
      Seq(ThinkingBlock.Text("reasoning", Some("sig")), ThinkingBlock.Redacted("opaque"))
    )
    CompressionRule.truncateVerboseResponses.transform(Seq(signed)) shouldBe Seq(signed)
    CompressionRule.removeRedundantPhrases.transform(Seq(signed)) shouldBe Seq(signed)
  }

  it should "unseal a signed response another rule rewrites" in {
    val signed = AssistantMessage("Like I said, the answer is 42.").withThinking(
      Seq(ThinkingBlock.Text("reasoning", Some("sig")), ThinkingBlock.Redacted("opaque"))
    )
    val result =
      CompressionRule.removeRedundantPhrases.transform(Seq(signed)).collect { case a: AssistantMessage => a }.head
    (result.content should not).include("Like I said")
    result.hasSealedThinking shouldBe false
  }

  it should "not truncate short responses" in {
    val shortContent = "This is a short answer."
    val messages     = Seq(AssistantMessage(shortContent))

    val result = CompressionRule.truncateVerboseResponses.transform(messages)

    result.head.content shouldBe shortContent
  }

  it should "never truncate user messages" in {
    val longUser = "A" * 2000
    val messages = Seq(UserMessage(longUser))

    val result = CompressionRule.truncateVerboseResponses.transform(messages)

    result.head.content shouldBe longUser
  }

  it should "never truncate tool messages" in {
    val longTool = """{"data": """ + "\"" + ("x" * 2000) + "\"}"
    val messages = Seq(ToolMessage(longTool, ToolCallId("call_1")))

    val result = CompressionRule.truncateVerboseResponses.transform(messages)

    result.head.content shouldBe longTool
  }

  // ============ CompressionRule.consolidateExamples ============

  "CompressionRule.consolidateExamples" should "consolidate multiple example messages" in {
    val messages = Seq(
      AssistantMessage("Here's an example: first one"),
      AssistantMessage("Another example: second one"),
      AssistantMessage("One more example: third one")
    )

    val result = CompressionRule.consolidateExamples.transform(messages)

    // Should consolidate into fewer messages
    result.length should be < messages.length
  }

  it should "not consolidate non-example messages" in {
    val messages = Seq(
      AssistantMessage("Regular message one"),
      AssistantMessage("Regular message two")
    )

    val result = CompressionRule.consolidateExamples.transform(messages)

    result.length shouldBe messages.length
  }

  it should "keep a user question and the assistant's answer as two messages of their own types" in {
    val messages = Seq(
      UserMessage("Can you show an example?"),
      AssistantMessage("Sure, for example: x = 1")
    )

    CompressionRule.consolidateExamples.transform(messages) shouldBe messages
  }

  it should "keep an assistant tool call and its tool result apart" in {
    val messages = Seq(
      AssistantMessage("Fetching an example", toolCalls = List(ToolCall(ToolCallId("c1"), "lookup", "{}"))),
      ToolMessage("example output", ToolCallId("c1"))
    )

    CompressionRule.consolidateExamples.transform(messages) shouldBe messages
  }

  it should "never merge a tool call or tool results, even with others of their own type" in {
    val messages = Seq(
      AssistantMessage("First example", toolCalls = List(ToolCall(ToolCallId("c1"), "lookup", "{}"))),
      AssistantMessage("Second example", toolCalls = List(ToolCall(ToolCallId("c2"), "lookup", "{}"))),
      ToolMessage("example output one", ToolCallId("c1")),
      ToolMessage("example output two", ToolCallId("c2"))
    )

    CompressionRule.consolidateExamples.transform(messages) shouldBe messages
  }

  it should "keep a system message that mentions an example a SystemMessage" in {
    val messages = Seq(
      SystemMessage("Answer with an example."),
      SystemMessage("Give one example at most.")
    )

    CompressionRule.consolidateExamples.transform(messages) shouldBe messages
  }

  it should "still merge three assistant example messages into one assistant message" in {
    val messages = Seq(
      AssistantMessage("Here's an example: first one"),
      AssistantMessage("Another example: second one"),
      AssistantMessage("One more example: third one")
    )

    val result = CompressionRule.consolidateExamples.transform(messages)

    (result should have).length(1)
    result.head shouldBe a[AssistantMessage]
    result.head.content should startWith("[Examples consolidated - 3 total]")
    result.head.content should include("first one")
    result.head.content should include("third one")
  }

  it should "merge a run of user example messages into one user message" in {
    val messages = Seq(
      UserMessage("For example, a cat"),
      UserMessage("Another example, a dog"),
      AssistantMessage("Both are animals")
    )

    val result = CompressionRule.consolidateExamples.transform(messages)

    (result should have).length(2)
    result.head shouldBe a[UserMessage]
    result.head.content should startWith("[Examples consolidated - 2 total]")
    result(1) shouldBe AssistantMessage("Both are animals")
  }

  it should "start a new run when the type changes, merging each run separately" in {
    val messages = Seq(
      UserMessage("Example one"),
      UserMessage("Example two"),
      AssistantMessage("Example three"),
      AssistantMessage("Example four")
    )

    val result = CompressionRule.consolidateExamples.transform(messages)

    result.map(_.getClass) shouldBe Seq(classOf[UserMessage], classOf[AssistantMessage])
    result.head.content should (include("Example one").and(include("Example two")))
    result(1).content should (include("Example three").and(include("Example four")))
  }

  // ============ CompressionRule.removeRedundantPhrases ============

  "CompressionRule.removeRedundantPhrases" should "remove 'as I mentioned before'" in {
    val messages = Seq(
      AssistantMessage("As I mentioned before, the answer is 42.")
    )

    val result = CompressionRule.removeRedundantPhrases.transform(messages)

    (result.head.content should not).include("As I mentioned before")
    result.head.content should include("42")
  }

  it should "remove 'like I said'" in {
    val messages = Seq(
      AssistantMessage("Like I said, we should use Scala.")
    )

    val result = CompressionRule.removeRedundantPhrases.transform(messages)

    (result.head.content should not).include("Like I said")
    result.head.content should include("Scala")
  }

  // #4134: a phrase is dropped only where it opens a sentence as an aside, followed by a comma; elsewhere it carries
  // meaning ("again", "once more", "to repeat") or is part of the sentence ("like I said it would")
  it should "keep a phrase that carries the sentence's meaning" in {
    val replies = Seq(
      "Do not run the migration again. It drops the users table.",
      "If the build fails, try once more with a clean cache.",
      "Configure the job to repeat every hour.",
      "It failed like I said it would.",
      "The gain against the baseline is small."
    )
    replies.foreach { reply =>
      CompressionRule.removeRedundantPhrases.transform(Seq(AssistantMessage(reply))).head.content shouldBe reply
    }
  }

  it should "drop a phrase that opens a later sentence as an aside" in {
    val result = CompressionRule.removeRedundantPhrases.transform(
      Seq(AssistantMessage("The cache is cold. Again, the first call is slow.\nTo reiterate, warm it up first."))
    )
    result.head.content shouldBe "The cache is cold. The first call is slow.\nWarm it up first."
  }

  // ============ Edge Cases ============

  "DeterministicCompressor" should "handle empty message list" in {
    val result = DeterministicCompressor.compressToCap(Seq.empty, counter, 100)

    result.isRight shouldBe true
    result.toOption.get shouldBe empty
  }

  it should "handle mixed message types" in {
    val messages = Seq(
      SystemMessage("You are helpful"),
      UserMessage("Hello"),
      AssistantMessage("Hi!"),
      ToolMessage("result", ToolCallId("call_1")),
      AssistantMessage("Done")
    )
    val cap = 1000

    val result = DeterministicCompressor.compressToCap(messages, counter, cap)

    result.isRight shouldBe true
    result.toOption.get.length shouldBe 5
  }

  it should "preserve message order" in {
    val messages = (1 to 5).flatMap(i => Seq(UserMessage(s"Q$i"), AssistantMessage(s"A$i")))
    val cap      = 1000

    val result = DeterministicCompressor.compressToCap(messages, counter, cap)

    result.isRight shouldBe true
    val processed = result.toOption.get
    processed.zipWithIndex.foreach { case (msg, idx) =>
      if (idx % 2 == 0) msg.content should startWith("Q")
      else msg.content should startWith("A")
    }
  }
}
