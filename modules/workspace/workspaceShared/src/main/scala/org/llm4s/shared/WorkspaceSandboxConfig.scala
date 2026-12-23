package org.llm4s.shared

import org.llm4s.shared.WireDurations.wholeSecondsRW
import upickle.default.{ ReadWriter, macroRW }

import scala.concurrent.duration.*

/**
 * Explicit sandbox configuration for workspace operations.
 *
 * Describes allowed/blocked paths, resource limits, shell access, and timeouts.
 * When provided, this config is validated at startup and enforced by the runner.
 *
 * '''Phase 1:''' Config structure, validation, and documentation.
 * '''Phase 2:''' Enforcement in runner and tools.
 * '''Phase 3:''' Advanced policies (profiles, allowlists).
 *
 * @param limits               Resource limits (file size, directory entries, search results, output size)
 * @param excludePatterns      Glob patterns for paths to exclude from explore/search (e.g. node_modules, .git)
 * @param shellAllowed         Whether `executeCommand` is allowed (false = read-only file ops only)
 * @param defaultCommandTimeout Default timeout for shell commands (more than zero, at most an hour)
 * @param readOnlyPaths        Paths under workspace root that are read-only (writes denied)
 * @param allowedPaths         If non-empty, only these paths are accessible; if empty, whole workspace
 * @param networkAllowed       Whether commands may open network sockets; on Linux the runner enforces it (design §4.39)
 * @param allowedCommands      Set of bare executable names permitted by executeCommand.
 *                             Defaults to [[WorkspaceSandboxConfig.ReadOnlyCommands]].
 *                             Use [[WorkspaceSandboxConfig.ReadWriteCommands]] to also permit
 *                             write-capable commands (cp, mv, rm, mkdir, …). Held to the checks
 *                             `WORKSPACE_EXTRA_COMMANDS` gets (#3064): bare names, no batch file, nothing on
 *                             [[WorkspaceSandboxConfig.NeverAllowedCommands]] unless also in `trustedLaunchers`.
 * @param trustedLaunchers     Programs on [[WorkspaceSandboxConfig.NeverAllowedCommands]] - interpreters and launchers,
 *                             each of which runs any code it is given - that `allowedCommands` may name anyway: an
 *                             operator's explicit opt-in, as for a workspace that must run `java`. Naming one makes the
 *                             allowlist no bound on what commands run; confinement (paths, network) still applies.
 *                             Empty by default; never read from `WORKSPACE_EXTRA_COMMANDS`.
 * @param readExecPaths        Absolute directories outside the workspace that a confined command may also read and
 *                             execute from, besides the system ones (`/usr`, `/opt`, ...): a toolchain under `/nix` or
 *                             `/snap`, which a `PATH` entry resolves but Landlock would refuse (exit 126) (#3064).
 *                             Never `/`, nor a path holding `..`; a grant over the workspace, or over the runner's own
 *                             temporary directories, is dropped by the runner. Read and execute only: nothing there
 *                             becomes writable
 * @param inheritedVariables   Names of the runner's environment variables a command also inherits, besides the fixed
 *                             list (`PATH`, `HOME`, the locale, ...) (#3064): `SBT_OPTS`, `COURSIER_CACHE`.
 *                             `ContainerisedWorkspace` passes each into the container (`docker run -e NAME`) from its
 *                             own process's environment. Never a `LD_` or `DYLD_` loader variable, nor an `LLM4S_`
 *                             one (the runner's own, its token among them)
 * @param maxConcurrentCommands The most commands that run at once (#3064); one more waits at the command gate, then is
 *                             refused `WORKSPACE_BUSY`. `None`, the default, is no cap
 * @param commandMemoryBytes   Each command's own memory limit (#3379): its cgroup's `memory.max`, with no swap beyond
 *                             it, for the command and everything it starts, so a build that fills it is killed alone,
 *                             never the runner or another command. A command killed for it is reported
 *                             (`ExecuteCommandResponse.outOfMemory`, and a line on its stderr), not as a bare exit 137.
 *                             At least 1 MiB. `None`, the default, is no limit of its own
 * @param commandPidsLimit     The most processes and threads each command holds at once (its cgroup's `pids.max`,
 *                             #3379): a fork bomb fails to fork, not the runner. `None` is no limit
 * @param commandCpus          The CPUs each command may use (its cgroup's `cpu.max`, fractional, #3379). `None` is no
 *                             limit.
 *
 * The three per-command limits need a cgroup per command whose controllers the runner can enable
 * (`ContainerisedWorkspace(commandCgroups = true)`). The runner says at startup whether it can; on Linux, where one is
 * set and it cannot, every command is refused `SANDBOX_UNAVAILABLE` rather than run without it. Off Linux nothing is
 * confined, and they are not applied.
 */
