package org.llm4s.samples.basic

import org.llm4s.agent.Agent
import org.llm4s.agent.guardrails.builtin.LengthCheck
import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.Result

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * The trace events an agent run emits, with a scripted model. An agent built with `withTracing` sends its events to a
 * small recording tracer. One run completes; the next is blocked by an input guardrail. Each run ends with one
 * `TraceEvent.AgentRunEnded` carrying its status. To also see the events as they happen, pass
 * `TracingComposer.combine(console, recorder)`, with `console` from `Tracing.fromSettings`; the console tracer
 * prints timestamps, so this sample leaves it out to print the same output every time.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.basic.OfflineAgentTracingExample"`
 */
object OfflineAgentTracingExample {

  /** A tracer that keeps every event it is sent, for the sample to read back. */
  final class RecordingTracing extends Tracing {
    private val events = new ConcurrentLinkedQueue[TraceEvent]()

    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }

    def recorded: Vector[TraceEvent] = events.asScala.toVector
  }

  /**
   * One run's end, as its `AgentRunEnded` reported it.
   *
   * @param status     the run's status
   * @param blockedBy  the guardrail that blocked it, if one did
   */
  final case class RunEnd(status: TraceEvent.RunStatus, blockedBy: Option[String])

  /**
   * What the recorder saw, for `main` to print and for the spec to check.
   *
   * @param eventTypes   the distinct kinds of event recorded, in the order first seen
   * @param runEnds      each run's `AgentRunEnded`, in order
   * @param usages       the token usage of each recorded `TokenUsageRecorded`
   */
  final case class TracingResult(eventTypes: Vector[String], runEnds: Vector[RunEnd], usages: Vector[TokenUsage])

  val Usage: TokenUsage = TokenUsage(promptTokens = 12, completionTokens = 5, totalTokens = 17)

  /** Longer than the guardrail's limit of 10 characters. */
  val TooLong: String = "Please tell me everything about Scala."

  def run(): Result[TracingResult] = {
    val recorder = new RecordingTracing
    val client   = ScriptedLLMClient.always(Reply.text("Scala runs on the JVM.").withUsage(Usage))

    for {
      agent <- Agent
        .builder("tracer-demo", client)
        .withTracing(recorder)
        .withInputGuardrails(LengthCheck(1, 10))
        .build()
      _ <- agent.run("Hi")
      _ <- agent.run(TooLong)
    } yield {
      val events = recorder.recorded
      TracingResult(
        eventTypes = events.map(_.eventType).distinct,
        runEnds = events.collect { case e: TraceEvent.AgentRunEnded => RunEnd(e.status, e.blockedBy) },
        usages = events.collect { case e: TraceEvent.TokenUsageRecorded => e.usage }
      )
    }
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        println(s"event types recorded: ${result.eventTypes.mkString(", ")}")
        result.runEnds.zipWithIndex.foreach { case (end, i) =>
          println(s"run ${i + 1} ended: ${end.status.name}${end.blockedBy.fold("")(g => s", blocked by $g")}")
        }
        result.usages.foreach(u => println(s"token usage: ${u.promptTokens} in, ${u.completionTokens} out"))
      case Left(error) =>
        println(s"Agent tracing example failed: ${error.formatted}")
        sys.exit(1)
    }
}
