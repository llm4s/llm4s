package org.llm4s.workspace

import org.llm4s.codegen.CodeGenExample
import org.llm4s.shared.WorkspaceSandboxConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** How `ContainerisedWorkspace` starts its container, and how `extraAllowedCommands` reaches the runner (#1756). */
class ContainerisedWorkspaceDockerArgsSpec extends AnyFlatSpec with Matchers {

  private def args(extra: Set[String]) =
    ContainerisedWorkspace.dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "llm4s/workspace-runner:dev", extra, None)

  "ContainerisedWorkspace.dockerRunArgs" should "start the container with no egress and no other environment by default" in {
    // the runner's default, the permissive profile, allows no network: the container gets none (#870)
    args(Set.empty) shouldBe Right(
      Seq(
        "docker",
        "run",
        "-d",
        "--rm",
        "--init",
        "--name",
        "ws-test",
        "-p",
        "127.0.0.1:18080:8080",
        "--security-opt",
        "no-new-privileges",
        "--cap-drop",
        "ALL",
        "--cap-add",
        "CHOWN",
        "--cap-add",
        "SETUID",
        "--cap-add",
        "SETGID",
        "--cap-add",
        "SETPCAP",
        "--cap-add",
        "NET_ADMIN",
        "-e",
        "LLM4S_NO_EGRESS=1",
        "-e",
        "LLM4S_RUNNER_TOKEN",
        "-e",
        "LLM4S_RUNNER_IDLE_TIMEOUT_SECONDS=300",
        "--mount",
        s"type=bind,source=${new java.io.File("/tmp/ws").getAbsoluteFile.toPath.normalize()},target=/workspace",
        "llm4s/workspace-runner:dev"
      )
    )
  }

  it should "pass extra allowed commands as WORKSPACE_EXTRA_COMMANDS, sorted, before the image" in {
    val built = args(Set("sbt", "mvn")).fold(fail(_), identity)
    built.sliding(2).toSeq should contain(Seq("-e", "WORKSPACE_EXTRA_COMMANDS=mvn,sbt"))
    built.last shouldBe "llm4s/workspace-runner:dev"
  }

  it should "refuse a name the runner would refuse, so no container starts with it" in {
    args(Set("sbt", "sh")) shouldBe Left("'sh' runs other programs, so it cannot be added to the allowlist")
    args(Set("/usr/bin/sbt")) shouldBe Left("'/usr/bin/sbt' is not a bare program name")
    args(Set("sbt;id")).isLeft shouldBe true
    // #1761: an interpreter or a batch file neither
    args(Set("sbt", "python3")) shouldBe Left("'python3' runs other programs, so it cannot be added to the allowlist")
    args(Set("build.bat")).isLeft shouldBe true
  }

  it should "publish the port on the host's loopback only, and name the token without its value (#3046)" in {
    val built = args(Set.empty).fold(fail(_), identity)
    built.sliding(2).toSeq should contain(Seq("-p", "127.0.0.1:18080:8080"))
    built.sliding(2).toSeq should contain(Seq("-e", "LLM4S_RUNNER_TOKEN"))
    built.exists(_.startsWith("LLM4S_RUNNER_TOKEN=")) shouldBe false
  }

  it should "remove the container when it stops, and pass the idle timeout in whole seconds, rounded up (#3053)" in {
    import scala.concurrent.duration._
    val built = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "img", Set.empty, None, idleTimeout = 1500.millis)
      .fold(fail(_), identity)
    built.take(5) shouldBe Seq("docker", "run", "-d", "--rm", "--init")
    built.sliding(2).toSeq should contain(Seq("-e", "LLM4S_RUNNER_IDLE_TIMEOUT_SECONDS=2"))
  }

  it should "bind-mount the workspace by its absolute path, never as a named volume (#3063)" in {
    val built = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "workspace", "img", Set.empty, None)
      .fold(fail(_), identity)
    val absolute = new java.io.File("workspace").getAbsoluteFile.toPath.normalize()
    built.sliding(2).toSeq should contain(Seq("--mount", s"type=bind,source=$absolute,target=/workspace"))
    built should not contain "-v"
    ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/a,b", "img", Set.empty, None)
      .isLeft shouldBe true
  }

  it should "start the container with no-new-privileges (#3064)" in {
    args(Set.empty).fold(fail(_), identity).sliding(2).toSeq should contain(Seq("--security-opt", "no-new-privileges"))
  }

  "CodeGenExample" should "add sbt to the runner's allowlist and ask for one program per command" in {
    CodeGenExample.ExtraAllowedCommands shouldBe Set("sbt")
    args(CodeGenExample.ExtraAllowedCommands).fold(fail(_), identity) should contain("WORKSPACE_EXTRA_COMMANDS=sbt")
    CodeGenExample.Task should include("'sbt compile'")
    CodeGenExample.Task should include("'sbt run'")
    CodeGenExample.Task should include("without a shell")
  }

  it should "pass a sandbox config as JSON in WORKSPACE_SANDBOX_CONFIG, before the image" in {
    val cfg = WorkspaceSandboxConfig.Permissive.copy(readOnlyPaths = List("ro"), networkAllowed = true)
    val built = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "llm4s/workspace-runner:dev", Set.empty, Some(cfg))
      .fold(fail(_), identity)
    val env = built.sliding(2).collectFirst { case Seq("-e", v) if v.startsWith("WORKSPACE_SANDBOX_CONFIG=") => v }
    env.map(_.stripPrefix("WORKSPACE_SANDBOX_CONFIG=")).map(WorkspaceSandboxConfig.fromJson) shouldBe Some(Right(cfg))
    built.last shouldBe "llm4s/workspace-runner:dev"
  }

  it should "check extra commands against the sandbox config it is given" in {
    ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "img", Set("sh"), Some(WorkspaceSandboxConfig.Permissive))
      .isLeft shouldBe true
  }

  it should "give the container a writable cgroup for a cgroup per command only when asked (#2008)" in {
    val asked = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "img", Set.empty, None, commandCgroups = true)
      .fold(fail(_), identity)
    asked.slice(21, 26) shouldBe Seq(
      "--cgroupns=private",
      "--cap-add",
      "SYS_ADMIN",
      "--security-opt",
      "apparmor=unconfined"
    )
    asked.last shouldBe "img"
    args(Set.empty).fold(fail(_), identity).exists(a => a.contains("cgroup") || a.contains("SYS_ADMIN")) shouldBe false
  }

  it should "refuse per-command limits unless the container is started for a cgroup per command (#3379)" in {
    val limited = Some(WorkspaceSandboxConfig.Permissive.copy(commandMemoryBytes = Some(256L << 20)))
    ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "img", Set.empty, limited)
      .swap
      .getOrElse("") should include("commandCgroups = true")
    ContainerisedWorkspace
      .dockerRunArgs("ws-test", 18080, 8080, "/tmp/ws", "img", Set.empty, limited, commandCgroups = true)
      .isRight shouldBe true
  }

  it should "drop every capability but the entry point's, which it drops itself before the runner starts (#3064)" in {
    val built = args(Set.empty).fold(fail(_), identity)
    built.sliding(2).toSeq should contain(Seq("--cap-drop", "ALL"))
    val added = built.sliding(2).collect { case Seq("--cap-add", c) => c }.toSeq
    added shouldBe Seq("CHOWN", "SETUID", "SETGID", "SETPCAP", "NET_ADMIN")
    // nothing is added before ALL is dropped, which would drop it again
    built.indexOf("--cap-drop") should be < built.indexOf("--cap-add")
  }

  it should "let Docker choose the host port when hostPort is 0, still on the loopback only (#3063)" in {
    val built = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 0, 8080, "/tmp/ws", "img", Set.empty, None)
      .fold(fail(_), identity)
    built.sliding(2).toSeq should contain(Seq("-p", "127.0.0.1::8080"))
    ContainerisedWorkspace.dockerRunArgs("ws-test", -1, 8080, "/tmp/ws", "img", Set.empty, None).isLeft shouldBe true
    ContainerisedWorkspace.dockerRunArgs("ws-test", 70000, 8080, "/tmp/ws", "img", Set.empty, None).isLeft shouldBe true
  }

  it should "publish on another address only when asked, an IPv6 one in brackets (#3063)" in {
    def publish(options: ContainerOptions) =
      ContainerisedWorkspace
        .dockerRunArgs("ws-test", 0, 8080, "/tmp/ws", "img", Set.empty, None, options = options)
        .fold(fail(_), identity)
        .sliding(2)
        .collectFirst { case Seq("-p", p) => p }
    publish(ContainerOptions().withPublishAddress("0.0.0.0")) shouldBe Some("0.0.0.0::8080")
    publish(ContainerOptions().withPublishAddress("::1")) shouldBe Some("[::1]::8080")
    ContainerOptions().effectiveConnectHost shouldBe "127.0.0.1"
    ContainerOptions().withPublishAddress("0.0.0.0").effectiveConnectHost shouldBe "127.0.0.1"
    ContainerOptions().withPublishAddress("10.0.0.5").effectiveConnectHost shouldBe "10.0.0.5"
    ContainerOptions().withPublishAddress("0.0.0.0").withConnectHost("docker-host").effectiveConnectHost shouldBe
      "docker-host"
    ContainerisedWorkspace.hostInUrl("::1") shouldBe "[::1]"
  }

  it should "pass memory, pids and CPU limits only when set, and refuse ones out of range (#3064)" in {
    import scala.concurrent.duration._
    def built(options: ContainerOptions) =
      ContainerisedWorkspace.dockerRunArgs("ws-test", 0, 8080, "/tmp/ws", "img", Set.empty, None, options = options)
    val none = built(ContainerOptions()).fold(fail(_), identity)
    none.exists(a => a == "--memory" || a == "--pids-limit" || a == "--cpus") shouldBe false
    val limited = built(
      ContainerOptions().withMemoryBytes(2L * 1024 * 1024 * 1024).withPidsLimit(512).withCpus(1.5)
    ).fold(fail(_), identity)
    limited.containsSlice(
      Seq("--memory", "2147483648", "--memory-swap", "2147483648", "--pids-limit", "512", "--cpus", "1.5")
    ) shouldBe true
    limited.last shouldBe "img"
    built(ContainerOptions().withCpus(2.0)).fold(fail(_), identity).containsSlice(Seq("--cpus", "2")) shouldBe true
    built(ContainerOptions().withMemoryBytes(1024L)).isLeft shouldBe true
    built(ContainerOptions().withPidsLimit(0)).isLeft shouldBe true
    built(ContainerOptions().withCpus(0.0)).isLeft shouldBe true
    built(ContainerOptions().withCpus(Double.NaN)).isLeft shouldBe true
    built(ContainerOptions().withStartupTimeout(0.seconds)).isLeft shouldBe true
    built(ContainerOptions().withPublishAddress("a b")).isLeft shouldBe true
  }

  it should "name the runner's user only when one is set (#3064)" in {
    def built(options: ContainerOptions) =
      ContainerisedWorkspace
        .dockerRunArgs("ws-test", 0, 8080, "/tmp/ws", "img", Set.empty, None, options = options)
        .fold(fail(_), identity)
    built(ContainerOptions()).exists(_.startsWith("LLM4S_RUNNER_UID")) shouldBe false
    val set = built(ContainerOptions().withRunAsUser(1000).withRunAsGroup(1000)).sliding(2).toSeq
    set should contain(Seq("-e", "LLM4S_RUNNER_UID=1000"))
    set should contain(Seq("-e", "LLM4S_RUNNER_GID=1000"))
    ContainerisedWorkspace
      .dockerRunArgs(
        "ws-test",
        0,
        8080,
        "/tmp/ws",
        "img",
        Set.empty,
        None,
        options = ContainerOptions().withRunAsUser(-1)
      )
      .isLeft shouldBe true
  }

  it should "pass the sandbox's inheritedVariables into the container by name, never by value (#3064)" in {
    val cfg = WorkspaceSandboxConfig.Permissive.copy(inheritedVariables = Set("SBT_OPTS", "COURSIER_CACHE"))
    val built = ContainerisedWorkspace
      .dockerRunArgs("ws-test", 0, 8080, "/tmp/ws", "img", Set.empty, Some(cfg))
      .fold(fail(_), identity)
    built.sliding(2).toSeq should contain(Seq("-e", "COURSIER_CACHE"))
    built.sliding(2).toSeq should contain(Seq("-e", "SBT_OPTS"))
    ContainerisedWorkspace
      .dockerRunArgs(
        "ws-test",
        0,
        8080,
        "/tmp/ws",
        "img",
        Set.empty,
        Some(cfg.copy(inheritedVariables = Set("LD_PRELOAD")))
      )
      .isLeft shouldBe true
  }

  it should "read the port Docker chose back from docker port's answer (#3063)" in {
    ContainerisedWorkspace.publishedPort("127.0.0.1:49153\n") shouldBe Some(49153)
    ContainerisedWorkspace.publishedPort("[::1]:49154") shouldBe Some(49154)
    ContainerisedWorkspace.publishedPort("") shouldBe None
    ContainerisedWorkspace.publishedPort("nonsense") shouldBe None
  }

  it should "block the container's egress when the sandbox allows no network, and only then (#870)" in {
    def built(networkAllowed: Boolean) =
      ContainerisedWorkspace
        .dockerRunArgs(
          "ws-test",
          18080,
          8080,
          "/tmp/ws",
          "img",
          Set.empty,
          Some(WorkspaceSandboxConfig.Permissive.copy(networkAllowed = networkAllowed))
        )
        .fold(fail(_), identity)
    built(networkAllowed = false).containsSlice(ContainerisedWorkspace.NoEgressArgs) shouldBe true
    built(networkAllowed = false).last shouldBe "img"
    built(networkAllowed = true).exists(a => a.contains("NET_ADMIN") || a.contains("LLM4S_NO_EGRESS")) shouldBe false
  }
}
