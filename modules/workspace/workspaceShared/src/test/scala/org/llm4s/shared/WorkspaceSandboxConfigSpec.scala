package org.llm4s.shared

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class WorkspaceSandboxConfigSpec extends AnyFlatSpec with Matchers {
  import WorkspaceSandboxConfigSpec._

  "WorkspaceSandboxConfig" should "validate Permissive config" in {
    WorkspaceSandboxConfig.validate(WorkspaceSandboxConfig.Permissive) shouldBe Right(())
  }

  it should "validate LockedDown config" in {
    WorkspaceSandboxConfig.validate(WorkspaceSandboxConfig.LockedDown) shouldBe Right(())
  }

  it should "reject invalid maxFileSize" in {
    val bad = WorkspaceSandboxConfig.Permissive.copy(
      limits = WorkspaceLimits(maxFileSize = 0, 500, 100, 1048576)
    )
    WorkspaceSandboxConfig.validate(bad) shouldBe Left("limits.maxFileSize must be positive")
    val huge = WorkspaceSandboxConfig.Permissive.copy(
      limits = WorkspaceLimits(maxFileSize = WorkspaceSandboxConfig.MaxFileSize + 1, 500, 100, 1048576)
    )
    WorkspaceSandboxConfig.validate(huge).left.toOption.get should include("at most")
  }

  it should "keep the defaultCommandTimeoutSeconds JSON key, in whole seconds" in {
    val json = upickle.default.write(WorkspaceSandboxConfig(defaultCommandTimeout = 45.seconds))
    ujson.read(json)("defaultCommandTimeoutSeconds").num shouldBe 45
    upickle.default.read[WorkspaceSandboxConfig](json).defaultCommandTimeout shouldBe 45.seconds
  }

  it should "reject invalid defaultCommandTimeout" in {
    val bad = WorkspaceSandboxConfig.Permissive.copy(defaultCommandTimeout = Duration.Zero)
    WorkspaceSandboxConfig.validate(bad) shouldBe Left("defaultCommandTimeout must be positive")
    val tooLong = WorkspaceSandboxConfig.Permissive.copy(defaultCommandTimeout = 61.minutes)
    WorkspaceSandboxConfig.validate(tooLong) shouldBe Left("defaultCommandTimeout must be at most 1 hour")
  }

  it should "have LockedDown with shellAllowed=false" in {
    WorkspaceSandboxConfig.LockedDown.shellAllowed shouldBe false
  }

  it should "have Permissive with shellAllowed=true" in {
    WorkspaceSandboxConfig.Permissive.shellAllowed shouldBe true
  }

  it should "parse known profile names" in {
    WorkspaceSandboxConfig.fromProfileName("permissive") shouldBe Right(WorkspaceSandboxConfig.Permissive)
    WorkspaceSandboxConfig.fromProfileName("") shouldBe Right(WorkspaceSandboxConfig.Permissive)
    WorkspaceSandboxConfig.fromProfileName("locked") shouldBe Right(WorkspaceSandboxConfig.LockedDown)
    WorkspaceSandboxConfig.fromProfileName("locked-down") shouldBe Right(WorkspaceSandboxConfig.LockedDown)
  }

  it should "parse upper-case profile names under a Turkish default locale, where I lower-cases to a dotless i" in {
    val previous = java.util.Locale.getDefault
    try {
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"))
      WorkspaceSandboxConfig.fromProfileName("PERMISSIVE") shouldBe Right(WorkspaceSandboxConfig.Permissive)
      WorkspaceSandboxConfig.fromProfileName(" Locked-Down ") shouldBe Right(WorkspaceSandboxConfig.LockedDown)
    } finally java.util.Locale.setDefault(previous)
  }

  it should "reject unknown profile names" in {
    WorkspaceSandboxConfig.fromProfileName("strict") shouldBe Left("Unknown sandbox profile: 'strict'")
    WorkspaceSandboxConfig.fromProfileName("unknown-profile") shouldBe Left(
      "Unknown sandbox profile: 'unknown-profile'"
    )
  }

  "WorkspaceSandboxConfig.withExtraCommands" should "add bare program names, separated by commas or whitespace" in {
    val widened = WorkspaceSandboxConfig.Permissive.withExtraCommands(" sbt, mvn\tscala-cli ")
    widened.map(_.allowedCommands) shouldBe Right(
      WorkspaceSandboxConfig.ReadWriteCommands ++ Set("sbt", "mvn", "scala-cli")
    )
    widened.map(_.copy(allowedCommands = Set.empty)) shouldBe
      Right(WorkspaceSandboxConfig.Permissive.copy(allowedCommands = Set.empty))
  }

  it should "leave the config unchanged for an empty list" in {
    WorkspaceSandboxConfig.LockedDown.withExtraCommands(" , ") shouldBe Right(WorkspaceSandboxConfig.LockedDown)
  }

  it should "refuse a path, an option or a name with shell characters" in {
    WorkspaceSandboxConfig.Permissive.withExtraCommands("/bin/sbt") shouldBe Left(
      "'/bin/sbt' is not a bare program name"
    )
    WorkspaceSandboxConfig.Permissive.withExtraCommands("..") shouldBe Left("'..' is not a bare program name")
    WorkspaceSandboxConfig.Permissive.withExtraCommands("-x") shouldBe Left("'-x' is not a bare program name")
    WorkspaceSandboxConfig.Permissive.withExtraCommands("sbt;id") shouldBe Left("'sbt;id' is not a bare program name")
    WorkspaceSandboxConfig.Permissive.withExtraCommands("C:\\sbt.bat").isLeft shouldBe true
  }

  it should "refuse a shell or a program launcher, in any case" in {
    for (name <- Seq("sh", "bash", "Bash", "env", "xargs", "cmd.exe", "pwsh", "sudo", "bash.exe", "CMD.COM", "Env.Exe"))
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe
          Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
      }
  }

  it should "refuse every interpreter and launcher, in any case and with a .exe / .com extension (#1761)" in {
    for {
      base <- NewlyRefused
      name <- Seq(base, base.toUpperCase, base.capitalize, s"$base.exe", s"${base.toUpperCase}.EXE", s"$base.com")
    } withClue(name) {
      WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe
        Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
    }
  }

  it should "refuse the Windows forms of the shells: bash.exe, sh.exe, powershell.exe, wsl.exe (#1761)" in {
    for (name <- Seq("bash.exe", "sh.exe", "SH.EXE", "powershell.exe", "PowerShell.Exe", "pwsh.exe", "wsl.exe"))
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe
          Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
      }
  }

  it should "refuse a versioned interpreter (python3.12, perl5.36, gdb-12)" in {
    for (
      name <- Seq(
        "python3.12",
        "Python3.12.exe",
        "perl5.36",
        "lua5.4",
        "php8.2",
        "ruby3.3",
        "java21",
        "gdb-12",
        "scala3"
      )
    )
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe
          Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
      }
  }

  it should "refuse the #1805 shells, interpreter aliases, launchers, loaders, editors and Windows programs, in any " +
    "case and with a .exe / .com extension" in {
      for {
        base <- Refused1805
        name <- Seq(
          base,
          base.toUpperCase,
          base.capitalize,
          s"$base.exe",
          s"${base.toUpperCase}.EXE",
          s"$base.com",
          s"${base.capitalize}.Com"
        )
      } withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe
          Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
      }
    }

  it should "refuse each #1805 entry as a .cmd / .bat batch file too, which Windows runs through cmd.exe" in {
    for {
      base <- Refused1805
      name <- Seq(s"$base.cmd", s"${base.toUpperCase}.CMD", s"$base.bat")
    } withClue(name) {
      WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe Left(
        s"'$name' is a Windows batch file, which Windows runs through cmd.exe, so it cannot be added to the allowlist"
      )
    }
  }

  it should "refuse a Unicode look-alike of a refused name, which is not a bare program name" in {
    // Fullwidth letters, the Kelvin sign (lower-cases to `k`), the long s (upper-cases to `S`), a dotless i, a
    // combining mark, and a Cyrillic `а`: none is ASCII, so none reaches the denylist comparison at all
    val lookAlikes = Seq(
      "\uFF53\uFF45\uFF44", // ｓｅｄ
      "\u212Ash",           // Kelvin sign + sh: lower-cases to `ksh`
      "\u212ASH.EXE",
      "\u017Fed",        // long s + ed: upper-cases to `SED`
      "pyth\u043En",     // Cyrillic o
      "nod\u0435",       // Cyrillic e
      "\u0131rb",        // dotless i: upper-cases to `IRB`
      "pe\u0301rl",      // combining acute
      "ba\u0073\u0307h", // s with a combining dot above
      "\uFF50\uFF59\uFF54\uFF48\uFF4F\uFF4E3"
    )
    for (name <- lookAlikes)
      withClue(name.codePoints().toArray.map(c => f"U+$c%04X").mkString(" ")) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe
          Left(s"'$name' is not a bare program name")
      }
  }

  it should "refuse every spelling of an interpreter family and the dynamic loader, matched by prefix (#1805)" in {
    val families = Seq(
      "python3.7m",
      "python3-dbg",
      "python-dbg",
      "python3.12-config",
      "PYTHON3.7M.EXE",
      "pythonw3",
      "pypy3.10",
      "PyPy",
      "jython2.7",
      "luajit-2.1",
      "lua54",
      "LuaJIT.exe",
      "ld.so",
      "ld-linux.so.2",
      "ld-linux-x86-64.so.2",
      "ld-musl-x86_64.so.1",
      "ld64.so.1",
      "LD-LINUX.SO.2",
      "ld.so.com"
    )
    for (name <- families)
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe
          Left(s"'$name' runs other programs, so it cannot be added to the allowlist")
      }
  }

  it should "refuse a .bat or .cmd name, which Windows runs through cmd.exe (BatBadBut, #1761)" in {
    for (name <- Seq("build.bat", "build.cmd", "BUILD.BAT", "Build.Cmd", "sbt.bat", "gradlew.bat.exe"))
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt $name") shouldBe Left(
          s"'$name' is a Windows batch file, which Windows runs through cmd.exe, so it cannot be added to the allowlist"
        )
      }
  }

  it should "still accept sbt and other build tools that are not on the denylist" in {
    for (
      name <- Seq(
        "sbt",
        "SBT.EXE",
        "mvn",
        "gradle",
        "scala-cli",
        "cargo",
        "sbt-1.10",
        // near the #1805 entries and families, but not them
        "ldconfig",
        "ldd",
        "sedx",
        "tar",
        "zip",
        "unzip",
        "rsync",
        "jq",
        "rg",
        "pyright"
      )
    )
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(name).map(_.allowedCommands.contains(name)) shouldBe
          Right(true)
      }
  }

  it should "refuse any name for the locked profile, which runs no command (#1761)" in {
    val refused = WorkspaceSandboxConfig.LockedDown.withExtraCommands("sbt, mvn")
    refused.isLeft shouldBe true
    refused.left.toOption.get should (include("WORKSPACE_EXTRA_COMMANDS names mvn, sbt")
      .and(include("shellAllowed=false"))
      .and(include("could never run")))
    WorkspaceSandboxConfig.Permissive.copy(shellAllowed = false).withExtraCommands("sbt").isLeft shouldBe true
    // Nothing named: nothing to refuse
    WorkspaceSandboxConfig.LockedDown.withExtraCommands("") shouldBe Right(WorkspaceSandboxConfig.LockedDown)
  }

  private def refusedAsRunner(name: String) =
    Left(s"'$name' runs other programs, so it cannot be added to the allowlist")

  it should "refuse the #1845 Python front-ends, notebook tools and package and project runners, in any case, with a " +
    ".exe / .com extension and with a version" in {
      for {
        base <- Refused1845
        name <- Seq(
          base,
          base.toUpperCase,
          base.capitalize,
          s"$base.exe",
          s"${base.toUpperCase}.EXE",
          s"$base.com",
          s"${base}3",
          s"$base-1.2",
          s"${base.capitalize}3.12.Exe"
        )
      } withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe refusedAsRunner(name)
      }
    }

  it should "refuse each #1845 entry as a .cmd / .bat batch file (npx.cmd is how Windows installs it)" in {
    for {
      base <- Refused1845
      name <- Seq(s"$base.cmd", s"${base.toUpperCase}.CMD", s"$base.bat")
    } withClue(name) {
      WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe Left(
        s"'$name' is a Windows batch file, which Windows runs through cmd.exe, so it cannot be added to the allowlist"
      )
    }
  }

  it should "refuse a Unicode look-alike of a #1845 entry, which is not a bare program name" in {
    val lookAlikes = Seq(
      "\uFF4E\uFF50\uFF58",        // fullwidth npx
      "ipyth\u043En",              // Cyrillic o
      "jupyt\u0435r",              // Cyrillic e
      "pydo\u0441",                // Cyrillic es
      "\u0131python",              // dotless i: upper-cases to `IPYTHON`
      "u\u0301v",                  // combining acute
      "libc.mu\u017Fl-x86_64.so.1" // long s: upper-cases to `S`
    )
    for (name <- lookAlikes)
      withClue(name.codePoints().toArray.map(c => f"U+$c%04X").mkString(" ")) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(s"sbt,$name") shouldBe
          Left(s"'$name' is not a bare program name")
      }
  }

  it should "refuse every spelling of the ipython, bpython and jupyter families, matched by prefix (#1845)" in {
    for (
      name <- Seq(
        "ipython3",
        "ipython3.12",
        "IPython",
        "ipython-dev",
        "bpython-curses",
        "bpython-urwid",
        "jupyter-notebook",
        "jupyter-lab",
        "jupyter-nbconvert",
        "jupyter-execute",
        "jupyter-console",
        "Jupyter-Lab.EXE"
      )
    ) withClue(name)(WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe refusedAsRunner(name))
  }

  it should "refuse musl's dynamic loader under its C library names, in any case (#1845)" in {
    for (
      name <- Seq(
        "libc.musl-x86_64.so.1",
        "libc.musl-aarch64.so.1",
        "libc.musl-armhf.so.1",
        "LIBC.MUSL-X86_64.SO.1",
        "libc.musl-x86_64.so.1.exe",
        "libc.so",
        "libc.so.6",
        "ld-musl-aarch64.so.1"
      )
    ) withClue(name)(WorkspaceSandboxConfig.Permissive.withExtraCommands(name) shouldBe refusedAsRunner(name))
  }

  it should "still accept the names near the #1845 entries that are not them" in {
    for (
      name <- Seq(
        "pyright",
        "pylint",
        "mypy",
        "ruff",
        "black",
        "pytest-watch-not",
        "pdftotext",
        "uvicorn-not",
        "yq",
        "libcurl-config",
        "ldd",
        "condaenv-tool",
        "nodemon-x",
        "poetryx",
        // build tools an operator may add: their `exec` / `dlx` running a package is the operator's trade-off
        "npm",
        "pnpm",
        "yarn",
        "yarnpkg",
        "corepack",
        "jq"
      )
    )
      withClue(name) {
        WorkspaceSandboxConfig.Permissive.withExtraCommands(name).map(_.allowedCommands.contains(name)) shouldBe
          Right(true)
      }
  }

  "WorkspaceSandboxConfig.programKey" should "match a Windows name without case or a .exe / .com extension (#1790)" in {
    WorkspaceSandboxConfig.programKey("sort.exe", windows = true) shouldBe "sort"
    WorkspaceSandboxConfig.programKey("SORT.COM", windows = true) shouldBe "sort"
    WorkspaceSandboxConfig.programKey("Git", windows = true) shouldBe "git"
    WorkspaceSandboxConfig.programKey("git.exe.exe", windows = true) shouldBe "git.exe" // one extension is removed
    WorkspaceSandboxConfig.programKey(".exe", windows = true) shouldBe ".exe"           // no name left: kept
    WorkspaceSandboxConfig.programKey("python3.11", windows = true) shouldBe "python3.11"
    // Elsewhere a name is matched as written
    WorkspaceSandboxConfig.programKey("sort.exe", windows = false) shouldBe "sort.exe"
    WorkspaceSandboxConfig.programKey("Git", windows = false) shouldBe "Git"
  }

  "WorkspaceSandboxConfig.validate" should "refuse a launcher in allowedCommands unless it is also a trusted launcher (#3064)" in {
    val withJava = WorkspaceSandboxConfig.Permissive.copy(
      allowedCommands = WorkspaceSandboxConfig.Permissive.allowedCommands + "java"
    )
    WorkspaceSandboxConfig.validate(withJava) shouldBe Left(
      "'java' runs other programs, so it cannot be added to the allowlist"
    )
    WorkspaceSandboxConfig.validate(withJava.copy(trustedLaunchers = Set("java"))) shouldBe Right(())
    // only the launcher named is spared, and a trusted name is still a bare program name and no batch file
    WorkspaceSandboxConfig.validate(
      withJava.copy(allowedCommands = withJava.allowedCommands + "python3", trustedLaunchers = Set("java"))
    ) shouldBe Left("'python3' runs other programs, so it cannot be added to the allowlist")
    WorkspaceSandboxConfig.validate(withJava.copy(trustedLaunchers = Set("java", "run.bat"))).isLeft shouldBe true
    WorkspaceSandboxConfig.validate(withJava.copy(trustedLaunchers = Set("java", "../java"))).isLeft shouldBe true
  }

  it should "read a config with no trustedLaunchers as trusting none, and round-trip one that has them" in {
    val old = upickle.default.read[WorkspaceSandboxConfig](
      upickle.default.write(WorkspaceSandboxConfig.Permissive).replace(",\"trustedLaunchers\":[]", "")
    )
    old.trustedLaunchers shouldBe Set.empty
    val trusting = WorkspaceSandboxConfig.Permissive.copy(trustedLaunchers = Set("java"))
    upickle.default.read[WorkspaceSandboxConfig](upickle.default.write(trusting)) shouldBe trusting
  }
}

