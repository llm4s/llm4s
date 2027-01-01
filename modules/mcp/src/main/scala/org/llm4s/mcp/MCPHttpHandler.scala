package org.llm4s.mcp

import org.llm4s.toolapi.{ ToolFunction, ToolRegistry }
import org.llm4s.util.BoundedJson
import org.slf4j.{ Logger, LoggerFactory }

import java.nio.charset.StandardCharsets
import java.util.UUID
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

/**
 * An HTTP request, as an application's own HTTP server read it, for [[MCPHttpHandler.handle]].
 *
 * `toString` shows header names, never their values.
 *
 * @param method  the HTTP method, in upper case
 * @param path    the path, without the query. The handler does not route by it: it is there for [[MCPAccess]]
 * @param headers the headers, names in any case; the values of a repeated header joined with a comma
 * @param body    the body, empty for a request without one
 */
final case class MCPHttpRequest private (
  method: String,
  path: String,
  headers: Map[String, String],
  body: Array[Byte]
) {

  /** The header called `name`, whatever its case. */
  def header(name: String): Option[String] =
    headers.collectFirst { case (key, value) if key.equalsIgnoreCase(name) => value }

  /** The token of an `Authorization: Bearer <token>` header. */
  def bearerToken: Option[String] = header("Authorization").flatMap(MCPHttpRequest.bearerToken)

  override def toString: String =
    s"MCPHttpRequest($method $path, headers = ${headers.keys.toSeq.sorted.mkString("[", ", ", "]")}, " +
      s"body = ${body.length} bytes)"
}

object MCPHttpRequest {

  def apply(method: String, path: String, headers: Map[String, String], body: Array[Byte]): MCPHttpRequest =
    new MCPHttpRequest(method, path, headers, body)

  /** The token an `Authorization` header's value carries, if it is a `Bearer` one. */
  private[mcp] def bearerToken(authorization: String): Option[String] =
    Option(authorization.trim).collect {
      case value if value.length > 7 && value.substring(0, 7).equalsIgnoreCase("Bearer ") => value.substring(7)
    }
}

/**
 * The answer to an [[MCPHttpRequest]], for the application's HTTP server to send as it is.
 *
 * @param status  the HTTP status
 * @param headers the headers to send, `Content-Type` among them when there is a body; `Content-Length` is left to the
 *                HTTP server
 * @param body    the body; empty when there is none, as for a 202
 */
final case class MCPHttpResponse private (status: Int, headers: Map[String, String], body: Array[Byte])

object MCPHttpResponse {

  def apply(status: Int, headers: Map[String, String], body: Array[Byte]): MCPHttpResponse =
    new MCPHttpResponse(status, headers, body)

  private[mcp] def text(status: Int, message: String, headers: (String, String)*): MCPHttpResponse =
    of(status, "text/plain", message, headers)

  private[mcp] def json(status: Int, body: String, headers: (String, String)*): MCPHttpResponse =
    of(status, "application/json", body, headers)

  /** Streamable HTTP: an accepted notification or response is a 202 with no body. */
  private[mcp] def accepted: MCPHttpResponse = new MCPHttpResponse(202, Map.empty, Array.emptyByteArray)

  private def of(status: Int, contentType: String, body: String, headers: Seq[(String, String)]) =
    new MCPHttpResponse(status, headers.toMap + ("Content-Type" -> contentType), body.getBytes(StandardCharsets.UTF_8))
}

/**
 * A tool as a server offers it: the `ToolFunction`, with what `tools/list` says about it.
 *
 * @param annotations  the hints to list (`readOnlyHint`, `destructiveHint`, ...); without them it is listed without
 * @param outputSchema the JSON Schema, an object, of the `structuredContent` the tool returns (#3406)
 */
