package org.llm4s.agent.agui

import org.llm4s.agent.{ Agent, AgentResult, AgentStatus, Suspension }
import org.llm4s.agent.delegation.DelegatedAnswers
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.toolloop.StoredMessage
import org.llm4s.agent.service.{ EntryId, EntryOutcome, FailureReason, QueueEntry, QueueError, RunSubmitter }
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError }
import org.llm4s.llmconnect.model.{ AssistantMessage, UsageSummary }
import org.llm4s.types.Result

import scala.annotation.tailrec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * The queued-run follow mode (design, settled point 1 and decision 6): a run a worker executes, on this instance or
 * another over the same store, followed through `RunSubmitter.follow` at durable fidelity. `RUN_STARTED`, then
 * `CUSTOM` (and `RAW` with [[AguiOptions.raw]]) for the entry's durable events and, with a state view, the state of the
 * newest checkpoint each page commits; then the closing `MESSAGES_SNAPSHOT` and terminal event, read from the entry's
 * closing checkpoint and its outcome. Text, reasoning and tool call events are live-only and never stored: they come only
 * when the agent's runtime has a `LiveRelay` that the worker's has too (RFC 0015, slice R4).
 *
 * The run belongs to the queue, not to this request: a client that goes away (a failing `emit`) or an interrupt of the
 * calling thread stops the following only; the run goes on. The client's `runId` label is the entry id, and no llm4s
 * run id is sent (an entry can take several attempts, each its own run). Single-threaded: `emit` is called on the
 * calling thread.
 */
