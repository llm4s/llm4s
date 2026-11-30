package org.llm4s.workspace

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.{ ClientHandshake, ServerHandshakeBuilder }
import org.java_websocket.server.WebSocketServer
import org.llm4s.shared._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default._

import java.net.InetSocketAddress
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.{ Success, Try }

/**
 * How `ContainerisedWorkspace` starts, loses and removes its container (#3046, #3053), without Docker: a fake `docker`
 * CLI that records what it is asked, and a fake runner that checks the handshake's token as the real one does.
 */
class ContainerisedWorkspaceLifecycleSpec extends AnyFlatSpec with Matchers {

  /** Records every docker call; `run` answers `runResult`, `rm -f` answers `rmResult`, and `stop` succeeds. */
  private class FakeDocker(runResult: Try[(Int, String, String)], rmResult: Try[(Int, String, String)])
      extends ContainerisedWorkspace.DockerCli {
    val calls = new ConcurrentLinkedQueue[(Seq[String], Map[String, String])]()
    def run(args: Seq[String], environment: Map[String, String]): Try[(Int, String, String)] = {
      calls.add(args -> environment)
      args.drop(1).headOption match {
        case Some("run") => runResult
        case Some("rm")  => rmResult
        case _           => Success((0, "", ""))
      }
    }
    def commands: Seq[Seq[String]] = calls.asScala.toSeq.map(_._1)
    def token: Option[String] = calls.asScala
      .collectFirst { case (a, env) if a(1) == "run" => env }
      .flatMap(_.get(RunnerHandshake.TokenEnvVar))
  }

  /**
   * A runner on `port` that opens a handshake only with `token()` and no Origin, answers `GetWorkspaceInfo` and,
   * unless `silent`, heartbeats.
   */
  final private class FakeRunner(port: Int, token: () => Option[String])
      extends WebSocketServer(new InetSocketAddress("127.0.0.1", port)) {
    val opened  = new AtomicInteger(0)
    val refused = new AtomicInteger(0)
    val origins = new AtomicInteger(0)
    val silent  = new AtomicBoolean(false)
    val started = new CountDownLatch(1)
    val current = new AtomicReference[WebSocket]()
    val writes  = new AtomicInteger(0)
    // the protocol version GetWorkspaceInfo answers with; and whether a command is answered with JSON this client
    // cannot parse (a newer runner's response)
    val protocol = new AtomicInteger(WorkspaceProtocol.Version)
    val garble   = new AtomicBoolean(false)
    val cancels  = new ConcurrentLinkedQueue[String]()
    // a cancel that arrives after the command exited, before its response: an older runner answers it
    // UNKNOWN_COMMAND_ID, then sends the command's real response (#3412)
    val lateCancel = new AtomicBoolean(false)
    // counted down when an execute command arrives: the runner has it, and holds it until it is cancelled
    val executing = new CountDownLatch(1)
    setReuseAddr(true)

    override def onWebsocketHandshakeReceivedAsServer(
      conn: WebSocket,
      draft: Draft,
      request: ClientHandshake
    ): ServerHandshakeBuilder = {
      if (request.hasFieldValue("Origin")) origins.incrementAndGet(): Unit
      val headers = Map(RunnerHandshake.AuthorizationHeader -> Seq(request.getFieldValue("Authorization")))
        .filter(_._2.exists(_.nonEmpty)) ++
        (if (request.hasFieldValue("Origin")) Map("Origin" -> Seq(request.getFieldValue("Origin"))) else Map.empty)
      val ok = token().exists(t => RunnerHandshake.check(t, headers).isRight)
      if (!ok) {
        refused.incrementAndGet()
        throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "refused")
      }
      super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
    }

