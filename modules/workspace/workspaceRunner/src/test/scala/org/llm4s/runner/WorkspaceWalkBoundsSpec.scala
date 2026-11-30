package org.llm4s.runner

import org.llm4s.shared._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.concurrent.duration._
import scala.util.{ Try, Using }

/**
 * #3411: the directory walks of `searchFiles` and `exploreFiles` hold the file lock and the command gate, so they
 * count toward the request's time limit, and a path named twice (or inside another) is walked once.
 */
class WorkspaceWalkBoundsSpec extends AnyFlatSpec with TestTimeLimit with Matchers with BeforeAndAfterAll {

  private val root: Path    = Files.createTempDirectory("workspace-walk-bounds")
  private val isWindowsHost = System.getProperty("os.name").startsWith("Windows")

  // 2,000 files in 20 directories: a walk of it is quick, 300 walks of it are not
  private lazy val tree: Path = {
    val t = Files.createDirectories(root.resolve("tree"))
    (1 to 20).foreach { d =>
      val dir = Files.createDirectories(t.resolve(s"d$d"))
      (1 to 100).foreach(f => Files.write(dir.resolve(s"f$f.txt"), s"file $f\n".getBytes(StandardCharsets.UTF_8)))
    }
    Files.write(t.resolve("d1/needle.txt"), "a needle here\n".getBytes(StandardCharsets.UTF_8))
    t
  }

  private def workspace(limit: FiniteDuration) =
    new WorkspaceAgentInterfaceImpl(tree.toString, isWindowsHost, matchTimeLimit = limit)

  private def seconds(body: => Any): Double = {
    val started = System.nanoTime()
    body
    (System.nanoTime() - started) / 1e9
  }

  override def afterAll(): Unit =
    Using.resource(Files.walk(root))(
      _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    )

  "searchFiles" should "walk a path named many times once, ending within its time limit (#3411)" in {
    val ws      = workspace(500.millis)
    var outcome = Option.empty[Try[SearchFilesResponse]]
    val took    = seconds { outcome = Some(Try(ws.searchFiles(List.fill(300)("."), "zzz-no-match", "literal"))) }
    withClue(s"$outcome after ${took}s: ") {
      took should be < 5.0
      outcome.get.fold(
        { case e: WorkspaceAgentException => e.code shouldBe "TIMEOUT"; case e => fail(e) },
        r => r.totalMatches shouldBe 0
      )
    }
  }

  it should "search a file once whether it is named outright, inside a named directory, or both (#3411)" in {
    val r = workspace(10.seconds).searchFiles(List(".", "d1", "d1/needle.txt", "./d1", "."), "needle", "literal")
    r.matches.map(_.path) shouldBe List(java.nio.file.Paths.get("d1", "needle.txt").toString)
    r.totalMatches shouldBe 1
  }

  it should "search a file or directory named inside a tree another path's walk excludes" in {
    Files.createDirectories(tree.resolve("vendor/lib"))
    Files.write(tree.resolve("vendor/notes.txt"), "a pin in vendor\n".getBytes(StandardCharsets.UTF_8))
    Files.write(tree.resolve("vendor/lib/x.txt"), "a pin in lib\n".getBytes(StandardCharsets.UTF_8))
    val ws  = workspace(10.seconds)
    val sep = java.io.File.separator
    // the walk of "." skips vendor, but the paths named inside it are searched in their own right
    ws.searchFiles(List(".", "vendor/notes.txt"), "pin in vendor", "literal", excludePatterns = Some(List("vendor")))
      .matches
      .map(_.path) shouldBe List(s"vendor${sep}notes.txt")
    // a directory named inside it is searched as it would be on its own: its walk applies the exclusions to what it
    // lists, as every walk does, whatever other paths are named beside it
    def lib(paths: List[String]) =
      ws.searchFiles(paths, "pin in lib", "literal", excludePatterns = Some(List("vendor"))).matches.map(_.path)
    lib(List(".", "vendor/lib")) shouldBe lib(List("vendor/lib"))
    // and with no exclusion, each is searched once, by the walk of "."
    ws.searchFiles(List(".", "vendor/notes.txt"), "pin in vendor", "literal").totalMatches shouldBe 1
  }

  it should "search a directory link named beneath another path, which that path's walk does not follow" in {
    assume(!isWindowsHost, "symbolic links need privileges on Windows")
    Files.createDirectories(tree.resolve("data"))
    Files.createDirectories(tree.resolve("outer"))
    Files.write(tree.resolve("data/note.txt"), "a mark in data\n".getBytes(StandardCharsets.UTF_8))
    Files.createSymbolicLink(tree.resolve("outer/alias"), java.nio.file.Paths.get("../data"))
    Files.write(tree.resolve("outer/plain.txt"), "a mark in outer\n".getBytes(StandardCharsets.UTF_8))
    Files.createSymbolicLink(tree.resolve("outer/plain-link.txt"), java.nio.file.Paths.get("plain.txt"))
    val ws                                    = workspace(10.seconds)
    def found(paths: List[String], q: String) = ws.searchFiles(paths, q, "literal").matches.map(_.path)
    val alias                                 = java.nio.file.Paths.get("outer", "alias", "note.txt").toString
    found(List("outer/alias"), "mark in data") shouldBe List(alias)
    found(List("outer", "outer/alias"), "mark in data") shouldBe List(alias)
    // a link to a file the walk lists is still covered by it: searched once
    found(List("outer", "outer/plain-link.txt"), "mark in outer").size shouldBe 2 // plain.txt and its link, once each
  }

  it should "still search a nested directory a non-recursive search names, and each named file" in {
    val r = workspace(10.seconds).searchFiles(List(".", "d1"), "needle", "literal", recursive = Some(false))
    r.totalMatches shouldBe 1
  }

  it should "count its walk toward the time limit: a walk past it is refused TIMEOUT, at about the limit (#3411)" in {
    // a limit the walk itself passes: refused while walking, not after the whole tree was listed
    val ws   = workspace(1.nanosecond)
    var code = ""
    val took = seconds {
      code = intercept[WorkspaceAgentException](ws.searchFiles(List("."), "zzz", "literal")).code
    }
    code shouldBe "TIMEOUT"
    took should be < 5.0
  }

  "exploreFiles" should "be bounded by the time limit too, refused TIMEOUT past it (#3411)" in {
    val e = intercept[WorkspaceAgentException](
      workspace(1.nanosecond).exploreFiles(".", recursive = Some(true), maxDepth = Some(100))
    )
    e.code shouldBe "TIMEOUT"
    // and within it, as before
    workspace(10.seconds).exploreFiles(".", recursive = Some(true), maxDepth = Some(1)).files should not be empty
  }
}
