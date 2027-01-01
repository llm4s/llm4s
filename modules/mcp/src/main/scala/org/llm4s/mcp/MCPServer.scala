package org.llm4s.mcp

import com.sun.net.httpserver.{ HttpExchange, HttpHandler, HttpServer }
import org.llm4s.error.CancelledError
import org.llm4s.security.Secret
import org.llm4s.toolapi.{ ToolFunction, ToolHintSource, ToolRegistry }
import org.llm4s.util.{ BoundedJson, DurationRounding }
import org.slf4j.{ Logger, LoggerFactory }

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.{
  ConcurrentHashMap,
  ExecutorService,
  LinkedBlockingQueue,
  SynchronousQueue,
  ThreadPoolExecutor,
  TimeUnit
}

import scala.concurrent.duration.*
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try, Using }

/**
 * Configuration options for the MCPServer.
 *
 * @param port    Port to bind to. Use 0 for a random available port.
 * @param path    Base path for MCP endpoints (e.g. "/mcp"). It must start with `/`; a trailing `/` is dropped, so
 *                `"/"` is the root, and only `{path}`, `{path}/sse` and `{path}/messages` are served.
 * @param name    Server name reported during MCP initialization.
 * @param version Server version reported during MCP initialization.
 * @param apiKey  Optional API key for Bearer-token authentication.
 *                When set, every request must include `Authorization: Bearer <key>`.
 *                Configuring an API key removes the development-only security
 *                warning and allows binding to non-localhost interfaces via `host`.
 * @param host    Network interface to bind to (default "127.0.0.1").
 *                Change to "0.0.0.0" (or a specific IP) only when `apiKey` is set;
 *                `start()` refuses to bind a non-loopback host without an `apiKey`.
 * @param allowedHosts   Host names, besides the loopback ones, that a request's `Host` header may name (matched
 *                       without a port, ignoring case; an IPv6 address with or without its brackets), for a server
 *                       reached through a known name. Empty (the default): a server bound to a loopback `host` serves
 *                       only `localhost`, `127.0.0.1` and `[::1]`, which is what stops DNS rebinding; a server bound
 *                       to another interface serves any `Host`.
 * @param allowedOrigins Origins (`scheme://host[:port]`, ignoring case) besides the loopback ones whose browser
 *                       requests are served. A request without `Origin` (not from a browser) is unaffected; one
 *                       with any other `Origin`, including `null`, is refused with 403.
 * @param sessionIdleTimeout How long a Streamable HTTP session may go unused before it expires (#3081); a request
 *                           naming an expired session is answered 404, and the client starts a new one
 * @param maxSessions        The most Streamable HTTP sessions kept at once; a new one beyond it evicts the one
 *                           unused for longest
 * @param instructions       How to use the server as a whole, for the client's model: sent in the `initialize` result
 */
case class MCPServerOptions(
  port: Int,
  path: String,
  name: String,
  version: String,
  apiKey: Option[Secret] = None,
  host: String = "127.0.0.1",
  allowedHosts: Set[String] = Set.empty,
  allowedOrigins: Set[String] = Set.empty,
  sessionIdleTimeout: FiniteDuration = 30.minutes,
  maxSessions: Int = 1000,
  instructions: Option[String] = None
)

/**
 * A generic, reusable Model Context Protocol (MCP) Server.
 *
 * Exposes a list of llm4s `ToolFunction`s, and any resources and prompts, via two transport protocols:
 *
 *  - **MCP 2025-06-18 Streamable HTTP** — POST / DELETE `{path}`
 *  - **MCP 2024-11-05 HTTP+SSE** — GET `{path}/sse` + POST `{path}/messages?sessionId=…`
 *    (required by Claude Desktop and other legacy MCP clients)
 *
 * === Authentication ===
 * Set `MCPServerOptions.apiKey` to enable Bearer-token authentication.  When set,
 * every HTTP request must include `Authorization: Bearer <key>`; unauthenticated
 * requests receive HTTP 401.  Without an API key the server logs a development-only
 * security warning, and `start()` refuses to bind to a non-loopback `host` (returning
 * a `Left`) so an unauthenticated server is never exposed to the network.
 *
 * === DNS rebinding ===
 * Before the key is checked, a request whose `Host` is not a loopback name (or one of
 * `MCPServerOptions.allowedHosts`) is refused with 403 when the server is bound to a loopback host, and so
 * is any request whose `Origin` is present and neither loopback nor one of `allowedOrigins`. A POST must
 * declare `Content-Type: application/json` (415 otherwise).
 *
 * === Concurrency ===
 * Connections are served by an elastic, bounded thread pool capped at
 * [[MCPServer.MaxServerThreads]] threads (shared across long-lived SSE streams and
 * short Streamable HTTP requests).  Beyond that ceiling new connections are rejected
 * until capacity frees up, providing backpressure under load.
 *
 * {{{
 * val tools   = Seq(myTool1, myTool2)
 * val options = MCPServerOptions(8080, "/mcp", "MyServer", "1.0", apiKey = Some(Secret("secret")))
 * val server  = new MCPServer(options, tools)
 * server.start()
 * }}}
 *
 * === Another HTTP server, or more than one caller ===
 * [[MCPHttpHandler]] is the Streamable HTTP part without a listener, for an application that already has an HTTP server,
 * or whose callers each have their own token and tools. This server uses it with one caller and one list of tools.
 *
 * === Protocol ===
 * `initialize` accepts the client's version when it is one of [[MCPServer.SupportedVersions]] and answers with the
 * latest otherwise. A later request without `MCP-Protocol-Version` is taken as 2025-03-26, as the specification
 * says; one naming an unsupported version is answered 400. `ping` is answered with an empty result. A request naming
 * a session the server does not know, or one that has expired ([[MCPServerOptions.sessionIdleTimeout]]), is
 * answered 404. A `notifications/cancelled` for a `tools/call`, `resources/read` or `prompts/get` still running on the
 * same session (or SSE stream) interrupts it, and its reply is not sent; a client that uses no session cannot cancel,
 * since nothing would tell its calls from another sessionless client's. When a session ends - its HTTP+SSE stream
 * closes (noticed at the next keepalive, within 30 seconds) or the client DELETEs its Streamable HTTP session - the
 * calls still running on it are
 * cancelled the same way (#3330). A dropped request connection is not a cancellation, as the specification says
 * ("Disconnection SHOULD NOT be interpreted as the client cancelling its request"): a Streamable HTTP call, with a
 * session or without, runs on until it completes or is cancelled, and its reply is discarded if no one reads it. The legacy `endpoint` event is a path, so a client reaches the messages endpoint by the name and scheme it
 * used for the stream.
 *
 * @param options     Server configuration.
 * @param tools       List of tools to expose.
 * @param annotations The MCP tool annotations to advertise, by tool name (`readOnlyHint`, `destructiveHint`, ...);
 *                    a tool without an entry is listed without annotations. [[MCPServer.fromRegistry]] derives
 *                    them from the `ToolHints` a registry reports
 * @param outputSchemas The `outputSchema` to list, by tool name (#3406): the JSON Schema, an object, of the
 *                      `structuredContent` the tool returns. A tool's object result is always sent as
 *                      `structuredContent` too; a tool with no entry is listed without one
 * @param resources     The resources to list and read (#4224). A server without any does not have the capability
 * @param prompts       The prompts to list and fill in (#4224), as `resources`
 */
