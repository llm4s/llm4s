package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi.{ SafeParameterExtractor, ToolFunction }
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters._
import scala.util.Using

/**
 * The `list_directory` tool's limits, ordering, counts, sizes and errors (#2236). Symbolic links and path-policy
 * bypasses are covered by #1408 and left out here.
 */
class ListDirectoryToolSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  // The allowed area, and a sibling outside it; both are recreated for every test and removed after it
  private var tempDir: Path    = _
  private var outsideDir: Path = _

  override def beforeEach(): Unit = {
    super.beforeEach()
    tempDir = Files.createTempDirectory("list-directory-tool").toRealPath()
    outsideDir = Files.createTempDirectory("list-directory-outside").toRealPath()
  }

  override def afterEach(): Unit =
    try {
      deleteRecursively(tempDir)
      deleteRecursively(outsideDir)
    } finally super.afterEach()

  private def deleteRecursively(root: Path): Unit =
    if (root != null && Files.exists(root))
      Using.resource(Files.walk(root))(_.iterator().asScala.toList.reverse.foreach(p => Files.deleteIfExists(p)))

  // Blocked paths are emptied so the test does not depend on where the platform puts its temporary directory
  private def tool: ToolFunction[ListDirectoryResult] =
    ListDirectoryTool
      .createSafe(FileConfig(allowedPaths = Some(Seq(tempDir.toString)), blockedPaths = Seq.empty))
      .fold(e => fail(s"Tool creation failed: ${e.formatted}"), identity)

  private def list(params: (String, ujson.Value)*): Either[String, ListDirectoryResult] =
    tool.handler(SafeParameterExtractor(ujson.Obj.from(params))).left.map(_.message)

  private def listOk(params: (String, ujson.Value)*): ListDirectoryResult =
    list(params: _*).fold(err => fail(s"Expected Right but got Left: $err"), identity)

  private def file(name: String, bytes: Int = 0): Path =
    Files.write(tempDir.resolve(name), Array.fill[Byte](bytes)('x'.toByte))

  private def dir(name: String): Path = Files.createDirectory(tempDir.resolve(name))

  "ListDirectoryTool" should "return the entries sorted by name" in {
    file("b.txt")
    file("a.txt")
    dir("c")

    listOk("path" -> tempDir.toString).entries.map(_.name) shouldBe Seq("a.txt", "b.txt", "c")
  }

  it should "truncate to max_entries and say so" in {
    file("a.txt")
    file("b.txt")
    file("c.txt")

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 2)

    result.entries.map(_.name) shouldBe Seq("a.txt", "b.txt")
    result.truncated shouldBe true
  }

  it should "not report truncation when the directory has exactly max_entries entries" in {
    file("a.txt")
    file("b.txt")

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 2)

    result.entries.map(_.name) shouldBe Seq("a.txt", "b.txt")
    result.truncated shouldBe false
  }

  it should "count only the entries it returned" in {
    dir("a-dir")
    file("b.txt")
    file("c.txt")
    dir("d-dir")
    file("e.txt")

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 3)

    result.entries.map(_.name) shouldBe Seq("a-dir", "b.txt", "c.txt")
    result.truncated shouldBe true
    result.totalFiles shouldBe 2
    result.totalDirectories shouldBe 1
  }

  it should "cap max_entries at 100" in {
    (0 until 101).foreach(i => file(f"file-$i%03d.txt"))

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 500)

    result.entries.size shouldBe 100
    result.entries.last.name shouldBe "file-099.txt"
    result.truncated shouldBe true
    result.totalFiles shouldBe 100
  }

  it should "report a file's length in bytes and a directory's size as 0" in {
    file("data.bin", bytes = 1234)
    dir("sub")

    val entries = listOk("path" -> tempDir.toString).entries.map(e => e.name -> e).toMap

    val data = entries("data.bin")
    data.size shouldBe 1234L
    data.isFile shouldBe true
    data.isDirectory shouldBe false
    data.path shouldBe tempDir.resolve("data.bin").toString

    val sub = entries("sub")
    sub.size shouldBe 0L
    sub.isFile shouldBe false
    sub.isDirectory shouldBe true
  }

  it should "refuse a path that does not exist" in {
    val missing = tempDir.resolve("missing")

    list("path" -> missing.toString) shouldBe Left(s"Directory not found: $missing")
  }

  it should "refuse a path that is a regular file" in {
    val regular = file("plain.txt", bytes = 3)

    list("path" -> regular.toString) shouldBe Left(s"Not a directory: $regular")
  }

  it should "refuse a path outside allowedPaths" in {
    Files.write(outsideDir.resolve("secret.txt"), "secret".getBytes)

    val result = list("path" -> outsideDir.toString)

    result.isLeft shouldBe true
    result.left.getOrElse("") should include("Access denied")
  }

  it should "refuse a call without a path" in {
    list("max_entries" -> 10).isLeft shouldBe true
  }

  // #3054
  private def symlink(link: Path, target: Path): Path =
    scala.util.Try(Files.createSymbolicLink(link, target)).getOrElse(cancel("symbolic links are not available"))

  private def toolWith(config: FileConfig): ToolFunction[ListDirectoryResult] =
    ListDirectoryTool.createSafe(config).fold(e => fail(s"Tool creation failed: ${e.formatted}"), identity)

  private def listWith(config: FileConfig, params: (String, ujson.Value)*): ListDirectoryResult =
    toolWith(config)
      .handler(SafeParameterExtractor(ujson.Obj.from(params)))
      .fold(err => fail(s"Expected Right but got Left: ${err.message}"), identity)

  it should "leave out a child the policy blocks, by path or by name (#3054)" in {
    dir(".ssh")
    file(".env", bytes = 5)
    file("visible.txt")
    val config = FileConfig(
      allowedPaths = Some(Seq(tempDir.toString)),
      blockedPaths = Seq(tempDir.resolve(".ssh").toString)
    )

    val result = listWith(config, "path" -> tempDir.toString, "include_hidden" -> true)

    result.entries.map(_.name) shouldBe Seq("visible.txt")
    result.truncated shouldBe false
  }

  it should "fill the page with allowed entries when a blocked one sorts first (#3054)" in {
    dir("a-blocked")
    file("b.txt")
    file("c.txt")
    val config = FileConfig(
      allowedPaths = Some(Seq(tempDir.toString)),
      blockedPaths = Seq(tempDir.resolve("a-blocked").toString)
    )

    val result = listWith(config, "path" -> tempDir.toString, "max_entries" -> 2)

    result.entries.map(_.name) shouldBe Seq("b.txt", "c.txt")
    result.truncated shouldBe false
  }

  it should "keep the first max_entries names whatever order the directory yields them in (#3054)" in {
    scala.util.Random.shuffle((0 until 50).toList).foreach(i => file(f"f-$i%02d"))

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 7)

    result.entries.map(_.name) shouldBe (0 until 7).map(i => f"f-$i%02d")
    result.truncated shouldBe true
  }

  it should "read a max_entries below 1 as 1 (#3054)" in {
    file("a.txt")
    file("b.txt")

    val result = listOk("path" -> tempDir.toString, "max_entries" -> 0)

    result.entries.map(_.name) shouldBe Seq("a.txt")
    result.truncated shouldBe true
  }

  it should "report a followed link as a link (#3056)" in {
    val target = file("target.txt", bytes = 4)
    val link   = symlink(tempDir.resolve("link.txt"), target)
    val config = FileConfig(allowedPaths = Some(Seq(tempDir.toString)), blockedPaths = Seq.empty, followSymlinks = true)

    val entry = listWith(config, "path" -> tempDir.toString).entries.find(_.name == "link.txt").get

    entry.isSymlink shouldBe true
    entry.isFile shouldBe true
    entry.size shouldBe 4L
    link.getFileName.toString shouldBe "link.txt"
  }

  it should "say why a linked directory is refused when links are not followed (#3056)" in {
    val target = dir("real-dir")
    val link   = symlink(tempDir.resolve("linked-dir"), target)

    list("path" -> link.toString).left.getOrElse("") should include("symbolic link")
  }

  // #4563: a glob over entry names, so a model lists only the names it is looking for
  it should "list only the names a pattern matches (#4563)" in {
    file("a.txt")
    file("b.txt")
    file("readme.md")
    dir("c.scala")

    listOk("path" -> tempDir.toString, "pattern" -> "*.txt").entries.map(_.name) shouldBe Seq("a.txt", "b.txt")
  }

  it should "match a brace alternative and a single character in a pattern (#4563)" in {
    file("a.txt")
    file("b.txt")
    file("c.txt")
    dir("a-dir")
    dir("d-dir")

    listOk("path" -> tempDir.toString, "pattern" -> "{a,b}*").entries.map(_.name) shouldBe
      Seq("a-dir", "a.txt", "b.txt")
    listOk("path" -> tempDir.toString, "pattern" -> "?.txt").entries.map(_.name) shouldBe
      Seq("a.txt", "b.txt", "c.txt")
  }

  it should "not report truncation when only a few of many names match (#4563)" in {
    (0 until 150).foreach(i => file(f"file-$i%03d.log"))
    file("report.scala")
    file("widget.scala")
    file("zoo.scala")

    val result = listOk("path" -> tempDir.toString, "pattern" -> "*.scala")

    result.entries.map(_.name) shouldBe Seq("report.scala", "widget.scala", "zoo.scala")
    result.truncated shouldBe false
  }

  it should "cap the matching names at max_entries (#4563)" in {
    file("a.txt")
    file("b.txt")
    file("c.txt")

    val result = listOk("path" -> tempDir.toString, "pattern" -> "*.txt", "max_entries" -> 2)

    result.entries.map(_.name) shouldBe Seq("a.txt", "b.txt")
    result.truncated shouldBe true
  }

  it should "still require include_hidden for a hidden name a pattern matches (#4563)" in {
    file(".hidden.txt")
    file("visible.txt")

    listOk("path" -> tempDir.toString, "pattern" -> "*.txt").entries.map(_.name) shouldBe Seq("visible.txt")
    listOk("path" -> tempDir.toString, "pattern" -> "*.txt", "include_hidden" -> true).entries.map(_.name) shouldBe
      Seq(".hidden.txt", "visible.txt")
  }

  it should "refuse a pattern that is a path, or a malformed glob, as an error and not an exception (#4563)" in {
    file("a.txt")

    list("path" -> tempDir.toString, "pattern" -> "sub/*.txt").left.getOrElse("") should
      include("Invalid pattern 'sub/*.txt'")
    list("path" -> tempDir.toString, "pattern" -> "[a").left.getOrElse("") should
      include("Invalid pattern '[a'")
    list("path" -> tempDir.toString, "pattern" -> 42).isLeft shouldBe true
  }

  it should "list every name when the pattern is absent or null (#4563)" in {
    file("a.txt")
    file("b.md")

    listOk("path" -> tempDir.toString).entries.map(_.name) shouldBe Seq("a.txt", "b.md")
    listOk("path" -> tempDir.toString, "pattern" -> ujson.Null).entries.map(_.name) shouldBe Seq("a.txt", "b.md")
  }
}
