package org.llm4s.mcp

import cats.implicits._
import org.llm4s.error.{ CancelledError, LLMError, SimpleError, TimeoutError }
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.llm4s.util.CodePointBoundary
import org.slf4j.LoggerFactory
import ujson.Value

import java.util.concurrent.atomic.{ AtomicLong, AtomicReference }
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import scala.util.{ Failure, Success, Try, Using }

/**
 * `MCPClient` implementation that connects to an MCP server over JSON-RPC.
 *
 * == Transport auto-detection ==
 * For HTTP-based server configs (`StreamableHTTPTransport` or `SSETransport`),
 * this client first attempts to connect using the Streamable HTTP transport. If the server
 * refuses the `initialize` POST with a 4xx other than 401 or 403, it falls back to the
 * 2024-11-05 HTTP+SSE transport (a `GET` of the same URL, which opens the event stream).
 *
 * == Handshake ==
 * The client offers protocol version [[MCPClientImpl.LatestProtocolVersion]] on every transport, accepts
 * any of [[MCPClientImpl.SupportedProtocolVersions]] in reply, and sends the agreed version on every
 * later HTTP request (`MCP-Protocol-Version`). It declares no client capabilities. A request the server
 * sends it is answered: `ping` with an empty result, anything else with method-not-found (-32601).
 *
 * == Failures in `getTools` ==
 * `getTools()` returns a `Left` for any failure during tool discovery (network error, JSON-RPC error,
 * unreadable listing, missing transport), so "the server has no tools" (`Right(Seq.empty)`) is distinct from
 * "the server could not be reached". A server that declared no `tools` and does not know `tools/list` has none (#4224). An
 * interrupted call returns `Left(CancelledError)` with the thread's
 * interrupt flag still set (design section 4.4).
 *
 * == Lost sessions ==
 * When a Streamable HTTP or HTTP+SSE server answers 404 for the client's session (it expired, or the server
 * restarted), or a stdio server's process has exited and been started again, the client runs the handshake again
 * and retries the request once (#3072). Only those requests are retried: the server refused them or never
 * received them, so none had run. A request that failed in any other way may have run and is never re-sent.
 * When that handshake fails, the next request runs it again, and is sent only once one has succeeded (#4433).
 *
 * == Thread safety ==
 * The handshake and lost-session recovery are serialised, so concurrent requests that lose one session share one
 * new handshake (#4093). `close` may run beside other calls: one that is still waiting for its reply may fail or get
 * it, one that needs a connection while the client is being closed is refused, and none leaves a connection open.
 *
 * @param config Server configuration including transport type, URL/command, and timeout.
 */
class MCPClientImpl private[mcp] (config: MCPServerConfig, pins: MCPClientImpl.ToolPins) extends MCPClient {

  /** A client with pins of its own (#3405); an [[MCPToolRegistry]] passes one store per server, kept across clients. */
  def this(config: MCPServerConfig) = this(config, new MCPClientImpl.ToolPins)
  private val logger = LoggerFactory.getLogger(getClass)
  // Atomic, so a close cannot lose a transport another call has just opened
  private val transportRef = new AtomicReference[Option[MCPTransportImpl]](None)
  private val requestId    = new AtomicLong(0)
  // The transport the last handshake was completed on: the client is initialised while that is still its transport
  @volatile private var ready: Option[MCPTransportImpl] = None
  // Closes begun and ended. A handshake refuses to begin between the two, and gives up what it opened if one began since
  private val closesBegun                = new AtomicLong(0)
  private val closesEnded                = new AtomicLong(0)
  private val closeLock                  = new ReentrantLock // held while a transport is being closed
  private val sessionLock                = new ReentrantLock
  @volatile private var sessionEpoch     = 0L                // written holding sessionLock
  private var lastRecovery: Result[Unit] = Right(())         // shared with waiters; guarded by sessionLock
  @volatile private var toolHints: Map[String, ToolHints] = Map.empty
  @volatile private var outputSchemas: Map[String, Value] = Map.empty
  private var negotiatedVersion: Option[String]           = None
  private var serverCaps: Option[Value]                   = None

  logger.info(s"MCPClientImpl created for server: ${config.name}")

  /**
   * The transport and the server's reply to `initialize`: on the transport already open (a handshake run again after
   * a lost session, #3072), or on a new one. An HTTP config tries Streamable HTTP first and falls back to HTTP+SSE
   * when the server refuses the `initialize` POST with a 4xx (#3079).
   */
  private def connect(closesSeen: Long): Result[(MCPTransportImpl, JsonRpcResponse)] =
    transport match {
      case Some(t) => greet(t).map(t -> _)
      case None =>
        config.transport match {
          case http: StreamableHTTPTransport => tryHttpTransportWithFallback(http.url, http.name, http.http, closesSeen)
          case http: SSETransport            => tryHttpTransportWithFallback(http.url, http.name, http.http, closesSeen)
          case stdio: StdioTransport =>
            val stdioTransport = StdioTransportImpl.of(stdio, config.timeout)
            take(stdioTransport, closesSeen).flatMap(_ => greet(stdioTransport)).map(stdioTransport -> _)
        }
    }

  /**
   * Makes `t` the client's transport, before anything is sent on it, so that a close that comes meanwhile finds it and
   * closes it. If one has begun since `closesSeen` it may have looked too early: then `t` is given up here.
   */
  private def take(t: MCPTransportImpl, closesSeen: Long): Result[Unit] = {
    transport = Some(t)
    if (closesBegun.get == closesSeen) Right(())
    else {
      giveUp(t)
      Left(wasClosed)
    }
  }

