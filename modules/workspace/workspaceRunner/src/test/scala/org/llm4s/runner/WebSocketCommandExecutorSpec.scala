package org.llm4s.runner

import org.llm4s.shared._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.Comparator
import java.util.concurrent.{ ConcurrentLinkedQueue, Executors, Semaphore }
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration._
import scala.concurrent.{ Await, BlockContext, CanAwait, ExecutionContext, Promise }
import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * The WebSocket protocol's `ExecuteCommandCommand` (#1756): the runner used to hand the raw string to `sh -c`
 * (`cmd.exe /c` on Windows) with the client's environment copied in unfiltered, so none of the direct path's checks
 * applied. These specs drive [[WebSocketCommandExecutor]], which `RunnerMain.handleExecuteCommand` delegates to, with
 * a fake channel that records every message the client would receive.
 */
class WebSocketCommandExecutorSpec extends AnyFlatSpec with TestTimeLimit with Matchers with BeforeAndAfterAll {

  implicit private val ec: ExecutionContext = ExecutionContext.global

  private val isWindowsHost = System.getProperty("os.name").startsWith("Windows")
  private val root: Path    = Files.createTempDirectory("ws-command-executor")
  Files.write(root.resolve("notes.txt"), "alpha\nbeta\n".getBytes(StandardCharsets.UTF_8))

