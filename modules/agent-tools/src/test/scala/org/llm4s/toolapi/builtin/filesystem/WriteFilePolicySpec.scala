package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi.{ SafeParameterExtractor, ToolHandlerError }
import org.llm4s.toolapi.builtin.BuiltinTools
import org.scalatest.{ BeforeAndAfterEach, EitherValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path, Paths }
import scala.jdk.CollectionConverters._
import scala.util.{ Try, Using }

/**
 * #3055: `write_file` has a blocklist and refuses `.git`; #3056: it creates directories only below an existing
 * allowed directory, removes them when the write fails, and refuses a target that is not a regular file.
 */
class WriteFilePolicySpec extends AnyFlatSpec with Matchers with EitherValues with BeforeAndAfterEach {

  private var dir: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit = {
    super.beforeEach()
    dir = Files.createTempDirectory("llm4s-write-policy-").toRealPath()
  }

  override def afterEach(): Unit = {
    Using.resource(Files.walk(dir))(_.iterator().asScala.toList.reverse.foreach(p => Files.deleteIfExists(p)))
    super.afterEach()
  }

  private val isWindows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")

  /** Whether the default entry `entry` holds `writable`, both compared by real path. */
  private def holds(entry: String, writable: Path): Boolean =
    (for {
      e <- Try(Paths.get(entry)).toOption.flatMap(e => PathPolicy.realPath(e).toOption)
      w <- PathPolicy.realPath(writable).toOption
    } yield w.startsWith(e)).getOrElse(false)

  private val defaults = FileConfig.DefaultBlockedPaths

  private def write(config: WriteConfig, path: Path, content: String = "x"): Either[ToolHandlerError, WriteFileResult] =
    WriteFileTool
      .createSafe(config)
      .fold(
        e => fail(e.formatted),
        _.handler(SafeParameterExtractor(ujson.Obj("path" -> path.toString, "content" -> content)))
      )

  private def allowing(paths: Path*): WriteConfig = WriteConfig(allowedPaths = paths.map(_.toString))

  "write_file" should "refuse a path under a blocked path inside the allowed area (#3055)" in {
    val keys   = Files.createDirectory(dir.resolve("keys"))
    val config = allowing(dir).copy(blockedPaths = Seq(keys.toString))

    write(config, keys.resolve("authorized_keys")).left.value.message should include("Access denied")
    Files.exists(keys.resolve("authorized_keys")) shouldBe false
    write(config, dir.resolve("ok.txt")).isRight shouldBe true
  }

  it should "refuse a write into a repository's .git directory by default (#3055)" in {
    val hooks = Files.createDirectories(dir.resolve("repo/.git/hooks"))

    write(allowing(dir), hooks.resolve("pre-commit"), "#!/bin/sh").left.value.message should include("Access denied")
    write(allowing(dir), dir.resolve("repo/.git")).left.value.message should include("Access denied")
    Files.exists(hooks.resolve("pre-commit")) shouldBe false
    // a file merely named like it is not refused
    write(allowing(dir), dir.resolve("repo/.gitignore"), "target/").isRight shouldBe true
  }

  it should "write into .git when blockedNames is emptied (#3055)" in {
    val git = Files.createDirectories(dir.resolve("repo/.git"))
    write(allowing(dir).copy(blockedNames = Seq.empty), git.resolve("notes")).isRight shouldBe true
  }

  it should "block the credential locations under the home directory by default (#3055)" in {
    val home = Paths.get(System.getProperty("user.home"))
    WriteConfig.DefaultBlockedPaths should contain(home.resolve(".ssh").toString)
    WriteConfig(allowedPaths = Seq(home.toString)).isPathAllowed(home.resolve(".ssh/authorized_keys")) shouldBe false
  }

  it should "not block the JVM's temporary directory by default (#3055)" in {
    WriteConfig(allowedPaths = Seq(dir.toString)).isPathAllowed(dir.resolve("out.txt")) shouldBe true
  }

  it should "keep the constructor shape it had before blockedPaths (#3055)" in {
    val old = WriteConfig(Seq(dir.toString), 1024L, true, false, false)
    old.blockedPaths shouldBe WriteConfig.DefaultBlockedPaths
    old.blockedNames shouldBe Seq(".git")
  }

  it should "default the development bundle's writes to a private directory, not /tmp (#3055)" in {
    val scratch = Paths.get(BuiltinTools.DevelopmentScratchDirectory.getOrElse(fail("no scratch directory")))
    Files.isDirectory(scratch) shouldBe true
    scratch.toRealPath() should not be Paths.get("/tmp").toAbsolutePath
    if (!isWindows)
      Files.getPosixFilePermissions(scratch).asScala.map(_.toString) shouldBe Set(
        "OWNER_READ",
        "OWNER_WRITE",
        "OWNER_EXECUTE"
      )
  }