class MCPServer(
  options: MCPServerOptions,
  tools: Seq[ToolFunction[_]],
  annotations: Map[String, MCPToolAnnotations] = Map.empty,
  outputSchemas: Map[String, ujson.Value] = Map.empty,
  resources: Seq[MCPServedResource] = Seq.empty,
  prompts: Seq[MCPServedPrompt] = Seq.empty
) {
  import JsonRpcMessages.{ Incoming, classify, errorReply, renderReply, tooDeepMessage }
  import MCPServer.{ attempt, uninterrupted }
  import RunningCalls.Registration

  private val logger: Logger                   = LoggerFactory.getLogger(getClass)
  private var server: Option[HttpServer]       = None
  private var executorService: ExecutorService = _

  private val loopbackBound: Boolean           = isLoopbackHost(options.host)
  private val allowedHostNames: Set[String]    = options.allowedHosts.map(MCPServer.allowedHostName)
  private val allowedOriginValues: Set[String] = options.allowedOrigins.map(MCPServer.normalizeOrigin)

  // SSE connection management – one entry per open SSE connection
  private case class SSEConnection(
    sessionId: String,
    queue: LinkedBlockingQueue[Option[String]] // None is the close signal
  )
  private val sseConnections = new ConcurrentHashMap[String, SSEConnection]()

  def boundPort: Int = server.map(_.getAddress.getPort).getOrElse(-1)
  def getPort: Int   = boundPort

  def start(): Either[Exception, Unit] = synchronized {
    if (server.isDefined) {
      logger.warn("MCPServer is already running")
      return Right(())
    }

    if (options.apiKey.isEmpty && !isLoopbackHost(options.host)) {
      val msg =
        s"Refusing to start MCPServer: host '${options.host}' is not loopback but no apiKey is configured. " +
          "Binding a public interface without authentication would expose all tools to the network. " +
          "Set MCPServerOptions.apiKey to enable bearer-token authentication, or bind to 127.0.0.1."
      logger.error(msg)
      return Left(new IllegalStateException(msg))
    }

    if (options.apiKey.isDefined) {
      logger.info("MCPServer starting with API key authentication enabled")
    } else {
      logger.warn("!!! SECURITY WARNING !!!")
      logger.warn("This server is intended for local development only. Do not expose to untrusted networks.")
      logger.warn("Set apiKey in MCPServerOptions to enable bearer-token authentication for production use.")
    }

    // Before anything is bound: a context path without a leading '/' is refused by HttpServer.createContext, which
    // would otherwise leave the port taken (#4460)
    val basePath = MCPServer.basePath(options.path) match {
      case Right(base) => base
      case Left(e) =>
        logger.error(s"Failed to start MCPServer: ${e.getMessage}")
        return Left(e)
    }

    Try {
      // Unbound, so that nothing listens until every other step is done: a failed start() then leaves its port free,
      // which stop() could not do for a server that never started (#4460)
      val httpServer = HttpServer.create()
      Try {
        httpServer.createContext(basePath, new MCPHandler(basePath))
        // Bounded elastic pool: threads are created on demand (like a cached pool, so long-lived
        // SSE GET connections never starve short Streamable HTTP requests) but capped at
        // MaxServerThreads so the pool retains a backpressure ceiling under many concurrent connections.
        executorService = new ThreadPoolExecutor(
          0,
          MCPServer.MaxServerThreads,
          60L,
          TimeUnit.SECONDS,
          new SynchronousQueue[Runnable]()
        )
        httpServer.setExecutor(executorService)
        httpServer.bind(new InetSocketAddress(options.host, options.port), 0)
        httpServer.start()
      } match {
        case Success(_) => ()
        case Failure(e) =>
          // Nothing else holds it: stop the server, so a failed start() never leaves the port bound
          Try(httpServer.stop(0))
          if (executorService != null) {
            executorService.shutdownNow()
            executorService = null
          }
          throw e
      }
      server = Some(httpServer)
      val actualPort = httpServer.getAddress.getPort
      logger.info(s"MCPServer '${options.name}' started on http://${options.host}:$actualPort$basePath")
      logger.info(s"Exposing ${tools.size} tools: ${tools.map(_.name).mkString(", ")}")
      if (resources.nonEmpty || prompts.nonEmpty)
        logger.info(s"Exposing ${resources.size} resources and ${prompts.size} prompts")
      logger.info(s"SSE transport (2024-11-05) at http://${options.host}:$actualPort$basePath/sse")
    }.toEither.left.map { case e: Exception =>
      logger.error(s"Failed to start MCPServer: ${e.getMessage}", e)
      e
    }
  }

  // A non-loopback host without an apiKey would expose all tools to the network, so start() rejects it.
  private def isLoopbackHost(host: String): Boolean =
    host == "127.0.0.1" ||
      host == "::1" ||
      host == "0:0:0:0:0:0:0:1" ||
      host.equalsIgnoreCase("localhost")

  /**
   * Stops the server.
   *
   * Called on an interrupted thread, it stops at once, without waiting for in-flight exchanges, and returns with the
   * interrupt still set.
   *
   * @param delay the longest to wait for in-flight exchanges to finish before closing; the
   *              underlying `HttpServer` counts it in whole seconds, so it is rounded up
   */
  def stop(delay: FiniteDuration = Duration.Zero): Unit = synchronized {
    // Taken off the thread while stopping and set again after: left on it, it was lost, or thrown out of stop() before
    // the server was down. An interrupted caller does not wait for in-flight exchanges.
    var interrupted = Thread.interrupted()
    server.foreach { s =>
      logger.info("Stopping MCPServer...")
      // Close all open SSE connections gracefully (unbounded queues: offer neither blocks nor throws)
      sseConnections.values().forEach(conn => conn.queue.offer(None): Unit)
      sseConnections.clear()
      s.stop(if (interrupted) 0 else DurationRounding.ceilSecondsInt(delay))
      if (executorService != null) {
        executorService.shutdown()
        val finished =
          !interrupted && CancelledError
            .catchInterrupt(executorService.awaitTermination(delay.toMillis + 5000L, TimeUnit.MILLISECONDS))
            .fold(_ => { interrupted = true; false }, identity)
        if (!finished) executorService.shutdownNow(): Unit
        executorService = null
      }
      server = None
    }
    if (interrupted) Thread.currentThread().interrupt()
  }

  /**
   * The clock sessions expire by, in milliseconds; a spec replaces it. Monotonic (#4033): only differences are read, and
   * the wall clock may jump, which would expire every session at once or keep an idle one past its timeout.
   */
  private[mcp] def nowMillis(): Long = System.nanoTime() / 1_000_000L

  /** How many Streamable HTTP sessions the server holds. */
  private[mcp] def sessionCount: Int = streamable.sessionCount

  /** How many calls are registered for cancellation, for a spec. */
  private[mcp] def registeredCalls: Int = calls.size + streamable.registeredCalls

  /** Called after a call has run and before it is marked completed; a spec forces an interleaving here. */
  private[mcp] def beforeCallCompletes(): Unit = ()

  /** Called after an HTTP+SSE request is acknowledged and before it is processed; a spec forces an interleaving here. */
  private[mcp] def afterAcknowledged(): Unit = ()

  /** How long an HTTP+SSE stream waits between keepalives, by which a closed stream is noticed; a spec shortens it. */
  private[mcp] def sseKeepAlive: FiniteDuration = 30.seconds

  // ── What the transports share ─────────────────────────────────────────────

  private val served: Seq[MCPServedTool] =
    tools.map(tool => MCPServedTool(tool, annotations.get(tool.name), outputSchemas.get(tool.name)))

  private val requests         = new ToolRequests(logger, options.name, options.version)
  private val resourceRequests = new ResourceRequests(logger, method => s"Method not found: $method")

  // The calls on an HTTP+SSE stream or a stdio client's input; `streamable` keeps those of its own sessions
  private val calls = new RunningCalls(logger, channelOpen, () => beforeCallCompletes())

  // An HTTP+SSE stream's channel is `sse:<id>`; a stdio client's is `stdio:<id>`, open while its input is
  private val SseChannel    = "sse:"
  private val StdioChannel  = "stdio:"
  private val stdioChannels = ConcurrentHashMap.newKeySet[String]()

  private def channelOpen(channel: String): Boolean =
    if (channel.startsWith(SseChannel)) sseConnections.containsKey(channel.stripPrefix(SseChannel))
    else stdioChannels.contains(channel)

  // Streamable HTTP: one caller, which MCPHandler has already let in, and one list of tools. Lazy because the hooks call
  // this server, which is not initialized until a subclass's constructor has run
  private lazy val streamable: MCPHttpHandler[Unit] =
    new MCPHttpHandler[Unit](
      MCPHandlerOptions(
        options.name,
        options.version,
        sessionIdleTimeout = options.sessionIdleTimeout,
        maxSessions = options.maxSessions
      ),
      new MCPServer.OneCaller(served, resources, prompts, options.instructions),
      MCPHttpHandler.Hooks(logger, () => nowMillis(), () => beforeCallCompletes())
    )

  // ── Stdio transport (#3403) ──────────────────────────────────────────────

  /**
   * Serves one client over `in` and `out` (#3403): newline-delimited JSON-RPC, one message per line, read until `in`
   * ends. Nothing but JSON-RPC messages is written to `out`. Each of [[RunningCalls.Cancellable]] runs on a virtual
   * thread of its own, so a `notifications/cancelled` read while it runs interrupts it; at the end of `in` the session
   * is over and the calls still running are cancelled, as when an HTTP session ends (#3330), and waited for up to
   * `drain`. A line longer than the HTTP transports' 10 MiB body limit is refused unread.
   */
  private[mcp] def serveStdio(in: java.io.InputStream, out: java.io.OutputStream, drain: FiniteDuration): Unit = {
    val channel = StdioChannel + UUID.randomUUID().toString
    stdioChannels.add(channel)
    val writer = new java.io.BufferedWriter(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8))
    def send(message: String): Unit = writer.synchronized {
      uninterrupted(Try { writer.write(message); writer.write('\n'); writer.flush() }).failed.foreach { e =>
        logger.warn(s"Could not write to the stdio client: ${e.getMessage}")
      }
    }
    val threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
    val reader  = new MCPServer.LineReader(in, MCPServer.MaxMessageBytes)
    logger.info(s"MCPServer '${options.name}' serving ${tools.size} tools over stdio")

    // A handler that throws is answered with an internal error, so the client never waits out its timeout for a call
    // that has already failed; a cancelled call is still answered with nothing
    def answer(registration: Registration, request: JsonRpcRequest, id: ujson.Value): Unit =
      attempt(dispatch(registration, request, MCPServer.LatestVersion)) match {
        case Success(reply) => reply.foreach(r => send(renderReply(id, r)))
        case Failure(e) =>
          logger.error(s"${request.method} ${request.id} failed: ${e.getClass.getSimpleName}")
          send(errorReply(id, MCPErrorCodes.INTERNAL_ERROR, s"${request.method} failed"))
      }

    @scala.annotation.tailrec
    def loop(): Unit = reader.next() match {
      case MCPServer.Line.End => ()
      case MCPServer.Line.TooLong =>
        logger.warn("A stdio message exceeded the size limit and was skipped")
        send(errorReply(ujson.Null, MCPErrorCodes.INVALID_REQUEST, "Payload too large"))
        loop()
      case MCPServer.Line.Text(text) =>
        // a line nested deeper than BoundedJson.MaxDepth is valid JSON, but an invalid request: refused unparsed, so
        // nothing that handles it later overflows the stack (#4139)
        if (text.trim.nonEmpty) BoundedJson.read(text) match {
          case Left(BoundedJson.TooDeep()) =>
            send(errorReply(ujson.Null, MCPErrorCodes.INVALID_REQUEST, tooDeepMessage))
          case Left(_) => send(errorReply(ujson.Null, MCPErrorCodes.PARSE_ERROR, "Parse error"))
          case Right(json) =>
            classify(json) match {
              case Incoming.Request(request, id) if cancellable(request.method) =>
                // registered before it runs, so a cancel read next is never lost
                val registration = calls.register(Some(channel), id)
                threads.execute(() => answer(registration, request, id))
              case Incoming.Request(request, id)       => answer(None, request, id)
              case Incoming.Notification(notification) => calls.handleNotification(Some(channel), notification)
              case Incoming.ClientResponse             => ()
              case Incoming.Invalid(id, message)       => send(errorReply(id, MCPErrorCodes.INVALID_REQUEST, message))
            }
        }
        loop()
    }

    loop()
    // the client closed its end: the session is over, and no reply could reach it
    stdioChannels.remove(channel)
    calls.cancelChannel(channel, "the stdio client closed its input")
    threads.shutdown()
    CancelledError.catchInterrupt(threads.awaitTermination(drain.toMillis, TimeUnit.MILLISECONDS)) match {
      case Left(_)  => Thread.currentThread().interrupt()
      case Right(_) => ()
    }
    logger.info(s"MCPServer '${options.name}' stdio session ended")
  }

  /** Whether `method` runs the application's code here: a method this server does not have is answered at once. */
  private def cancellable(method: String): Boolean = method match {
    case "resources/read" => resources.nonEmpty
    case "prompts/get"    => prompts.nonEmpty
    case _                => RunningCalls.Cancellable(method)
  }

  // Dispatch a JSON-RPC request for the SSE transport (no HTTP session management); `None` for a cancelled call
  private def processSSERequest(registration: Registration, request: JsonRpcRequest): Option[JsonRpcResponse] =
    dispatch(registration, request, "2024-11-05")

  /**
   * A request on a transport without HTTP sessions (HTTP+SSE, stdio): `initialize` answered with the client's version
   * or `fallback`, `ping`, the lists and a registered call; `None` for a cancelled call.
   */
  private def dispatch(registration: Registration, request: JsonRpcRequest, fallback: String): Option[JsonRpcResponse] =
    request.method match {
      case "initialize" =>
        val version = requests.negotiate(request, fallback)
        logger.info(s"initialize: protocol $version")
        val result = requests.initialize(version, options.instructions, resources.nonEmpty, prompts.nonEmpty)
        Some(JsonRpcResponse(id = request.id, result = Some(result)))
      case "ping"                     => Some(JsonRpcResponse(id = request.id, result = Some(ujson.Obj())))
      case "tools/list"               => Some(requests.list(request, served))
      case "tools/call"               => calls.runRegistered(registration, request)(requests.call(request, served))
      case "resources/list"           => Some(resourceRequests.listResources(request, resources))
      case "resources/templates/list" => Some(resourceRequests.listTemplates(request, resources))
      case "resources/read" =>
        calls.runRegistered(registration, request)(resourceRequests.read(request, resources))
      case "prompts/list" => Some(resourceRequests.listPrompts(request, prompts))
      case "prompts/get"  => calls.runRegistered(registration, request)(resourceRequests.getPrompt(request, prompts))
      case other =>
        Some(
          JsonRpcResponse(
            id = request.id,
            error = Some(JsonRpcError(MCPErrorCodes.METHOD_NOT_FOUND, s"Method not found: $other", None))
          )
        )
    }

  // HTTP handler – entry point for all incoming requests
  private class MCPHandler(base: String) extends HttpHandler {
    private val ssePath      = MCPServer.endpointPath(base, "/sse")
    private val messagesPath = MCPServer.endpointPath(base, "/messages")

    override def handle(exchange: HttpExchange): Unit = {
      // DNS-rebinding gate (#3069), before the key: a rebound page is same-origin to the browser, so only the
      // name it used (Host) and the page's origin (Origin) give it away.
      if (exchange.getRequestHeaders.getFirst("Host") == null) {
        // RFC 9112 section 3.2: a request without Host is answered 400. Newer JDK HttpServers send that themselves
        // before any handler runs; this makes an older one answer the same.
        sendErrorResponse(exchange, 400, "Bad Request: missing Host header")
        return
      }
      if (!MCPServer.hostAllowed(exchange.getRequestHeaders.getFirst("Host"), loopbackBound, allowedHostNames)) {
        sendErrorResponse(exchange, 403, "Forbidden: Host not allowed")
        return
      }
      if (!MCPServer.originAllowed(exchange.getRequestHeaders.getFirst("Origin"), allowedOriginValues)) {
        sendErrorResponse(exchange, 403, "Forbidden: Origin not allowed")
        return
      }

      // Authentication gate – checked before any routing
      if (!isAuthorized(exchange)) {
        send(exchange, MCPHttpHandler.unauthorized("Bearer"))
        return
      }

      val method = exchange.getRequestMethod
      val path   = exchange.getRequestURI.getPath
      logger.debug(s"$method $path")

      attempt {
        (method, path) match {
          case ("GET", `ssePath`) => handleSSEGet(exchange)
          case ("POST", `messagesPath`) =>
            if (MCPServer.isJson(exchange.getRequestHeaders.getFirst("Content-Type"))) handleSSEPost(exchange)
            else send(exchange, MCPHttpHandler.notJson)
          case (_, p) if MCPServer.isBasePath(base, p) =>
            val header = (name: String) => Option(exchange.getRequestHeaders.getFirst(name))
            send(exchange, streamable.serve((), method, header, () => readBody(exchange)))
          case _ =>
            // the context is registered for the whole base, so HttpServer sends every path under it here (#4460)
            sendErrorResponse(exchange, 404, s"Not found: $path")
        }
      }.recover { case e =>
        logger.error(s"Unhandled error in $method $path: ${e.getMessage}", e)
        Try(sendErrorResponse(exchange, 500, "Internal server error"))
      }
    }

    private def isAuthorized(exchange: HttpExchange): Boolean =
      options.apiKey match {
        case None => true
        case Some(key) =>
          Option(exchange.getRequestHeaders.getFirst("Authorization"))
            .flatMap(MCPHttpRequest.bearerToken)
            // Constant-time comparison: avoids leaking the key via response-timing side-channels.
            .exists(token =>
              MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), key.reveal.getBytes(StandardCharsets.UTF_8))
            )
      }

    // ── SSE transport (MCP 2024-11-05) ──────────────────────────────────────

    private def handleSSEGet(exchange: HttpExchange): Unit = {
      val sessionId = UUID.randomUUID().toString
      val queue     = new LinkedBlockingQueue[Option[String]]()
      sseConnections.put(sessionId, SSEConnection(sessionId, queue))

      // Where the client POSTs: a path (#3081), which it resolves against the stream's URL, so it keeps the scheme,
      // host and port it reached the server by (a server bound to 0.0.0.0, or behind TLS, has no loopback URL to give).
      // Built from the base, so a server at "/" sends "/messages" and not "//messages" (#4460)
      val messageUrl = MCPServer.endpointPath(base, s"/messages?sessionId=$sessionId")

      exchange.getResponseHeaders.set("Content-Type", "text/event-stream")
      exchange.getResponseHeaders.set("Cache-Control", "no-cache")
      exchange.getResponseHeaders.set("Connection", "keep-alive")
      exchange.sendResponseHeaders(200, 0) // 0 = chunked transfer encoding

      val os = exchange.getResponseBody

      def writeEvent(event: String): Boolean =
        Try { os.write(event.getBytes("UTF-8")); os.flush() }.isSuccess

      // scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordFinally
      // Manual try/finally (not Using) because the "resource" is the long-lived streaming loop
      // below: cleanup must run when the poll loop exits normally OR the client disconnects
      // mid-stream, which does not fit Using's single-expression scope. Suppression is limited to
      // this handler.
      try {
        // Per MCP 2024-11-05 spec: first SSE event tells the client where to POST
        if (!writeEvent(s"event: endpoint\ndata: $messageUrl\n\n")) {
          logger.warn(s"SSE($sessionId) client disconnected before endpoint event")
          return
        }
        logger.info("SSE connection opened")

        var running = true
        while (running)
          queue.poll(sseKeepAlive.toMillis, TimeUnit.MILLISECONDS) match {
            case null        => running = writeEvent(": keepalive\n\n")
            case None        => running = false // close signal from stop()
            case Some(event) => running = writeEvent(event)
          }
      } finally {
        sseConnections.remove(sessionId)
        // the stream is the session: its replies have nowhere to go, so its running calls are cancelled (#3330)
        calls.cancelChannel(SseChannel + sessionId, "its SSE stream closed")
        Try(os.close())
        exchange.close()
        logger.info("SSE connection closed")
      }
      // scalafix:on
    }

    private def handleSSEPost(exchange: HttpExchange): Unit = {
      val sessionId = Option(exchange.getRequestURI.getQuery)
        .getOrElse("")
        .split("&")
        .find(_.startsWith("sessionId="))
        .map(_.stripPrefix("sessionId="))

      sessionId match {
        case None =>
          sendErrorResponse(exchange, 400, "Missing sessionId query parameter")
        case Some(sid) =>
          Option(sseConnections.get(sid)) match {
            case None =>
              // 404, as for a Streamable HTTP session: the client opens a new stream (#3081)
              sendErrorResponse(exchange, 404, "Unknown SSE session")
            case Some(conn) =>
              val result =
                readBodyWithLimit(exchange).map(BoundedJson.read(_))

              result match {
                case Failure(MCPHttpHandler.PayloadTooLarge) =>
                  send(exchange, MCPHttpHandler.payloadTooLarge)
                case Failure(e) =>
                  logger.error(s"SSE($sid) bad request: ${e.getMessage}")
                  sendErrorResponse(exchange, 400, "Bad request")
                // nested deeper than BoundedJson.MaxDepth: refused as a bad request, as malformed JSON is (#4139)
                case Success(Left(_)) =>
                  sendErrorResponse(exchange, 400, "Bad request")
                case Success(Right(json)) =>
                  classify(json) match {
                    case Incoming.Request(request, id) =>
                      logger.debug(s"SSE request: ${request.method} (id=${request.id})")
                      // POST returns 202 Accepted at once; the reply is delivered via the SSE stream, so a long tool
                      // call does not hold the POST, and a cancellation can arrive while it runs. A call is
                      // registered before the 202, so a cancel the client sends once it is acknowledged is never lost.
                      val registration =
                        if (cancellable(request.method)) calls.register(Some(SseChannel + sid), id)
                        else None
                      Try(send(exchange, MCPHttpResponse.accepted)) match {
                        case Failure(e) =>
                          calls.unregister(registration)
                          throw e
                        case Success(()) =>
                          afterAcknowledged()
                          // the POST is already answered 202: a handler that throws is answered on the stream with
                          // an internal error, or the client would wait out its timeout for a call that has failed
                          val reply = attempt(processSSERequest(registration, request)) match {
                            case Success(r) => r.map(renderReply(id, _))
                            case Failure(e) =>
                              logger.error(s"SSE ${request.method} ${request.id} failed: ${e.getClass.getSimpleName}")
                              Some(errorReply(id, MCPErrorCodes.INTERNAL_ERROR, s"${request.method} failed"))
                          }
                          // unbounded, so offer neither blocks nor throws; put throws on an interrupted thread
                          reply.foreach(r => conn.queue.offer(Some(s"event: message\ndata: $r\n\n")): Unit)
                      }
                    case Incoming.Notification(notification) =>
                      calls.handleNotification(Some(SseChannel + sid), notification)
                      send(exchange, MCPHttpResponse.accepted)
                    case Incoming.ClientResponse =>
                      // A response to a server request: this server sends none, so there is nothing to match it to.
                      send(exchange, MCPHttpResponse.accepted)
                    case Incoming.Invalid(id, message) =>
                      send(
                        exchange,
                        MCPHttpResponse.json(400, errorReply(id, MCPErrorCodes.INVALID_REQUEST, message))
                      )
                  }
              }
          }
      }
    }

    // ── HTTP helpers ─────────────────────────────────────────────────────────

    private def send(exchange: HttpExchange, response: MCPHttpResponse): Unit =
      uninterrupted(write(exchange, response))

    private def write(exchange: HttpExchange, response: MCPHttpResponse): Unit = {
      response.headers.foreach { case (name, value) => exchange.getResponseHeaders.set(name, value) }
      if (response.body.isEmpty) {
        exchange.sendResponseHeaders(response.status, -1)
        exchange.close()
      } else {
        exchange.getResponseHeaders.set("Content-Length", response.body.length.toString)
        exchange.sendResponseHeaders(response.status, response.body.length.toLong)
        Using(exchange.getResponseBody) { os =>
          os.write(response.body)
          os.flush()
        }.failed.foreach(e => logger.warn(s"Failed to write response: ${e.getMessage}"))
      }
    }

    private def sendErrorResponse(exchange: HttpExchange, code: Int, message: String): Unit =
      send(exchange, MCPHttpResponse.text(code, message))

    /** The body, refused unread when its `Content-Length` is over the limit. */
    private def readBody(exchange: HttpExchange): Try[String] = {
      val declared = Option(exchange.getRequestHeaders.getFirst("Content-Length")).flatMap(_.toLongOption)
      if (declared.exists(_ > MCPServer.MaxMessageBytes)) Failure(MCPHttpHandler.PayloadTooLarge)
      else readBodyWithLimit(exchange)
    }

    private def readBodyWithLimit(exchange: HttpExchange): Try[String] =
      Using(exchange.getRequestBody) { is =>
        val buffer    = new Array[Byte](4096)
        val out       = new java.io.ByteArrayOutputStream()
        var total     = 0
        var bytesRead = is.read(buffer)
        var overflow  = false

        while (bytesRead != -1 && !overflow) {
          total += bytesRead
          if (total > MCPServer.MaxMessageBytes) {
            overflow = true
          } else {
            out.write(buffer, 0, bytesRead)
            bytesRead = is.read(buffer)
          }
        }

        if (overflow) Failure(MCPHttpHandler.PayloadTooLarge)
        else Success(out.toString("UTF-8"))
      }.flatten
  }
}

