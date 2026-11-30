package org.llm4s.runner

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths }
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.OptionConverters._
import scala.util.Try

/**
 * A cgroup per command (design §4.39, #2008): where the container has a writable cgroup v2 hierarchy, each `execute`
 * command is started in a cgroup of its own, made under the runner's, and the whole cgroup is killed
 * (`cgroup.kill`) when the command ends, times out or is cancelled. A process cannot leave its cgroup by starting a
 * session of its own, as it leaves its process group, so a daemon a command starts (`setsid`) is killed with it.
 *
 * Where the runner is at its cgroup namespace's root (a container's private namespace), it also moves itself, and
 * every other process there, into a leaf cgroup of its own ([[CommandCgroups.RunnerLeaf]]) and enables the memory,
 * pids and cpu controllers for the root's children (#3379): cgroup v2 lets a cgroup hand its controllers to its
 * children only while it holds no process itself. Each command's cgroup can then carry its own `memory.max`,
 * `pids.max` and `cpu.max`, written before the command joins it.
 *
 * @param parent      the runner's own cgroup directory (before it moved into its leaf), under which each command's
 *                    is made
 * @param controllers the controllers each command's cgroup has (some of `memory`, `pids`, `cpu`), or why per-command
 *                    limits are not available here
 */
final private[runner] case class CommandCgroups(
  parent: Path,
  controllers: Either[String, Set[String]] = Left("the runner did not set up per-command limits")
) {

  /** A new, empty cgroup for one command, without limits; a failure when it cannot be made. */
  def create(): Try[CommandCgroup] = create(CommandLimits.Empty)

  /**
   * A new, empty cgroup for one command, with `limits` written before anything joins it; a failure when it cannot be
   * made, a limit needs a controller it does not have ([[refusal]]), or a limit cannot be written (it is then removed).
   */
  def create(limits: CommandLimits): Try[CommandCgroup] =
    refusal(limits).fold(
      Try(CommandCgroup(Files.createDirectory(parent.resolve(s"llm4s-cmd-${java.util.UUID.randomUUID()}")))).flatMap {
        cg =>
          limits.files
            .foldLeft(Try(())) { case (done, (file, value)) =>
              done.flatMap(_ => Try(Files.writeString(cg.dir.resolve(file), value)).map(_ => ()))
            }
            .flatMap { _ =>
              // no swap beyond the memory limit, so it bounds what the command holds; and on an OOM kill the whole
              // command goes, as the registry would kill it anyway, never a part of it left running. Either file may be
              // missing (no swap accounting, an older kernel): then there is nothing to set
              if (limits.memoryBytes.isEmpty) Try(())
              else
                Try {
                  Seq("memory.swap.max" -> "0", "memory.oom.group" -> "1").foreach { case (file, value) =>
                    if (Files.exists(cg.dir.resolve(file))) Files.writeString(cg.dir.resolve(file), value): Unit
                  }
                }
            }
            .map(_ => cg)
            .recoverWith { case e =>
              cg.remove()
              scala.util.Failure(new java.io.IOException(s"its limits could not be written (${e.getMessage})", e))
            }
      }
    )(why => scala.util.Failure(new IllegalStateException(why)))

  /** Why a command with `limits` cannot have them here; None when it can (or it has none). */
  def refusal(limits: CommandLimits): Option[String] =
    if (limits.isEmpty) None
    else
      controllers match {
        case Left(why) => Some(s"per-command limits are not available here: $why")
        case Right(enabled) =>
          val missing = limits.controllers.diff(enabled)
          Option.when(missing.nonEmpty)(
            s"the ${missing.toSeq.sorted.mkString(", ")} controller(s) are not available to commands' cgroups here " +
              s"(enabled: ${if (enabled.isEmpty) "none" else enabled.toSeq.sorted.mkString(", ")})"
          )
      }
}

/**
 * One command's resource limits (#3379), from the sandbox config's `commandMemoryBytes`, `commandPidsLimit` and
 * `commandCpus`: each written to the command's cgroup before it starts.
 */
final private[runner] case class CommandLimits(
  memoryBytes: Option[Long] = None,
  pids: Option[Int] = None,
  cpus: Option[Double] = None
) {
  def isEmpty: Boolean = memoryBytes.isEmpty && pids.isEmpty && cpus.isEmpty

  /** The controllers these limits need. */
  def controllers: Set[String] =
    memoryBytes.map(_ => "memory").toSet ++ pids.map(_ => "pids") ++ cpus.map(_ => "cpu")

  /** The cgroup interface files they are written to, and the values. */
  def files: List[(String, String)] =
    memoryBytes.map(b => "memory.max" -> b.toString).toList ++
      pids.map(p => "pids.max" -> p.toString) ++
      cpus.map(c => "cpu.max" -> s"${CommandLimits.quota(c)} ${CommandLimits.Period}")

  /** What they are, for a message. */
  def describe: String =
    (memoryBytes.map(b => s"memory $b bytes").toList ++ pids.map(p => s"$p processes") ++ cpus.map(c => s"$c CPUs"))
      .mkString(", ")
}