object WorkspaceSandboxConfigSpec {

  // #1805: each runs code with no forbidden character, and none was on the denylist before
  val Refused1805 = Seq(
    // shells
    "ash",
    "mksh",
    "yash",
    "rbash",
    "elvish",
    "nu",
    "xonsh",
    // interpreter aliases
    "pypy",
    "pypy3",
    "jython",
    "pyw",
    "javaw",
    "jjs",
    "luajit",
    "rscript",
    "r",
    "julia",
    "guile",
    "racket",
    "swipl",
    "sbcl",
    "clisp",
    "escript",
    "erl",
    "iex",
    "elixir",
    "ghci",
    "runghc",
    "ocaml",
    "scala",
    "kotlin",
    "kotlinc",
    "groovy",
    "osascript",
    "dc",
    // launchers and loaders
    "setpriv",
    "capsh",
    "prlimit",
    "numactl",
    "fakeroot",
    "proot",
    "bwrap",
    "firejail",
    "gosu",
    "su-exec",
    "tini",
    "unbuffer",
    "tmux",
    "screen",
    "valgrind",
    "lldb",
    "perf",
    "ld.so",
    // editors and stream editors that run a command, and schedulers
    "sed",
    "vi",
    "vim",
    "nvim",
    "ex",
    "view",
    "emacs",
    "at",
    "batch",
    "crontab",
    // Windows programs that run another one
    "forfiles",
    "conhost",
    "explorer",
    "regsvr32",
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

  // #1761, #1792: interpreters and launchers run arbitrary code with no forbidden character
  // (`python3 -c "__import__('os').system('id')"`), so none of them may be added either
  val NewlyRefused = Seq(
    // interpreters
    "python",
    "python3",
    "perl",
    "ruby",
    "node",
    "php",
    "lua",
    "tclsh",
    "awk",
    "gawk",
    "mawk",
    "nawk",
    "java",
    "jshell",
    "make",
    "expect",
    // launchers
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
    "toybox",
    "busybox",
    // debuggers, remote and container tools
    "strace",
    "ltrace",
    "gdb",
    "ssh",
    "docker",
    "podman",
    // privilege and namespace tools
    "runuser",
    "doas",
    "pkexec",
    "nsenter",
    "unshare",
    "taskset",
    "chrt",
    // Windows hosts and shells
    "wsl",
    "cscript",
    "wscript",
    "mshta",
    "rundll32",
    "powershell",
    "pwsh",
    // cmd.exe built-ins that run a file (#1792)
    "call",
    "start"
  )

  // #1845: Python front-ends, notebook tooling, and package and project runners that run the code or command named in
  // their arguments
  val Refused1845 = Seq(
    "ipython",
    "bpython",
    "ptpython",
    "ptipython",
    "pydoc",
    "pdb",
    "idle",
    "jupyter",
    "papermill",
    "voila",
    "marimo",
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
    "fnm"
  )

}