  /** Closes `t`, which is then no longer the client's transport if it was. */
  private def giveUp(t: MCPTransportImpl): Unit = closing {
    transportRef.updateAndGet(current => current.filterNot(_ eq t)): Unit
    t.close()
  }

  /**
   * Runs `body`, which closes a transport of this client: every close of one is made here, and they take turns. One that
   * finds another under way waits for it, a second at most and on an interrupted thread too, whose interrupt is kept.
   * For once a close has returned, its caller may close the HTTP client it supplied, which the other still needs.
   */
  private def closing(body: => Unit): Unit = {
    val until       = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
    var interrupted = Thread.interrupted()
    var held        = false
    while (!held && System.nanoTime() < until)
      CancelledError.catchInterrupt(closeLock.tryLock(until - System.nanoTime(), TimeUnit.NANOSECONDS)) match {
        case Right(got) => held = got
        case Left(_)    => interrupted = true
      }
    if (interrupted) Thread.currentThread().interrupt()
    Using.resource(new AutoCloseable { def close(): Unit = if (held) closeLock.unlock() })(_ => body)
  }

  private def wasClosed: LLMError = SimpleError(s"MCP client for ${config.name} was closed")

  /** The server's reply to `initialize`, sent on `t`. */
  private def greet(t: MCPTransportImpl): Result[JsonRpcResponse] =
    t.sendRequest(createInitializeRequest()).left.map {
      case cancelled: CancelledError => cancelled
      case error                     => SimpleError(s"Initialize request failed: ${error.message}")
    }

  // Unified HTTP transport logic: try Streamable HTTP first, fall back to HTTP+SSE
  private def tryHttpTransportWithFallback(
    url: String,
    name: String,
    http: MCPHttpOptions,
    closesSeen: Long
  ): Result[(MCPTransportImpl, JsonRpcResponse)] = {
    logger.info(s"Attempting to connect using Streamable HTTP transport to $url")
    val newTransport = new StreamableHTTPTransportImpl(url, name, config.timeout, http)

    take(newTransport, closesSeen).flatMap(_ => newTransport.sendRequest(createInitializeRequest())) match {
      case Right(response) =>
        logger.info(s"Connected to ${config.name} using Streamable HTTP transport")
        Right(newTransport -> response)
      case Left(refused: MCPHttpStatus) if MCPClientImpl.fallsBackToLegacy(refused.status) =>
        // The specification's backwards-compatibility rule: a 4xx to the initialize POST means the server may
        // speak only the 2024-11-05 HTTP+SSE transport.
        logger.info(s"Server refused Streamable HTTP (HTTP ${refused.status}), attempting fallback to HTTP+SSE")
        giveUp(newTransport)

        val oldTransport = new SSETransportImpl(url, name, config.timeout, http)
        take(oldTransport, closesSeen).flatMap(_ => oldTransport.sendRequest(createInitializeRequest())) match {
          case Right(response) =>
            logger.info(s"Connected to ${config.name} using HTTP+SSE transport (2024-11-05)")
            Right(oldTransport -> response)
          case Left(cancelled: CancelledError) =>
            giveUp(oldTransport)
            Left(cancelled)
          case Left(fallbackError) =>
            logger.error(s"Both transport methods failed. New: ${refused.message}, Old: ${fallbackError.message}")
            giveUp(oldTransport)
            Left(SimpleError(s"Failed to connect with both transports. Latest error: ${fallbackError.message}"))
        }
      case Left(error) =>
        logger.error(s"Failed to connect using Streamable HTTP transport: ${error.message}")
        giveUp(newTransport)
        Left(error)
    }
  }

  /**
   * The `initialize` request. It offers the latest version the client supports on every transport, and declares no
   * client capability (#3079): the client implements neither `roots` nor `sampling`, and a server that acted on a
   * declaration of them would wait for answers that never come. `tools` is a server capability, not a client one.
   */
  private def createInitializeRequest(): JsonRpcRequest =
    JsonRpcRequest(
      jsonrpc = "2.0",
      id = generateId(),
      method = "initialize",
      params = Some(
        ujson.Obj(
          "protocolVersion" -> ujson.Str(MCPClientImpl.LatestProtocolVersion),
          "capabilities"    -> ujson.Obj(),
          "clientInfo" -> ujson.Obj(
            "name"    -> ujson.Str("llm4s-mcp"),
            "version" -> ujson.Str("1.0.0")
          )
        )
      )
    )

  /**
   * Performs the MCP handshake: `initialize`, whose result is kept (#3079) - the server's protocol version must be one
   * the client supports, and is then sent on every request; its capabilities are recorded - and then the
   * `notifications/initialized` notification. A version the client does not support ends the handshake and closes the
   * transport, as the specification asks.
   */
  override def initialize(): Result[Unit] = {
    // Read before the wait for the lock: a call that was waiting as the client was closed does not connect it again
    val closesDone = closesEnded.get
    val closesSeen = closesBegun.get
    withSessionLock[Unit] {
      if (initialized) Right(())
      else if (closesDone < closesSeen || closesBegun.get != closesSeen) Left(wasClosed)
      else {
        // It may still name a transport closed since, and this handshake can fail and leave its own transport open
        ready = None
        connect(closesSeen)
          .flatMap { case (transportImpl, response) => completeHandshake(transportImpl, response) }
          .map(_ => recovered(Right(())))
      }
    }
  }

  /** Notes a handshake's outcome for the requests that found the session before it lost. Holding `sessionLock`. */
  private def recovered(outcome: Result[Unit]): Unit = {
    lastRecovery = outcome
    sessionEpoch += 1
  }

