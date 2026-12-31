package org.llm4s.samples.workspace

import org.llm4s.shared.ReplaceOperation
import org.llm4s.workspace.ContainerisedWorkspace
import org.slf4j.LoggerFactory
import scala.util.{ Try, Using }
import org.llm4s.syntax.toResult

/**
 * Demonstrates the basic usage of the Workspace class
 */
final case class DemoSettings(
  workspaceDir: Option[String] = None,
  image: Option[String] = None,
  tag: Option[String] = None,
  repo: String = ContainerisedWorkspaceDemo.DefaultRepo,
  port: Int = ContainerisedWorkspaceDemo.DefaultPort,
  help: Boolean = false
)

object ContainerisedWorkspaceDemo {
  private val logger = LoggerFactory.getLogger(getClass)

  // Define a resource that manages the workspace container lifecycle
  def withWorkspaceContainer[T](workspace: ContainerisedWorkspace)(f: ContainerisedWorkspace => T): Try[T] =
    if (workspace.startContainer()) {
      logger.info("Container started successfully")
      Try(f(workspace))
    } else {
      throw new RuntimeException("Failed to start the workspace container")
    }

  private def usage(): Unit =
    println(
      """
        |Usage:
        |  sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ContainerisedWorkspaceDemo --image <repo/name:tag> [--port <port>] [--workspace <path>]"
        |  sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ContainerisedWorkspaceDemo --tag <tag> [--repo <repo/name>] [--port <port>] [--workspace <path>]"
        |
        |Options:
        |  --image       Full Docker image reference, e.g. "llm4s/workspace-runner:1.2.3" (takes precedence)
        |  --tag         Image tag only, e.g. "1.2.3" (requires/assumes a repo)
        |  --repo        Image repository/name, e.g. "llm4s/workspace-runner" (default with --tag: llm4s/workspace-runner)
        |  --port        Host port mapped to container 8080 (default: 8080)
        |  --workspace   Host path to mount at /workspace (default: ~/workspace-demo)
        |
        |Examples:
        |  sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ContainerisedWorkspaceDemo --image llm4s/workspace-runner:0.1.11-abc-SNAPSHOT --port 18080"
        |  sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ContainerisedWorkspaceDemo --tag 0.1.11-abc-SNAPSHOT --repo llm4s/workspace-runner"
        |
        |Notes:
        |  - Docker repository names must be lowercase.
        |  - Tags should avoid '+' characters (use '-' for Docker).
        |""".stripMargin
    )

  private[workspace] val DefaultRepo = "llm4s/workspace-runner"
  private[workspace] val DefaultPort = 8080

  private[workspace] def parseArgs(args: List[String]): Either[String, DemoSettings] = {
    @scala.annotation.tailrec
    def loop(rest: List[String], settings: DemoSettings): Either[String, DemoSettings] = rest match {
      case Nil                       => Right(settings)
      case ("-h" | "--help") :: tail => loop(tail, settings.copy(help = true))
      case arg :: tail if arg.startsWith("--") =>
        val eq                     = arg.indexOf('=')
        val name                   = if (eq >= 0) arg.substring(2, eq) else arg.substring(2)
        val inline: Option[String] = if (eq >= 0) Some(arg.substring(eq + 1)) else None
        val valueAndRest: Either[String, (String, List[String])] = inline match {
          case Some(value) => Right((value, tail))
          case None =>
            tail match {
              case value :: remaining if !value.startsWith("--") => Right((value, remaining))
              case _                                             => Left(s"--$name needs a value.")
            }
        }
        valueAndRest match {
          case Left(message) => Left(message)
          case Right((value, remaining)) =>
            val updated: Either[String, DemoSettings] = name match {
              case "workspace" => Right(settings.copy(workspaceDir = Some(value)))
              case "image"     => Right(settings.copy(image = Some(value)))
              case "tag"       => Right(settings.copy(tag = Some(value)))
              case "repo"      => Right(settings.copy(repo = value))
              case "port" =>
                value.toIntOption.filter(p => p >= 1 && p <= 65535) match {
                  case Some(port) => Right(settings.copy(port = port))
                  case None       => Left(s"--port must be a whole number from 1 to 65535, not '$value'.")
                }
              case other => Left(s"unknown argument '--$other'.")
            }
            updated match {
              case Left(message) => Left(message)
              case Right(next)   => loop(remaining, next)
            }
        }
      case arg :: _ => Left(s"unknown argument '$arg'.")
    }
    loop(args, DemoSettings())
  }

