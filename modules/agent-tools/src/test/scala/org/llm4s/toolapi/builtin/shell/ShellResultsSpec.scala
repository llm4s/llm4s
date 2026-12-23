package org.llm4s.toolapi.builtin.shell

import org.llm4s.toolapi.SafeParameterExtractor
import org.llm4s.toolapi.builtin.filesystem.FileConfig
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.nio.file.attribute.PosixFilePermissions

/** #3059: `ShellTool`'s output decoding, program lookup, argument checks and environment. */
class ShellResultsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val isWindows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")

  private def run(config: ShellConfig, command: String) =
    ShellTool
      .createSafe(config)
      .fold(e => fail(e.formatted), identity)
      .handler(SafeParameterExtractor(ujson.Obj("command" -> command)))
      .left
      .map(_.message)

  private def tempDir(): Path = Files.createTempDirectory("llm4s-shell-results-").toRealPath()

  "ShellTool" should "decode multi-byte output split across reads without corrupting it" in {
    assume(!isWindows, "cat")
    val dir  = tempDir()
    val text = "日本語のテキスト😀" * 300 // well over one 1024-byte read
    Files.write(dir.resolve("cjk.txt"), text.getBytes(StandardCharsets.UTF_8))
    val result = run(ShellConfig(allowedCommands = Seq("cat"), workingDirectory = Some(dir.toString)), "cat cjk.txt")
    result.value.stdout shouldBe text
    (result.value.stdout should not).include("�")
  }

  it should "report truncation when the output is exactly the limit and more follows" in {
    assume(!isWindows, "cat")
    val dir = tempDir()
    Files.write(dir.resolve("x.txt"), ("a" * 3000).getBytes(StandardCharsets.UTF_8))
    val config = ShellConfig(allowedCommands = Seq("cat"), workingDirectory = Some(dir.toString), maxOutputSize = 1024)
    run(config, "cat x.txt").value.truncated shouldBe true
  }

  it should "not run a program planted in its working directory in place of the allowed one" in {
    assume(!isWindows, "POSIX executable bit")
    val dir     = tempDir()
    val planted = dir.resolve("whoami")
    Files.writeString(planted, "#!/bin/sh\necho PLANTED\n")
    Files.setPosixFilePermissions(planted, PosixFilePermissions.fromString("rwx------"))
    val config = ShellConfig(
      allowedCommands = Seq("whoami"),
      workingDirectory = Some(dir.toString),
      environment = Map("PATH" -> s".:${dir}:/usr/bin:/bin")
    )
    (run(config, "whoami").fold(identity, _.stdout) should not).include("PLANTED")
  }

  it should "run the name it allowed, trimmed" in {
    assume(!isWindows, "echo")
    run(ShellConfig(allowedCommands = Seq("echo")), "' echo' hi").value.stdout.trim shouldBe "hi"
    run(ShellConfig(allowedCommands = Seq("echo")), "echo hi").value.stdout.trim shouldBe "hi"
  }

  "ShellConfig.readOnly" should "refuse /proc, /sys and /dev arguments by default" in {
    assume(!isWindows, "Linux's kernel views: on Windows /proc names a folder on the drive (#4035)")
    val (verdict, _) = ShellTool.checkCommand("cat /proc/self/environ", ShellConfig.readOnly())
    verdict shouldBe defined
  }

  it should "allow an ordinary file in its working directory, wherever that is (#4035)" in {
    // on Windows a checkout under C:\dev or D:\dev was refused whole: /dev named that folder
    ShellTool.checkCommand("cat README.md", ShellConfig.readOnly())._1 shouldBe None
  }

  it should "block the kernel views on Linux and macOS, and nothing on Windows, where /dev is a folder on the drive (#4035)" in {
    import org.llm4s.toolapi.builtin.filesystem.FileConfig.Platform
    ShellConfig.readOnlyBlockedPaths(Platform.Posix) shouldBe Seq("/proc", "/sys", "/dev")
    ShellConfig.readOnlyBlockedPaths(Platform.MacOS) shouldBe Seq("/proc", "/sys", "/dev")
    ShellConfig.readOnlyBlockedPaths(Platform.Windows) shouldBe empty
  }

  it should "inherit TZ" in {
    ShellConfig.DefaultInheritedEnvironment should contain("TZ")
  }

  "The argument checks" should "accept date's text values that look like refused flags" in {
    ShellTool.checkCommand("""date -d "-3 hours"""", ShellConfig.readOnly())._1 shouldBe None
    ShellTool.checkCommand("date -Ihours", ShellConfig.readOnly())._1 shouldBe None
    ShellTool.checkCommand("date -r /etc/passwd", ShellConfig.readOnly())._1 shouldBe defined
  }

  it should "check the path after = in a key=path operand" in {
    val dir    = tempDir()
    val policy = FileConfig(allowedPaths = Some(Seq(dir.toString)), blockedPaths = Seq.empty)
    val config =
      ShellConfig(allowedCommands = Seq("dd"), workingDirectory = Some(dir.toString), pathPolicy = Some(policy))
    ShellTool.checkCommand("dd if=/etc/passwd", config)._1 shouldBe defined
    ShellTool.checkCommand("dd if=inside.bin", config)._1 shouldBe None
  }
}
