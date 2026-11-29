package org.llm4s.codegen

import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.agent.graph.tool.ToolSet
import org.llm4s.agent.harness.{ ExecuteTool, FileTools }
import org.llm4s.agent.harness.workspace.{ WorkspaceFileBackend, WorkspaceSandboxBackend }
import org.llm4s.shared.WorkspaceSandboxConfig
import org.llm4s.workspace.{ ContainerOptions, ContainerisedWorkspace }
import org.slf4j.LoggerFactory
import org.llm4s.types.Result
import org.llm4s.error.{ ExecutionError, ValidationError }

/**
 * A worker for code generation and manipulation tasks.
 * CodeWorker combines a workspace environment with an LLM agent to handle
 * tasks involving code base understanding, modification, and generation.
 *
 * The agent's commands run in the container without a shell, and only programs on the runner's allowlist run
 * (#1756); a build tool the task needs, such as `sbt`, goes in `extraAllowedCommands`.
 *
 * @param sourceDirectory      The directory containing the codebase to work with
 * @param imageName            The workspace-runner image
 * @param hostPort             The host port for the container
 * @param client               The LLM that drives the agent
 * @param extraAllowedCommands Programs the runner may run besides its default allowlist, for example `Set("sbt")`
 * @param sandboxConfig        The runner's whole sandbox config, or `None` for its profile
 * @param containerOptions     How the container is started: its startup wait, resource limits and user (#3063, #3064)
 */
class CodeWorker(
  sourceDirectory: String,
  imageName: String,
  hostPort: Int,
  client: LLMClient,
  extraAllowedCommands: Set[String] = Set.empty,
  sandboxConfig: Option[WorkspaceSandboxConfig] = None,
  containerOptions: ContainerOptions = ContainerOptions()
) extends AutoCloseable {
  private val logger = LoggerFactory.getLogger(getClass)
  private val workspace =
    new ContainerisedWorkspace(
      sourceDirectory,
      imageName,
      hostPort,
      extraAllowedCommands,
      sandboxConfig,
      options = containerOptions
    )

  /**
   * The harness's file tools over the workspace's files, and `execute` over its sandbox (design §4.33): every
   * file change and command is ordered by its locks and replayed through C4's guards.
   */
  private val toolSetResult: Result[ToolSet] = for {
    files   <- WorkspaceFileBackend(CodeWorker.WorkspaceId, workspace)
    sandbox <- WorkspaceSandboxBackend(CodeWorker.WorkspaceId, workspace)
    tools   <- ToolSet.of((FileTools(files) :+ ExecuteTool(sandbox))*)
  } yield tools

  /**
   * Initialize the workspace and prepare for code tasks
   * @return true if the workspace was initialized successfully
   */
  def initialize(): Boolean = {
    logger.info(s"Initializing CodeWorker for directory: $sourceDirectory")
    workspace.startContainer()
  }

  /** Initializes the workspace as [[initialize]] does, or says why it could not start (#3063). */
  def start(): Result[Unit] = {
    logger.info(s"Initializing CodeWorker for directory: $sourceDirectory")
    workspace.start()
  }

  /**
   * Execute a code task and return the result
   * @param task The description of the code task to perform
   * @param maxSteps Maximum number of model calls to run (None for the agent's default)
   * @return Either an error or the agent's result
   */
  def executeTask(
    task: String,
    maxSteps: Option[Int] = None
  ): Result[AgentResult] = {
    // a workspace that is not running fails here as a `Left`, never a throw out of a method typed `Result` (#3063)
    val ready: Result[Unit] =
      scala.util
        .Try(workspace.getWorkspaceInfo())
        .toEither
        .left
        .map(e => ExecutionError(s"The workspace is not usable: ${e.getMessage}", "workspace-info", cause = Some(e)))
        .flatMap { info =>
          if (info.root.isEmpty) Left(ValidationError("workspace", "Workspace is not initialized")) else Right(())
        }

    val result = for {
      _ <- ready
      _ = logger.info(s"Executing code task: $task")
      toolSet <- toolSetResult
      builder = Agent.builder("codegen", client).withToolSet(toolSet)
      agent   <- maxSteps.fold(builder)(builder.withMaxSteps).build()
      outcome <- agent.run(task)
    } yield outcome

    result match {
      case Right(outcome) =>
        logger.info(s"Task finished with status: ${outcome.status}")
        outcome.status match {
          case AgentStatus.Completed(_) => logger.info("Task completed successfully")
          case other                    => logger.warn(s"Task did not complete successfully: $other")
        }
      case Left(error) =>
        logger.error(s"Task execution failed: ${error.message}")
    }

    result
  }

  /**
   * Clean up resources when done
   */
  def shutdown(): Boolean = {
    logger.info("Shutting down CodeWorker")
    workspace.stopContainer()
  }

  override def close(): Unit =
    shutdown()
}

object CodeWorker {

  /** The name the worker's workspace has in its tools' lock keys: one worker, one workspace. */
  val WorkspaceId: String = "codegen"
}