  it should "create missing parent directories inside the allowed directory (#3056)" in {
    write(allowing(dir), dir.resolve("a/b/c.txt")).isRight shouldBe true
    Files.readString(dir.resolve("a/b/c.txt")) shouldBe "x"
  }

  it should "not create an allowed directory that does not exist, nor its ancestors (#3056)" in {
    val missingRoot = dir.resolve("outer/allowed")

    write(allowing(missingRoot), missingRoot.resolve("x.txt")).left.value.message should include("does not exist")
    Files.exists(dir.resolve("outer")) shouldBe false
  }

  it should "not create a file at a missing allowed path itself (#3056)" in {
    val missingRoot = dir.resolve("allowed")

    write(allowing(missingRoot), missingRoot).isLeft shouldBe true
    Files.exists(missingRoot) shouldBe false
  }

  it should "still write an allowed path that is an existing file (#3056)" in {
    val single = Files.writeString(dir.resolve("single.txt"), "old")
    write(allowing(single).copy(allowOverwrite = true), single, "new").isRight shouldBe true
    Files.readString(single) shouldBe "new"
  }

  it should "remove the directories it created when the file cannot be created (#3056)" in {
    assume(!isWindows, "POSIX file names")
    // the new directories are made, then the write fails: a name longer than the file system allows
    val tooLong = "n" * 300
    write(allowing(dir), dir.resolve("made/deeper").resolve(tooLong)).isLeft shouldBe true
    Files.exists(dir.resolve("made")) shouldBe false
  }

  it should "refuse a directory or a FIFO as the target (#3056)" in {
    val sub = Files.createDirectory(dir.resolve("sub"))
    write(allowing(dir).copy(allowOverwrite = true), sub).left.value.message should include("Not a regular file")

    assume(!isWindows, "mkfifo")
    val fifo = dir.resolve("pipe")
    assume(Try(new ProcessBuilder("mkfifo", fifo.toString).start().waitFor()).toOption.contains(0), "mkfifo")
    val appended = WriteFileTool
      .createSafe(allowing(dir))
      .fold(
        e => fail(e.formatted),
        _.handler(
          SafeParameterExtractor(ujson.Obj("path" -> fifo.toString, "content" -> "x", "append" -> true))
        )
      )
    appended.left.value.message should include("Not a regular file")
  }

  it should "name the exception when a write fails (#3056)" in {
    assume(!isWindows, "POSIX file names")
    val tooLong = "n" * 300
    write(allowing(dir), dir.resolve(tooLong)).left.value.message should include("Exception")
  }

  "WriteConfig.blockedPathsKeeping" should "return the read blocklist unchanged when nothing must stay writable" in {
    WriteConfig.blockedPathsKeeping(Seq.empty) shouldBe defaults
  }

  it should "drop a default entry that holds a writable directory and keep the rest in order" in {
    val entry = defaults.find(e => Try(Files.isDirectory(Paths.get(e))).getOrElse(false))
    assume(entry.isDefined, "no default blocked entry exists as a directory here")
    val target = Paths.get(entry.get)

    val kept = WriteConfig.blockedPathsKeeping(Seq(target))
    kept should not contain entry.get
    defaults.filterNot(holds(_, target)).foreach(e => kept should contain(e))
    kept shouldBe defaults.filter(kept.contains)
  }

  it should "drop the entries that hold any of several writable directories" in {
    val entries = defaults.filter(e => Try(Files.isDirectory(Paths.get(e))).getOrElse(false)).take(2)
    assume(entries.size == 2, "fewer than two default blocked entries exist as directories here")
    val dirs = entries.map(Paths.get(_))

    val kept = WriteConfig.blockedPathsKeeping(dirs)
    entries.foreach(e => kept should not contain e)
    kept shouldBe defaults.filterNot(e => dirs.exists(holds(e, _)))
  }

  it should "leave the list unchanged for a directory no default entry holds" in {
    // the temporary directory is under /var on macOS; the working directory is the fallback there
    val free = Seq(dir, Paths.get(System.getProperty("user.dir"))).find(d => !defaults.exists(holds(_, d)))
    assume(free.isDefined, "a default entry holds both the temporary and the working directory here")
    WriteConfig.blockedPathsKeeping(free.toSeq) shouldBe defaults
  }

  it should "drop the entry that holds a writable directory not created yet" in {
    val entry = defaults.find(e => Try(Files.isDirectory(Paths.get(e))).getOrElse(false))
    assume(entry.isDefined, "no default blocked entry exists as a directory here")
    val target = Paths.get(entry.get).resolve("llm4s-not-created")
    Files.exists(target) shouldBe false

    WriteConfig.blockedPathsKeeping(Seq(target)) should not contain entry.get
  }

  "WriteConfig.DefaultBlockedPaths" should "be the read blocklist kept writable for java.io.tmpdir" in {
    WriteConfig.DefaultBlockedPaths shouldBe
      WriteConfig.blockedPathsKeeping(Seq(Paths.get(System.getProperty("java.io.tmpdir"))))
  }
}