final case class WorkspaceSandboxConfig(
  limits: WorkspaceLimits = WorkspaceSandboxConfig.DefaultLimits,
  excludePatterns: List[String] = WorkspaceSandboxConfig.DefaultExclusions,
  shellAllowed: Boolean = true,
  // The JSON key keeps its name and whole-second value, so client and runner versions interoperate
  @upickle.implicits.key("defaultCommandTimeoutSeconds") defaultCommandTimeout: FiniteDuration = 30.seconds,
  readOnlyPaths: List[String] = Nil,
  allowedPaths: List[String] = Nil,
  networkAllowed: Boolean = false,
  allowedCommands: Set[String] = WorkspaceSandboxConfig.ReadOnlyCommands,
  trustedLaunchers: Set[String] = Set.empty,
  readExecPaths: List[String] = Nil,
  inheritedVariables: Set[String] = Set.empty,
  maxConcurrentCommands: Option[Int] = None,
  commandMemoryBytes: Option[Long] = None,
  commandPidsLimit: Option[Int] = None,
  commandCpus: Option[Double] = None
) {

  /** Whether any per-command resource limit is set (#3379). */
  def hasCommandLimits: Boolean = commandMemoryBytes.isDefined || commandPidsLimit.isDefined || commandCpus.isDefined

  /**
   * This config with more programs on its allowlist, as the runner's `WORKSPACE_EXTRA_COMMANDS` adds them.
   *
   * Each name must be a bare program name (letters, digits, `.`, `_`, `+`, `-`), not a Windows batch file (`.bat`,
   * `.cmd`, which Windows runs through cmd.exe) and not one of [[WorkspaceSandboxConfig.NeverAllowedCommands]], in any
   * case, with or without a `.exe` / `.com` extension and with or without a version (`BASH.EXE` is `bash`,
   * `python3.12` is `python`).
   *
   * '''An added program is trusted code execution.''' It is held to the same checks as the built-in ones (no shell,
   * forbidden characters, path arguments inside the workspace, the environment allowlist), but it has no per-program
   * option rules (bar those that stop `tar`, `zip`, `rsync`, `scp` and `sftp` running a program, #1805, and `tar` and
   * `rsync` naming a file on another host, #1845), so it can do
   * whatever its own arguments let it - and a build tool such as `sbt` runs the code in the workspace by design. The
   * denylist only stops the obvious ways to run anything (shells, interpreters, launchers, loaders); it is not a
   * boundary. Add only what the agent needs.
   *
   * A config that does not run commands at all (`shellAllowed = false`, the locked profile) refuses any name, rather
   * than report programs added that can never run (#1761).
   *
   * @param names program names separated by commas or whitespace
   * @return the widened config, or why a name was refused
   */
  def withExtraCommands(names: String): Either[String, WorkspaceSandboxConfig] =
    WorkspaceSandboxConfig.parseCommandNames(names).flatMap { extra =>
      if (extra.nonEmpty && !shellAllowed)
        Left(
          s"${WorkspaceSandboxConfig.ExtraCommandsEnvVar} names ${extra.toSeq.sorted.mkString(", ")}, but this sandbox " +
            "does not run commands at all (shellAllowed=false, the locked profile), so they could never run; unset " +
            s"${WorkspaceSandboxConfig.ExtraCommandsEnvVar} or choose a profile that runs commands"
        )
      else Right(copy(allowedCommands = allowedCommands ++ extra))
    }
}