object MCPServer {

  /** Everyone is one caller, offered `served`: the server has checked its one key before it asks. */
  final private class OneCaller(
    served: Seq[MCPServedTool],
    servedResources: Seq[MCPServedResource],
    servedPrompts: Seq[MCPServedPrompt],
    serverInstructions: Option[String]
  ) extends MCPAccess[Unit] {
    def authenticate(request: MCPHttpRequest): Option[Unit] = Some(())
    def tools(caller: Unit): Seq[MCPServedTool]             = served

    override def resources(caller: Unit): Seq[MCPServedResource] = servedResources
    override def prompts(caller: Unit): Seq[MCPServedPrompt]     = servedPrompts
    override def instructions(caller: Unit): Option[String]      = serverInstructions
  }

  /**
   * A server for `registry`'s tools (#3406), each listed with the annotations that state the `ToolHints` the registry
   * reports for it when it is a `ToolHintSource` (`BuiltinTools.registry`, an `MCPToolRegistry`); `annotations` given
   * here win. A tool the registry has no hints for is listed without annotations.
   *
   * @param outputSchemas the `outputSchema` to list, by tool name
   * @param resources     the resources to list and read
   * @param prompts       the prompts to list and fill in
   */
  def fromRegistry(
    options: MCPServerOptions,
    registry: ToolRegistry,
    annotations: Map[String, MCPToolAnnotations] = Map.empty,
    outputSchemas: Map[String, ujson.Value] = Map.empty,
    resources: Seq[MCPServedResource] = Seq.empty,
    prompts: Seq[MCPServedPrompt] = Seq.empty
  ): MCPServer = {
    val tools = registry.tools
    new MCPServer(
      options,
      tools,
      annotationsFrom(registry, tools) ++ annotations,
      outputSchemas,
      resources,
      prompts
    )
  }