private[runner] object CommandLimits {
  val Empty: CommandLimits = CommandLimits()

  /** The sandbox config's per-command limits. */
  def of(config: org.llm4s.shared.WorkspaceSandboxConfig): CommandLimits =
    CommandLimits(config.commandMemoryBytes, config.commandPidsLimit, config.commandCpus)

  /** `cpu.max`'s period, in microseconds: the kernel's default, 100 ms. */
  val Period: Long = 100000L

  /** The quota of `cpus` CPUs per period: at least 1 ms, the kernel's least. */
  def quota(cpus: Double): Long = math.max(1000L, math.ceil(cpus * Period).toLong)
}

/** One command's cgroup: its process joins it before the program starts, and everything it starts stays in it. */
final private[runner] case class CommandCgroup(dir: Path) {

  /**
   * The argument vector that starts `program...` inside this cgroup: a fixed `/bin/sh` script joins it (writing its
   * own pid into `cgroup.procs`) and then `exec`s the program in place, so the pid is the program's. When it cannot
   * join, it writes why to `status` and exits 125 without running the program: the caller refuses the command
   * (`SANDBOX_UNAVAILABLE`), as when the confinement helper cannot confine.
   */
  def joinArgs(status: Path): List[String] = CommandCgroups.joinArgs(dir, status)

  /** Kills every process in the cgroup at once (`cgroup.kill`); those it starts while dying are killed too. */
  def kill(): Unit = Try(Files.writeString(dir.resolve("cgroup.kill"), "1")): Unit

  /** The live, non-zombie processes in the cgroup now. */
  def members: List[ProcessHandle] =
    Try(Files.readAllLines(dir.resolve("cgroup.procs"), StandardCharsets.UTF_8)).toOption.toList
      .flatMap(_.toArray.toList.map(_.toString.trim))
      .filter(l => l.nonEmpty && l.forall(_.isDigit))
      .flatMap(pid => Try(pid.toLong).toOption.filter(_ > 0))
      .flatMap(pid => ProcessHandle.of(pid).toScala)
      .filter(h => h.isAlive && !CommandCgroups.zombie(h.pid()))

  // what memory.events said when the cgroup was removed: read again from then on, it is gone
  private val oomKilledAtRemoval = new AtomicBoolean(false)

  /**
   * Whether the kernel's out-of-memory killer has killed a process of this cgroup (`memory.events`' `oom_kill`), as
   * for passing its `memory.max` (#3379). Read before it is removed, and kept: the answer survives the removal.
   */
  def oomKilled: Boolean = CommandCgroups.oomKills(dir).map(_ > 0).getOrElse(oomKilledAtRemoval.get())

  /** Removes the cgroup, once nothing is in it; `false` while something still is (or it cannot be removed). */
  def remove(): Boolean = {
    CommandCgroups.oomKills(dir).foreach(n => if (n > 0) oomKilledAtRemoval.set(true))
    Try(Files.deleteIfExists(dir)).isSuccess
  }
}