object WorkspaceSandboxConfig {

  /**
   * The runner's environment variable naming programs to add to its profile's allowlist, separated by commas or
   * whitespace (for example `sbt`); see [[WorkspaceSandboxConfig.withExtraCommands]].
   */
  val ExtraCommandsEnvVar: String = "WORKSPACE_EXTRA_COMMANDS"

  /** The runner's environment variable holding a whole sandbox config as JSON, in place of a profile (design §4.39). */
  val ConfigEnvVar: String = "WORKSPACE_SANDBOX_CONFIG"

  /** A config from its JSON (as `rw` writes it; missing keys take the defaults), validated. */
  def fromJson(json: String): Either[String, WorkspaceSandboxConfig] =
    scala.util
      .Try(upickle.default.read[WorkspaceSandboxConfig](json))
      .toEither
      .left
      .map(e => s"$ConfigEnvVar is not a valid sandbox config: ${e.getMessage}")
      .flatMap(cfg => validate(cfg).map(_ => cfg))

  /**
   * Programs [[WorkspaceSandboxConfig.withExtraCommands]] refuses to add: shells, interpreters, launchers and loaders
   * that run another program or code named in their arguments, editors and stream editors that run a command
   * (`vim -c '!cmd'`, GNU `sed` `e`), schedulers, package and project runners, notebook tooling, and Windows
   * programs that run another one (#1756, #1761, #1792, #1805, #1845). Any of them would let a command run anything,
   * which is what running commands without a shell prevents.
   *
   * A name is matched case-insensitively, without a `.exe` / `.com` extension and without a trailing version
   * (`Python3.12.EXE` is `python`). Interpreter families are matched by prefix as well, since they come in many
   * spellings (`python3.7m`, `python3-dbg`, `pypy3`, `luajit`, `ipython3`, `jupyter-lab`), as is the dynamic loader
   * (`ld.so`, `ld-linux-x86-64.so.2`, `ld-musl-x86_64.so.1`, musl's `libc.musl-x86_64.so.1`), which runs any program
   * given as its argument. Only ASCII letters, digits, `.`, `_`, `+` and
   * `-` make a name, so no Unicode look-alike (`ｐｙｔｈｏｎ`, a Kelvin sign for `k`) reaches the comparison.
   *
   * The list is a speed bump, not a boundary: no list names every program that can run another - most tools with a
   * plugin, hook, pager, editor or helper-program option can (the GTFOBins and LOLBAS catalogues list hundreds) - so
   * every name added with `WORKSPACE_EXTRA_COMMANDS` must be one the host trusts to run any code.
   */
  val NeverAllowedCommands: Set[String] = Set(
    // Shells
    "sh",
    "bash",
    "rbash",
    "zsh",
    "dash",
    "ash",
    "ksh",
    "mksh",
    "yash",
    "csh",
    "tcsh",
    "fish",
    "elvish",
    "nu",
    "xonsh",
    "busybox",
    "toybox",
    "cmd",
    "cmd.exe",
    "powershell",
    "powershell.exe",
    "pwsh",
    "pwsh.exe",
    // cmd.exe built-ins that run a program or a batch file (#1792)
    "call",
    "start",
    // Interpreters (the python, pypy, jython and lua families are also matched by prefix)
    "python",
    "python2",
    "python3",
    "pythonw",
    "py",
    "pyw",
    "pypy",
    "pypy3",
    "jython",
    "perl",
    "ruby",
    "irb",
    "node",
    "nodejs",
    "deno",
    "bun",
    "php",
    "lua",
    "luajit",
    "tclsh",
    "wish",
    "awk",
    "gawk",
    "mawk",
    "nawk",
    "java",
    "javaw",
    "jshell",
    "jjs",
    "jrunscript",
    "scala",
    "kotlin",
    "kotlinc",
    "groovy",
    "r",
    "rscript",
    "julia",
    "guile",
    "racket",
    "swipl",
    "sbcl",
    "clisp",
    "erl",
    "escript",
    "iex",
    "elixir",
    "ghci",
    "runghc",
    "ocaml",
    "osascript",
    "dc",
    "make",
    "gmake",
    "expect",
    // Python front-ends, the Python documentation tool and debugger, which import and run code (#1845); the ipython,
    // bpython and jupyter families are also matched by prefix
    "ipython",
    "bpython",
    "ptpython",
    "ptipython",
    "pydoc",
    "pdb",
    "idle",
    // Notebook tooling: runs a notebook's cells (#1845)
    "jupyter",
    "papermill",
    "voila",
    "marimo",
    // Package and project runners and version managers: fetch and run a package, or run the command named in their
    // arguments (`npx`, `uvx`, `uv run`, `poetry run`, `conda run`, `pyenv exec`) (#1845). `npm`, `pnpm` and `yarn` are build tools
    // an operator may add (their `exec` / `dlx` run any package, so adding one means allowing that)
    "npx",
    "pnpx",
    "bunx",
    "pipx",
    "uv",
    "uvx",
    "poetry",
    "pipenv",
    "pdm",
    "hatch",
    "rye",
    "conda",
    "mamba",
    "micromamba",
    "pixi",
    "tox",
    "nox",
    "pyenv",
    "rbenv",
    "nodenv",
    "asdf",
    "mise",
    "volta",
    "fnm",
    // Editors and stream editors that run a command: GNU sed's `e` command and `s///e` flag, `vim -c '!cmd'`,
    // `emacs --batch --eval`
    "sed",
    "vi",
    "vim",
    "nvim",
    "ex",
    "view",
    "emacs",
    // Launchers: run the program named in their arguments
    "env",
    "xargs",
    "nohup",
    "nice",
    "timeout",
    "exec",
    "eval",
    "setsid",
    "stdbuf",
    "chroot",
    "ionice",
    "flock",
    "watch",
    "script",
    "time",
    "systemd-run",
    "parallel",
    "prlimit",
    "numactl",
    "unbuffer",
    "tini",
    "tmux",
    "screen",
    "fakeroot",
    "proot",
    // Schedulers: run a command later
    "at",
    "batch",
    "crontab",
    // Debuggers and profilers, remote and container tools
    "strace",
    "ltrace",
    "gdb",
    "lldb",
    "valgrind",
    "perf",
    "ssh",
    "docker",
    "podman",
    // Privilege, scheduling and namespace tools: run the program named in their arguments
    "sudo",
    "su",
    "runuser",
    "doas",
    "pkexec",
    "gosu",
    "su-exec",
    "setpriv",
    "capsh",
    "nsenter",
    "unshare",
    "bwrap",
    "firejail",
    "taskset",
    "chrt",
    // Windows script and program hosts, and programs that run another one (LOLBAS)
    "wsl",
    "cscript",
    "wscript",
    "mshta",
    "rundll32",
    "regsvr32",
    "forfiles",
    "conhost",
    "explorer",
    "msbuild",
    "wmic",
    "schtasks",
    "runas",
    "msiexec",
    "pcalua",
    "bitsadmin",
    "hh",
    "installutil",
    "regasm",
    "regsvcs",
    "cmstp"
  )

