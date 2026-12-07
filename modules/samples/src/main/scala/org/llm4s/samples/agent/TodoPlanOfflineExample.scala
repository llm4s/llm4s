package org.llm4s.samples.agent

import org.llm4s.agent.Agent
import org.llm4s.agent.harness.TodoMiddleware
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, SystemMessage, ToolCall, ToolCallId, ToolMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Shows the plan `TodoMiddleware` keeps for an agent: the model writes it with the `write_todos` tool, sees it in its
 * system prompt on every later step, updates it on the next turn, and gets a tool error when a list is too long.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.TodoPlanOfflineExample"`
 */
object TodoPlanOfflineExample {

  final case class TodoPlanResult(
    firstCallPlan: Option[String],
    secondTurnPlan: String,
    answers: Vector[String],
    limitError: String
  )

  private val Outline = "Outline the report"
  private val Summary = "Write the summary"

  private def todo(content: String, status: String): ujson.Obj =
    ujson.Obj("content" -> content, "status" -> status)

  private def writeTodos(callId: String, todos: ujson.Obj*): AssistantMessage =
    AssistantMessage(None, Seq(ToolCall(ToolCallId(callId), "write_todos", ujson.Obj("todos" -> ujson.Arr(todos*)))))

  /** Turn one writes a two-item plan and answers; turn two marks the first item done and answers. */
  private def plannerClient: ScriptedClient = new ScriptedClient((_, callNumber) =>
    Right(callNumber match {
      case 1 => writeTodos("plan-1", todo(Outline, "in_progress"), todo(Summary, "pending"))
      case 2 => AssistantMessage("Plan written; starting on the outline.")
      case 3 => writeTodos("plan-2", todo(Outline, "done"), todo(Summary, "in_progress"))
      case _ => AssistantMessage("The outline is done; the summary is next.")
    })
  )

  /** Writes two items to a middleware that allows one, then answers. */
  private def overLimitClient: ScriptedClient = new ScriptedClient((_, callNumber) =>
    Right(
      if (callNumber == 1) writeTodos("plan-too-long", todo(Outline, "pending"), todo(Summary, "pending"))
      else AssistantMessage("I will keep the plan to one item.")
    )
  )

  /** The `Current plan:` section of the system prompt in `conversation`, up to the end of its block. */
  private def planIn(conversation: Conversation): Option[String] =
    conversation.messages.collectFirst { case s: SystemMessage => s.content }.flatMap { prompt =>
      val start = prompt.indexOf("Current plan:")
      Option.when(start >= 0) {
        val lines = prompt.substring(start).linesIterator.toVector
        val end   = lines.indexWhere(_.startsWith("</"))
        lines.take(if (end >= 0) end + 1 else lines.size).mkString("\n")
      }
    }

  private def toolResults(conversation: Conversation): Vector[String] =
    conversation.messages.collect { case m: ToolMessage => m.content }.toVector

  private def fail(why: String): ValidationError = ValidationError("todo plan example", why)

  def run(): Result[TodoPlanResult] = {
    val planner   = plannerClient
    val overLimit = overLimitClient

    for {
      agent   <- Agent.builder("planner", planner).withMiddleware(new TodoMiddleware()).build()
      first   <- agent.run("Plan a short report.")
      second  <- agent.continueConversation(first, "Continue")
      limited <- Agent.builder("planner", overLimit).withMiddleware(new TodoMiddleware(maxTodos = 1)).build()
      _       <- limited.run("Plan a short report.")
      answers <- Vector(first, second).foldLeft[Result[Vector[String]]](Right(Vector.empty)) { (acc, result) =>
        acc.flatMap(done => result.answer.map(done :+ _).toRight(fail(s"expected an answer, got ${result.status}")))
      }
      secondTurnPlan <- planner.calls
        .lift(2)
        .flatMap { case (conversation, _) => planIn(conversation) }
        .toRight(fail("the model saw no plan on its second turn"))
      limitError <- overLimit.calls
        .lift(1)
        .flatMap { case (conversation, _) => toolResults(conversation).headOption }
        .toRight(fail("the model got no tool result for the over-long plan"))
    } yield TodoPlanResult(
      firstCallPlan = planner.calls.headOption.flatMap { case (conversation, _) => planIn(conversation) },
      secondTurnPlan = secondTurnPlan,
      answers = answers,
      limitError = limitError
    )
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        println(s"first call's plan: ${result.firstCallPlan.getOrElse("(none)")}")
        println("plan the model saw on its second turn:")
        println(result.secondTurnPlan)
        result.answers.zipWithIndex.foreach { case (answer, i) => println(s"answer ${i + 1}: $answer") }
        println(s"tool error for a two-item plan with maxTodos = 1: ${result.limitError}")
      case Left(error) =>
        println(s"Todo plan example failed: ${error.formatted}")
        sys.exit(1)
    }
}
