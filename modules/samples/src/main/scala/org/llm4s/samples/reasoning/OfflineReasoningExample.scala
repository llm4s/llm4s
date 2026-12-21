package org.llm4s.samples.reasoning

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline counterpart to [[ReasoningModesExample]]: runs four reasoning calls against an in-process scripted
 * `ThinkingModel` (`ReasoningEffort.High`, `Thinking.budget(2048)`, `Thinking.Adaptive` with `ReasoningEffort.Low`,
 * and a streamed call emitting `thinkingDelta` chunks before `contentDelta` chunks), plus `Thinking.budget(0)` to
 * show validation failure as a `Left`.
 *
 * See `docs/guide/providers.md` for how each real provider maps `ReasoningEffort` and `Thinking`.
 *
 * Run with no API key and no network:
 * `sbt "samples/runMain org.llm4s.samples.reasoning.OfflineReasoningExample"`
 */
object OfflineReasoningExample {

  val ThinkingText: String  = "Let's compute 15% of 847: 10% is 84.7, 5% is 42.35, and 84.7 + 42.35 = 127.05."
  val AnswerText: String    = "15% of 847 is 127.05."
  val PromptTokens: Int     = 24
  val CompletionTokens: Int = 12
  val ThinkingTokens: Int   = 48
  val TotalTokens: Int      = PromptTokens + CompletionTokens + ThinkingTokens

  final case class CallRecord(label: String, receivedOptions: CompletionOptions, completion: Completion)

  final case class ReasoningRunResult(
    calls: Vector[CallRecord],
    thinkingDeltas: Vector[String],
    contentDeltas: Vector[String],
    invalidBudget: Result[Thinking]
  )

  final private class ThinkingModel extends LLMClient {
    private val seen = new AtomicReference(Vector.empty[CompletionOptions])

    def recordedOptions: Vector[CompletionOptions] = seen.get

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val callNumber = seen.updateAndGet(_ :+ options).size
      val message    = AssistantMessage(AnswerText).withThinking(ThinkingText)
      val usage = TokenUsage(
        promptTokens = PromptTokens,
        completionTokens = CompletionTokens,
        totalTokens = TotalTokens
      ).withThinkingTokens(ThinkingTokens)

      Right(
        Completion(
          id = s"thinking-$callNumber",
          created = Instant.EPOCH,
          model = ModelName("scripted-thinking"),
          message = message,
          usage = Some(usage),
          finishReason = FinishReason.Stop
        )
      )
    }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      complete(conversation, options).map { completion =>
        completion.thinking
          .getOrElse("")
          .split("(?<=\\s)")
          .filter(_.nonEmpty)
          .foreach(piece => onChunk(StreamedChunk(id = completion.id, contentDelta = None).withThinkingDelta(piece)))

        completion.content
          .split("(?<=\\s)")
          .filter(_.nonEmpty)
          .foreach(piece => onChunk(StreamedChunk(id = completion.id, contentDelta = Some(piece))))

        onChunk(StreamedChunk(id = completion.id, contentDelta = None, finishReason = Some(FinishReason.Stop)))
        completion
      }

    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 1024
  }

  def run(): Result[ReasoningRunResult] = {
    val model        = new ThinkingModel
    val conversation = Conversation(Seq(UserMessage("What is 15% of 847?")))

    val effortHighOptions = CompletionOptions().withReasoning(ReasoningEffort.High)
    val adaptiveLowOptions =
      CompletionOptions().withThinking(Thinking.Adaptive).withReasoning(ReasoningEffort.Low)
    val streamedMediumOptions = CompletionOptions().withReasoning(ReasoningEffort.Medium)

    val thinkingDeltas = new AtomicReference(Vector.empty[String])
    val contentDeltas  = new AtomicReference(Vector.empty[String])

    for {
      budget2048 <- Thinking.budget(2048)
      budgetOptions = CompletionOptions().withThinking(budget2048)

      first  <- model.complete(conversation, effortHighOptions)
      second <- model.complete(conversation, budgetOptions)
      third  <- model.complete(conversation, adaptiveLowOptions)
      fourth <- model.streamComplete(conversation, streamedMediumOptions) { chunk =>
        chunk.thinkingDelta.foreach(delta => thinkingDeltas.updateAndGet(_ :+ delta))
        chunk.contentDelta.foreach(delta => contentDeltas.updateAndGet(_ :+ delta))
      }
    } yield {
      val recorded = model.recordedOptions
      val records = Vector(
        CallRecord("1. ReasoningEffort.High", recorded(0), first),
        CallRecord("2. Thinking.budget(2048)", recorded(1), second),
        CallRecord("3. Thinking.Adaptive + ReasoningEffort.Low", recorded(2), third),
        CallRecord("4. Streamed (ReasoningEffort.Medium)", recorded(3), fourth)
      )
      ReasoningRunResult(
        calls = records,
        thinkingDeltas = thinkingDeltas.get,
        contentDeltas = contentDeltas.get,
        invalidBudget = Thinking.budget(0)
      )
    }
  }

  private def printOptions(options: CompletionOptions): Unit = {
    val reasoning = options.reasoning.map(_.name).getOrElse("none")
    val thinking  = options.thinking.map(_.toString).getOrElse("none")
    val budget    = options.effectiveBudgetTokens.map(_.toString).getOrElse("none")
    println(s"  options received: reasoning=$reasoning, thinking=$thinking, effectiveBudgetTokens=$budget")
  }

  private def printReply(completion: Completion): Unit = {
    val thinking       = completion.thinking.getOrElse("(none)")
    val thinkingTokens = completion.usage.flatMap(_.thinkingTokens).map(_.toString).getOrElse("none")
    println(s"  thinking: $thinking")
    println(s"  content: ${completion.content}")
    println(s"  thinkingTokens: $thinkingTokens")
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        result.calls.foreach { call =>
          println(call.label)
          printOptions(call.receivedOptions)
          printReply(call.completion)
        }
        println("Streamed deltas:")
        println(s"  thinkingDeltas: ${result.thinkingDeltas.map(d => s"\"$d\"").mkString(" + ")}")
        println(s"  contentDeltas: ${result.contentDeltas.map(d => s"\"$d\"").mkString(" + ")}")
        println(s"Thinking.budget(0): ${result.invalidBudget}")
      case Left(error) =>
        println(s"Offline reasoning example failed: ${error.formatted}")
        sys.exit(1)
    }
}
