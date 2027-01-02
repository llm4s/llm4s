// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch, DisableSyntax.NoKeywordFinally
package org.llm4s.runner

import org.llm4s.shared._
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{ ConcurrentHashMap, TimeUnit }
import scala.concurrent.duration.{ DurationInt, DurationLong, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success, Try }

/**
 * Runs the WebSocket protocol's `ExecuteCommandCommand`, streaming the process's output as it arrives.
 *
 * The command is checked and built by [[WorkspaceAgentInterfaceImpl.prepareCommand]], the same function the direct
 * `executeCommand` uses, so both paths share the tokenizer, the `allowedCommands` allowlist, the forbidden
 * characters, [[CommandPolicy]] (options, paths, environment, git confinement, the Windows rules), the working
 * directory checks, the null-device standard input and argv execution with no shell (#1756). A refusal is sent as a
 * `WorkspaceAgentErrorResponse` with the direct path's code, followed by a `CommandCompletedMessage` with exit code 1.
 *
 * What this adds over the direct path is the protocol: `CommandStartedMessage`, stdout/stderr
 * `StreamingOutputMessage` chunks, the final `ExecuteCommandResponse`, `CommandCompletedMessage` with the exit code
 * and duration, and cancellation through [[cancel]].
 *
 * @param workspace     checks and builds every command
 * @param maxOutputSize the most characters of each stream kept for the final `ExecuteCommandResponse`, and the upper
 *                      bound on a command's `maxOutputBytes`; chunks stream regardless
 */
