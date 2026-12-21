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

/**
 * #3051: one `searchFiles` or regex `modifyFile` holds the file lock and the command gate, so its time and its
 * response must be bounded: a deadline across all its lines, a clamped `contextLines`, cut lines, a response within
 * `maxOutputSize`, and a replacement that cannot grow past `maxFileSize`.
 */
class WorkspaceSearchBoundsSpec extends AnyFlatSpec with TestTimeLimit with Matchers with BeforeAndAfterAll {

  private val root: Path    = Files.createTempDirectory("workspace-search-bounds")
  private val isWindowsHost = System.getProperty("os.name").startsWith("Windows")

  private def workspace(matchTimeLimit: FiniteDuration = WorkspaceAgentInterfaceImpl.MatchTimeLimit) =
    new WorkspaceAgentInterfaceImpl(root.toString, isWindowsHost, matchTimeLimit = matchTimeLimit)

  private def write(name: String, lines: Seq[String]): Unit =
    Files.write(root.resolve(name), lines.mkString("\n").getBytes(StandardCharsets.UTF_8)): Unit

  private def refusal(body: => Any): WorkspaceAgentException =
    intercept[WorkspaceAgentException](body)

  override def afterAll(): Unit =
    Using.resource(Files.walk(root))(
      _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    )

  "searchFiles" should "refuse the issue's empty-loop pattern at once, rather than search it as a literal (#3060)" in {
    write("empty-loop.txt", Seq("x" * 40, "(){2000000000}b"))
    val started = System.nanoTime()
    refusal(
      workspace().searchFiles(List("empty-loop.txt"), "(){2000000000}b", "regex")
    ).code shouldBe "INVALID_ARGUMENT"
    workspace().searchFiles(List("empty-loop.txt"), "(){2000000000}b", "literal").matches.map(_.line) shouldBe List(2)
    (System.nanoTime() - started).nanos should be < 5.seconds
  }

  it should "refuse a pattern that exhausts the step budget at once, however many lines there are (#3060)" in {
    write("slow.txt", Seq.fill(200)("a" * 40))
    val started = System.nanoTime()
    // the step budget and the time limit bound the same work: whichever trips first, the refusal is a TIMEOUT
    refusal(workspace(300.millis).searchFiles(List("slow.txt"), "(.*a){25}b", "regex")).code shouldBe "TIMEOUT"
    refusal(workspace(1.hour).searchFiles(List("slow.txt"), "(.*a){25}b", "regex")).code shouldBe "TIMEOUT"
    (System.nanoTime() - started).nanos should be < 10.seconds
  }

  it should "clamp contextLines to 0..20, never overflowing" in {
    write("context.txt", (1 to 100).map(i => if (i == 50) "needle" else s"line $i"))
    Seq(Int.MaxValue, 1000000, 21).foreach { n =>
      val m = workspace().searchFiles(List("context.txt"), "needle", "literal", contextLines = Some(n)).matches.head
      withClue(n) {
        m.contextBefore shouldBe (30 until 50).map(i => s"line $i").toList
        m.contextAfter shouldBe (51 to 70).map(i => s"line $i").toList
      }
    }
    val none = workspace().searchFiles(List("context.txt"), "needle", "literal", contextLines = Some(-5)).matches.head
    none.contextBefore shouldBe Nil
    none.contextAfter shouldBe Nil
  }

  it should "cut a long line to a window around its match, and a long context line to its start" in {
    val long = "a" * 4000 + "needle" + "b" * 4000
    write("minified.txt", Seq("c" * 5000, long))
    val m = workspace().searchFiles(List("minified.txt"), "needle", "literal", contextLines = Some(1)).matches.head
    m.matchText.length shouldBe WorkspaceAgentInterfaceImpl.MaxSearchLineChars
    m.matchText should include("needle")
    m.contextBefore shouldBe List("c" * WorkspaceAgentInterfaceImpl.MaxSearchLineChars)
  }

  it should "not cut a long line inside a surrogate pair, at the start or the end of its window" in {
    val max   = WorkspaceAgentInterfaceImpl.MaxSearchLineChars
    val emoji = "\uD83D\uDE00"

    // the pair is chars max - 1 and max, so a cut at max would keep only its first half
    WorkspaceAgentInterfaceImpl.clipLine("a" * (max - 1) + emoji + "tail") shouldBe "a" * (max - 1)

    // the window opens a quarter of the width before `around`: here on the second half of the pair at chars 9 and 10
    val line = "x" * 9 + emoji + "y" * (2 * max)
    WorkspaceAgentInterfaceImpl.clipLine(line, around = 10 + max / 4) shouldBe emoji + "y" * (max - 2)
  }

