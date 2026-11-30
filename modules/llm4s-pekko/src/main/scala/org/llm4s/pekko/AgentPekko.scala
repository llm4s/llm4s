package org.llm4s.pekko

import org.apache.pekko.Done
import org.apache.pekko.stream.scaladsl.Source
import org.llm4s.agent.{ Agent, AgentEventBuffer, AgentResult, AgentRun }
import org.llm4s.agent.graph.{ EventHandlers, EventType, InterruptId, RunConfig, RunStatus, StreamEvent, ThreadId }
import org.llm4s.error.LLMError
import org.llm4s.types.Result

import java.util.concurrent.atomic.AtomicBoolean
import scala.annotation.tailrec
import scala.concurrent.{ blocking, ExecutionContext, Future }
import scala.util.control.Exception.ultimately

/**
 * Apache Pekko Streams wrapper for [[org.llm4s.agent.Agent Agent]], the Pekko counterpart of `AgentIO` (cats-effect, fs2) and
 * `AgentZ` (ZIO).
 *
 * `stream`, `streamResume` and `streamRecover` run a turn as a `Source` of its events
 * ([[AgentStreamItem.Event]]), then its result ([[AgentStreamItem.Done]]). The turn is started when the
 * stream is materialized, once per materialization. Cancelling the stream - or stopping it early with
 * `take` - cancels the turn: its model call and tool calls are interrupted and the thread is left for
 * `recover`. Each stream materializes a `Future[Done]` that completes once the turn has ended and its
 * thread is free - after the stream completes, fails or is cancelled - so a `recover` sequenced after it
 * is never refused as busy by the turn it cancelled. A consumer too slow for the stream's buffer never holds the run up: it loses live events (text
 * deltas, tool progress) and receives one `StreamEvent.LiveGap` with their count where they were dropped;
 * durable events are kept, and the run carries on. A consumer that stops draining altogether fails the stream
 * (and so cancels the turn) once more than `Agent.StreamCapacity` durable events wait, as the runtime disconnects
 * a listener that far behind.
 *
 * A refused start (a blank query, a busy thread), a failed turn and a subscription that disconnects all
 * fail the stream with an [[LLMException]]. A turn that commits no terminal event still ends the stream.
 *
 * `run`, `continueConversation`, `recover` and `resume` return a `Future`, started and awaited on the
 * `ExecutionContext` you pass (a blocking one: the wait blocks a thread). A `Future` cannot be cancelled;
 * stream the turn when it has to be cancellable. The one-shot `run`'s thread has an id no caller holds, so a `run` that
 * fails forgets its thread, as [[org.llm4s.agent.Agent.run Agent.run]] does (#3415).
 *
 * Intentionally a thin wrapper: build the [[org.llm4s.agent.Agent Agent]] with its tools, middleware (guardrails), handoffs and
 * options through `Agent.builder`, or [[LLMClientPekko.agent]].
 */
trait AgentPekko {

  /** One turn on a new thread; see [[org.llm4s.agent.Agent.run Agent.run]]. */
  def run(query: String, config: RunConfig = RunConfig())(using ec: ExecutionContext): Future[AgentResult]

  /** The next turn on `previous`'s thread; see [[org.llm4s.agent.Agent.continueConversation Agent.continueConversation]]. */
  def continueConversation(previous: AgentResult, query: String, config: RunConfig = RunConfig())(using
    ec: ExecutionContext
  ): Future[AgentResult]

  /** Continues `threadId`'s failed or interrupted run; see [[org.llm4s.agent.Agent.recover Agent.recover]]. */
  def recover(threadId: ThreadId, config: RunConfig = RunConfig())(using ec: ExecutionContext): Future[AgentResult]

  /**
   * Closes `threadId`'s failed or interrupted run without continuing it: each tool call left without a result gets
   * `reason`, nothing runs again, and the thread is at rest for its next turn; see
   * [[org.llm4s.agent.Agent.abandon Agent.abandon]]. Fails as it refuses - `GraphError.NothingToRecover`,
   * `GraphError.PendingInterrupts`, `GraphError.ThreadBusy` - with the thread unchanged. The `Future` fails with an [[LLMException]] carrying the
   * refusal.
   */
  def abandon(threadId: ThreadId, reason: String = Agent.AbandonedResult, config: RunConfig = RunConfig())(using
    ec: ExecutionContext
  ): Future[Unit]

