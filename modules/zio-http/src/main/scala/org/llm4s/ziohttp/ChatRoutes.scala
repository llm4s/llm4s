package org.llm4s.ziohttp

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.zio.AgentZ
import zio.{ Duration, UIO, ZIO, durationInt }
import zio.http.*

import java.nio.charset.StandardCharsets

/**
 * `POST /chat` and `POST /chat/stream` over an [[org.llm4s.zio.AgentZ AgentZ]].
 *
 * `/chat` runs one turn and answers its result as JSON, or the mapped error status ([[HttpErrors.ofRun]]).
 *
 * `/chat/stream` runs the turn as `AgentZ.stream` and sends it as server-sent events. The status is
 * `200` once the request is valid, so an error of the run arrives as an `error` event carrying the status it maps to.
 * A comment is sent every `heartbeat`, which keeps proxies from closing a quiet stream and makes a client that has
 * gone away visible to the server: ZIO HTTP interrupts the response stream when its connection closes, and
 * interrupting `AgentZ.stream` cancels the run.
 *
 * A body over `maxBodyBytes` is a `413` before it is read whole. Neither route authenticates anyone, and neither
 * keeps a conversation between requests: every call is a new thread. Mount them behind the authentication and the
 * conversation state the service already has.
 *
 * Both routes fail with nothing: every outcome is a response.
 *
 * @param agent        the agent a turn runs on
 * @param heartbeat    how often an idle stream sends a comment
 * @param maxBodyBytes the largest request body the routes read. The server's own limit applies first: ZIO HTTP
 *                     refuses a body of about 100 KiB or more before a route sees it unless the server has request
 *                     streaming on (`Server.Config#enableRequestStreaming`), so a server that wants this limit to
 *                     decide must turn it on.
 * @param onError      called with every error a response or an `error` event reports, before it is written: the
 *                     operator logs the error itself here, while the caller reads only the fixed sentence of its
 *                     status. The default writes it to standard error.
 */
@Experimental
final class ChatRoutes(
  agent: AgentZ,
  heartbeat: Duration = ChatRoutes.DefaultHeartbeat,
  maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes,
  onError: LLMError => UIO[Unit] = ChatRoutes.logToStderr
) {

  val routes: Routes[Any, Nothing] = Routes(
    Method.POST / "chat" -> handler { (request: Request) =>
      withMessage(request) { message =>
        agent
          .run(message)
          .foldCauseZIO(
            cause => failed(HttpErrors.ofRun(ChatEvents.llmError(cause))),
            result => ZIO.succeed(json(Status.Ok, ChatProtocol.result(result)))
          )
      }
    },
    Method.POST / "chat" / "stream" -> handler { (request: Request) =>
      withMessage(request) { message =>
        ZIO.succeed(
          Response(
            status = Status.Ok,
            headers = Headers(
              Header.ContentType(MediaType.text.`event-stream`),
              Header.CacheControl.NoCache
            ),
            body = Body.fromCharSequenceStreamChunked(
              ChatEvents.stream(agent, message, heartbeat, onError),
              Charsets.Utf8
            )
          )
        )
      }
    }
  )

  /** The request's message, or the response that refuses the request; the body is never read past the limit. */
  private def withMessage(request: Request)(handle: String => UIO[Response]): UIO[Response] =
    body(request).flatMap {
      case Left(response) => ZIO.succeed(response)
      case Right(text) =>
        ChatProtocol.message(text) match {
          case Right(message) => handle(message)
          case Left(invalid)  => failed(HttpErrors.ofRequest(invalid))
        }
    }

  /**
   * The body as text, or the response that refuses it: a `413` over `maxBodyBytes`, or a `400` it could not read.
   *
   * Every body is read through the stream, a declared `Content-Length` too long included. Refusing that one from its
   * header alone leaves the rest of the body unread, and with request streaming on ZIO HTTP then neither reads it nor
   * closes the connection: the client blocks writing the body and the socket stays open. Reading `maxBodyBytes + 1`
   * of it answers the same `413` and lets the request end.
   */
  private def body(request: Request): UIO[Either[Response, String]] = {
    def tooLarge: UIO[Either[Response, String]] =
      ZIO.succeed(Left(json(Status.RequestEntityTooLarge, ChatProtocol.tooLarge(maxBodyBytes))))
    request.body.asStream.take(maxBodyBytes + 1).runCollect.map(_.toArray).either.flatMap {
      case Left(_) =>
        failed(HttpErrors.ofRequest(ValidationError("body", "the body could not be read"))).map(Left(_))
      case Right(bytes) if bytes.length > maxBodyBytes => tooLarge
      case Right(bytes) =>
        ZIO.succeed(Right(new String(bytes, StandardCharsets.UTF_8)))
    }
  }

  private def failed(failure: HttpFailure): UIO[Response] =
    onError(failure.error) *> ZIO.succeed {
      val response = json(failure.status, failure.body)
      failure.retryAfterSeconds.fold(response)(s =>
        response.addHeader(Header.RetryAfter.ByDuration(Duration.fromSeconds(s)))
      )
    }

  private def json(status: Status, body: ujson.Value): Response =
    Response(
      status = status,
      headers = Headers(Header.ContentType(MediaType.application.json)),
      body = Body.fromString(body.render())
    )
}

@Experimental
object ChatRoutes {

  /** How often an idle stream sends a comment. */
  val DefaultHeartbeat: Duration = 15.seconds

  /** The largest request body the routes read: a chat message, not a document. The same limit as `llm4s-http4s`. */
  val DefaultMaxBodyBytes: Long = 1024L * 1024L

  /** Writes the error to standard error: what a server that has not chosen a logger does. */
  val logToStderr: LLMError => UIO[Unit] = error =>
    ZIO.attempt(System.err.println(s"llm4s-zio-http: ${error.getClass.getSimpleName}: ${error.message}")).ignore
}