final case class MCPServedTool private (
  tool: ToolFunction[?],
  annotations: Option[MCPToolAnnotations],
  outputSchema: Option[ujson.Value]
) {
  def withAnnotations(annotations: MCPToolAnnotations): MCPServedTool         = copy(annotations = Some(annotations))
  def withAnnotations(annotations: Option[MCPToolAnnotations]): MCPServedTool = copy(annotations = annotations)
  def withOutputSchema(outputSchema: ujson.Value): MCPServedTool              = copy(outputSchema = Some(outputSchema))
  def withOutputSchema(outputSchema: Option[ujson.Value]): MCPServedTool      = copy(outputSchema = outputSchema)
}

object MCPServedTool {

  def apply(
    tool: ToolFunction[?],
    annotations: Option[MCPToolAnnotations] = None,
    outputSchema: Option[ujson.Value] = None
  ): MCPServedTool = new MCPServedTool(tool, annotations, outputSchema)

  /** `registry`'s tools, each with the annotations that state the `ToolHints` the registry reports for it. */
  def fromRegistry(registry: ToolRegistry): Seq[MCPServedTool] = {
    val tools       = registry.tools
    val annotations = MCPServer.annotationsFrom(registry, tools)
    tools.map(tool => MCPServedTool(tool, annotations.get(tool.name)))
  }
}

/**
 * Who may use an [[MCPHttpHandler]], and what each caller is offered.
 *
 * Every method is asked again on every request that needs it, on the thread that handles the request, so it must be
 * safe to call from many threads and quick to answer.
 *
 * @tparam C a caller. Callers are compared with `==`: two requests come from the same one when their `C`s are equal. So
 *           make it a stable id, such as a project's, and never the token: a caller that gets a new token would lose
 *           its session
 */
trait MCPAccess[C] {

  /**
   * Who sent `request`; `None` is answered 401, with [[MCPHandlerOptions]]' `challenge`. Asked on every request, so a
   * token that is withdrawn stops working at once, in an open session too.
   */
  def authenticate(request: MCPHttpRequest): Option[C]

  /**
   * What `caller` may list and call. Any other tool is unknown to it. Build the tools for `caller`, so that a handler
   * knows who is calling.
   */
  def tools(caller: C): Seq[MCPServedTool]

  /**
   * What `caller` may list and read. To a caller with none the server has no `resources` capability: it is told so when
   * its session opens, so one that gets its first later has to start a new session to know.
   */
  def resources(caller: C): Seq[MCPServedResource] = Nil

  /** What `caller` may list and fill in; none is as for [[resources]]. */
  def prompts(caller: C): Seq[MCPServedPrompt] = Nil

  /** How to use the server as a whole, for `caller`'s model: the `instructions` of the `initialize` result. */
  def instructions(caller: C): Option[String] = None
}

/**
 * Settings of an [[MCPHttpHandler]].
 *
 * Build one with [[MCPHandlerOptions.apply]] and change it with the `with*` setters; the constructor and `copy` are
 * private, so a new field never breaks callers.
 *
 * @param name               server name reported by `initialize`
 * @param version            server version reported by `initialize`
 * @param allowedHosts       the host names you serve. By default `Host` is not checked, because the handler can't know
 *                           them, so set this: it protects against DNS rebinding, where a web page points a name of
 *                           its own at your server's address and so passes the browser's same-origin check. Once
 *                           set, a request whose `Host` is neither one of these nor a loopback name is answered 403;
 *                           the port and the case do not matter, nor do the brackets of an IPv6 address
 * @param allowedOrigins     origins (`scheme://host[:port]`, ignoring case), besides the loopback ones, whose browser
 *                           requests are served; any other `Origin` is answered 403. A request without `Origin` (not
 *                           from a browser) is unaffected. Empty by default; `None` checks no `Origin`, for an
 *                           application that does
 * @param sessionIdleTimeout how long a session may go unused before it expires; a request naming an expired one is
 *                           answered 404, and the client starts a new one
 * @param maxSessions        the most sessions kept at once, for all callers together. One beyond it evicts, of the
 *                           caller that then has the most, the session unused for longest
 * @param challenge          the `WWW-Authenticate` header of a 401. For clients that look for an authorization server,
 *                           add the URL of the protected resource metadata:
 *                           `Bearer resource_metadata="https://api.example.com/.well-known/oauth-protected-resource"`
 */
