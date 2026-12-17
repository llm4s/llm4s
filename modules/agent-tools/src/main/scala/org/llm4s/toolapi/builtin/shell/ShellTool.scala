package org.llm4s.toolapi.builtin.shell

import org.llm4s.toolapi._
import org.llm4s.toolapi.builtin.filesystem.{ FileConfig, PathPolicy }
import org.llm4s.types.Result
import org.llm4s.config.ProgramSearchLoader
import org.llm4s.util.process.{ CommandTokenizer, ProgramResolver }
import upickle.default._

import java.io.File
import java.nio.charset.Charset
import java.nio.file.{ Path, Paths }
import java.util.Locale
import scala.concurrent.duration.{ DurationLong, FiniteDuration }
import scala.collection.mutable
import scala.util.Try

/**
 * Shell command execution result.
 */
case class ShellResult(
  command: String,
  exitCode: Int,
  stdout: String,
  stderr: String,
  @upickle.implicits.key("executionTimeMs") executionTime: FiniteDuration,
  truncated: Boolean,
  timedOut: Boolean
)

object ShellResult {
  import org.llm4s.util.DurationJson.millisRW
  implicit val shellResultRW: ReadWriter[ShellResult] = macroRW[ShellResult]
}

/**
 * Tool for executing shell commands under a strict allowlist.
 *
 * IMPORTANT: This tool requires an explicit allowlist of commands for safety.
 * It will not execute any command whose first token is not in the allowlist.
 *
 * == Execution model ==
 *
 * Commands are tokenized with shell-style quoting (see `org.llm4s.util.process.CommandTokenizer`) and
 * executed directly via `ProcessBuilder` '''without invoking a shell'''. As a
 * consequence:
 *
 *   - No glob expansion (`*`, `?`, `[abc]` are passed literally to the program).
 *   - No variable substitution (`$VAR`, `${VAR}`, `$(...)`, backticks).
 *   - No command chaining or redirection (`&&`, `;`, `|`, `<`, `>`, `&`).
 *   - Quoted arguments are honoured: `echo "hello world"` runs `echo` with one
 *     argument `hello world`, not two.
 *
 * Combined with the allowlist, this means LLM-supplied input that contains
 * shell metacharacters cannot escape into a shell — characters such as `&&`
 * survive tokenization as literal argument bytes and are handed to the
 * allowlisted program, which generally treats them as harmless input.
 *
 * == Environment and files ==
 *
 * A command receives a scrubbed environment (see [[ShellConfig]]): only the variables named in
 * `inheritedEnvironment`, plus `environment`. The files a command names are not checked unless
 * [[ShellConfig.pathPolicy]] is set; then every file-like argument must pass that `FileConfig`'s
 * `isPathAllowed`: the file tools' allowed and blocked entries and real-location rule, with the argument judged as
 * the program will hand it to the OS, `..` and all. A `..` after a link is read both ways: physically, as POSIX
 * applies it (the link target's parent), and lexically, as Windows applies it (the directory holding the link), and
 * both locations must be allowed. The file tools, which open the path themselves, remove `..` as text first.
 * A value attached to a flag is checked as a path too: the value after `=` of a long option (`--file=x`), and every
 * tail of a short-option cluster (`-fx`, `-ifx`), within a budget of file-system lookups for the whole command. A
 * value that is one plain path component costs one lookup - whether anything is there - and is resolved in full only
 * when something is; this gives the full check's verdict exactly, with no assumption about name lengths.
 * `file -C`, `-m`, `-M` and `-f`, `date -f` and `-r`, `wc --files0-from`, and `sort -o`, `--output`, `-T`,
 * `--temporary-directory`, `--compress-program` and `--files0-from` (which write a file, run a program or read one
 * the command does not name) are refused whatever the policy: anywhere in a short-option
 * cluster, attached value or not, under any abbreviation of the long form, with or without `=value`, wherever they
 * appear, `--` or not before them, and however the program is spelled (`/usr/bin/file`, `FILE`, `file.exe`).
 *
 * On Windows, with or without a path policy, an argument, the working directory and an `environment` value are
 * refused when they hold a character a program reading its command line in an ANSI code page may receive as a
 * different ASCII character ("best fit": `..／..／secret` as `../../secret`, `-ｏ` as `-o`; see `WindowsBestFit`,
 * #1766). On a double-byte ANSI host (code pages 932, 936, 950) an argument the JDK puts in quotes is also refused
 * when it holds a character whose second byte is 0x5C, the byte of `\` (`a 表`, #1807).
 *
 * == Features ==
 *
 *   - Command allowlist for security
 *   - Configurable working directory
 *   - Optional path policy for file arguments
 *   - Scrubbed environment
 *   - Timeout support
 *   - Output size limits
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.shell._
 *
 * // Read-only shell (safe commands)
 * val readOnlyShell = ShellTool.createSafe(ShellConfig.readOnly())
 *
 * // Development shell (common dev tools)
 * val devShell = ShellTool.createSafe(ShellConfig.development(workingDirectory = Some("/home/user/project")))
 *
 * val tools = devShell.flatMap(shell => org.llm4s.toolapi.ToolRegistry.of(Seq(shell)))
 * }}}
 */