  private def initialized: Boolean = transport.exists(t => ready.exists(_ eq t))

  /** The rest of the handshake on `transportImpl`, once the server has replied to `initialize`. */
  private def completeHandshake(transportImpl: MCPTransportImpl, response: JsonRpcResponse): Result[Unit] =
    for {
      result  <- response.result.toRight(SimpleError("Initialize request failed: no result in response"))
      version <- negotiate(result, transportImpl)
      _ = transportImpl.useProtocolVersion(version)
      _ <- notifyInitialized(transportImpl)
      _ = {
        negotiatedVersion = Some(version)
        serverCaps = result.objOpt.flatMap(_.get("capabilities"))
        ready = Some(transportImpl)
      }
      // The client may have been closed since: a caller told all is well would go on, and connect it again
      _ <- Either.cond(initialized, (), wasClosed)
    } yield logger.info(s"Initialized MCP client for ${config.name} with protocol $version")

  /**
   * Runs `body` holding the session lock. The wait for the lock can be interrupted (#3402): the call then returns a
   * `CancelledError`, with the interrupt flag set again, as the transports do.
   */
  private def withSessionLock[A](body: => Result[A]): Result[A] =
    CancelledError.catchInterrupt(sessionLock.lockInterruptibly()) match {
      case Left(interrupted) =>
        Thread.currentThread().interrupt()
        Left(CancelledError("mcp.session", Some(interrupted)))
      case Right(()) =>
        Using.resource(new AutoCloseable { def close(): Unit = sessionLock.unlock() })(_ => body)
    }

  private def negotiate(result: Value, transportImpl: MCPTransportImpl): Result[String] =
    result.objOpt.flatMap(_.get("protocolVersion")).flatMap(_.strOpt) match {
      case None => Left(SimpleError("Invalid initialization response format"))
      case Some(version) if MCPClientImpl.SupportedProtocolVersions.contains(version) => Right(version)
      case Some(version) =>
        logger.error(s"MCP server ${config.name} answered with protocol $version, which this client does not support")
        // not `close`, which would refuse the calls waiting for this handshake: they are to hear of the version too
        giveUp(transportImpl)
        forgetTools()
        Left(SimpleError(s"Unsupported protocol version: $version"))
    }

  private def notifyInitialized(transportImpl: MCPTransportImpl): Result[Unit] =
    transportImpl.sendNotification(
      JsonRpcNotification(jsonrpc = "2.0", method = MCPTransportImpl.Initialized, params = Some(ujson.Obj()))
    ) match {
      case Left(cancelled: CancelledError) => Left(cancelled)
      case Left(notificationError)         =>
        // Some servers might not require the initialized notification
        logger.warn(s"Failed to send initialized notification: ${notificationError.message}, but continuing anyway")
        Right(())
      case Right(_) => Right(())
    }

  /** The protocol version the last handshake agreed, `None` before one has completed. */
  private[mcp] def protocolVersion: Option[String] = negotiatedVersion

  /** The `capabilities` the server declared in its reply to `initialize`, `None` before a handshake. */
  private[mcp] def serverCapabilities: Option[Value] = serverCaps

  /**
   * Sends the request `newRequest` builds on `transportImpl`; when the server's session is gone (#3072), runs the
   * handshake again on the same transport and sends a fresh request once more. Only an [[MCPSessionLost]] is
   * retried: the server refused that request or never received it, so it did not run. Any other failure, which a
   * request that may have run can end in, is returned as it is.
   *
   * After a handshake that failed or was interrupted the request waits for a new one (#4433): the transport may be open
   * all the same, on a session the server does not count as initialised.
   */
  private def sendRecovering(
    transportImpl: MCPTransportImpl,
    newRequest: () => JsonRpcRequest,
    needs: Option[String] = None
  ): Result[JsonRpcResponse] =
    // Taken under the lock, so a request made while a recovery runs waits for it (#4093)
    // The epoch is read before the request is built, not taken from the session id the request carried.
    // If another call recovers, or initialize() runs, and the new session expires too before this request is sent,
    // recover() skips the handshake and this request's one retry fails. That needs two expiries within one
    // request's window, and MCPSessionLost means the server did not run the request, so nothing runs twice.
    val asked = sessionEpoch
    withSessionLock[(Long, Boolean)] {
      val unfinished = ready.isEmpty
      // A handshake that failed while this request waited for the lock is this request's too. Else each of many requests
      // would run its own after the one before it
      Right((if (unfinished && lastRecovery.isLeft) asked else sessionEpoch) -> unfinished)
    }.flatMap { case (epoch, unfinished) =>
      def sendAfterHandshake(reason: String) =
        for {
          _ <- recover(transportImpl, epoch, reason)
          // the server that came back may declare less than the one that was lost
          _        <- needs.fold[Result[Unit]](Right(()))(declared)
          response <- sendCancelling(transportImpl, newRequest())
        } yield response
      if (unfinished) sendAfterHandshake("the last handshake did not finish")
      else
        sendCancelling(transportImpl, newRequest()) match {
          case Left(lost: MCPSessionLost) => sendAfterHandshake(lost.message)
          case other                      => other
        }
    }