  /** The annotations stating the hints `registry` reports for `tools`, when it is a `ToolHintSource`. */
  private[mcp] def annotationsFrom(
    registry: ToolRegistry,
    tools: Seq[ToolFunction[_]]
  ): Map[String, MCPToolAnnotations] =
    registry match {
      case source: ToolHintSource =>
        tools.flatMap(t => source.toolHints(t.name).map(h => t.name -> MCPToolAnnotations.fromToolHints(h))).toMap
      case _ => Map.empty
    }

  // scalafix:off DisableSyntax.NoKeywordCatch
  /**
   * `Try`, for what answers a client: it also catches a `LinkageError` (a tool whose jar is missing) and a
   * `StackOverflowError`, so the client is told and does not wait for its timeout. An error of the JVM itself, such as an
   * `OutOfMemoryError`, is thrown on.
   */
  private[mcp] def attempt[A](body: => A): Try[A] =
    try Success(body)
    catch { case e @ (_: LinkageError | _: StackOverflowError | NonFatal(_)) => Failure(e) }
  // scalafix:on DisableSyntax.NoKeywordCatch

  /**
   * Runs `write`, which sends a reply, with this thread's interrupt taken off, and sets it again after: a channel that
   * an interrupted thread writes to is closed, and the reply would be lost.
   */
  private def uninterrupted[A](write: => A): A = {
    val interrupted = Thread.interrupted()
    val written     = Try(write)
    if (interrupted) Thread.currentThread().interrupt()
    written.fold(e => throw e, identity)
  }

