package org.llm4s.workspace

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.*

/** How the client's `docker` CLI runner bounds a command (#4025), on a stand-in for a hung `docker`. */
class DockerCliProcessSpec extends AnyFlatSpec with Matchers {

  private val Cli = ContainerisedWorkspace.DockerCli.Process

  // this JVM's own `java`, which runs a one-file program from source: a child process on every platform
  private def java: String = ProcessHandle.current().info().command().orElse("java")

  "The docker CLI runner" should "kill a command still running after its timeout, and fail with a TimeoutException" in {
    val dir     = Files.createTempDirectory("llm4s-docker-cli")
    val program = dir.resolve("Hang.java")
    Files.writeString(
      program,
      "public class Hang { public static void main(String[] a) throws Exception { Thread.sleep(30_000); } }"
    )
    try {
      val started = System.nanoTime()
      val result  = Cli.runFor(Seq(java, program.toString), Map.empty, Some(3.seconds))
      val took    = (System.nanoTime() - started).nanos
      result.failed.get shouldBe a[TimeoutException]
      took should be < 20.seconds // not the 30 seconds the command would take
    } finally {
      Files.deleteIfExists(program)
      Files.deleteIfExists(dir)
    }
  }

  it should "return a command that ends within its timeout, with its exit code and output" in {
    val (code, _, stderr) = Cli.runFor(Seq(java, "-version"), Map.empty, Some(1.minute)).get
    code shouldBe 0
    stderr should include("version")
  }

  "A docker command's timeout" should "be CommandTimeout, except for docker run, which may pull its image first" in {
    ContainerisedWorkspace.timeoutFor(Seq("docker", "stop", "-t", "5", "c")) shouldBe Some(
      ContainerisedWorkspace.CommandTimeout
    )
    ContainerisedWorkspace.timeoutFor(Seq("docker", "rm", "-f", "c")) shouldBe Some(
      ContainerisedWorkspace.CommandTimeout
    )
    ContainerisedWorkspace.timeoutFor(Seq("docker", "inspect", "-f", "{{.State.Status}}", "c")) shouldBe
      Some(ContainerisedWorkspace.CommandTimeout)
    ContainerisedWorkspace.timeoutFor(Seq("docker", "run", "-d", "image")) shouldBe None
  }
}
