package org.llm4s.samples.agent

import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.agent.graph.toolloop.BreakpointRequest
import org.llm4s.agent.{ Agent, AgentBuilder, AgentNode, AgentStatus }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, ToolCall, ToolCallId, ToolMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.util.concurrent.atomic.AtomicInteger

/**
 * Shows static breakpoints: an agent that stops on every tool call, before it runs or after it ran, and continues it
 * with `result.proceed(id)`, using a scripted model, so it needs no API key, no network and no keyboard.
 *
 * A `lookup_order` tool counts how often it runs. The scripted model calls it once, then answers with what it returned.
 * Part 1 builds the agent with `.withInterruptBefore(AgentNode.Tool)`: the run ends `AgentStatus.Suspended` with the
 * call held before it runs, and `proceed` runs it. Part 2 uses `.withInterruptAfter(AgentNode.Tool)`: the call has
 * already run when the run stops, and `proceed` releases what follows it without running it again.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.BreakpointOfflineExample"`
 */
object BreakpointOfflineExample {
  final case class LookupOrderArgs(orderId: String) derives ReadWriter

  /**
   * One part of the sample: a run held by a breakpoint, then continued.
   *
   * @param held            the breakpoints the run stopped on
   * @param pending         the breakpoints `agent.pending(threadId)` reports for the held thread
   * @param lookupsAtStop   how often `lookup_order` had run when the run stopped
   * @param lookupsAtEnd    how often it had run once the run was continued to its answer
   * @param finalAnswer     the model's answer
   */
  final case class Part(
    held: Vector[BreakpointRequest],
    pending: Vector[BreakpointRequest],
    lookupsAtStop: Int,
    lookupsAtEnd: Int,
    finalAnswer: String
  )

  /** What the sample did, for `main` to print and for the spec to check. */
  final case class BreakpointResult(before: Part, after: Part)

  private val ToolName    = "lookup_order"
  private val OrderId     = "A-17"
  private val UserRequest = s"Where is order $OrderId?"

  private def lookupOrder(lookups: AtomicInteger): AgentTool[LookupOrderArgs] = {
    val spec = AgentToolSpec[LookupOrderArgs](
      ToolName,
      "Looks up an order's status",
      Schema
        .`object`[LookupOrderArgs]("An order lookup")
        .withRequiredField("orderId", Schema.string("The order id"))
    )

    AgentTool(spec) { (args, _) =>
      lookups.incrementAndGet()
      ToolOutcome.success(ToolContent.Json(ujson.Obj("orderId" -> args.orderId, "status" -> "shipped")))
    }
  }

  /** Calls `lookup_order` once, then answers with the tool result it saw. */
  private def scriptedClient: ScriptedClient = new ScriptedClient((conversation, callNumber) =>
    Right(
      if (callNumber == 1)
        AssistantMessage(None, Seq(ToolCall(ToolCallId("lookup-1"), ToolName, ujson.Obj("orderId" -> OrderId))))
      else {
        val seen = conversation.messages.collect { case message: ToolMessage => message.content }
        AssistantMessage(s"The lookup returned: ${seen.mkString("; ")}")
      }
    )
  )

  /** Runs one query on an agent built with `breakpoint`, then proceeds past every breakpoint it stops on. */
  private def holdAndProceed(breakpoint: AgentBuilder => AgentBuilder): Result[Part] = {
    val lookups = new AtomicInteger(0)

    for {
      tools  <- ToolSet.of(lookupOrder(lookups))
      agent  <- breakpoint(Agent.builder("assistant", scriptedClient).withToolSet(tools)).build()
      parked <- agent.run(UserRequest)
      held <- parked.status match {
        case AgentStatus.Suspended(suspension) if suspension.breakpoints.nonEmpty => Right(suspension.breakpoints)
        case other =>
          Left(ValidationError("breakpoint example", s"expected the run to stop on a breakpoint, got $other"))
      }
      lookupsAtStop = lookups.get
      pending   <- agent.pending(parked.threadId)
      completed <- agent.resume(parked.threadId, held.map { case (id, _) => parked.proceed(id) }.toMap)
      answer <- completed.answer.toRight(
        ValidationError("breakpoint example", s"expected a final answer, got ${completed.status}")
      )
    } yield Part(
      held = held.map(_._2),
      pending = pending.toVector.flatMap(_.breakpoints.map(_._2)),
      lookupsAtStop = lookupsAtStop,
      lookupsAtEnd = lookups.get,
      finalAnswer = answer
    )
  }

  def run(): Result[BreakpointResult] =
    for {
      before <- holdAndProceed(_.withInterruptBefore(AgentNode.Tool))
      after  <- holdAndProceed(_.withInterruptAfter(AgentNode.Tool))
    } yield BreakpointResult(before, after)

  private def describe(request: BreakpointRequest): String = {
    val call = request.call.fold("no call: it already ran")(c => s"${c.name}(${c.arguments.render()})")
    s"${request.node.value}, ${request.phase}, $call"
  }

  private def printPart(title: String, part: Part): Unit = {
    println(title)
    part.held.foreach(request => println(s"  held:    ${describe(request)}"))
    println(s"  agent.pending reports the same: ${part.pending == part.held}")
    println(s"  $ToolName had run ${part.lookupsAtStop} time(s) at the stop, ${part.lookupsAtEnd} after proceed")
    println(s"  final answer: ${part.finalAnswer}")
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        printPart("withInterruptBefore(AgentNode.Tool): the call is held before it runs", result.before)
        printPart("withInterruptAfter(AgentNode.Tool): the call is held after it ran", result.after)
      case Left(error) =>
        println(s"Breakpoint example failed: ${error.formatted}")
        sys.exit(1)
    }
}
