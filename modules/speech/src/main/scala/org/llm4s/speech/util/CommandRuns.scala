package org.llm4s.speech.util

import org.llm4s.error.CancelledError

import scala.sys.process.{ BasicIO, ProcessBuilder, ProcessLogger }
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * Runs a command-line program to completion, honouring interruption (design section 4.4).
 *
 * `scala.sys.process`'s `!` and `!!` do not: an interrupted wait throws `InterruptedException`, which
 * `Try` does not catch, so it escapes a `Result`-returning method - and the program is left running.
 * Here an interrupt destroys the program and comes back as `Left(InterruptedException)`, with the
 * thread's interrupt flag set again for the caller; the engine turns it into `CancelledError`.
 *
 * Every other outcome is what `!` and `!!` give: a program that cannot be started is an
 * `IOException`, and `stdout` reports a non-zero exit as a `RuntimeException` (what `!!` throws).
 */
private[speech] object CommandRuns {

  /** What the program wrote to stdout; a non-zero exit is a `RuntimeException`, as for `!!`. */
  def stdout(command: ProcessBuilder): Either[Throwable, String] = {
    val buffer = new StringBuffer
    start(command.run(BasicIO(withIn = false, buffer, None))).flatMap {
      case 0    => Right(buffer.toString)
      case code => Left(new RuntimeException(s"Nonzero exit value: $code"))
    }
  }

  /** How a program ended: its exit code and the last `maxStderrChars` characters it wrote to stderr. */
  final case class Completed(exitCode: Int, stderrTail: String)

  /**
   * Runs the program to completion, discarding its stdout and keeping the tail of its stderr, so an
   * engine can say why a run failed. A non-zero exit is a `Right` here: the caller reads `exitCode`.
   */
  def withStderrTail(command: ProcessBuilder, maxStderrChars: Int = 2000): Either[Throwable, Completed] = {
    val tail = new StderrTail(maxStderrChars)
    start(command.run(ProcessLogger(_ => (), tail.add))).map(code => Completed(code, tail.text))
  }

  /** A run stopped because it outlived its timeout; the program and every process it started were killed. */
  final class TimedOut(val timeout: FiniteDuration) extends RuntimeException(s"did not finish within $timeout")

  /**
   * Runs `args` (no shell) to completion or `timeout`, whichever comes first, discarding stdout and keeping the tail
   * of stderr (#3145). A non-zero exit is a `Right`: the caller reads `exitCode`. On timeout, and on interrupt, the
   * program and its descendants (whisper's ffmpeg, say) are killed - not only the direct child - and the result is
   * `Left(TimedOut)` or `Left(InterruptedException)` with the thread's interrupt flag set again.
   */
  def run(args: Seq[String], timeout: FiniteDuration, maxStderrChars: Int = 2000): Either[Throwable, Completed] = {
    val tail = new StderrTail(maxStderrChars)
    Try {
      new java.lang.ProcessBuilder(args.asJava)
        .redirectOutput(java.lang.ProcessBuilder.Redirect.DISCARD)
        .start()
    }.toEither.flatMap { process =>
      // The program reads no input: closing it gives one that tries end of file rather than a hang.
      Try(process.getOutputStream.close()): Unit
      val reader = new Thread(
        () =>
          Try(
            Using.resource(
              new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getErrorStream, java.nio.charset.StandardCharsets.UTF_8)
              )
            )(r => Iterator.continually(r.readLine()).takeWhile(_ != null).foreach(tail.add))
          ): Unit,
        "llm4s-cli-stderr"
      )
      reader.setDaemon(true)
      reader.start()
      CancelledError.catchInterrupt(process.waitFor(timeout.toMillis, TimeUnit.MILLISECONDS)) match {
        case Left(interrupted) =>
          killTree(process)
          Thread.currentThread().interrupt()
          Left(interrupted)
        case Right(false) =>
          killTree(process)
          Left(new TimedOut(timeout))
        case Right(true) =>
          // The program has exited; its stderr closes with it, so the reader finishes promptly.
          CancelledError.catchInterrupt(reader.join(1000)): Unit
          Right(Completed(process.exitValue(), tail.text))
      }
    }
  }

  /** Kills `process` and every process it started, children first. */
  private def killTree(process: java.lang.Process): Unit = {
    Try(process.descendants().iterator().asScala.toList.reverse.foreach(_.destroyForcibly())): Unit
    process.destroyForcibly(): Unit
  }

  /** The last `max` characters of the lines given to `add`. */
  final private class StderrTail(max: Int) {
    private val lines = scala.collection.mutable.ArrayDeque.empty[String]
    private var size  = 0

    def add(line: String): Unit = synchronized {
      lines.append(line)
      size += line.length + 1
      while (lines.size > 1 && size - lines.head.length - 1 >= max) size -= lines.removeHead().length + 1
    }

    def text: String = synchronized(lines.mkString("\n").takeRight(max))
  }

  /** The exit code, with the program's output going where `!` sends it. */
  def exitCode(command: ProcessBuilder): Either[Throwable, Int] =
    start(command.run(false))

  private def start(launch: => scala.sys.process.Process): Either[Throwable, Int] =
    Try(launch).toEither.flatMap { process =>
      CancelledError.catchInterrupt(process.exitValue()) match {
        case Left(interrupted) =>
          process.destroy()
          Thread.currentThread().interrupt()
          Left(interrupted)
        case Right(code) => Right(code)
      }
    }
}