object ShellTool {

  /**
   * The clock a command's `executionTime` is measured on: the monotonic one, since a wall-clock step (an NTP
   * correction, a resumed VM) would distort a duration (#4033).
   */
  private[builtin] def nowNanos(): Long = System.nanoTime()

  private def createSchema = Schema
    .`object`[Map[String, Any]]("Shell command parameters")
    .withProperty(
      Schema.property(
        "command",
        Schema.string("The shell command to execute")
      )
    )

  /**
   * Create a shell tool with the given configuration, returning a Result for safe error handling.
   *
   * @param config Shell configuration with required allowedCommands
   */
  def createSafe(config: ShellConfig): Result[ToolFunction[ShellResult]] =
    ToolBuilder[ShellResult](
      name = "shell_command",
      description = s"Execute shell commands. " +
        s"Allowed commands: ${config.allowedCommands.mkString(", ")}. " +
        s"Timeout: ${config.timeout.toMillis}ms. " +
        config.workingDirectory
          .map(d => s"Working directory: ${FileConfig.describe(Seq(d), FileConfig.userHome)}")
          .getOrElse(""),
      schema = createSchema
    ).withHandler { extractor =>
      for {
        command <- extractor.getString("command")
        result  <- executeCommand(command, config).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.Shell))

  private def executeCommand(
    command: String,
    config: ShellConfig
  ): Either[String, ShellResult] =
    // on Windows `\` separates path components, so outside quotes it is kept rather than read as an escape (#3065)
    CommandTokenizer.tokenize(command, backslashEscapes = !OnWindows).flatMap { tokens =>
      tokens.headOption match {
        case None =>
          Left("Command cannot be empty")
        case Some(baseCommand) if !allowed(config, baseCommand, OnWindows) =>
          Left(s"Command '$baseCommand' is not allowed. Allowed: ${config.allowedCommands.mkString(", ")}")
        case Some(baseCommand) =>
          refusal(baseCommand.trim, tokens.drop(1), config, _ => (), OnWindows, WindowsBestFit.hostAnsiCodePage) match {
            case Some(reason) => Left(reason)
            case None         =>
              // the trimmed name the allowlist matched is what runs (#3059), from the path the resolver finds
              resolveProgram(baseCommand.trim, config)
                .flatMap(program => runProcess(program +: tokens.drop(1), command, config))
          }
      }
    }

  /**
   * Whether the allowlist names `command` as given: exactly, or on Windows, where file names are not case-sensitive,
   * without regard to case. The suffix is part of the name (`tool.com` is not `tool`), so what runs is what was allowed.
   */
  private def allowed(config: ShellConfig, command: String, windows: Boolean): Boolean =
    config.isCommandAllowed(command) ||
      (windows && config.allowedCommands.exists(_.equalsIgnoreCase(command.trim)))

  /** Commands whose arguments are not file names, so the path policy does not look at them. */
  private val NoFileArguments = Set("echo", "pwd", "date", "whoami", "which")

