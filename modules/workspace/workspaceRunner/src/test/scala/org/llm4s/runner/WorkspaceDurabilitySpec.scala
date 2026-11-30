package org.llm4s.runner

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * #3414: a committed write is durable, not only atomic: the staged file is forced to storage before it is moved over
 * the target, and the directory after, so a crash after a reported success finds the new content. Platform-sensitive
 * (files, directories, moves): the runner is a whole module of `PlatformTests`, so this runs on Windows too.
 */
class WorkspaceDurabilitySpec extends AnyFlatSpec with Matchers {

  private def read(p: Path): String =
    Try(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)).getOrElse("<none>")

  /** Records each force and what the target held at that moment. */
  final private class Recording(target: => Path) extends WorkspaceAgentInterfaceImpl.Durability {
    val events = new ConcurrentLinkedQueue[String]()
    def forceFile(channel: FileChannel, staged: Path): Unit = {
      channel.force(true)
      events.add(s"file:${staged.getFileName.toString.startsWith(".llm4s-write-")}:target=${read(target)}"): Unit
    }
    // a directory other than the target's is named by its path from the target's parent's parent upwards
    val forced = new ConcurrentLinkedQueue[Path]()
    def forceDirectory(dir: Path): Unit = {
      forced.add(dir)
      events.add(s"dir:${dir == target.getParent}:target=${read(target)}"): Unit
    }
  }

  /** A durability whose directory sync fails, as a real I/O error would. */
  private object FailingSync extends WorkspaceAgentInterfaceImpl.Durability {
    def forceFile(channel: FileChannel, staged: Path): Unit = channel.force(true)
    def forceDirectory(dir: Path): Unit                     = throw new java.io.IOException("Input/output error")
  }

  private def workspace(root: Path, durability: WorkspaceAgentInterfaceImpl.Durability) =
    new WorkspaceAgentInterfaceImpl(
      root.toString,
      System.getProperty("os.name").startsWith("Windows"),
      durability = durability
    )

  "A committed write" should "force the staged file before the move and the directory after it (#3414)" in {
    val root = Files.createTempDirectory("workspace-durable").toRealPath()
    Files.writeString(root.resolve("a.txt"), "old")
    val recording = new Recording(root.resolve("a.txt"))
    workspace(root, recording).writeFile("a.txt", "new")
    read(root.resolve("a.txt")) shouldBe "new"
    recording.events.asScala.toList shouldBe List("file:true:target=old", "dir:true:target=new")
  }

  it should "do so for a new file, and a file in a new directory" in {
    val root      = Files.createTempDirectory("workspace-durable-new").toRealPath()
    val recording = new Recording(root.resolve("sub/b.txt"))
    workspace(root, recording).writeFile("sub/b.txt", "fresh", createDirectories = Some(true))
    recording.events.asScala.toList.take(2) shouldBe List("file:true:target=<none>", "dir:true:target=fresh")
  }

  it should "force the parent of each directory it created, up to the first that existed (#3414)" in {
    val root = Files.createTempDirectory("workspace-durable-dirs").toRealPath()
    Files.createDirectories(root.resolve("have"))
    val recording = new Recording(root.resolve("have/x/y/b.txt"))
    workspace(root, recording).writeFile("have/x/y/b.txt", "deep", createDirectories = Some(true))
    read(root.resolve("have/x/y/b.txt")) shouldBe "deep"
    // the file's own directory with the commit, then x (holding y's entry) and have (holding x's), each once,
    // all after the file landed; never root, whose entries did not change
    recording.forced.asScala.toList.map(root.relativize(_).toString.replace('\\', '/')) shouldBe
      List("have/x/y", "have/x", "have")
    recording.events.asScala.toList.drop(1).forall(_.endsWith("target=deep")) shouldBe true
  }

  it should "be refused WRITE_ERROR, not reported done, when its directory cannot be synced (#3414)" in {
    val root = Files.createTempDirectory("workspace-durable-fail").toRealPath()
    val e    = intercept[org.llm4s.shared.WorkspaceAgentException](workspace(root, FailingSync).writeFile("a.txt", "x"))
    e.code shouldBe "WRITE_ERROR"
    e.error should (include("durable").and(include("Input/output error")))
    // a created directory's parent that cannot be synced is the same failure
    val e2 = intercept[org.llm4s.shared.WorkspaceAgentException](
      workspace(root, FailingSync).writeFile("new/b.txt", "x", createDirectories = Some(true))
    )
    e2.code shouldBe "WRITE_ERROR"
  }

  it should "do so for a line edit, which commits the same way" in {
    val root = Files.createTempDirectory("workspace-durable-edit").toRealPath()
    Files.writeString(root.resolve("c.txt"), "one\ntwo\n")
    val recording = new Recording(root.resolve("c.txt"))
    workspace(root, recording).writeFile("c.txt", "three\n", mode = Some("append"))
    recording.events.asScala.toList.map(_.takeWhile(_ != '=')) shouldBe List("file:true:target", "dir:true:target")
  }

  "The platform's durability" should "force a real file and directory without failing" in {
    val dir  = Files.createTempDirectory("workspace-durable-platform")
    val file = dir.resolve("f")
    scala.util.Using.resource(
      FileChannel.open(file, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
    ) { ch =>
      ch.write(java.nio.ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8)))
      WorkspaceAgentInterfaceImpl.Durability.Platform.forceFile(ch, file)
    }
    // a directory cannot be opened on Windows: there the call does nothing, and never fails
    WorkspaceAgentInterfaceImpl.Durability.Platform.forceDirectory(dir)
    read(file) shouldBe "x"
  }

  it should "fail on a real directory sync failure, skipping it only where the platform cannot sync a directory" in {
    val missing = Files.createTempDirectory("workspace-durable-gone").resolve("nope")
    val outcome = Try(WorkspaceAgentInterfaceImpl.Durability.Platform.forceDirectory(missing))
    if (System.getProperty("os.name").startsWith("Windows")) outcome.isSuccess shouldBe true
    else outcome.failed.get shouldBe a[java.nio.file.NoSuchFileException]
    // a file system that cannot fsync a directory says so with EINVAL: that, alone, is unsupported, not a failure
    WorkspaceAgentInterfaceImpl.Durability.unsupported(new java.io.IOException("Invalid argument")) shouldBe true
    WorkspaceAgentInterfaceImpl.Durability.unsupported(new java.io.IOException("Input/output error")) shouldBe false
  }
}
