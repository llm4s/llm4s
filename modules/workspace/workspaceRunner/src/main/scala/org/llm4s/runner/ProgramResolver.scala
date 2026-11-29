package org.llm4s.runner

import org.llm4s.shared.WorkspaceSandboxConfig
import org.llm4s.util.process.{ ProgramResolver => Shared }

import java.nio.file.{ Path, Paths }

/**
 * Where the runner looks for the programs it starts (#1790): the host's facts that decide it, read once.
 *
 * @param windows           whether the host is Windows: programs are files named `<name>.exe` or `<name>.com`, and the
 *                          system directories are searched before `PATH`
 * @param systemDirectories on Windows, the system directory (`%SystemRoot%\System32`) and the Windows directory
 *                          (`%SystemRoot%`), searched first; empty elsewhere
 * @param path              the runner's `PATH`, unsplit
 * @param workingDirectory  the runner's own current directory, never searched
 * @param javaDirectory     the directory the runner's `java` executable was loaded from; never searched for its own
 *                          sake, only as an entry of `PATH`
 */
final case class ProgramSearch(
  windows: Boolean,
  systemDirectories: Seq[Path],
  path: Option[String],
  workingDirectory: Option[Path],
  javaDirectory: Option[Path]
)

object ProgramSearch {

  /**
   * The search of the host the runner runs on, from `org.llm4s.config.ProgramSearchLoader`: `PATH` and the Windows
   * directories through configuration, as the shell tool reads them (#3059, #3062).
   */
  def host(): ProgramSearch = {
    val s = org.llm4s.config.ProgramSearchLoader.host()
    ProgramSearch(s.windows, s.systemDirectories, s.path, s.workingDirectory, s.javaDirectory)
  }
}

/**
 * Turns an allowlisted program name into the absolute path the runner starts (#1790). The lookup itself is
 * `org.llm4s.util.process.ProgramResolver`, which the shell tool of `llm4s-agent-tools` uses too (#3062): never the
 * runner's current directory, `java`'s directory except as a `PATH` entry, an empty or relative `PATH` entry, or a
 * directory inside the workspace. This adds the runner's own refusal type and its helper-program directories.
 */
private[runner] object ProgramResolver {

  val ExecutableNotAllowed = Shared.ExecutableNotAllowed
  val ExecutableNotFound   = Shared.ExecutableNotFound

  /** The name an allowlist entry or a command's first word is matched by; see [[org.llm4s.shared.WorkspaceSandboxConfig.programKey WorkspaceSandboxConfig.programKey]]. */
  def programKey(name: String, windows: Boolean): String = WorkspaceSandboxConfig.programKey(name, windows)

  private def refusal(r: Shared.Refusal): CommandPolicy.Refusal = CommandPolicy.Refusal(r.code, r.message)

  /** The runner's search as the shared resolver takes it. */
  private def shared(s: ProgramSearch): org.llm4s.util.process.ProgramSearch =
    org.llm4s.util.process.ProgramSearch(s.windows, s.systemDirectories, s.path, s.workingDirectory, s.javaDirectory)

  /** The absolute path to start for `program`, or why it is refused (see the shared resolver). */
  def resolve(program: String, search: ProgramSearch, untrustedRoots: Seq[Path]): Either[CommandPolicy.Refusal, Path] =
    Shared.resolve(program, shared(search), untrustedRoots).left.map(refusal)

  /** A program that must come from the Windows system directories (`cmd.exe`), never `PATH`. */
  def resolveSystem(
    program: String,
    search: ProgramSearch,
    untrustedRoots: Seq[Path]
  ): Either[CommandPolicy.Refusal, Path] =
    Shared.resolveSystem(program, shared(search), untrustedRoots).left.map(refusal)

  /**
   * Where the runner's own helper programs come from on Linux: git's configuration lister, `getfacl` and `setfacl`.
   * They run unconfined (design §4.39), so never from `PATH`, whose entries a confined command may be able to write.
   */
  val RunnerToolDirectories: Seq[Path] = Seq(Paths.get("/usr/bin"), Paths.get("/bin"))

  /** [[RunnerToolDirectories]] on Linux, where commands are confined; None elsewhere. */
  val HostRunnerToolDirectories: Option[Seq[Path]] =
    Option.when(System.getProperty("os.name", "").startsWith("Linux"))(RunnerToolDirectories)

  /** One of the runner's own helper programs, found only in `directories`; None when it is not there. */
  def resolveRunnerTool(
    program: String,
    untrustedRoots: Seq[Path],
    directories: Seq[Path] = RunnerToolDirectories
  ): Option[Path] =
    Shared
      .resolveIn(
        program,
        org.llm4s.util.process.ProgramSearch(windows = false, directories, None, None, None),
        untrustedRoots,
        directories.map(_.toString)
      )
      .toOption

  /** The `PATH` a command's process is given (#1792, #1805); see the shared resolver. */
  def childPath(search: ProgramSearch, untrustedRoots: Seq[Path]): Option[String] =
    Shared.childPath(shared(search), untrustedRoots)

  /** The `PATH` a POSIX command's process gets when none of the runner's entries is kept. */
  val PosixFallbackPath: Seq[String] = Shared.PosixFallbackPath
}
