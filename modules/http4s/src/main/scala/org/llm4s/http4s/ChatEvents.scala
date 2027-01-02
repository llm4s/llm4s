package org.llm4s.http4s

import cats.effect.IO
import fs2.Stream
import org.http4s.ServerSentEvent
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.effect.cats.{ AgentIO, AgentStreamItem, LLMException }
import org.llm4s.error.{ LLMError, UnknownError }

import java.util.UUID
import scala.concurrent.duration.FiniteDuration

/**
 * The run of `POST /chat/stream` as server-sent events, used by [[ChatRoutes]].
 */
private[http4s] object ChatEvents {

  /**
   * `AgentIO.stream` of `message` on a new thread as server-sent events (see
   * [[ChatProtocol ChatProtocol]]), with a `keep-alive` comment every `heartbeat` until the
   * run's own events end. Interrupting the stream - as a failed write to a client that has gone away does - cancels
   * the run. A failed run sends `onError` the error before it sends the `error` event, which carries the caller-facing
   * body and not the error's own text (see [[HttpFailure.body]]).
   */
  def apply(
    agent: AgentIO[IO],
    message: String,
    heartbeat: FiniteDuration,
    onError: LLMError => IO[Unit]
  ): Stream[IO, ServerSentEvent] = {
    val run = agent
      .stream(ThreadId(UUID.randomUUID().toString), message)
      .collect {
        case AgentStreamItem.Event(AgentEvents.TextDelta(d)) =>
          event("delta", ChatProtocol.delta(d.attempt, d.text))
        case AgentStreamItem.Event(AgentEvents.ToolCallStarted(t)) =>
          event("tool_call", ChatProtocol.toolCall(t.toolCallId.asString, t.tool))
        case AgentStreamItem.Done(result) =>
          event("done", ChatProtocol.result(result))
      }
      .handleErrorWith { error =>
        val failure = HttpErrors.of(llmError(error))
        Stream.eval(onError(failure.error)) >> Stream.emit(event("error", ChatProtocol.streamError(failure)))
      }
    val keepAlive = Stream.awakeEvery[IO](heartbeat).as(ServerSentEvent(comment = Some("keep-alive")))
    run.mergeHaltL(keepAlive)
  }

  /** The `LLMError` an effect failed with: `AgentIO` raises it as an `LLMException`; anything else is unexpected. */
  def llmError(error: Throwable): LLMError = error match {
    case e: LLMException => e.error
    case other           => UnknownError(Option(other.getMessage).getOrElse(other.getClass.getName), other)
  }

  private def event(name: String, data: ujson.Value): ServerSentEvent =
    ServerSentEvent(data = Some(data.render()), eventType = Some(name))
}
