package org.llm4s.agent.memory

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * The entity extraction prompt quotes the text whole: a Markdown table keeps the `|` that starts each row. It was built
 * with `s"""...""".stripMargin`, which also stripped the lines of the text.
 */
class EntityPromptTableSpec extends AnyFlatSpec with Matchers {

  private val table = "| Plan | Seats |\n|------|-------|\n| Pro  | 5     |"

  "LLMMemoryManager.extractEntities" should "keep a table in the text whole" in {
    var prompt = ""
    val client = new LLMClient {
      override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
        prompt = conversation.messages.collect { case m: UserMessage => m.content }.mkString("\n")
        Right(Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(text = Some("[]"))))
      }
      override def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      override def contextWindow: Int     = 8192
      override def reserveCompletion: Int = 512
    }
    LLMMemoryManager(MemoryManagerConfig.default, InMemoryStore.empty, client).extractEntities(table, None)
    prompt should include(table)
  }
}
