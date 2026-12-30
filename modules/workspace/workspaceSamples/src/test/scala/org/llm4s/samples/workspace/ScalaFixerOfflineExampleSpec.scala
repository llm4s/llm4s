package org.llm4s.samples.workspace

import org.llm4s.agent.AgentResult
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId, ToolMessage }
import org.llm4s.samples.workspace.ScalaFixer.{ ProposedEdit, Review }
import org.llm4s.samples.workspace.ScalaFixerOfflineExample._
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters._
import scala.util.Using

/** The Scala-fixing agent (#4524) on a scripted model, with the real compiler and the project's real tests. */
class ScalaFixerOfflineExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** A fresh copy of the example's project, and the edits a reviewer was asked about. */
  final private class World {
    val root: Path = writeProject(Files.createTempDirectory("llm4s-scala-fixer-spec"))
    var asked      = Vector.empty[ProposedEdit]

    def file(path: String): String = Files.readString(root.resolve(path.stripPrefix("/")))
    def files: Map[String, String] = project.map((path, _) => path -> file(path))

    def fixed(model: ScriptedLLMClient)(review: ProposedEdit => Review): AgentResult =
      fix(model, root) { edit =>
        asked :+= edit
        review(edit)
      }.value
  }

  private def seen(result: AgentResult): Map[String, String] =
    result.messages.collect { case t: ToolMessage => t.toolCallId.asString -> t.content }.toMap

  "The Scala fixer" should "fix a compile error and then a failing test, with each edit approved" in {
    val world  = new World
    val result = world.fixed(model())(_ => Review.Approve)
    val output = seen(result)

    result.answer shouldBe Some("Fixed: the project compiles and its tests pass.")
    output("compile") should (include("exit code: 1").and(include("value price is not a member of Item")))
    output("compile") should include("/src/Cart.scala")
    output("compile-again") should include("exit code: 0")
    output("test") should (include("exit code: 1").and(include("2 tests, 1 failed")))
    output("test-again") should (include("exit code: 0").and(include("2 tests, 0 failed")))

    world.asked.map(e => e.path -> e.before) shouldBe Vector(
      SourcePath -> Some("item.price * item.quantity"),
      SourcePath -> Some("totalInCents - percent")
    )
    world.files shouldBe project.updated(
      SourcePath,
      BrokenSource
        .replace("item.price *", "item.priceInCents *")
        .replace("totalInCents - percent", "totalInCents - totalInCents * percent / 100")
    )
  }

  it should "change no file until the reviewer has answered" in {
    val world  = new World
    var before = Vector.empty[String]
    world.fixed(model()) { _ =>
      before :+= world.file(SourcePath)
      Review.Approve
    }
    before shouldBe Vector(BrokenSource, BrokenSource.replace("item.price *", "item.priceInCents *"))
  }

  it should "leave the project as it was when the edit is rejected, and tell the model why" in {
    val world  = new World
    val result = world.fixed(model())(_ => Review.Reject("use another name"))

    result.answer shouldBe Some("You rejected the edit, so the project is not fixed.")
    seen(result)("fix-total") should include("use another name")
    world.asked should have size 1
    world.files shouldBe project
  }

  it should "tell the reviewer when an edit replaces every occurrence, or writes the whole file" in {
    val world = new World
    val everywhere =
      ujson.Obj("path" -> SourcePath, "old_string" -> "Int", "new_string" -> "Long", "replace_all" -> true)
    val model = ScriptedLLMClient.sequence(
      Reply.toolCalls(ToolCall(ToolCallId("everywhere"), "edit_file", everywhere)),
      Reply.toolCalls(ToolCall(ToolCallId("whole"), "write_file", ujson.Obj("path" -> SourcePath, "content" -> "new"))),
      Reply.text("done")
    )
    world.fixed(model)(_ => Review.Reject("no"))

    world.asked shouldBe Vector(
      ProposedEdit(SourcePath, Some("Int"), "Long", everywhere = true),
      ProposedEdit(SourcePath, None, "new")
    )
    world.asked.map(describe(_).linesIterator.next()) shouldBe Vector(
      s"The agent wants to change every occurrence in $SourcePath:",
      s"The agent wants to write the whole of $SourcePath:"
    )
    world.files shouldBe project
  }

  it should "show the reviewer control characters, which could hide part of an edit, instead of printing them" in {
    val hiding = "//> using dep evil::evil:1\n\u001b[1A\u001b[2Kval a = 1\n\tval b\u202e = 2\u009b2K\u007f"
    val shown  = describe(ProposedEdit("/src/\u001b[2KCart.scala", Some("old\b"), hiding))

    shown.linesIterator.toVector shouldBe Vector(
      "The agent wants to change /src/\\^[[2KCart.scala:",
      "  - old\\^H",
      "  + //> using dep evil::evil:1",
      "  + \\^[[1A\\^[[2Kval a = 1",
      "  + \tval b\\u{202e} = 2\\u{9b}2K\\^?"
    )
  }

  it should "leave no compiled classes behind" in {
    def left(): Set[String] =
      Using.resource(Files.list(Path.of(System.getProperty("java.io.tmpdir"))))(
        _.iterator().asScala.map(_.getFileName.toString).filter(_.startsWith("llm4s-scala-fixer-classes")).toSet
      )
    val before = left()
    (new World).fixed(model())(_ => Review.Approve)
    left() shouldBe before
  }

  it should "find and search the project's files without asking" in {
    val world = new World
    val model = ScriptedLLMClient.sequence(
      Reply.toolCalls(
        ToolCall(ToolCallId("glob"), "glob", ujson.Obj("pattern" -> "**/*.scala")),
        ToolCall(ToolCallId("grep"), "grep", ujson.Obj("pattern" -> "item\\.price"))
      ),
      Reply.text("done")
    )
    val output = seen(world.fixed(model)(_ => Review.Approve))

    project.keys.foreach(path => output("glob") should include(path))
    output("grep") should (include(SourcePath).and(include("item.price * item.quantity")).and(not.include(TestPath)))
    world.asked shouldBe empty
  }

  it should "refuse to run a command in another directory than the project's" in {
    val elsewhere = ujson.Obj("command" -> ScalaFixer.Compile, "workdir" -> "/src")
    val model = ScriptedLLMClient.sequence(
      Reply.toolCalls(ToolCall(ToolCallId("elsewhere"), "execute", elsewhere)),
      Reply.text("done")
    )
    seen((new World).fixed(model)(_ => Review.Approve))("elsewhere") should include("INVALID_DIRECTORY")
  }

  it should "refuse, without asking, what is outside its rules" in {
    val world = new World
    def write(id: String, path: String) =
      ToolCall(ToolCallId(id), "write_file", ujson.Obj("path" -> path, "content" -> "changed"))
    def execute(id: String, command: String) = ToolCall(ToolCallId(id), "execute", ujson.Obj("command" -> command))

    val outside = world.root.resolveSibling("outside.scala")
    val model = ScriptedLLMClient.sequence(
      Reply.toolCalls(
        write("test", TestPath),
        write("build", "/project.scala"),
        write("escape", "/../outside.scala"),
        write("escape-src", "/src/../../outside.scala"),
        ToolCall(ToolCallId("delete"), "delete", ujson.Obj("path" -> SourcePath)),
        execute("other", "scala-cli run ."),
        execute("chained", s"${ScalaFixer.Test} && rm -rf /")
      ),
      Reply.text("done")
    )
    val output = seen(world.fixed(model)(_ => Review.Approve))

    Vector("test", "build", "delete", "other", "chained").foreach(id => output(id) should include("Denied"))
    output("escape") should include("'..' segment")
    output("escape-src") should include("'..' segment")
    world.asked shouldBe empty
    world.files shouldBe project
    Files.exists(outside) shouldBe false
  }
}
