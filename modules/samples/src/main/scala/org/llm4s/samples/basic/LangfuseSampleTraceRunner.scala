package org.llm4s.samples.basic

import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  SystemMessage,
  ToolCall,
  ToolCallId,
  ToolMessage,
  UsageSummary,
  UserMessage
}
import org.llm4s.trace.{ ConsoleTracing, TraceEvent, Tracing }

/**
 * Sends one made-up agent run, with a user query, an assistant reply, a tool call and its result, to the configured
 * tracing backend, so you can see how a run looks in Langfuse without calling a model.
 *
 * With no backend configured it falls back to console tracing.
 *
 * @needs api-key `TRACING_MODE=langfuse`, `LANGFUSE_PUBLIC_KEY` and `LANGFUSE_SECRET_KEY` to reach Langfuse; without
 *   them the trace is printed to the console
 */
object LangfuseSampleTraceRunner {
  def main(args: Array[String]): Unit =
    exportSampleTrace()

  def exportSampleTrace(): Unit = {
    // Create a fake agent state event with a user query, assistant reply, and tool call
    val toolCall     = ToolCall(ToolCallId("tool-1"), "search", ujson.Obj("query" -> "Scala Langfuse integration"))
    val assistantMsg = AssistantMessage("Let me search for that...", Seq(toolCall))
    val toolMsg      = ToolMessage("tool-1", ToolCallId("{\"result\":\"Here is what I found...\"}"))
    val userMsg      = UserMessage("How do I integrate Scala with Langfuse?")
    val sysMsg       = SystemMessage("You are a helpful assistant.")
    val messages     = Seq(sysMsg, userMsg, assistantMsg, toolMsg)
    val fakeState = TraceEvent.AgentRunEnded(
      threadId = "sample-thread",
      runId = java.util.UUID.randomUUID().toString,
      agent = "sample-agent",
      status = TraceEvent.RunStatus.Completed,
      messages = messages,
      usage = UsageSummary()
    )
    val tracer = Llm4sConfig
      .tracing()
      .flatMap(Tracing.fromSettings)
      .fold(_ => new ConsoleTracing(), identity)
    tracer.traceEvent(fakeState)
  }
}