  /**
   * Runs the handshake again, unless another request has made an attempt since `seenEpoch`, or `initialize()` has
   * succeeded: then that outcome, a failure too, is shared, so one loss of the session costs one handshake however many
   * calls saw it.
   *
   * It runs on `transportImpl`, the transport the session was lost on, or not at all: once the client has been closed
   * that is no longer its transport, and one opened here for a call that is about to fail would never be closed. Nor is
   * a success on another transport shared then, but a failure is: one over the protocol version closes the transport.
   */
  private def recover(transportImpl: MCPTransportImpl, seenEpoch: Long, reason: String): Result[Unit] =
    withSessionLock[Unit] {
      val current = transport.exists(_ eq transportImpl)
      if (sessionEpoch != seenEpoch && (current || lastRecovery.isLeft)) lastRecovery
      else if (!current)
        Left(SimpleError(s"MCP client for ${config.name} was closed during the call"))
      else {
        logger.warn(s"MCP server ${config.name}: $reason; running the handshake again")
        ready = None
        val outcome = greet(transportImpl).flatMap(completeHandshake(transportImpl, _))
        outcome match {
          // this caller's own interrupt, not the server's answer: the next call makes its own attempt
          case Left(_: CancelledError) => outcome
          case _ =>
            recovered(outcome)
            outcome
        }
      }
    }

  /**
   * Sends `request`; when the client gives up on it - it timed out, or the calling thread was interrupted - tells the
   * server with `notifications/cancelled` (#3402), so a tool the client no longer waits for can stop. Never for
   * `initialize`, which the specification says must not be cancelled.
   */
  private def sendCancelling(transportImpl: MCPTransportImpl, request: JsonRpcRequest): Result[JsonRpcResponse] = {
    val result = transportImpl.sendRequest(request)
    if (request.method != "initialize") result.left.foreach {
      case _: CancelledError => transportImpl.cancelRequest(request.id, "The client's call was interrupted")
      case _: TimeoutError   => transportImpl.cancelRequest(request.id, s"The client timed out after ${config.timeout}")
      case _                 => ()
    }
    result
  }

  /**
   * Retrieves all tools advertised by the MCP server, converting them to
   * `ToolFunction` instances that the agent framework can invoke.
   *
   * Calls `initialize()` automatically if not already connected.  Any error
   * during transport initialisation, tool listing, or JSON parsing is logged and returned as a `Left`;
   * `Right(Seq.empty)` means the server advertises no tools. A call that is interrupted returns
   * `Left(CancelledError)`, with the thread's interrupt flag still set.
   *
   * A tool entry that cannot be read is skipped and logged, and the tools that can be read are returned; a
   * listing that cannot be read at all, or none of whose entries can, is a `Left`.
   *
   * A listing that fails clears the hints recorded by the last one (see
   * [[getToolHints]]), so a server that is down or sends a list that cannot be
   * read leaves no stale hints behind.
   *
   * @return the tools the server advertises, or the `Left` that stopped the listing
   */
  override def getTools(): Result[Seq[ToolFunction[_]]] = {
    val result = for {
      _             <- initialize() // Ensure we're initialized
      transportImpl <- transport.toRight(SimpleError(s"No transport available for ${config.name}"): LLMError)
      tools         <- trySendingRequest(transportImpl)
    } yield tools
    result.left.foreach {
      case _: CancelledError => ()
      case error =>
        logger.error(error.message)
        toolHints = Map.empty
    }
    result
  }

  def trySendingRequest(transportImpl: MCPTransportImpl): Result[Seq[ToolFunction[_]]] = {
    val result = for {
      entries <- listAllTools(transportImpl)
      tools   <- parseTools(ujson.Obj("tools" -> ujson.Arr.from(entries)))
    } yield tools

    result.left.foreach {
      case _: CancelledError => ()
      case error =>
        logger.warn(error.message)
        toolHints = Map.empty
    }
    result
  }

  /**
   * Every page of the server's `tools/list` (#3075), as [[listAll]] reads any list. A server that declared no `tools`
   * need not know the method: one that says it does not has none, and may have resources or prompts (#4224). It is
   * asked all the same, as some servers have tools without declaring them.
   */
  private def listAllTools(transportImpl: MCPTransportImpl): Result[Seq[Value]] =
    listAll(transportImpl, "tools/list", "tools", none = e => isMethodNotFound(e) && declared("tools").isLeft)

  private def isMethodNotFound(error: LLMError): Boolean =
    error.message.startsWith(s"JSON-RPC Error ${MCPErrorCodes.METHOD_NOT_FOUND}")

  /**
   * Every page of the list `method` answers under `key` (#3075, #3082): the request is sent again with each
   * `nextCursor` until a page has none. A cursor seen before, or more than [[MCPClientImpl.MaxToolPages]] pages, ends
   * the listing with the entries read so far and a warning: a server that pages for ever cannot hang discovery.
   *
   * @param none whether an error in answer to the first page says that the list is empty; one on a later page never
   *             does, since the server has listed some
   */
  private def listAll(
    transportImpl: MCPTransportImpl,
    method: String,
    key: String,
    needs: Option[String] = None,
    none: LLMError => Boolean = _ => false
  ): Result[Seq[Value]] = {
    def page(cursor: Option[String]): Result[(Seq[Value], Option[String])] =
      for {
        response <- sendRecovering(
          transportImpl,
          () =>
            MCPClientImpl.listRequest.copy(
              id = generateId(),
              method = method,
              params = cursor.map(c => ujson.Obj("cursor" -> ujson.Str(c)))
            ),
          needs
        )
        value <- response.result.toRight(SimpleError(s"No $key result from ${config.name}"): LLMError)
        entries <- value.objOpt
          .flatMap(_.get(key))
          .flatMap(_.arrOpt)
          .map(_.toSeq)
          .toRight(SimpleError(s"Failed to parse $key from ${config.name}: no $key array"): LLMError)
      } yield entries -> value.objOpt.flatMap(_.get("nextCursor")).flatMap(_.strOpt).filter(_.nonEmpty)

    @scala.annotation.tailrec
    def loop(cursor: Option[String], seen: Set[String], pages: Int, acc: Seq[Value]): Result[Seq[Value]] =
      page(cursor) match {
        case Left(error) if cursor.isEmpty && none(error) => Right(Seq.empty)
        case Left(error)                                  => Left(error)
        case Right((tools, next)) =>
          val all = acc ++ tools
          next match {
            case None => Right(all)
            case Some(c) if seen.contains(c) =>
              logger.warn(
                s"MCP server {} repeated a $method cursor; keeping the {} $key listed",
                config.name,
                all.size
              )
              Right(all)
            case Some(_) if pages + 1 >= MCPClientImpl.MaxToolPages =>
              logger.warn(
                s"MCP server {} listed more than {} pages of $key; keeping the {} $key listed",
                config.name,
                MCPClientImpl.MaxToolPages,
                all.size
              )
              Right(all)
            case Some(c) => loop(Some(c), seen + c, pages + 1, all)
          }
      }

    loop(None, Set.empty, 0, Seq.empty)
  }