  /** The protocol versions the server speaks, newest first in [[LatestVersion]]. */
  val SupportedVersions: Set[String] = Set("2025-06-18", "2025-03-26", "2024-11-05")

  /**
   * The base path `path` configures (#4460): it must start with `/`, which `HttpServer.createContext` requires, and its
   * trailing slashes are dropped, so `"/"` is the root and `"/mcp/"` is `"/mcp"`. A path without a leading `/` names no
   * base, and is refused before anything is bound.
   */
  private[mcp] def basePath(path: String): Either[IllegalArgumentException, String] =
    if (!path.startsWith("/")) Left(new IllegalArgumentException(s"MCPServerOptions.path must start with '/': '$path'"))
    else {
      val base = path.reverse.dropWhile(_ == '/').reverse
      Right(if (base.isEmpty) "/" else base)
    }

  /** The path of `suffix` under `base`: the root base joins them without the `//` a client reads as a host (#4460). */
  private[mcp] def endpointPath(base: String, suffix: String): String =
    if (base == "/") suffix else base + suffix

  /** Whether `path` names `base` itself, with or without a trailing `/`. */
  private[mcp] def isBasePath(base: String, path: String): Boolean =
    path == base || path == endpointPath(base, "/")

  /** The version `initialize` answers with when the client offers one the server does not speak. */
  val LatestVersion: String = "2025-06-18"