  /**
   * Flags that make an otherwise read-only command write a file, run a program, or read a file it does not name as an
   * argument, by command. `file -M` is Apple's form of `-m` (magic files, whose lines it echoes in warnings). `sort`
   * is not on the read-only list, but is often added to it: `-o` / `--output` write a file, `-T` /
   * `--temporary-directory` write temporary files to a directory of the caller's choosing (which the path policy
   * would check, but which nothing checks without one), `--compress-program` runs a program and `--files0-from`
   * reads the names of the files to sort from a file.
   */
  private val DeniedShortFlags =
    Map("file" -> Set('C', 'm', 'M', 'f'), "date" -> Set('f', 'r'), "sort" -> Set('o', 'T'))
  private val DeniedLongFlags = Map(
    "file" -> Set("--compile", "--magic-file", "--files-from"),
    "date" -> Set("--file", "--reference"),
    "wc"   -> Set("--files0-from"),
    "sort" -> Set("--output", "--temporary-directory", "--compress-program", "--files0-from")
  )

  private val OnWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")

  /**
   * Options whose value is text, never opened as a path, by command: `sort -t` / `--field-separator` take a separator
   * character. A value attached to one is not read as options or checked as a path (`sort -to` sets the separator to
   * `o`, and `sort -t/` to `/`). The letters before it in a cluster still are, and so is a value given as the next
   * argument (`sort -t /`), because an option before `-t` may have taken `-t` as its value and left the next
   * argument an operand (`sort --random-source -t /etc/passwd` reads `/etc/passwd`).
   */
  private val TextShortFlags =
    // date's -d and -I take text (`-d "-3 hours"`, `-Ihours`), never a file: not read as more flags (#3059)
    (if (OnWindows) Map.empty[String, Set[Char]] else Map("sort" -> Set('t'))) + ("date" -> Set('d', 'I'))
  private val TextLongFlags =
    Map("sort" -> Set("--field-separator"), "date" -> Set("--date", "--iso-8601", "--rfc-3339"))

  /** Options whose value is the next argument and is text, so that argument is not read as a flag (`date -d "-3 hours"`). */
  private val TextValueOptions = Map("date" -> Set("-d", "--date"))

  /** `args` without the text values of [[TextValueOptions]]. */
  private def withoutTextValues(program: String, args: Seq[String]): Seq[String] = {
    val options = TextValueOptions.getOrElse(program, Set.empty[String])
    if (options.isEmpty) args
    else
      args.indices
        .filterNot(i => i > 0 && options.contains(args(i - 1)))
        .map(args)
  }

  /**
   * On Windows, `sort` may be Windows' own `sort.exe`, which writes its output with `/O[UTPUT] file` and its
   * temporary files with `/T[EMPORARY] dir`, its switches in either case; or a GNU `sort` found earlier on the
   * `PATH`. So there a cluster holding `o` or `t` in either case is refused (`-t` included, rather than guessing which
   * program runs), and so is a `/` switch starting with one, as the workspace runner's command policy does.
   */
  private val WindowsDeniedShortFlags = Map("sort" -> Set('o', 'O', 't', 'T'))

  private def windowsSwitch(command: String, args: Seq[String]): Option[String] =
    WindowsDeniedShortFlags
      .get(command)
      .filter(_ => OnWindows)
      .flatMap(denied => args.find(arg => arg.length > 1 && arg.startsWith("/") && denied.contains(arg.charAt(1))))

  /**
   * The part of a flag that the option rules read: a short-option cluster up to and including a text option
   * (`-rto` gives `-rt`), and a text long option's name without its value (`--field-separator=o`).
   */
  private def optionPart(program: String, flag: String): String =
    if (flag.startsWith("--")) {
      val name = flag.takeWhile(_ != '=')
      if (TextLongFlags.getOrElse(program, Set.empty[String]).exists(option => namesLongOption(name, option))) name
      else flag
    } else {
      val text = TextShortFlags.getOrElse(program, Set.empty[Char])
      val at   = flag.indexWhere(text.contains, 1)
      if (at < 0) flag else flag.substring(0, at + 1)
    }

  /** Endings Windows adds to a program name when it looks one up (`file` runs `file.exe`). */
  private val ExecutableSuffixes = Seq(".exe", ".com", ".bat", ".cmd")

