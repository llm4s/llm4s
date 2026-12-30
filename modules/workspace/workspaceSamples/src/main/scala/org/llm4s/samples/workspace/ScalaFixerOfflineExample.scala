package org.llm4s.samples.workspace

import org.llm4s.agent.AgentResult
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, ToolCall, ToolCallId, ToolMessage, UserMessage }
import org.llm4s.samples.workspace.ScalaFixer.{ ProposedEdit, Review }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result

import java.nio.file.{ Files, Path }
import scala.io.StdIn

/**
 * A coding agent fixes a small Scala project that does not compile, asking you before each edit.
 *
 * The project has a compile error and, behind it, a failing test. The agent ([[ScalaFixer]]) compiles it, reads the
 * error, proposes a fix, and does the same with the test. Answer `y` to apply an edit; any other answer rejects it. The
 * model is scripted, so it needs no API key; the compiler and the tests are real ([[InProcessScalaCli]]).
 *
 * @run sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ScalaFixerOfflineExample"
 */
object ScalaFixerOfflineExample {

  val Task: String = "This project does not compile. Fix it, and make its tests pass."

  val SourcePath: String = "/src/Cart.scala"
  val TestPath: String   = "/test/Cart.test.scala"

  val BrokenSource: String =
    """final case class Item(name: String, priceInCents: Int, quantity: Int)
      |
      |object Cart:
      |  def total(items: List[Item]): Int =
      |    items.map(item => item.price * item.quantity).sum
      |
      |  def discounted(totalInCents: Int, percent: Int): Int =
      |    totalInCents - percent
      |""".stripMargin

  /** The project, by path. It is an ordinary Scala CLI project: `scala-cli test .` runs it too. */
  val project: Map[String, String] = Map(
    "/project.scala" ->
      """//> using scala 3.7.1
        |//> using test.dep org.scalameta::munit::1.0.0
        |""".stripMargin,
    SourcePath -> BrokenSource,
    TestPath ->
      """class CartSuite extends munit.FunSuite:
        |  test("total multiplies each price by its quantity"):
        |    assertEquals(Cart.total(List(Item("pen", 150, 2), Item("book", 1200, 1))), 1500)
        |
        |  test("discounted takes a percentage off"):
        |    assertEquals(Cart.discounted(2000, 10), 1800)
        |""".stripMargin
  )

  /** Writes [[project]] to a new directory `project` under `dir`. */
  def writeProject(dir: Path): Path = {
    val root = Files.createDirectories(dir.resolve("project")).toRealPath()
    project.foreach { (path, text) =>
      val file = root.resolve(path.stripPrefix("/"))
      Files.createDirectories(file.getParent)
      Files.writeString(file, text)
    }
    root
  }

  /** Runs the agent on `model` over the project in `root`. */
  def fix(model: ScriptedLLMClient, root: Path)(review: ProposedEdit => Review): Result[AgentResult] =
    ScalaFixer.agent(model, new InProcessScalaCli(root)).flatMap(agent => ScalaFixer.run(agent, Task)(review))

  /**
   * The scripted model. It acts on what the last tool call returned, so it goes on only when the compiler and the tests
   * said what a real model would have to read.
   */
  def model(): ScriptedLLMClient = ScriptedLLMClient.respondingTo(Function.unlift(reply))

  private def reply(conversation: Conversation): Option[Reply] =
    conversation.messages.lastOption.collect {
      case _: UserMessage => execute("compile", ScalaFixer.Compile)
      case t: ToolMessage =>
        (t.toolCallId.asString, t.content) match {
          case (_, seen) if seen.contains("Rejected") =>
            Reply.text("You rejected the edit, so the project is not fixed.")
          case ("compile", seen) if seen.contains("value price is not a member of Item") =>
            Reply.toolCalls(call("read", "read_file", "path" -> SourcePath))
          case ("read", seen) if seen.contains("priceInCents: Int") =>
            edit("fix-total", "item.price * item.quantity", "item.priceInCents * item.quantity")
          case ("fix-total", _)                           => execute("compile-again", ScalaFixer.Compile)
          case ("compile-again", seen) if succeeded(seen) => execute("test", ScalaFixer.Test)
          case ("test", seen) if seen.contains("FAILED discounted") =>
            edit("fix-discount", "totalInCents - percent", "totalInCents - totalInCents * percent / 100")
          case ("fix-discount", _)                     => execute("test-again", ScalaFixer.Test)
          case ("test-again", seen) if succeeded(seen) => Reply.text("Fixed: the project compiles and its tests pass.")
          case (step, seen) => Reply.text(s"I did not expect this from '$step', so I stopped: $seen")
        }
    }