  /** The largest message read from a client, on any transport. */
  private[mcp] val MaxMessageBytes: Int = 10 * 1024 * 1024

  /** One line read from a stdio client. */
  private[mcp] enum Line {
    case Text(text: String)
    case TooLong
    case End
  }

  /**
   * Reads `in` line by line, as UTF-8, a line at most `limit` bytes: a longer one is skipped to its end and reported
   * [[Line.TooLong]], so a client cannot make the server hold an unbounded line. A read that fails is the end.
   */
  final private[mcp] class LineReader(in: java.io.InputStream, limit: Int) {
    private val buffered = new java.io.BufferedInputStream(in)

    def next(): Line = {
      val line     = new java.io.ByteArrayOutputStream()
      var tooLong  = false
      var finished = false
      var ended    = false
      while (!finished) {
        val b = Try(buffered.read()).getOrElse(-1)
        if (b == -1) { finished = true; ended = true }
        else if (b == '\n') finished = true
        else if (line.size() < limit) line.write(b)
        else tooLong = true
      }
      if (tooLong) Line.TooLong
      else if (ended && line.size() == 0) Line.End
      else {
        val text = line.toString(StandardCharsets.UTF_8)
        Line.Text(if (text.endsWith("\r")) text.dropRight(1) else text)
      }
    }
  }

