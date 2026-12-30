package org.llm4s.javaapi.reactor

import org.llm4s.agent.graph.StreamEvent
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.javaapi.{ AgentStream, AgentStreamListener, JAgent, JAgentResult, JMessage, LlmException, LlmResult }
import reactor.core.publisher.{ Flux, FluxSink }
import reactor.core.scheduler.Schedulers

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import java.util.concurrent.locks.LockSupport

/** Adapts a streamed Java agent turn to a backpressured Reactor `Flux`. */
object AgentStreams {

  /** Starts `query` on `threadId`, emitting its events in order and then its result. */
  def toFlux(agent: JAgent, threadId: String, query: String): Flux[AgentTurnEvent] =
    adapt(agent)((a, listener) => a.stream(threadId, query, listener))

  /** Starts `query` on `threadId` after importing the supplied conversation history. */
  def toFlux(
    agent: JAgent,
    threadId: String,
    query: String,
    history: java.util.List[JMessage]
  ): Flux[AgentTurnEvent] =
    adapt(agent)((a, listener) => a.stream(threadId, query, history, listener))

  private def adapt(
    agent: JAgent
  )(start: (JAgent, AgentStreamListener) => LlmResult[AgentStream]): Flux[AgentTurnEvent] =
    createSource(agent, start).subscribeOn(Schedulers.boundedElastic(), false)

  /** Builds the per-subscription source separately from the scheduler that runs it. */
  private[reactor] def createSource(
    agent: JAgent,
    start: (JAgent, AgentStreamListener) => LlmResult[AgentStream]
  ): Flux[AgentTurnEvent] =
    if (agent == null) Flux.error(new LlmException(ValidationError.required("agent")))
    else
      Flux.create[AgentTurnEvent] { sink =>
        val emitter = new Emitter(sink)
        if (!sink.isCancelled) {
          val started = start(agent, emitter)
          if (started.isFailure) {
            if (!sink.isCancelled) sink.error(started.getError())
          } else emitter.started(started.get())
        }
      }

  /** Serially transfers listener callbacks, parking the stream's virtual thread until demand arrives. */
  final private class Emitter(sink: FluxSink[AgentTurnEvent]) extends AgentStreamListener {
    private val cancelled                = new AtomicBoolean(false)
    private val stream                   = new AtomicReference[Option[AgentStream]](None)
    @volatile private var waiter: Thread = null

    sink.onRequest(_ => LockSupport.unpark(waiter))
    sink.onCancel(() => cancel())

    def started(value: AgentStream): Unit = {
      stream.set(Some(value))
      cancelStream()
    }

    private def cancel(): Unit = {
      cancelled.set(true)
      LockSupport.unpark(waiter)
      cancelStream()
    }

    private def cancelStream(): Unit =
      stream.get().filter(_ => cancelled.get()).foreach(_.stop())

    private def emit(event: AgentTurnEvent): Boolean = {
      val thread = Thread.currentThread()
      waiter = thread
      while (sink.requestedFromDownstream() == 0 && !cancelled.get() && !sink.isCancelled && !thread.isInterrupted)
        LockSupport.park(this)
      if (!thread.isInterrupted && !cancelled.get() && !sink.isCancelled) {
        sink.next(event)
        true
      } else false
    }

    override def onEvent(event: StreamEvent): Unit = { emit(new AgentTurnEvent.Event(event)); () }

    override def onComplete(result: JAgentResult): Unit = {
      val emitted = emit(new AgentTurnEvent.Complete(result))
      if (emitted && !cancelled.get() && !sink.isCancelled) sink.complete()
      else if (!emitted && Thread.currentThread().isInterrupted && !sink.isCancelled)
        sink.error(new LlmException(CancelledError("AgentStreams.onComplete")))
    }

    override def onError(error: LlmException): Unit =
      if (!cancelled.get() && !sink.isCancelled) sink.error(error)
  }
}