  private def succeeded(output: String): Boolean = output.contains("exit code: 0")

  private def call(id: String, name: String, args: (String, ujson.Value)*): ToolCall =
    ToolCall(ToolCallId(id), name, ujson.Obj.from(args))

  private def execute(id: String, command: String): Reply = Reply.toolCalls(call(id, "execute", "command" -> command))

  private def edit(id: String, before: String, after: String): Reply =
    Reply.toolCalls(call(id, "edit_file", "path" -> SourcePath, "old_string" -> before, "new_string" -> after))

  /**
   * `text` from the model as the reviewer may safely be shown it. A terminal obeys control characters, so an edit could
   * erase one of its own lines from the screen before it is approved: escape is shown as `\\^[`, and the others, and
   * the invisible characters that reorder text, in the same way or by their code. A tab stays a tab.
   */
  private def visible(text: String): String =
    text
      .codePoints()
      .toArray
      .map {
        case '\t'                                     => "\t"
        case c if c < 0x20 || c == 0x7f               => s"\\^${(c ^ 0x40).toChar}"
        case c if Hidden(Character.getType(c).toByte) => f"\\u{$c%x}"
        case c                                        => Character.toString(c)
      }
      .mkString

  private val Hidden: Set[Byte] =
    Set(Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR)

  /** What the reviewer is shown about `edit`: all it would do to the file, with nothing hidden. */
  private[workspace] def describe(edit: ProposedEdit): String = {
    val what =
      if (edit.before.isEmpty) "write the whole of"
      else if (edit.everywhere) "change every occurrence in"
      else "change"
    val removed = edit.before.toVector.flatMap(_.linesIterator).map(line => s"  - ${visible(line)}")
    val added   = edit.after.linesIterator.toVector.map(line => s"  + ${visible(line)}")
    (s"The agent wants to $what ${visible(edit.path)}:" +: (removed ++ added)).mkString("\n")
  }

  /** Asks at the keyboard about `edit`. */
  private[workspace] def ask(edit: ProposedEdit): Review = {
    println(s"\n${describe(edit)}")
    print("Apply it? [y/N] ")
    // no answer (stdin is closed) is no approval
    if (Option(StdIn.readLine()).exists(_.trim.equalsIgnoreCase("y"))) Review.Approve
    else Review.Reject("the reviewer did not approve this edit")
  }

  /** Prints what each tool call of `outcome` returned, the agent's answer, and the source as it is in `root` now. */
  private[workspace] def report(outcome: Result[AgentResult], root: Path): Unit =
    outcome match {
      case Right(result) =>
        result.messages.foreach {
          case a: AssistantMessage => a.toolCalls.foreach(c => println(s"\n> ${c.name} ${c.arguments.render()}"))
          case t: ToolMessage      => println(t.content)
          case _                   => ()
        }
        println(s"\n${result.answer.getOrElse(result.status.toString)}")
        println(s"\n== $SourcePath ==\n${Files.readString(root.resolve(SourcePath.stripPrefix("/")))}")
      case Left(error) => println(s"Failed: ${error.formatted}")
    }

  def main(args: Array[String]): Unit = {
    val root = writeProject(Files.createTempDirectory("llm4s-scala-fixer"))
    println(s"Project: $root\nTask: $Task")
    report(fix(model(), root)(ask), root)
  }
}