  def main(args: Array[String]): Unit = {
    val settings = parseArgs(args.toList) match {
      case Right(s) => s
      case Left(message) =>
        println(s"Error: $message\n")
        usage()
        return
    }
    if (settings.help) { usage(); return }

    val defaultWorkspace = System.getProperty("user.home") + "/workspace-demo"
    val workspaceDir     = settings.workspaceDir.getOrElse(defaultWorkspace)
    val imageOpt         = settings.image
    val tagOpt           = settings.tag
    val repo             = settings.repo
    val hostPort         = settings.port

    val imageName =
      if (imageOpt.isDefined) imageOpt.get
      else if (tagOpt.isDefined) s"$repo:${tagOpt.get}"
      else {
        println("Error: provide either --image <repo/name:tag> or --tag <tag> (optionally --repo <repo/name>).\n")
        usage(); return
      }

    val workspace = new ContainerisedWorkspace(workspaceDir, imageName, hostPort)
    logger.info(s"Using workspace directory: $workspaceDir")
    logger.info(s"Runner image: $imageName; host port: $hostPort")

    val result = Using.resource(workspace) { ws =>
      withWorkspaceContainer(ws) { _ =>
        // List the workspace directory
        val dirContents = workspace.exploreFiles("/workspace")
        logger.info(s"Initial directory contents: ${dirContents.files.map(_.path).mkString(", ")}")

        // Execute a simple command
        val echoResult = workspace.executeCommand("echo 'Hello from workspace'")
        logger.info(s"Echo command result (exit code ${echoResult.exitCode}): ${echoResult.stdout}")

        // Create a new file
        val touchResult = workspace.executeCommand("touch /workspace/test_file.txt")
        logger.info(s"Touch command exit code: ${touchResult.exitCode}")

        // A program and its arguments, not shell text: `;`, pipes and redirection are refused (#1756)
        val lsResult = workspace.executeCommand("ls -la")
        logger.info(s"ls exit code: ${lsResult.exitCode}")
        logger.info(s"ls output: ${lsResult.stdout}")

        // List the directory again to see the new file
        val updatedContents = workspace.exploreFiles("/workspace")
        logger.info(s"Updated directory contents: ${updatedContents.files.map(_.path).mkString(", ")}")

        // Write content to the file using the interface
        val writeResult = workspace.writeFile("/workspace/test_file.txt", "This is a test file")
        logger.info(s"Write to file success: ${writeResult.success}")

        // Read the file content using the interface
        val readResult = workspace.readFile("/workspace/test_file.txt")
        logger.info(s"File content: ${readResult.content}")

        // Modify the file using file operations
        val modifyResult = workspace.modifyFile(
          "/workspace/test_file.txt",
          List(
            ReplaceOperation(startLine = 0, endLine = 4, newContent = "This")
          )
        )
        logger.info(s"File modification success: ${modifyResult.success}")

        // Read the modified file
        val modifiedContent = workspace.readFile("/workspace/test_file.txt")
        logger.info(s"Modified file content: ${modifiedContent.content}")

        // Search for content in files
        val searchResult = workspace.searchFiles(
          List("/workspace"),
          "new line",
          "literal",
          recursive = Some(true)
        )
        logger.info(s"Search results: ${searchResult.matches.length} matches found")
        searchResult.matches.foreach(match_ => logger.info(s"Match in ${match_.path}: ${match_.matchText}"))

        // Get workspace info
        val workspaceInfo = workspace.getWorkspaceInfo()
        logger.info(s"Workspace info: ${workspaceInfo.root}")
      }
    } { ws =>
      // Cleanup: always try to stop the container
      if (ws.stopContainer()) {
        logger.info("Container stopped successfully")
      } else {
        logger.error("Failed to stop the container")
      }
    }

    result.toResult.fold(
      error => logger.error(s"Error during workspace demo: ${error.message}"),
      _ => logger.info("Workspace demo completed successfully")
    )
  }
}
