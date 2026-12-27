package org.llm4s.rag.loader

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.jdk.CollectionConverters.*

/**
 * File document ids, `DirectoryLoader`'s extension matching and exclusions, and file names ending in whitespace
 * (#3027). Platform-sensitive (paths, separators, hidden names): listed in `PlatformTests.suites`.
 */
class FileIdsAndExclusionsSpec extends AnyFlatSpec with Matchers {

  private val isWindows = System.getProperty("os.name", "").toLowerCase.contains("win")

  private def withTree(files: String*)(test: Path => Unit): Unit = {
    val root = Files.createTempDirectory("llm4s-ids-")
    try {
      files.foreach { name =>
        val file = root.resolve(name)
        Files.createDirectories(file.getParent)
        Files.writeString(file, s"The contents of $name.")
      }
      test(root)
    } finally
      Files.walk(root).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(p => Files.deleteIfExists(p))
  }

  private def ids(loader: DocumentLoader): List[String] = loader.load().toList.flatMap(_.toOption).map(_.id)

  "A file's document id" should "be its absolute, normalised path however the file was named" in
    withTree("notes/a.md") { root =>
      val expected = root.resolve("notes/a.md").toAbsolutePath.normalize.toString
      ids(FileLoader(root.resolve("notes/./a.md"))) shouldBe List(expected)
      ids(FileLoader(root.resolve("notes/../notes/a.md"))) shouldBe List(expected)
      ids(DirectoryLoader(root.resolve("notes/."))) shouldBe List(expected)
      ids(DirectoryLoader(root.resolve("./notes"))) shouldBe List(expected)
    }

  it should "name the file actually read when `..` follows a symbolic link" in withTree("notes/a.md", "archive/a.md") {
    root =>
      Files.createDirectories(root.resolve("archive/sub")) // first, so Windows makes a directory link
      val linked = scala.util.Try(Files.createSymbolicLink(root.resolve("notes/link"), root.resolve("archive/sub")))
      assume(linked.isSuccess, "symbolic links cannot be created here")
      val viaLink = FileLoader(root.resolve("notes/link/../a.md")).load().toList.flatMap(_.toOption)
      viaLink should have size 1
      val doc = viaLink.head
      // POSIX follows the link before `..`, so this is archive/a.md; Windows collapses `..` first, so notes/a.md
      val expected = if (isWindows) "notes/a.md" else "archive/a.md"
      doc.content.trim shouldBe s"The contents of $expected."
      // the id names the file that was read (compared as real paths: Windows may give a short 8.3 temp path)
      Path.of(doc.id).toRealPath() shouldBe root.resolve(expected).toRealPath()
  }

  it should "be the same in the path metadata" in withTree("a.md") { root =>
    FileLoader(root.resolve("./a.md")).load().toList.flatMap(_.toOption).map(_.metadata("path")) shouldBe
      List(root.resolve("a.md").toAbsolutePath.normalize.toString)
  }

  "DirectoryLoader.withRelativeIds" should "index each file by its /-separated path below the root, after a prefix" in
    withTree("a.md", "chapter/b.md") { root =>
      ids(DirectoryLoader(root).withRelativeIds()) shouldBe List("a.md", "chapter/b.md")
      ids(DirectoryLoader(root.resolve(".")).withRelativeIds("notes/")) shouldBe List(
        "notes/a.md",
        "notes/chapter/b.md"
      )
    }

  "DirectoryLoader's extensions" should "match ignoring case on both sides, with or without a dot" in
    withTree("report.pdf.txt", "UPPER.TXT", "lower.txt", "skip.md") { root =>
      val names = (l: DocumentLoader) => ids(l).map(id => Path.of(id).getFileName.toString)
      names(DirectoryLoader(root).withExtensions(Set("TXT"))) shouldBe List("UPPER.TXT", "lower.txt", "report.pdf.txt")
      names(DirectoryLoader(root).withExtensions(Set(".txt"))) shouldBe List("UPPER.TXT", "lower.txt", "report.pdf.txt")
      names(DirectoryLoader(root, extensions = Set("Md"))) shouldBe List("skip.md")
    }

  "DirectoryLoader" should "skip hidden entries and dependency trees by default" in
    withTree(
      "keep.md",
      ".hidden.md",
      ".git/config.md",
      "node_modules/pkg/readme.md",
      "sub/target/out.md",
      "sub/kept.md"
    )(root => ids(DirectoryLoader(root).withRelativeIds()) shouldBe List("keep.md", "sub/kept.md"))

  it should "read them when asked" in
    withTree("keep.md", ".hidden.md", ".git/config.md", "node_modules/pkg/readme.md") { root =>
      ids(DirectoryLoader(root).withRelativeIds().withHidden(true).withExcludedDirectories(Set.empty)).sorted shouldBe
        List(".git/config.md", ".hidden.md", "keep.md", "node_modules/pkg/readme.md")
      ids(DirectoryLoader(root).withRelativeIds().withExcludedDirectories(Set.empty)) shouldBe
        List("keep.md", "node_modules/pkg/readme.md")
      ids(
        DirectoryLoader(root).withRelativeIds().withExcludedDirectory("node_modules").withHidden(true)
      ).sorted shouldBe
        List(".git/config.md", ".hidden.md", "keep.md")
    }

  it should "always read the root, even one with an excluded or hidden name" in withTree("target/.x/a.md") { root =>
    ids(DirectoryLoader(root.resolve("target/.x")).withRelativeIds()) shouldBe List("a.md")
  }

  it should "read a file whose name ends in whitespace" in {
    assume(!isWindows, "Windows strips a file name's trailing whitespace")
    withTree("spaced.md ") { root =>
      ids(DirectoryLoader(root, extensions = Set("md ")).withRelativeIds()) shouldBe List("spaced.md ")
      FileLoader(root.resolve("spaced.md ")).load().toList.map(_.isSuccess) shouldBe List(true)
    }
  }

  "Document.ensureVersion" should "read lastModified as epoch millis or an HTTP date, and ignore anything else" in {
    Document("a", "text", Map("lastModified" -> "1700000000000")).ensureVersion.version.flatMap(_.timestamp) shouldBe
      Some(1700000000000L)
    Document("a", "text", Map("lastModified" -> "Sun, 06 Nov 1994 08:49:37 GMT")).ensureVersion.version
      .flatMap(_.timestamp) shouldBe Some(784111777000L)
    val odd = Document("a", "text", Map("lastModified" -> "yesterday")).ensureVersion
    odd.version.map(_.timestamp) shouldBe Some(None)
  }
}