  /** Answers pending approvals and questions and continues; see [[org.llm4s.agent.Agent.resume Agent.resume]]. */
  def resume(threadId: ThreadId, answers: Map[InterruptId, ujson.Value], config: RunConfig = RunConfig())(using
    ec: ExecutionContext
  ): Future[AgentResult]

  /**
   * One turn on `threadId`, as a stream: every event of the turn ([[org.llm4s.agent.Agent.stream Agent.stream]]), then `Done(result)`.
   * `bufferSize` is how many live events wait for a slow consumer before the rest are counted into a
   * `LiveGap`; a value below 1 fails the stream at once.
   *
   * The materialized `Future[Done]` completes once the turn has ended and its thread is free for the next
   * call - `recover` after a cancel, say - however the stream ended; it never fails. Cancelling the stream
   * returns at once, while the turn is still being cancelled: wait for this `Future` before starting another
   * turn on `threadId`. A provider that ignores the interrupt keeps it pending until its call returns.
   */
  def stream(
    threadId: ThreadId,
    query: String,
    config: RunConfig = RunConfig(),
    bufferSize: Int = AgentPekko.DefaultBufferSize
  ): Source[AgentStreamItem, Future[Done]]

  /** [[resume]] as a stream; see [[stream]]. */
  def streamResume(
    threadId: ThreadId,
    answers: Map[InterruptId, ujson.Value],
    config: RunConfig = RunConfig(),
    bufferSize: Int = AgentPekko.DefaultBufferSize
  ): Source[AgentStreamItem, Future[Done]]

  /** [[recover]] as a stream; see [[stream]]. */
  def streamRecover(
    threadId: ThreadId,
    config: RunConfig = RunConfig(),
    bufferSize: Int = AgentPekko.DefaultBufferSize
  ): Source[AgentStreamItem, Future[Done]]

  /**
   * The events of `run` that `eventType` names - durable and live - decoded: `events` with
   * `EventHandlers.on(eventType)(identity)`; see the overload taking handlers.
   */
  def events[A](run: AgentRun, eventType: EventType[A]): Source[A, Future[Done]]

  /** `events` of `eventType` with `bufferSize` live events buffered for a slow consumer. */
  def events[A](run: AgentRun, eventType: EventType[A], bufferSize: Int): Source[A, Future[Done]]

  /**
   * What `handlers` make of `run`'s events: one element for each event a handler takes, in delivery
   * order. It observes the run, through [[org.llm4s.agent.AgentRun.subscribe AgentRun.subscribe]], once per materialization: it replays
   * the run's durable events from its start and then follows it live, but misses the live events sent
   * before the stream started - use [[stream]] to see every one. It ends after the run's terminal
   * event, or once a run that ends without one has delivered its last event; the run's own outcome is
   * not failed with - await the run for it. Cancelling the stream, or stopping it early, cancels its
   * subscription only: the run carries on. The materialized `Future[Done]` completes once the
   * subscription has been released, however the stream ended.
   *
   * Handlers run in the stream, not on the subscription: a slow or throwing handler slows or fails
   * the stream, never the run. `bufferSize` live events wait for a slow consumer before the rest are
   * counted into a `LiveGap`, which a handler sees through `otherwise`; a value below 1 fails the
   * stream at once. A subscription that disconnects, or a consumer that falls more than
   * `Agent.StreamCapacity` durable events behind, fails the stream with an [[LLMException]].
   */
  def events[R](
    run: AgentRun,
    handlers: EventHandlers[R],
    bufferSize: Int = AgentPekko.DefaultBufferSize
  ): Source[R, Future[Done]]

  /**
   * [[events]], with the events of every child `run` delegates to (design 4.47): the subscription is made with
   * `nested = true`, so `handlers` also see each `StreamEvent.Nested` - matched with `EventHandlers.onChild`, or
   * `otherwise` - after the parent's `SubagentEvents.TaskStarted` for its child. Nested events are live: past
   * `bufferSize` a slow consumer loses them as a `LiveGap`.
   */
  def nestedEvents[R](
    run: AgentRun,
    handlers: EventHandlers[R],
    bufferSize: Int = AgentPekko.DefaultBufferSize
  ): Source[R, Future[Done]]
}

object AgentPekko {