final case class MCPHandlerOptions private (
  name: String,
  version: String,
  allowedHosts: Option[Set[String]],
  allowedOrigins: Option[Set[String]],
  sessionIdleTimeout: FiniteDuration,
  maxSessions: Int,
  challenge: String
) {
  def withName(name: String): MCPHandlerOptions                           = copy(name = name)
  def withVersion(version: String): MCPHandlerOptions                     = copy(version = version)
  def withAllowedHosts(hosts: Set[String]): MCPHandlerOptions             = copy(allowedHosts = Some(hosts))
  def withAllowedHosts(hosts: Option[Set[String]]): MCPHandlerOptions     = copy(allowedHosts = hosts)
  def withAllowedOrigins(origins: Set[String]): MCPHandlerOptions         = copy(allowedOrigins = Some(origins))
  def withAllowedOrigins(origins: Option[Set[String]]): MCPHandlerOptions = copy(allowedOrigins = origins)
  def withSessionIdleTimeout(sessionIdleTimeout: FiniteDuration): MCPHandlerOptions =
    copy(sessionIdleTimeout = sessionIdleTimeout)
  def withMaxSessions(maxSessions: Int): MCPHandlerOptions = copy(maxSessions = maxSessions)
  def withChallenge(challenge: String): MCPHandlerOptions  = copy(challenge = challenge)
}

object MCPHandlerOptions {

  def apply(
    name: String,
    version: String,
    allowedHosts: Option[Set[String]] = None,
    allowedOrigins: Option[Set[String]] = Some(Set.empty),
    sessionIdleTimeout: FiniteDuration = 30.minutes,
    maxSessions: Int = 1000,
    challenge: String = "Bearer"
  ): MCPHandlerOptions =
    new MCPHandlerOptions(name, version, allowedHosts, allowedOrigins, sessionIdleTimeout, maxSessions, challenge)
}

/**
 * An MCP server without a listener (#4353): the application mounts it as a route of the HTTP server it already has, and
 * [[MCPAccess]] says who is calling and which tools, resources and prompts each caller gets.
 *
 * {{{
 * val handler = new MCPHttpHandler(MCPHandlerOptions("orders", "1.0.0"), access)
 *
 * // in the route for POST, GET and DELETE on /mcp, on a thread that may block:
 * val response = handler.handle(MCPHttpRequest(method, path, headers, body))
 * }}}
 *
 * It speaks Streamable HTTP as [[MCPServer]] does, which serves it through this class: `POST` for a message, each
 * answered with one JSON reply, and `DELETE` to end a session. Any other method is answered 405, `GET` too, since it
 * offers no event stream. The older HTTP+SSE transport is served by [[MCPServer]] alone.
 *
 * === Callers ===
 * A session belongs to the caller that opened it. To any other caller it does not exist: naming it is answered 404,
 * for a call, a `notifications/cancelled` and a `DELETE` alike. A tool, a resource or a prompt a caller was not given
 * is unknown to it.
 *
 * === Threads ===
 * [[handle]] is safe to call from many threads. It returns when the tool, read or prompt does, so call it on a
 * thread that may block.
 *
 * @param options server name and limits
 * @param access  who may call, and what each caller is offered
 */
