package org.llm4s.samples.workspace

import dotty.tools.dotc.reporting.ConsoleReporter
import org.junit.runner.{ Description, JUnitCore }
import org.junit.runner.notification.{ Failure, RunListener }
import org.llm4s.runner.WorkspaceAgentInterfaceImpl
import org.llm4s.shared.{ ExecuteCommandResponse, ExploreFilesResponse, WorkspaceAgentException }

import java.io.{ PrintWriter, StringWriter }
import java.net.URLClassLoader
import java.nio.file.{ Files, Path }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/**
 * The workspace of an offline example, over the directory `project`. Its files are handled by the workspace runner's own
 * code, as in the container. In place of Scala CLI it answers the two commands of [[ScalaFixer]] with the real
 * Scala compiler and MUnit, which are on this module's classpath, so nothing is downloaded.
 *
 * '''Not a sandbox.''' It runs the project's tests in this JVM, with no timeout, so use it only with a scripted model.
 */
final class InProcessScalaCli(project: Path)
    extends WorkspaceAgentInterfaceImpl(project.toString, isWindows = scala.util.Properties.isWin) {

  /** As the runner lists them, with `/` in every path: on Windows it has `\, and the agent's file tools skip such a path. */
  override def exploreFiles(
    path: String,
    recursive: Option[Boolean],
    excludePatterns: Option[List[String]],
    maxDepth: Option[Int],
    returnMetadata: Option[Boolean]
  ): ExploreFilesResponse = {
    val listed = super.exploreFiles(path, recursive, excludePatterns, maxDepth, returnMetadata)
    if (scala.util.Properties.isWin)
      listed.copy(files = listed.files.map(f => f.copy(path = f.path.replace('\\', '/'))))
    else listed
  }

  override def executeCommand(
    command: String,
    workingDirectory: Option[String],
    timeout: Option[FiniteDuration],
    environment: Option[Map[String, String]],
    maxOutputBytes: Option[Long]
  ): ExecuteCommandResponse =
    command match {
      case _ if workingDirectory.exists(_ != ".") =>
        throw new WorkspaceAgentException("the project's commands run in its own directory, /", "INVALID_DIRECTORY")
      case ScalaFixer.Compile => compiling(sources("src"))(_ => exited(0, ""))
      case ScalaFixer.Test    => compiling(sources("src") ++ sources("test"))(test)
      case other =>
        throw new WorkspaceAgentException(s"'$other' is not one of the project's commands", "EXECUTABLE_NOT_ALLOWED")
    }

  private def exited(code: Int, output: String): ExecuteCommandResponse =
    ExecuteCommandResponse("in-process", output, "", code, isOutputTruncated = false, duration = Duration.Zero)

  private def sources(directory: String): Vector[Path] =
    Using.resource(Files.walk(project.resolve(directory)))(
      _.iterator().asScala.filter(_.toString.endsWith(".scala")).toVector.sorted
    )

  /** A temporary directory for the compiled classes, deleted with all it holds when it is closed. */
  final private class ClassesDirectory extends AutoCloseable {
    val path: Path = Files.createTempDirectory("llm4s-scala-fixer-classes")
    override def close(): Unit =
      Using.resource(Files.walk(path))(_.iterator().asScala.toVector.reverse.foreach(Files.delete))
  }

  /** Compiles `sources`, then `next` on the directory of classes; the compiler's errors if there are any. */
  private def compiling(sources: Vector[Path])(next: Path => ExecuteCommandResponse): ExecuteCommandResponse =
    Using.resource(new ClassesDirectory)(directory => compiled(sources, directory.path)(next))

  private def compiled(sources: Vector[Path], classes: Path)(
    next: Path => ExecuteCommandResponse
  ): ExecuteCommandResponse = {
    val output   = new StringWriter
    val reporter = new ConsoleReporter(writer = new PrintWriter(output, true))
    val options  = Array("-color:never", "-classpath", InProcessScalaCli.classpath, "-d", classes.toString)
    dotty.tools.dotc.Main.process(options ++ sources.map(_.toString), reporter)
    // as the agent names its files, not where this machine keeps them
    if (reporter.hasErrors)
      exited(1, output.toString.replace(project.toString, "").replace('\\', '/') + "Compilation failed")
    else next(classes)
  }

  /** Runs every MUnit suite among `classes`. */
  private def test(classes: Path): ExecuteCommandResponse =
    Using.resource(new URLClassLoader(Array(classes.toUri.toURL), classOf[munit.FunSuite].getClassLoader)) { loader =>
      val names = Using.resource(Files.list(classes))(
        _.iterator().asScala.map(_.getFileName.toString).filter(_.endsWith(".class")).toVector.sorted
      )
      val suites =
        names.map(n => loader.loadClass(n.stripSuffix(".class"))).filter(classOf[munit.FunSuite].isAssignableFrom)
      val report = new StringBuilder
      val core   = new JUnitCore
      core.addListener(new RunListener {
        override def testFinished(test: Description): Unit = report.append(s"ran ${test.getMethodName}\n"): Unit
        override def testFailure(failure: Failure): Unit =
          report.append(s"FAILED ${failure.getDescription.getMethodName}: ${plain(failure.getMessage)}\n"): Unit
      })
      val result = core.run(suites*)
      val passed = result.wasSuccessful && result.getRunCount > 0
      report.append(s"${result.getRunCount} tests, ${result.getFailureCount} failed")
      exited(if (passed) 0 else 1, report.toString)
    }

  /** `message` without terminal colours or this machine's directories. */
  private def plain(message: String): String =
    message.replaceAll("\u001b\\[[0-9;]*m", "").replace(project.toString, "").replace('\\', '/')
}

object InProcessScalaCli {

  /** What the project is compiled against: the standard library, MUnit and what MUnit's types refer to. */
  private lazy val classpath: String =
    Vector(
      classOf[Option[?]],
      classOf[CanEqual[?, ?]],
      classOf[munit.FunSuite],
      classOf[munit.diff.Diff],
      classOf[org.junit.Test]
    ).map(c => Path.of(c.getProtectionDomain.getCodeSource.getLocation.toURI).toString)
      .distinct
      .mkString(java.io.File.pathSeparator)
}