  it should "keep the response within maxOutputSize, as a truncated result" in {
    // a 200 KB file with a match on every other line: 100 matches, each with up to 40 context lines of 1000
    // characters, about 4 MB of response before the fix
    val wide = "w" * 1000
    write("wide.txt", (0 until 100).flatMap(_ => Seq("needle" + wide.drop(6), wide)))
    val response = workspace().searchFiles(List("wide.txt"), "needle", "literal", contextLines = Some(20))
    val carried = response.matches.iterator.map { m =>
      (m.matchText +: (m.contextBefore ++ m.contextAfter)).iterator.map(_.length.toLong).sum
    }.sum
    response.matches should not be empty
    carried should be <= WorkspaceSandboxConfig.DefaultLimits.maxOutputSize
    response.isTruncated shouldBe true
  }

  "modifyFile's regex replacement" should "stop at its time limit, leaving the file unchanged" in {
    val lines = Seq.fill(200)("a" * 40)
    write("slow-replace.txt", lines)
    val before = Files.readAllBytes(root.resolve("slow-replace.txt"))
    val op     = RegexReplaceOperation(pattern = "(.*a){25}b", replacement = "X", flags = Some("g"))
    refusal(workspace(300.millis).modifyFile("slow-replace.txt", List(op))).code shouldBe "TIMEOUT"
    Files.readAllBytes(root.resolve("slow-replace.txt")) shouldBe before
  }

  it should "stop at its step budget as at its time limit, a TIMEOUT and not an invalid pattern, the file unchanged" in {
    // a time limit no line can reach: only the step budget stops the match, as it can first on a fast machine
    write("budget-replace.txt", Seq.fill(5)("a" * 40))
    val before = Files.readAllBytes(root.resolve("budget-replace.txt"))
    val op     = RegexReplaceOperation(pattern = "(.*a){25}b", replacement = "X", flags = Some("g"))
    refusal(workspace(1.hour).modifyFile("budget-replace.txt", List(op))).code shouldBe "TIMEOUT"
    Files.readAllBytes(root.resolve("budget-replace.txt")) shouldBe before
  }

  "modifyFile" should "refuse inserts of one large shared line past maxFileSize before it renders them (#3060)" in {
    write("many-inserts.txt", Seq("start"))
    val before  = Files.readAllBytes(root.resolve("many-inserts.txt"))
    val shared  = "x" * 600000 // one string, shared by every insert: 2,000 of them would render 1.2 GB
    val ops     = List.fill(2000)(InsertOperation(afterLine = 1, newContent = shared))
    val started = System.nanoTime()
    refusal(workspace().modifyFile("many-inserts.txt", ops)).code shouldBe "SIZE_LIMIT_EXCEEDED"
    (System.nanoTime() - started).nanos should be < 10.seconds
    Files.readAllBytes(root.resolve("many-inserts.txt")) shouldBe before
  }

  "LineLayout.renderedSizeUpTo" should "be the rendered UTF-8 size, or None once past the limit" in {
    val lines = List("a", "é", "日本", "\uD83D\uDE00", "\uD800lone", "")
    for (
      layout <- Seq(
        WorkspaceAgentInterfaceImpl.LineLayout("\n", true),
        WorkspaceAgentInterfaceImpl.LineLayout("\r\n", false),
        WorkspaceAgentInterfaceImpl.LineLayout("\r", true)
      )
    ) {
      val size = layout.render(lines).getBytes(StandardCharsets.UTF_8).length.toLong
      layout.renderedSizeUpTo(lines, size) shouldBe Some(size)
      layout.renderedSizeUpTo(lines, size - 1) shouldBe None
    }
    WorkspaceAgentInterfaceImpl.LineLayout("\n", true).renderedSizeUpTo(Nil, 0) shouldBe Some(0L)
  }

  it should "refuse a replacement that would grow the file past maxFileSize, leaving it unchanged" in {
    write("grow.txt", Seq("a" * 2000))
    val before = Files.readAllBytes(root.resolve("grow.txt"))
    // an empty match at each of 2001 positions, each replaced by 1000 characters: 2 MB, over the 1 MB limit
    val regex = RegexReplaceOperation(pattern = "x*", replacement = "R" * 1000, flags = Some("g"))
    refusal(workspace().modifyFile("grow.txt", List(regex))).code shouldBe "SIZE_LIMIT_EXCEEDED"
    Files.readAllBytes(root.resolve("grow.txt")) shouldBe before
    // a refused pattern is no longer replaced as text: it is refused, and the file is left as it was (#3060)
    WorkspaceRegexSafetyManager.safeCompile("(){1000}").isLeft shouldBe true
    write("grow-literal.txt", Seq("(){1000}" * 200))
    val literalBefore = Files.readAllBytes(root.resolve("grow-literal.txt"))
    val literal       = RegexReplaceOperation(pattern = "(){1000}", replacement = "R" * 6000, flags = Some("g"))
    refusal(workspace().modifyFile("grow-literal.txt", List(literal))).code shouldBe "INVALID_ARGUMENT"
    Files.readAllBytes(root.resolve("grow-literal.txt")) shouldBe literalBefore
  }
}
