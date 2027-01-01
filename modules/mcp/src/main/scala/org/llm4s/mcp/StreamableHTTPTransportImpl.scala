// scalafix:off DisableSyntax.NoKeywordFinally
package org.llm4s.mcp

import org.llm4s.error.{ CancelledError, LLMError, SimpleError, TimeoutError }
import org.llm4s.types.Result
import org.llm4s.util.{ Deadlines, Redaction }
import scala.util.{ Failure, Success, Try }
import java.util.concurrent.atomic.AtomicLong
import upickle.default._
import org.slf4j.LoggerFactory
import org.llm4s.http.{ Llm4sHttpClient, StreamingHttpResponse }
import scala.concurrent.duration._
import HttpExchanges.flattened
import PayloadLog.debugPayload

/**
 * The Streamable HTTP transport (MCP 2025-03-26 and later): every message is a POST to one endpoint, answered with
 * JSON or an SSE stream.
 *
 * @param url     the MCP endpoint
 * @param name    the server's name, for logs and errors
 * @param timeout the longest one exchange may take, reply included
 * @param http    the headers and credential sent with every request, and the HTTP client (#3078); a client the
 *                transport creates is closed with it, one it was given never is
 */
class StreamableHTTPTransportImpl(
  url: String,
  override val name: String,
  timeout: FiniteDuration = 30.seconds,
  http: MCPHttpOptions = MCPHttpOptions.default
) extends MCPTransportImpl {

  /** A transport that sends with `httpClient`, which it never closes. */
  def this(url: String, name: String, timeout: FiniteDuration, httpClient: Llm4sHttpClient) =
    this(url, name, timeout, MCPHttpOptions.default.withHttpClient(httpClient))

  private val owned                       = TransportHttpClient.of(http)
  private val httpClient: Llm4sHttpClient = owned.client
  private val logger                      = LoggerFactory.getLogger(getClass)
  private val requestId                   = new AtomicLong(0)
  private val sessions                    = new HttpSessions(end)
  @volatile private var closed            = false
  // The version the handshake agreed (#3079), sent as MCP-Protocol-Version on every request after initialize
  @volatile private var protocolVersion: Option[String] = None

  override def useProtocolVersion(version: String): Unit = protocolVersion = Some(version)

  logger.info(s"StreamableHTTPTransport($name) initialized for URL: $url with timeout: $timeout")

  /**
   * Sends `request` and reads its reply, all within [[timeout]] ([[https://github.com/llm4s/llm4s/issues/1785 #1785]]).
   *
   * The HTTP request timeout covers only the wait for response headers, and a server that answers with an
   * SSE stream sends them at once. The body is therefore read through a [[BoundedResponseBody]] whose deadline
   * is the same instant: whether the reply is plain JSON or an SSE stream, the whole exchange ends by then, with
   * a timed-out transport error, and the connection is closed. An SSE reply is read event by event and the
   * first JSON-RPC response in it is returned at once, without waiting for the server to end the stream.
   */
  override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] =
    if (request.method == "initialize") owned.handshake {
      val reply = if (closed) refused else exchange(request, None)
      // now that the reply has been read: a key that has to be fetched for it would count against the request's deadline
      sessions.endReplaced()
      reply
    }
    else if (closed) refused
    else sessions.using(exchange(request, _))

  // A client that was supplied would still send it, and on `initialize` open a session nobody ends
  private def refused: Result[Nothing] = Left(SimpleError("Transport error: the transport is closed"))

  /** Sends `request` on `session`, if there is one, and reads the reply. */
  private def exchange(request: JsonRpcRequest, session: Option[HttpSessions.Session]): Result[JsonRpcResponse] = {
    logger.debug(s"StreamableHTTPTransport($name) sending request to $url: method=${request.method}, id=${request.id}")
    val deadline = Deadlines.after(timeout)

    Try {
      val requestJson = write(request)
      logger.debugPayload(s"StreamableHTTPTransport($name) request JSON: ", requestJson)

      // POST to MCP endpoint (single endpoint, no /sse suffix); the body is read below, against the deadline
      http
        .requestHeaders(buildHeaders(request, session))
        .flatMap(headers => httpClient.postStream(url = url, headers = headers, body = requestJson, timeout = timeout))
        .map { response =>
          logger.debug(s"StreamableHTTPTransport($name) received HTTP response: status=${response.statusCode}")
          response
        }
    }.flattened match {
      case Left(error) => Left(transportFailure(error))
      case Right(response) =>
        val body = new BoundedResponseBody(response.body, deadline, timeout, url, "POST", "mcp.streamable-http")
        try handleResponse(request, response, body, session)
        finally body.close()
    }
  }

  /** A cancellation stays one; any other failure of the exchange is reported as a transport error. */
  private def transportFailure(error: LLMError): LLMError = error match {
    case cancelled: CancelledError => cancelled
    case other =>
      logger.error(s"StreamableHTTPTransport($name) transport error for $url: ${other.message}")
      other match {
        // a timeout stays one, so the client tells the server it gave up on the request (#3402)
        case timedOut: TimeoutError => MCPTransportImpl.retitled(timedOut, s"Transport error: ${other.message}")
        case _                      => SimpleError(s"Transport error: ${other.message}")
      }
  }

  private def handleResponse(
    request: JsonRpcRequest,
    response: StreamingHttpResponse,
    body: BoundedResponseBody,
    sentOn: Option[HttpSessions.Session]
  ): Result[JsonRpcResponse] = {
    // Handle session management during initialization according to MCP spec : the server may or may not include a session id
    if (request.method == "initialize" && response.statusCode >= 200 && response.statusCode < 300) {
      // Look for mcp-session-id header in response (lowercase per spec)
      val sessionIdOpt = response.headers.get("mcp-session-id").flatMap(_.headOption)

      // Replaces the old session, if any: a server that issues no id now has no session
      val session = sessionIdOpt.map(_.trim).filter(_.nonEmpty)
      sessions.open(session)
      // The id is the session's credential with the server: it is never logged (#3078)
      if (session.isDefined) logger.info(s"StreamableHTTPTransport($name) established an MCP session")
      // closed while this handshake was under way, before there was a session for `close` to end
      if (closed) endSessions()

      if (sessionIdOpt.isEmpty) {
        logger.debug(s"StreamableHTTPTransport($name) no session management (server chose not to use sessions)")
      }
    }

    // Handle session expiration (404 with existing session)
    // The stale id is kept until a new handshake replaces it, so every request refused for it reports the loss (#4093)
    if (response.statusCode == 404 && sentOn.isDefined) {
      sentOn.foreach(sessions.lost)
      logger.warn(s"StreamableHTTPTransport($name) session expired (404)")
      Left(MCPSessionLost.Expired)
    } else if (response.statusCode == 405) {
      // Handle 405 Method Not Allowed (server doesn't support Streamable HTTP)
      Left(
        MCPHttpStatus(
          405,
          "Transport error: Server does not support Streamable HTTP transport (405 Method Not Allowed)"
        )
      )
    } else if (response.statusCode >= 400) {
      // Handle other HTTP errors
      body.readAll() match {
        case Left(error) => Left(transportFailure(error))
        case Right(text) =>
          Left(
            MCPHttpStatus(
              response.statusCode,
              s"Transport error: HTTP error ${response.statusCode}: ${Redaction.safeBody(text)}"
            )
          )
      }
    } else {
      // Determine response type based on content-type header
      val contentType =
        response.headers.get("content-type").flatMap(_.headOption).map(_.toLowerCase(java.util.Locale.ROOT))
      val isSSE = contentType.exists(_.contains("text/event-stream"))

      val jsonResponseResult = if (isSSE) {
        // Server chose to respond with SSE stream
        logger.debug(s"StreamableHTTPTransport($name) received SSE stream response")
        readSSEResponse(request, body)
      } else {
        // Standard JSON response
        logger.debug(s"StreamableHTTPTransport($name) received JSON response")
        body.readAll() match {
          case Left(error) => Left(transportFailure(error))
          case Right(text) if JsonRpcReplies.tooDeep(text) =>
            logger.warn(s"StreamableHTTPTransport($name) refusing a reply: ${JsonRpcReplies.TooDeepReason}")
            Left(SimpleError(s"Transport error: ${JsonRpcReplies.TooDeepReason}"))
          case Right(text) =>
            Try(read[JsonRpcResponse](text)) match {
              case Success(r) => Right(r)
              case Failure(e) => Left(SimpleError(s"Transport error: ${e.getMessage}"))
            }
        }
      }

      jsonResponseResult.flatMap { jsonResponse =>
        logger.debug(s"StreamableHTTPTransport($name) parsed JSON response: id=${jsonResponse.id}")
        jsonResponse.error match {
          case Some(error) =>
            val message = JsonRpcReplies.errorMessage(error)
            logger.error(s"StreamableHTTPTransport($name) error from $url: $message")
            Left(SimpleError(message))
          case None =>
            logger.debug(s"StreamableHTTPTransport($name) request successful: id=${jsonResponse.id}")
            Right(jsonResponse)
        }
      }
    }
  }

  /**
   * Build headers according to MCP 2025-06-18 specification.
   * Includes MCP-Protocol-Version header for non-initialize requests.
   */
  private def buildHeaders(
    request: JsonRpcRequest,
    session: Option[HttpSessions.Session]
  ): Map[String, String] = {
    val baseHeaders = Map(
      "Content-Type" -> "application/json",
      "Accept"       -> "application/json, text/event-stream"
    )

    // The agreed version on every request except initialize, which is where it is agreed (#3079)
    val headersWithProtocol =
      if (request.method == "initialize") baseHeaders
      else protocolVersion.fold(baseHeaders)(v => baseHeaders + ("MCP-Protocol-Version" -> v))

    // Add session header if we have one (lowercase per spec); initialize starts a new session, so it sends none
    session.fold(headersWithProtocol)(s => headersWithProtocol + ("mcp-session-id" -> s.id))
  }

  /**
   * Reads an SSE reply event by event ([[SseEvents]], shared with HTTP+SSE) and returns the first event whose data is
   * the JSON-RPC response to `request`, as soon as it has arrived. Other events - progress notifications, a response
   * to another id, `[DONE]` - are skipped ([[https://github.com/llm4s/llm4s/issues/1846 #1846]]), and a request the
   * server sends is answered (#3079). A stream that ends without the response is an error; one that outlasts the
   * deadline is a timed-out transport error, and an event larger than the body's size bound an error, both from
   * [[BoundedResponseBody]].
   */
  private def readSSEResponse(request: JsonRpcRequest, body: BoundedResponseBody): Result[JsonRpcResponse] = {
    def noResponse(events: Int): Result[JsonRpcResponse] =
      Left(
        SimpleError(
          s"Transport error: No valid JSON-RPC response found in SSE stream. Found $events events, none contained valid JSON-RPC responses."
        )
      )

    @scala.annotation.tailrec
    def loop(events: Int): Result[JsonRpcResponse] =
      SseEvents.next(
        body,
        line => logger.debugPayload(s"StreamableHTTPTransport($name) ignoring unrecognized SSE line: ", line)
      ) match {
        case Left(error) => Left(transportFailure(error))
        case Right(None) => noResponse(events)
        case Right(Some(event)) =>
          replyIn(request, event) match {
            case Some(reply) => reply
            case None        => loop(events + 1)
          }
      }

    loop(0)
  }

  /**
   * The response to `request` if `event` carries it; answers a server request it carries instead. A response to
   * `request` nested too deep to decode fails the call; any other message that deep is skipped unread (#4687).
   */
  private def replyIn(request: JsonRpcRequest, event: SseEvents.Event): Option[Result[JsonRpcResponse]] =
    if (event.data.isEmpty || event.data == "[DONE]") None
    else if (JsonRpcReplies.tooDeep(event.data)) {
      logger.warn(s"StreamableHTTPTransport($name) refusing an SSE message: ${JsonRpcReplies.TooDeepReason}")
      Option.when(JsonRpcReplies.responseIdOf(event.data).contains(request.id))(
        Left(SimpleError(s"Transport error: ${JsonRpcReplies.TooDeepReason}"))
      )
    } else {
      val parsed = Try(ujson.read(event.data)).toOption
      // A request the server sends while it works on this one is answered at once (#3079); it is not the reply
      parsed.flatMap(JsonRpcReplies.serverRequest).foreach { case (id, method) => answerServer(id, method) }
      parsed.filter(JsonRpcReplies.isResponseTo(request.id, _)) match {
        case None =>
          logger.debugPayload(
            s"StreamableHTTPTransport($name) skipping non-JSON-RPC SSE data, or a message other than the response to id ${request.id}: ",
            event.data
          )
          None
        case Some(json) =>
          Try(read[JsonRpcResponse](json)) match {
            case Success(response) => Some(Right(response))
            case Failure(e)        =>
              // Shaped like the response but not readable as one, e.g. a malformed error object
              logger.debugPayload(
                s"StreamableHTTPTransport($name) skipping unreadable JSON-RPC response (${e.getMessage}): ",
                event.data
              )
              None
          }
      }
    }

  /**
   * Answers a request the server sent in a reply stream (#3079): `ping` with an empty result, anything else with
   * method-not-found. Posted like a notification, bounded by `timeout`, on a thread of its own: the reply stream
   * being read must never wait for the server to acknowledge the answer, or a reply queued behind the request could
   * time out. A failure is logged, since the reply being read is unaffected.
   */
  private def answerServer(id: ujson.Value, method: String): Unit = {
    logger.debug(s"StreamableHTTPTransport($name) answering the server's request $method")
    val answer = JsonRpcReplies.answerToServerRequest(id, method).render()
    val _ = Thread.ofVirtual().name(s"StreamableHTTPTransport-$name-answer").start { () =>
      postMessage(answer, "answer").left.foreach { error =>
        logger.warn(s"StreamableHTTPTransport($name) could not answer the server's $method: ${error.message}")
      }
    }
  }

  override def sendNotification(notification: JsonRpcNotification): Result[Unit] =
    if (notification.method == MCPTransportImpl.Initialized) owned.handshake(postNotification(notification))
    else postNotification(notification)

  private def postNotification(notification: JsonRpcNotification): Result[Unit] =
    if (closed) refused
    else {
      logger.debug(s"StreamableHTTPTransport($name) sending notification to $url: method=${notification.method}")
      postMessage(write(notification), "notification")
    }

  /** POSTs a message that gets no JSON-RPC reply: a notification, or an answer to a server's request. */
  private def postMessage(json: String, kind: String): Result[Unit] = sessions.using { session =>
    Try {
      val notificationJson = json
      logger.debugPayload(s"StreamableHTTPTransport($name) $kind JSON: ", notificationJson)

      http
        .requestHeaders(buildNotificationHeaders(session))
        .flatMap(headers => httpClient.post(url = url, headers = headers, body = notificationJson, timeout = timeout))
        .map { response =>
          logger.debug(
            s"StreamableHTTPTransport($name) received HTTP response for notification: status=${response.statusCode}"
          )

          response
        }
    }.flattened match {
      case Left(cancelled: CancelledError) => Left(cancelled)
      case Left(error) =>
        logger.error(s"StreamableHTTPTransport($name) notification error for $url: ${error.message}")
        Left(SimpleError(s"Notification error: ${error.message}"))
      case Right(response) =>
        // Handle HTTP errors (notifications still use HTTP)
        if (response.statusCode >= 400) {
          if (response.statusCode == 404) session.foreach(sessions.lost)
          val errorMsg =
            s"HTTP error ${response.statusCode}: ${Redaction.safeBody(response.body)}"
          logger.error(s"StreamableHTTPTransport($name) notification error for $url: $errorMsg")
          Left(SimpleError(s"Notification error: $errorMsg"))
        } else {
          // For notifications, we don't parse the response body since no response is expected
          logger.debug(s"StreamableHTTPTransport($name) notification sent successfully")
          logger.debug(s"StreamableHTTPTransport($name) notification successful")
          Right(())
        }
    }
  }

  /**
   * Build headers for notifications. A notification gets no JSON-RPC response, but the Streamable HTTP
   * transport requires every POST to carry an `Accept` header listing both `application/json` and
   * `text/event-stream`; servers built on the MCP SDKs reject one without it with `406 Not Acceptable`.
   */
  private def buildNotificationHeaders(session: Option[HttpSessions.Session]): Map[String, String] = {
    val baseHeaders = Map(
      "Content-Type" -> "application/json",
      "Accept"       -> "application/json, text/event-stream"
    )

    // The agreed version (#3079); notifications/initialized is sent once it is known
    val headersWithProtocol = protocolVersion.fold(baseHeaders)(v => baseHeaders + ("MCP-Protocol-Version" -> v))

    // Add session header if we have one
    session.fold(headersWithProtocol)(s => headersWithProtocol + ("mcp-session-id" -> s.id))
  }

  /** Ends every session there is. The transport stays closed: a message sent on it afterwards is refused. */
  override def close(): Unit = {
    logger.info(s"StreamableHTTPTransport($name) closing connection to $url")
    closed = true
    endSessions()
    owned.close()
    logger.debug(s"StreamableHTTPTransport($name) closed successfully")
  }

  /**
   * Ends every session on the server, and waits a second at most for all the ends of sessions under way: once a close
   * has returned, its caller may close the HTTP client it supplied. The thread's interrupt is set aside for it, or a
   * provider that has to fetch its key would fail; another interrupt ends every such fetch, which nothing else limits. All
   * of it is a handshake, so that another close meanwhile, which finds no session, leaves the client open for them.
   */
  private def endSessions(): Unit = owned.handshake {
    owned.uninterrupted(Right(sessions.endAll())): Unit
    owned.awaitDetached()
  }

  /**
   * Asks the server to end the session `sessionId`, with a DELETE sent on a thread of its own, which is not waited for.
   * Its headers are read on this one, as every request's are: an API key provider may depend on the thread that asks. If
   * they cannot be had, because the provider fails or the thread is interrupted, nothing is sent and this is `false`.
   */
  private def end(sessionId: String): Boolean =
    // The provider may throw (#4099), which must not reach the caller: it is closing the transport, or has a reply
    Try(
      CancelledError.attempt("mcp.session")(
        http.requestHeaders(Map("mcp-session-id" -> sessionId))
      ) // lowercase per spec
    ) match {
      case Success(Right(headers)) =>
        owned.detached(delete(headers))
        true
      case Success(Left(e)) =>
        logger.debug(s"StreamableHTTPTransport($name) session not terminated: ${e.message}")
        false
      case Failure(t) =>
        logger.debug(s"StreamableHTTPTransport($name) session termination threw: ${t.getMessage}")
        false
    }

  private def delete(headers: Map[String, String]): Unit =
    Try(httpClient.delete(url = url, headers = headers, timeout = timeout)) match {
      case Success(Right(_)) =>
        logger.debug(s"StreamableHTTPTransport($name) sent session termination request")
      case Success(Left(e)) =>
        logger.debug(
          s"StreamableHTTPTransport($name) session termination failed (server may return 405): ${e.message}"
        )
      case Failure(t) =>
        logger.debug(s"StreamableHTTPTransport($name) session termination threw: ${t.getMessage}")
    }

  def generateId(): String = requestId.incrementAndGet().toString
}
