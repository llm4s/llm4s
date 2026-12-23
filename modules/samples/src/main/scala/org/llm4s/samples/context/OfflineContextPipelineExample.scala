package org.llm4s.samples.context

import org.llm4s.context.{ ContextConfig, ContextManager, ContextStage, ConversationTokenCounter }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result

/**
 * Runs the whole `ContextManager` [pipeline](../guide/context-management) with no model. `ConversationFixtures.largeRealistic` is fitted into a
 * small budget, which tries all four stages: tool-output compaction, history digests, the LLM squeeze of the digests,
 * and the final trim. The squeeze is the one stage that needs a model, so a scripted client answers it with a short
 * digest. The sample prints each stage (applied or skipped, tokens before and after) and how many times the scripted
 * model was called, then runs the same conversation again with LLM compression off.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.context.OfflineContextPipelineExample"`
 *
 * The digest target is set low (see [[SummaryTokenTarget]]): the squeeze only runs when the digests are above it, and
 * the digests of this fixture are small.
 */
object OfflineContextPipelineExample {

  /** The token budget the conversation is fitted into: well below the fixture's size, so every stage is tried. */
  val Budget: Int = 1000

  /** The target for the digests, in tokens: the LLM squeeze runs on digests above it. */
  val SummaryTokenTarget: Int = 30

  /** What the scripted model answers to every squeeze call. The pipeline adds the `[HISTORY_SUMMARY]` marker itself. */
  val ScriptedDigest: String = "Architecture, monitoring and deployment were discussed."

  /** One stage of one run, for `main` to print and for the spec to check. */
  final case class StageFigures(stage: ContextStage, applied: Boolean, tokensBefore: Int, tokensAfter: Int)

  /**
   * One run of the pipeline.
   *
   * @param label         what the run shows
   * @param steps         one entry per stage, in the order they run
   * @param originalTokens the conversation's size before the pipeline
   * @param finalTokens    its size after
   * @param squeezeCalls   how many times the scripted model was called
   */
  final case class PipelineRun(
    label: String,
    steps: Vector[StageFigures],
    originalTokens: Int,
    finalTokens: Int,
    squeezeCalls: Int
  )

  /** The two runs: LLM compression on, and the same conversation with it off. */
  final case class Comparison(on: PipelineRun, off: PipelineRun)

  private val Config: ContextConfig = ContextConfig.default.withSummaryTokenTarget(SummaryTokenTarget)

  private def runWith(label: String, config: ContextConfig, counter: ConversationTokenCounter): Result[PipelineRun] = {
    val client = ScriptedLLMClient.always(Reply.text(ScriptedDigest))
    for {
      manager <- ContextManager.create(counter, config, Some(client))
      managed <- manager.manageContext(ConversationFixtures.largeRealistic, Budget)
    } yield PipelineRun(
      label = label,
      steps = managed.steps.map(s => StageFigures(s.stage, s.applied, s.tokensBefore, s.tokensAfter)).toVector,
      originalTokens = managed.originalTokens,
      finalTokens = managed.finalTokens,
      squeezeCalls = client.callCount
    )
  }

  def run(): Result[Comparison] =
    for {
      counter <- ConversationTokenCounter.cl100k()
      on      <- runWith("LLM compression on", Config, counter)
      off     <- runWith("LLM compression off", Config.withEnableLLMCompression(false), counter)
    } yield Comparison(on, off)

  private def printRun(run: PipelineRun): Unit = {
    println(s"${run.label} (budget $Budget tokens, digest target $SummaryTokenTarget tokens):")
    println(s"  conversation: ${run.originalTokens} -> ${run.finalTokens} tokens")
    run.steps.foreach { step =>
      val status = if (step.applied) "applied" else "skipped"
      val stage  = step.stage.toString.padTo(28, ' ')
      println(s"  $stage ${status.padTo(8, ' ')} ${step.tokensBefore} -> ${step.tokensAfter}")
    }
    println(s"  scripted model calls: ${run.squeezeCalls}")
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(comparison) =>
        printRun(comparison.on)
        println()
        printRun(comparison.off)
        println()
        println(
          s"Final size: ${comparison.on.finalTokens} tokens with the squeeze, " +
            s"${comparison.off.finalTokens} without it."
        )
      case Left(error) =>
        println(s"Context pipeline example failed: ${error.formatted}")
        sys.exit(1)
    }
}