  /**
   * Interpreter families whose every spelling runs code, matched by prefix: `python3.7m`, `python3-dbg`,
   * `python-dbg`, `pypy3.10`, `jython2.7`, `luajit-2.1`, `ipython3`, `bpython-curses`, `jupyter-lab`,
   * `jupyter-nbconvert` (#1845).
   */
  private val NeverAllowedPrefixes: Seq[String] =
    Seq("python", "pypy", "jython", "lua", "ipython", "bpython", "jupyter")

  /**
   * The dynamic loader, which runs the program given as its argument: `ld.so`, `ld-linux-x86-64.so.2`, `ld64.so.1`,
   * `ld-musl-x86_64.so.1` - and, on Alpine and other musl systems, the same file under its C library names,
   * `libc.musl-x86_64.so.1` and `libc.so` (#1845). A glibc `libc.so.6` only prints its version, but is refused with
   * them.
   */
  private val DynamicLoader = "(ld[^.]*|libc(\\.musl-[^.]*)?)\\.so(\\..*)?".r

  private val CommandName = "[A-Za-z0-9._+-]+".r

  /** A version a program name may end in (`python3.12`, `perl5.36`, `lua5.4`, `gdb-12`), ignored by the denylist. */
  private val TrailingVersion = "[-.]?[0-9][0-9.]*$".r