  /**
   * The program a command names, as the option rules match it: its last path component with either separator
   * (`/usr/bin/file`, `C:\tools\file.exe`), lower-cased, with trailing dots and spaces and an executable suffix
   * removed. Windows and macOS's default file system find a program whatever the case of its name, and Windows adds
   * `.exe` itself, so `FILE -C` and `file.exe -C` run `file -C`. Elsewhere this only refuses more.
   */
  private def programName(command: String): String = {
    val last    = command.substring(command.lastIndexWhere(c => c == '/' || c == '\\') + 1)
    val trimmed = last.reverse.dropWhile(c => c == '.' || c == ' ').reverse.toLowerCase(Locale.ROOT)
    ExecutableSuffixes
      .find(suffix => trimmed.endsWith(suffix) && trimmed.length > suffix.length)
      .fold(trimmed)(suffix => trimmed.dropRight(suffix.length))
  }

  /**
   * The file-system work the path policy did for one command: `probes` existence lookups of a plain name, `resolutions`
   * paths resolved in full, and `spent` lookups charged to the command's budget (at most `MaxPathSteps`).
   */
  final private[builtin] case class PathCheckCost(probes: Int, resolutions: Int, spent: Int)

  /**
   * Why the command may not run, or `None`, decided without running it, and what its path checks cost (all zero
   * when nothing was checked against a path policy). Lets a test bound the work the checks do by counting it,
   * rather than timing it (#1770). `windows` and `ansiCodePage` let a test apply the Windows character rule
   * ([[WindowsBestFit]], #1766) on another host; the other Windows rules follow the host.
   */
  private[builtin] def checkCommand(
    command: String,
    config: ShellConfig,
    windows: Boolean = OnWindows,
    ansiCodePage: Option[Charset] = WindowsBestFit.hostAnsiCodePage
  ): (Option[String], PathCheckCost) = {
    var cost = PathCheckCost(0, 0, 0)
    val verdict = CommandTokenizer.tokenize(command, backslashEscapes = !windows) match {
      case Left(reason)                                            => Some(reason)
      case Right(tokens) if tokens.isEmpty                         => Some("Command cannot be empty")
      case Right(tokens) if !allowed(config, tokens.head, windows) => Some(s"Command '${tokens.head}' is not allowed")
      case Right(tokens) =>
        refusal(tokens.head.trim, tokens.drop(1), config, spent => cost = spent, windows, ansiCodePage)
    }
    (verdict, cost)
  }

  /**
   * Why the command may not run, or `None`; `observe` is given what the path checks cost, when there were any. On
   * Windows (`windows`) the character rule ([[bestFitRefusal]]) comes first, with or without a path policy.
   */
  private def refusal(
    command: String,
    args: Seq[String],
    config: ShellConfig,
    observe: PathCheckCost => Unit,
    windows: Boolean,
    ansiCodePage: Option[Charset]
  ): Option[String] = {
    // As spelled: only an exact name is exempt from the path policy (`ECHO` may be another program)
    val executable = Try(Paths.get(command).getFileName.toString).getOrElse(command)
    val program    = programName(command)
    (if (windows) bestFitRefusal(args, config, ansiCodePage) else None)
      .orElse(
        deniedFlag(program, withoutTextValues(program, args))
          .orElse(windowsSwitch(program, args))
          .map(flag => s"Flag '$flag' is not allowed for '$command'")
      )
      .orElse(config.pathPolicy.flatMap(policy => pathRefusal(executable, program, args, config, policy, observe)))
  }