  /**
   * Maximum number of threads (and therefore concurrent connections) the server will service.
   * Threads are created on demand and reaped after 60s idle; beyond this ceiling new connections
   * are rejected until capacity frees up. Long-lived SSE streams each occupy one thread.
   */
  val MaxServerThreads: Int = 256

  // ── DNS-rebinding checks (#3069) ───────────────────────────────────────────

  private val LoopbackIPv4 = """127\.\d{1,3}\.\d{1,3}\.\d{1,3}""".r

  /** A loopback host name as it appears in a `Host` header or an origin: no DNS lookup, so nothing to rebind. */
  private def isLoopbackName(name: String): Boolean =
    name == "localhost" || name == "[::1]" || LoopbackIPv4.matches(name)

  /** The host name a `Host` header names, without its port, in lower case: `[::1]:8080` is `[::1]`. */
  private[mcp] def hostName(header: String): String = {
    val value = header.trim.toLowerCase(java.util.Locale.ROOT)
    if (value.startsWith("[")) value.indexOf(']') match {
      case -1  => value
      case end => value.substring(0, end + 1)
    }
    else
      value.indexOf(':') match {
        case -1    => value
        case colon => value.substring(0, colon)
      }
  }

  /**
   * The host name an `allowedHosts` setting names, as [[hostName]] reads it from a request. An IPv6 address is in
   * brackets there, and may be set without them: it has more than one colon, a name with a port has one.
   */
  private[mcp] def allowedHostName(setting: String): String = {
    val value = setting.trim
    hostName(if (!value.startsWith("[") && value.count(_ == ':') > 1) s"[$value]" else value)
  }