final private[runner] class WebSocketCommandExecutor(
  workspace: WorkspaceAgentInterfaceImpl,
  maxOutputSize: Long,
  // timeouts and durations are read from this clock; a process's start is System.nanoTime, which it must follow
  ticker: () => Long = () => System.nanoTime()
)(implicit ec: ExecutionContext) {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * The commands started and not yet answered, by owner and id (#3412): from its start until its response is sent. A
   * command's registry entry goes when its process exits, but its response follows only once its output has drained,
   * so a cancellation in between finds it here and is a no-op, never an `UNKNOWN_COMMAND_ID` that the client would take
   * for the command's result.
   */
  private val answering = java.util.concurrent.ConcurrentHashMap.newKeySet[(AnyRef, String)]()

  /**
   * Check, start and stream one command.
   *
   * @param cmd       the command from the client
   * @param owner     the client (its connection): the owner its process is registered under, which [[cancel]] and a
   *                  disconnect act on
   * @param send      delivers a protocol message to the client
   * @param connected whether the client's connection is still open: a command whose connection closed while it waited at
   *                  the gate never starts, as the close handler cancels only what it can find
   * @param cancelledEarly this client's cancellations of commands not yet registered (waiting at the gate), which
   *                  therefore never start; one set per connection, shared with [[cancel]]
   */
  def execute(
    cmd: ExecuteCommandCommand,
    owner: AnyRef,
    send: WebSocketMessage => Unit,
    connected: () => Boolean = () => true,
    cancelledEarly: EarlyCancellations = new EarlyCancellations()
  ): Unit = {
    val startTime = ticker()

    def fail(error: String, code: String, details: Option[String]): Unit = {
      send(ResponseMessage(WorkspaceAgentErrorResponse(cmd.commandId, error, code, details)))
      send(CommandCompletedMessage(cmd.commandId, 1, elapsed(startTime)))
    }

    workspace.prepareCommand(cmd.command, cmd.workingDirectory, cmd.timeout, cmd.environment) match {
      case Left(refused) =>
        logger.info(s"Refused command ${cmd.commandId} (${refused.code}): ${refused.error}")
        fail(refused.error, refused.code, refused.details)

      case Right(prepared) =>
        // the command's scratch directory, on every path where it never starts
        def discard(): Unit = prepared.discard()
        // a client that has flooded its cancellations takes no new commands until they age out: the bound holds
        // without ever forgetting a cancellation a waiting command needs
        if (cancelledEarly.full) {
          discard()
          fail("Too many cancellations of commands not yet started; try again shortly", "WORKSPACE_BUSY", None)
        } else if (cancelledEarly.remove(cmd.commandId) || !connected()) {
          // cancelled, or its connection closed, before it started: it never starts (exit 143)
          discard()
          send(CommandCompletedMessage(cmd.commandId, 143, elapsed(startTime)))
        } else
          // the registry waits at the gate (bounded), starts the process and tracks it until it exits, whatever
          // happens from here: nothing below holds or drops the process itself
          registry.spawn(
            owner,
            cmd.commandId,
            prepared.builder,
            () => !cancelledEarly.remove(cmd.commandId) && connected(),
            prepared.cgroup
          ) match {
            case Left(notStarted) if notStarted.code == ProcessRegistry.NotStarted =>
              // cancelled, or its connection closed, while it waited at the gate: it never started (exit 143)
              discard()
              send(CommandCompletedMessage(cmd.commandId, 143, elapsed(startTime)))
            case Left(refused) =>
              discard()
              fail(refused.error, refused.code, refused.details)
            case Right(running) =>
              answering.add((owner, cmd.commandId)): Unit
              // tracked: a cancellation from now on finds it. One that came while it waited or started is in
              // `cancelledEarly`, and a closed connection's handler has already run: either kills it here
              if (cancelledEarly.remove(cmd.commandId) || !connected()) registry.kill(running): Unit
              // a client that cannot be told it started gets no output and could not cancel it: it is killed, and
              // stays tracked until it has exited
              Try(send(CommandStartedMessage(cmd.commandId, cmd.command))) match {
                case Success(_) => stream(cmd, prepared, running, send, fail)
                case Failure(ex) =>
                  logger.warn(s"Could not announce command ${cmd.commandId}; stopping it: ${ex.getMessage}")
                  registry.kill(running): Unit
                  discard()
                  answering.remove((owner, cmd.commandId)): Unit
              }
          }
    }
  }

  /** The runner's process registry: the workspace's. */
  private[runner] def registry: ProcessRegistry = workspace.processes

  /** The time since `startNanos`, a reading of `ticker`, in whole milliseconds. */
  private def elapsed(startNanos: Long): FiniteDuration = (math.max(0L, ticker() - startNanos) / 1000000L).millis

  /**
   * Cancel one of this client's running commands. Cancellation is acknowledged as completion, exit code 143.
   *
   * @param commandId the command to cancel
   * @param owner     the client, whose processes alone it can cancel
   * @param send      delivers a protocol message to the client
   * @param cancelledEarly this client's cancellations of commands not yet registered, as given to [[execute]]
   */
  def cancel(
    commandId: String,
    owner: AnyRef,
    send: WebSocketMessage => Unit,
    cancelledEarly: Option[EarlyCancellations] = None,
    onOverflow: () => Unit = () => ()
  ): Unit =
    // looked up, or recorded as an early cancellation, under the registry's lock: a command waiting at the gate either
    // is registered and found here, or sees the cancellation as its spawn decides whether to start
    registry.atomically(
      registry.find(owner, commandId) match {
        case Some(running) => Right(Some(running))
        // exited, its response still to be sent (#3412): nothing left to cancel, and nothing to say
        case None if answering.contains((owner, commandId)) => Right(None)
        case None                                           => Left(cancelledEarly.forall(_.add(commandId)))
      }
    ) match {
      case Right(None) =>
        logger.info(s"Cancellation of command $commandId after it exited; its response follows")

      case Right(Some(running)) =>
        // killed through the registry, which keeps it tracked until it has exited
        val gone = registry.kill(running) // the parent and every descendant found
        logger.info(s"Command $commandId cancelled by client")
        // acknowledged only once it is gone, its whole tree; one that survives the kill is reported by its exit watcher
        // as a failure
        if (gone && running.completionSent.compareAndSet(false, true)) {
          send(CommandCompletedMessage(commandId, 143, elapsed(running.startNanos)))
        }

      case Left(kept) =>
        // it may still be waiting at the gate: remembered, so it never starts. Always kept: a cancellation is never
        // dropped, and each is forgotten only once no command could still be waiting for it (EarlyCancellations)
        // a client past the bound is disconnected, which stops all its commands, rather than any cancellation dropped
        if (!kept) onOverflow()
        logger.warn(s"Cancellation requested for unknown or non-running command id $commandId")
        send(ErrorMessage(s"No running command found for id $commandId", "UNKNOWN_COMMAND_ID", Some(commandId)))
    }

  private def stream(
    cmd: ExecuteCommandCommand,
    prepared: PreparedCommand,
    running: RunningCommand,
    send: WebSocketMessage => Unit,
    fail: (String, String, Option[String]) => Unit
  ): Unit = {
    val process           = running.process
    val startTime         = running.startNanos
    val stdoutDone        = Promise[Unit]()
    val stderrDone        = Promise[Unit]()
    val exitDone          = Promise[Unit]()
    val exitCodePromise   = Promise[Int]()
    val stdoutTruncated   = new AtomicBoolean(false)
    val stderrTruncated   = new AtomicBoolean(false)
    val commandTimedOut   = new AtomicBoolean(false)
    val survivedKill      = new AtomicBoolean(false)
    val stdoutAccumulator = new StringBuilder()
    val stderrAccumulator = new StringBuilder()
    // the client's bound on each stream, never more than the runner's own
    val limit = WebSocketCommandExecutor.outputLimit(cmd.maxOutputBytes, maxOutputSize)

    def streamOutput(
      outputType: String,
      stream: java.io.InputStream,
      accumulator: StringBuilder,
      truncated: AtomicBoolean,
      done: Promise[Unit]
    ): Unit =
      Future {
        // decoded by a reader, so a character split across two reads is decoded whole, and kept by its encoded bytes:
        // at most `limit` of them (and so of characters), whatever the output's lines, the rest read and discarded
        val reader    = new java.io.InputStreamReader(stream, StandardCharsets.UTF_8)
        val buffer    = new Array[Char](8192)
        var charsRead = 0
        var captured  = 0L

        try
          while ({
            charsRead = scala.concurrent.blocking(reader.read(buffer))
            charsRead != -1
          }) {
            val (take, used) = WebSocketCommandExecutor.fitting(buffer, charsRead, math.max(limit - captured, 0L))
            // streamed within the same bound as it is kept: past it, the output is drained and dropped, never sent
            if (take > 0) send(StreamingOutputMessage(cmd.commandId, outputType, new String(buffer, 0, take)))
            accumulator.synchronized(accumulator.appendAll(buffer, 0, take))
            captured += used
            if (take < charsRead) truncated.set(true)
          }
        catch {
          case ex: Exception =>
            logger.error(s"Error reading $outputType for command ${cmd.commandId}: ${ex.getMessage}", ex)
        } finally {
          send(StreamingOutputMessage(cmd.commandId, outputType, "", isComplete = true))
          done.trySuccess(())
        }
      }

    streamOutput("stdout", process.getInputStream, stdoutAccumulator, stdoutTruncated, stdoutDone)
    streamOutput("stderr", process.getErrorStream, stderrAccumulator, stderrTruncated, stderrDone)

    Future {
      val exitCode =
        try {
          // The caller's timeout, else the sandbox's default, as on the direct path.
          val deadline = startTime + prepared.timeout.toNanos
          var finished = false
          var timedOut = false
          while (!finished && !running.cancelled.get())
            if (ticker() - deadline >= 0) {
              timedOut = true
              finished = true
            } else {
              finished = scala.concurrent.blocking(process.waitFor(500, TimeUnit.MILLISECONDS))
            }
          if (running.cancelled.get()) {
            // a cancellation is an outcome only once the process is gone, as a timeout is
            if (!registry.kill(running)) survivedKill.set(true)
            143
          } else if (timedOut) {
            commandTimedOut.set(true)
            // a timeout is an outcome only once the process is gone
            if (!registry.kill(running, asCancellation = false)) survivedKill.set(true)
            -1
          } else {
            process.exitValue()
          }
        } catch {
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            if (!registry.kill(running, asCancellation = false)) survivedKill.set(true)
            -1
          case ex: Exception =>
            logger.error(s"Error waiting for process ${cmd.commandId}: ${ex.getMessage}", ex)
            if (!registry.kill(running, asCancellation = false)) survivedKill.set(true)
            -1
        } finally
          // the registry, not this watcher, drops the process: when it has exited
          exitDone.trySuccess(())
      // complete only once the registry has released it: what it left running (a backgrounded process) is killed and
      // waited for first, so no later command or file change runs beside it. Not released in time is a survivor.
      if (
        !survivedKill.get() && Try(
          running.released.get(WebSocketCommandExecutor.ReleaseWait.toMillis, TimeUnit.MILLISECONDS)
        ).isFailure
      )
        survivedKill.set(true)
      // timed out and still alive after the kill: it may yet write, so its outcome is unknown - reported now, as a
      // failure, without waiting for output streams it may hold open
      if (survivedKill.get() && running.completionSent.compareAndSet(false, true)) {
        send(
          ResponseMessage(
            WorkspaceAgentErrorResponse(
              cmd.commandId,
              "Command, or a process it started, did not terminate when killed; it may still be running",
              "EXECUTION_FAILED",
              None
            )
          )
        )
        send(CommandCompletedMessage(cmd.commandId, -1, elapsed(startTime)))
      }
      exitCodePromise.trySuccess(exitCode)
    }

    // Once the process has exited and been released, its output is waited for a bounded time (#3062): a process it left
    // behind (a daemon that inherited stdout) can hold the pipes open for ever. Past the wait the streams are closed,
    // the output read so far is the result, and it is marked truncated.
    exitDone.future
      .flatMap(_ => exitCodePromise.future)
      .flatMap { code =>
        val streams = stdoutDone.future.flatMap(_ => stderrDone.future)
        val bounded = Promise[Int]()
        streams.onComplete(_ => bounded.trySuccess(code))
        WebSocketCommandExecutor.after(WebSocketCommandExecutor.StreamWait) { () =>
          if (!streams.isCompleted && bounded.trySuccess(code)) {
            stdoutTruncated.set(true)
            stderrTruncated.set(true)
            Try(process.getInputStream.close())
            Try(process.getErrorStream.close())
          }
        }
        bounded.future
      }
      .onComplete { outcome =>
        // answered on every path; only then can a cancellation no longer find it (#3412)
        val answered = Try(outcome match {
          case Success(_) if survivedKill.get() =>
            prepared.discard() // reported when the kill failed
          case Success(rawExitCode) =>
            val unconfinable = prepared.scratch.flatMap(_.unavailable(rawExitCode))
            // read before the cgroup goes (#3379); the cgroup keeps the answer if the registry removed it first
            val (outOfMemory, oomMarker) = workspace.outOfMemoryOf(prepared)
            prepared.discard()
            unconfinable match {
              case Some(reason) =>
                // the helper could not confine it (status 125 and its status file): the program never ran
                if (running.completionSent.compareAndSet(false, true))
                  fail(s"The command could not be confined, so it was not run: $reason", "SANDBOX_UNAVAILABLE", None)
              case None =>
                val duration = elapsed(startTime)
                val effectiveExitCode =
                  if (running.cancelled.get()) 143
                  else if (commandTimedOut.get()) -1
                  else rawExitCode
                val marker =
                  (if (commandTimedOut.get()) s"[timed out after ${prepared.timeout.toSeconds}s and was killed]\n"
                   else "") + oomMarker
                val fullStderr = marker + stderrAccumulator.synchronized(stderrAccumulator.result())
                // cut by its encoded bytes, as it was captured: the marker counts against the same bound
                val stderrWithMarker = WebSocketCommandExecutor.cutEncoded(fullStderr, limit)
                val isOutputTruncated =
                  stdoutTruncated.get() || stderrTruncated.get() || stderrWithMarker.length < fullStderr.length

                send(
                  ResponseMessage(
                    ExecuteCommandResponse(
                      commandId = cmd.commandId,
                      stdout = stdoutAccumulator.synchronized(stdoutAccumulator.result()),
                      // a command its timeout killed says so, as the direct path's TIMEOUT does: exit -1 alone is ambiguous.
                      // First, so a bound that cuts stderr's end keeps it
                      // Within the stream's bound like any output: a marker that does not fit is cut, and says so.
                      stderr = stderrWithMarker,
                      exitCode = effectiveExitCode,
                      isOutputTruncated = isOutputTruncated,
                      duration = duration,
                      outOfMemory = outOfMemory
                    )
                  )
                )
                if (running.completionSent.compareAndSet(false, true)) {
                  send(CommandCompletedMessage(cmd.commandId, effectiveExitCode, duration))
                }
            }
          case Failure(ex) =>
            prepared.discard()
            fail(
              Option(ex.getMessage).getOrElse("Command execution failed"),
              "EXECUTION_FAILED",
              // no stack trace on the wire: it reaches the model (#3061)
              None
            )
        })
        answering.remove((running.owner, cmd.commandId))
        answered.get
      }
  }
}

/**
 * One client's cancellations of commands not yet registered (waiting at the gate, or not yet taken up). Each is kept
 * for `window`, longer than any command can wait before it starts or is refused (the gate's bounded wait, plus its
 * preparation), and then forgotten: no cancellation a waiting command needs is ever dropped. Past `capacity` live
 * entries the client is [[full]], and takes no new command until they age out, so the set is bounded either way.
 */
final private[runner] class EarlyCancellations(
  window: FiniteDuration = EarlyCancellations.Window,
  capacity: Int = EarlyCancellations.Capacity,
  clock: () => Long = () => System.nanoTime()
) {
  private val at = new ConcurrentHashMap[String, java.lang.Long]()

  private def purge(): Unit = {
    val cutoff = clock() - window.toNanos
    at.entrySet().removeIf(e => e.getValue.longValue < cutoff): Unit
  }

  /** Records `id`; `false`, recording nothing, when the client already has `capacity` live entries. */
  def add(id: String): Boolean = {
    purge()
    if (at.size >= capacity) false else { at.put(id, clock()): Unit; true }
  }

  /** Whether `id` was cancelled, forgetting it. */
  def remove(id: String): Boolean = at.remove(id) != null

  def full: Boolean = { purge(); at.size >= capacity }
}

private[runner] object EarlyCancellations {

  /** Longer than any command waits before it starts or is refused. */
  val Window: FiniteDuration = WorkspaceSandboxConfig.CommandGateWait + 2.minutes

  /** The most live cancellations of commands not yet started one client may have before its new commands wait. */
  val Capacity: Int = 1024
}

private[runner] object WebSocketCommandExecutor {

  /** How long a command's end waits for the registry to release it: kill and wait for what it left running. */
  val ReleaseWait: FiniteDuration = ProcessRegistry.KillWait * 2

  /**
   * How long a command's output is waited for once its process has exited and been released (#3062): long enough for
   * a pipe's last bytes, short enough that a survivor holding the pipe cannot keep the command from completing.
   */
  val StreamWait: FiniteDuration = 2.seconds

  private lazy val timers: java.util.concurrent.ScheduledExecutorService =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { (r: Runnable) =>
      val t = new Thread(r, "llm4s-runner-stream-wait")
      t.setDaemon(true)
      t
    }

  /** Runs `task` once `delay` has passed, on a daemon timer thread. */
  def after(delay: FiniteDuration)(task: () => Unit): Unit = {
    val _ = timers.schedule((() => task()): Runnable, delay.toMillis, TimeUnit.MILLISECONDS)
  }

  /** The most characters of each stream a command keeps: what it asked for, within `0..runnerMax`. */
  /**
   * The bytes a code point takes in the JSON a command's output is carried and recorded in, UTF-8 and escaped as a
   * JSON string escapes it: what an output bound is measured in, so a bound of `n` keeps at most `n` such bytes (and
   * so at most `n` characters).
   */
  def encodedWidth(cp: Int): Int =
    if (cp == '"' || cp == '\\' || cp == '\n' || cp == '\r' || cp == '\t' || cp == '\b' || cp == '\f') 2
    else if (cp < 0x20 || (cp >= 0xd800 && cp <= 0xdfff)) 6
    else if (cp < 0x80) 1
    else if (cp < 0x800) 2
    else if (cp < 0x10000) 3
    else 4

  /**
   * How many of `buffer`'s first `n` characters fit in `budget` encoded bytes, never splitting a surrogate pair, and
   * the bytes they take.
   */
  def fitting(buffer: Array[Char], n: Int, budget: Long): (Int, Long) = {
    var i    = 0
    var used = 0L
    var full = false
    while (!full && i < n) {
      val cp    = Character.codePointAt(buffer, i, n)
      val width = encodedWidth(cp)
      if (used + width > budget) full = true
      else {
        used += width
        i += Character.charCount(cp)
      }
    }
    (i, used)
  }

  /** `s` cut to at most `limit` encoded bytes ([[encodedWidth]]), never inside a surrogate pair. */
  def cutEncoded(s: String, limit: Long): String = {
    val chars = s.toCharArray
    s.substring(0, fitting(chars, chars.length, math.max(limit, 0L))._1)
  }

  def outputLimit(requested: Option[Long], runnerMax: Long): Long =
    requested.fold(runnerMax)(r => math.min(math.max(r, 0L), runnerMax))
}
