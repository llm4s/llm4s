package org.llm4s.rag

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.rag.benchmark.GroundTruthGenerator
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/**
 * A model sees the text a prompt quotes whole: a Markdown table in a turn or a document keeps the `|` that starts each
 * row. The prompts were built with `s"""...""".stripMargin`, which also stripped the lines of the values.
 */
class PromptTableSpec extends AnyFlatSpec with Matchers {

  private val table = "| Plan | Seats |\n|------|-------|\n| Pro  | 5     |"

  /** Records every user prompt and answers `reply`. */
  final private class Recording(reply: String) extends LLMClient {
    val prompts: mutable.Buffer[String] = mutable.Buffer.empty
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      prompts += conversation.messages.collect { case m: UserMessage => m.content }.mkString("\n")
      Right(Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(text = Some(reply))))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 512
  }

  "QuestionCondenser.llm" should "keep a table in an earlier turn whole" in {
    val client = new Recording("standalone")
    QuestionCondenser.llm(client).condense("And the price?", Seq(UserMessage(table), AssistantMessage("Noted.")))
    client.prompts.toSeq.head should include(table)
  }

  "GroundTruthGenerator" should "keep a table in a document whole" in {
    val single = new Recording("[]")
    new GroundTruthGenerator(single).generateFromDocument("plans", table)
    single.prompts.toSeq.head should include(table)

    val pair = new Recording("{}")
    new GroundTruthGenerator(pair).generateMultiHop(Seq("a" -> table, "b" -> table), count = 1)
    pair.prompts.toSeq.head.split(java.util.regex.Pattern.quote(table), -1).length shouldBe 3
  }
}
