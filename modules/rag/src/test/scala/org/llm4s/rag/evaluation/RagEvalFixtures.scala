package org.llm4s.rag.evaluation

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  StreamedChunk,
  TokenUsage
}
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** Clients for the RAG evaluation specs. */
private[evaluation] object RagEvalFixtures {

  /** A judge whose reply to its n-th call (from 0) and that call's prompt text `reply` decides; thread-safe. */
  final class ScriptedJudge(reply: (Int, String) => Result[String]) extends LLMClient {
    val calls = new AtomicInteger

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val n    = calls.getAndIncrement()
      val text = conversation.messages.map(_.content).mkString("\n")
      reply(n, text).map { content =>
        Completion(
          id = s"judge-$n",
          created = Instant.EPOCH,
          model = ModelName("judge-model"),
          message = AssistantMessage(content),
          usage = Some(TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15))
        )
      }
    }

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 1024
  }

  /** A judge that replies with `replies` in turn, the last one repeated. */
  def inTurn(replies: Result[String]*): ScriptedJudge =
    new ScriptedJudge((n, _) => replies(math.min(n, replies.size - 1)))
}
