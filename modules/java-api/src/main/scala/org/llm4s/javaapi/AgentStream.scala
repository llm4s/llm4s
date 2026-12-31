package org.llm4s.javaapi

import org.llm4s.agent.{ AgentEventBuffer, AgentRun }
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.Using

/**
 * A streaming agent turn from [[JAgent.stream]], [[JAgent.streamResume]] or [[JAgent.streamRecover]],
 * whose events are being delivered to its [[AgentStreamListener]]: cancel it, or await its result.
 *
 * {{{
 * AgentStream stream = agent.stream(threadId, "Explain monads", listener).get();
 * LlmResult<JAgentResult> result = stream.await();   // or stream.cancel()
 * }}}
 */
final class AgentStream private[javaapi] (
  token: FacadeToken,
  run: AgentRun,
  buffer: AgentEventBuffer,
  listener: AgentStreamListener,
  cancelWait: Option[FiniteDuration]
) {

  FacadeToken.check(token, "AgentStream")

  private val cancelled = new AtomicBoolean(false)
  private val delivered = new CountDownLatch(1)
  // set once the listener's events end; empty if the listener threw a fatal error
  private val outcome = new AtomicReference[Option[Result[JAgentResult]]](None)
  private val deliverer: Thread =
    Thread.ofVirtual().name(s"llm4s-java-stream-${run.runId.value}").unstarted(() => deliver())

  /**
   * Cancels the turn and returns once it has ended or a 5-second bound has passed (see below); the
   * thread is left for [[JAgent.streamRecover]].
   * The listener receives at most the event already being delivered, then
   * [[AgentStreamListener.onError]] with the cancellation - or `onComplete`, for a turn that had
   * already ended. Safe to call more than once, from any thread, the listener's included. An
   * interrupt does not cut the wait short: it is kept, and the thread's flag is set again on return.
   *
   * It waits up to 5 seconds for the turn to end, as the blocking [[JAgent]] calls do; with tracing,
   * delivering the ended turn's last trace events can add to that. A turn whose provider ignores its
   * interrupt for longer is logged at WARN and left to end on its own: `cancel` returns without it,
   * and until it ends the thread is busy (`GraphError.ThreadBusy`), while [[await]] and the listener's
   * terminal callback wait for it.
   */
  def cancel(): Unit = {
    cancelled.set(true)
    // a turn that ended is awaited once more, the interrupt flag kept, so its tracing detaches
    if (cancelWait.fold(run.cancelAndAwaitEnd())(run.cancelAndAwaitEnd(_))) run.awaitEnded(): Unit
    buffer.close()
  }

  /** Cancels the turn without waiting for it to end, for a caller that must not block, such as Reactor. */
  private[llm4s] def stop(): Unit = {
    cancelled.set(true)
    run.cancel()
    buffer.close()
  }

  /**
   * Blocks until the listener has returned from its last call - [[AgentStreamListener.onComplete]] or
   * [[AgentStreamListener.onError]] - then returns the same outcome. A call whose thread is
   * interrupted first returns a failed result (`CancelledError`), with the interrupt flag still set,
   * and the turn carries on: only [[cancel]] stops it. A call from the listener itself, which would
   * wait on itself, returns a failed result at once.
   */
  def await(): LlmResult[JAgentResult] =
    if (Thread.currentThread() eq deliverer)
      LlmResult.failure(ValidationError("await", "called from the stream's own listener, which it would wait on"))
    else
      FacadeInternals.result(
        CancelledError
          .attempt("AgentStream.await")(Right(delivered.await()))
          .flatMap(_ =>
            outcome.get.getOrElse(Left(ValidationError("listener", "the stream's listener failed fatally")))
          )
      )

  /**
   * Hands the buffer's events to the listener, then the turn's outcome; always opens `delivered`. A
   * fatal error from the listener (one `Safety` does not capture) skips the terminal callback; the
   * turn is cancelled and the buffer closed before the error ends this thread.
   */
  private def deliver(): Unit =
    Using.resource(new AutoCloseable {
      def close(): Unit = {
        if (outcome.get.isEmpty) cancel()
        delivered.countDown()
      }
    }) { _ =>
      val result = events()
      outcome.set(Some(result))
      // a listener that interrupted itself and then threw left the flag set (cancel() keeps it): clear it,
      // so the terminal callback is not interrupted. This is the stream's own thread; nothing else reads it.
      Thread.interrupted(): Unit
      val terminal = Safety.safely(result.fold(e => listener.onError(new LlmException(e)), listener.onComplete))
      terminal.left.foreach(e =>
        AgentStream.logger.warn(s"An agent stream listener's terminal callback failed: ${e.message}")
      )
    }

  /**
   * Delivers events until the buffer ends - or the turn is cancelled - then returns the turn's
   * outcome. A consumer that stops (a disconnected subscription, or a listener that throws or
   * interrupts its own thread) cancels the turn and fails with why it stopped. A turn's result that
   * does not convert to a [[JAgentResult]] fails too, so the listener still hears `onError`.
   */
  @tailrec private def events(): Result[JAgentResult] = {
    val step = for {
      taken <- guarded(buffer.take()).flatten
      more <- taken.filterNot(_ => cancelled.get) match {
        case Some(event) => guarded(listener.onEvent(event)).flatMap(_ => notInterrupted)
        case None        => Right(false)
      }
    } yield more
    step match {
      case Right(true)  => events()
      case Right(false) => run.await().flatMap(result => Safety.safely(FacadeInternals.agentResult(result)))
      case Left(error) =>
        cancel()
        Left(error)
    }
  }

  /**
   * After a listener call: a listener that set its own thread's interrupt flag has cancelled the run,
   * at once - not at a later blocking `take`, which never comes while events are queued. Clears the flag.
   */
  private def notInterrupted: Result[Boolean] =
    if (Thread.interrupted()) Left(CancelledError("AgentStream.listener")) else Right(true)

  /** `body`, with a throwable - an `InterruptedException` included, clearing the flag - as `Left`. */
  private def guarded[A](body: => A): Result[A] =
    CancelledError
      .catchInterrupt(Safety.safely(body))
      .fold(e => Left(CancelledError("AgentStream.listener", Some(e))), identity)

  // last, once every field above is set: the deliverer reads them all
  deliverer.start()
}

private[javaapi] object AgentStream {
  private val logger = LoggerFactory.getLogger(classOf[AgentStream])
}