final class MCPHttpHandler[C] private[mcp] (
  options: MCPHandlerOptions,
  access: MCPAccess[C],
  hooks: MCPHttpHandler.Hooks
) extends AutoCloseable {
  import JsonRpcMessages.{ Incoming, classify, errorReply, renderReply }
  import MCPHttpHandler.*

  def this(options: MCPHandlerOptions, access: MCPAccess[C]) = this(options, access, MCPHttpHandler.Hooks())

  private val logger = hooks.logger

  @volatile private var closed = false

  private val allowedHosts   = options.allowedHosts.map(_.map(MCPServer.allowedHostName))
  private val allowedOrigins = options.allowedOrigins.map(_.map(MCPServer.normalizeOrigin))

  private val requests  = new ToolRequests(logger, options.name, options.version)
  private val resources = new ResourceRequests(logger, _ => "Method not found")
  private val sessions =
    new MCPSessions[C](logger, options.sessionIdleTimeout, options.maxSessions, hooks.nowMillis)
  private val calls = new RunningCalls(logger, channelOpen, hooks.beforeCallCompletes)

  /** How many sessions are kept. */
  private[mcp] def sessionCount: Int = sessions.size

  /** How many calls are running or about to. */
  private[mcp] def registeredCalls: Int = calls.size

  private def channelOpen(channel: String): Boolean =
    !closed && (channel.startsWith(Sessionless) || sessions.contains(channel))

  /**
   * Answers `request`, blocking until the tool, read or prompt it runs has returned. It does not throw for a request it
   * cannot serve: an [[MCPAccess]] that throws is answered 500, for a missing class too. Only an error of the JVM
   * itself, such as an `OutOfMemoryError`, is thrown on.
   */
  def handle(request: MCPHttpRequest): MCPHttpResponse = {
    // scalafix:off DisableSyntax.NoKeywordCatch
    // `Try` lets both a LinkageError (an access whose driver jar is missing) and an InterruptedException through
    val response =
      try admit(request)
      catch {
        case e: InterruptedException =>
          Thread.currentThread().interrupt()
          failed(request, e)
        case e @ (_: LinkageError | NonFatal(_)) => failed(request, e)
      }
    // scalafix:on DisableSyntax.NoKeywordCatch
    response
  }

  private def failed(request: MCPHttpRequest, e: Throwable): MCPHttpResponse = {
    logger.error(s"Unhandled error in ${request.method} ${request.path}: ${e.getMessage}", e)
    MCPHttpResponse.text(500, "Internal server error")
  }

  private def admit(request: MCPHttpRequest): MCPHttpResponse =
    if (!allowedHosts.forall(MCPServer.hostAllowed(request.header("Host").orNull, loopbackBound = true, _)))
      MCPHttpResponse.text(403, "Forbidden: Host not allowed")
    else if (!allowedOrigins.forall(MCPServer.originAllowed(request.header("Origin").orNull, _)))
      MCPHttpResponse.text(403, "Forbidden: Origin not allowed")
    else
      access.authenticate(request) match {
        case None         => unauthorized(options.challenge)
        case Some(caller) => serve(caller, request.method, request.header, () => bodyText(request.body))
      }

  /**
   * Ends every session and cancels the calls still running, as a client's cancellation would. A request that comes
   * later, or whose call was cancelled here, is answered 503.
   */
  def close(): Unit = {
    closed = true
    sessions.closeAll()
    calls.cancelAll("the handler was closed")
  }

  /**
   * Answers a request of `caller`, already let in.
   *
   * @param header   a header's value by its name, in any case
   * @param readBody the body's text; asked only for a `POST` that is JSON. [[PayloadTooLarge]] is answered 413
   */
  private[mcp] def serve(
    caller: C,
    method: String,
    header: String => Option[String],
    readBody: () => Try[String]
  ): MCPHttpResponse =
    if (closed) unavailable
    else
      method match {
        case "POST" if !MCPServer.isJson(header("Content-Type").orNull) => notJson
        case "POST"                                                     => post(caller, header, readBody)
        case "DELETE"                                                   => delete(caller, header)
        case _ => MCPHttpResponse.text(405, "Method not allowed", "Allow" -> "POST, DELETE")
      }

  private def post(caller: C, header: String => Option[String], readBody: () => Try[String]): MCPHttpResponse =
    readBody().map(BoundedJson.read(_)) match {
      // nested deeper than BoundedJson.MaxDepth: valid JSON, but an invalid request, refused unparsed (#4139)
      case Success(Left(BoundedJson.TooDeep())) =>
        invalid(ujson.Null, MCPErrorCodes.INVALID_REQUEST, JsonRpcMessages.tooDeepMessage)

      case Success(Left(e)) =>
        logger.error(s"Failed to parse JSON: ${e.message}")
        invalid(ujson.Null, MCPErrorCodes.PARSE_ERROR, "Parse error")

      case Success(Right(json)) =>
        classify(json) match {
          case Incoming.Request(request, id) =>
            logger.debug(s"Request: ${request.method} (id: ${request.id})")
            answer(caller, header, request, id)
          case Incoming.Notification(notification) =>
            logger.debug(s"Notification: ${notification.method}")
            inSession(caller, header) { session =>
              calls.handleNotification(session, notification)
              MCPHttpResponse.accepted
            }
          case Incoming.ClientResponse =>
            // A response to a server request: this server sends none, so there is nothing to match it to.
            inSession(caller, header)(_ => MCPHttpResponse.accepted)
          case Incoming.Invalid(id, message) =>
            logger.warn(s"Invalid JSON-RPC message: $message")
            invalid(id, MCPErrorCodes.INVALID_REQUEST, message)
        }

      case Failure(PayloadTooLarge) =>
        logger.warn("Payload size exceeded limit")
        payloadTooLarge

      case Failure(e) =>
        logger.error(s"Failed to read the request body: ${e.getMessage}")
        invalid(ujson.Null, MCPErrorCodes.PARSE_ERROR, "Parse error")
    }

  private def answer(
    caller: C,
    header: String => Option[String],
    request: JsonRpcRequest,
    id: ujson.Value
  ): MCPHttpResponse =
    if (request.method == "initialize") initialize(caller, request, id)
    else
      // Absent, the version is 2025-03-26 (specification, "Protocol Version Header"); an unsupported one is a 400
      header("MCP-Protocol-Version").map(_.trim).filterNot(MCPServer.SupportedVersions.contains) match {
        case Some(unsupported) =>
          invalid(
            id,
            MCPErrorCodes.INVALID_PROTOCOL_VERSION,
            s"Unsupported protocol version: $unsupported. Supported: ${MCPServer.SupportedVersions.mkString(", ")}"
          )
        case None =>
          inSession(caller, header, id) { session =>
            request.method match {
              case "ping"           => reply(id, JsonRpcResponse(id = request.id, result = Some(ujson.Obj())), session)
              case "tools/list"     => reply(id, requests.list(request, access.tools(caller)), session)
              case "resources/list" => reply(id, resources.listResources(request, access.resources(caller)), session)
              case "resources/templates/list" =>
                reply(id, resources.listTemplates(request, access.resources(caller)), session)
              case "prompts/list" => reply(id, resources.listPrompts(request, access.prompts(caller)), session)
              case method if RunningCalls.Cancellable(method) =>
                // A call without a session runs on a channel of its own, which no client can name: only close() cancels
                val channel = session.getOrElse(Sessionless + UUID.randomUUID())
                calls.cancellable(Some(channel), id, request)(run(caller, request)) match {
                  case Some(answered) => reply(id, answered, session)
                  case None if closed => unavailable
                  case None           => MCPHttpResponse.accepted // cancelled by the client: no JSON-RPC reply
                }
              case _ =>
                MCPHttpResponse.json(200, errorReply(id, MCPErrorCodes.METHOD_NOT_FOUND, "Method not found"))
            }
          }
      }

  /** Runs one of the [[RunningCalls.Cancellable]] methods. */
  private def run(caller: C, request: JsonRpcRequest): JsonRpcResponse =
    request.method match {
      case "resources/read" => resources.read(request, access.resources(caller))
      case "prompts/get"    => resources.getPrompt(request, access.prompts(caller))
      case _                => requests.call(request, access.tools(caller))
    }

  private def initialize(caller: C, request: JsonRpcRequest, id: ujson.Value): MCPHttpResponse = {
    val protocolVersion = requests.negotiate(request)
    val result = requests.initialize(
      protocolVersion,
      access.instructions(caller),
      resources = access.resources(caller).nonEmpty,
      prompts = access.prompts(caller).nonEmpty
    )
    logger.info(s"Initializing with protocol: $protocolVersion")
    reply(id, JsonRpcResponse(id = request.id, result = Some(result)), Some(sessions.open(caller)))
  }

  /**
   * Runs `serve` with the session the message names (`None` for a client that uses none) when it is a live one of
   * `caller`. An unknown one, an expired one (#3081) and another caller's (#4353) are answered 404 alike, which tells
   * the client to start a new one.
   */
  private def inSession(caller: C, header: String => Option[String], id: ujson.Value = ujson.Null)(
    serve: Option[String] => MCPHttpResponse
  ): MCPHttpResponse = {
    val session = header(SessionHeader).map(_.trim)
    if (session.forall(sessions.touch(_, caller))) serve(session)
    else {
      logger.warn("A request named a session its caller does not have, or an expired one")
      // 404 with a JSON-RPC error, as the reference SDKs answer it
      MCPHttpResponse.json(404, errorReply(id, MCPErrorCodes.SESSION_EXPIRED, "Session not found"))
    }
  }

  private def delete(caller: C, header: String => Option[String]): MCPHttpResponse =
    header(SessionHeader).map(_.trim) match {
      case Some(session) if sessions.close(session, caller) =>
        // the client ended its session: its running calls are cancelled, and their replies not sent (#3330)
        calls.cancelChannel(session, "its session was terminated")
        MCPHttpResponse.json(200, """{"status":"session_terminated"}""")
      case Some(_) => MCPHttpResponse.text(404, "Session not found")
      case None    => MCPHttpResponse.text(400, "Missing mcp-session-id header")
    }

  private def reply(id: ujson.Value, response: JsonRpcResponse, session: Option[String]): MCPHttpResponse =
    MCPHttpResponse.json(200, renderReply(id, response), session.map(SessionHeader -> _).toSeq*)

  private def invalid(id: ujson.Value, code: Int, message: String): MCPHttpResponse =
    MCPHttpResponse.json(400, errorReply(id, code, message))
}

