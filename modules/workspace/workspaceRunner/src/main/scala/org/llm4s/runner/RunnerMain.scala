// scalafix:off DisableSyntax.NoSystemGetenv
package org.llm4s.runner

import org.llm4s.shared._
import org.slf4j.LoggerFactory
import upickle.default._

import java.nio.file.{ Files, Paths }
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{ ConcurrentHashMap, Executors, ScheduledExecutorService, TimeUnit }
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.{ Failure, Success, Try }

/**
 * WebSocket-based Workspace Runner service using Cask's native WebSocket support.
 *
 * This replaces the HTTP-based RunnerMain with a WebSocket implementation that:
 * - Handles commands asynchronously without blocking threads
 * - Provides real-time streaming of command output
 * - Supports heartbeat mechanism over the same connection
 * - Eliminates the threading issues of the HTTP version
 * - Supports command cancellation via CancelCommandMessage
 * - Tracks processes per-client for proper isolation
 */
object RunnerMain extends cask.MainRoutes {

  private val logger                        = LoggerFactory.getLogger(getClass)
  private val executor                      = Executors.newCachedThreadPool()
  implicit private val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)

  // Get workspace path from environment variable or use default
  private val workspacePath = Option(System.getenv("WORKSPACE_PATH")).getOrElse("/workspace")

  // Detect host OS once and pass into the workspace interface (edge of configuration)
  private val isWindows: Boolean = System.getProperty("os.name").contains("Windows")

  // Resolve sandbox config:
  // - WORKSPACE_SANDBOX_CONFIG, a whole config as JSON (validated), replaces the profile; setting both fails fast
  // - If WORKSPACE_SANDBOX_PROFILE is not set or empty -> default to permissive (backwards compatible)
  // - If set to a known profile name -> use that profile (validated)
  // - If set to an unknown name -> log error and fail fast (do NOT silently weaken sandbox)
  // - WORKSPACE_EXTRA_COMMANDS, when set, adds programs to that profile's allowlist; a name that is not a bare
  //   program name, is a batch file, a shell, an interpreter or a launcher, fails fast too, as does any name with the
  //   locked profile, which runs no command (#1761)
  private val sandboxConfig: Option[WorkspaceSandboxConfig] = {
    val rawExtra = Option(System.getenv(WorkspaceSandboxConfig.ExtraCommandsEnvVar)).map(_.trim).filter(_.nonEmpty)
    rawExtra match {
      case None => profileConfig
      case Some(names) =>
        profileConfig.getOrElse(WorkspaceSandboxConfig.Permissive).withExtraCommands(names) match {
          case Right(cfg) =>
            logger.info(s"${WorkspaceSandboxConfig.ExtraCommandsEnvVar} adds to the allowlist: $names")
            Some(cfg)
          case Left(msg) =>
            logger.error(s"Invalid ${WorkspaceSandboxConfig.ExtraCommandsEnvVar} value: $msg")
            throw new IllegalArgumentException(msg)
        }
    }
  }

  private def profileConfig: Option[WorkspaceSandboxConfig] = {
    val rawProfile = Option(System.getenv("WORKSPACE_SANDBOX_PROFILE")).map(_.trim).filter(_.nonEmpty)
    val rawJson    = Option(System.getenv(WorkspaceSandboxConfig.ConfigEnvVar)).map(_.trim).filter(_.nonEmpty)

    (rawJson, rawProfile) match {
      case (Some(_), Some(_)) =>
        val msg = s"Set ${WorkspaceSandboxConfig.ConfigEnvVar} or WORKSPACE_SANDBOX_PROFILE, not both"
        logger.error(msg)
        throw new IllegalArgumentException(msg)

      case (Some(json), None) =>
        WorkspaceSandboxConfig.fromJson(json) match {
          case Right(cfg) => Some(cfg)
          case Left(msg) =>
            logger.error(msg)
            throw new IllegalArgumentException(msg)
        }

      case (None, None) =>
        None // let WorkspaceAgentInterfaceImpl apply default Permissive

      case (None, Some(value)) =>
        WorkspaceSandboxConfig.fromProfileName(value) match {
          case Right(cfg) =>
            WorkspaceSandboxConfig.validate(cfg) match {
              case Right(_) => Some(cfg)
              case Left(err) =>
                logger.error(s"Invalid WORKSPACE_SANDBOX_PROFILE config: $err; using permissive")
                None
            }

          case Left(msg) =>
            logger.error(s"Invalid WORKSPACE_SANDBOX_PROFILE value: $msg")
            throw new IllegalArgumentException(msg)
        }
    }
  }

  // The container's token (#3046): every WebSocket handshake must carry it. No token, no runner: an open port that
  // anyone on the host (or a web page, through ws://localhost) could drive is never started.
  private val token: String =
    RunnerHandshake.tokenFrom(Option(System.getenv(RunnerHandshake.TokenEnvVar))) match {
      case Right(t) => t
      case Left(msg) =>
        logger.error(msg)
        throw new IllegalArgumentException(msg)
    }

  // How long the runner waits with no client connected before it exits (#3053), so a container whose client died
  // does not run on with its port published and the host directory mounted
  private val idleTimeout: Option[scala.concurrent.duration.FiniteDuration] =
    IdleExit.timeoutFrom(Option(System.getenv(RunnerHandshake.IdleTimeoutEnvVar))) match {
      case Right(t) => t
      case Left(msg) =>
        logger.error(msg)
        throw new IllegalArgumentException(msg)
    }
  private val idleExit = new IdleExit(idleTimeout, monotonicMillis())
  private val exiting  = new java.util.concurrent.atomic.AtomicBoolean(false)

  // Initialize workspace interface
  private val workspaceInterface = new WorkspaceAgentInterfaceImpl(workspacePath, isWindows, sandboxConfig)

  // said once, at startup: whether execute commands are kernel-confined here (design §4.39)
  Confiner.platform() match {
    case Some(c) =>
      c.protections() match {
        case Right(p) =>
          logger.info(s"Commands are confined by ${c.helper} (${p.describe}; seccomp when networkAllowed=false)")
        case Left(reason) =>
          logger.warn(
            s"Commands are confined by ${c.helper}, which cannot report its protections here: $reason. A command " +
              "it cannot confine is refused SANDBOX_UNAVAILABLE (design §4.39)"
          )
      }
      if (!c.sharedTmp)
        logger.warn(
          "This JVM does not run with both -XX:+DisableAttachMechanism and -XX:+PerfDisableSharedMem, so commands " +
            "are not granted /tmp: JVM tools that write there (sbt) fail confined. Start the runner with both flags " +
            "and java.io.tmpdir outside /tmp (the image does) (design §4.39)"
        )
      // whether each command gets a cgroup of its own, so a daemon it starts cannot outlive it (#2008)
      // and whether it can carry the sandbox's per-command limits (#3379): a warning when they are set and cannot be
      val limits = CommandLimits.of(sandboxConfig.getOrElse(WorkspaceSandboxConfig.Permissive))
      CommandCgroups.platform match {
        case Right(cg) if cg.refusal(limits).isEmpty => logger.info(CommandCgroups.report(CommandCgroups.platform))
        case _                                       => logger.warn(CommandCgroups.report(CommandCgroups.platform))
      }
    case None =>
      logger.warn("Not on Linux: commands run unconfined; only the command policy applies (design §4.39)")
      if (sandboxConfig.exists(_.hasCommandLimits))
        logger.warn("Not on Linux: the sandbox's per-command limits are not applied (#3379)")
  }

  // said once, at startup: whether the container itself has egress (#870); the image's entry point sets
  // LLM4S_EGRESS=blocked once it has taken it away
  if (!sandboxConfig.getOrElse(WorkspaceSandboxConfig.Permissive).networkAllowed) {
    if (Option(System.getenv("LLM4S_EGRESS")).contains("blocked"))
      logger.info("The container has no egress: networkAllowed=false, and its firewall lets nothing out (#870)")
    else
      logger.warn(
        "networkAllowed=false, but the container can still open connections out: only commands are kept off the " +
          "network (seccomp, on Linux). Start the container with --cap-add NET_ADMIN -e LLM4S_NO_EGRESS=1 (as " +
          "ContainerisedWorkspace does) to block its egress (#870)"
      )
  }

  // Track active connections and their last heartbeat
  private val connections = new ConcurrentHashMap[cask.WsChannelActor, AtomicLong]()
  // Processes are the workspace's ProcessRegistry's alone, each owned by its client's channel (per-client isolation)
  // Per client, the cancellations of its commands not yet registered (waiting at the command gate): they never start.
  private val clientEarlyCancels = new ConcurrentHashMap[cask.WsChannelActor, EarlyCancellations]()
  private def earlyCancels(channel: cask.WsChannelActor): EarlyCancellations =
    clientEarlyCancels.computeIfAbsent(channel, _ => new EarlyCancellations())
  private val heartbeatExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

  // Constants
  private val HeartbeatTimeoutMs            = 30000L // 30 seconds timeout
  private val HeartbeatCheckIntervalSeconds = 10L

  // Heartbeat and idle times are measured on this clock, not the wall clock, so a clock change (an NTP step, a host
  // resuming from sleep) neither times out live connections nor holds off a timeout, as the client's side does.
  private def monotonicMillis(): Long = System.nanoTime() / 1000000L
  // Max captured output size per stream for final ExecuteCommandResponse payload
  private val MaxOutputSize = 1024L * 1024L // 1MB per stream

  private val commandExecutor = new WebSocketCommandExecutor(workspaceInterface, MaxOutputSize)(ec)

  // 0.0.0.0 inside the container, so Docker can forward the published port to it. The client publishes that port on
  // the host's loopback only (127.0.0.1:<hostPort>), and every handshake must carry the token (#3046).
  override def host: String = "0.0.0.0"

  /**
   * Root endpoint that provides basic information about the service.
   */
  @cask.get("/")
  def root(): String = "LLM4S WebSocket Runner service - connect via WebSocket at /ws"

  /**
   * WebSocket endpoint for workspace agent communication. A handshake without the container's token, or with an
   * `Origin` header (a browser's), is refused before any socket opens (#3046).
   */
  @cask.websocket("/ws")
  def websocketHandler(request: cask.Request): cask.WebsocketResult =
    // each inbound message bounded by what a write of the largest file allowed can take (#3413)
    RunnerAccess.guard(token, request)(BoundedWebSocket(maxInboundMessage) { channel =>
      logger.info(s"WebSocket connection opened")
      connections.put(channel, new AtomicLong(monotonicMillis()))

      cask.WsActor {
        case cask.Ws.Text(message) =>
          handleWebSocketMessage(channel, message)

        case cask.Ws.Close(code, reason) =>
          logger.info(s"WebSocket connection closed: code=$code, reason=$reason")
          disconnect(channel, "disconnect")

        case cask.Ws.ChannelClosed() =>
          // closed without a Close frame (a message over the bound, a dropped socket): the same cleanup
          disconnect(channel, "channel closed")

        case cask.Ws.Error(ex) =>
          // an error may end the socket with no Close after it: the same cleanup, so nothing of this client runs on
          logger.error(s"WebSocket error: ${ex.getMessage}", ex)
          disconnect(channel, "socket error")
      }
    })

  /**
   * Ends a client's connection: its commands waiting at the gate never start (it is no longer connected, and its early
   * cancellations go with it), and its running processes are killed through the registry - this client's only. A
   * process that survives the kill stays tracked until it exits.
   */
  private def disconnect(channel: cask.WsChannelActor, why: String): Unit = {
    // the connection first: from here on nothing of this client counts as connected
    connections.remove(channel): Unit
    clientEarlyCancels.remove(channel): Unit
    pendingRequests.forget(channel)
    logger.info(s"Killing the processes of a closed connection ($why)")
    workspaceInterface.processes.killOwner(channel)
  }

  private def handleWebSocketMessage(channel: cask.WsChannelActor, message: String): Unit = {
    logger.debug(s"Received WebSocket message: $message")

    // Update heartbeat timestamp for this connection
    Option(connections.get(channel)).foreach(_.set(monotonicMillis()))

    Try(read[WebSocketMessage](message)) match {
      case Success(msg) => handleMessage(channel, msg)
      case Failure(ex) =>
        logger.error(s"Failed to parse WebSocket message: ${ex.getMessage}", ex)
        // the command it was, when its JSON names one, is answered at once (#3063): a client newer than this runner
        // would otherwise wait out its timeout, and for a file change not know whether it ran (it did not)
        sendError(
          channel,
          s"The workspace runner (protocol ${WorkspaceProtocol.Version}" +
            s"${WorkspaceAgentInterfaceImpl.RunnerVersion.fold("")(v => s", llm4s $v")}) could not read this " +
            s"message, so did nothing with it: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}",
          "PARSE_ERROR",
          WorkspaceProtocol.commandIdOf(message)
        )
    }
  }

  private def handleMessage(channel: cask.WsChannelActor, message: WebSocketMessage): Unit =
    message match {
      case CommandMessage(command) =>
        handleCommand(channel, command)

      case CancelCommandMessage(commandId) =>
        // Only kill THIS client's process. Cancellation is acknowledged as command completion (exit 143).
        commandExecutor.cancel(
          commandId,
          channel,
          message => sendMessage(channel, message),
          Some(earlyCancels(channel)),
          () => {
            Try(channel.send(cask.Ws.Close(1008, "too many cancellations"))): Unit
            disconnect(channel, "too many cancellations of commands not yet started")
          }
        )

      case HeartbeatMessage(timestamp) =>
        logger.debug(s"Received heartbeat at timestamp $timestamp")
        sendMessage(channel, HeartbeatResponseMessage(System.currentTimeMillis()))

      case _ =>
        logger.warn(s"Unexpected message type received: ${message.getClass.getSimpleName}")
        sendError(channel, s"Unexpected message type: ${message.getClass.getSimpleName}", "INVALID_MESSAGE_TYPE")
    }

  /**
   * The largest inbound WebSocket message: a `writeFile` of the largest file this sandbox allows, JSON-escaped, and its
   * fields (#3413).
   */
  private lazy val maxInboundMessage: Long = BoundedWebSocket.maxTextBytes(
    math.min(
      sandboxConfig.getOrElse(WorkspaceSandboxConfig.Permissive).limits.maxFileSize,
      WorkspaceSandboxConfig.MaxFileSize
    )
  )

  /** Each connection's pending requests, bounded so a flood of them is not a thread apiece (#3413). */
  private val pendingRequests = new PendingRequests(PendingRequests.PerConnection, PendingRequests.Total)

  private def handleCommand(channel: cask.WsChannelActor, command: WorkspaceAgentCommand): Unit =
    if (!pendingRequests.tryAcquire(channel))
      sendMessage(
        channel,
        ResponseMessage(
          WorkspaceAgentErrorResponse(
            command.commandId,
            s"Too many requests pending on this connection (at most ${PendingRequests.PerConnection}, and " +
              s"${PendingRequests.Total} in all); this one was not run. Wait for some to finish (#3413)",
            "WORKSPACE_BUSY",
            None
          )
        )
      )
    else
      Future(runCommand(channel, command))(ec).onComplete(_ => pendingRequests.release(channel))(ec)

  private def runCommand(channel: cask.WsChannelActor, command: WorkspaceAgentCommand): Unit = {
    logger.debug(s"Processing command: ${command.getClass.getSimpleName} with ID: ${command.commandId}")
    command match {
      case cmd: ExecuteCommandCommand =>
        handleExecuteCommand(channel, cmd)
      case cmd: ExploreFilesCommand =>
        val result = scala.util
          .Try(
            workspaceInterface
              .exploreFiles(cmd.path, cmd.recursive, cmd.excludePatterns, cmd.maxDepth, cmd.returnMetadata)
              .copy(commandId = cmd.commandId)
          )
          .toEither
          .left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: ReadFileCommand =>
        val result = scala.util
          .Try(
            workspaceInterface
              .readFile(cmd.path, cmd.startLine, cmd.endLine)
              .copy(commandId = cmd.commandId)
          )
          .toEither
          .left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: WriteFileCommand =>
        val result = scala.util
          .Try(
            workspaceInterface
              .writeFile(cmd.path, cmd.content, cmd.mode, cmd.createDirectories, cmd.expectedHash)
              .copy(commandId = cmd.commandId)
          )
          .toEither
          .left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: ModifyFileCommand =>
        val result = scala.util
          .Try(
            workspaceInterface
              .modifyFile(cmd.path, cmd.operations)
              .copy(commandId = cmd.commandId)
          )
          .toEither
          .left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: SearchFilesCommand =>
        val result = scala.util
          .Try(
            workspaceInterface
              .searchFiles(cmd.paths, cmd.query, cmd.`type`, cmd.recursive, cmd.excludePatterns, cmd.contextLines)
              .copy(commandId = cmd.commandId)
          )
          .toEither
          .left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: FileSnapshotCommand =>
        val result = Try(
          workspaceInterface
            .fileSnapshot(cmd.path, cmd.includeContent, cmd.followLinks)
            .copy(commandId = cmd.commandId)
        ).toEither.left
          .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: DeleteFileCommand =>
        val result =
          Try(workspaceInterface.deleteFile(cmd.path, cmd.expectedHash).copy(commandId = cmd.commandId)).toEither.left
            .map(toErrorResponse(cmd.commandId))
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
      case cmd: GetWorkspaceInfoCommand =>
        val result = Try(workspaceInterface.getWorkspaceInfo().copy(commandId = cmd.commandId)).toEither.left.map(
          toErrorResponse(cmd.commandId)
        )
        result.fold(
          err => sendMessage(channel, ResponseMessage(err)),
          ok => sendMessage(channel, ResponseMessage(ok))
        )
    }
  }

  private def toErrorResponse(commandId: String)(e: Throwable): WorkspaceAgentErrorResponse = {
    // an unexpected failure's stack trace is the operator's, in the runner's log: the response reaches the model (#3926)
    if (!e.isInstanceOf[WorkspaceAgentException])
      logger.error(s"Command $commandId failed unexpectedly: ${e.getMessage}", e)
    WorkspaceAgentInterfaceImpl.errorResponse(commandId, e)
  }

  /**
   * Handle ExecuteCommand with true streaming - sends StreamingOutputMessage chunks for stdout/stderr and a final
   * ExecuteCommandResponse. The command goes through the same checks and argv execution as the direct
   * `executeCommand` (`WorkspaceAgentInterfaceImpl.prepareCommand`), never through a shell (#1756).
   */
  private def handleExecuteCommand(channel: cask.WsChannelActor, cmd: ExecuteCommandCommand): Unit =
    // a connection that has already gone gets no per-client state, and its command is dropped
    if (!connections.containsKey(channel))
      logger.warn(s"Dropped command ${cmd.commandId}: its connection has closed")
    else {
      val early = earlyCancels(channel)
      if (!connections.containsKey(channel)) {
        // `disconnect` ran between the check above and this state's creation: remove it (only if it is still this
        // call's), so a closed channel keeps nothing, and drop the command
        clientEarlyCancels.remove(channel, early): Unit
        logger.warn(s"Dropped command ${cmd.commandId}: its connection closed")
      } else
        // the channel owns its processes in the registry; it counts as connected while its connection is open, which
        // `disconnect` ends before it kills the channel's processes
        Future(
          commandExecutor.execute(
            cmd,
            channel,
            message => sendMessage(channel, message),
            () => connections.containsKey(channel),
            early
          )
        )(ec)
    }

  private def sendMessage(channel: cask.WsChannelActor, message: WebSocketMessage): Unit = {
    val attempt = Try(write(message)).toEither
    for {
      json <- attempt.left.map(ex => logger.error(s"Failed to serialize WebSocket message: ${ex.getMessage}", ex))
    } yield channel.send(cask.Ws.Text(json))
    logger.debug(s"Sent WebSocket message: ${message.getClass.getSimpleName}")
  }

  private def sendError(
    channel: cask.WsChannelActor,
    error: String,
    code: String,
    commandId: Option[String] = None
  ): Unit =
    sendMessage(channel, ErrorMessage(error, code, commandId))

  private def startHeartbeatMonitor(): Unit =
    heartbeatExecutor.scheduleAtFixedRate(
      () => {
        val currentTime = monotonicMillis()
        val iterator    = connections.entrySet().iterator()

        while (iterator.hasNext) {
          val entry         = iterator.next()
          val channel       = entry.getKey
          val lastHeartbeat = entry.getValue.get()

          if (currentTime - lastHeartbeat > HeartbeatTimeoutMs) {
            logger.warn(s"WebSocket connection timed out - no heartbeat for ${currentTime - lastHeartbeat}ms")
            Try(channel.send(cask.Ws.Close(1000, "Heartbeat timeout"))).failed.foreach { ex =>
              logger.error(s"Error closing timed out connection: ${ex.getMessage}", ex)
            }
            // Also clean up processes for timed out connection
            disconnect(channel, "heartbeat timeout")
          }
        }

        if (idleExit.observe(connections.size(), monotonicMillis()) && exiting.compareAndSet(false, true)) {
          logger.warn(s"No client has been connected for ${idleTimeout.fold("ever")(_.toString)}: exiting (#3053)")
          // on a thread of its own: exit runs the shutdown hook, which waits for this executor to finish
          new Thread(() => System.exit(0), "llm4s-runner-idle-exit").start()
        }
      },
      HeartbeatCheckIntervalSeconds,
      HeartbeatCheckIntervalSeconds,
      TimeUnit.SECONDS
    )

  // Initialize the service
  private def initializeService(): Unit = {
    // Ensure workspace directory exists
    val workspaceDir = Paths.get(workspacePath)
    if (!Files.exists(workspaceDir)) {
      logger.info(s"Creating workspace directory: $workspacePath")
      Files.createDirectories(workspaceDir)
    }

    startHeartbeatMonitor()
    logger.info(s"Using workspace path: $workspacePath")
    logger.info(s"Sandbox profile: ${sandboxConfig.map(_ => "configured").getOrElse("permissive (default)")}")
    logger.info(s"Heartbeat timeout: ${HeartbeatTimeoutMs}ms")
    logger.info(s"Idle exit: ${idleTimeout.fold("never")(t => s"after $t with no client connected")}")
    logger.info(s"Max output size per stream: ${MaxOutputSize / 1024}KB")
  }

  // Call initialize when the object is created
  initializeService()

  // Make this object available to be called from the old RunnerMain for backward compatibility
  initialize()

  /**
   * Main entry point for the application.
   */
  override def main(args: Array[String]): Unit = {
    // Add shutdown hook
    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      logger.info("Shutdown hook triggered")
      shutdown()
    }))

    logger.info(s"WebSocket Runner service starting on $host:$port")
    super.main(args)
  }

  /**
   * Gracefully shuts down the service.
   */
  def shutdown(): Unit = {
    logger.info("Shutting down WebSocket Runner service")

    // Kill all remaining processes, through the registry: each stays tracked until it exits
    workspaceInterface.processes.killAll()
    workspaceInterface.deleteScratch()
    clientEarlyCancels.clear()

    Try {
      heartbeatExecutor.shutdown()
      if (!heartbeatExecutor.awaitTermination(5, TimeUnit.SECONDS)) heartbeatExecutor.shutdownNow()
    }.recover { case _: InterruptedException => heartbeatExecutor.shutdownNow() }

    Try {
      executor.shutdown()
      if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow()
    }.recover { case _: InterruptedException => executor.shutdownNow() }
  }
}