  /** Extensions of the files Windows runs through cmd.exe, outside the runner's cmd.exe checks (BatBadBut, #1761). */
  private val BatchExtensions = Seq(".bat", ".cmd")

  /**
   * Whether `name` is on [[NeverAllowedCommands]], in any case, with any `.exe` / `.com` extension or version, or
   * is of an interpreter family or the dynamic loader.
   */
  private def neverAllowed(name: String): Boolean = {
    val key         = programKey(name, windows = true)
    val unversioned = TrailingVersion.replaceFirstIn(key, "")
    NeverAllowedCommands.contains(key) || (unversioned.nonEmpty && NeverAllowedCommands.contains(unversioned)) ||
    NeverAllowedPrefixes.exists(key.startsWith) || DynamicLoader.matches(key)
  }

  /** `names` held to every check but the denylist: bare program names, no Windows batch file. */
  private def bareNames(names: Set[String]): Either[String, Unit] =
    names.toSeq.sorted
      .collectFirst {
        case name if !CommandName.matches(name) || name.startsWith(".") || name.startsWith("-") =>
          s"'$name' is not a bare program name"
        case name if BatchExtensions.exists(programKey(name, windows = true).endsWith) =>
          s"'$name' is a Windows batch file, which Windows runs through cmd.exe, so it cannot be added to the allowlist"
      }
      .toLeft(())

  private def parseCommandNames(names: String): Either[String, Set[String]] = {
    val parsed = Option(names).getOrElse("").split("[,\\s]+").toSeq.map(_.trim).filter(_.nonEmpty)
    parsed
      .collectFirst {
        case name if !CommandName.matches(name) || name.startsWith(".") || name.startsWith("-") =>
          s"'$name' is not a bare program name"
        case name if BatchExtensions.exists(programKey(name, windows = true).endsWith) =>
          s"'$name' is a Windows batch file, which Windows runs through cmd.exe, so it cannot be added to the allowlist"
        case name if neverAllowed(name) =>
          s"'$name' runs other programs, so it cannot be added to the allowlist"
      }
      .toLeft(parsed.toSet)
  }

  /**
   * The name an allowlist entry or a command's first word is matched by (#1790, #1761). On Windows, case does not
   * matter and `sort.exe` or `SORT.COM` is `sort`, so the runner's per-program rules for `sort` apply to it;
   * elsewhere the name is matched as written.
   */
  private[llm4s] def programKey(name: String, windows: Boolean): String =
    if (!windows) name
    else {
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      Seq(".exe", ".com").find(ext => lower.length > ext.length && lower.endsWith(ext)) match {
        case Some(ext) => lower.dropRight(ext.length)
        case None      => lower
      }
    }

  /**
   * Read-only command allowlist: safe, non-destructive commands suitable for
   * inspection and navigation. This is the default for new sandbox configs.
   *
   * The list names programs; the runner also refuses the options through which some of them would write, delete
   * or run another program (`find -exec`, `git -c`, `sort -o`, a second `uniq` operand, git subcommands other than
   * reads), path arguments that lead outside the workspace, and environment variables other than locale ones.
   * See `docs/reference/workspace-sandbox.md#command-policy`.
   */
  val ReadOnlyCommands: Set[String] = Set(
    // POSIX / common Unix
    "ls",
    "cat",
    "grep",
    "pwd",
    "echo",
    "git",
    "find",
    "head",
    "tail",
    "wc",
    "sort",
    "uniq",
    "diff",
    "whoami",
    "hostname",
    // Windows equivalents / built-ins
    "dir",
    "type",
    "findstr"
  )