  /**
   * On Windows, a program that reads its command line in an ANSI code page may receive a character as a different
   * ASCII one ("best fit", #1766): `..／..／secret` as `../../secret`, `-ｏ` as `-o`. Every check here reads the
   * arguments as UTF-16, so an argument, the working directory or an environment value holding such a character is
   * refused, whatever the program and with or without a path policy (see [[WindowsBestFit]]). On a double-byte ANSI
   * host (code pages 932, 936, 950), an argument the JDK puts in quotes is also refused when it holds a character
   * whose second byte is 0x5C (`\`), which a byte-wise parser reads as escaping the closing quote (#1807). An
   * argument holding `"` is refused on every Windows host, since the JDK does not escape it and the program splits
   * it into several arguments the checks never saw (#3271).
   */
  private def bestFitRefusal(args: Seq[String], config: ShellConfig, ansiCodePage: Option[Charset]): Option[String] =
    args.iterator
      .flatMap(arg =>
        WindowsBestFit
          .refusal(arg, WindowsBestFit.isOptionLike(arg), ansiCodePage)
          .orElse(WindowsBestFit.quotedTrailByteRefusal(arg, ansiCodePage))
          .orElse(doubleQuoteRefusal(arg))
          .map(why => s"Argument '$arg' is not allowed on Windows: it holds $why")
      )
      .nextOption()
      .orElse(
        config.workingDirectory.flatMap(dir =>
          WindowsBestFit
            .refusal(dir, optionLike = false, ansiCodePage)
            .map(why => s"The working directory '$dir' is not allowed on Windows: it holds $why")
        )
      )
      .orElse(
        config.environment.iterator
          .flatMap { case (name, value) =>
            WindowsBestFit
              .refusal(value, optionLike = false, ansiCodePage)
              .map(why => s"The value of the environment variable '$name' is not allowed on Windows: it holds $why")
          }
          .nextOption()
      )

  /**
   * Why `arg` may not be passed on Windows because it holds a double quote, or `None` (#3271). The JDK hands a child
   * one command-line string, and in its default legacy mode wraps an argument that needs quoting in quotes without
   * escaping the ones inside: `x" /O "C:\out.txt` reaches `sort.exe` as `"x" /O "C:\out.txt"`, which the child's
   * parser (`CommandLineToArgvW` or the C runtime's) splits into three arguments, one of them `/O`. Every check here
   * saw one operand, so an argument that holds `"` is refused, whatever the program and with or without a path
   * policy (a path policy refuses it anyway: `"` is not valid in a Windows path).
   */
  private def doubleQuoteRefusal(arg: String): Option[String] =
    Option.when(arg.indexOf('"') >= 0)(
      "a double quote ('\"'), which the program may read as ending the argument, so the one argument the checks " +
        "saw could reach it as several"
    )

  /**
   * Every argument that looks like a flag, `--` or not before it. A `--` does not reliably end the options: when it
   * follows an option that takes an argument (`file -F -- -f list`), `getopt` reads it as that argument and goes on
   * reading options. So a flag-looking argument is checked wherever it is, which also refuses a file whose name
   * looks like a denied flag; that is the price of not modelling each program's options.
   */
  private def flagsOf(args: Seq[String]): Seq[String] =
    args.filter(arg => arg != "--" && arg.startsWith("-") && arg.length > 1)

  private def deniedFlag(command: String, args: Seq[String]): Option[String] = {
    val shortDenied = DeniedShortFlags.getOrElse(command, Set.empty[Char]) ++
      (if (OnWindows) WindowsDeniedShortFlags.getOrElse(command, Set.empty[Char]) else Set.empty[Char])
    val longDenied = DeniedLongFlags.getOrElse(command, Set.empty[String])
    flagsOf(args).find { flag =>
      val part = optionPart(command, flag)
      if (part.startsWith("--")) longDenied.exists(denied => namesLongOption(part, denied))
      else part.drop(1).exists(shortDenied.contains)
    }
  }

  /**
   * Whether `flag` may select the long option `option` (spelled with its leading `--`). GNU `getopt_long` accepts
   * any unambiguous prefix of a long option name (`date --fil` is `date --file`), and a value may follow `=`, so
   * every non-empty prefix of the name counts. This also refuses some prefixes the program would reject as
   * ambiguous, which costs nothing.
   */
  private def namesLongOption(flag: String, option: String): Boolean = {
    val name = flag.takeWhile(_ != '=')
    name.length > 2 && option.startsWith(name)
  }

  /** The long options that make `ls` follow links. */
  private val LsDereferenceOptions =
    Seq("--dereference", "--dereference-command-line", "--dereference-command-line-symlink-to-dir")