  private def parseTools(value: Value): Result[Seq[ToolFunction[_]]] = {
    val result = Try {
      // One malformed entry must not hide the tools that are fine: it is skipped and named in the log (its
      // name or position, and the kind of fault: never the payload, which is the server's text).
      val entries = value("tools").arr.toSeq
      val parsed = entries.zipWithIndex.flatMap { case (toolJson, index) =>
        Try((convertMCPToolToToolFunction(toolJson), MCPClientImpl.hintsOf(toolJson))) match {
          case Success(tool) =>
            Some((tool, MCPClientImpl.definitionDigest(toolJson), MCPClientImpl.outputSchemaOf(toolJson)))
          case Failure(ex) =>
            val label = toolJson.objOpt.flatMap(_.get("name")).flatMap(_.strOpt).getOrElse(s"#$index")
            logger.warn("Skipping a malformed tool ({}) from {}: {}", label, config.name, ex.getClass.getSimpleName)
            None
        }
      }
      // A listing none of whose entries can be read is a failure, not a server with no tools.
      if (entries.nonEmpty && parsed.isEmpty) {
        throw new IllegalArgumentException(s"none of the ${entries.size} tool entries could be read")
      }
      val kept = parsed.collect { case (tool, digest, schema) if pinned(tool._1.name, digest) => (tool, schema) }
      (kept.map(_._1._1), kept.map(_._1._2).toMap, kept.flatMap { case (t, s) => s.map(t._1.name -> _) }.toMap)
    }
    result.fold(
      ex => {
        logger.error("Failed to parse tools from {}: {}", config.name, ex.getMessage)
        toolHints = Map.empty
        outputSchemas = Map.empty
      },
      { case (tools, hints, schemas) =>
        outputSchemas = schemas
        // Annotations are the server's own claim about its tools: only a server the caller has chosen to
        // trust may relax how they are treated (see MCPServerConfig.trustAnnotations).
        toolHints = if (config.trustAnnotations) hints else Map.empty
        logger.info("Successfully retrieved from {} {} tools", config.name, tools.size)
      }
    )
    result.toEither
      .map(_._1)
      .leftMap(ex => SimpleError(s"Failed to parse tools from ${config.name}: ${ex.getMessage}"): LLMError)
  }

  /**
   * Whether the tool `name`, whose definition has `digest`, is offered (#3405): its first listing pins the digest;
   * a later one that differs is logged, naming the tool and never its text, and refused under
   * [[ToolChangePolicy.Refuse]].
   */
  private def pinned(name: String, digest: String): Boolean =
    pins.check(name, digest) match {
      case MCPClientImpl.Pin.Same => true
      case MCPClientImpl.Pin.Changed(firstSeen) =>
        val refuse = config.onToolChange == ToolChangePolicy.Refuse
        // once per new definition, so a changed tool does not warn again at every refresh
        if (firstSeen)
          logger.warn(
            "MCP server {} changed the definition of tool {} since it was first listed; {}",
            config.name,
            name,
            if (refuse) "leaving it out" else "using it"
          )
        !refuse
      case MCPClientImpl.Pin.Unpinned(firstSeen) =>
        val refuse = config.onToolChange == ToolChangePolicy.Refuse
        if (firstSeen)
          logger.warn(
            "MCP server {} listed more than {} distinct tools; a tool first listed after that is not pinned and is {}",
            config.name,
            MCPClientImpl.MaxPinnedTools,
            if (refuse) "left out" else "used unpinned"
          )
        !refuse
    }

  override def getToolHints(): Map[String, ToolHints] = toolHints

  override def getToolOutputSchemas(): Map[String, Value] = outputSchemas

  /**
   * Sends `ping` (#3080), running the handshake first if it has not run; a server that answers it with
   * method-not-found is asked for its tools instead. A lost session is recovered as for any request.
   */
  override def ping(): Result[Unit] =
    for {
      _             <- initialize()
      transportImpl <- transport.toRight(SimpleError(s"No transport available for ${config.name}"): LLMError)
      _ <- sendRecovering(transportImpl, () => JsonRpcRequest("2.0", generateId(), "ping", Some(ujson.Obj()))) match {
        case Left(error) if isMethodNotFound(error) =>
          sendRecovering(transportImpl, () => MCPClientImpl.listRequest.copy(id = generateId())).map(_ => ())
        case other => other.map(_ => ())
      }
    } yield ()