  /**
   * Read-write command allowlist: extends [[ReadOnlyCommands]] with commands
   * that can create, modify, or delete files. Opt-in; use when the agent
   * legitimately needs write access to the workspace.
   */
  val ReadWriteCommands: Set[String] = ReadOnlyCommands ++ Set(
    // POSIX write commands
    "cp",
    "mv",
    "mkdir",
    "rm",
    "touch",
    "chmod",
    // Windows write commands
    "copy",
    "move"
  )

  /**
   * The longest the runner keeps a request waiting at its command gate - a command for a file mutation to finish, or
   * a file mutation for running commands to end - before refusing it as `WORKSPACE_BUSY`, having done nothing. A
   * client waiting for a response allows for it on top of the request's own time.
   */
  val CommandGateWait: FiniteDuration = 30.seconds

  /**
   * How long after its wait at the gate a file change may still commit. The runner refuses, changing nothing, a change
   * not committed within `CommandGateWait + CommitAfterGate` of its start, and a client waits longer than that for the
   * response, so a change is never applied after its client gave up on it.
   */
  val CommitAfterGate: FiniteDuration = 30.seconds

  /**
   * The largest `limits.maxFileSize` the runner keeps: a snapshot holds a file whole in memory, in one array. A config
   * over it is refused by [[validate]], and a runner given one unvalidated uses this instead.
   */
  val MaxFileSize: Long = 256L * 1024L * 1024L

  val DefaultLimits: WorkspaceLimits = WorkspaceLimits(
    maxFileSize = 1048576L, // 1MB
    maxDirectoryEntries = 500,
    maxSearchResults = 100,
    maxOutputSize = 1048576L // 1MB
  )

  val DefaultExclusions: List[String] = List(
    "**/node_modules/**",
    "**/.git/**",
    "**/dist/**",
    "**/build/**",
    "**/.venv/**",
    "**/target/**",
    "**/__pycache__/**",
    "**/vendor/**"
  )

  /** Locked-down sandbox: read-only file ops, no shell, strict limits */
  val LockedDown: WorkspaceSandboxConfig = WorkspaceSandboxConfig(
    limits = DefaultLimits,
    excludePatterns = DefaultExclusions,
    shellAllowed = false,
    defaultCommandTimeout = 10.seconds,
    readOnlyPaths = Nil,
    allowedPaths = Nil,
    networkAllowed = false,
    allowedCommands = ReadOnlyCommands
  )

  /** Default permissive sandbox (current behavior). Allows both read-only and write commands. */
  val Permissive: WorkspaceSandboxConfig = WorkspaceSandboxConfig(allowedCommands = ReadWriteCommands)

  implicit val rw: ReadWriter[WorkspaceSandboxConfig] = macroRW

  /**
   * Parse a sandbox profile name into a concrete config.
   *
   * Valid names (case-insensitive, trimmed):
   *   - permissive or empty string  -> [[Permissive]]
   *   - locked or locked-down       -> [[LockedDown]]
   *
   * Unknown names return Left with an error message instead of silently
   * falling back, so that typos like strict do not weaken the sandbox.
   */
  def fromProfileName(name: String): Either[String, WorkspaceSandboxConfig] = {
    val normalized = if (name == null) "" else name.trim.toLowerCase(java.util.Locale.ROOT)
    normalized match {
      case "" | "permissive"        => Right(Permissive)
      case "locked" | "locked-down" => Right(LockedDown)
      case other                    => Left("Unknown sandbox profile: '" + other + "'")
    }
  }