  /**
   * Hold the file-like arguments of a command to the path policy: the working directory, every argument and every
   * value attached to a flag must be allowed, and a flag that carries a path, or makes `ls` follow links, is refused.
   * The checks share one `PathChecks`, so the whole command costs at most `MaxPathSteps` lookups.
   */
  private def pathRefusal(
    executable: String,
    program: String,
    args: Seq[String],
    config: ShellConfig,
    policy: FileConfig,
    observe: PathCheckCost => Unit
  ): Option[String] = {
    // Not normalised: the policy reads a `..` after a link both as POSIX (physical) and as Windows (lexical) does
    val base = Try(config.workingDirectory.fold(Paths.get(""))(Paths.get(_)).toAbsolutePath).toOption
    base match {
      case None => Some("Invalid working directory")
      case Some(dir) =>
        val checks = new PathChecks(dir, policy.entries)
        val verdict = checks.checkBase() match {
          case Unchecked => Some(tooCostly(program))
          case Refused   => Some("The working directory is outside the allowed paths")
          case Allowed if NoFileArguments.contains(executable) => None
          case Allowed =>
            if (args.exists(_.length > MaxArgumentLength)) Some(tooCostly(program))
            else argumentRefusal(program, args.filter(_ != "--"), checks)
        }
        observe(checks.cost)
        verdict
    }
  }

  /** The longest argument checked against the path policy; a longer one is refused rather than walked (`PATH_MAX`). */
  private val MaxArgumentLength = 4096

  /**
   * The file-system lookups the path policy may spend on one command, as the workspace runner's command policy
   * allows: a path resolved in full costs two per component (one for each reading of `..`), a value that is one plain
   * component costs one (see `PathChecks`). An ordinary command spends a few hundred; the cap stops a crafted one
   * (thousands of options, each with thousands of distinct tails to check) from holding the caller for minutes before
   * the command starts, which `ShellConfig.timeout` would not cover. It is refused instead.
   */
  private val MaxPathSteps = 20000

  private def tooCostly(program: String): String =
    s"The arguments of '$program' are too long or too many to check against the path policy " +
      s"(at most $MaxArgumentLength characters an argument and $MaxPathSteps path lookups a command)"

  /** What a check of one path found. */
  sealed private trait Verdict
  private case object Allowed   extends Verdict
  private case object Refused   extends Verdict // outside the allowed paths, or not a valid path
  private case object Unchecked extends Verdict // the command's lookup budget ran out first

  /**
   * The path checks of one command: against `entries`, resolved once for the command, from `base`, the working
   * directory, whose readings are resolved once, by `checkBase`; each distinct value checked once, and all of them
   * within `MaxPathSteps` lookups.
   *
   * A value that is one plain path component (`PathPolicy.isSingleName`: no separator, not `.` or `..`, nothing
   * Windows reads specially) names at most the one entry `base / value`. It costs one lookup (two when the working
   * directory's physical and lexical readings differ): whether anything is there. When nothing is, its readings are
   * the working directory's with the name appended, and the policy is applied to them with no further lookup; this
   * is exactly the verdict of the full check, whatever the length of the name (see `PathPolicy.childReadings`). When
   * something is there - a file, a directory, a link - or the value is not one plain component, it is resolved in
   * full, as every path was before. So a flag of thousands of letters whose tails name nothing costs one lookup a
   * tail, not one or two a component of the whole path for each.
   */
  final private class PathChecks(base: Path, entries: PathPolicy.Entries) {
    private var remaining                                 = MaxPathSteps
    private val seen                                      = mutable.HashMap.empty[String, Verdict]
    private var baseReadings: Option[PathPolicy.Readings] = None
    private var probes                                    = 0
    private var resolutions                               = 0
    private var spent                                     = 0

    private def charge(lookups: Int): Boolean = {
      remaining -= lookups
      if (remaining >= 0) spent += lookups
      remaining >= 0
    }

    /** What the checks have cost so far. */
    def cost: PathCheckCost = PathCheckCost(probes, resolutions, spent)

    private def probe(path: Path): Boolean = {
      probes += 1
      PathPolicy.entryExists(path)
    }

    /** Check the working directory, and keep its readings for the values resolved against it. */
    def checkBase(): Verdict =
      if (!charge(fullCost(base))) Unchecked
      else {
        resolutions += 1
        baseReadings = PathPolicy.allowedReadings(base, entries)
        if (baseReadings.isDefined) Allowed else Refused
      }

