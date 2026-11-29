package org.llm4s.toolapi.builtin.shell

import org.llm4s.util.DurationRounding

import java.io.{ File, InputStream, InputStreamReader }
import java.nio.charset.StandardCharsets
import java.lang.ProcessBuilder.Redirect
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * Runs one command of [[ShellTool]] and leaves nothing of it behind (#3050).
 *
 *  - stdin is the null device, so a command that reads it with no file argument (`cat`, `wc`, `grep foo`) sees end of
 *    input at once instead of waiting out the timeout;
 *  - on every exit path - completion, timeout, or an interrupt of the calling thread (how `ToolExecutor` ends a call
 *    that timed out or was cancelled) - the process and every descendant it started are killed;
 *  - stdout and stderr are read by daemon threads into synchronised buffers, joined for a bounded time and their
 *    streams closed, so a reader blocked on a pipe that an escaped grandchild holds open never keeps the JVM alive;
 *    output a reader had not finished by then is reported as truncated.
 *
 * An interrupt is reported as [[ShellProcess.Interrupted]] with the thread's interrupt flag set again.
 */
private[shell] object ShellProcess {

  /** How long the output readers are waited for once the process has ended. */
  private val ReaderJoinMillis = 500L

  sealed trait Outcome

  final case class Finished(
    exitCode: Int,
    stdout: String,
    stderr: String,
    truncated: Boolean,
    timedOut: Boolean
  ) extends Outcome

  case object Interrupted extends Outcome

  /** The null device, `NUL` on Windows and `/dev/null` elsewhere. */
  private val NullDevice: File =
    new File(
      if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) "NUL"
      else "/dev/null"
    )

  /** Starts `builder` with stdin from the null device and runs it to completion, timeout or interrupt. */
  def run(builder: ProcessBuilder, timeout: FiniteDuration, maxOutputSize: Int): Outcome =
    runUntil(builder, maxOutputSize)(_.waitFor(DurationRounding.ceilMillis(timeout), TimeUnit.MILLISECONDS))

  /**
   * [[run]], with `awaitExit` in place of the timeout: it waits for the started process and returns whether it exited,
   * `false` meaning it timed out. A seam for tests, which time a command out once it is in the state they test,
   * rather than after a fixed wait long enough for it to get there.
   */
  def runUntil(builder: ProcessBuilder, maxOutputSize: Int)(awaitExit: Process => Boolean): Outcome = {
    builder.redirectErrorStream(false).redirectInput(Redirect.from(NullDevice))
    val process = builder.start()
    val stdout  = new Capture(process.getInputStream, maxOutputSize)
    val stderr  = new Capture(process.getErrorStream, maxOutputSize)
    stdout.start()
    stderr.start()

    // scalafix:off
    try {
      val completed = awaitExit(process)
      // An exited process is not destroyed before its readers finish: destroying it closes its streams, and with them
      // any output still in the pipe. Its descendants hold the pipes open, so they go first either way.
      if (completed) killDescendants(process) else killTree(process)
      val complete = stdout.finish() & stderr.finish()
      Finished(
        exitCode = if (completed) process.exitValue() else -1,
        stdout = stdout.text,
        stderr = stderr.text,
        truncated = !complete || stdout.truncated || stderr.truncated,
        timedOut = !completed
      )
    } catch {
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Interrupted
    } finally {
      killTree(process)
      stdout.close()
      stderr.close()
    }
    // scalafix:on
  }

  /**
   * Kills `process` and every process it started. The descendants are listed before the process is killed, because
   * once it has gone its children are re-parented and no longer listed as its descendants.
   */
  private def killTree(process: Process): Unit = {
    val descendants = descendantsOf(process)
    process.destroyForcibly()
    descendants.foreach(handle => Try(handle.destroyForcibly()))
  }

  /** Kills every process `process` started, leaving `process` itself, and so its streams, alone. */
  private def killDescendants(process: Process): Unit =
    descendantsOf(process).foreach(handle => Try(handle.destroyForcibly()))

  private def descendantsOf(process: Process): List[ProcessHandle] =
    Try(process.descendants().iterator().asScala.toList).getOrElse(Nil)

  /** One output stream, read on a daemon thread into a buffer of at most `maxSize` characters. */
  final private class Capture(stream: InputStream, maxSize: Int) {
    private val buffer        = new java.lang.StringBuilder
    @volatile private var cut = false
    private val thread        = new Thread(() => read(), "llm4s-shell-output")
    thread.setDaemon(true)

    def start(): Unit = thread.start()

    /**
     * Waits a bounded time for the reader; the stream's own end arrives once the process tree is gone. False when the
     * reader is still going, so the output may be incomplete; it is then marked truncated.
     */
    def finish(): Boolean = {
      thread.join(ReaderJoinMillis)
      if (thread.isAlive) cut = true
      !thread.isAlive
    }

    def close(): Unit = { val _ = Try(stream.close()) }

    def truncated: Boolean = cut

    def text: String = {
      val captured = buffer.synchronized(buffer.toString)
      if (cut) captured + "\n... (truncated)" else captured
    }

    // An IOException ends the read: the stream is closed when the process is killed or the call ends. The bytes are
    // decoded as one UTF-8 stream (#3059), so a character split across two reads is not turned into U+FFFD, and the
    // limit counts characters, as the result reports them. A malformed byte becomes U+FFFD.
    private def read(): Unit = {
      val _ = Try {
        val reader = new InputStreamReader(stream, StandardCharsets.UTF_8)
        val chunk  = new Array[Char](1024)
        var n      = reader.read(chunk)
        while (n != -1) {
          buffer.synchronized {
            val room = maxSize - buffer.length
            if (room > 0) {
              // never end inside a surrogate pair
              val fit  = Math.min(n, room)
              val kept = if (fit < n && fit > 0 && Character.isHighSurrogate(chunk(fit - 1))) fit - 1 else fit
              buffer.append(chunk, 0, kept)
              if (kept < n) cut = true
            } else if (n > 0) cut = true
          }
          n = reader.read(chunk)
        }
      }
    }
  }
}