  /**
   * Validates the config; returns Left with error message if invalid.
   */
  def validate(config: WorkspaceSandboxConfig): Either[String, Unit] = {
    def check(cond: Boolean, msg: String): Either[String, Unit] =
      if (cond) Right(()) else Left(msg)

    for {
      _ <- check(config.limits.maxFileSize > 0, "limits.maxFileSize must be positive")
      // a snapshot holds a file whole, in one array: a larger limit could not be kept
      _ <- check(
        config.limits.maxFileSize <= WorkspaceSandboxConfig.MaxFileSize,
        s"limits.maxFileSize must be at most ${WorkspaceSandboxConfig.MaxFileSize} bytes"
      )
      _ <- check(config.limits.maxDirectoryEntries > 0, "limits.maxDirectoryEntries must be positive")
      _ <- check(config.limits.maxSearchResults > 0, "limits.maxSearchResults must be positive")
      _ <- check(config.limits.maxOutputSize > 0, "limits.maxOutputSize must be positive")
      _ <- check(config.defaultCommandTimeout > Duration.Zero, "defaultCommandTimeout must be positive")
      _ <- check(config.defaultCommandTimeout <= 1.hour, "defaultCommandTimeout must be at most 1 hour")
      // the allowlist of a JSON config is held to the checks WORKSPACE_EXTRA_COMMANDS gets (#3064): bare names, no
      // batch files, nothing that runs other programs. The built-in profiles' own entries are exempt (`find` and
      // `git` are allowed there under their per-program rules)
      _ <- {
        val builtIn = ReadWriteCommands
        // a trusted launcher is still a bare name, never a batch file; it is only spared the denylist
        val trusted = config.trustedLaunchers.map(programKey(_, windows = true))
        val checked = config.allowedCommands.filterNot(builtIn.contains)
        parseCommandNames(checked.filterNot(n => trusted.contains(programKey(n, windows = true))).mkString(","))
          .flatMap(_ => bareNames(checked.filter(n => trusted.contains(programKey(n, windows = true)))))
          .flatMap(_ => bareNames(config.trustedLaunchers))
          .map(_ => ())
      }
      _ <- config.readExecPaths
        .collectFirst {
          case p if !p.startsWith("/")             => s"readExecPaths: '$p' is not an absolute path"
          case p if p.split('/').exists(_ == "..") => s"readExecPaths: '$p' holds '..'"
          case p if p.split('/').forall(_.isEmpty) => "readExecPaths: '/' would grant every file"
          case p if p.exists(_.isControl)          => s"readExecPaths: '$p' holds a control character"
        }
        .toLeft(())
      _ <- config.inheritedVariables.toSeq.sorted
        .collectFirst {
          case n if !VariableName.matches(n) => s"inheritedVariables: '$n' is not a variable name"
          case n if ForbiddenVariablePrefixes.exists(n.toUpperCase(java.util.Locale.ROOT).startsWith) =>
            s"inheritedVariables: '$n' cannot be passed to commands (a loader variable, or one of the runner's own)"
        }
        .toLeft(())
      _ <- check(config.maxConcurrentCommands.forall(_ > 0), "maxConcurrentCommands must be positive")
      _ <- check(
        config.commandMemoryBytes.forall(_ >= MinCommandMemoryBytes),
        s"commandMemoryBytes must be at least $MinCommandMemoryBytes (1 MiB)"
      )
      _ <- check(config.commandPidsLimit.forall(_ > 0), "commandPidsLimit must be positive")
      _ <- check(
        config.commandCpus.forall(c => !c.isNaN && c > 0 && c <= MaxCommandCpus),
        s"commandCpus must be positive and at most $MaxCommandCpus"
      )
    } yield ()
  }

  /** The least [[WorkspaceSandboxConfig.commandMemoryBytes]]: 1 MiB. */
  val MinCommandMemoryBytes: Long = 1024L * 1024L

  /** The most [[WorkspaceSandboxConfig.commandCpus]]: more CPUs than any host has. */
  val MaxCommandCpus: Double = 4096.0

  /** What makes an environment variable's name in [[WorkspaceSandboxConfig.inheritedVariables]]. */
  private val VariableName = "[A-Za-z_][A-Za-z0-9_]*".r

  /**
   * Variables never inherited, whatever `inheritedVariables` says: the dynamic loader's (which would load code into
   * every program a command starts) and the runner's own (`LLM4S_RUNNER_TOKEN`, with which a command could drive the
   * runner).
   */
  private val ForbiddenVariablePrefixes: Seq[String] = Seq("LD_", "DYLD_", "LLM4S_")
}
