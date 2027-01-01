package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.slf4j.Logger

import java.util.concurrent.ConcurrentHashMap
import scala.util.{ Failure, Success, Try }

/**
 * The [[RunningCalls.Cancellable]] requests a server is running, by the channel they came on (a session or a stream)
 * and their id as sent (a number and a string are different ids), so that a `notifications/cancelled` on the same
 * channel can interrupt one (#3081). A call without a channel is not kept: nothing would tell two such clients' calls
 * apart.
 *
 * @param channelOpen     whether a channel still takes calls
 * @param beforeCompletes run after a call and before it is marked completed; a spec forces an interleaving here
 */
final private[mcp] class RunningCalls(
  logger: Logger,
  channelOpen: String => Boolean,
  beforeCompletes: () => Unit
) {
  import RunningCalls.*

  private val calls = new ConcurrentHashMap[(String, ujson.Value), RunningCall]()

  def size: Int = calls.size

  def register(channel: Option[String], id: ujson.Value): Registration =
    channel.map { c =>
      val key  = c -> id
      val call = new RunningCall
      calls.put(key, call)
      // A channel that closed while this call registered has already been swept (it is removed before its calls are
      // cancelled), so the call is cancelled here: it never runs for a client that is gone (#3330)
      if (!channelOpen(c)) call.cancel(): Unit
      key -> call
    }

  def unregister(registration: Registration): Unit =
    registration.foreach { case (key, call) => calls.remove(key, call): Unit }

  /**
   * Cancels every call still running on `channel`, as a `notifications/cancelled` for each would: the client's
   * session ended, so no reply could reach it (#3330). Called once the channel is closed to new calls.
   */
  def cancelChannel(channel: String, why: String): Unit = cancelWhere(_ == channel, why)

  /** Cancels every call still running, on any channel. Called once every channel is closed to new calls. */
  def cancelAll(why: String): Unit = cancelWhere(_ => true, why)

  private def cancelWhere(selected: String => Boolean, why: String): Unit =
    calls.forEach { (key, call) =>
      if (selected(key._1) && call.cancel())
        logger.info(s"Cancelled call ${JsonRpcMessages.idText(key._2)}: $why")
    }

  /** Registers the call, then runs it: see [[runRegistered]]. */
  def cancellable(channel: Option[String], id: ujson.Value, request: JsonRpcRequest)(
    run: => JsonRpcResponse
  ): Option[JsonRpcResponse] = runRegistered(register(channel, id), request)(run)

  /**
   * Runs a registered call so that a `notifications/cancelled` for it on the same channel can interrupt it.
   * `Some` of the reply, or `None` when the call was cancelled, before it started or while it ran: the specification
   * says no reply is sent for a cancelled request.
   */
  def runRegistered(registration: Registration, request: JsonRpcRequest)(
    run: => JsonRpcResponse
  ): Option[JsonRpcResponse] =
    if (!registration.forall(_._2.start())) {
      unregister(registration)
      logger.info(s"${request.method} ${request.id} was cancelled before it ran")
      None
    } else {
      var completed = false
      // scalafix:off DisableSyntax.NoKeywordFinally
      // A handler that lets the interrupt escape is still a cancelled (or failed) call, never a dead pool thread. One
      // that throws what `Try` lets through, such as a LinkageError, has ended too: left registered, a later cancel
      // would interrupt this thread in another request
      val reply =
        try CancelledError.catchInterrupt(Try(run))
        finally completed = end(registration)
      // scalafix:on DisableSyntax.NoKeywordFinally
      if (!completed) {
        logger.info(s"${request.method} ${request.id} was cancelled; its reply is not sent")
        None
      } else
        reply match {
          case Right(Success(response)) => Some(response)
          case Right(Failure(e))        => throw e
          case Left(_)                  =>
            // the application interrupted this thread, not the client: the interrupt is its own to see
            Thread.currentThread().interrupt()
            Some(
              JsonRpcResponse(
                id = request.id,
                error = Some(JsonRpcError(MCPErrorCodes.INTERNAL_ERROR, interruptedMessage(request), None))
              )
            )
        }
    }

  /** Completes and unregisters a call that has run; `false` when it was cancelled first. */
  private def end(registration: Registration): Boolean = {
    beforeCompletes()
    val completed = registration.forall(_._2.complete())
    unregister(registration)
    // The cancellation's interrupt was delivered under the call's lock, before `complete` returned: clear it here, so
    // it never reaches the next request on this pooled thread
    if (!completed) Thread.interrupted(): Unit
    completed
  }

  /** Takes a client's notification: a `notifications/cancelled` cancels the call it names on the same channel. */
  def handleNotification(channel: Option[String], notification: JsonRpcNotification): Unit =
    notification.method match {
      case "notifications/initialized" => logger.info("Client initialized notification received")
      case "notifications/cancelled"   => cancel(channel, notification)
      case _                           => logger.debug(s"Received notification: ${notification.method}")
    }

  private def cancel(channel: Option[String], notification: JsonRpcNotification): Unit =
    (
      channel,
      notification.params.flatMap(_.objOpt).flatMap(_.get("requestId")).collect {
        case s: ujson.Str => s: ujson.Value
        case n: ujson.Num => n: ujson.Value
      }
    ) match {
      case (Some(c), Some(id)) =>
        Option(calls.get(c -> id)).foreach { call =>
          if (call.cancel())
            logger.info(s"Cancelled call ${JsonRpcMessages.idText(id)} at the client's request")
        }
      case (None, _) => logger.debug("notifications/cancelled without a session: calls without one cannot be cancelled")
      case (_, None) => logger.debug("notifications/cancelled without a requestId")
    }
}

private[mcp] object RunningCalls {

  /** The methods that run the application's code, which may take long: a client can cancel them. */
  val Cancellable: Set[String] = Set("tools/call", "resources/read", "prompts/get")

  private def interruptedMessage(request: JsonRpcRequest): String =
    if (request.method == "tools/call") "Tool call interrupted" else s"${request.method} interrupted"

  /** A call registered for cancellation, on a channel; `None` for a call on none, which cannot be cancelled. */
  type Registration = Option[((String, ujson.Value), RunningCall)]

  /**
   * One call that may be cancelled: registered (so a cancel for it is never lost), then running on a thread,
   * then completed, or cancelled at any point before completion. Every change is decided under the call's lock, so
   * cancelling and completing are mutually exclusive: an interrupt is delivered only by a cancellation that won while
   * the call ran, never to a completed call's reply or the next request on the pooled thread. A call cancelled
   * before it starts never runs.
   */
  final class RunningCall {
    private var state                  = 0 // 0 registered, 1 running, 2 cancelled, 3 completed; guarded by this
    private var thread: Option[Thread] = None

    /** Marks the call cancelled, interrupting it if it runs; `false` when it had already completed. */
    def cancel(): Boolean = synchronized {
      if (state == 0 || state == 1) {
        if (state == 1) thread.foreach(_.interrupt())
        state = 2
        true
      } else false
    }

    /** Marks the call running on this thread; `false` when it was cancelled first, and must not run. */
    def start(): Boolean = synchronized {
      if (state == 0) {
        state = 1
        thread = Some(Thread.currentThread())
        true
      } else false
    }

    /** Marks the call completed; `false` when a cancellation won, whose interrupt has then been delivered. */
    def complete(): Boolean = synchronized {
      if (state == 1) { state = 3; true }
      else false
    }
  }
}
