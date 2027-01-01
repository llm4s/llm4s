package org.llm4s.ziohttp

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.{ AguiInput, AguiOptions, AguiScope }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import zio.{ Duration, UIO, ZIO }
import zio.http.*

import java.nio.charset.StandardCharsets

/**
 * `POST /agent/run` over an [[org.llm4s.agent.Agent Agent]]: one AG-UI request, answered as server-sent events.
 *
 * The body is an AG-UI `RunAgentInput`, decoded by [[org.llm4s.agent.agui.AguiInput.parse]]; the answer is
 * `text/event-stream` of [[org.llm4s.agent.agui.AguiSse]] frames, ending with exactly one terminal event. A `resume`
 * is the same request with the thread's answers in its `resume` array, which is AG-UI's own contract: a suspended
 * thread is continued by the run that answers it, so there is no second endpoint for it.
 *
 * The status is `200` once the body is a run the routes can start, so a run's refusal or failure arrives as a
 * `RUN_ERROR` event carrying its `llm4s:*` code, never as a status. Only a body the routes refuse before running
 * anything - one that is not AG-UI input, or one over `maxBodyBytes` - is a `400` or a `413`.
 *
 * A body over `maxBodyBytes` is a `413` before it is read whole, as in [[ChatRoutes]], and the server's own limit
 * applies first: ZIO HTTP refuses a body of about 100 KiB or more before a route sees it unless the server has request
 * streaming on (`Server.Config#enableRequestStreaming`).
 *
 * Neither route authenticates anyone, and the scope the run belongs to is the server's to name: mount these behind the
 * authentication the service already has, and pass an `AguiScope.Tenant` when the service has tenants. AG-UI's own
 * rule applies: the server checks that the caller owns the thread before a run continues it.
 *
 * @param agent        the agent a run runs on
 * @param scope        whose run it is; [[AguiScope.Unscoped]] for a server with no tenants
 * @param options      how the run is shown to the client; [[AguiOptions.default]] unless the service chooses more
 * @param heartbeat    how often an idle stream sends a comment
 * @param maxBodyBytes the largest request body the routes read
 */
@Experimental
final class AgentRunRoutes(
  agent: Agent,
  scope: AguiScope = AguiScope.Unscoped,
  options: AguiOptions = AguiOptions.default,
  heartbeat: Duration = ChatRoutes.DefaultHeartbeat,
  maxBodyBytes: Long = ChatRoutes.DefaultMaxBodyBytes
) {

  val routes: Routes[Any, Nothing] = Routes(
    Method.POST / "agent" / "run" -> handler { (request: Request) =>
      body(request).flatMap {
        case Left(response) => ZIO.succeed(response)
        case Right(text) =>
          AguiInput.parse(text) match {
            case Left(error) => ZIO.succeed(failed(error))
            case Right(input) =>
              ZIO.succeed(
                Response(
                  status = Status.Ok,
                  headers = Headers(
                    Header.ContentType(MediaType.text.`event-stream`),
                    Header.CacheControl.NoCache
                  ),
                  body = Body.fromCharSequenceStreamChunked(
                    AgentRunEvents.stream(agent, input, scope, options, heartbeat),
                    Charsets.Utf8
                  )
                )
              )
          }
      }
    }
  )

  /**
   * The body as text, or the response that refuses it: a `413` over `maxBodyBytes`, or a `400` it could not read.
   *
   * Read through the stream for the reason [[ChatRoutes]] gives: refusing a declared `Content-Length` from its header
   * alone leaves the rest of the body unread, and with request streaming on ZIO HTTP then neither reads it nor closes
   * the connection.
   */
  private def body(request: Request): UIO[Either[Response, String]] = {
    def tooLarge: UIO[Either[Response, String]] =
      ZIO.succeed(Left(json(Status.RequestEntityTooLarge, ChatProtocol.tooLarge(maxBodyBytes))))
    request.body.asStream.take(maxBodyBytes + 1).runCollect.map(_.toArray).either.flatMap {
      case Left(_) =>
        ZIO.succeed(Left(failed(ValidationError("body", "the body could not be read"))))
      case Right(bytes) if bytes.length > maxBodyBytes => tooLarge
      case Right(bytes) =>
        ZIO.succeed(Right(new String(bytes, StandardCharsets.UTF_8)))
    }
  }

  /** The response for a body the routes refused: the same table `ChatRoutes` answers a refused request with. */
  private def failed(error: LLMError): Response = {
    val failure = error match {
      case invalid: ValidationError => HttpErrors.ofRequest(invalid)
      case other                    => HttpErrors.ofRun(other)
    }
    val response = json(failure.status, failure.body)
    failure.retryAfterSeconds.fold(response)(seconds =>
      response.addHeader(Header.RetryAfter.ByDuration(Duration.fromSeconds(seconds)))
    )
  }

  private def json(status: Status, body: ujson.Value): Response =
    Response(
      status = status,
      headers = Headers(Header.ContentType(MediaType.application.json)),
      body = Body.fromString(body.render())
    )
}