  /**
   * Whether a request naming `header` as its `Host` is served. A loopback name always is. A server bound to a
   * loopback interface, or given `allowedHosts`, serves no other name except those: a DNS-rebound page names its
   * own. A server bound to another interface without `allowedHosts` cannot know its names, and serves any.
   */
  private[mcp] def hostAllowed(header: String, loopbackBound: Boolean, allowed: Set[String]): Boolean =
    Option(header).map(hostName) match {
      case Some(name) if isLoopbackName(name) || allowed.contains(name) => true
      case _                                                            => !loopbackBound && allowed.isEmpty
    }

  private[mcp] def normalizeOrigin(origin: String): String =
    origin.trim.toLowerCase(java.util.Locale.ROOT).stripSuffix("/")

  /** Whether a request with this `Origin` is served: none (not a browser), a loopback origin, or an allowed one. */
  private[mcp] def originAllowed(header: String, allowed: Set[String]): Boolean =
    Option(header).map(normalizeOrigin) match {
      case None => true
      case Some(origin) =>
        allowed.contains(origin) ||
        Try(java.net.URI.create(origin)).toOption.exists { uri =>
          Set("http", "https").contains(uri.getScheme) && Option(uri.getHost).exists(isLoopbackName)
        }
    }

  /** Whether a `Content-Type` header declares JSON: `application/json`, with any parameters. */
  private[mcp] def isJson(contentType: String): Boolean =
    // the text before the first `;`: `split(';')(0)` throws on a header with no media type (`;`), as `split` drops the
    // empty strings it would hold, and the request was answered 500 instead of 415 (#3937)
    Option(contentType).exists(_.takeWhile(_ != ';').trim.equalsIgnoreCase("application/json"))
}