    // Two readings (physical and lexical), each a lookup per component and one for the root
    private def fullCost(path: Path): Int = 2 * (path.getNameCount + 1)

    private def fullCheck(path: Path): Verdict =
      if (!charge(fullCost(path))) Unchecked
      else {
        resolutions += 1
        if (PathPolicy.resolve(path, entries).isDefined) Allowed else Refused
      }

    private def check(value: String): Verdict =
      baseReadings match {
        case None => Refused // the working directory was refused, so nothing is checked against it
        case Some(parent) if PathPolicy.isSingleName(value) =>
          if (!charge(parent.probes)) Unchecked
          else
            PathPolicy.childReadings(parent, value, probe) match {
              case PathPolicy.Child.Absent(readings) => if (PathPolicy.permits(readings, entries)) Allowed else Refused
              case PathPolicy.Child.Resolve          => resolveInFull(value)
            }
        case Some(_) => resolveInFull(value)
      }

    private def resolveInFull(value: String): Verdict =
      Try(base.resolve(value)).toOption.fold[Verdict](Refused)(fullCheck)

    /** `value` resolved against the working directory, as the program will open it. */
    def checkValue(value: String): Verdict =
      seen.getOrElse(
        value, {
          val verdict = check(value)
          if (verdict != Unchecked) seen.update(value, verdict)
          verdict
        }
      )
  }

  private def isFlag(arg: String): Boolean = arg.startsWith("-") && arg.length > 1

  /**
   * Every argument but `--` is checked both ways: as a flag when it looks like one, and as a path. A `--` may be
   * consumed as an option's argument (see `flagsOf`), and an option's argument may itself be a file
   * (`grep -f -x`), so neither its position nor its leading `-` settles which one the program will take it for.
   * A flag's attached values (see `attachedValues`) are checked as paths too. A repeated argument gets the same
   * verdict, so it is checked once (`distinct`): a flag repeated many times is not cut into its tails again.
   */
  private def argumentRefusal(program: String, args: Seq[String], checks: PathChecks): Option[String] =
    args.distinct.iterator
      .flatMap { arg =>
        val asFlag = if (isFlag(arg)) flagRefusal(program, arg) else None
        asFlag
          .orElse(valueRefusal(program, arg, None, Iterator.single(0), checks))
          .orElse(valueRefusal(program, arg, Some(arg), attachedValues(program, arg), checks))
      }
      .nextOption()

  /**
   * The first refusal among the values of `arg` that start at `starts`: `arg` itself as an argument (`flag` empty),
   * or the values attached to the flag `arg`.
   */
  private def valueRefusal(
    program: String,
    arg: String,
    flag: Option[String],
    starts: Iterator[Int],
    checks: PathChecks
  ): Option[String] =
    starts
      .map { start =>
        val value = arg.substring(start)
        (value, checks.checkValue(value))
      }
      .collectFirst {
        case (_, Unchecked) => tooCostly(program)
        case (value, Refused) =>
          flag.fold(s"Argument '$value' is outside the allowed paths, or not a valid path")(f =>
            s"Flag '$f' carries the value '$value', which is outside the allowed paths, or not a valid path"
          )
      }

  /**
   * Where the values a flag may carry attached to it start, which the program may open as a path (#1723), without
   * modelling which options take a value:
   *
   *  - a long option contributes the value after its `=` (`--file=lout`, and under any abbreviation, `--fil=lout`);
   *  - a short option contributes every tail of its cluster after the dash (`-iflout` gives `iflout`, `flout`, `lout`,
   *    ...), since any letter in it may be an option that takes the rest as its value (`-f lout` attached as
   *    `-flout`, after other options as `-iflout`).
   *
   * The value of a text option (see `TextShortFlags`) is left out. A tail that names nothing stays inside the working directory and passes, so the check refuses
   * only a tail that reaches outside the allowed paths: a link out, a blocked file, or `..`. A value that is text to
   * the program (`grep -e..`) is refused when it happens to name such a file; that over-blocking is the price of not
   * modelling each program's options.
   */
  private def attachedValues(program: String, arg: String): Iterator[Int] =
    // a `key=path` operand (`dd if=/etc/passwd`): the text after its first `=` is checked as a path too (#3059)
    if (!isFlag(arg)) {
      val at = arg.indexOf('=')
      if (at > 0 && at < arg.length - 1) Iterator.single(at + 1) else Iterator.empty
    } else if (arg.startsWith("--")) {
      val part = optionPart(program, arg)
      val at   = part.indexOf('=')
      if (at < 0 || at == arg.length - 1) Iterator.empty else Iterator.single(at + 1)
    } else {
      Iterator.range(1, optionPart(program, arg).length)
    }

