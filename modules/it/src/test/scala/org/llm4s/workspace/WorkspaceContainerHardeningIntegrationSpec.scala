package org.llm4s.workspace

import org.llm4s.it.Tier
import org.llm4s.it.tags.Workspace
import org.llm4s.shared.{ WorkspaceProtocol, WorkspaceSandboxConfig }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The workspace-runner image as #3063 and #3064 harden it, run for real:
 *
 *   - the client starts it on a port Docker chooses, reads the port back, and checks its protocol version;
 *   - the container starts with every capability dropped bar the entry point's, and with the memory, pids and CPU
 *     limits asked for;
 *   - the runner runs as a non-root user, with no capability in any set, as does every command;
 *   - a variable named in `inheritedVariables` reaches a command, and a running command is cancelled by its id;
 *   - a config the runner would refuse never reaches Docker, and the reason comes back typed.
 */
@Workspace
class WorkspaceContainerHardeningIntegrationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val EnableDockerEnvVar = "LLM4S_DOCKER_TESTS"

  private def isDockerAvailable: Boolean =
    sys.env.get(EnableDockerEnvVar).exists(_.equalsIgnoreCase("true")) &&
      Try(Runtime.getRuntime.exec(Array("docker", "--version")).waitFor() == 0).getOrElse(false)

  private val dir: Path = Files.createTempDirectory("workspace-hardening")

  // a variable this JVM has that commands do not inherit by default: passed by name, its value from this process
  private val passed: Option[(String, String)] =
    new java.lang.ProcessBuilder().environment().asScala.toSeq.sortBy(_._1).find { case (n, v) =>
      val upper = n.toUpperCase(java.util.Locale.ROOT)
      n.matches("[A-Za-z_][A-Za-z0-9_]*") && v.nonEmpty && v.forall(c => c >= ' ' && c < 127) &&
      !Set("PATH", "HOME", "USER", "LOGNAME", "LANG", "LANGUAGE", "TZ", "TERM", "TMPDIR", "TEMP", "TMP", "JAVA_HOME")
        .contains(upper) && !upper.startsWith("LC_") && !upper.startsWith("LD_") && !upper.startsWith("DYLD_") &&
      !upper.startsWith("LLM4S_")
    }

  private val config = WorkspaceSandboxConfig.Permissive.copy(
    allowedCommands = WorkspaceSandboxConfig.Permissive.allowedCommands ++ Set("sleep", "printenv"),
    inheritedVariables = passed.map(_._1).toSet
  )

  private val options =
    ContainerOptions().withMemoryBytes(1024L * 1024 * 1024).withPidsLimit(1024).withCpus(1.5)

  private lazy val workspace: ContainerisedWorkspace = {
    val ws = new ContainerisedWorkspace(
      dir.toString,
      ContainerisedWorkspaceTest.image,
      0,
      sandboxConfig = Some(config),
      options = options
    )
    ws.start().left.foreach(e => fail(s"The workspace did not start: ${e.message}"))
    ws
  }

  override def afterAll(): Unit = {
    if (isDockerAvailable) Try(workspace.close())
    super.afterAll()
  }

  private def docker(args: String*): (Int, String) = {
    val p   = new ProcessBuilder(("docker" +: args)*).redirectErrorStream(true).start()
    val out = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    (p.waitFor(), out)
  }

  private def inspect(format: String): String = {
    val (status, out) = docker("inspect", "-f", format, workspace.containerName)
    if (status != 0) fail(s"docker inspect ${workspace.containerName}: $out")
    out
  }

  /** `/proc/<pid>/status` lines of every process in the container whose command line starts with `prefix`. */
  private def statusOf(prefix: String): List[Map[String, String]] = {
    val script =
      "for p in /proc/[0-9]*; do c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null); " +
        s"""case "$$c" in "$prefix"*) echo "== $$c"; grep -E '^(Uid|Gid|Cap(Inh|Prm|Eff|Bnd|Amb)|NoNewPrivs):' $$p/status;; esac; done"""
    val (status, out) = docker("exec", workspace.containerName, "sh", "-c", script)
    if (status != 0) fail(s"docker exec: $out")
    out
      .split("== ")
      .toList
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(
        _.linesIterator
          .drop(1)
          .flatMap { l =>
            l.split(":\\s*", 2) match {
              case Array(k, v) => Some(k -> v.trim)
              case _           => None
            }
          }
          .toMap
      )
  }

  "A started workspace" should "run on the port Docker chose, and speak this client's protocol (#3063)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    val port = workspace.port.getOrElse(fail("no port read back"))
    port should be > 0
    inspect("{{(index (index .NetworkSettings.Ports \"8080/tcp\") 0).HostPort}}") shouldBe port.toString
    inspect("{{(index (index .NetworkSettings.Ports \"8080/tcp\") 0).HostIp}}") shouldBe "127.0.0.1"
    workspace.getWorkspaceInfo().protocolVersion shouldBe WorkspaceProtocol.Version
  }

  it should "start the container with every capability dropped bar the entry point's, and the limits asked for (#3064)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    inspect("{{.HostConfig.CapDrop}}") should include("ALL")
    inspect("{{.HostConfig.CapAdd}}")
      .stripPrefix("[")
      .stripSuffix("]")
      .split(' ')
      .toSet
      .map(
        (_: String).stripPrefix("CAP_")
      ) shouldBe Set("CHOWN", "SETUID", "SETGID", "SETPCAP", "NET_ADMIN")
    inspect("{{.HostConfig.SecurityOpt}}") should include("no-new-privileges")
    inspect("{{.HostConfig.Memory}}") shouldBe (1024L * 1024 * 1024).toString
    inspect("{{.HostConfig.MemorySwap}}") shouldBe (1024L * 1024 * 1024).toString
    inspect("{{.HostConfig.PidsLimit}}") shouldBe "1024"
    inspect("{{.HostConfig.NanoCpus}}") shouldBe "1500000000"
  }

  it should "run the runner as a non-root user with no capability at all (#3064)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    workspace.getWorkspaceInfo(): Unit
    val runners = statusOf("/opt/java/openjdk/bin/java")
    runners should have size 1
    val runner = runners.head
    runner("Uid").split("\\s+").toSet should not contain "0"
    runner("Gid").split("\\s+").toSet should not contain "0"
    Seq("CapInh", "CapPrm", "CapEff", "CapBnd", "CapAmb").foreach { set =>
      withClue(set)(java.lang.Long.parseLong(runner(set), 16) shouldBe 0L)
    }
    runner("NoNewPrivs") shouldBe "1"
  }

  it should "run a command as that user too, unable to gain a capability (#3064)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    val held = new AtomicReference[Option[Int]](None)
    val command =
      new Thread(() => held.set(Some(workspace.executeCommand("sleep 5", timeout = Some(30.seconds)).exitCode)))
    command.start()
    val deadline = System.nanoTime() + 20.seconds.toNanos
    var sleeps   = statusOf("/usr/bin/sleep")
    while (sleeps.isEmpty && System.nanoTime() < deadline) { Thread.sleep(100); sleeps = statusOf("/usr/bin/sleep") }
    sleeps should not be empty
    sleeps.foreach { s =>
      s("Uid").split("\\s+").toSet should not contain "0"
      java.lang.Long.parseLong(s("CapEff"), 16) shouldBe 0L
      java.lang.Long.parseLong(s("CapBnd"), 16) shouldBe 0L
      s("NoNewPrivs") shouldBe "1"
    }
    command.join(30000)
    held.get() shouldBe Some(0)
  }

  it should "give a command the variables inheritedVariables names, from this process's environment (#3064)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    assume(passed.isDefined, "this JVM has no variable outside the fixed list to pass")
    val (name, value) = passed.get
    val result        = workspace.executeCommand(s"printenv $name")
    result.exitCode shouldBe 0
    result.stdout.trim shouldBe value
    // and one it does not name stays out
    workspace.executeCommand(s"printenv ${WorkspaceSandboxConfig.ConfigEnvVar}").exitCode should not be 0
  }

  it should "cancel a running command by its id (#3063)" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    val result = new AtomicReference[Option[Int]](None)
    val t = new Thread(() =>
      result.set(
        Some(
          workspace
            .executeCommandWithStreaming("sleep 120", timeout = Some(5.minutes), commandId = "hardening-cancel")
            .exitCode
        )
      )
    )
    t.start()
    val deadline = System.nanoTime() + 20.seconds.toNanos
    while (statusOf("/usr/bin/sleep 120").isEmpty && System.nanoTime() < deadline) Thread.sleep(100)
    val began = System.nanoTime()
    workspace.cancelCommand("hardening-cancel") shouldBe true
    t.join(30000)
    result.get().isDefined shouldBe true
    result.get() should not be Some(0)
    (System.nanoTime() - began).nanos should be < 20.seconds
    statusOf("/usr/bin/sleep 120") shouldBe empty
  }

  "start()" should "say why, typed, when the config is one the runner would refuse, and never run docker" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    val bad = new ContainerisedWorkspace(
      dir.toString,
      ContainerisedWorkspaceTest.image,
      0,
      sandboxConfig = Some(WorkspaceSandboxConfig.Permissive.copy(inheritedVariables = Set("LD_PRELOAD")))
    )
    val err = bad.start().fold(identity, _ => fail("started"))
    err shouldBe a[org.llm4s.error.ConfigurationError]
    err.message should include("LD_PRELOAD")
  }

  it should "carry docker's error when the image does not exist" in {
    Tier.require(isDockerAvailable, s"Docker is not available or $EnableDockerEnvVar is not true")
    val missing = new ContainerisedWorkspace(dir.toString, "llm4s/no-such-image:never", 0)
    val err     = missing.start().fold(identity, _ => fail("started"))
    err.message should include("docker run failed")
    err.message.toLowerCase should (include("no-such-image").or(include("not found")).or(include("pull access")))
  }
}
