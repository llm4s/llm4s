package org.llm4s.context

import org.llm4s.llmconnect.model._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SemanticBlocksSpec extends AnyFlatSpec with Matchers {

  // the messages of the exact-block cases below
  private val user   = UserMessage("Get the weather")
  private val system = SystemMessage("You are a helpful assistant.")
  private val done   = AssistantMessage("done")
  private val calling = AssistantMessage(
    content = "Let me check.",
    toolCalls = Seq(ToolCall(ToolCallId("c1"), "weather", ujson.Obj()))
  )
  private val toolResult = ToolMessage("""{"temp": 20}""", ToolCallId("c1"))

  /** The blocks `messages` are grouped into, each as its type and its messages. */
  private def blocksOf(messages: Seq[Message]): Seq[(SemanticBlockType, Seq[Message])] =
    SemanticBlocks.groupIntoSemanticBlocks(messages).toOption.get.map(block => block.blockType -> block.messages)

  // ============ Basic Grouping ============

  "SemanticBlocks.groupIntoSemanticBlocks" should "pair user and assistant messages into blocks" in {
    val messages = Seq(
      UserMessage("Question 1"),
      AssistantMessage("Answer 1"),
      UserMessage("Question 2"),
      AssistantMessage("Answer 2")
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    blocks.length shouldBe 2

    blocks(0).blockType shouldBe SemanticBlockType.UserAssistantPair
    blocks(0).messages.length shouldBe 2

    blocks(1).blockType shouldBe SemanticBlockType.UserAssistantPair
    blocks(1).messages.length shouldBe 2
  }

  it should "handle standalone assistant messages" in {
    val messages = Seq(
      AssistantMessage("Greeting without user input")
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    blocks.length shouldBe 1
    blocks(0).blockType shouldBe SemanticBlockType.StandaloneAssistant
  }

  it should "end a tool-calling turn's pair at the assistant's tool call, and give the tool result and the answer a block each" in {
    blocksOf(Seq(user, calling, toolResult, done)) shouldBe Seq(
      SemanticBlockType.UserAssistantPair   -> Seq(user, calling),
      SemanticBlockType.StandaloneTool      -> Seq(toolResult),
      SemanticBlockType.StandaloneAssistant -> Seq(done)
    )
  }

  it should "group the Scaladoc example into the three blocks its comment describes (#4078)" in {
    val question = UserMessage("What's the weather?")
    val checking = AssistantMessage("I'll check for you...")
    val result   = ToolMessage("""{"temp": 72}""", ToolCallId("call_1"))
    val answer   = AssistantMessage("It's 72 degrees.")
    blocksOf(Seq(question, checking, result, answer)) shouldBe Seq(
      SemanticBlockType.UserAssistantPair   -> Seq(question, checking),
      SemanticBlockType.StandaloneTool      -> Seq(result),
      SemanticBlockType.StandaloneAssistant -> Seq(answer)
    )
  }

  it should "keep a tool message that comes before the answer inside the pair" in {
    blocksOf(Seq(user, toolResult, done)) shouldBe Seq(
      SemanticBlockType.UserAssistantPair -> Seq(user, toolResult, done)
    )
  }

  it should "give a tool message that opens the conversation a block of its own" in {
    blocksOf(Seq(toolResult, user, done)) shouldBe Seq(
      SemanticBlockType.StandaloneTool    -> Seq(toolResult),
      SemanticBlockType.UserAssistantPair -> Seq(user, done)
    )
  }

  it should "put a leading system message in a block typed StandaloneAssistant" in {
    blocksOf(Seq(system, user, done)) shouldBe Seq(
      SemanticBlockType.StandaloneAssistant -> Seq(system),
      SemanticBlockType.UserAssistantPair   -> Seq(user, done)
    )
  }

  it should "complete a pair with a system message that follows the user message" in {
    blocksOf(Seq(user, system)) shouldBe Seq(SemanticBlockType.UserAssistantPair -> Seq(user, system))
    // the pair is complete: the answer that follows is a block of its own
    blocksOf(Seq(user, system, done)) shouldBe Seq(
      SemanticBlockType.UserAssistantPair   -> Seq(user, system),
      SemanticBlockType.StandaloneAssistant -> Seq(done)
    )
  }

  it should "give every block its own id, and lose or reorder no message" in {
    Seq(
      Seq(user, calling, toolResult, done),
      Seq(user, toolResult, done),
      Seq(toolResult, user, done),
      Seq(system, user, done),
      Seq(user, system)
    ).foreach { messages =>
      val blocks = SemanticBlocks.groupIntoSemanticBlocks(messages).toOption.get
      withClue(s"${messages.map(_.getClass.getSimpleName).mkString(", ")}: ") {
        blocks.map(_.id).distinct should have size blocks.size
        blocks.flatMap(_.messages) shouldBe messages
      }
    }
  }

  // ============ Edge Cases ============

  it should "handle empty message list" in {
    val messages = Seq.empty[Message]

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    blocks shouldBe empty
  }

  it should "handle consecutive user messages" in {
    val messages = Seq(
      UserMessage("First question"),
      UserMessage("Second question, before answer"),
      AssistantMessage("Here's the answer to both")
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    // Each user message should start a new block
    blocks.length shouldBe 2
  }

  it should "handle consecutive assistant messages" in {
    val messages = Seq(
      UserMessage("Question"),
      AssistantMessage("First part of answer"),
      AssistantMessage("Second part of answer")
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    // First assistant completes the pair, second is standalone
    blocks.length shouldBe 2
  }

  it should "handle tool message without preceding user message" in {
    val messages = Seq(
      ToolMessage("""{"result": "data"}""", ToolCallId("orphan_call"))
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get
    blocks.length shouldBe 1
    blocks(0).blockType shouldBe SemanticBlockType.StandaloneTool
  }

  // ============ SemanticBlock Operations ============

  "SemanticBlock" should "add assistant message and clear expecting flag" in {
    val block = SemanticBlock.startUserBlock(UserMessage("Question"))
    block.expectingAssistantResponse shouldBe true

    val completed = block.addAssistantMessage(AssistantMessage("Answer"))
    completed.expectingAssistantResponse shouldBe false
    completed.messages.length shouldBe 2
  }

  it should "add tool message without changing expecting flag" in {
    val block = SemanticBlock
      .startUserBlock(UserMessage("Question"))
      .addAssistantMessage(
        AssistantMessage(
          content = "Checking...",
          toolCalls = Seq(ToolCall(ToolCallId("call_1"), "tool", ujson.Obj()))
        )
      )

    val withTool = block.addToolMessage(ToolMessage("result", ToolCallId("call_1")))
    withTool.messages.length shouldBe 3
  }

  it should "provide meaningful block summary" in {
    val userBlock = SemanticBlock
      .startUserBlock(UserMessage("What is the weather today?"))
      .addAssistantMessage(AssistantMessage("It's sunny."))

    val summary = userBlock.getBlockSummary
    summary should include("Q&A pair")
    summary should include("What is the weather")
  }

  // ============ Block Factory Methods ============

  "SemanticBlock.startUserBlock" should "create block expecting response" in {
    val block = SemanticBlock.startUserBlock(UserMessage("Hello"))

    block.blockType shouldBe SemanticBlockType.UserAssistantPair
    block.expectingAssistantResponse shouldBe true
    block.messages.length shouldBe 1
  }

  "SemanticBlock.standaloneAssistant" should "create non-expecting block" in {
    val block = SemanticBlock.standaloneAssistant(AssistantMessage("Greeting"))

    block.blockType shouldBe SemanticBlockType.StandaloneAssistant
    block.expectingAssistantResponse shouldBe false
  }

  "SemanticBlock.standaloneTool" should "create tool block" in {
    val block = SemanticBlock.standaloneTool(ToolMessage("data", ToolCallId("call_1")))

    block.blockType shouldBe SemanticBlockType.StandaloneTool
    block.messages.length shouldBe 1
  }

  // ============ Complex Scenarios ============

  "SemanticBlocks" should "handle realistic multi-turn conversation" in {
    val messages = Seq(
      SystemMessage("You are a coding assistant."),
      UserMessage("How do I write a function in Scala?"),
      AssistantMessage("Here's how to write a function:\n```scala\ndef add(a: Int, b: Int): Int = a + b\n```"),
      UserMessage("Can you explain the syntax?"),
      AssistantMessage("Let me break it down for you..."),
      UserMessage("What about pattern matching?"),
      AssistantMessage(
        content = "Let me find an example.",
        toolCalls = Seq(ToolCall(ToolCallId("call_1"), "search_docs", ujson.Obj("query" -> "pattern matching")))
      ),
      ToolMessage("""{"result": "Pattern matching uses match/case"}""", ToolCallId("call_1")),
      AssistantMessage("Pattern matching in Scala works like this...")
    )

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)

    result.isRight shouldBe true
    val blocks = result.toOption.get

    // the system block, three Q&A pairs (the last ends at the tool call), the tool result and the final answer
    blocks.map(_.blockType) shouldBe Seq(
      SemanticBlockType.StandaloneAssistant,
      SemanticBlockType.UserAssistantPair,
      SemanticBlockType.UserAssistantPair,
      SemanticBlockType.UserAssistantPair,
      SemanticBlockType.StandaloneTool,
      SemanticBlockType.StandaloneAssistant
    )

    // Total messages should be preserved
    blocks.flatMap(_.messages).length shouldBe messages.length
  }

  it should "preserve message order within blocks" in {
    val messages = ContextTestFixtures.conversationWithTools.messages

    val result = SemanticBlocks.groupIntoSemanticBlocks(messages)
    result.isRight shouldBe true

    val allMessagesFromBlocks = result.toOption.get.flatMap(_.messages)

    // Messages should appear in same order
    allMessagesFromBlocks.zip(messages).foreach { case (fromBlock, original) =>
      fromBlock.content shouldBe original.content
    }
  }

  // ============ System Messages and Other Blocks ============

  "SemanticBlock.addSystemMessage" should "append the message and clear the expecting flag" in {
    val completed = SemanticBlock.startUserBlock(user).addSystemMessage(system)
    completed.messages shouldBe Seq(user, system)
    completed.blockType shouldBe SemanticBlockType.UserAssistantPair
    completed.expectingAssistantResponse shouldBe false
  }

  "SemanticBlock.standaloneSystem" should "create a non-expecting block typed StandaloneAssistant" in {
    val block = SemanticBlock.standaloneSystem(system)
    block.messages shouldBe Seq(system)
    block.blockType shouldBe SemanticBlockType.StandaloneAssistant
    block.expectingAssistantResponse shouldBe false
  }

  "SemanticBlock.standaloneMessage" should "create a non-expecting block typed Other" in {
    val block = SemanticBlock.standaloneMessage(user)
    block.messages shouldBe Seq(user)
    block.blockType shouldBe SemanticBlockType.Other
    block.expectingAssistantResponse shouldBe false
  }

  // ============ Block Summaries ============

  "SemanticBlock.getBlockSummary" should "show the first 50 characters of a pair's question" in {
    SemanticBlock.startUserBlock(UserMessage("q" * 60)).addAssistantMessage(done).getBlockSummary shouldBe
      s"Q&A pair: '${"q" * 50}...'"
  }

  it should "show the first 50 characters of a standalone assistant or system message" in {
    SemanticBlock.standaloneAssistant(AssistantMessage("a" * 60)).getBlockSummary shouldBe
      s"Assistant message: '${"a" * 50}...'"
    SemanticBlock.standaloneSystem(system).getBlockSummary shouldBe
      "Assistant message: 'You are a helpful assistant.'"
  }

  it should "add ... only when it cut the message (#4078)" in {
    SemanticBlock.startUserBlock(UserMessage("q" * 50)).addAssistantMessage(done).getBlockSummary shouldBe
      s"Q&A pair: '${"q" * 50}'"
    SemanticBlock.startUserBlock(UserMessage("q" * 51)).addAssistantMessage(done).getBlockSummary shouldBe
      s"Q&A pair: '${"q" * 50}...'"
  }

  it should "not cut a message inside an emoji that straddles character 50 (#4078)" in {
    val text    = ("x" * 49) + "\uD83D\uDE00" + "tail" // the emoji's high half is char 49: a cut at 50 would split it
    val summary = SemanticBlock.standaloneAssistant(AssistantMessage(text)).getBlockSummary
    summary shouldBe s"Assistant message: '${"x" * 49}...'"
    summary.codePoints().anyMatch(cp => cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) shouldBe false
  }

  it should "name the class of a tool block's first message" in {
    SemanticBlock.standaloneTool(toolResult).getBlockSummary shouldBe "Tool interaction: ToolMessage"
  }

  it should "count the messages of a block of another type" in {
    SemanticBlock.standaloneMessage(user).withMessages(Seq(user, done)).getBlockSummary shouldBe
      "Other block: 2 messages"
  }
}
