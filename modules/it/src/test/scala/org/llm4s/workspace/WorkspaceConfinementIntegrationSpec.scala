package org.llm4s.workspace

import org.llm4s.it.Tier
import org.llm4s.it.tags.Workspace
import org.llm4s.shared.{ ExecuteCommandResponse, WorkspaceAgentException, WorkspaceSandboxConfig }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.concurrent.duration.*
import scala.util.{ Failure, Success, Try }

/**
 * Kernel confinement of `execute` commands (design §4.39, #1983) in the workspace-runner image: the issue's acceptance.
 *
 * Two containers, since a container's sandbox config is fixed when it starts:
 *   - A: `readOnlyPaths = ["ro"]`, `networkAllowed = false`, with `jcmd` and `java` allowed for the `/tmp` cases, and a
 *     git repository in `repo` owned by uid 1001, not the runner's user (root), as a Linux host's user owns a
 *     bind-mounted workspace: git runs there only because the runner accepts the workspace as `safe.directory`
 *     (#2014). Docker Desktop on macOS keeps no ownership a container sets on a bind mount, so there the repository is
 *     root's and the case shows nothing; on Linux it must be 1001's;
 *   - B: `allowedPaths = ["src"]`, `networkAllowed = true`.
 *
 * Each command here must be accepted by the runner and fail (or succeed) by itself, so a command refused before it runs,
 * `SANDBOX_UNAVAILABLE` above all, fails the case rather than passing it. `WorkspaceCommandsSpec` runs the same command
 * strings through the runner's preparation on every PR; keep the two in step.
 */
