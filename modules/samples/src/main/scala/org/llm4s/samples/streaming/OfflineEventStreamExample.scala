package org.llm4s.samples.streaming

import org.llm4s.agent.Agent
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.agent.graph.{ EventHandlers, GraphRuntime, RunEvent, StreamEvent, ThreadId }
import org.llm4s.error.ValidationError
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/**
 * Live versus durable agent events, with a scripted model. The agent calls a `get_time` tool and then answers in
 * several text deltas. A listener passed to `agent.stream` hears the live events (`TextDelta`, `ToolCallStarted`) as
 * they happen; afterwards the thread's log is replayed with `runtime.subscribe(threadId, afterSeq = 0)`, and holds
 * only the durable events, which carry structure and counts but no text.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.streaming.OfflineEventStreamExample"`
 */
object OfflineEventStreamExample {
  final case class NoArgs() derives ReadWriter

  /**
   * What the sample heard, for `main` to print and for the spec to check.
   *
   * @param textDeltas  the text of each live `TextDelta`, in order
   * @param toolCalls   the tool named by each live `ToolCallStarted`
   * @param replayed    the durable events of the replay, as `#seq name`
   */
  final case class EventStreamResult(textDeltas: Vector[String], toolCalls: Vector[String], replayed: Vector[String])

  val Answer: String = "It is twelve o'clock."

  private val DemoThread = ThreadId("events-demo")
  private val ReplayWait = 5.seconds

  private val getTime: AgentTool[NoArgs] =
    AgentTool(AgentToolSpec[NoArgs]("get_time", "Tells the time", Schema.`object`[NoArgs]("No arguments"))) { (_, _) =>
      ToolOutcome.success(ToolContent.Json(ujson.Obj("time" -> "12:00")))
    }

  private def fail(why: String): ValidationError = ValidationError("event stream example", why)

  private def isTerminal(event: RunEvent): Boolean = event match {
    case RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunCancelled(_) | RunEvent.RunTimedOut(_) |
        RunEvent.RunFailed(_) =>
      true
    case _ => false
  }

  private def nameOf(event: RunEvent): String = event match {
    case RunEvent.Custom(name, _, _) => name
    case other                       => other.productPrefix
  }

  /** The thread's stored events, read back from the start, up to the end of the run. */
  private def replay(runtime: GraphRuntime): Result[Vector[String]] = {
    val seen = new AtomicReference(Vector.empty[String])
    val done = new CountDownLatch(1)
    runtime
      .subscribe(DemoThread, afterSeq = 0) {
        case StreamEvent.Durable(record) =>
          seen.updateAndGet(_ :+ s"#${record.seq} ${nameOf(record.event)}")
          if (isTerminal(record.event)) done.countDown()
        case _: StreamEvent.Disconnected => done.countDown()
        case _                           => ()
      }
      .flatMap { subscription =>
        val finished = done.await(ReplayWait.toMillis, TimeUnit.MILLISECONDS)
        subscription.cancel()
        Either.cond(finished, seen.get, fail("the replay did not reach the end of the run"))
      }
  }

  def run(): Result[EventStreamResult] = {
    val runtime = GraphRuntime.inMemory()
    val client  = ScriptedLLMClient.sequence(Reply.toolCall("get_time"), Reply.text(Answer)).withChunkSize(5)
    val deltas  = new AtomicReference(Vector.empty[String])
    val tools   = new AtomicReference(Vector.empty[String])
    val listener = EventHandlers
      .on(AgentEvents.TextDelta)(delta => deltas.updateAndGet(_ :+ delta.text): Unit)
      .on(AgentEvents.ToolCallStarted)(call => tools.updateAndGet(_ :+ call.tool): Unit)
      .otherwise(_ => ())

    for {
      toolSet  <- ToolSet.of(getTime)
      agent    <- Agent.builder("clock", client).withToolSet(toolSet).withStreaming().withRuntime(runtime).build()
      run      <- agent.stream(DemoThread, "What time is it?")(listener)
      _        <- run.await()
      replayed <- replay(runtime)
    } yield EventStreamResult(deltas.get, tools.get, replayed)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        println("Live events:")
        println(s"  tool calls started: ${result.toolCalls.mkString(", ")}")
        println(s"  text deltas: ${result.textDeltas.map(d => s"\"$d\"").mkString(" + ")}")
        println(s"  answer: ${result.textDeltas.mkString}")
        println("Durable events replayed from the thread:")
        result.replayed.foreach(line => println(s"  $line"))
      case Left(error) =>
        println(s"Event stream example failed: ${error.formatted}")
        sys.exit(1)
    }
}