  /**
   * The transport, once the handshake has run and the server's reply to `initialize` declared `capability`; a server
   * that did not is a `Left`, and is sent nothing more.
   */
  private def offered(capability: String): Result[MCPTransportImpl] =
    for {
      _             <- initialize()
      transportImpl <- transport.toRight(SimpleError(s"No transport available for ${config.name}"): LLMError)
      _             <- declared(capability)
    } yield transportImpl

  /** Whether the server's last reply to `initialize` declared `capability`; a `null` one declares nothing. */
  private def declared(capability: String): Result[Unit] =
    Either.cond(
      serverCaps.flatMap(_.objOpt).flatMap(_.get(capability)).exists(_ != ujson.Null),
      (),
      SimpleError(
        s"MCP server ${config.name} does not offer $capability: its reply to initialize declared no " +
          s"'$capability' capability"
      )
    )

  /**
   * Every entry of the list, read by `read`. As for tools, an entry it cannot read is skipped and logged, and a list
   * none of whose entries it can read is a `Left`: a broken server must not look like one with nothing to offer.
   */
  private def listed[A](capability: String, method: String, key: String)(read: Value => Option[A]): Result[Seq[A]] =
    offered(capability).flatMap(listAll(_, method, key, Some(capability))).flatMap { entries =>
      val got     = entries.flatMap(read(_))
      val skipped = entries.size - got.size
      // one line however many there are, so a server cannot fill the log with them
      if (skipped > 0)
        logger
          .warn(s"MCP server ${config.name}: skipped $skipped of ${entries.size} $method entries: they cannot be read")
      Either.cond(
        entries.isEmpty || got.nonEmpty,
        got,
        SimpleError(s"None of the ${entries.size} $method entries from ${config.name} can be read"): LLMError
      )
    }

  /** Sends `method` with `params` to a server that offers `capability`, and returns its `result`. */
  private def requested(capability: String, method: String, params: Value, what: String): Result[Value] =
    for {
      transportImpl <- offered(capability)
      response <- sendRecovering(
        transportImpl,
        () => JsonRpcRequest("2.0", generateId(), method, Some(params)),
        Some(capability)
      )
      result <- response.result.toRight(SimpleError(s"No $method result from ${config.name} for $what"): LLMError)
    } yield result

  override private[mcp] def hasResources: Boolean = declared("resources").isRight

  override def listResources(): Result[Seq[MCPResource]] =
    listed("resources", "resources/list", "resources")(MCPResources.resource)

  override def listResourceTemplates(): Result[Seq[MCPResourceTemplate]] =
    listed("resources", "resources/templates/list", "resourceTemplates")(MCPResources.template)

  override def readResource(uri: String): Result[Seq[MCPResourceContents]] =
    requested("resources", "resources/read", ujson.Obj("uri" -> uri), MCPResources.shown(uri))
      .flatMap(MCPResources.contents(_, uri))

  override def listPrompts(): Result[Seq[MCPPrompt]] =
    listed("prompts", "prompts/list", "prompts")(MCPResources.prompt)

  override def getPrompt(name: String, arguments: Map[String, String]): Result[MCPPromptResult] = {
    val params = ujson.Obj("name" -> name, "arguments" -> ujson.Obj.from(arguments.map((k, v) => k -> ujson.Str(v))))
    requested("prompts", "prompts/get", params, s"prompt ${MCPResources.shown(name)}")
      .flatMap(MCPResources.promptResult(_, name))
  }

  private[mcp] def transport: Option[MCPTransportImpl]               = transportRef.get()
  private[mcp] def transport_=(open: Option[MCPTransportImpl]): Unit = transportRef.set(open)

  // Closes the transport connection and resets initialization state
  override def close(): Unit = {
    closesBegun.incrementAndGet(): Unit
    Using.resource(new AutoCloseable { def close(): Unit = closesEnded.incrementAndGet(): Unit }) { _ =>
      closing {
        transportRef.getAndSet(None).foreach(_.close())
        forgetTools()
      }
    }
  }

  private def forgetTools(): Unit = {
    toolHints = Map.empty
    outputSchemas = Map.empty
  }

  // Generates unique request IDs for JSON-RPC protocol
  private def generateId(): String = requestId.incrementAndGet().toString

  // Converts an MCP tool definition to llm4s ToolFunction format
  private def convertMCPToolToToolFunction(toolJson: Value): ToolFunction[Value] = {
    val name = toolJson("name").str
    // `description` is optional in MCP (#3075): a tool without one keeps its title, or an empty description
    def text(v: Option[Value]) = v.flatMap(_.strOpt).filter(_.nonEmpty)
    val fields                 = toolJson.obj
    val description = text(fields.get("description"))
      .orElse(text(fields.get("title")))
      .orElse(text(fields.get("annotations").flatMap(_.objOpt).flatMap(_.get("title"))))
      .getOrElse("")
    val inputSchema = toolJson("inputSchema")

    // The server's schema, kept as it declared it as far as the model can carry it (#3076)
    val schema = MCPInputSchema.toSchema(name, inputSchema)

    ToolFunction[Value](
      name = name,
      description = description,
      schema = schema,
      handler = createMCPToolHandler(name, MCPClientImpl.outputSchemaOf(toolJson))
        .andThen(limited)
        .andThen(_.left.map(ToolHandlerError.failed))
    )
  }

  // A call's outcome within `maxResultChars`. A value over it can only be cut as the text of its JSON.
  private def limited(outcome: Either[String, Value]): Either[String, Value] = {
    val max = config.maxResultChars
    outcome match {
      case Left(error)            => Left(MCPClientImpl.limited(error, max))
      case Right(ujson.Str(text)) => Right(ujson.Str(MCPClientImpl.limited(text, max)))
      case Right(value) =>
        val json = value.render()
        Right(if (json.length <= max) value else ujson.Str(MCPClientImpl.limited(json, max)))
    }
  }

