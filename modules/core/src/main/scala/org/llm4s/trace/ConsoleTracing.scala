package org.llm4s.trace

import org.llm4s.annotation.Stable
import org.llm4s.error.{ ConfigurationError, UnknownError }
import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.types.Result
import org.llm4s.util.CodePointBoundary
import scala.util.Try

/**
 * Console-based [[Tracing]] implementation with colored, formatted output.
 *
 * Prints trace events to standard output with ANSI color formatting
 * for improved readability during development and debugging.
 * Returns `Result[Unit]` to support functional composition.
 *
 * == Content is withheld unless enabled ==
 *
 * By default it prints metadata only: each event's type, timestamp, model, ids, tool names,
 * success flags, durations, token counts (prompt-cache reads and writes included) and costs.
 * Text that may hold personal or confidential data - the content of `CompletionReceived`, the input and
 * output of `ToolExecuted`, the field values of a `CustomEvent` (whose data is defined by whoever
 * emits it, so may hold anything), and the message and context of an error - is replaced
 * by `[withheld: N chars]` (a `CustomEvent` shows its field names). Standard output is often
 * collected into logs kept outside the controls applied to the conversation itself (#2311).
 *
 * Pass `captureContent = true`, or set `llm4s.tracing.console.captureContent = true`
 * (`LLM4S_TRACING_CONSOLE_CAPTURE_CONTENT=true`) when the tracer is built from
 * `Llm4sConfig.tracing()`, to print that text as well, truncated for readability.
 *
 * == Features ==
 *
 *  - Color-coded output by event type (errors in red, success in green, etc.)
 *  - Visual separators and headers for different trace sections
 *  - Formatted display of all [[TraceEvent]] types
 *  - Truncation of long JSON content for readability
 *  - Timestamps on all events
 *
 * == Usage ==
 *
 * {{{
 * val tracing: Tracing = new ConsoleTracing()            // metadata only
 * val verbose: Tracing = new ConsoleTracing(captureContent = true) // queries, answers, tool I/O too
 *
 * // Trace events functionally
 * for {
 *   _ <- tracing.traceEvent(TraceEvent.CustomEvent("query_received", ujson.Obj("tools" -> 1)))
 *   _ <- tracing.traceTokenUsage(TokenUsage(100, 50, 150), "gpt-4", "completion")
 * } yield ()
 * }}}
 *
 * @see [[NoOpTracing]] for silent tracing
 * @see `LangfuseTracing` in `llm4s-observability` for production observability
 * @see [[AnsiColors]] for color constants used
 *
 * @param captureContent print prompts, completions, tool input/output, custom event data and
 *                       error messages; `false` (the default) prints metadata only
 */
@Stable
class ConsoleTracing(val captureContent: Boolean) extends Tracing with TraceScrubbing.ScrubsKnownSecrets {

  override def capturesContent: Boolean = captureContent
  import AnsiColors._

  /** A console tracer that prints metadata only: no prompt, completion or tool content. */
  def this() = this(false)

  private def printHeader(title: String): Unit = {
    val sep = separator()
    println(s"$CYAN$BOLD$sep$RESET")
    println(s"$CYAN$BOLD$title$RESET")
    println(s"$CYAN$BOLD$sep$RESET")
  }

  private def printSubHeader(title: String, color: String): Unit =
    println(s"$color$BOLD--- $title ---$RESET")

  private def formatJson(json: String, maxLength: Int): String =
    if (json.length > maxLength) {
      CodePointBoundary.take(json, maxLength) + "..."
    } else {
      json
    }

  // `label: value`, truncated at `maxLength`, when content is captured; otherwise only its length.
  private def content(label: String, value: String, maxLength: Int): String =
    if (captureContent) s"$label: ${formatJson(value, maxLength)}"
    else s"$label: [withheld: ${value.length} chars]"

  private def customData(data: ujson.Value): String =
    if (captureContent) s"Data: $data"
    else
      data match {
        case obj: ujson.Obj => s"Fields: ${obj.obj.keys.mkString(", ")}"
        case _              => "Data: [withheld]"
      }

  /** `value` to `decimals` places, with `.` and ASCII digits whatever the default locale is. */
  private def fixed(value: Double, decimals: Int): String =
    s"%.${decimals}f".formatLocal(java.util.Locale.ROOT, value)

  // The prompt-cache parts of the prompt count; a count the provider did not report prints nothing.
  private def printCacheTokens(usage: TokenUsage): Unit = {
    usage.cachedTokens.foreach(t => println(s"${MAGENTA}Cached Tokens: $t$RESET"))
    usage.cacheCreationTokens.foreach(t => println(s"${MAGENTA}Cache Write Tokens: $t$RESET"))
  }

