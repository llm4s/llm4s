package org.llm4s.samples.workspace

import org.llm4s.agent.graph.InterruptId
import org.llm4s.agent.graph.middleware.PermissionRule
import org.llm4s.agent.graph.tool.Operation
import org.llm4s.agent.graph.toolloop.ApprovalRequest
import org.llm4s.agent.harness.workspace.{ WorkspaceFileBackend, WorkspaceSandboxBackend }
import org.llm4s.agent.harness.{ FileTools, HarnessProfile, PromptMode }
import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.shared.WorkspaceAgentInterface
import org.llm4s.types.Result

/**
 * A coding agent for a Scala CLI project (#4524): it compiles the project, reads the errors, proposes edits and runs
 * the tests again, until they pass.
 *
 *   - '''Files''': it reads the whole project, and changes only `/src`. A person approves each edit before it is
 *     applied. The tests and `project.scala` are out of its reach, so it cannot make a test pass by changing it. Scala
 *     CLI also reads `//> using` directives in `/src`, so look for one, such as a new dependency, in an edit you
 *     review. `/` is the project, so there is no path to a file outside it.
 *   - '''Commands''': [[Compile]] and [[Test]], and nothing else.
 *
 * It works in a workspace, which holds the files and runs the commands. `ScalaFixerOfflineExample` runs it with a
 * scripted model over a local directory, and `ScalaFixerExample` on the configured model in the workspace container.
 */
object ScalaFixer {

  // without Scala CLI's compilation server, which it cannot reach from a command of a workspace without network
  val Compile: String = "scala-cli compile --server=false ."
  val Test: String    = "scala-cli test --server=false ."

  /** The permission rules: what none of them matches is denied. */
  val rules: Vector[PermissionRule] = Vector(
    PermissionRule.allow(Operation.Read, "/**"),
    PermissionRule.ask(Operation.Write, "/src/**"),
    PermissionRule.allow(Operation.Execute, Compile),
    PermissionRule.allow(Operation.Execute, Test)
  )

  private val Instructions: String =
    s"""You fix Scala projects. The project is /, so run each command there, never in another workdir. Run
       |`$Compile` first, and read the errors and the source before you change anything. Change only files under
       |/src, with the smallest edit that fixes the cause. When the project compiles, run `$Test`, and fix the source
       |until every test passes. If an edit is rejected, do not propose it again.""".stripMargin

  /**
   * An edit the agent proposes: `before` is the text it replaces, or `None` when it writes the whole file. With
   * `everywhere` it replaces every occurrence of `before` in the file, not one.
   */
  final case class ProposedEdit(path: String, before: Option[String], after: String, everywhere: Boolean = false)

  /** A person's answer to a [[ProposedEdit]]. */
  enum Review {
    case Approve
    case Reject(reason: String)
  }

  /** The agent over the project in `workspace`. */
  def agent(client: LLMClient, workspace: WorkspaceAgentInterface): Result[Agent] =
    for {
      files   <- WorkspaceFileBackend("scala-project", workspace)
      sandbox <- WorkspaceSandboxBackend("scala-project", workspace)
      agent <- Agent
        .builder("scala-fixer", client)
        .withHarness(
          HarnessProfile()
            .withBackend(files)
            .withSandbox(sandbox)
            .withPermissions(rules)
            .withSystemPrompt(PromptMode.Suffix(Instructions))
        )
        .withMaxSteps(30)
        .build()
    } yield agent

  /** Runs `task`, asking `review` about each edit before it is applied, until the agent is done. */
  def run(agent: Agent, task: String)(review: ProposedEdit => Review): Result[AgentResult] = {
    @annotation.tailrec
    def reviewing(outcome: Result[AgentResult]): Result[AgentResult] =
      outcome match {
        case Right(waiting) =>
          waiting.status match {
            case AgentStatus.Suspended(suspension) if suspension.approvals.nonEmpty =>
              val answers = suspension.approvals.map((id, request) => answer(waiting, id, request, review)).toMap
              reviewing(agent.resume(waiting.threadId, answers))
            case _ => outcome
          }
        case Left(_) => outcome
      }
    reviewing(agent.run(task))
  }

  private def answer(
    waiting: AgentResult,
    id: InterruptId,
    request: ApprovalRequest,
    review: ProposedEdit => Review
  ): (InterruptId, ujson.Value) =
    proposed(request).map(review) match {
      case Some(Review.Approve)        => waiting.approve(id)
      case Some(Review.Reject(reason)) => waiting.reject(id, reason)
      case None                        => waiting.reject(id, "only an edit can be approved")
    }

  private def proposed(request: ApprovalRequest): Option[ProposedEdit] = {
    def text(name: String): Option[String] =
      request.call.arguments.objOpt.flatMap(_.get(name)).flatMap(_.strOpt)
    request.call.name match {
      case FileTools.EditFile =>
        for {
          path   <- text("path")
          before <- text("old_string")
          after  <- text("new_string")
        } yield ProposedEdit(
          path,
          Some(before),
          after,
          everywhere = request.call.arguments.obj.get("replace_all").flatMap(_.boolOpt).contains(true)
        )
      case FileTools.WriteFile =>
        for {
          path  <- text("path")
          after <- text("content")
        } yield ProposedEdit(path, None, after)
      case _ => None
    }
  }
}
