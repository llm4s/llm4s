package org.llm4s.ziohttp

import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.error.{ LLMError, UnknownError }
import org.llm4s.zio.{ AgentStreamItem, AgentZ }
import zio.{ Cause, Duration, Schedule, UIO }
import zio.stream.ZStream

import java.util.UUID

/**
 * The run of `POST /chat/stream` as server-sent events, used by [[ChatRoutes]].
 *
 * The stream is plain text frames, so a caller can serve it as it is (`Body.fromCharSequenceStreamChunked`) or write
 * it to anything else that takes text; [[frame]] is the one place the SSE encoding lives.
 */
private[ziohttp] object ChatEvents {

  /** The heartbeat: an SSE comment, which an `EventSource` ignores. */
  val KeepAlive: String = ": keep-alive\n\n"

  /**
   * `AgentZ.stream` of `message` on a new thread as server-sent events (see [[ChatProtocol ChatProtocol]]), with a
   * `keep-alive` comment every `heartbeat` until the run's own events end. The run ends the stream: the comment
   * stream is merged on the left, so a run that finishes stops the heartbeat too.
   *
   * A run that fails, or dies, ends the stream with one `error` frame carrying the status its error maps to: the
   * response has already started by then, so the status can only travel in the body. Interrupting the stream cancels
   * the run, which interrupts the provider call; ZIO HTTP interrupts it when the client's connection closes.
   *
   * `onError` is called with the error before its frame is written, so an operator can log the error itself while the
   * caller reads only the fixed sentence for its status.
   */
  def stream(
    agent: AgentZ,
    message: String,
    heartbeat: Duration,
    onError: LLMError => UIO[Unit]
  ): ZStream[Any, Nothing, String] = {
    val run = agent
      .stream(ThreadId(UUID.randomUUID().toString), message)
      .collect {
        case AgentStreamItem.Event(AgentEvents.TextDelta(d)) =>
          frame("delta", ChatProtocol.delta(d.attempt, d.text))
        case AgentStreamItem.Event(AgentEvents.ToolCallStarted(t)) =>
          frame("tool_call", ChatProtocol.toolCall(t.toolCallId.asString, t.tool))
        case AgentStreamItem.Done(result) =>
          frame("done", ChatProtocol.result(result))
      }
      .catchAllCause { cause =>
        val failure = HttpErrors.ofRun(llmError(cause))
        ZStream.fromZIO(onError(failure.error)).drain ++ ZStream.succeed(
          frame("error", ChatProtocol.streamError(failure))
        )
      }
    val keepAlive = ZStream.fromSchedule(Schedule.spaced(heartbeat)).as(KeepAlive)
    run.mergeHaltLeft(keepAlive)
  }

  /** One server-sent event; the data is compact JSON, so it is one `data:` line. */
  def frame(name: String, data: ujson.Value): String =
    s"event: $name\ndata: ${data.render()}\n\n"

  /**
   * The `LLMError` a run failed with: `AgentZ` fails with it, and anything else - a defect, as no llm4s effect raises -
   * is unexpected.
   */
  def llmError(cause: Cause[LLMError]): LLMError =
    cause.failureOption.getOrElse {
      val error = cause.squashWith(e => new IllegalStateException(e.message))
      UnknownError(Option(error.getMessage).getOrElse(error.getClass.getName), error)
    }
}
