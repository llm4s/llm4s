package org.llm4s.http4s

import cats.effect.IO
import org.http4s.{ HttpRoutes, MediaType, Request, Response, Status }
import org.http4s.dsl.io.*
import org.http4s.headers.{ `Cache-Control`, `Content-Type`, `Retry-After` }
import org.http4s.CacheDirective
import org.llm4s.annotation.Experimental
import org.llm4s.effect.cats.AgentIO
import org.llm4s.error.LLMError

import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/**
 * `POST /chat` and `POST /chat/stream` over an [[org.llm4s.effect.cats.AgentIO AgentIO]].
 *
 * `/chat` runs one turn and answers its result as JSON, or the mapped error status ([[HttpErrors.of]]).
 *
 * `/chat/stream` runs the turn as `AgentIO.stream` and sends it as server-sent events ([[ChatEvents]]; see
 * [[ChatProtocol ChatProtocol]]). The status is `200` once the request is valid, so an error
 * of the run arrives as an `error` event carrying the status it maps to. A comment is sent every `heartbeat`, which
 * keeps proxies from closing a quiet stream and makes a client that has gone away visible to the server: the next
 * write fails, the response stream is interrupted, and interrupting `AgentIO.stream` cancels the run, which
 * interrupts the provider call.
 *
 * A request body longer than `maxBodyBytes` is answered `413` and never reaches the model. The routes have no
 * authentication of their own: mount them behind your application's own http4s middleware.
 *
 * The caller reads an error's own text only for a body these routes could not read, since that text is about what
 * they sent. Everything that comes out of a run is answered with a fixed sentence for its status, a `400` included,
 * and the error itself goes to `onError`, so a provider's message or the server's own detail stays on the server.
 *
 * @param agent        the agent a turn runs on
 * @param heartbeat    how often an idle stream sends a comment
 * @param maxBodyBytes the largest request body the routes read
 * @param onError      called with every error a response or an `error` event reports, so an operator can log the
 *                     error itself while the caller reads the fixed sentence of [[HttpFailure.body]]; the default
 *                     writes it to standard error
 */
@Experimental
final class ChatRoutes(
  agent: AgentIO[IO],
  heartbeat: FiniteDuration = ChatRoutes.DefaultHeartbeat,
  maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes,
  onError: LLMError => IO[Unit] = ChatRoutes.logToStderr
) {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ POST -> Root / "chat" =>
      withMessage(request) { message =>
        agent.run(message).attempt.flatMap {
          case Right(result) => json(Status.Ok, ChatProtocol.result(result))
          case Left(error)   => failed(HttpErrors.of(ChatEvents.llmError(error)))
        }
      }

    case request @ POST -> Root / "chat" / "stream" =>
      withMessage(request) { message =>
        Ok(ChatEvents(agent, message, heartbeat, onError))
          .map(_.putHeaders(`Cache-Control`(CacheDirective.`no-cache`())))
      }
  }

  private def withMessage(request: Request[IO])(handle: String => IO[Response[IO]]): IO[Response[IO]] =
    body(request).flatMap {
      case Left(response) => IO.pure(response)
      case Right(text) =>
        ChatProtocol.message(text) match {
          case Right(message) => handle(message)
          case Left(invalid)  => failed(HttpErrors.forRequest(invalid))
        }
    }

  /** The body as text, or the `413` response for a body longer than `maxBodyBytes`. */
  private def body(request: Request[IO]): IO[Either[Response[IO], String]] = {
    def tooLarge: IO[Either[Response[IO], String]] =
      json(Status.PayloadTooLarge, ChatProtocol.tooLarge(maxBodyBytes)).map(Left(_))
    request.contentLength match {
      case Some(length) if length > maxBodyBytes => tooLarge
      case _ =>
        request.body
          .take(maxBodyBytes + 1)
          .compile
          .to(Array)
          .flatMap(bytes => if (bytes.length > maxBodyBytes) tooLarge else IO.pure(Right(new String(bytes, UTF_8))))
    }
  }

  private def failed(failure: HttpFailure): IO[Response[IO]] =
    onError(failure.error) >>
      json(Status.fromInt(failure.status).getOrElse(Status.BadGateway), failure.body).map { response =>
        failure.retryAfterSeconds.fold(response)(s => response.putHeaders(`Retry-After`.unsafeFromLong(s)))
      }

  private def json(status: Status, body: ujson.Value): IO[Response[IO]] =
    IO.pure(
      Response[IO](status)
        .withEntity(body.render())
        .withContentType(`Content-Type`(MediaType.application.json))
    )
}

@Experimental
object ChatRoutes {

  /** How often an idle stream sends a comment. */
  val DefaultHeartbeat: FiniteDuration = 15.seconds

  /** The largest request body the routes read: one megabyte, far more than a message needs. */
  val DefaultMaxBodyBytes: Long = 1024L * 1024L

  /**
   * The default `onError`: write the error to standard error, so an operator still sees the detail the caller does
   * not. Pass your own to send it to a logger or a metrics system instead.
   */
  val logToStderr: LLMError => IO[Unit] = error =>
    IO.delay(System.err.println(s"llm4s-http4s: ${error.getClass.getSimpleName}: ${error.message}"))
}
