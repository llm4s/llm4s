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
    def forceDirectory(dir: Path): Unit =
      events.add(s"dir:${dir == target.getParent}:target=${read(target)}"): Unit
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
    recording.events.asScala.toList shouldBe List("file:true:target=<none>", "dir:true:target=fresh")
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
}
