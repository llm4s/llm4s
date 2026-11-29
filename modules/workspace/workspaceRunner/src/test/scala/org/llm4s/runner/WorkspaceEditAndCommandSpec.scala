package org.llm4s.runner

import org.llm4s.shared._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.concurrent.duration._
import scala.util.Using

/** #3060's edits and pages, and #3062's command arguments, on the runner's direct interface. */
class WorkspaceEditAndCommandSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val root: Path    = Files.createTempDirectory("workspace-edit-command")
  private val isWindowsHost = System.getProperty("os.name").startsWith("Windows")
  private val workspace     = new WorkspaceAgentInterfaceImpl(root.toString, isWindowsHost)

  override def afterAll(): Unit =
    Using.resource(Files.walk(root))(
      _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    )

  private def write(name: String, text: String): Unit =
    Files.write(root.resolve(name), text.getBytes(StandardCharsets.UTF_8)): Unit

  private def read(name: String): String = new String(Files.readAllBytes(root.resolve(name)), StandardCharsets.UTF_8)

  private def refusal(body: => Any): WorkspaceAgentException = intercept[WorkspaceAgentException](body)

  "WorkspaceAgentInterfaceImpl.LineLayout" should "detect a file's line ending and final newline" in {
    WorkspaceAgentInterfaceImpl.LineLayout
      .of("a\r\nb\r\n") shouldBe WorkspaceAgentInterfaceImpl.LineLayout("\r\n", true)
    WorkspaceAgentInterfaceImpl.LineLayout.of("a\nb") shouldBe WorkspaceAgentInterfaceImpl.LineLayout("\n", false)
    WorkspaceAgentInterfaceImpl.LineLayout.of("a\rb\r") shouldBe WorkspaceAgentInterfaceImpl.LineLayout("\r", true)
  }

  "WorkspaceAgentInterfaceImpl.linesOf" should "keep blank lines and read a final newline as ending the last line" in {
    WorkspaceAgentInterfaceImpl.linesOf("a\n\n") shouldBe List("a", "")
    WorkspaceAgentInterfaceImpl.linesOf("\n") shouldBe List("")
    WorkspaceAgentInterfaceImpl.linesOf("a\r\nb") shouldBe List("a", "b")
  }

  "modifyFile" should "leave a file untouched when no operation changes it" in {
    write("same.txt", "x\r\ny")
    workspace.modifyFile("same.txt", Nil).success shouldBe true
    read("same.txt") shouldBe "x\r\ny"
  }

  it should "replace a range with a blank line rather than delete it" in {
    write("blank.txt", "1\n2\n3\n")
    workspace.modifyFile("blank.txt", List(ReplaceOperation(startLine = 2, endLine = 2, newContent = "\n")))
    read("blank.txt") shouldBe "1\n\n3\n"
  }

  it should "refuse a reversed or out-of-range line range instead of clamping it" in {
    write("range.txt", "1\n2\n3\n")
    refusal(
      workspace.modifyFile("range.txt", List(ReplaceOperation(startLine = 3, endLine = 2, newContent = "x")))
    ).code shouldBe
      "INVALID_ARGUMENT"
    refusal(workspace.modifyFile("range.txt", List(DeleteOperation(startLine = 3, endLine = 2)))).code shouldBe
      "INVALID_ARGUMENT"
    refusal(workspace.modifyFile("range.txt", List(DeleteOperation(startLine = 2, endLine = 9)))).code shouldBe
      "INVALID_ARGUMENT"
    read("range.txt") shouldBe "1\n2\n3\n"
  }

  "readFile" should "give an empty page past the end, and say when a page is not the whole file" in {
    write("pages.txt", "1\n2\n3")
    val past = workspace.readFile("pages.txt", startLine = Some(9))
    past.content shouldBe ""
    past.returnedLines shouldBe 0
    workspace.readFile("pages.txt", startLine = Some(2), endLine = Some(2)).isTruncated shouldBe true
    workspace.readFile("pages.txt").isTruncated shouldBe false
    refusal(workspace.readFile("pages.txt", startLine = Some(3), endLine = Some(2))).code shouldBe "INVALID_ARGUMENT"
  }

  "searchFiles" should "report a match once when the paths overlap" in {
    write("once.txt", "needle")
    workspace.searchFiles(List(".", "once.txt"), "needle", "literal").matches.count(_.path == "once.txt") shouldBe 1
  }

  "executeCommand" should "refuse a timeout that is not positive" in {
    refusal(workspace.executeCommand("echo hi", timeout = Some(Duration.Zero))).code shouldBe "INVALID_ARGUMENT"
  }

  it should "read a newline as whitespace and an empty quoted argument as an argument" in {
    assume(!isWindowsHost, "echo is a cmd built-in on Windows")
    workspace.executeCommand("echo a\n").stdout shouldBe "a\n"
    workspace.executeCommand("echo \"\" b").stdout shouldBe " b\n"
  }

  "A command's environment" should "inherit only the variables a program needs, never the runner's secrets (#3064)" in {
    WorkspaceAgentInterfaceImpl.inheritsVariable("PATH") shouldBe true
    WorkspaceAgentInterfaceImpl.inheritsVariable("LC_ALL") shouldBe true
    WorkspaceAgentInterfaceImpl.inheritsVariable("SystemRoot") shouldBe true
    WorkspaceAgentInterfaceImpl.inheritsVariable("OPENAI_API_KEY") shouldBe false
    WorkspaceAgentInterfaceImpl.inheritsVariable(RunnerHandshake.TokenEnvVar) shouldBe false
  }

  "WorkspaceSandboxConfig.validate" should "hold a JSON config's allowedCommands to the extra-command checks (#3064)" in {
    val base = WorkspaceSandboxConfig.Permissive
    WorkspaceSandboxConfig.validate(base) shouldBe Right(())
    WorkspaceSandboxConfig.validate(base.copy(allowedCommands = base.allowedCommands + "sh")).isLeft shouldBe true
    WorkspaceSandboxConfig.validate(base.copy(allowedCommands = base.allowedCommands + "/usr/bin/sbt")).isLeft shouldBe
      true
    WorkspaceSandboxConfig.validate(base.copy(allowedCommands = base.allowedCommands + "sbt")) shouldBe Right(())
  }
}