  /** Live events buffered between a turn's subscription and the stream's consumer. */
  val DefaultBufferSize: Int = 256

  /** Items handed over between the pump thread and the stream, on top of the live-event buffer. */
  private val HandOver = 16

  /** Wraps an already-constructed [[org.llm4s.agent.Agent Agent]]. */
  def apply(agent: Agent): AgentPekko = new Impl(agent)

  final private class Impl(agent: Agent) extends AgentPekko {

    def run(query: String, config: RunConfig)(using ec: ExecutionContext): Future[AgentResult] = {
      val threadId = ThreadId(java.util.UUID.randomUUID().toString)
      // its id is lost with a failure, so a failed turn's thread is forgotten, the turn having ended (#3415)
      awaiting(agent.start(threadId, query, config)).recoverWith { case failure =>
        Future(blocking(agent.forgetUnnamed(threadId, config))).transform(_ => scala.util.Failure(failure))
      }
    }

    def continueConversation(previous: AgentResult, query: String, config: RunConfig)(using
      ec: ExecutionContext
    ): Future[AgentResult] =
      awaiting(agent.start(previous.threadId, query, config))

    def recover(threadId: ThreadId, config: RunConfig)(using ec: ExecutionContext): Future[AgentResult] =
      awaiting(agent.startRecover(threadId, config))

    def abandon(threadId: ThreadId, reason: String, config: RunConfig)(using ec: ExecutionContext): Future[Unit] =
      Future(blocking(agent.abandon(threadId, reason, config))).flatMap {
        case Right(_)    => Future.unit
        case Left(error) => Future.failed(new LLMException(error))
      }

    def resume(threadId: ThreadId, answers: Map[InterruptId, ujson.Value], config: RunConfig)(using
      ec: ExecutionContext
    ): Future[AgentResult] =
      awaiting(agent.startResume(threadId, answers, config))

    def stream(
      threadId: ThreadId,
      query: String,
      config: RunConfig,
      bufferSize: Int
    ): Source[AgentStreamItem, Future[Done]] =
      streaming(bufferSize)((onEnd, listener) => agent.streamEnding(threadId, query, config, Nil, onEnd)(listener))

    def streamResume(
      threadId: ThreadId,
      answers: Map[InterruptId, ujson.Value],
      config: RunConfig,
      bufferSize: Int
    ): Source[AgentStreamItem, Future[Done]] =
      streaming(bufferSize)((onEnd, listener) => agent.streamResumeEnding(threadId, answers, config, onEnd)(listener))

    def streamRecover(threadId: ThreadId, config: RunConfig, bufferSize: Int): Source[AgentStreamItem, Future[Done]] =
      streaming(bufferSize)((onEnd, listener) => agent.streamRecoverEnding(threadId, config, onEnd)(listener))

    def events[A](run: AgentRun, eventType: EventType[A]): Source[A, Future[Done]] =
      events(run, eventType, AgentPekko.DefaultBufferSize)

    def events[A](run: AgentRun, eventType: EventType[A], bufferSize: Int): Source[A, Future[Done]] =
      events(run, EventHandlers.on(eventType)(identity), bufferSize)

    def events[R](run: AgentRun, handlers: EventHandlers[R], bufferSize: Int): Source[R, Future[Done]] =
      observed(run, handlers, bufferSize, nested = false)

    def nestedEvents[R](run: AgentRun, handlers: EventHandlers[R], bufferSize: Int): Source[R, Future[Done]] =
      observed(run, handlers, bufferSize, nested = true)

    private def observed[R](
      run: AgentRun,
      handlers: EventHandlers[R],
      bufferSize: Int,
      nested: Boolean
    ): Source[R, Future[Done]] =
      BlockingSource("llm4s-pekko-events", HandOver)(() => new RunEventsProducer(bufferSize, run, nested))
        .map(handlers.dispatch)
        .collect { case Some(r) => r }

    /**
     * Starts the turn with a buffer's listener, ending the buffer when the turn's subscription ends - so the
     * stream ends even for a turn that commits no terminal event.
     */
    private def streaming(bufferSize: Int)(
      start: (() => Unit, StreamEvent => Unit) => Result[AgentRun]
    ): Source[AgentStreamItem, Future[Done]] =
      BlockingSource("llm4s-pekko-agent", HandOver)(() => new TurnProducer(bufferSize, start))

