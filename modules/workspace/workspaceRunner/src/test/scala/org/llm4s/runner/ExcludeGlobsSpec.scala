package org.llm4s.runner

import org.llm4s.shared.WorkspaceAgentException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.util.Using

/** #3061: exclusion patterns are globs, add to the defaults, and keep the walk out of excluded directories. */
class ExcludeGlobsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val root: Path = Files.createTempDirectory("exclude-globs")
  override def afterAll(): Unit =
    Using.resource(Files.walk(root))(
      _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    )

  private def excludes(patterns: String*)(path: String): Boolean =
    WorkspaceAgentInterfaceImpl.ExcludeGlobs.of(patterns.toList).excludes(path)

  "ExcludeGlobs" should "read *, ? and braces as globs" in {
    excludes("**/*.{js,ts}")("src/a.ts") shouldBe true
    excludes("**/*.{js,ts}")("a.js") shouldBe true
    excludes("file?.txt")("file1.txt") shouldBe true
    excludes("foo*")("foo") shouldBe true
    excludes("a+b(c)")("a+b(c)") shouldBe true
    excludes("a+b(c)")("aab") shouldBe false
  }

  it should "match a bare name at any depth, and everything beneath it" in {
    excludes("node_modules")("node_modules/x.js") shouldBe true
    excludes("node_modules")("a/node_modules") shouldBe true
    excludes("*.log")("deep/dir/app.log") shouldBe true
    excludes("node_modules")("node_modules_backup/x") shouldBe false
  }

  it should "match a pattern with a slash against the path or a leading part of it" in {
    excludes("target/**")("target/classes/A.class") shouldBe true
    excludes("**/.git/**")(".git/config") shouldBe true
    excludes("src/gen")("src/gen/a.scala") shouldBe true
    excludes("src/gen")("other/src/gen/a.scala") shouldBe false
  }

  it should "refuse a pattern that is not a glob" in {
    an[WorkspaceAgentException] should be thrownBy WorkspaceAgentInterfaceImpl.ExcludeGlobs.of(List("a{b"))
    an[WorkspaceAgentException] should be thrownBy WorkspaceAgentInterfaceImpl.ExcludeGlobs.of(List("[ab"))
  }

  "exploreFiles" should "keep the defaults when a request adds patterns, and not list the start directory" in {
    Files.createDirectories(root.resolve(".git"))
    Files.writeString(root.resolve(".git/config"), "x")
    Files.writeString(root.resolve("a.log"), "x")
    Files.writeString(root.resolve("keep.txt"), "x")
    val ws    = new WorkspaceAgentInterfaceImpl(root.toString, System.getProperty("os.name").startsWith("Windows"))
    val found = ws.exploreFiles(".", recursive = Some(true), excludePatterns = Some(List("*.log"))).files.map(_.path)
    found should contain("keep.txt")
    found should not contain "a.log"
    found.exists(_.startsWith(".git")) shouldBe false
    found should not contain ""
    (the[WorkspaceAgentException] thrownBy ws.exploreFiles(".", maxDepth = Some(-1))).code shouldBe "INVALID_ARGUMENT"
  }
}