    def onOpen(conn: WebSocket, handshake: ClientHandshake): Unit = {
      opened.incrementAndGet()
      current.set(conn)
    }
    def onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean): Unit = ()
    def onError(conn: WebSocket, ex: Exception): Unit                              = ()
    def onStart(): Unit                                                            = started.countDown()

    def onMessage(conn: WebSocket, message: String): Unit =
      read[WebSocketMessage](message) match {
        case HeartbeatMessage(_) if !silent.get() =>
          conn.send(write[WebSocketMessage](HeartbeatResponseMessage(System.currentTimeMillis())))
        case CommandMessage(_: WriteFileCommand) =>
          // the connection drops with the write in flight: whether it committed is unknown to the client
          writes.incrementAndGet()
          conn.close(CloseFrame.GOING_AWAY, "dropped")
        case CommandMessage(cmd: GetWorkspaceInfoCommand) if garble.get() =>
          conn.send(
            s"""{"$$type":"org.llm4s.shared.ResponseMessage","response":{"$$type":"NewResponse","commandId":"${cmd.commandId}"}}"""
          )
        case CommandMessage(cmd: GetWorkspaceInfoCommand) =>
          val info = GetWorkspaceInfoResponse(
            cmd.commandId,
            "/workspace",
            Nil,
            WorkspaceLimits(1L, 1, 1, 1L),
            protocolVersion = protocol.get(),
            runnerVersion = Some("9.9.9")
          )
          conn.send(write[WebSocketMessage](ResponseMessage(info)))
        case CommandMessage(_: ExecuteCommandCommand) =>
          executing.countDown()
        case CancelCommandMessage(id) if lateCancel.get() =>
          cancels.add(id)
          conn.send(
            write[WebSocketMessage](
              ErrorMessage(s"No running command found for id $id", "UNKNOWN_COMMAND_ID", Some(id))
            )
          )
          conn.send(write[WebSocketMessage](ResponseMessage(ExecuteCommandResponse(id, "out", "", 0, false, 5.millis))))
        case CancelCommandMessage(id) =>
          // what the runner does: the command is killed, and its response is exit 143
          cancels.add(id)
          conn.send(write[WebSocketMessage](ResponseMessage(ExecuteCommandResponse(id, "", "", 143, false, 0.millis))))
        case _ => ()
      }

    def startAndWait(): Unit = { start(); started.await(10, TimeUnit.SECONDS): Unit }
  }

  private def freePort(): Int = {
    val s = new java.net.ServerSocket(0)
    val p = s.getLocalPort
    s.close()
    p
  }

  private class TestWorkspace(port: Int, fake: FakeDocker, dir: String)
      extends ContainerisedWorkspace(dir, "img", port) {
    override private[workspace] def docker: ContainerisedWorkspace.DockerCli = fake
    override private[workspace] def heartbeatInterval: FiniteDuration        = 100.millis
    override private[workspace] def heartbeatResponseTimeout: FiniteDuration = 1.second
    override private[workspace] def reconnectDelays: Seq[FiniteDuration]     = Seq(0.millis, 100.millis, 200.millis)
  }

  private def tempDir(): String = java.nio.file.Files.createTempDirectory("ws-lifecycle").toString

  private def eventually(what: String)(cond: => Boolean): Unit = {
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while (!cond && System.nanoTime() < deadline) Thread.sleep(20)
    withClue(what)(cond shouldBe true)
  }

  "A failed docker run" should "remove the container it may have left, and start nothing" in {
    val fake = new FakeDocker(Success((125, "", "port is already allocated")), Success((0, "", "")))
    val ws   = new TestWorkspace(freePort(), fake, tempDir())
    ws.startContainer() shouldBe false
    fake.commands.map(_.take(3)) should contain(Seq("docker", "rm", "-f"))
    fake.commands.last shouldBe Seq("docker", "rm", "-f", ws.containerName)
    // nothing runs on: a later call is a typed refusal, not a RuntimeException
    val e = intercept[WorkspaceAgentException](ws.getWorkspaceInfo())
    e.code shouldBe "WORKSPACE_NOT_RUNNING"
  }

  "stopContainer" should "remove the container even when docker stop fails, and count one already gone as removed" in {
    val fake = new FakeDocker(Success((125, "", "")), Success((1, "", "Error: No such container: x")))
    val ws   = new TestWorkspace(freePort(), fake, tempDir())
    ws.stopContainer() shouldBe true
    fake.commands.map(_.take(3)) should contain(Seq("docker", "rm", "-f"))
    val failing = new FakeDocker(Success((0, "", "")), Success((1, "", "Error: permission denied")))
    new TestWorkspace(freePort(), failing, tempDir()).stopContainer() shouldBe false
  }

  "A started workspace" should "pass its token by environment, not on the command line, and send it on the handshake" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.startContainer() shouldBe true
      val token = fake.token.getOrElse(fail("no token in docker's environment"))
      token.length should be >= RunnerHandshake.MinTokenLength
      fake.commands.flatten.exists(_.contains(token)) shouldBe false
      runner.origins.get() shouldBe 0
      ws.getWorkspaceInfo().root shouldBe "/workspace"
      // a second start is refused, and leaves the running container alone
      ws.start().isLeft shouldBe true
      fake.commands.count(_.take(2) == Seq("docker", "run")) shouldBe 1
      fake.commands.exists(_.take(2) == Seq("docker", "rm")) shouldBe false
      ws.getWorkspaceInfo().root shouldBe "/workspace"
      // read only after a reply on the connection (#3171): the server queues its handshake response before it calls
      // onOpen, so the client can be open before `opened` counts it; a message is handled on the connection's own
      // worker after onOpen, so its reply means onOpen has run
      runner.opened.get() shouldBe 1
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "reconnect after the runner drops the connection (a long pause of this JVM)" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.startContainer() shouldBe true
      // the runner's onOpen can follow the client's open (#3171): wait for the connection it holds
      eventually("the runner's side of the connection open")(runner.current.get() != null)
      // what the runner's heartbeat timeout does
      runner.current.get().close(CloseFrame.NORMAL, "Heartbeat timeout")
      ws.getWorkspaceInfo().root shouldBe "/workspace"
      runner.opened.get() should be >= 2
      runner.refused.get() shouldBe 0
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "drop and reconnect a connection whose heartbeats the runner stops answering" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.startContainer() shouldBe true
      runner.silent.set(true)
      eventually("a second connection after the heartbeats went unanswered")(runner.opened.get() >= 2)
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "remove the container and fail typed when the runner is gone for good" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    ws.startContainer() shouldBe true
    runner.stop(1000)
    intercept[WorkspaceAgentException](ws.getWorkspaceInfo()).code shouldBe "WORKSPACE_UNAVAILABLE"
    eventually("the container removed")(fake.commands.contains(Seq("docker", "rm", "-f", ws.containerName)))
    intercept[WorkspaceAgentException](ws.getWorkspaceInfo()).code shouldBe "WORKSPACE_UNAVAILABLE"
    // a stop by the caller afterwards is still a plain stop
    ws.stopContainer() shouldBe true
  }

  it should "give up on a runner that accepts connections but never answers a heartbeat" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.startContainer() shouldBe true
      runner.silent.set(true)
      eventually("the container removed")(fake.commands.contains(Seq("docker", "rm", "-f", ws.containerName)))
      runner.opened.get() should be <= 4 // the first connection and at most three reconnections
      intercept[WorkspaceAgentException](ws.getWorkspaceInfo()).code shouldBe "WORKSPACE_UNAVAILABLE"
    } finally runner.stop(1000)
  }

  it should "fail a file change in flight when the connection drops, never sending it twice, and carry on" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.startContainer() shouldBe true
      intercept[WorkspaceAgentException](ws.writeFile("f.txt", "x")).code shouldBe "CONNECTION_CLOSED"
      runner.writes.get() shouldBe 1
      ws.getWorkspaceInfo().root shouldBe "/workspace"
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  "start()" should "say why docker run failed, with its exit code and standard error (#3063)" in {
    val fake = new FakeDocker(Success((125, "", "Unable to find image 'img:latest' locally")), Success((0, "", "")))
    val ws   = new TestWorkspace(freePort(), fake, tempDir())
    val err  = ws.start().fold(identity, _ => fail("started"))
    err.message should include("exit 125")
    err.message should include("Unable to find image")
    fake.commands.last shouldBe Seq("docker", "rm", "-f", ws.containerName)
  }

  it should "refuse a config Docker or the runner would refuse, before running docker at all" in {
    val fake = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val ws = new ContainerisedWorkspace(
      tempDir(),
      "img",
      freePort(),
      options = ContainerOptions().withPidsLimit(0)
    ) {
      override private[workspace] def docker: ContainerisedWorkspace.DockerCli = fake
    }
    ws.start().fold(identity, _ => fail("started")).message should include("pidsLimit")
    fake.commands.exists(_.take(2) == Seq("docker", "run")) shouldBe false
  }

  it should "refuse a runner of another protocol version, naming both, and remove its container (#3063)" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.protocol.set(0) // a runner from before the version
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      val err = ws.start().fold(identity, _ => fail("started"))
      err shouldBe a[org.llm4s.error.ConfigurationError]
      err.message should include("protocol 0")
      err.message should include(s"protocol ${WorkspaceProtocol.Version}")
      err.message should include("llm4s 9.9.9")
      fake.commands.last shouldBe Seq("docker", "rm", "-f", ws.containerName)
      intercept[WorkspaceAgentException](ws.getWorkspaceInfo()).code shouldBe "WORKSPACE_NOT_RUNNING"
    } finally runner.stop(1000)
  }

  it should "fail a command at once, not at its timeout, when the runner's response cannot be read (#3063)" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.start() shouldBe Right(())
      runner.garble.set(true)
      val began = System.nanoTime()
      intercept[WorkspaceAgentException](ws.getWorkspaceInfo()).code shouldBe "PARSE_ERROR"
      (System.nanoTime() - began).nanos should be < 5.seconds
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "read back the port Docker chose when hostPort is 0 (#3063)" in {
    val port = freePort()
    val fake = new FakeDocker(Success((0, "id", "")), Success((0, "", ""))) {
      override def run(args: Seq[String], environment: Map[String, String]): Try[(Int, String, String)] =
        if (args.take(2) == Seq("docker", "port")) {
          calls.add(args -> environment); Success((0, s"127.0.0.1:$port\n", ""))
        } else super.run(args, environment)
    }
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(0, fake, tempDir())
    try {
      ws.port shouldBe None
      ws.start() shouldBe Right(())
      ws.port shouldBe Some(port)
      fake.commands should contain(Seq("docker", "port", ws.containerName, "8080/tcp"))
      fake.commands.collectFirst { case a if a(1) == "run" => a }.get.sliding(2).toSeq should contain(
        Seq("-p", "127.0.0.1::8080")
      )
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "give up after the startup timeout, saying so, and stop early when the container has exited (#3063)" in {
    val port = freePort() // nothing listens
    val fake = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val ws = new ContainerisedWorkspace(
      tempDir(),
      "img",
      port,
      options = ContainerOptions().withStartupTimeout(1.second)
    ) {
      override private[workspace] def docker: ContainerisedWorkspace.DockerCli = fake
    }
    val began = System.nanoTime()
    val err   = ws.start().fold(identity, _ => fail("started"))
    err.message should include("within 1 second")
    (System.nanoTime() - began).nanos should be < 10.seconds

    val exited = new FakeDocker(Success((0, "id", "")), Success((0, "", ""))) {
      override def run(args: Seq[String], environment: Map[String, String]): Try[(Int, String, String)] =
        args.take(2) match {
          case Seq("docker", "inspect") => Success((1, "", "Error: No such object: x"))
          case Seq("docker", "logs")    => Success((0, "", "llm4s-entrypoint: refused"))
          case _                        => super.run(args, environment)
        }
    }
    val gone = new ContainerisedWorkspace(tempDir(), "img", port) {
      override private[workspace] def docker: ContainerisedWorkspace.DockerCli = exited
    }
    val began2 = System.nanoTime()
    val why    = gone.start().fold(identity, _ => fail("started"))
    why.message should include("exited while starting")
    why.message should include("llm4s-entrypoint: refused")
    (System.nanoTime() - began2).nanos should be < 15.seconds
  }

  "cancelCommand" should "cancel a running command by its id, which then returns the runner's answer (#3063)" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.start() shouldBe Right(())
      ws.cancelCommand("nothing-running") shouldBe false
      val result = new AtomicReference[Option[ExecuteCommandResponse]](None)
      val t = new Thread(() =>
        result.set(Some(ws.executeCommandWithStreaming("sleep 600", timeout = Some(10.minutes), commandId = "c-1")))
      )
      t.setDaemon(true)
      t.start()
      // once the runner holds the command (not a poll: cancelCommand is no condition to retry, it sends a cancel)
      withClue("the runner received the command")(runner.executing.await(10, TimeUnit.SECONDS) shouldBe true)
      ws.cancelCommand("c-1") shouldBe true
      t.join(10000)
      result.get().map(_.exitCode) shouldBe Some(143)
      runner.cancels.asScala.toSeq should contain("c-1")
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  it should "keep the command's real result when the runner answers a late cancel UNKNOWN_COMMAND_ID (#3412)" in {
    val port   = freePort()
    val fake   = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    val runner = new FakeRunner(port, () => fake.token)
    runner.lateCancel.set(true)
    runner.startAndWait()
    val ws = new TestWorkspace(port, fake, tempDir())
    try {
      ws.start() shouldBe Right(())
      val result = new AtomicReference[Option[Try[ExecuteCommandResponse]]](None)
      val t = new Thread(() =>
        result.set(
          Some(Try(ws.executeCommandWithStreaming("cat notes.txt", timeout = Some(1.minute), commandId = "c-2")))
        )
      )
      t.setDaemon(true)
      t.start()
      withClue("the runner received the command")(runner.executing.await(10, TimeUnit.SECONDS) shouldBe true)
      ws.cancelCommand("c-2") shouldBe true
      t.join(10000)
      result.get().map(_.map(r => (r.exitCode, r.stdout))) shouldBe Some(Success((0, "out")))
    } finally {
      ws.close()
      runner.stop(1000)
    }
  }

  "The fake runner" should "refuse a handshake without the token, as the real one does" in {
    val port   = freePort()
    val runner = new FakeRunner(port, () => Some(RunnerHandshake.newToken()))
    runner.startAndWait()
    val fake = new FakeDocker(Success((0, "id", "")), Success((0, "", "")))
    // the workspace's own token is not the runner's: no connection opens, and the container is removed
    val ws = new TestWorkspace(port, fake, tempDir()) {
      override private[workspace] def reconnectDelays = Seq(0.millis)
    }
    try {
      // startup retries ten times a second apart; enough to see the first refusals
      val result = new java.util.concurrent.atomic.AtomicReference[Option[Boolean]](None)
      val t      = new Thread(() => result.set(Some(ws.startContainer())))
      t.setDaemon(true)
      t.start()
      eventually("a refused handshake")(runner.refused.get() >= 1)
      runner.opened.get() shouldBe 0
      ws.stopContainer(): Unit
      t.join(15000)
      result.get() shouldBe Some(false)
    } finally runner.stop(1000)
  }
}