  override def afterAll(): Unit = {
    Try(Files.walk(root).sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p)))
    super.afterAll()
  }

  private val Permissive = WorkspaceSandboxConfig.Permissive
  private val ReadOnly   = WorkspaceSandboxConfig(allowedCommands = WorkspaceSandboxConfig.ReadOnlyCommands)

  private def interfaceFor(config: WorkspaceSandboxConfig) =
    new WorkspaceAgentInterfaceImpl(root.toString, isWindowsHost, Some(config))

  /** One WebSocket client: the messages it was sent, and its running commands. */
  final private class FakeChannel {
    val messages  = new ConcurrentLinkedQueue[WebSocketMessage]()
    val owner     = new Object
    val completed = Promise[CommandCompletedMessage]()

    def send(message: WebSocketMessage): Unit = {
      messages.add(message)
      message match {
        case done: CommandCompletedMessage => completed.trySuccess(done)
        case _                             => ()
      }
    }

    def all: Seq[WebSocketMessage]          = messages.asScala.toSeq
    def started: Seq[CommandStartedMessage] = all.collect { case m: CommandStartedMessage => m }
    def chunks: Seq[StreamingOutputMessage] = all.collect { case m: StreamingOutputMessage => m }
    def stdout: String                      = chunks.filter(_.outputType == "stdout").map(_.content).mkString
    def errors: Seq[WorkspaceAgentErrorResponse] = all.collect { case ResponseMessage(e: WorkspaceAgentErrorResponse) =>
      e
    }
    def responses: Seq[ExecuteCommandResponse] = all.collect { case ResponseMessage(r: ExecuteCommandResponse) => r }
  }

  private def command(
    text: String,
    environment: Option[Map[String, String]] = None,
    workingDirectory: Option[String] = None,
    timeout: Option[FiniteDuration] = Some(20.seconds)
  ) =
    ExecuteCommandCommand(
      commandId = java.util.UUID.randomUUID().toString,
      command = text,
      workingDirectory = workingDirectory,
      timeout = timeout,
      environment = environment
    )

  /** Run one command over the fake channel and wait for its `CommandCompletedMessage`. */
  private def run(
    cmd: ExecuteCommandCommand,
    config: WorkspaceSandboxConfig = Permissive
  ): (FakeChannel, CommandCompletedMessage) = {
    val channel  = new FakeChannel
    val executor = new WebSocketCommandExecutor(interfaceFor(config), 1024L * 1024L)
    executor.execute(cmd, channel.owner, channel.send)
    val done = Await.result(channel.completed.future, 30.seconds)
    // The final response is sent before CommandCompletedMessage, so everything the client will see is in.
    (channel, done)
  }

  /** The command is refused with `code`, before any process starts, exactly as a direct `executeCommand` is. */
  private def assertRefused(
    cmd: ExecuteCommandCommand,
    code: String,
    config: WorkspaceSandboxConfig = Permissive
  ): Unit = {
    val (channel, done) = run(cmd, config)
    withClue(s"'${cmd.command}' messages ${channel.all}: ") {
      channel.errors.map(_.code) shouldBe Seq(code)
      channel.errors.head.commandId shouldBe cmd.commandId
      channel.started shouldBe empty
      channel.chunks shouldBe empty
      channel.responses shouldBe empty
      done.commandId shouldBe cmd.commandId
      done.exitCode shouldBe 1
    }
    val direct = Try(
      interfaceFor(config).executeCommand(cmd.command, cmd.workingDirectory, cmd.timeout, cmd.environment)
    ).failed.toOption
    withClue(s"direct executeCommand('${cmd.command}'): ") {
      direct.collect { case e: WorkspaceAgentException => e.code } shouldBe Some(code)
    }
  }

  // --- Refusals: each of these ran through `sh -c` before #1756 -------------------------------------------------

  "WebSocketCommandExecutor" should "refuse `;` command chaining instead of running both commands" in {
    // With no shell, `ls;` is one argv token: the name of a program, which is not on the allowlist.
    assertRefused(command("ls; cat /etc/passwd"), "EXECUTABLE_NOT_ALLOWED")
    assertRefused(command("ls ; touch chained.txt"), "FORBIDDEN_CHARACTERS")
    assertRefused(command("echo ok && touch chained.txt"), "FORBIDDEN_CHARACTERS")
    Files.exists(root.resolve("chained.txt")) shouldBe false
  }

  it should "refuse a pipe into a shell" in {
    assertRefused(command("cat notes.txt | sh"), "FORBIDDEN_CHARACTERS")
    assertRefused(command("cat a | sh"), "FORBIDDEN_CHARACTERS")
  }

  it should "refuse command substitution and redirection" in {
    assertRefused(command("echo $(id)"), "FORBIDDEN_CHARACTERS")
    assertRefused(command("echo `id`"), "FORBIDDEN_CHARACTERS")
    assertRefused(command("echo pwned > redirected.txt"), "FORBIDDEN_CHARACTERS")
    Files.exists(root.resolve("redirected.txt")) shouldBe false
  }

  it should "refuse rm under the read-only allowlist" in {
    val canary = Files.createDirectories(root.resolve("canary-dir"))
    assertRefused(command("rm -rf /"), "EXECUTABLE_NOT_ALLOWED", ReadOnly)
    assertRefused(command("rm -rf canary-dir"), "EXECUTABLE_NOT_ALLOWED", ReadOnly)
    Files.isDirectory(canary) shouldBe true
  }

  it should "refuse a program that is not on the allowlist" in {
    assertRefused(command("sh -c id"), "EXECUTABLE_NOT_ALLOWED")
    assertRefused(command("python3 --version"), "EXECUTABLE_NOT_ALLOWED")
    assertRefused(command("curl http://example.com"), "EXECUTABLE_NOT_ALLOWED")
  }

  it should "refuse an executable given as a path" in {
    assertRefused(command("/bin/sh -c id"), "EXECUTABLE_PATH_NOT_ALLOWED")
  }

  it should "refuse an empty command" in {
    assertRefused(command("   "), "EMPTY_COMMAND")
  }

  it should "refuse an option the command policy forbids" in {
    Files.write(root.resolve("keep.txt"), "keep".getBytes(StandardCharsets.UTF_8))
    assertRefused(command("find . -name keep.txt -delete"), "ARGUMENT_NOT_ALLOWED")
    assertRefused(command("git -c core.pager=id log"), "ARGUMENT_NOT_ALLOWED")
    Files.exists(root.resolve("keep.txt")) shouldBe true
  }

  it should "refuse a path argument outside the workspace" in {
    assume(!isWindowsHost, "a POSIX absolute path")
    assertRefused(command("cat /etc/passwd"), "PATH_ESCAPE_ATTEMPT")
    assertRefused(command("ls ../"), "PATH_ESCAPE_ATTEMPT")
  }

  it should "remove or rename a link that points out of the workspace, and refuse the forms that follow it (#1730)" in {
    assume(!isWindowsHost, "POSIX rm and mv; Windows keeps refusing such a link")
    val outside = Files.createTempDirectory("ws-command-executor-outside")
    try {
      Files.write(outside.resolve("secret.txt"), "secret\n".getBytes(StandardCharsets.UTF_8))
      val made = Try {
        Files.createSymbolicLink(root.resolve("ws-outlink"), outside)
        Files.createSymbolicLink(root.resolve("ws-outlink2"), outside)
      }
      assume(made.isSuccess, "cannot create a symbolic link here")

      assertRefused(command("rm ws-outlink/"), "PATH_ESCAPE_ATTEMPT")
      assertRefused(command("rm -r ws-outlink"), "PATH_ESCAPE_ATTEMPT")
      assertRefused(command("mv ws-outlink/ moved"), "PATH_ESCAPE_ATTEMPT")
      assertRefused(command("mv notes.txt ws-outlink"), "PATH_ESCAPE_ATTEMPT")
      Files.isSymbolicLink(root.resolve("ws-outlink")) shouldBe true

      val (removed, removedDone) = run(command("rm ws-outlink"))
      assertRan(removed, removedDone, 0)
      Files.exists(root.resolve("ws-outlink"), java.nio.file.LinkOption.NOFOLLOW_LINKS) shouldBe false

      val (renamed, renamedDone) = run(command("mv ws-outlink2 ws-renamed"))
      assertRan(renamed, renamedDone, 0)
      Files.readSymbolicLink(root.resolve("ws-renamed")) shouldBe outside
      Files.delete(root.resolve("ws-renamed"))

      Files.isDirectory(outside) shouldBe true
      Files.exists(outside.resolve("secret.txt")) shouldBe true
      Files.exists(root.resolve("notes.txt")) shouldBe true
    } finally {
      Seq("ws-outlink", "ws-outlink2", "ws-renamed").foreach(n => Files.deleteIfExists(root.resolve(n)))
      Files.deleteIfExists(outside.resolve("secret.txt"))
      Files.deleteIfExists(outside)
    }
  }

  it should "refuse an mv of several sources whose later path goes through a link an earlier one moves (#1776)" in {
    assume(!isWindowsHost, "POSIX mv and links")
    val outside = Files.createTempDirectory(root.getParent, "ws-command-executor-out")
    val sub     = root.resolve("ws-seq")
    try {
      Files.write(outside.resolve("secret.txt"), "secret\n".getBytes(StandardCharsets.UTF_8))
      Files.createDirectory(sub)
      // In ws-seq the link names the workspace's own (missing) entry; moved to the root, the real outside directory
      val made = Try(Files.createSymbolicLink(sub.resolve("l"), Path.of("..", outside.getFileName.toString)))
      assume(made.isSuccess, "cannot create a symbolic link here")

      assertRefused(command("mv ws-seq/l l/secret.txt ."), "ARGUMENT_NOT_ALLOWED")
      assertRefused(command("cp -P ws-seq/l l/secret.txt ."), "ARGUMENT_NOT_ALLOWED")
      Files.isSymbolicLink(sub.resolve("l")) shouldBe true
      Files.exists(root.resolve("l"), java.nio.file.LinkOption.NOFOLLOW_LINKS) shouldBe false
      Files.exists(root.resolve("secret.txt")) shouldBe false
      Files.exists(outside.resolve("secret.txt")) shouldBe true

      // The control: two sources that do not reach through each other
      Files.write(sub.resolve("x.txt"), "x\n".getBytes(StandardCharsets.UTF_8))
      Files.write(sub.resolve("y.txt"), "y\n".getBytes(StandardCharsets.UTF_8))
      Files.createDirectory(sub.resolve("into"))
      val (moved, movedDone) = run(command("mv ws-seq/x.txt ws-seq/y.txt ws-seq/into"))
      assertRan(moved, movedDone, 0)
      Files.exists(sub.resolve("into").resolve("y.txt")) shouldBe true
    } finally {
      Try(Files.walk(sub).sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p)))
      Files.deleteIfExists(outside.resolve("secret.txt"))
      Files.deleteIfExists(outside)
    }
  }

  it should "refuse a sort input file that follows a -t an earlier option took as its value (#1763)" in {
    assume(!isWindowsHost, "a POSIX absolute path; a Windows runner refuses sort -T and -t as options")
    val outside = Files.createTempFile("ws-command-executor-secret", ".txt")
    try {
      Files.write(outside, "secret\n".getBytes(StandardCharsets.UTF_8))
      assertRefused(command(s"sort -T -t '$outside'"), "PATH_ESCAPE_ATTEMPT", ReadOnly)
      assertRefused(command(s"sort --random-source -t '$outside'"), "PATH_ESCAPE_ATTEMPT", ReadOnly)
      assertRefused(command(s"sort --random-source --field-separator '$outside'"), "PATH_ESCAPE_ATTEMPT", ReadOnly)
    } finally Files.deleteIfExists(outside)
  }

  it should "still sort with a separator given as -t's next argument" in {
    assume(!isWindowsHost, "POSIX sort")
    val (channel, done) = run(command("sort -t / -k1 notes.txt"), ReadOnly)
    assertRan(channel, done, 0)
    channel.stdout shouldBe "alpha\nbeta\n"
  }

  it should "refuse a working directory outside the workspace with the direct path's code" in {
    assertRefused(command("ls", workingDirectory = Some("../")), "PATH_ESCAPE_ATTEMPT")
  }

  it should "refuse an environment variable outside the locale allowlist" in {
    assertRefused(command("ls", environment = Some(Map("LD_PRELOAD" -> "/tmp/evil.so"))), "ENVIRONMENT_NOT_ALLOWED")
    assertRefused(command("ls", environment = Some(Map("PATH" -> "/tmp"))), "ENVIRONMENT_NOT_ALLOWED")
  }

  it should "refuse every command when the sandbox disables shell execution" in {
    assertRefused(command("ls"), "SHELL_DISABLED", WorkspaceSandboxConfig.LockedDown)
    assertRefused(command("echo hi"), "SHELL_DISABLED", WorkspaceSandboxConfig.LockedDown)
  }

  // --- Commands that pass still stream, report exit codes and can be cancelled ----------------------------------

  private def assertRan(channel: FakeChannel, done: CommandCompletedMessage, exitCode: Int): ExecuteCommandResponse = {
    withClue(s"messages ${channel.all}: ") {
      channel.errors shouldBe empty
      channel.started.map(_.commandId) shouldBe Seq(done.commandId)
      channel.chunks.filter(_.isComplete).map(_.outputType).toSet shouldBe Set("stdout", "stderr")
      channel.responses should have size 1
      done.exitCode shouldBe exitCode
      channel.responses.head.exitCode shouldBe exitCode
    }
    channel.responses.head
  }

  it should "stream the output of echo and report its exit code" in {
    assume(!isWindowsHost, "POSIX echo")
    val (channel, done) = run(command("echo hi"))
    val response        = assertRan(channel, done, 0)
    channel.stdout shouldBe "hi\n"
    response.stdout shouldBe "hi\n"
  }

  it should "pass quoted arguments as single argv entries, not shell words" in {
    assume(!isWindowsHost, "POSIX echo")
    val (channel, done) = run(command("echo 'a  b' \"c d\""))
    assertRan(channel, done, 0)
    channel.stdout shouldBe "a  b c d\n"
  }

  it should "stream ls and cat output from the workspace" in {
    assume(!isWindowsHost, "POSIX ls and cat")
    val (lsChannel, lsDone) = run(command("ls"))
    assertRan(lsChannel, lsDone, 0)
    lsChannel.stdout should include("notes.txt")

    val (catChannel, catDone) = run(command("cat notes.txt"))
    assertRan(catChannel, catDone, 0)
    catChannel.stdout shouldBe "alpha\nbeta\n"
  }

  it should "report grep's exit codes for a match and for no match" in {
    assume(!isWindowsHost, "POSIX grep")
    val (hit, hitDone) = run(command("grep beta notes.txt"))
    assertRan(hit, hitDone, 0)
    hit.stdout shouldBe "beta\n"

    val (miss, missDone) = run(command("grep zzz notes.txt"))
    assertRan(miss, missDone, 1)
    miss.stdout shouldBe empty
  }

  it should "run in a working directory inside the workspace and accept a locale variable" in {
    assume(!isWindowsHost, "POSIX ls")
    Files.createDirectories(root.resolve("sub"))
    Files.write(root.resolve("sub").resolve("inner.txt"), "x".getBytes(StandardCharsets.UTF_8))
    val (channel, done) = run(command("ls", workingDirectory = Some("sub"), environment = Some(Map("LANG" -> "C"))))
    assertRan(channel, done, 0)
    channel.stdout.trim shouldBe "inner.txt"
  }

  it should "give the command the null device as stdin, so cat with no operands ends at once" in {
    assume(!isWindowsHost, "POSIX cat")
    // With an open stdin pipe, cat would run until the timeout and report exit -1; exit 0 is the signal.
    val (channel, done) = run(command("cat", timeout = Some(20.seconds)))
    assertRan(channel, done, 0)
    channel.stdout shouldBe empty
  }

  it should "apply the sandbox's default timeout when the client sends none" in {
    assume(!isWindowsHost, "POSIX tail")
    val config          = Permissive.copy(defaultCommandTimeout = 1.second)
    val started         = System.nanoTime()
    val (channel, done) = run(command("tail -f notes.txt", timeout = None), config)
    val elapsed         = (System.nanoTime() - started).nanos
    done.exitCode shouldBe -1
    channel.responses.map(_.exitCode) shouldBe Seq(-1)
    // and says why: exit -1 alone does not
    channel.responses.head.stderr should include("timed out after 1s")
    elapsed should be < 15.seconds
  }

  it should "time a command out on a pool with no thread to spare for its output readers" in {
    assume(!isWindowsHost, "POSIX tail")
    // one task at a time, another only while the running one is inside `blocking`: the global pool when it is full
    val threads = Executors.newCachedThreadPool()
    val permit  = new Semaphore(1)
    val lending = new BlockContext {
      override def blockOn[T](thunk: => T)(implicit permission: CanAwait): T = {
        permit.release()
        try thunk
        finally permit.acquire()
      }
    }
    val fullPool = ExecutionContext.fromExecutor { task =>
      threads.execute { () =>
        permit.acquire()
        try BlockContext.withBlockContext(lending)(task.run())
        finally permit.release()
      }
    }

    val channel  = new FakeChannel
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)(fullPool)
    val cmd      = command("tail -f notes.txt", timeout = Some(500.millis))
    executor.execute(cmd, channel.owner, channel.send)
    val done = Try(Await.result(channel.completed.future, 10.seconds))
    // not timed out when its readers keep the watcher from starting: then it is stopped here
    if (done.isFailure) executor.cancel(cmd.commandId, channel.owner, channel.send)
    threads.shutdown()
    done.map(_.exitCode).toOption shouldBe Some(-1)
  }

  it should "time a command out by its monotonic clock, whatever the wall clock does" in {
    assume(!isWindowsHost, "POSIX tail")
    val ahead   = new AtomicLong(0L)
    val channel = new FakeChannel
    val executor =
      new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L, () => System.nanoTime() + ahead.get())
    val cmd = command("tail -f notes.txt", timeout = Some(60.seconds))
    executor.execute(cmd, channel.owner, channel.send)
    val deadline = System.nanoTime() + 30.seconds.toNanos
    while (!executor.registry.tracked(channel.owner, cmd.commandId) && System.nanoTime() < deadline) Thread.sleep(20)

    // two minutes pass on the runner's clock and none on the wall clock: the timeout and the duration follow the former
    ahead.set(2.minutes.toNanos)
    val done = Await.result(channel.completed.future, 30.seconds)
    done.exitCode shouldBe -1
    channel.responses.head.stderr should include("timed out after 60s")
    done.duration should be >= 2.minutes
  }

  it should "cancel a running command and acknowledge it as exit 143" in {
    assume(!isWindowsHost, "POSIX tail")
    val channel  = new FakeChannel
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)
    val cmd      = command("tail -f notes.txt", timeout = Some(60.seconds))
    executor.execute(cmd, channel.owner, channel.send)

    val deadline = System.nanoTime() + 30.seconds.toNanos
    while (!executor.registry.tracked(channel.owner, cmd.commandId) && System.nanoTime() < deadline) Thread.sleep(20)
    withClue(s"messages ${channel.all}: ") {
      executor.registry.tracked(channel.owner, cmd.commandId) shouldBe true
    }
    val process = executor.registry.find(channel.owner, cmd.commandId).get.process

    executor.cancel(cmd.commandId, channel.owner, channel.send)
    // A cancellation that did not stop it would end at the 60 s timeout as exit -1, after this wait gives up;
    // exit 143 is the signal, so the wait is only a backstop.
    val done = Await.result(channel.completed.future, 30.seconds)
    done.exitCode shouldBe 143
    process.isAlive shouldBe false
  }

  it should "answer a cancellation for an unknown command with UNKNOWN_COMMAND_ID" in {
    val channel  = new FakeChannel
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)
    executor.cancel("no-such-command", channel.owner, channel.send)
    executor.cancel("no-such-command", new Object, channel.send)
    channel.all shouldBe Seq.fill(2)(
      ErrorMessage("No running command found for id no-such-command", "UNKNOWN_COMMAND_ID", Some("no-such-command"))
    )
  }

  it should "answer a cancellation that comes after the command exited, but before its response, with nothing (#3412)" in {
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)
    val cmd      = command("cat notes.txt")
    val channel  = new FakeChannel
    // the first output chunk is held until the cancellation has been answered: the response cannot go before it
    val hold = new java.util.concurrent.CountDownLatch(1)
    val held = new java.util.concurrent.atomic.AtomicBoolean(false)
    val send: WebSocketMessage => Unit = {
      case m: StreamingOutputMessage if held.compareAndSet(false, true) =>
        hold.await(30, java.util.concurrent.TimeUnit.SECONDS)
        channel.send(m)
      case m => channel.send(m)
    }
    executor.execute(cmd, channel.owner, send)
    val deadline = System.nanoTime() + 30.seconds.toNanos
    // the process has exited, and the registry released it, while the response is still to come
    while ((!held.get() || executor.registry.tracked(channel.owner, cmd.commandId)) && System.nanoTime() < deadline)
      Thread.sleep(10)
    executor.registry.tracked(channel.owner, cmd.commandId) shouldBe false
    executor.cancel(cmd.commandId, channel.owner, channel.send)
    hold.countDown()
    val done = Await.result(channel.completed.future, 30.seconds)
    withClue(s"messages ${channel.all}: ") {
      done.exitCode shouldBe 0
      channel.responses.map(_.exitCode) shouldBe Seq(0)
      channel.all.collect { case e: ErrorMessage => e } shouldBe empty
    }
  }

  it should "never start a command its own client cancelled before it was registered, and only that client's" in {
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)
    val (mine, theirs) = (
      new EarlyCancellations(),
      new EarlyCancellations()
    )
    val cmd     = command("echo should-not-run")
    val channel = new FakeChannel
    executor.cancel(cmd.commandId, channel.owner, channel.send, Some(mine))
    theirs.remove(cmd.commandId) shouldBe false
    // another client's command with the same id is not touched
    val other = new FakeChannel
    executor.execute(cmd, other.owner, other.send, () => true, theirs)
    Await.result(other.completed.future, 30.seconds).exitCode shouldBe 0
    // this client's command never starts: acknowledged as a cancellation
    executor.execute(cmd, channel.owner, channel.send, () => true, mine)
    Await.result(channel.completed.future, 30.seconds).exitCode shouldBe 143
    channel.started shouldBe empty
  }

  it should "stop a command it cannot announce, and give its gate permit back when the process exits" in {
    assume(!isWindowsHost)
    Files.write(root.resolve("follow-gate.txt"), "x\n".getBytes(StandardCharsets.UTF_8))
    val workspace = new WorkspaceAgentInterfaceImpl(
      root.toString,
      isWindowsHost,
      Some(Permissive),
      gateWait = 5.seconds
    )
    val executor = new WebSocketCommandExecutor(workspace, 1024L * 1024L)
    val owner    = new Object
    // the socket fails as the command is announced
    val send: WebSocketMessage => Unit = {
      case _: CommandStartedMessage => throw new java.io.IOException("socket closed")
      case _                        => ()
    }
    val cmd = command("tail -f follow-gate.txt", timeout = Some(60.seconds))
    executor.execute(cmd, owner, send)
    // killed, it leaves the registry only once it has exited
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while (executor.registry.tracked(owner, cmd.commandId) && System.nanoTime() < deadline) Thread.sleep(20)
    executor.registry.tracked(owner, cmd.commandId) shouldBe false
    // the gate is free again once the killed process has exited: a file mutation gets it well within its wait
    workspace.writeFile("after-gate.txt", "x", expectedHash = Some("absent")).success shouldBe true
  }

  "EarlyCancellations" should "keep each cancellation for its window, then forget it, and record none past its capacity" in {
    var now   = 0L
    val early = new EarlyCancellations(window = 10.seconds, capacity = 2, clock = () => now)
    early.add("a")
    early.add("b")
    early.full shouldBe true
    // past the bound nothing is recorded: the caller disconnects the client instead of dropping a cancellation
    early.add("c") shouldBe false
    early.remove("c") shouldBe false
    now += 11.seconds.toNanos
    early.full shouldBe false // aged out: no command waits that long
    early.remove("a") shouldBe false
  }

  "WebSocketCommandExecutor" should "never start a command whose connection closed before it was registered" in {
    val executor = new WebSocketCommandExecutor(interfaceFor(Permissive), 1024L * 1024L)
    val channel  = new FakeChannel
    executor.execute(command("echo should-not-run"), channel.owner, channel.send, () => false)
    Await.result(channel.completed.future, 30.seconds).exitCode shouldBe 143
    channel.started shouldBe empty
  }
}
