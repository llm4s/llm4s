package org.llm4s.samples.agent

import org.llm4s.agent.Agent
import org.llm4s.agent.delegation.{ TaskRequest, TypedAgent }
import org.llm4s.agent.graph.{ CheckpointStatus, ThreadId }
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, ToolCall, ToolCallId, ToolMessage, UserMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * A lead agent delegating to a text subagent through the `task` tool, with a scripted model.
 *
 * The lead is offered the summariser with `withSubagents`. Its model calls `task` with `subagent_type` and a
 * `description`; the summariser runs on a child thread of its own, takes the description as its query, and its answer
 * comes back to the lead as the tool result. Both agents share one scripted client, which tells their conversations
 * apart by the system prompt.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.OfflineSubagentExample"`
 */
object OfflineSubagentExample {

  val LeadPrompt: String       = "You lead a small team. Delegate summaries to the summariser."
  val SummariserPrompt: String = "You summarise."

  val LeadThread: ThreadId = ThreadId("brief-1")
  val Query: String        = "Write a one-line brief on why the meeting moved."

  val Description: String =
    "Summarise in one sentence: the meeting moved from Monday to Thursday because the venue flooded, and the " +
      "agenda and attendees stay the same."
  val Summary: String = "The meeting moved to Thursday after the venue flooded; nothing else changed."

  /** The summariser: a text subagent, whose input is the `task` call's description and whose answer is text. */
  val summariser: TypedAgent[TaskRequest, String] =
    TypedAgent.text("summariser", "Summarises a passage in one sentence").withSystemPrompt(SummariserPrompt)

  /**
   * What the run did, for `main` to print and for the spec to check.
   *
   * @param leadTools      the tool names the lead's model was offered on its first call
   * @param childQuery     the first user message the summariser received
   * @param report         the tool result the lead's model received on its second call
   * @param answer         the lead's final answer
   * @param children       the lead thread's child threads: each one's agent and status
   */
  final case class Outcome(
    leadTools: Seq[String],
    childQuery: Option[String],
    report: Option[String],
    answer: Option[String],
    children: Vector[(String, CheckpointStatus)]
  )

  private def systemPrompt(conversation: Conversation): String =
    conversation.messages.headOption.map(_.content).getOrElse("")

  private def toolResults(conversation: Conversation): Seq[String] =
    conversation.messages.collect { case t: ToolMessage => t.content }

  /** The script: the lead delegates, the summariser summarises, then the lead answers with the summary. */
  private def reply(conversation: Conversation): Result[AssistantMessage] = {
    val prompt = systemPrompt(conversation)
    if (prompt.startsWith(SummariserPrompt)) Right(AssistantMessage(Summary))
    else
      toolResults(conversation).lastOption match {
        case None =>
          val task = ujson.Obj("subagent_type" -> "summariser", "description" -> Description)
          Right(AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), "task", task))))
        case Some(report) => Right(AssistantMessage(s"Brief: $report"))
      }
  }

  def run(): Result[Outcome] = {
    val client = new ScriptedClient((conversation, _) => reply(conversation))
    for {
      lead     <- Agent.builder("lead", client).withSystemPrompt(LeadPrompt).withSubagents(summariser).build()
      result   <- lead.run(LeadThread, Query)
      children <- lead.children(LeadThread)
    } yield {
      val leadCalls  = client.calls.filter { case (c, _) => systemPrompt(c).startsWith(LeadPrompt) }
      val childCalls = client.calls.filter { case (c, _) => systemPrompt(c).startsWith(SummariserPrompt) }
      Outcome(
        leadTools = leadCalls.headOption.toSeq.flatMap { case (_, options) => options.tools.map(_.name) },
        childQuery = childCalls.headOption.flatMap { case (c, _) =>
          c.messages.collectFirst { case u: UserMessage => u.content }
        },
        report = leadCalls.lift(1).flatMap { case (c, _) => toolResults(c).lastOption },
        answer = result.answer,
        children = children.map(child => (child.origin.agent.value, child.status))
      )
    }
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(outcome) =>
        println(s"The lead was offered: ${outcome.leadTools.mkString(", ")}")
        println(s"The summariser received: ${outcome.childQuery.getOrElse("(nothing)")}")
        println(s"Its report to the lead: ${outcome.report.getOrElse("(none)")}")
        println(s"The lead's answer: ${outcome.answer.getOrElse("(none)")}")
        println()
        println(s"Child threads of ${LeadThread.value}:")
        outcome.children.foreach { case (agent, status) => println(s"  $agent: $status") }
      case Left(error) =>
        println(s"Offline subagent example failed: ${error.formatted}")
        sys.exit(1)
    }
}
