import sbt._
import sbt.Keys._
import com.typesafe.sbt.packager.docker._
import com.typesafe.sbt.packager.universal.UniversalPlugin.autoImport.Universal
import com.typesafe.sbt.packager.docker.DockerPlugin.autoImport._
import com.typesafe.sbt.packager.Keys.{ packageName, maintainer }

/**
 * Centralised Docker settings for the workspaceRunner image.
 * Keeping these here keeps build.sbt concise and makes the image easier to tweak.
 */
object WorkspaceRunnerDocker {

  /** Where sdkman and the Scala it installs live: readable by any user, as the runner is not root (#3064). */
  val SdkmanDir: String = "/opt/sdkman"

  /**
   * GNU coreutils, which the runner's command policy models (#1774). Ubuntu 26.04, the base of `eclipse-temurin:21-jdk`,
   * ships `coreutils-from-uutils`: `sort`, `ln`, `ls`, `cat` and most others are uutils (rust-coreutils 0.10.0), and
   * only `cp`, `mv`, `rm`, `df` and `true` GNU. `coreutils-from-gnu` points every name at GNU coreutils; it conflicts
   * with the protected `coreutils-from-uutils`, which apt keeps unless the same transaction removes it (the trailing
   * `-`), hence `--allow-remove-essential`. A base without it (Debian, an older Ubuntu) already has GNU.
   * The build then fails if any coreutils program in `/usr/bin` or `/usr/sbin` is still a uutils one, or if `sort` or
   * `cp` does not report GNU coreutils, so the image cannot drift back with a base image update.
   */
  private val gnuCoreutils: CmdLike = Cmd(
    "RUN",
    "if apt-cache show coreutils-from-gnu > /dev/null 2>&1; then " +
      "apt-get install -y --allow-remove-essential coreutils-from-gnu coreutils-from-uutils-; fi && " +
      "! find /usr/bin /usr/sbin -lname '*/cargo/*' | grep . && " +
      "sort --version | head -n 1 | grep -F '(GNU coreutils)' && " +
      "cp --version | head -n 1 | grep -F '(GNU coreutils)'"
  )

  // Extra system packages and tooling currently installed in the image. `acl` (getfacl, setfacl) lets the runner keep a
  // file's POSIX ACL when a compare-and-set write replaces it (#1906). `iptables` lets the entry point take the
  // container's egress away when the sandbox allows no network (#870).
  // Note: This is the existing behaviour moved out of build.sbt for clarity.
  val devToolingCommands: Seq[CmdLike] = Seq(
    Cmd("USER", "root"),
    Cmd(
      "RUN",
      "apt-get update && apt-get install -y curl gnupg apt-transport-https ca-certificates zip unzip acl git iptables"
    ),
    gnuCoreutils,
    // Use the modern signed-by keyring approach. `apt-key` was deprecated long ago and
    // is no longer present in recent base images (Ubuntu 24.04+/temurin), so piping the
    // key into `apt-key add` fails with "apt-key: not found".
    Cmd(
      "RUN",
      "curl -sL 'https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x2EE0EA64E40A89B84B2DF73499E82A75642AC823' | gpg --dearmor -o /usr/share/keyrings/scalasbt-keyring.gpg"
    ),
    Cmd(
      "RUN",
      "echo 'deb [signed-by=/usr/share/keyrings/scalasbt-keyring.gpg] https://repo.scala-sbt.org/scalasbt/debian all main' | tee /etc/apt/sources.list.d/sbt.list"
    ),
    Cmd("RUN", "apt-get update && apt-get install -y sbt"),
    // sdkman under /opt, not root's home: the runner and its commands run as a non-root user (#3064), and /opt is
    // granted to every confined command read and execute
    Cmd("ENV", s"SDKMAN_DIR=$SdkmanDir"),
    Cmd("RUN", "curl -s 'https://get.sdkman.io' | bash"),
    Cmd(
      "RUN",
      // Install the Scala toolchain used by the repo so `scala` tooling exists in the container
      // when needed. Scala 2.13.14 is deliberately NOT installed: sdkman rejected its archive as
      // corrupt on every attempt (the image build failed on every push to main from 2026-09-29),
      // nothing in the workspace code, tests or docs uses it, and the repo builds with Scala 3 only.
      //
      // sdkman downloads each archive and deletes it when its integrity check fails ("The
      // archive was corrupt and has been removed"), so the install is retried a few times with
      // a growing pause. Success is judged by the candidate directory existing, not by
      // `sdk install`'s exit status, so a failure that survives every retry still fails the
      // build instead of producing an image without Scala.
      s"bash -c 'source $SdkmanDir/bin/sdkman-init.sh && " +
        "for v in 3.3.3; do " +
        "for i in 1 2 3 4 5; do " +
        s"[ -d $SdkmanDir/candidates/scala/$$v ] && break; " +
        "sdk install scala $v || sleep $((i * 5)); " +
        "done; " +
        s"[ -d $SdkmanDir/candidates/scala/$$v ] || " +
        "{ echo \"scala $v was not installed after 5 attempts\" >&2; exit 1; }; " +
        "done' && chmod -R a+rX " + SdkmanDir
    ),
    Cmd("ENV", s"PATH=$SdkmanDir/candidates/scala/current/bin:$$PATH"),
    // llm4s-confine (design §4.39): every execute command runs under it. Static, so it needs nothing from the image at
    // run time; the compiler is removed in the same layer.
    Cmd(
      "RUN",
      "apt-get update && apt-get install -y --no-install-recommends gcc libc6-dev && " +
        "gcc -O2 -static -Wall -Wextra -Werror -o /usr/local/bin/llm4s-confine /opt/docker/confine/llm4s-confine.c && " +
        "apt-get purge -y gcc libc6-dev && apt-get autoremove -y && rm -rf /var/lib/apt/lists/*"
    )
  )