    private def awaiting(start: => Result[AgentRun])(using ec: ExecutionContext): Future[AgentResult] =
      Future(blocking(start.flatMap(_.await()))).flatMap {
        case Right(result) => Future.successful(result)
        case Left(error)   => Future.failed(new LLMException(error))
      }
  }

  /**
   * Subscribes to a run it does not own and pumps the run's events to the stream from this producer's own
   * thread. As for [[TurnProducer]], the run's event buffer is the only queue that can fill up, and it never
   * blocks the subscription. The subscription is cancelled and the buffer closed on this thread before `run`
   * returns, however it returns; the run itself is left alone.
   */
  final private class RunEventsProducer(bufferSize: Int, agentRun: AgentRun, nested: Boolean)
      extends Producer[StreamEvent] {

    def run(emitter: Emitter[StreamEvent]): Either[LLMError, Unit] =
      if (bufferSize < 1)
        Left(org.llm4s.error.ValidationError("bufferSize", s"must be at least 1, got $bufferSize"))
      else {
        val events = AgentEventBuffer(bufferSize)
        agentRun.subscribeEnding(Agent.StreamCapacity, () => events.end(), nested)(events.listener).flatMap {
          subscription =>
            ultimately {
              subscription.cancel()
              events.close()
            }(pump(events, emitter))
        }
      }

    @tailrec
    private def pump(events: AgentEventBuffer, emitter: Emitter[StreamEvent]): Either[LLMError, Unit] =
      events.take() match {
        case Left(error) => Left(error)
        case Right(Some(event)) =>
          emitter.emit(event)
          pump(events, emitter)
        case Right(None) => Right(())
      }

    /** The stream has ended; `run`, if still running, is interrupted and releases the subscription itself. */
    def abandon(): Unit = ()
  }

  /**
   * Starts a turn and pumps its events to the stream from this producer's own thread. The turn's event
   * buffer is the only queue that can fill up, and it never blocks the run: it drops live events and
   * counts them into a `LiveGap`.
   *
   * The turn is released on this thread too, before `run` returns - however it returns, an interrupt from
   * a cancelled stream included: a turn still running is cancelled and awaited, and the buffer closed. So
   * the stream's `Future[Done]`, which completes when `run` has returned, means the thread is free.
   */
  final private class TurnProducer(bufferSize: Int, start: (() => Unit, StreamEvent => Unit) => Result[AgentRun])
      extends Producer[AgentStreamItem] {

    private val abandoned = new AtomicBoolean(false)

    def run(emitter: Emitter[AgentStreamItem]): Either[LLMError, Unit] =
      if (bufferSize < 1)
        Left(org.llm4s.error.ValidationError("bufferSize", s"must be at least 1, got $bufferSize"))
      else {
        val events = AgentEventBuffer(bufferSize)
        start(() => events.end(), events.listener).flatMap { agentRun =>
          ultimately(release(agentRun, events)) {
            // the stream was cancelled before the turn began
            if (abandoned.get()) Right(()) else pump(events, agentRun, emitter)
          }
        }
      }

    @tailrec
    private def pump(
      events: AgentEventBuffer,
      agentRun: AgentRun,
      emitter: Emitter[AgentStreamItem]
    ): Either[LLMError, Unit] =
      events.take() match {
        case Left(error) => Left(error)
        case Right(Some(event)) =>
          emitter.emit(AgentStreamItem.Event(event))
          pump(events, agentRun, emitter)
        case Right(None) =>
          agentRun.await().map(result => emitter.emit(AgentStreamItem.Done(result)))
      }

    /**
     * Cancels the turn if it is still running and waits for it to end - through an interrupt of this thread,
     * whose flag is kept - then closes the buffer.
     */
    private def release(agentRun: AgentRun, events: AgentEventBuffer): Unit = {
      if (agentRun.status == RunStatus.Running) {
        agentRun.cancel()
        awaitEnd(agentRun)
      }
      events.close()
    }

    @tailrec
    private def awaitEnd(agentRun: AgentRun): Unit = {
      agentRun.awaitEnded(): Unit
      if (agentRun.status == RunStatus.Running) awaitEnd(agentRun)
    }

    /** The stream has ended; `run`, if still running, is interrupted and releases the turn itself. */
    def abandon(): Unit = abandoned.set(true)
  }
}