  private def flagRefusal(command: String, flag: String): Option[String] =
    if (optionPart(command, flag).exists(c => c == '/' || c == '\\'))
      Some(s"Flag '$flag' carries a path, which the path policy cannot check")
    else if (command == "ls" && LsDereferenceOptions.exists(option => namesLongOption(flag, option)))
      Some(s"Flag '$flag' follows links, which the path policy does not allow")
    else if (command == "ls" && !flag.startsWith("--") && flag.drop(1).exists(c => c == 'L' || c == 'H'))
      Some(s"Flag '$flag' follows links, which the path policy does not allow")
    else None

  /**
   * The absolute path to start for `name` (#3059): an allowlist entry spelled as a path is started as written;
   * a bare name is looked up by `org.llm4s.util.process.ProgramResolver`, never in the working directory, the JVM's
   * own directory or a relative `PATH` entry, so a program planted there is not run in its place.
   */
  private def resolveProgram(name: String, config: ShellConfig): Either[String, String] =
    if (name.exists(c => c == '/' || c == '\\')) Right(name)
    else {
      val search = ProgramSearchLoader.host()
      // as given: a suffix the caller wrote (`tool.com`) is the file to run, never one beside it (`tool.exe`)
      val key = name
      ProgramResolver
        .resolve(key, search, untrustedRoots(config), ownerName = "the shell tool")
        .left
        .map(refusal => s"${refusal.code}: ${refusal.message}")
        .map(_.toString)
    }

  /** Directories nothing inside of is run: the command's working directory, which the agent may write. */
  private def untrustedRoots(config: ShellConfig): Seq[Path] =
    config.workingDirectory.flatMap(dir => Try(Paths.get(dir).toAbsolutePath).toOption).toSeq

  private def runProcess(
    tokens: Seq[String],
    originalCommand: String,
    config: ShellConfig
  ): Either[String, ShellResult] = {
    val startTime = nowNanos()

    Try {
      val processBuilder = new ProcessBuilder(tokens: _*)

      // Set working directory if configured
      config.workingDirectory.foreach(dir => processBuilder.directory(new File(dir)))

      // The command gets only the inherited variables that were named, then the configured ones
      val environment = processBuilder.environment()
      config.inheritedEnvironment.foreach { names =>
        val kept = names.flatMap(name => Option(environment.get(name)).map(name -> _))
        environment.clear()
        kept.foreach { case (k, v) => environment.put(k, v) }
      }
      // An inherited PATH keeps only the entries the program itself was looked up in, so a program that looks up
      // another by name never finds one in the working directory (#3059)
      if (environment.containsKey("PATH") && !config.environment.contains("PATH")) {
        val search = ProgramSearchLoader.host().copy(path = Option(environment.get("PATH")))
        ProgramResolver.childPath(search, untrustedRoots(config)) match {
          case Some(path) => environment.put("PATH", path)
          case None       => environment.remove("PATH")
        }
      }
      config.environment.foreach { case (k, v) => environment.put(k, v) }

      ShellProcess.run(processBuilder, config.timeout, config.maxOutputSize)
    }.toEither.left
      .map(e => s"Command execution failed: ${e.getMessage}")
      .flatMap {
        case ShellProcess.Interrupted =>
          Left("Command interrupted: the call was cancelled or timed out, and the command was stopped")
        case f: ShellProcess.Finished =>
          Right(
            ShellResult(
              command = originalCommand,
              exitCode = f.exitCode,
              stdout = f.stdout,
              stderr = f.stderr,
              executionTime = ((nowNanos() - startTime) / 1_000_000L).millis,
              truncated = f.truncated,
              timedOut = f.timedOut
            )
          )
      }
  }
}