  /** The image's entry point, before the runner's start script. */
  val EntryPoint: String = "/usr/local/bin/llm4s-entrypoint"

  /** The runner JVM's java.io.tmpdir: owner-only, never granted to a command (design §4.39). */
  val RunnerTmpDir: String = "/var/tmp/llm4s-runner"

  // Core image settings used by workspaceRunner
  val settings: Seq[Setting[?]] = Seq(
    Docker / maintainer  := "llm4s",
    Docker / packageName := "llm4s/workspace-runner",
    dockerExposedPorts   := Seq(8080),
    dockerBaseImage      := "eclipse-temurin:21-jdk",
    // the runner runs as the workspace owner's uid, whatever it is (#3064): the app must be readable by any user, not
    // only by the packager's own (1001) and group 0
    dockerChmodType  := DockerChmodType.Custom("u=rX,g=rX,o=rX"),
    Docker / version := version.value.replace('+', '-'),
    Docker / mappings += fileConverter.value.toVirtualFile(
      (baseDirectory.value / "src" / "main" / "c" / "llm4s-confine.c").toPath
    ) -> "/opt/docker/confine/llm4s-confine.c",
    // The entry point (design §4.39, #2008): makes the container's cgroup writable when it was started for a cgroup per
    // command, then drops CAP_SYS_ADMIN and starts the runner
    Docker / mappings += fileConverter.value.toVirtualFile(
      (baseDirectory.value / "src" / "main" / "sh" / "llm4s-entrypoint.sh").toPath
    )                -> "/opt/docker/confine/llm4s-entrypoint.sh",
    dockerEntrypoint := EntryPoint +: dockerEntrypoint.value,
    // The runner grants commands /tmp only when its JVM keeps nothing there (design §4.39): no attach mechanism (its
    // trigger file and socket are in /tmp, so a command could otherwise attach to the unconfined runner), no shared
    // perf-data file, and its own temporary files (git's empty directory) in a runner-private directory, made below.
    Universal / javaOptions ++= Seq(
      "-J-XX:+DisableAttachMechanism",
      "-J-XX:+PerfDisableSharedMem",
      s"-J-Djava.io.tmpdir=$RunnerTmpDir"
    ),
    dockerCommands ++= devToolingCommands ++ Seq(
      Cmd("RUN", s"mkdir -p -m 0700 $RunnerTmpDir"),
      Cmd("RUN", s"install -m 0755 /opt/docker/confine/llm4s-entrypoint.sh $EntryPoint")
    ),
    dockerLabels ++= Map(
      "org.opencontainers.image.title"       -> "llm4s workspace-runner",
      "org.opencontainers.image.source"      -> "https://github.com/llm4s/llm4s",
      "org.opencontainers.image.description" -> "Executes workspace actions for llm4s via WebSocket"
    )
  )
}