  // Every registered credential is scrubbed from the event's fields, and again from the text printed, which joins
  // fields (a custom event's keys, a label and its value) into strings no single field held (#1965).
  def traceEvent(event: TraceEvent): Result[Unit] = {
    val printed = new java.io.ByteArrayOutputStream()
    val result =
      Console.withOut(new java.io.PrintStream(printed, true, java.nio.charset.StandardCharsets.UTF_8))(
        render(TraceScrubbing.event(event))
      )
    Console.out.print(TraceScrubbing.text(printed.toString(java.nio.charset.StandardCharsets.UTF_8)))
    Console.out.flush()
    result
  }

  private def render(event: TraceEvent): Result[Unit] =
    Try {
      event match {
        case e: TraceEvent.CompletionReceived =>
          println()
          printHeader("COMPLETION RECEIVED")
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${GREEN}Model: ${e.model}$RESET")
          println(s"${GREEN}ID: ${e.id}$RESET")
          println(s"${GREEN}Tool Calls: ${e.toolCalls}$RESET")
          e.servedTier.foreach(t => println(s"${GREEN}Served Tier: ${TraceEvent.serviceTierName(t)}$RESET"))
          println(s"${GREEN}${content("Content", e.content, 200)}$RESET")
          println()

        case e: TraceEvent.ToolExecuted =>
          println()
          printSubHeader("TOOL EXECUTED", CYAN)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${CYAN}Tool: ${e.name}$RESET")
          println(s"${CYAN}Success: ${e.success}$RESET")
          println(s"${CYAN}Duration: ${e.duration.toMillis}ms$RESET")
          println(s"${YELLOW}${content("Input", e.input, 100)}$RESET")
          println(s"${GREEN}${content("Output", e.output, 100)}$RESET")
          println()

        case e: TraceEvent.ErrorOccurred =>
          println()
          printHeader("ERROR OCCURRED")
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${RED}Type: ${e.errorType}$RESET")
          println(s"${RED}${content("Message", e.message, Int.MaxValue)}$RESET")
          println(s"${RED}${content("Context", e.context, Int.MaxValue)}$RESET")
          e.usage.foreach { u =>
            println(s"${MAGENTA}Prompt Tokens: ${u.promptTokens}$RESET")
            printCacheTokens(u)
            println(s"${MAGENTA}Output Tokens: ${u.totalOutputTokens}$RESET")
            println(s"${MAGENTA}Total Tokens: ${u.totalTokens}$RESET")
          }
          println()

        case e: TraceEvent.TokenUsageRecorded =>
          println()
          printSubHeader("TOKEN USAGE", MAGENTA)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${MAGENTA}Model: ${e.model}$RESET")
          println(s"${MAGENTA}Operation: ${e.operation}$RESET")
          println(s"${MAGENTA}Prompt Tokens: ${e.usage.promptTokens}$RESET")
          printCacheTokens(e.usage)
          println(s"${MAGENTA}Completion Tokens: ${e.usage.completionTokens}$RESET")
          e.usage.thinkingTokens.foreach(t => println(s"${MAGENTA}Thinking Tokens: $t$RESET"))
          println(s"${MAGENTA}Output Tokens: ${e.usage.totalOutputTokens}$RESET")
          println(s"${MAGENTA}Total Tokens: ${e.usage.totalTokens}$RESET")
          println()

        case e: TraceEvent.AgentRunEnded =>
          println()
          printSubHeader("AGENT RUN ENDED", BLUE)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          val blockedBy = e.blockedBy.fold("")(guardrail => s" by $guardrail")
          val active    = e.activeAgent.filter(_ != e.agent).fold("")(agent => s"  Active agent: $agent")
          println(s"${BLUE}Agent: ${e.agent}  Status: ${e.status.name}$blockedBy$active$RESET")
          println(s"${BLUE}Thread: ${e.threadId}  Run: ${e.runId}$RESET")
          println(
            s"${BLUE}Messages: ${e.messages.size}  Tokens: ${e.usage.inputTokens} in / ${e.usage.outputTokens} out$RESET"
          )
          println()

        case e: TraceEvent.CustomEvent =>
          println()
          printSubHeader("CUSTOM EVENT", YELLOW)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${YELLOW}Name: ${e.name}$RESET")
          println(s"${YELLOW}${customData(e.data)}$RESET")
          println()

        case e: TraceEvent.EmbeddingUsageRecorded =>
          println()
          printSubHeader("EMBEDDING USAGE", MAGENTA)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${MAGENTA}Model: ${e.model}$RESET")
          println(s"${MAGENTA}Operation: ${e.operation}$RESET")
          println(s"${MAGENTA}Input Count: ${e.inputCount}$RESET")
          println(s"${MAGENTA}Prompt Tokens: ${e.usage.promptTokens}$RESET")
          println(s"${MAGENTA}Total Tokens: ${e.usage.totalTokens}$RESET")
          println()

        case e: TraceEvent.CostRecorded =>
          println()
          printSubHeader("COST RECORDED", YELLOW)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${YELLOW}Model: ${e.model}$RESET")
          println(s"${YELLOW}Operation: ${e.operation}$RESET")
          println(s"${YELLOW}Token Count: ${e.tokenCount}$RESET")
          println(s"${YELLOW}Cost Type: ${e.costType}$RESET")
          println(s"${YELLOW}Cost (USD): $$${fixed(e.costUsd, 6)}$RESET")
          println()

        case e: TraceEvent.CacheHit =>
          println()
          printSubHeader("CACHE HIT", GREEN)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${GREEN}Similarity: ${fixed(e.similarity, 4)}$RESET")
          println(s"${GREEN}Threshold: ${fixed(e.threshold, 4)}$RESET")
          println()

        case e: TraceEvent.CacheMiss =>
          println()
          printSubHeader("CACHE MISS", YELLOW)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${YELLOW}Reason: ${e.reason.value}$RESET")
          println()

        case e: TraceEvent.ImageGenerationCompleted =>
          println()
          printSubHeader("IMAGE GENERATION COMPLETED", if (e.success) GREEN else RED)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${GREEN}Model: ${e.model}$RESET")
          e.provider.foreach(p => println(s"${GREEN}Provider: ${p.asString}$RESET"))
          println(s"${GREEN}Operation: ${e.operation}$RESET")
          println(s"${GREEN}Images: ${e.imageCount}$RESET")
          println(s"${GREEN}Size: ${e.size}$RESET")
          println(s"${GREEN}Quality: ${e.quality}$RESET")
          println(s"${GREEN}Duration: ${e.duration.toMillis}ms$RESET")
          println(s"${GREEN}Success: ${e.success}$RESET")
          e.costUsd.foreach(c => println(s"${YELLOW}Cost (USD): $$${fixed(c, 6)}$RESET"))
          e.errorMessage.foreach(m => println(s"${RED}${content("Error", m, Int.MaxValue)}$RESET"))
          println()

        case e: TraceEvent.RAGOperationCompleted =>
          println()
          printSubHeader("RAG OPERATION COMPLETED", CYAN)
          println(s"${GRAY}Timestamp: ${e.timestamp}$RESET")
          println(s"${CYAN}Operation: ${e.operation}$RESET")
          println(s"${CYAN}Duration: ${e.duration.toMillis}ms$RESET")
          e.embeddingTokens.foreach(t => println(s"${CYAN}Embedding Tokens: $t$RESET"))
          e.llmPromptTokens.foreach(t => println(s"${CYAN}LLM Prompt Tokens: $t$RESET"))
          e.llmCompletionTokens.foreach(t => println(s"${CYAN}LLM Completion Tokens: $t$RESET"))
          e.totalCostUsd.foreach(c => println(s"${CYAN}Total Cost (USD): $$${fixed(c, 6)}$RESET"))
          e.stageDurations.toSeq.sortBy(_._1).foreach { case (stage, d) =>
            println(s"${CYAN}Stage $stage: ${d.toMillis}ms$RESET")
          }
          println()
      }
    }.toEither.left.map(error => UnknownError(error.getMessage, error))
}

object ConsoleTracing {

  /** The key, within `llm4s.tracing.console`, that turns content capture on. */
  private[trace] val CaptureContentKey = "captureContent"

  /**
   * Builds the tracer from the `llm4s.tracing.console` block, as `TracingSettings.extras`
   * carries it: `captureContent` is `true` or `false` (case-insensitive), `false` when absent.
   */
  private[trace] def fromExtras(extras: Map[String, String]): Result[ConsoleTracing] =
    extras.get(CaptureContentKey).map(_.trim.toLowerCase(java.util.Locale.ROOT)) match {
      case None | Some("false") => Right(new ConsoleTracing(false))
      case Some("true")         => Right(new ConsoleTracing(true))
      case Some(other) =>
        Left(
          ConfigurationError(
            s"llm4s.tracing.console.$CaptureContentKey must be true or false, but is '$other'."
          )
        )
    }
}