  // Creates tool execution handler that delegates to MCP server
  private def createMCPToolHandler(
    toolName: String,
    outputSchema: Option[Value]
  ): SafeParameterExtractor => Either[String, Value] = { params =>
    transport match {
      case Some(transportImpl) =>
        def callRequest() = JsonRpcRequest(
          jsonrpc = "2.0",
          id = generateId(),
          method = "tools/call", // method value for executing a specific tool
          params = Some {
            val body = ujson.Obj("name" -> ujson.Str(toolName), "arguments" -> params.params)
            // an agent's call: its idempotency key goes in `_meta`, never in the tool's arguments (#1740)
            params.call.foreach(call => body("_meta") = MCPToolCallMeta.toMeta(call))
            body
          }
        )

        sendRecovering(transportImpl, () => callRequest()) match {
          case Right(response) =>
            response.result match {
              case Some(result) =>
                // the resources it gives can then be read by the model (#4224)
                if (config.resourceTool)
                  pins.linked.addFrom(result.objOpt.flatMap(_.get("content")).flatMap(_.arrOpt).toSeq.flatten)
                // Per the MCP spec a tool-level failure is a normal result flagged `isError: true`
                val isToolError = result.objOpt.flatMap(_.get("isError")).flatMap(_.boolOpt).contains(true)
                Try {
                  // A server's structured result is delivered as the JSON value it is; text stays text, so a tool
                  // that returned the string "24" is not handed back as the number 24.
                  val structured = if (isToolError) None else result.objOpt.flatMap(_.get("structuredContent"))
                  // `content` is read only when it is needed: a result that is only `structuredContent` has none.
                  // A result with neither is malformed: `content` is required, so its absence is a parse failure.
                  def content = result("content").arr.toSeq
                  if (structured.exists(_ != ujson.Null)) {
                    structured.getOrElse(ujson.Null)
                  } else if (content.nonEmpty) {
                    // Every block, in order (#3074): text as it is, any other kind described, never a failure
                    ujson.Str(MCPClientImpl.contentText(content))
                  } else if (isToolError) {
                    ujson.Str("server reported an error")
                  } else {
                    ujson.Obj("result" -> ujson.Str("No content returned"))
                  }
                } match {
                  case Success(parsed) if isToolError =>
                    Left(s"Tool call failed: ${parsed.str}")
                  case Success(parsed) =>
                    // A tool that declares an outputSchema must return structuredContent that matches it (#3406)
                    outputSchema.fold[Either[String, Value]](Right(parsed)) { schema =>
                      result.objOpt.flatMap(_.get("structuredContent")).filter(_ != ujson.Null) match {
                        case None =>
                          Left("Tool call failed: the tool declares an outputSchema but returned no structuredContent")
                        case Some(structured) =>
                          MCPOutputSchema
                            .validate(structured, schema)
                            .left
                            .map(problems =>
                              s"Tool call failed: structuredContent does not match the tool's outputSchema: ${problems.mkString("; ")}"
                            )
                            .map(_ => parsed)
                      }
                    }
                  case Failure(_) if isToolError =>
                    Left("Tool call failed: server reported an error")
                  case Failure(e) => Left(s"Failed to parse tool result: ${e.getMessage}")
                }
              case None =>
                Left("Tool call failed: no result")
            }
          // The flag a cancelled call leaves set is how ToolRegistry knows to report it cancelled
          case Left(error) =>
            Left(s"Tool call failed: ${error.message}")
        }
      case None =>
        Left("No transport available")
    }
  }
}

object MCPClientImpl {

  /** The protocol version the client offers in `initialize`, on every transport (#3079). */
  val LatestProtocolVersion: String = "2025-06-18"

  /** The versions the client accepts in the server's reply to `initialize`; any other ends the handshake. */
  val SupportedProtocolVersions: Set[String] = Set("2025-06-18", "2025-03-26", "2024-11-05")

  /**
   * Whether a Streamable HTTP server that refused the `initialize` POST with `status` should be tried over HTTP+SSE:
   * any 4xx, as the specification's backwards-compatibility rule says (#3079), except 401 and 403, which say the
   * credentials are wrong, not the transport, and are reported as they are.
   */
  private[mcp] def fallsBackToLegacy(status: Int): Boolean =
    status >= 400 && status < 500 && status != 401 && status != 403

  /**
   * A tool result's `content` as one text (#3074): every block in order, separated by a blank line. A `text` block is
   * its text; an embedded `resource` its text when it has one; any other block (`image`, `audio`, `resource_link`,
   * a `resource` of binary data, a kind this client does not know) is described by its type, MIME type and URI, so a
   * call that succeeded is never reported as failed because its first block was not text. Binary data is never
   * copied into the text: it would cost the model tokens it cannot read.
   */
  private[mcp] def contentText(blocks: Seq[Value]): String =
    blocks.map(contentBlockText).mkString("\n\n")

  /**
   * `text` as a model is given it: whole when it has at most `max` characters, else a note with its whole length
   * and its first `max`, never ending inside a surrogate pair ([[MCPServerConfig.maxResultChars]]). The note is first, as
   * an agent that stores a large result may cut the end again.
   */
  private[mcp] def limited(text: String, max: Int): String = {
    val limit = math.max(0, max)
    if (text.length <= limit) text
    else
      s"[cut at $limit characters: the whole result has ${text.length}]\n${CodePointBoundary.take(text, limit)}"
  }