@Workspace
class WorkspaceConfinementIntegrationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val EnableDockerEnvVar = "LLM4S_DOCKER_TESTS"

  // apart from ContainerisedWorkspaceTest (8080), WorkspaceAgentIntegrationSpec (8081),
  // WorkspaceBackendsIntegrationSpec (8082) and CodingWorkspaceIntegrationSpec (8083)
  private val HostPortA = 8084
  private val HostPortB = 8085

  /** The owner of the git cases' repository: not the runner's user (root). */
  private val RepoOwner = 1001

  /** The runner's own HTTP port inside the container, so the network cases need no internet. */
  private val CurlRunner = "curl -sS --max-time 5 http://127.0.0.1:8080/"

  private def isDockerAvailable: Boolean =
    sys.env.get(EnableDockerEnvVar).exists(_.equalsIgnoreCase("true")) &&
      Try(Runtime.getRuntime.exec(Array("docker", "--version")).waitFor() == 0).getOrElse(false)

  private val dirA: Path = Files.createTempDirectory("workspace-confinement-a")
  private val dirB: Path = Files.createTempDirectory("workspace-confinement-b")

  private var started: List[ContainerisedWorkspace] = Nil

  private def write(dir: Path, name: String, content: String): Unit = {
    val p = dir.resolve(name)
    Files.createDirectories(p.getParent)
    Files.write(p, content.getBytes(StandardCharsets.UTF_8)): Unit
  }

  private def start(
    dir: Path,
    port: Int,
    config: WorkspaceSandboxConfig,
    extra: Set[String] = Set("curl")
  ): ContainerisedWorkspace = {
    val workspace = new ContainerisedWorkspace(
      dir.toString,
      ContainerisedWorkspaceTest.image,
      port,
      extraAllowedCommands = extra,
      sandboxConfig = Some(config)
    )
    if (!workspace.startContainer()) fail(s"Failed to start the workspace container on port $port")
    started = workspace :: started
    Thread.sleep(2000)
    workspace
  }

  private lazy val workspaceA: ContainerisedWorkspace = {
    write(dirA, "ro/a", "original")
    write(dirA, "b", "replacement")
    write(
      dirA,
      "T.java",
      "public class T { public static void main(String[] a) throws Exception { " +
        "java.io.File f = java.io.File.createTempFile(\"llm4s\", \".tmp\"); System.out.print(f); f.delete(); } }"
    )
    // signals its parent, the runner's JVM, with SIGTERM (#2009): refused from Landlock ABI v6
    write(
      dirA,
      "S.java",
      "public class S { public static void main(String[] a) throws Exception { " +
        "ProcessHandle runner = ProcessHandle.current().parent().orElseThrow(); " +
        "String cmd = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(\"/proc/\" + runner.pid() + \"/cmdline\"))); " +
        "System.out.print(\"parent=\" + cmd.replace('\\0', ' ').trim() + \" signalled=\" + runner.destroy()); } }"
    )
    // java runs any code, so it is on the denylist: the config names it in allowedCommands and opts in to it as a
    // trusted launcher (#3064), only to have a JVM to run
    val config = WorkspaceSandboxConfig.Permissive.copy(
      allowedCommands = WorkspaceSandboxConfig.Permissive.allowedCommands + "java",
      trustedLaunchers = Set("java"),
      readOnlyPaths = List("ro"),
      networkAllowed = false
    )
    // a repository for the git cases, made in a throwaway container (the runner refuses `git init`) and given to
    // another user than the runner's, whose git otherwise refuses it as dubious ownership (#2014)
    val init = new ProcessBuilder(
      "docker",
      "run",
      "--rm",
      "-v",
      s"$dirA:/workspace",
      "--entrypoint",
      "sh",
      ContainerisedWorkspaceTest.image,
      "-c",
      s"git init -q /workspace/repo && chown -R $RepoOwner:$RepoOwner /workspace/repo && stat -c %u /workspace/repo/.git"
    ).redirectErrorStream(true).start()
    val owner = new String(init.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    if (init.waitFor() != 0) fail(s"making the repository in the image failed: $owner")
    // Only Docker Desktop's file sharing drops a chown on a bind mount; elsewhere the ownership is kept, so the case
    // cannot pass for want of another owner.
    if (owner != RepoOwner.toString && !dockerDesktop)
      fail(s"the repository is owned by uid $owner in the container, not $RepoOwner")
    start(dirA, HostPortA, config, extra = Set("curl", "jcmd"))
  }

  /** The image's Landlock protections on this Docker host's kernel, as its helper reports them (#2009). */
  private def imageProtections: String = {
    val p = new ProcessBuilder(
      "docker",
      "run",
      "--rm",
      "--entrypoint",
      "/usr/local/bin/llm4s-confine",
      ContainerisedWorkspaceTest.image,
      "--report"
    ).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    if (p.waitFor() != 0) fail(s"llm4s-confine --report failed in the image: $out")
    out
  }

  /** Whether the Docker daemon is Docker Desktop's, whose bind mounts do not keep a chown made in a container. */
  private def dockerDesktop: Boolean = {
    val info =
      new ProcessBuilder("docker", "info", "--format", "{{.OperatingSystem}}").redirectErrorStream(true).start()
    val os = new String(info.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    info.waitFor() == 0 && os.contains("Docker Desktop")
  }

  private lazy val workspaceB: ContainerisedWorkspace = {
    write(dirB, "src/x", "x")
    write(dirB, "secret/s", "TOP-SECRET-1983")
    start(dirB, HostPortB, WorkspaceSandboxConfig.Permissive.copy(allowedPaths = List("src"), networkAllowed = true))
  }

  private def live(workspace: => ContainerisedWorkspace): ContainerisedWorkspace = {
    Tier.require(isDockerAvailable, s"Docker not available or $EnableDockerEnvVar!=true")
    workspace
  }

  /** The command's response; a refusal (`SANDBOX_UNAVAILABLE`, or the policy's) fails the case with its code. */
  private def runCommand(
    workspace: ContainerisedWorkspace,
    command: String,
    workingDirectory: Option[String] = None
  ): ExecuteCommandResponse =
    Try(workspace.executeCommand(command, workingDirectory, Some(20.seconds))) match {
      case Success(response)                   => response
      case Failure(e: WorkspaceAgentException) => fail(s"'$command' was refused, not run: ${e.code}: ${e.error}")
      case Failure(e)                          => fail(s"'$command' failed: $e")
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

  "A confined command" should "run, so the cases below fail by the kernel's refusal and not the runner's" in {
    val ws = live(workspaceA)
    val r  = runCommand(ws, "cat b")
    withClue(s"cat: $r") {
      r.exitCode shouldBe 0
      r.stdout shouldBe "replacement"
    }
  }

  it should "not delete or overwrite a file under readOnlyPaths" in {
    val ws = live(workspaceA)
    val rm = runCommand(ws, "rm ro/a")
    withClue(s"rm: $rm") {
      rm.exitCode should not be 0
    }
    val cp = runCommand(ws, "cp b ro/a")
    withClue(s"cp: $cp") {
      cp.exitCode should not be 0
    }
    new String(Files.readAllBytes(dirA.resolve("ro/a")), StandardCharsets.UTF_8) shouldBe "original"
  }

  it should "have no network when networkAllowed = false" in {
    val ws = live(workspaceA)
    val r  = runCommand(ws, CurlRunner)
    withClue(s"curl: $r") {
      r.exitCode should not be 0
      (r.stdout should not).include("LLM4S WebSocket Runner")
    }
  }

  it should "not read a workspace path outside allowedPaths" in {
    val ws = live(workspaceB)
    val r  = runCommand(ws, "cat ../secret/s", Some("src"))
    withClue(s"cat: $r") {
      r.exitCode should not be 0
      (r.stdout should not).include("TOP-SECRET-1983")
      (r.stderr should not).include("TOP-SECRET-1983")
    }
  }

  it should "reach the runner's own port when networkAllowed = true" in {
    val ws = live(workspaceB)
    val r  = runCommand(ws, CurlRunner, Some("src"))
    withClue(s"curl: $r") {
      r.exitCode shouldBe 0
      r.stdout should include("LLM4S WebSocket Runner")
    }
  }

  it should "let a JVM write its temporary files in /tmp, since the image's runner keeps nothing there" in {
    val ws = live(workspaceA)
    val r  = runCommand(ws, "java T.java")
    withClue(s"java: $r") {
      r.exitCode shouldBe 0
      r.stdout should startWith("/tmp/")
    }
  }

  it should "run git in a repository in the workspace that another user owns (#2014)" in {
    val ws     = live(workspaceA)
    val status = runCommand(ws, "git status --porcelain --branch", Some("repo"))
    withClue(s"git status: $status") {
      status.exitCode shouldBe 0
      status.stdout should startWith("## ")
      (status.stderr should not).include("dubious ownership")
    }
    val top = runCommand(ws, "git rev-parse --show-toplevel", Some("repo"))
    withClue(s"git rev-parse: $top") {
      top.exitCode shouldBe 0
      top.stdout.trim shouldBe "/workspace/repo"
    }
  }

  it should "run git with its empty directory (core.hooksPath) in the runner's private java.io.tmpdir, not /tmp" in {
    val ws = live(workspaceA)
    val r  = runCommand(ws, "git rev-parse --git-path hooks", Some("repo"))
    withClue(s"git: $r") {
      r.exitCode shouldBe 0
      r.stdout should startWith("/var/tmp/llm4s-runner/llm4s-git-")
    }
  }

  it should "not attach to the runner's JVM, though /tmp is writable" in {
    val ws = live(workspaceA)
    val r  = runCommand(ws, "jcmd 1 VM.version")
    withClue(s"jcmd: $r") {
      r.exitCode should not be 0
      (r.stdout should not).include("JDK")
    }
  }

  /** `docker` with these arguments: its exit status and its output, stdout and stderr together. */
  private def docker(args: String*): (Int, String) = {
    val p   = new ProcessBuilder(("docker" +: args)*).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    (p.waitFor(), out)
  }

  /** The container's address on its Docker network, which another container reaches it at. */
  private def addressOf(ws: ContainerisedWorkspace): String = {
    val (status, out) =
      docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", ws.containerName)
    if (status != 0 || out.isEmpty) fail(s"no address for ${ws.containerName}: $out")
    out
  }

  /** `curl` run in `from` by `docker exec`, outside the runner's sandbox: only the container's own firewall applies. */
  private def curlFrom(from: ContainerisedWorkspace, to: ContainerisedWorkspace): (Int, String) =
    docker("exec", from.containerName, "curl", "-sS", "--max-time", "5", s"http://${addressOf(to)}:8080/")

  "A container whose sandbox allows no network" should "open no connection out, whatever runs in it (#870)" in {
    val (a, b)        = (live(workspaceA), live(workspaceB))
    val (status, out) = curlFrom(a, b)
    withClue(s"curl from A to B: $out") {
      status should not be 0
      (out should not).include("LLM4S WebSocket Runner")
    }
  }

  it should "still answer a connection made to it, from a container whose sandbox allows the network (#870)" in {
    val (a, b)        = (live(workspaceA), live(workspaceB))
    val (status, out) = curlFrom(b, a)
    withClue(s"curl from B to A: $out") {
      status shouldBe 0
      out should include("LLM4S WebSocket Runner")
    }
  }

  it should "start the runner without NET_ADMIN, so nothing it runs can undo the firewall (#870)" in {
    // the runner's JVM, not PID 1: the container starts with --init (#3053), so PID 1 is Docker's init, which runs
    // nothing but the entry point
    val (status, out) = docker(
      "exec",
      live(workspaceA).containerName,
      "sh",
      "-c",
      "for p in /proc/[0-9]*; do grep -q '^Name:[[:space:]]*java$' $p/status 2>/dev/null && grep CapBnd $p/status; done; exit 0"
    )
    withClue(s"the runner's CapBnd: $out") {
      status shouldBe 0
      val bounding = BigInt(out.trim.linesIterator.next().split("\\s+").last, 16)
      bounding.testBit(12) shouldBe false // CAP_NET_ADMIN
      bounding.testBit(21) shouldBe false // CAP_SYS_ADMIN
    }
  }

  // last: were the signal not refused, the runner would stop
  it should "not signal the runner's JVM, from Landlock ABI v6 (#2009)" in {
    val ws     = live(workspaceA)
    val report = imageProtections
    info(report)
    val abi = raw"landlock-abi=(\d+) .*".r.findFirstMatchIn(report).map(_.group(1).toInt).getOrElse(0)
    assume(abi >= 6, s"this Docker host's kernel has no Landlock scopes: $report")
    report should endWith("scopes=abstract-unix-socket,signal")
    val r = runCommand(ws, "java S.java")
    withClue(s"java: $r") {
      r.exitCode shouldBe 0
      r.stdout should include("org.llm4s.runner.RunnerMain") // its parent is the runner
      r.stdout should endWith("signalled=false")
    }
    runCommand(ws, "cat b").stdout shouldBe "replacement" // the runner is still there
  }
}