private[runner] object CommandCgroups {

  /** Where the unified (v2) hierarchy is mounted. */
  val Root: Path = Paths.get("/sys/fs/cgroup")

  /** The shell the join script runs in: the system's, by absolute path. */
  val Shell: String = "/bin/sh"

  /** `$1` the cgroup directory, `$2` the status file, the rest the program and its arguments. */
  val JoinScript: String =
    "echo 0 > \"$1/cgroup.procs\" || { echo \"cannot join the command's cgroup $1\" > \"$2\"; exit 125; }; " +
      "shift 2; exec \"$@\""

  def joinArgs(dir: Path, status: Path): List[String] =
    List(Shell, "-c", JoinScript, "llm4s-cgroup", dir.toString, status.toString)

  /**
   * The cgroup v2 path of the process whose `/proc/<pid>/cgroup` reads `content`: its `0::` line. None on a cgroup v1
   * only host (no such line).
   */
  def unifiedPath(content: String): Option[String] =
    content.linesIterator.map(_.trim).collectFirst { case l if l.startsWith("0::") => l.stripPrefix("0::") }

  /**
   * Whether commands can each have a cgroup here, and under which directory; else why not. Every step is checked,
   * not assumed: a cgroup v2 hierarchy, the runner's own cgroup in it, a probe cgroup made there (the hierarchy is
   * writable), its `cgroup.kill` (Linux 5.14), and a process moved into it by the join script (`join`). The probe is
   * removed whatever the outcome.
   *
   * @param linux     whether this is Linux; nothing is tried elsewhere
   * @param root      where the unified hierarchy is mounted
   * @param ownCgroup the runner's `/proc/self/cgroup`
   * @param join      starts the join script for a probe cgroup, with a program that exits at once; whether it ran
   * @param make      makes a directory, the probe cgroup; the file system's, bar in tests
   * @param delegate  moves the processes of the runner's cgroup into its leaf and enables the controllers for its
   *                  children ([[delegateControllers]]): asked only where the runner's cgroup is its namespace's root
   */
  def detect(
    linux: Boolean,
    root: Path,
    ownCgroup: => Try[String],
    join: Path => Boolean,
    make: Path => Path = Files.createDirectory(_),
    delegate: Path => Either[String, Set[String]] = delegateControllers(_)
  ): Either[String, CommandCgroups] =
    if (!linux) Left("not on Linux")
    else
      for {
        content <- ownCgroup.toEither.left.map(e => s"the runner's cgroup cannot be read (${e.getMessage})")
        path    <- unifiedPath(content).toRight("there is no cgroup v2 (unified) hierarchy; cgroup v1 is not supported")
        parent = root.resolve(path.stripPrefix("/")).normalize()
        _ <- Either.cond(
          parent.startsWith(root) && Files.isRegularFile(parent.resolve("cgroup.procs")),
          (),
          s"the runner's cgroup $parent is not mounted at $root"
        )
        probe <- Try(make(parent.resolve(s"llm4s-probe-${java.util.UUID.randomUUID()}"))).toEither.left
          .map(e => s"$parent is not writable (${Option(e.getMessage).getOrElse(e.toString)})")
        checked = {
          val outcome =
            if (!Files.exists(probe.resolve("cgroup.kill"))) Left("the kernel has no cgroup.kill (it needs Linux 5.14)")
            else if (!Try(join(probe)).getOrElse(false)) Left(s"a process cannot be moved into a cgroup under $parent")
            else Right(parent)
          Try(Files.deleteIfExists(probe))
          outcome
        }
        checkedParent <- checked
      } yield CommandCgroups(
        checkedParent,
        // only a container's private namespace, where every process in the root is the container's own: elsewhere
        // the runner's cgroup may hold processes it has no business moving
        if (path == "/") Try(delegate(checkedParent)).toEither.left.map(_.toString).flatten
        else Left(s"the runner's cgroup ($path) is not its cgroup namespace's root (a container's private namespace)")
      )

  /** The leaf cgroup the runner moves itself into, under its namespace's root (#3379). */
  val RunnerLeaf: String = "llm4s-runner"

  /** The controllers commands' cgroups are given, where the container has them. */
  val Controllers: List[String] = List("memory", "pids", "cpu")

  /** The pids `cgroup.procs` lists. */
  private def pids(procs: Path): Try[List[String]] =
    Try(Files.readString(procs).linesIterator.map(_.trim).filter(l => l.nonEmpty && l.forall(_.isDigit)).toList)

  /**
   * Makes the runner's cgroup `parent` able to hand the memory, pids and cpu controllers to commands' cgroups
   * (#3379): every process in it (the runner, the container's init) is moved into the leaf [[RunnerLeaf]], since a
   * cgroup that holds processes cannot enable controllers for its children, and then each controller `parent` has is
   * enabled in its `cgroup.subtree_control`. The entry point hands `parent`'s `cgroup.procs` and
   * `cgroup.subtree_control` to the runner's user for this (#3064).
   *
   * @param move writes one pid into a leaf's `cgroup.procs`; the kernel's, bar in tests
   * @return the controllers enabled, or why none could be
   */
  def delegateControllers(
    parent: Path,
    move: (String, Path) => Try[Unit] = (pid, leaf) =>
      Try(Files.writeString(leaf.resolve("cgroup.procs"), pid)).map(_ => ())
  ): Either[String, Set[String]] = {
    def message(e: Throwable): String = Option(e.getMessage).getOrElse(e.toString)
    val leaf                          = parent.resolve(RunnerLeaf)
    // a process that exits while it is moved is no longer there to move: only a live one's failure counts
    def moveAll(round: Int): Either[String, Unit] =
      pids(parent.resolve("cgroup.procs")).toEither.left
        .map(e => s"$parent's processes cannot be read (${message(e)})")
        .flatMap {
          case Nil => Right(())
          case left if round >= 10 =>
            Left(s"the processes ${left.mkString(", ")} in $parent could not be moved into $leaf")
          case procs =>
            val failed = procs.flatMap(pid =>
              move(pid, leaf).failed.toOption
                .filter(_ => Try(ProcessHandle.of(pid.toLong).isPresent).getOrElse(true))
                .map(e => s"$pid (${message(e)})")
            )
            if (failed.nonEmpty) Left(s"the processes in $parent cannot be moved into $leaf: ${failed.mkString(", ")}")
            else moveAll(round + 1)
        }
    for {
      available <- Try(Files.readString(parent.resolve("cgroup.controllers")).trim.split("\\s+").toSet).toEither.left
        .map(e => s"$parent's controllers cannot be read (${message(e)})")
      usable = Controllers.filter(available.contains)
      _ <- Either.cond(
        usable.nonEmpty,
        (),
        s"$parent has none of the ${Controllers.mkString(", ")} controllers to give commands"
      )
      _ <- Try(if (!Files.isDirectory(leaf)) Files.createDirectory(leaf)).toEither.left
        .map(e => s"the runner's leaf cgroup $leaf cannot be made (${message(e)})")
      _ <- moveAll(0)
      // one at a time: a controller the container cannot hand on leaves the others
      tried   = usable.map(c => c -> Try(Files.writeString(parent.resolve("cgroup.subtree_control"), s"+$c")))
      enabled = tried.collect { case (c, scala.util.Success(_)) => c }
      _ <- Either.cond(
        enabled.nonEmpty,
        (),
        s"no controller could be enabled in $parent's cgroup.subtree_control (" +
          tried.collect { case (c, scala.util.Failure(e)) => s"$c: ${message(e)}" }.mkString("; ") + ")"
      )
    } yield enabled.toSet
  }

  /** The `oom_kill` count of `dir`'s `memory.events`; None when it has none (no memory controller, or it is gone). */
  def oomKills(dir: Path): Option[Long] =
    Try(Files.readString(dir.resolve("memory.events"))).toOption.flatMap(
      _.linesIterator
        .map(_.trim.split("\\s+"))
        .collectFirst {
          case Array("oom_kill", n) if n.nonEmpty && n.forall(_.isDigit) => Try(n.toLong).toOption
        }
        .flatten
    )

  /** This runner's answer, decided once: the real hierarchy, joined by the real script. */
  lazy val platform: Either[String, CommandCgroups] =
    detect(
      System.getProperty("os.name", "").startsWith("Linux"),
      Root,
      Try(Files.readString(Paths.get("/proc/self/cgroup"))),
      probe =>
        Try {
          val p = ProcessRegistry.startHelper(
            new java.lang.ProcessBuilder((joinArgs(probe, Paths.get("/dev/null")) :+ "/bin/true"): _*)
              .redirectErrorStream(true)
              .redirectOutput(java.lang.ProcessBuilder.Redirect.DISCARD)
          )
          p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrElse(false)
    )

  /** What the runner says at startup about [[detect]]'s answer: in force, or not and why. */
  def report(detected: Either[String, CommandCgroups]): String =
    detected.fold(
      why =>
        s"Commands do not get a cgroup of their own ($why): a daemon a command starts (setsid) can outlive it. " +
          "Start the container with --cgroupns=private --cap-add SYS_ADMIN --security-opt apparmor=unconfined " +
          "(the image's entry point drops SYS_ADMIN before the runner starts) (design §4.39, #2008)",
      cg =>
        s"Each command runs in a cgroup of its own under ${cg.parent}, killed whole when it ends, times out or is " +
          "cancelled (design §4.39, #2008). " + cg.controllers.fold(
            why =>
              s"Commands cannot be given memory, pids or cpu limits of their own ($why): a sandbox config that sets " +
                "commandMemoryBytes, commandPidsLimit or commandCpus has its commands refused SANDBOX_UNAVAILABLE (#3379)",
            enabled =>
              s"Commands can be given limits of their own (the ${enabled.toSeq.sorted.mkString(", ")} controllers; " +
                "commandMemoryBytes, commandPidsLimit, commandCpus), and the runner runs in " +
                s"${cg.parent.resolve(RunnerLeaf)} (#3379)"
          )
    )

  /** Whether `pid` is a zombie (`/proc/<pid>/stat`'s state `Z`): it has exited and only waits to be reaped. */
  def zombie(pid: Long): Boolean =
    Try {
      val stat = Files.readString(Paths.get("/proc", pid.toString, "stat"))
      stat.substring(stat.lastIndexOf(')') + 2).startsWith("Z")
    }.getOrElse(false)
}