  private def contentBlockText(block: Value): String = {
    val fields                = block.objOpt.getOrElse(scala.collection.mutable.LinkedHashMap.empty[String, Value])
    def str(v: Option[Value]) = v.flatMap(_.strOpt)
    def field(name: String)   = str(fields.get(name))
    def described(kind: String, parts: Option[String]*) =
      s"[$kind${parts.flatten.filter(_.nonEmpty).map(p => s" $p").mkString}]"
    field("type") match {
      case Some("text") => field("text").getOrElse("")
      case Some("image") | Some("audio") =>
        val kind = field("type").getOrElse("")
        described(kind, field("mimeType"), field("data").map(d => s"(${d.length} base64 characters)"))
      case Some("resource") =>
        val resource = fields.get("resource").flatMap(_.objOpt)
        val uri      = resource.flatMap(r => str(r.get("uri")))
        val mime     = resource.flatMap(r => str(r.get("mimeType")))
        resource.flatMap(r => str(r.get("text"))) match {
          case Some(text) => s"${described("resource", uri, mime)}\n$text"
          case None       => described("resource", uri, mime, Some("(binary)"))
        }
      case Some("resource_link") =>
        described("resource link", field("name"), field("uri"), field("mimeType"))
      case other => described(other.getOrElse("content"), field("mimeType"), field("uri"))
    }
  }

  /** The `outputSchema` a tool declares (#3406), when it is an object; any other value is not a schema and is ignored. */
  private[mcp] def outputSchemaOf(toolJson: Value): Option[Value] =
    toolJson.objOpt.flatMap(_.get("outputSchema")).filter(_.objOpt.isDefined)

  /** A tool's name and the hints its MCP annotations declare (the specification's defaults when it has none). */
  private[mcp] def hintsOf(toolJson: Value): (String, ToolHints) =
    toolJson("name").str -> MCPToolAnnotations
      .fromJson(toolJson.objOpt.flatMap(_.get("annotations")).getOrElse(ujson.Null))
      .toToolHints

  /** Whether a listed tool's definition is the one pinned for its name (#3405). */
  private[mcp] enum Pin {
    case Same

    /** It differs; `firstSeen` the first time this definition was listed. */
    case Changed(firstSeen: Boolean)

    /** A new name the store has no room to pin; `firstSeen` the first time the store was found full. */
    case Unpinned(firstSeen: Boolean)
  }

  /**
   * Each tool's definition digest as first listed, by name, and the changed one last reported (#3405). One
   * store outlives a client: [[MCPToolRegistry]] keeps one per server, so a client it replaces after a failed refresh
   * keeps the pins and a server cannot reset them by failing a listing. The server chooses the names, so the store
   * pins at most `maxPins` of them; a name beyond that is [[Pin.Unpinned]], never pinned, so a server that lists new
   * names at every refresh cannot grow it without bound.
   *
   * It keeps the resources the server's tool results gave too (`linked`, #4224), which outlive a client for the same
   * reason: the model still has the result.
   */
  final private[mcp] class ToolPins(maxPins: Int = MaxPinnedTools) {
    private val first = scala.collection.mutable.Map.empty[String, String]
    // the changed definition last reported, by pinned name: at most one per pin, so a definition that keeps changing
    // warns at each new value without the store growing
    private val reported = scala.collection.mutable.Map.empty[String, String]
    private var full     = false

    val linked: MCPResourceTool.Linked = new MCPResourceTool.Linked

    def check(name: String, digest: String): Pin = synchronized {
      first.get(name) match {
        case Some(pinned) if pinned == digest => Pin.Same
        case Some(_)                          => Pin.Changed(!reported.put(name, digest).contains(digest))
        case None if first.size < maxPins =>
          first.update(name, digest)
          Pin.Same
        case None =>
          val firstSeen = !full
          full = true
          Pin.Unpinned(firstSeen)
      }
    }
  }

  /**
   * The most tool names one server's [[ToolPins]] pin (#3405): far more than a real server lists, and a bound on the
   * memory a server that invents names can take.
   */
  private[mcp] val MaxPinnedTools: Int = 10000

  /** The parts of a tool's definition a change of which is reported (#3405). */
  private val DefinitionFields: Seq[String] =
    Seq("name", "title", "description", "inputSchema", "outputSchema", "annotations")

  /**
   * A SHA-256 of the tool's definition fields, with every object's keys sorted, so a server that sends the same
   * definition with its keys in another order has not changed it.
   */
  private[mcp] def definitionDigest(toolJson: Value): String = {
    def canonical(v: Value): Value = v match {
      case o: ujson.Obj => ujson.Obj.from(o.value.toSeq.sortBy(_._1).map((k, x) => k -> canonical(x)))
      case a: ujson.Arr => ujson.Arr.from(a.value.map(canonical))
      case other        => other
    }
    val fields = toolJson.objOpt.map(o => DefinitionFields.flatMap(k => o.get(k).map(k -> canonical(_)))).getOrElse(Nil)
    val bytes  = ujson.write(ujson.Obj.from(fields)).getBytes(java.nio.charset.StandardCharsets.UTF_8)
    org.llm4s.util.Hex.sha256(bytes)
  }

  /** The most pages of one list, of tools or any other, read from a server: one that pages for ever is cut off (#3075). */
  val MaxToolPages: Int = 100

  val listRequest: JsonRpcRequest = JsonRpcRequest(
    jsonrpc = "2.0",
    id = "",
    method = "tools/list", // method value for getting available tools
    params = None          // Optional params omitted per JSON-RPC 2.0 spec
  )
}