object MCPHttpHandler {

  /**
   * What an [[MCPServer]] or a spec sets.
   *
   * @param logger              where the handler logs; an [[MCPServer]] has it log as the server
   * @param nowMillis           the clock sessions expire by, in milliseconds; monotonic (#4033)
   * @param beforeCallCompletes called after a call has run and before it is marked completed; a spec forces an
   *                            interleaving here
   */
  final private[mcp] case class Hooks(
    logger: Logger = LoggerFactory.getLogger(classOf[MCPHttpHandler[?]]),
    nowMillis: () => Long = () => System.nanoTime() / 1_000_000L,
    beforeCallCompletes: () => Unit = () => ()
  )

  private val SessionHeader = "mcp-session-id"

  // The channel of a call without a session; a session's is its id
  private val Sessionless = "sessionless:"

  /** The body is over [[MCPServer.MaxMessageBytes]]. */
  private[mcp] object PayloadTooLarge extends RuntimeException("Payload too large") with scala.util.control.NoStackTrace

  private def bodyText(body: Array[Byte]): Try[String] =
    if (body.length > MCPServer.MaxMessageBytes) Failure(PayloadTooLarge)
    else Success(new String(body, StandardCharsets.UTF_8))

  private[mcp] def unauthorized(challenge: String): MCPHttpResponse =
    MCPHttpResponse.text(401, "Unauthorized", "WWW-Authenticate" -> challenge)

  // A JSON-RPC body is application/json. Requiring it also keeps a cross-site form or text/plain POST, which a browser
  // sends without a preflight, from reaching a tool (#3069).
  private[mcp] def notJson: MCPHttpResponse =
    MCPHttpResponse.text(415, "Unsupported Media Type: Content-Type must be application/json")

  private[mcp] def payloadTooLarge: MCPHttpResponse = MCPHttpResponse.text(413, "Payload too large")

  private def unavailable: MCPHttpResponse = MCPHttpResponse.text(503, "Service unavailable")
}
