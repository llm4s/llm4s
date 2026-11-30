package org.llm4s.workspace

import org.llm4s.it.Tier
import org.llm4s.it.tags.Workspace
import org.llm4s.shared.WorkspaceSandboxConfig
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.concurrent.duration.*
import scala.util.Try

/**
 * Per-command memory, pids and CPU limits (#3379) in the workspace-runner image, as `WorkspaceCgroupIntegrationSpec`
 * is for the cgroup per command they are written to (#2008).
 *
 * Two containers, both started for a cgroup per command (`commandCgroups = true`):
 *   - A, whose sandbox gives each command 64 MiB, 32 processes and half a CPU: a command that fills its memory is
 *     killed alone and reported out of memory, the runner going on; one that forks past its limit cannot; and a running
 *     command's cgroup carries the three limits;
 *   - B, with no per-command limits: the control, where the same commands run to completion.
 *
 * In both, the runner has moved itself (and the container's init) out of the container's root cgroup into
 * `llm4s-runner`, and enabled the controllers for commands' cgroups.
 *
 * `sh` is not an extra command (it runs anything): the whole config names it, only to run the scripts.
 */
@Workspace
class WorkspaceCommandLimitsIntegrationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val EnableDockerEnvVar = "LLM4S_DOCKER_TESTS"

  // apart from the other workspace suites' 8080-8088
  private val HostPortA = 8089
  private val HostPortB = 8090

  private val MemoryLimit = 64L * 1024 * 1024

  private def isDockerAvailable: Boolean =
    sys.env.get(EnableDockerEnvVar).exists(_.equalsIgnoreCase("true")) &&
      Try(Runtime.getRuntime.exec(Array("docker", "--version")).waitFor() == 0).getOrElse(false)

  private val dirA: Path = Files.createTempDirectory("workspace-limits-a")
  private val dirB: Path = Files.createTempDirectory("workspace-limits-b")

  private var started: List[ContainerisedWorkspace] = Nil

  /**
   * The scripts: `hog.sh` holds about 200 MB in one shell variable; `forks.sh` starts 64 sleeping processes at once,
   * then waits for them; `idle.sh` sleeps for half a minute.
   */
  private def scripts(dir: Path): Unit = {
    def write(name: String, content: String): Unit =
      Files.write(dir.resolve(name), content.getBytes(StandardCharsets.UTF_8)): Unit
    write("hog.sh", "x=$(head -c 200000000 /dev/zero | tr '\\0' a)\necho \"held ${#x}\"\n")
    write("forks.sh", "i=0\nwhile [ $i -lt 64 ]; do sleep 3 & i=$((i + 1)); done\nwait\necho forked\n")
    write("idle.sh", "sleep 30\n")
  }

  private val unlimited = WorkspaceSandboxConfig.Permissive.copy(
    allowedCommands = WorkspaceSandboxConfig.Permissive.allowedCommands + "sh",
    trustedLaunchers = Set("sh")
  )

  private val limited = unlimited.copy(
    commandMemoryBytes = Some(MemoryLimit),
    commandPidsLimit = Some(32),
    commandCpus = Some(0.5)
  )

  private def start(dir: Path, port: Int, config: WorkspaceSandboxConfig): ContainerisedWorkspace = {
    scripts(dir)
    val workspace = new ContainerisedWorkspace(
      dir.toString,
      ContainerisedWorkspaceTest.image,
      port,
      sandboxConfig = Some(config),
      commandCgroups = true
    )
    if (!workspace.startContainer()) fail(s"Failed to start the workspace container on port $port")
    started = workspace :: started
    Thread.sleep(2000)
    workspace
  }

  private lazy val workspaceA: ContainerisedWorkspace = start(dirA, HostPortA, limited)
  private lazy val workspaceB: ContainerisedWorkspace = start(dirB, HostPortB, unlimited)

  private def live(workspace: => ContainerisedWorkspace): ContainerisedWorkspace = {
    Tier.require(isDockerAvailable, s"Docker not available or $EnableDockerEnvVar!=true")
    workspace
  }

  /** A shell command's standard output inside the container, as root (`docker exec`). */
  private def inContainer(ws: ContainerisedWorkspace, script: String): String = {
    val p = new ProcessBuilder("docker", "exec", ws.containerName, "sh", "-c", script).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    p.waitFor()
    out.trim
  }

  override def afterAll(): Unit = {
    started.foreach(w => Try(w.stopContainer()))
    def deleteRecursively(f: File): Unit = {
      if (f.isDirectory) f.listFiles().foreach(deleteRecursively)
      f.delete(): Unit
    }
    Try(deleteRecursively(dirA.toFile))
    Try(deleteRecursively(dirB.toFile))
    super.afterAll()
  }

  "The runner" should "move itself into a leaf cgroup and enable the controllers for commands' cgroups" in {
    val ws = live(workspaceB)
    withClue("the container's root cgroup holds no process: ") {
      inContainer(ws, "cat /sys/fs/cgroup/cgroup.procs") shouldBe ""
    }
    inContainer(ws, "cat /sys/fs/cgroup/llm4s-runner/cgroup.procs") should not be empty
    inContainer(ws, "cat /sys/fs/cgroup/cgroup.subtree_control").split("\\s+").toSet should
      contain.allOf("memory", "pids", "cpu")
  }

  "A command without limits of its own" should "hold more memory and processes than A's limits (the control)" in {
    val ws  = live(workspaceB)
    val hog = ws.executeCommand("sh hog.sh", None, Some(60.seconds))
    withClue(s"hog.sh: ${hog.copy(stdout = hog.stdout.take(200))}") {
      hog.exitCode shouldBe 0
      hog.outOfMemory shouldBe false
      hog.stdout should include("held 200000000")
    }
    val forks = ws.executeCommand("sh forks.sh", None, Some(60.seconds))
    withClue(s"forks.sh: $forks") {
      forks.exitCode shouldBe 0
      forks.stdout should include("forked")
    }
  }

  "A command with a memory limit" should "be killed alone when it passes it, and reported out of memory" in {
    val ws = live(workspaceA)
    val r  = ws.executeCommand("sh hog.sh", None, Some(60.seconds))
    withClue(s"hog.sh: ${r.copy(stdout = r.stdout.take(200))}") {
      r.outOfMemory shouldBe true
      r.exitCode should not be 0
      r.stderr should include(s"memory limit of $MemoryLimit bytes")
    }
    // the runner, and the next command, are unharmed
    val after = ws.executeCommand("echo still here", None, Some(30.seconds))
    after.exitCode shouldBe 0
    after.stdout.trim shouldBe "still here"
    after.outOfMemory shouldBe false
  }

  "A command with a pids limit" should "not fork past it" in {
    val ws = live(workspaceA)
    val r  = ws.executeCommand("sh forks.sh", None, Some(60.seconds))
    withClue(s"forks.sh: $r") {
      (r.exitCode != 0 || r.stderr.toLowerCase.contains("fork")) shouldBe true
    }
  }

  "A running command's cgroup" should "carry its memory, pids and CPU limits, and no swap" in {
    val ws     = live(workspaceA)
    val caller = new Thread(() => Try(ws.executeCommand("sh idle.sh", None, Some(60.seconds))): Unit)
    caller.start()
    def limits: String =
      inContainer(
        ws,
        "for d in /sys/fs/cgroup/llm4s-cmd-*; do [ -d \"$d\" ] && cat \"$d/memory.max\" \"$d/pids.max\" \"$d/cpu.max\" " +
          "\"$d/memory.swap.max\"; done"
      )
    val deadline = System.nanoTime() + 20.seconds.toNanos
    var seen     = limits
    while (!seen.contains(MemoryLimit.toString) && System.nanoTime() < deadline) {
      Thread.sleep(200)
      seen = limits
    }
    caller.interrupt()
    caller.join(30000)
    seen.split("\n").map(_.trim).toList shouldBe List(MemoryLimit.toString, "32", "50000 100000", "0")
  }
}