final private[agui] class AguiFollow(
  agent: Agent,
  submitter: RunSubmitter,
  entry: QueueEntry,
  scope: AguiScope,
  options: AguiOptions,
  pageSize: Int,
  pageWait: FiniteDuration,
  emit: AguiEvent => Unit
):
  private val threadId = entry.threadId
  private val config: RunConfig = scope match
    case AguiScope.Tenant(tenant, principal) => RunConfig().withTenantId(tenant).withPrincipal(principal)
    case AguiScope.Unscoped                  => RunConfig().withTenantId(None).withPrincipal(None)
  private val mapper = new AguiMapper(
    threadId,
    entry.id.value.toString,
    None,
    options,
    Set.empty,
    agent.loop.isClientCall,
    Set.empty
  )
  private val viewing = !(options.stateView eq AguiStateView.none)
  private var gone    = false
  private var counted = false

  /** Whether the newest state to send could not be read. */
  private var stateMissed = false

  def run(): Unit =
    send(mapper.started(None))
    agent.runtime.relayHold match
      case Some(hold) => live(hold)
      case None       => follow(0L, Map.empty)

  /** The ids of the entry's runs known so far, and of runs on the thread that are not its own. */
  private var own    = entry.runIds.map(_.value).toSet
  private var others = Set.empty[String]

  /**
   * Whether run `id` is one of the entry's; `None` when the entry could not be read to tell. An attempt is recorded
   * before it commits or sends, so one read tells, and once the entry has `closed` none is needed.
   */
  private def isOwn(id: String, closed: Boolean): Option[Boolean] =
    if own(id) then Some(true)
    else if closed || others(id) then Some(false)
    else
      submitter.entry(config.tenantId, entry.id).toOption.map { now =>
        own ++= now.runIds.map(_.value)
        if !own(id) then others += id
        own(id)
      }

  /**
   * Follows the entry through a subscription to its thread, which the runtime's relay gives the live events of the
   * worker's run: its text, reasoning and tool calls, each in its place among the durable events. The queue says when
   * the entry has closed. The subscription is then heard to the thread's last event at the close, which it holds until
   * the run's last live events are in, and [[follow]] does the rest. A subscription that fell behind or failed is made
   * again from where it was, [[AguiOptions.maxResubscribes]] times, the client told if it lost detail; then, or when it
   * fell silent, [[follow]] takes over, at durable fidelity.
   */
  private def live(hold: FiniteDuration): Unit =
    val heard     = new LinkedBlockingQueue[AguiFollow.Heard](AguiFollow.Buffered)
    val listening = new AtomicBoolean(true)
    val closer = Thread.ofVirtual().name(s"llm4s-agui-follow-${entry.id.value}").start { () =>
      @tailrec def await(failed: Int): AguiFollow.Heard =
        submitter.await(config.tenantId, entry.id, pageWait) match
          case Right(now) if now.isOpen => await(0)
          case Right(now)               => AguiFollow.Heard.Closed(now)
          // it is gone from the queue, and does not come back
          case Left(_: QueueError.TicketExpired | _: QueueError.TicketNotFound) => AguiFollow.Heard.Unread
          case Left(_) if listening.get && failed < options.maxResubscribes =>
            Thread.sleep(AguiFollow.pause(failed).toMillis)
            await(failed + 1)
          case Left(_) => AguiFollow.Heard.Unread
      var end: AguiFollow.Heard = AguiFollow.Heard.Unread
      @tailrec def tell(): Unit =
        val told = CancelledError.catchInterrupt(heard.offer(end, 1, TimeUnit.SECONDS))
        if listening.get && !told.contains(true) then tell()
      // however it ends, by a fatal error too, it says so: nothing else wakes a follow of a run that is over
      Using.resource(new AutoCloseable { def close(): Unit = tell() }) { _ =>
        CancelledError.catchInterrupt(await(0)).foreach(outcome => end = outcome)
      }
    }
    Using.resource(new AutoCloseable {
      def close(): Unit =
        listening.set(false)
        closer.interrupt()
    }) { _ =>
      @tailrec def from(
        after: Long,
        terminals: Map[String, RunEvent],
        closed: Option[QueueEntry],
        resubscribed: Int
      ): Unit =
        val ended =
          agent.runtime.subscribe(threadId, after, config = config)(e => heard.put(AguiFollow.Heard.Event(e))) match
            case Left(_) =>
              val failed = AguiFollow.Next.Lost(again = true, tell = false, pause = true)
              AguiFollow.Ended(after, terminals, closed, failed)
            case Right(subscription) =>
              Using.resource(new AutoCloseable { def close(): Unit = subscription.cancel() }) { _ =>
                hear(heard, hold + AguiFollow.Silence, after, terminals, closed)
              }
        // what the subscription brought and was not heard comes again; how the entry ended is said once only
        heard.removeIf {
          case AguiFollow.Heard.Event(_) => true
          case _                         => false
        }
        if !Thread.currentThread().isInterrupted then
          sendGaps(running)
          sendState()
        ended.next match
          case AguiFollow.Next.Floor(floor) if floor > ended.after =>
            from(floor, ended.terminals, ended.closed, resubscribed)
          case AguiFollow.Next.Lost(again, tell, pause) =>
            val next = again && resubscribed < options.maxResubscribes
            // giving up on live detail is always told
            if tell || !next then send(mapper.onEvent(StreamEvent.Disconnected(ended.after, DisconnectReason.Lagging)))
            val interrupted = next && pause &&
              CancelledError.catchInterrupt(Thread.sleep(AguiFollow.pause(resubscribed).toMillis)).isLeft
            if interrupted then Thread.currentThread().interrupt()
            if next && !interrupted then from(ended.after, ended.terminals, ended.closed, resubscribed + 1)
            else follow(ended.after, ended.terminals)
          case _ => follow(ended.after, ended.terminals)
      from(0L, Map.empty, None, 0)
    }

  /** Whether the last event heard was of the entry's own run. */
  private var running = false

  /** Gaps heard since the last event: they name no run, and are of the one the next event shows. */
  private var gapsHeard = Vector.empty[StreamEvent]

  /** The newest checkpoint of the entry's whose state is still to be sent. */
  private var unsent = Option.empty[String]

  private def sendGaps(shown: Boolean): Unit =
    val held = gapsHeard
    gapsHeard = Vector.empty
    if shown then held.foreach(gap => send(mapper.onEvent(gap)))

  private def sendState(): Unit =
    val held = unsent
    unsent = None
    held.foreach(id => send(state(id)))

  /** Sends what is heard, until the subscription has nothing more for this entry; how it ended, and where. */
  @tailrec private def hear(
    heard: LinkedBlockingQueue[AguiFollow.Heard],
    silence: FiniteDuration,
    after: Long,
    terminals: Map[String, RunEvent],
    closed: Option[QueueEntry]
  ): AguiFollow.Ended =
    def ended(next: AguiFollow.Next) = AguiFollow.Ended(after, terminals, closed, next)
    if gone || closed.exists(_.closedAtSeq.forall(_ <= after)) then ended(AguiFollow.Next.Follow)
    else
      // a commit that waits already will bring a newer state: only the newest of them is read
      if heard.isEmpty then sendState()
      // open, it waits for as long as the run takes; closed, what is still to come is on its way
      def next() = if closed.isEmpty then heard.take() else heard.poll(silence.toNanos, TimeUnit.NANOSECONDS)
      CancelledError.catchInterrupt(Option(next())) match
        case Left(_) =>
          // `follow` finds the thread interrupted, and says so
          Thread.currentThread().interrupt()
          ended(AguiFollow.Next.Follow)
        case Right(None) => ended(AguiFollow.Next.Follow)
        case Right(Some(AguiFollow.Heard.Unread)) =>
          ended(AguiFollow.Next.Lost(again = false, tell = true, pause = false))
        case Right(Some(AguiFollow.Heard.Closed(now))) =>
          own ++= now.runIds.map(_.value)
          hear(heard, silence, after, terminals, Some(now))
        case Right(Some(AguiFollow.Heard.Event(event))) =>
          event match
            case StreamEvent.Disconnected(
                  _,
                  DisconnectReason.ReplayFailed(GraphError.ReplayUnavailable(_, earliest))
                ) =>
              ended(AguiFollow.Next.Floor(earliest - 1))
            case StreamEvent.Disconnected(_, reason) =>
              ended(AguiFollow.Next.Lost(again = true, tell = own.nonEmpty, reason != DisconnectReason.Lagging))
            case StreamEvent.Durable(record) =>
              isOwn(record.runId, closed.isDefined) match
                // this event is heard again
                case None => ended(AguiFollow.Next.Lost(again = true, tell = true, pause = true))
                case Some(mine) =>
                  running = mine
                  sendGaps(mine)
                  val commit = mine && commits(record)
                  if !commit then sendState()
                  if mine then send(mapper.onEvent(event))
                  if commit && viewing then unsent = record.checkpointId
                  val seen =
                    if mine && isTerminal(record.event) then terminals.updated(record.runId, record.event)
                    else terminals
                  hear(heard, silence, record.seq, seen, closed)
            case StreamEvent.Live(e) =>
              isOwn(e.runId, closed.isDefined) match
                case None => ended(AguiFollow.Next.Lost(again = true, tell = true, pause = true))
                case Some(mine) =>
                  running = mine
                  sendGaps(mine)
                  sendState()
                  if mine then send(mapper.onEvent(event))
                  hear(heard, silence, after, terminals, closed)
            case StreamEvent.LiveGap(_) =>
              gapsHeard :+= event
              hear(heard, silence, after, terminals, closed)
            case StreamEvent.Nested(_, _) => hear(heard, silence, after, terminals, closed)

  /** Follows from thread event `after`; `terminals` is the terminal event of each of the entry's runs seen so far. */
  @tailrec private def follow(after: Long, terminals: Map[String, RunEvent]): Unit =
    if !gone then
      submitter.follow(config.tenantId, entry.id, after, pageSize, pageWait) match
        case Left(_: CancelledError) =>
          // the caller wants out (its thread was interrupted): following stops, the run goes on
          send(mapper.failed("following the run stopped; the run goes on", AguiMapper.Codes.Failed))
          Thread.currentThread().interrupt()
        // the log was pruned or compacted past `after`: follow on from its floor. The events skipped are not sent; the
        // closing snapshot and terminal event come from the entry's outcome and closing checkpoint, not from them. A
        // floor at or below `after` would make no progress, and is an error like any other
        case Left(GraphError.ReplayUnavailable(_, earliest)) if earliest - 1 > after => follow(earliest - 1, terminals)
        case Left(error) => send(mapper.failed(messageOf(error), AguiMapper.Codes.Failed))
        case Right(page) =>
          val events = page.events
          // the newest record of the page that names a checkpoint the run committed: its state is sent there, once
          val newest = if viewing then events.lastIndexWhere(commits) else -1
          events.zipWithIndex.foreach { (record, i) =>
            send(mapper.onEvent(StreamEvent.Durable(record)))
            if i == newest then record.checkpointId.foreach(id => send(state(id)))
          }
          val seen = terminals ++ events.filter(r => isTerminal(r.event)).map(r => r.runId -> r.event)
          // the last attempt's own terminal event: an earlier attempt's (a timeout retried, a drain's cancel) is not
          // how the entry ended
          if page.finished then close(page.entry, page.entry.attempts.lastOption.flatMap(a => seen.get(a.runId.value)))
          else follow(page.next, seen)

  private def state(checkpointId: String): Vector[AguiEvent] =
    def read = agent.runtime.checkpoint(threadId, checkpointId, config)
    // once more, as a read can fail once; after that the closing checkpoint gives it, if it is read ([[finish]])
    read.orElse(read) match
      case Right(checkpoint) =>
        stateMissed = false
        mapper.stateDelta(checkpoint)
      case Left(error) =>
        stateMissed = true
        AguiFollow.logger.warn(
          s"A followed run's state was not sent: its checkpoint was not read (${error.productPrefix})"
        )
        Vector.empty

  /**
   * The closing: the entry's closing checkpoint and result, as [[AguiMapper.finished]] maps them. A `Done` entry whose
   * closing checkpoint was pruned (a retention policy) did not fail, and is not reported failed: completed, it ends
   * `RUN_FINISHED` with no result and no snapshot ([[AguiMapper.completedUnread]]); suspended, its interrupts cannot
   * be offered, and it ends `RUN_ERROR` `llm4s:history_pruned`. A failed entry with no closing checkpoint, or one whose
   * checkpoint cannot be read for another reason, is `RUN_ERROR` `llm4s:failed` as before.
   */
  private def close(closed: QueueEntry, terminal: Option[RunEvent]): Unit =
    val read    = closingOf(closed)
    val closing = read.toOption.flatten
    val pruned  = read.left.toOption.exists(_.isInstanceOf[GraphError.CheckpointNotFound])
    // a cancel or a timeout the last attempt's own terminal event records is told as `status` tells it, pruned or not
    val stopped = terminal.exists {
      case RunEvent.RunCancelled(_) | RunEvent.RunTimedOut(_) => true
      case _                                                  => false
    }
    (closed.outcome, pruned && !stopped) match
      case (Some(EntryOutcome.Done(_, Some(CheckpointStatus.Completed))), true) => send(mapper.completedUnread())
      case (Some(EntryOutcome.Done(_, Some(CheckpointStatus.Suspended))), true) =>
        send(mapper.failed(AguiMapper.HistoryPrunedMessage, AguiMapper.Codes.HistoryPruned))
      case _ => finish(closed, terminal, closing)

  /**
   * The closing from the entry's outcome, its last attempt's terminal event and its closing checkpoint, if read. A
   * suspended entry is offered its interrupts while the thread still waits on them, also past a later checkpoint that
   * kept them (a state update); the `MESSAGES_SNAPSHOT` sent is still the closing checkpoint's. One a later turn
   * answered some or all of the interrupts of ([[AguiFollow.superseded]]; or none of what is pending is its own,
   * [[AguiFollow.own]]) ends `RUN_ERROR` `llm4s:superseded`, with no snapshot; a store error while reading the thread
   * to check is `llm4s:failed`.
   */
  private def finish(closed: QueueEntry, terminal: Option[RunEvent], closing: Option[Checkpoint]): Unit =
    // its interrupts only while the thread still waits at that checkpoint: once it was resumed, what is pending (if
    // anything) belongs to another turn
    def suspended(c: Checkpoint): Result[AgentStatus] =
      agent.runtime.history(threadId, limit = 1, config = config).map(_.headOption).flatMap {
        // still waiting on them, at that checkpoint or a later one that kept them (a state update)
        case Some(latest) if !AguiFollow.superseded(c, latest) =>
          // a resume can commit between the two reads: only the interrupts the entry's checkpoint parked are its
          agent.pending(threadId, config).flatMap {
            case Some(pending) =>
              AguiFollow.own(pending, c).map(AgentStatus.Suspended(_)).toRight(AguiFollow.Superseded(threadId.value))
            case None => Left(ProcessingError("queued run", "no pending interrupt"))
          }
        case Some(_) => Left(AguiFollow.Superseded(threadId.value))
        case None    => Left(ProcessingError("queued run", "the thread has no checkpoint"))
      }
    AguiFollow.status(threadId, terminal, closed.outcome, closing, suspended) match
      case Left(_: AguiFollow.Superseded) =>
        send(mapper.failed(AguiMapper.SupersededMessage, AguiMapper.Codes.Superseded))
      case status =>
        // with no closing checkpoint a result's own messages are none here: an empty snapshot would clear the
        // client's list, so such a result is an error, which sends no snapshot
        val result = status.flatMap { s =>
          closing
            .map(c => AgentResult(threadId, RunId(c.runId), agent.id, s, Vector.empty, UsageSummary(), UsageSummary()))
            .toRight(ProcessingError("queued run", "the closing checkpoint could not be read"))
        }
        if stateMissed then closing.foreach(c => send(mapper.lateState(c)))
        send(mapper.finished(result, closing))

  /**
   * The entry's closing checkpoint: the one its `Done` outcome names (`GraphError.CheckpointNotFound` once pruned),
   * else the thread's latest if one of its runs wrote it.
   */
  private def closingOf(closed: QueueEntry): Result[Option[Checkpoint]] =
    closed.outcome match
      case Some(EntryOutcome.Done(Some(id), _)) => agent.runtime.checkpoint(threadId, id, config).map(Some(_))
      case _ =>
        val runs = closed.runIds.map(_.value)
        agent.runtime
          .history(threadId, limit = 1, config = config)
          .map(_.headOption.filter(c => runs(c.runId)))

  private def commits(record: EventRecord): Boolean =
    record.checkpointId.isDefined && (record.event match
      case RunEvent.CheckpointCommitted(_) => true
      case event                           => isTerminal(event)
    )

  private def isTerminal(event: RunEvent): Boolean = event match
    case RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunFailed(_) | RunEvent.RunCancelled(_) |
        RunEvent.RunTimedOut(_) =>
      true
    case _ => false

  private def messageOf(error: LLMError): String =
    if options.exposeErrors then error.message else AguiMapper.FailedMessage

  /**
   * Emits `events` in order; a throw means the client went away, and nothing more is written. A terminal event is
   * counted once written; a client gone before one was is counted `client_gone` (`AguiMetrics.Runs`).
   */
  private def send(events: Vector[AguiEvent]): Unit =
    events.foreach { event =>
      if !gone then
        // a fatal error is not caught by Try, and reaches the caller
        if Try(emit(event)).isFailure then
          gone = true
          countRun("client_gone")
        else
          event match
            case AguiEvent.RunFinished(_, _, _, outcome, _) => countRun(outcome.toJson("type").str)
            case AguiEvent.RunError(_, code) =>
              if countRun("error") then
                options.metrics.foreach(_.increment(AguiMetrics.Errors, Seq(agent.id.value, code.getOrElse(""))))
            case _ => ()
    }

  /** Counts how the request ended, once; whether this call counted it. */
  private def countRun(outcome: String): Boolean =
    if counted then false
    else
      counted = true
      options.metrics.foreach(_.increment(AguiMetrics.Runs, Seq(agent.id.value, outcome)))
      true

