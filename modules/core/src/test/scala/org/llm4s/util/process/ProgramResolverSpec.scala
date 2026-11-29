package org.llm4s.util.process

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.file.{ Files, Path }
import scala.util.Try

/** The program lookup shared by the shell tool and the workspace runner (#1790, #3059). */
class ProgramResolverSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def dir(): Path = Files.createTempDirectory("llm4s-resolver-").toRealPath()

  /** An executable `name` in `in` (on POSIX the executable bit; a simulated Windows search needs none). */
  private def program(in: Path, name: String): Path = {
    val file = Files.writeString(in.resolve(name), "#!/bin/sh\n")
    Try(file.toFile.setExecutable(true))
    file
  }

  private def search(path: Seq[Path], windows: Boolean = false, cwd: Option[Path] = None, system: Seq[Path] = Nil) =
    ProgramSearch(windows, system, Some(path.mkString(File.pathSeparator)), cwd, None)

  "ProgramResolver" should "find a program in an absolute PATH entry and return its absolute path" in {
    val bin = dir()
    val git = program(bin, "git")
    ProgramResolver.resolve("git", search(Seq(bin)), Nil).value shouldBe git
  }

  it should "skip a PATH entry inside an untrusted root, and say where the program was found" in {
    val work    = dir()
    val trusted = dir()
    program(work, "git")
    val refused = ProgramResolver.resolve("git", search(Seq(work)), Seq(work)).left.value
    refused.code shouldBe ProgramResolver.ExecutableNotAllowed
    val real = program(trusted, "git")
    ProgramResolver.resolve("git", search(Seq(work, trusted)), Seq(work)).value shouldBe real
  }

  it should "never look in the JVM's working directory or a relative PATH entry" in {
    val cwd = dir()
    program(cwd, "tool")
    val s = ProgramSearch(windows = false, Nil, Some(s".${File.pathSeparator}"), Some(cwd), None)
    ProgramResolver.resolve("tool", s, Seq(cwd)).isLeft shouldBe true
  }

  it should "look for .exe then .com on Windows, system directories first" in {
    val system = dir()
    val path   = dir()
    program(path, "where.exe")
    val sys = program(system, "where.exe")
    ProgramResolver.resolve("where", search(Seq(path), windows = true, system = Seq(system)), Nil).value shouldBe sys
    val com = program(path, "only.com")
    ProgramResolver.resolve("only", search(Seq(path), windows = true), Nil).value shouldBe com
  }

  it should "run exactly the suffix it was given on Windows, never another file beside it" in {
    val path = dir()
    program(path, "tool.exe")
    val search = ProgramSearch(windows = true, Nil, Some(path.toString), None, None)
    ProgramResolver.resolve("tool.com", search, Nil).isLeft shouldBe true
    val com = program(path, "tool.com")
    ProgramResolver.resolve("tool.com", search, Nil).value shouldBe com
    ProgramResolver.resolve("tool", search, Nil).value shouldBe path.resolve("tool.exe")
  }

  it should "report a program found nowhere as not found" in {
    ProgramResolver.resolve("no-such-program", search(Seq(dir())), Nil).left.value.code shouldBe
      ProgramResolver.ExecutableNotFound
  }

  "ProgramResolver.childPath" should "keep only trusted absolute entries, falling back to the system's" in {
    assume(!System.getProperty("os.name", "").startsWith("Windows"), "the POSIX fallback is not absolute on Windows")
    val work = dir()
    val bin  = dir()
    val s = ProgramSearch(
      false,
      Nil,
      Some(Seq("", ".", work.toString, bin.toString).mkString(File.pathSeparator)),
      None,
      None
    )
    ProgramResolver.childPath(s, Seq(work)) shouldBe Some(bin.toString)
    val none = ProgramSearch(false, Nil, Some(Seq(".", work.toString).mkString(File.pathSeparator)), None, None)
    ProgramResolver.childPath(none, Seq(work)) shouldBe Some(
      ProgramResolver.PosixFallbackPath.mkString(File.pathSeparator)
    )
  }
}
