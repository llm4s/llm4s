package org.llm4s.workspace

import org.llm4s.agent.harness.FileBackend
import org.llm4s.agent.harness.workspace.WorkspaceFileBackend
import org.llm4s.agent.testkit.{ FileBackendContract, FileToolsContract }
import org.llm4s.it.Tier
import org.llm4s.it.tags.Workspace
import org.scalatest.flatspec.AnyFlatSpec

import java.io.File
import java.nio.file.Files
import scala.util.Try

/**
 * One workspace-runner container for the file contracts below, started on first use and stopped when the JVM exits,
 * apart from `LiveWorkspace`'s so that emptying it between cases never touches another suite's files. Needs Docker
 * and the locally built image: `sbt testWorkspace`.
 */
private object ContractWorkspace {

  private val EnableDockerEnvVar = "LLM4S_DOCKER_TESTS"

  // apart from ContainerisedWorkspaceTest (8080), WorkspaceAgentIntegrationSpec (8081) and LiveWorkspace (8082)
  private val HostPort = 8083

  private def isDockerAvailable: Boolean =
    sys.env.get(EnableDockerEnvVar).exists(_.equalsIgnoreCase("true")) &&
      Try(Runtime.getRuntime.exec(Array("docker", "--version")).waitFor() == 0).getOrElse(false)

  private lazy val started: ContainerisedWorkspace = {
    val dir       = Files.createTempDirectory("workspace-contracts-it").toString
    val workspace = new ContainerisedWorkspace(dir, ContainerisedWorkspaceTest.image, HostPort)
    if (!workspace.startContainer()) throw new IllegalStateException("Failed to start the workspace container")
    Thread.sleep(2000)
    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      workspace.stopContainer(): Unit
      def deleteRecursively(f: File): Unit = {
        if (f.isDirectory) f.listFiles().foreach(deleteRecursively)
        f.delete(): Unit
      }
      Try(deleteRecursively(new File(dir))): Unit
    }))
    workspace
  }

  /**
   * The live workspace, emptied through the runner itself (the files it wrote may not be the host user's to delete):
   * every entry deleted, deepest first. The test is skipped (or failed, under the strict tier) without Docker.
   */
  def empty(): ContainerisedWorkspace = {
    Tier.require(isDockerAvailable, s"Docker not available or $EnableDockerEnvVar!=true")
    val workspace = started
    def entries = workspace
      .exploreFiles(".", recursive = Some(true))
      .files
      .map(e => (e.path.stripPrefix("./"), e.isDirectory))
      .filter((path, _) => path.nonEmpty && path != ".")
    entries
      .sortBy((path, isDirectory) => (-path.count(_ == '/'), isDirectory))
      .foreach((path, _) => workspace.deleteFile(path): Unit)
    val left = entries
    if (left.nonEmpty) throw new IllegalStateException(s"the workspace was not emptied: ${left.map(_._1)}")
    workspace
  }

  /** A file backend over the emptied workspace: what one contract case starts from. */
  def freshBackend(): FileBackend =
    WorkspaceFileBackend("contract", empty()).fold(e => throw new IllegalStateException(e.message), identity)
}

/**
 * C3's file-backend contract (design §4.25) against a live runner, not only `FakeWorkspace` (#1007): the runner's own
 * listing order, exclusions, error codes and link handling are what the cases meet.
 */
@Workspace
class WorkspaceFileBackendLiveContractSpec extends AnyFlatSpec with FileBackendContract {
  protected def newBackend(): FileBackend = ContractWorkspace.freshBackend()
}

/** The file tools' contract (design §4.32) over a live runner's file backend (#1007). */
@Workspace
class WorkspaceFileToolsLiveContractSpec extends AnyFlatSpec with FileToolsContract {
  protected def newBackend(): FileBackend = ContractWorkspace.freshBackend()
}