private[agui] object AguiFollow:
  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.agent.agui.AguiFollow")

  /** What a live follow hears, from its subscription and from the queue. */
  private enum Heard:
    case Event(event: StreamEvent)
    case Closed(entry: QueueEntry)

    /** The entry could not be read. */
    case Unread

  /** How long to wait after the `failed`-th failure in a row, from 0, before trying again. */
  private def pause(failed: Int): FiniteDuration = 100.millis * (1L << math.min(failed, 5))

  /** What a follow does once a subscription has ended. */
  private enum Next:
    /** The queue's own follow goes on: the entry closed, or nothing more is to come from a subscription. */
    case Follow

    /** The log begins at this event, above where the subscription did: another begins there. */
    case Floor(at: Long)

    /**
     * Live events were or may be lost: whether another subscription may help, whether to `tell` the client also then,
     * and whether to `pause` before it, as something failed.
     */
    case Lost(again: Boolean, tell: Boolean, pause: Boolean)

  /** Where a subscription left off: its last durable event, and the entry if it has closed, which is said once only. */
  final private case class Ended(
    after: Long,
    terminals: Map[String, RunEvent],
    closed: Option[QueueEntry],
    next: Next
  )

  /** How many events wait for a slow client before the subscription's own queue does, which then drops live ones. */
  private val Buffered = 256

  /** How long after the entry closed, beside the relay's hold, a subscription may say nothing before it is given up. */
  private val Silence: FiniteDuration = 5.seconds

  /** Follows `entryId` for `scope`; `Left` when the entry cannot be read for its tenant, with nothing emitted. */
  def apply(
    agent: Agent,
    submitter: RunSubmitter,
    entryId: EntryId,
    scope: AguiScope,
    options: AguiOptions,
    pageSize: Int,
    pageWait: FiniteDuration
  )(emit: AguiEvent => Unit): Result[Unit] =
    val tenant = scope match
      case AguiScope.Tenant(t, _) => Some(t)
      case AguiScope.Unscoped     => None
    submitter.entry(tenant, entryId).map { entry =>
      new AguiFollow(agent, submitter, entry, scope, options, pageSize, pageWait, emit).run()
    }

  /**
   * Whether a later turn answered the suspension `closing` records, `latest` being the thread's latest checkpoint:
   * `latest` is another checkpoint and no longer holds the same parked continuations. A later checkpoint that still
   * holds them (a state update keeps the status and what is parked) answered nothing. A partial resume, which answers
   * some of them, reads as superseded though the rest are pending. Only a suspended `closing` is asked about.
   */
  def superseded(closing: Checkpoint, latest: Checkpoint): Boolean =
    latest.id != closing.id &&
      !(latest.status == CheckpointStatus.Suspended && latest.snapshot.parked == closing.snapshot.parked)

  /**
   * The part of `pending` (the thread's pending interrupts, read after its latest checkpoint) that is the entry's own:
   * the interrupts `closing` parked, a delegated one by the parent interrupt its composite id goes through; `None`
   * when none is.
   */
  def own(pending: Suspension, closing: Checkpoint): Option[Suspension] =
    def keep[A](v: Vector[(InterruptId, A)]) = v.filter((id, _) => owns(id, closing))
    val kept = pending
      .withApprovals(keep(pending.approvals))
      .withQuestions(keep(pending.questions))
      .withMiddlewareQuestions(keep(pending.middlewareQuestions))
      .withBreakpoints(keep(pending.breakpoints))
      .withDelegated(keep(pending.delegated))
      .withTaskCalls(pending.taskCalls.filter((id, _) => owns(id, closing)))
      .withClientCalls(keep(pending.clientCalls))
    Option.when(kept.clientCalls.nonEmpty || AguiInterrupts.of(kept, _ => false).nonEmpty)(kept)

  /** Whether interrupt `id` (a composite one by its parent's part) is one `closing` parked. */
  def owns(id: InterruptId, closing: Checkpoint): Boolean =
    val parent = id.value.takeWhile(_ != DelegatedAnswers.Separator)
    closing.snapshot.parked.exists(_.interruptId == parent)

  /** A later turn answered some or all of a followed suspended entry's interrupts: not a failure, [[superseded]]. */
  final case class Superseded(threadId: String) extends LLMError:
    override val message: String = s"A later turn on thread '$threadId' answered the run's suspension"

  /**
   * How a followed entry ended (design, decision 6), from the last attempt's own terminal record, the entry's outcome
   * and its closing checkpoint: a cancel (`RunCancelled`, or an entry `Cancelled` or `Interrupted`) is
   * `GraphError.Cancelled`, a timeout `DeadlineExceeded`, a guardrail block `Blocked`, `OutputInvalid` itself, any other
   * failure a `ProcessingError` naming only its kind; else the status the closing checkpoint records, or for a
   * suspended one `suspended` of it, and an error when there is no closing checkpoint.
   */
  def status(
    threadId: ThreadId,
    terminal: Option[RunEvent],
    outcome: Option[EntryOutcome],
    closing: Option[Checkpoint],
    suspended: Checkpoint => Result[AgentStatus]
  ): Result[AgentStatus] =
    (terminal, outcome) match
      case (Some(RunEvent.RunCancelled(_)), _) | (_, Some(EntryOutcome.Cancelled(_) | EntryOutcome.Interrupted(_))) =>
        Left(GraphError.Cancelled(Some(threadId.value), closing.map(_.id)))
      case (Some(RunEvent.RunTimedOut(_)), _) => Left(GraphError.DeadlineExceeded(threadId.value, closing.map(_.id)))
      case (_, Some(EntryOutcome.Failed(FailureReason.Blocked(guardrail)))) =>
        Right(AgentStatus.Blocked(guardrail, None))
      case (_, Some(EntryOutcome.Failed(FailureReason.OutputInvalid(errors)))) =>
        Left(GraphError.OutputInvalid(errors))
      case (_, Some(EntryOutcome.Failed(reason))) => Left(ProcessingError("queued run", reason.productPrefix))
      case _ =>
        closing match
          case Some(c) if c.status == CheckpointStatus.Suspended => suspended(c)
          case Some(c)                                           => settled(c)
          case None => Left(ProcessingError("queued run", "the closing checkpoint could not be read"))

  /**
   * The status a closing checkpoint records, as the run's own result had it (`AgentRun.settledStatus`): the answer is
   * the last assistant message's text. A checkpoint with no outcome is an error.
   */
  def settled(closing: Checkpoint): Result[AgentStatus] =
    def messages: Vector[org.llm4s.llmconnect.model.Message] =
      closing.snapshot.state
        .get("messages")
        .flatMap(v => Try(upickle.default.read[Vector[StoredMessage]](v.value)).toOption)
        .fold(Vector.empty)(_.map(_.message))
    def answer = messages.reverseIterator.collectFirst { case a: AssistantMessage => a.content }
    closing.outcome match
      case Some(RunOutcome.Answered) =>
        answer
          .toRight(ProcessingError("queued run", "the turn completed without an assistant message"))
          .map(AgentStatus.Completed(_))
      case Some(RunOutcome.Truncated) =>
        Right(
          AgentStatus.Truncated(
            messages.lastOption
              .collect {
                case a: AssistantMessage if a.toolCalls.isEmpty => a.content
              }
              .getOrElse("")
          )
        )
      case Some(RunOutcome.StepLimitReached)   => Right(AgentStatus.StepLimitReached)
      case Some(RunOutcome.TokenLimitReached)  => Right(AgentStatus.TokenLimitReached)
      case Some(RunOutcome.Blocked(guardrail)) => Right(AgentStatus.Blocked(guardrail, None))
      case Some(RunOutcome.OutputInvalid(es))  => Left(GraphError.OutputInvalid(es))
      case Some(RunOutcome.Failed(kind, _))    => Left(ProcessingError("queued run", s"$kind"))
      case None => Left(ProcessingError("queued run", "the closing checkpoint records no outcome"))
