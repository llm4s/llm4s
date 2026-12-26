package org.llm4s.agent.agui

import org.llm4s.agent.{ Agent, AgentResult, AgentRun, AgentStatus, Suspension }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.tool.{ ClientToolResult, ToolContent }
import org.llm4s.agent.graph.toolloop.ToolQuestionRequest
import org.llm4s.agent.service.{ EntryId, RunSubmitter }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.model.{ Message, ToolCallId, UsageSummary, UserMessage }
import org.llm4s.types.Result

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.collection.mutable
import scala.util.{ Try, Using }
import scala.util.chaining.*
import scala.util.control.NonFatal

/**
 * The in-process glue a route calls for one AG-UI request (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * decisions 2, 4, 6 and 7): it checks the [[AguiInput]], runs the agent's turn in this process (`Agent.stream`, or
 * `Agent.streamResume` for a `resume`, checked first against `Agent.pending`), maps the run with an [[AguiMapper]]
 * and hands each event to `emit`, ending with exactly one terminal event.
 *
 * `Agent.pending` reads a thread as suspended until a resume of it commits its first checkpoint. Input without a
 * `resume` in that time gets the interrupts again, and a second `resume` is refused with `llm4s:thread_busy`; after
 * that commit a second `resume` is `llm4s:interrupt_not_pending`. If the commit lands while it is being checked it
 * can also be `llm4s:failed`.
 *
 * Threads: the run's listener only maps, appending to an outbound buffer of [[AguiOptions.outboundBytes]], and waits
 * for room when it is full; a writer, one virtual thread per request, calls `emit` with each event in order. A client
 * slower than that makes the subscription lag: `CUSTOM` `llm4s.live_gap` is written and the writer resubscribes from
 * the last event delivered, under the run's tenant, at most [[AguiOptions.maxResubscribes]] times; the turn is never
 * cancelled for it, and the closing `MESSAGES_SNAPSHOT` repairs the lost text. No checkpoint is read on a listener.
 *
 * With a state view ([[AguiOptions.stateView]], decision 5), the view of the thread's latest checkpoint is sent as
 * `STATE_SNAPSHOT` after `RUN_STARTED`. The listener only marks each durable record that names a checkpoint; the
 * writer, for each batch of frames it takes, reads the newest marked checkpoint once and writes its
 * [[AguiMapper.stateDelta]] at that mark, so reads are coalesced and the last one, of the checkpoint the run ended on,
 * is written before the terminal event.
 *
 * A failed `emit` (the client went away) cancels the run, waits for it to end and frees the thread, writing nothing
 * more. An interrupt of the calling thread while it awaits the run cancels the run too, then writes one terminal
 * event: the run's own (`RUN_FINISHED` `cancelled` for a cancelled turn), or `RUN_ERROR` `llm4s:cancel_timeout` when it
 * does not end within [[AguiOptions.drainTimeout]]. The interrupt flag is set again on return.
 */
@Experimental
object AguiRun:

  /**
   * Runs `input` on `agent` for `scope`, calling `emit` with each AG-UI event, from a writer thread; returns once the
   * terminal event has been emitted, or once the client has gone. `config` gives the run's budgets and metadata (each
   * run's, when a user message behind client tools' results makes the request two: the results' run, then the message's);
   * its tenant and principal are replaced by `scope`'s, and its run id by a new one (the client's `runId` is never an
   * llm4s run id). The server checks that the caller owns `input.threadId` within the tenant before calling this.
   *
   * `emit` must not block indefinitely, so the caller's transport needs a write timeout: this waits for the writer
   * uninterruptibly, and would not return while an `emit` is stuck.
   *
   * An unexpected exception (a bug, not a refusal or a run's failure) is rethrown once the request is closed: the run
   * cancelled and awaited within [[AguiOptions.drainTimeout]], `RUN_ERROR` `llm4s:failed` written if no terminal event
   * was, and the writer finished.
   */
  def stream(
    agent: Agent,
    input: AguiInput,
    scope: AguiScope,
    options: AguiOptions = AguiOptions.default,
    config: RunConfig = RunConfig()
  )(emit: AguiEvent => Unit): Unit =
    new Session(agent, input, scope, options, config, Probe(), emit).run()

  /**
   * Follows queue entry `entryId`, a run a worker executes on this instance or another over the same store, calling
   * `emit` with its AG-UI events on the calling thread; returns once the terminal event has been emitted, the client
   * has gone, or the calling thread was interrupted (its flag set again). The queued-run follow mode (design, settled
   * point 1 and decision 6): `RUN_STARTED`, `CUSTOM` and state events, then the closing `MESSAGES_SNAPSHOT` and terminal
   * event from the entry's closing checkpoint. Text, reasoning and tool call events are never stored: they come as the
   * worker's run sends them when `agent`'s runtime and the worker's have a `LiveRelay` between them (RFC 0015) and the
   * worker's agent streams, and otherwise not at all, but for the calls of an entry that ends waiting on the client's own
   * tools (RFC 0017), read from its suspension. What a relay lost is a `CUSTOM` `llm4s.live_gap`, and the closing
   * snapshot has the whole text. `runId` in `RUN_STARTED` and `RUN_FINISHED` is the entry id.
   *
   * The run belongs to the queue: a failing `emit` or an interrupt stops the following, never the run. `Left`, with
   * nothing emitted, when the entry cannot be read for `scope`'s tenant (unknown, reclaimed, or another tenant's).
   * Each read waits up to `pageWait` for a commit and returns at most `pageSize` events (`RunSubmitter.follow`). Events
   * behind the thread's replay floor (`Checkpointer.prune`, `compactEvents`) are skipped, with no event in their place:
   * following goes on from the floor, and the closing events, which come from the entry, are unchanged. If the entry's
   * closing checkpoint was pruned too, a completed entry ends `RUN_FINISHED` with no `result` and no
   * `MESSAGES_SNAPSHOT` (the answer cannot be read), and a suspended one `RUN_ERROR` `llm4s:history_pruned`. A
   * suspended entry whose thread a later turn resumed, with its closing checkpoint kept, ends `RUN_ERROR`
   * `llm4s:superseded`: a later turn answered some or all of its interrupts, and the run did not fail. A later
   * checkpoint that kept them (a state update) still offers them. Real failures, and a store error while
   * checking, are `RUN_ERROR` `llm4s:failed`. As with [[stream]], the server checks that the caller owns the entry's
   * thread within the tenant before calling this.
   */
  def follow(
    agent: Agent,
    submitter: RunSubmitter,
    entryId: EntryId,
    scope: AguiScope,
    options: AguiOptions = AguiOptions.default,
    pageSize: Int = 100,
    pageWait: FiniteDuration = 15.seconds
  )(emit: AguiEvent => Unit): Result[Unit] =
    AguiFollow(agent, submitter, entryId, scope, options, pageSize, pageWait)(emit)

  /**
   * [[stream]] with test hooks: `onListen` runs first on every listener call, `onRead` on every store read,
   * `onBatch` on every writer batch holding state marks (their checkpoint ids), `onStateRead` before each state read,
   * `onTerminalQueued` once the terminal event is in the outbound buffer, behind every frame and state mark before it.
   */
  private[agui] def probed(
    agent: Agent,
    input: AguiInput,
    scope: AguiScope,
    options: AguiOptions,
    config: RunConfig,
    probe: Probe
  )(emit: AguiEvent => Unit): Unit =
    new Session(agent, input, scope, options, config, probe, emit).run()

  final private[agui] case class Probe(
    onListen: StreamEvent => Unit = _ => (),
    onRead: () => Unit = () => (),
    onResubscribed: () => Unit = () => (),
    beforeResubscribe: () => Unit = () => (),
    onBatch: Vector[String] => Unit = _ => (),
    onStateRead: String => Unit = _ => (),
    onTerminalQueued: () => Unit = () => ()
  )

  /** The roles that never seed a thread: an agent's history holds no system message (design, decision 7). */
  private val UnseedableRoles: Set[String] = Set("system", "developer")

  /** A recovery that did not end within the drain timeout after it was cancelled. */
  private case object RecoveryTimedOut extends LLMError:
    val message: String = "the recovery did not end after it was cancelled"

  private val WaitsOnInterrupts = "the thread waits on interrupts: answer them with resume"
  private val WaitsOnClient     = "the thread waits on client tools: send a tool message with each one's result"

  /** Why input on a thread whose last answer has not passed the agent's checks, and could not be recovered, is refused. */
  private[agui] val UnpassedRefusal: String =
    "the last answer has not passed the agent's checks; the application must recover the thread"

  /** A client's `runId`: 1 to 128 characters of `A-Z a-z 0-9 . _ : -` (design, decision 7). */
  private val ClientRunId = "[A-Za-z0-9._:-]{1,128}".r

  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.agent.agui.AguiRun")

  /** The most characters of a client's value a log line carries. */
  private[agui] val LoggedLength = 128

  /**
   * A client-chosen value as a log line may carry it: control characters and line separators replaced by `?`, so it
   * cannot start a line of its own, and cut to [[LoggedLength]] characters. A thread id is any string the client sent.
   */
  private[agui] def loggable(value: String): String =
    val cut = value.take(LoggedLength).map { c =>
      if Character.isISOControl(c) || c == '\u2028' || c == '\u2029' then '?' else c
    }
    if value.length > LoggedLength then s"$cut..." else cut

  private def locked[A](lock: ReentrantLock)(body: => A): A =
    lock.lock()
    Using.resource(new AutoCloseable { def close(): Unit = lock.unlock() })(_ => body)

  /** `body` with the interrupt flag cleared, set again afterwards if it was set. */
  private def uninterrupted[A](body: => A): A =
    val was = Thread.interrupted()
    Using.resource(new AutoCloseable { def close(): Unit = if was then Thread.currentThread().interrupt() })(_ => body)

  private def terminal(record: EventRecord, run: RunId): Boolean =
    record.runId == run.value && (record.event match
      case RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunFailed(_) | RunEvent.RunCancelled(_) |
          RunEvent.RunTimedOut(_) =>
        true
      case _ => false
    )

  private enum Item:
    case Frame(event: AguiEvent)
    case Resubscribe(afterSeq: Long)

    /**
     * The run committed checkpoint `checkpointId`: its state events go here, read by the writer. `held` is that
     * checkpoint when the caller has it, for a read that fails.
     */
    case State(checkpointId: String, held: Option[Checkpoint])

    /**
     * An interrupt ending's `STATE_SNAPSHOT`, which replaces what the client holds: the state last sent once the writer
     * gets here, so it takes in every mark before it.
     */
    case Standing
    case Done

  /** The state at a checkpoint, as a client that holds the state settled before it needs it. */
  private enum Shown:
    case Value(state: ujson.Value)

    /** The state settled before: nothing since shows. */
    case Settled

    /** No state: neither the checkpoint nor any looked at before it shows one. */
    case Nothing

  /**
   * The frames waiting for the writer, bounded in bytes; one frame larger than the bound still passes alone. A frame
   * the writer has taken still counts until it is written ([[release]]), so the bound holds while the writer works
   * through a batch.
   */
  final private class Outbound(limit: Int):
    private val lock   = new ReentrantLock()
    private val room   = lock.newCondition()
    private val ready  = lock.newCondition()
    private val items  = mutable.Queue.empty[(Item, Int)]
    private var bytes  = 0
    private var closed = false

    /**
     * Appends `item`, waiting for room. A listener's wait is interruptible, so cancelling its subscription ends it; the
     * calling thread's is not, so an interrupt there never loses the terminal event.
     */
    def put(item: Item, size: Int, interruptible: Boolean): Unit = locked(lock) {
      while !closed && bytes > 0 && bytes + size > limit do
        if interruptible then room.await() else room.awaitUninterruptibly()
      if !closed then
        // adjacent state marks are one, so marks stay bounded by the frames. The older is not lost: the writer finds it
        // from the newer, back through the history, when the newer shows nothing (`shown`)
        if item.isInstanceOf[Item.State] && items.lastOption.exists(_._1.isInstanceOf[Item.State]) then
          items(items.size - 1) = item -> size
        else items.enqueue(item        -> size)
        bytes += size
        ready.signal()
    }

    /** Every item queued, with its size, waiting for one; `Done` alone once closed and empty. */
    def takeAll(): Vector[(Item, Int)] = locked(lock) {
      while items.isEmpty && !closed do ready.await()
      if items.isEmpty then Vector(Item.Done -> 0)
      else items.dequeueAll(_ => true).toVector
    }

    /** `size` bytes taken by [[takeAll]] were written (or dropped): room for more. */
    def release(size: Int): Unit =
      if size > 0 then
        locked(lock) {
          bytes = math.max(0, bytes - size)
          room.signalAll()
        }

    /** Drops what is queued and everything put later; for a client that has gone. */
    def close(): Unit = locked(lock) {
      closed = true
      items.clear()
      bytes = 0
      room.signalAll()
      ready.signalAll()
    }

  private val NoContent: ToolContent = ToolContent.Json(ujson.Str(""))

  /** What the model is told of a client's call that a new message left without a result. */
  private val NoResult: ClientToolResult =
    ClientToolResult(NoContent, Some("the client returned no result for this call"))

  final private class Session(
    served: Agent,
    input: AguiInput,
    scope: AguiScope,
    options: AguiOptions,
    base: RunConfig,
    probe: Probe,
    emit: AguiEvent => Unit
  ):
    private val threadId = input.threadId
    private val config: RunConfig = (scope match
      case AguiScope.Tenant(tenant, principal) => base.withTenantId(tenant).withPrincipal(principal)
      case AguiScope.Unscoped                  => base.withTenantId(None).withPrincipal(None)
    ).withRunId(RunId.random())

    // the agent every run of the request is made through: with the client's tools, once they are checked
    @volatile private var agent = served

    private val outbound = new Outbound(options.outboundBytes)

    // mapLock orders mapping and buffering: held while a listener (or the closing) maps and appends its frames
    private val mapLock           = new ReentrantLock()
    @volatile private var mapper  = refusal()
    private val viewing           = !(options.stateView eq AguiStateView.none)
    @volatile private var initial = Option.empty[ujson.Value]
    // the thread's latest checkpoint when the request began, with the state there
    @volatile private var opening = Option.empty[(String, Shown)]

    // stateLock guards what the closing waits on; never held while waiting for buffer room
    private val stateLock              = new ReentrantLock()
    private val changed                = stateLock.newCondition()
    private var terminalSeen           = false
    private var following              = false
    private var closing                = false
    private var resubscribes           = 0
    private var active                 = Option.empty[Subscription]
    @volatile private var gone         = false
    @volatile private var streamFailed = false
    @volatile private var cancelWanted = false
    @volatile private var reinterrupt  = false
    private val terminalSent           = new AtomicBoolean(false)
    private val writerFatal            = new AtomicReference[Throwable](null)
    private val runRef                 = new AtomicReference[AgentRun](null)

    // a user message behind client tools' results is the request's second run ([[answeredFirst]]): whether the first
    // still maps (under mapLock), and whether the message is yet to be taken
    private var leading               = false
    @volatile private var messageLeft = false

    def run(): Unit =
      input.ignored.toVector.sorted
        .filterNot(field => field == "tools" && options.clientTools.offers)
        .foreach(field => count(AguiMetrics.Ignored, field))
      val writer = Thread.ofVirtual().name(s"agui-writer-${config.runId.value}").start(() => write())
      Using.resource(new AutoCloseable { def close(): Unit = finish(writer) })(_ => begin())
      if reinterrupt then Thread.currentThread().interrupt()
      // a fatal error the writer met (in `emit`, say) reaches the caller, once the request is closed
      Option(writerFatal.get).foreach(fatal => throw fatal)

    /**
     * Runs on every exit of [[run]], a throw included: a run that ended without a terminal event (an unexpected
     * failure) is cancelled and gets `RUN_ERROR` `llm4s:failed`, following stops, and the writer is given `Done` and
     * waited for, so it never outlives the request.
     */
    private def finish(writer: Thread): Unit = uninterrupted {
      if !terminalSent.get && !gone then
        stopFollowing()
        // a throw while the run is still going: cancel it and wait, bounded, so the thread is free on return
        cancelWanted = true
        Option(runRef.get).fold(()) { run =>
          if run.cancelAndAwaitEnd(options.drainTimeout) then
            val _ = run.awaitEnded()
        }
        mapped(m =>
          m.runOver(UsageSummary()) ++ leftOut() ++ m.failed(AguiMapper.FailedMessage, AguiMapper.Codes.Failed)
        )
      else stopFollowing()
      if gone && !terminalSent.get then count(AguiMetrics.Runs, "client_gone")
      outbound.put(Item.Done, 0, interruptible = false)
      while writer.isAlive do if CancelledError.catchInterrupt(writer.join()).isLeft then reinterrupt = true
    }

    private def refusal(): AguiMapper = newMapper(None)

    private def newMapper(
      run: Option[RunId],
      answering: Set[ToolCallId] = Set.empty,
      clientOwned: Set[ToolCallId] = Set.empty,
      resumed: Option[String] = None
    ): AguiMapper =
      new AguiMapper(threadId, input.runId, run, options, answering, served.loop.isClientCall, clientOwned, resumed)

    private def begin(): Unit =
      if !ClientRunId.matches(input.runId) then
        refuse(AguiMapper.Codes.InvalidRunId, "the runId must be 1 to 128 characters of A-Z a-z 0-9 . _ : -")
      else if input.protocolVersion.exists(_.takeWhile(_ != '.') != "1") then
        refuse(AguiMapper.Codes.UnsupportedVersion, "only AG-UI protocol version 1 is supported")
      else if offered() then
        read(agent.pending(threadId, config)) match
          case Left(error) => refuse(codeOf(error), messageOf(error))
          case Right(pending) =>
            strays(pending)
            proceed(pending)

    private def proceed(pending: Option[Suspension]): Unit =
      pending match
        case Some(suspension) if suspension.clientCalls.nonEmpty => clientCalls(suspension)
        case pending if input.resume.nonEmpty                    => resume(pending)
        case Some(_) if options.strictInterrupts =>
          refuse(AguiMapper.Codes.ResumeRequired, WaitsOnInterrupts)
        case Some(suspension) => interruptsAgain(suspension)
        case None =>
          input.message match
            case None =>
              refuse(
                AguiMapper.Codes.NoUserMessage,
                if input.clientResults.isEmpty then "the last message must be a user message"
                else "no call waits for a tool message's result now, and the last message is not a user message"
              )
            case Some(message) => turn(message)

    /**
     * Takes the input's tools, when the server allows any: from here [[agent]] offers them to every run of the request.
     * `false` once the request is refused, with nothing read or run: `llm4s:invalid_client_tool`.
     */
    private def offered(): Boolean =
      input.clientTools.filter(_ => options.clientTools.offers) match
        case None => true
        case Some(tools) =>
          options.clientTools
            .decode(tools)
            .flatMap(specs =>
              served.checkingClientTools(specs, options.clientTools.lenientSchemas).left.map(_.message)
            ) match
            case Left(problem) =>
              refuseClient(AguiMapper.Codes.InvalidClientTool, problem)
              false
            case Right(offering) =>
              agent = offering
              count(AguiMetrics.ClientTools, "offered")
              true

    private def refuseClient(code: String, message: String): Unit =
      count(AguiMetrics.ClientTools, "refused")
      refuse(code, message)

    /**
     * Counts input that has a `tool` message for a call that neither waits on the client nor has its result already: a
     * server tool's, or one the thread never made. It is never taken. Resent history is not counted, nor, beside a
     * `resume`, is a message for a call held for the user: CopilotKit adds one with the user's decision as its content.
     */
    private def strays(pending: Option[Suspension]): Unit =
      val waiting = pending.toVector.flatMap(s =>
        s.clientCalls.map((_, r) => waitingId(r)) ++
          (if input.resume.isEmpty then Set.empty else AguiResumes.answering(s))
      )
      val unasked = input.clientResults.keySet -- waiting
      // only counted, so not worth a read of the thread when nobody counts
      if options.metrics.nonEmpty && options.clientTools.offers && unasked.nonEmpty then
        val stray = latest() match
          // while a run holds the thread, the result it is taking is in neither place yet
          case Some(c) =>
            c.status != CheckpointStatus.Running &&
            (unasked -- AguiMessages.answered(threadId, c, served.loop.isClientCall)).nonEmpty
          case None => !options.seedHistory
        if stray then count(AguiMetrics.Ignored, "tool_message")

    /**
     * Input on a thread that waits on the client's own tools (RFC 0017; design `2026-12-03-agui-client-tools-design.md`,
     * decision 5). Its `tool` messages answer the calls they name, beside its `resume`; what it leaves unanswered is sent
     * again when the run ends.
     *
     * A new user message cannot run while the thread waits. So the calls are answered first, those with no result with an
     * error ([[AguiUnanswered.Decline]]; [[AguiUnanswered.Refuse]] refuses the input then), and the message is the next
     * turn, in the same request ([[answeredFirst]]). It is common: CopilotKit sends a tool's result with the user's next
     * message when the tool threw or is not to be followed up. While an interrupt is pending too the message cannot run,
     * so nothing is declined for it, and the client is told ([[AguiMapper.MessageNotTaken]]).
     *
     * A result is matched by the id its call was sent with, which no other call has ([[AguiMessages.clientId]]): one sent
     * again, late or in an old list, answers nothing.
     */
    private def clientCalls(suspension: Suspension): Unit =
      val waiting    = suspension.clientCalls.map((id, request) => waitingId(request) -> id)
      val results    = waiting.flatMap((call, id) => input.clientResults.get(call).map(r => id -> within(r))).toMap
      val missing    = waiting.filterNot((_, id) => results.contains(id))
      val interrupts = AguiInterrupts.of(suspension, _ => false).nonEmpty
      val declined   = missing.map((_, id) => id -> upickle.default.writeJs(NoResult)).toMap
      // beside a `resume` alone a trailing user message is the list as it was; one behind a call's result is new
      val message = input.message.filter(_ => input.resume.isEmpty || results.nonEmpty)
      val resolved: Either[AguiResumes.Refusal, Map[InterruptId, ujson.Value]] =
        if input.resume.isEmpty then Right(Map.empty) else AguiResumes.answers(suspension, input.resume)
      resolved match
        case Left(r) => refuse(r.code, r.message)
        case Right(decisions) =>
          val held = interrupts && decisions.isEmpty
          if options.strictInterrupts && (held || (results.isEmpty && decisions.isEmpty && message.isEmpty)) then
            refuse(AguiMapper.Codes.ResumeRequired, if held then WaitsOnInterrupts else WaitsOnClient)
          else
            message match
              case None if results.isEmpty && decisions.isEmpty => interruptsAgain(suspension)
              case None                                         => answerClient(suspension, results, decisions)
              case Some(_) if missing.nonEmpty && options.onUnanswered == AguiUnanswered.Refuse =>
                refuseClient(AguiMapper.Codes.ClientResultMissing, WaitsOnClient)
              case Some(_) if held && results.isEmpty => interruptsAgain(suspension, notTaken)
              case Some(_) if held                    => answerClient(suspension, results, opening = notTaken)
              case Some(next)                         => answeredFirst(suspension, results, decisions ++ declined, next)

    private def waitingId(request: ToolQuestionRequest): ToolCallId =
      ToolCallId(AguiMessages.waitingId(threadId, request, served.loop.isClientCall))

    /**
     * `result`, or for one over the limit an error the model reads in its place. Not a refusal of the input: a front end
     * sends its whole list each time, so every later input would be refused for the same result.
     */
    private def within(result: ClientToolResult): ClientToolResult =
      if options.clientTools.admits(result) then result
      else
        val limit = options.clientTools.maxResultBytes
        ClientToolResult(NoContent, Some(s"the client's result takes more than $limit bytes, so it was not read"))

    private val notTaken: Vector[AguiEvent] = Vector(AguiEvent.Custom(AguiMapper.MessageNotTaken, ujson.Obj()))

    /** Resumes the thread with the client's `results` and `others`, the answers to its interrupts or to calls declined. */
    private def answerClient(
      suspension: Suspension,
      results: Map[InterruptId, ClientToolResult],
      others: Map[InterruptId, ujson.Value] = Map.empty,
      opening: Vector[AguiEvent] = Vector.empty
    ): Unit =
      resumeWith(suspension, answersOf(results, others), opening)(answered(suspension, results, others))

    private def answersOf(
      results: Map[InterruptId, ClientToolResult],
      others: Map[InterruptId, ujson.Value]
    ): Map[InterruptId, ujson.Value] =
      others ++ results.map((id, result) => id -> upickle.default.writeJs(result))

    /** Counts the client's calls a resume that has started answers. */
    private def answered(
      suspension: Suspension,
      results: Map[InterruptId, ClientToolResult],
      others: Map[InterruptId, ujson.Value]
    ): Unit =
      count(AguiMetrics.ClientTools, "answered", results.size)
      count(AguiMetrics.ClientTools, "declined", suspension.clientCalls.count((id, _) => others.contains(id)))

    /**
     * Two llm4s runs in one AG-UI run: the thread resumed with `results` and `others`, which answer everything it waits
     * on, then `message` as its next turn. Both stream, the resumed run through the turn's mapper; `RUN_STARTED` names
     * the turn's. The turn starts only when the resumed run has ended its own: when it waits again, fails, is blocked or is
     * cancelled the request ends with that, and the client is told that its message was not taken.
     */
    private def answeredFirst(
      suspension: Suspension,
      results: Map[InterruptId, ClientToolResult],
      others: Map[InterruptId, ujson.Value],
      message: UserMessage
    ): Unit =
      val clients = AguiResumes.clientOwned(suspension, served.loop.isClientCall)
      mapper = newMapper(
        Some(config.runId),
        AguiResumes.answering(suspension),
        clients,
        AguiResumes.message(suspension)
      )
      if viewing then initial = openingState(mapper)
      messageLeft = true
      locked(mapLock) { leading = true }
      mapped(_ => Vector.empty)
      val first = awaited {
        agent
          .streamResume(threadId, answersOf(results, others), config.withRunId(RunId.random()), nested = false)(lead)
          .tap(_.foreach(_ => answered(suspension, results, others)))
      }
      locked(mapLock) { leading = false }
      first match
        case _ if gone => ()
        case Left(RecoveryTimedOut) =>
          refuse(AguiMapper.Codes.CancelTimeout, "the run did not end after it was cancelled")
        case Left(error: GraphError.ThreadBusy) => refuse(codeOf(error), messageOf(error))
        case Left(error)                        => endedFirst(Left(error), UsageSummary())
        // interrupted, though the run ended as its own outcome: the caller wants out, so the turn does not start
        case Right(result) if reinterrupt =>
          endedFirst(Left(GraphError.Cancelled(Some(threadId.value), None)), result.runUsage)
        case Right(result) =>
          result.status match
            case AgentStatus.Suspended(again) =>
              called(again, Set.empty)
              mapped(m => m.runOver(result.runUsage) ++ leftOut() ++ parked(m, again))
            case AgentStatus.Blocked(_, _) => endedFirst(Right(result), UsageSummary())
            case _ =>
              mapped(_.nextRun(result.runUsage))
              turn(message)

    /**
     * Ends the request on the first of its two runs, its message not taken: the state there first, as that run marks none
     * for the writer. `used` is the usage `result` does not have.
     */
    private def endedFirst(result: Result[AgentResult], used: UsageSummary): Unit = uninterrupted {
      val closing = latest()
      mapped { m =>
        val state = if viewing then closing.flatMap(shown(m, _)) else None
        m.runOver(used) ++ state.toVector.flatMap(m.stateEvents) ++ leftOut() ++ m.finished(result, closing)
      }
    }

    /**
     * The state at `closing`, of a run the writer was given no marks of. A turn that was retracted may leave one that
     * shows nothing: the client then goes back to the state before the turn, or to `{}`, as [[stateAt]] takes it.
     */
    private def shown(m: AguiMapper, closing: Checkpoint): Option[ujson.Value] =
      shown(m, closing, Map.empty, None).toOption.flatMap {
        case Shown.Nothing if m.standing.nonEmpty && closing.status == CheckpointStatus.Failed =>
          Some(beforeTurn(m, closing).getOrElse(ujson.Obj()))
        case state => valueOf(state)
      }

    /**
     * The listener of the first of two runs ([[answeredFirst]]): it maps, and does no I/O. Its state is not marked for
     * the writer, which reads it when the second starts. A subscription that ends early is not opened again: the closing
     * snapshot repairs what it missed. The run's `await` waits a while for a slow client; once that run is over it maps
     * nothing more: what it sent would open messages the mapper has closed.
     */
    private def lead(event: StreamEvent): Unit =
      probe.onListen(event)
      event match
        case StreamEvent.Disconnected(_, reason) if reason != DisconnectReason.Lagging => ()
        case _ =>
          locked(mapLock)(if leading then mapper.onEvent(event).foreach(enqueue(_, interruptible = true)))

    private def resumeWith(
      suspension: Suspension,
      answers: Map[InterruptId, ujson.Value],
      opening: Vector[AguiEvent] = Vector.empty
    )(onStarted: => Unit): Unit =
      follow(
        AguiResumes.answering(suspension),
        AguiResumes.clientOwned(suspension, served.loop.isClientCall),
        suspension.clientCalls.map(_._1).toSet,
        opening,
        AguiResumes.message(suspension)
      ) { listener =>
        agent.streamResume(threadId, answers, config, nested = false)(listener).tap(_.foreach(_ => onStarted))
      }

    /** Ends the request with `RUN_ERROR` `code`; one whose first run is over ([[answeredFirst]]) has started already. */
    private def refuse(code: String, message: String): Unit =
      if mapper.isStarted then mapped(m => m.runOver(UsageSummary()) ++ leftOut() ++ m.failed(message, code))
      else
        val m = refusal()
        send(m.started(None) ++ m.failed(message, code))

    /** What tells the client that the message of the second of two runs was not taken, once. */
    private def leftOut(): Vector[AguiEvent] =
      if messageLeft then
        messageLeft = false
        notTaken
      else Vector.empty

    private def resume(pending: Option[Suspension]): Unit =
      pending match
        case None => refuse(AguiMapper.Codes.InterruptNotPending, "the thread has no pending interrupt")
        case Some(suspension) =>
          AguiResumes.answers(suspension, input.resume) match
            case Left(r)        => refuse(r.code, r.message)
            case Right(answers) => resumeWith(suspension, answers)(())

    /**
     * Input with no `resume` on a suspended thread: nothing runs, and its interrupts are sent again (decision 4), and
     * the calls that wait on the client.
     */
    private def interruptsAgain(suspension: Suspension, opening: Vector[AguiEvent] = Vector.empty): Unit =
      val m = refusal()
      send(m.started(None) ++ opening ++ parked(m, suspension))

    /**
     * The ending of a suspended thread, on interrupts or on the client's own tools, that no run of this request was
     * followed on: its state read here. The
     * result built for it holds no messages, so when the latest checkpoint cannot be read the ending is an error, which
     * sends no `MESSAGES_SNAPSHOT`: an empty one would clear the client's list (as `AguiFollow` does).
     */
    private def parked(m: AguiMapper, suspension: Suspension): Vector[AguiEvent] =
      val closing = latest()
      def state   = if viewing then closing.flatMap(opened(m, _)) else None
      val result =
        closing.toRight(ProcessingError("interrupts", "the thread's latest checkpoint could not be read"))
      val ending = m.ending(result.map(_ => suspended(suspension)), closing, state.getOrElse(ujson.Obj()))
      // a success that names the client's calls has no STATE_SNAPSHOT of its own
      if ending.exists(_.isInstanceOf[AguiEvent.StateSnapshot]) then ending
      else state.fold(ending)(s => m.stateEvents(s) ++ ending)

    /** The thread's pending interrupts as a result, for an interrupt ending built again; no messages of its own. */
    private def suspended(suspension: Suspension): AgentResult =
      AgentResult(
        threadId,
        config.runId,
        agent.id,
        AgentStatus.Suspended(suspension),
        Vector.empty,
        UsageSummary(),
        UsageSummary()
      )

    private def turn(message: UserMessage): Unit =
      seed() match
        case Left(refused) => refused()
        case Right(history) =>
          recovered() match
            case Some(refusedOrAnswered) =>
              if messageLeft then mapped(_ => leftOut())
              refusedOrAnswered()
            case None =>
              def start(listener: StreamEvent => Unit): Result[AgentRun] =
                agent.stream(threadId, message, config, history, nested = false)(listener) match
                  case Left(_: GraphError.IncompleteRun) if options.onIncomplete == AguiIncomplete.Abandon =>
                    agent
                      .abandon(threadId, config = config.withRunId(RunId.random()))
                      .flatMap(_ => agent.stream(threadId, message, config, history, nested = false)(listener))
                  case other => other
              follow(Set.empty, Set.empty, Set.empty)(start)

    /**
     * Under [[AguiIncomplete.Abandon]]: a thread whose last run stopped with an answer its `afterAgent` hooks have not
     * passed (a client gone or a deadline while they ran) is recovered first, so the hooks run again and pass or block
     * it; abandoning would keep that answer as the turn's history. `RUN_STARTED` is written before the recovery, so a
     * slow hook leaves the client a frame. `None` to go on with the turn (also when a race left nothing to recover);
     * else what ends the request instead, the input's message not taken: the recovered run's interrupts (or, with
     * `strictInterrupts`, `llm4s:resume_required`), `RUN_FINISHED` `cancelled` when the recovery was cancelled, or a
     * refusal when it failed or the thread could not be read.
     */
    private def recovered(): Option[() => Unit] =
      if options.onIncomplete != AguiIncomplete.Abandon then None
      else
        read(agent.runtime.history(threadId, limit = 1, config = config)) match
          case Left(error) => Some(() => refuse(codeOf(error), messageOf(error)))
          case Right(found)
              if found.headOption.exists(c => c.status == CheckpointStatus.Running && AguiTurns.unpassed(c)) =>
            if !mapper.isStarted then mapper = newMapper(Some(config.runId))
            mapped(_ => Vector.empty)
            recover() match
              case _ if gone => Some(() => ())
              // interrupted, though the recovery ended as its own outcome (it began committing before the cancel):
              // the caller wants out, so the turn does not start on an interrupted thread
              case Right(_) if reinterrupt =>
                Some(() => mapped(_.finished(Left(GraphError.Cancelled(Some(threadId.value), None)), latest())))
              case Right(result) =>
                result.status match
                  case AgentStatus.Suspended(_) if options.strictInterrupts =>
                    Some(() =>
                      mapped(
                        _.failed(
                          WaitsOnInterrupts,
                          AguiMapper.Codes.ResumeRequired
                        )
                      )
                    )
                  case AgentStatus.Suspended(suspension) =>
                    Some(() => mapped(parked(_, suspension)))
                  case _ => None
              case Left(_: GraphError.NothingToRecover) => None
              case Left(error: GraphError.Cancelled)    => Some(() => mapped(_.finished(Left(error), latest())))
              case Left(error: GraphError.ThreadBusy)   => Some(() => mapped(_.failed(messageOf(error), codeOf(error))))
              case Left(RecoveryTimedOut) =>
                Some(() =>
                  mapped(_.failed("the run did not end after it was cancelled", AguiMapper.Codes.CancelTimeout))
                )
              case Left(error) =>
                logger.warn(
                  s"Recovering thread ${loggable(threadId.value)}, whose last answer has not passed the agent's checks, " +
                    s"failed (${error.getClass.getSimpleName}); the input is refused"
                )
                Some(() => mapped(_.failed(UnpassedRefusal, AguiMapper.Codes.IncompleteRun)))
          case Right(_) => None

    /**
     * The thread's recovery, run as the turn would be: cancelled when the client goes or the calling thread is
     * interrupted (then awaited within the drain timeout, or [[RecoveryTimedOut]]).
     */
    private def recover(): Result[AgentResult] =
      awaited(agent.startRecover(threadId, config.withRunId(RunId.random())))

    /** The result of a run before the turn's, with which the thread is ready for the turn. */
    private def awaited(started: => Result[AgentRun]): Result[AgentResult] =
      started.flatMap { run =>
        runRef.set(run)
        if cancelWanted then run.cancel()
        val awaited = run.await()
        val result =
          if awaited.isLeft && Thread.currentThread().isInterrupted then
            uninterrupted {
              reinterrupt = true
              if run.cancelAndAwaitEnd(options.drainTimeout) then run.awaitEnded() else Left(RecoveryTimedOut)
            }
          else if gone then uninterrupted(release(run)).pipe(_ => awaited)
          else
            // the run had ended, and `await` was waiting for a slow client: the caller wants out all the same
            if Thread.interrupted() then reinterrupt = true
            awaited
        runRef.set(null)
        result
      }

    /** The history a new thread is seeded with: the input's earlier messages with `seedHistory`, else none. */
    private def seed(): Either[() => Unit, Seq[Message]] =
      if !options.seedHistory then Right(Nil)
      else
        read(agent.runtime.history(threadId, limit = 1, config = config)) match
          case Left(error)                          => Left(() => refuse(codeOf(error), messageOf(error)))
          case Right(existing) if existing.nonEmpty => Right(Nil)
          case Right(_) if input.unseedable.exists(UnseedableRoles) =>
            val roles = input.unseedable.filter(UnseedableRoles).distinct.mkString(", ")
            Left(() => refuse(AguiMapper.Codes.UnsupportedRole, s"a thread is not seeded with $roles messages"))
          case Right(_) if input.unseedable.nonEmpty =>
            val roles = input.unseedable.distinct.mkString(", ")
            Left(() =>
              refuse(AguiMapper.Codes.UnsupportedContent, s"an earlier $roles message holds content llm4s does not")
            )
          case Right(_) => Right(input.seed)

    /**
     * Starts the run with this session's listener, follows it to its end and closes it. `waited` are the client's calls
     * that waited before it, and `opening` what is sent as soon as `RUN_STARTED` is.
     */
    private def follow(
      answering: Set[ToolCallId],
      clientOwned: Set[ToolCallId],
      waited: Set[InterruptId],
      opening: Vector[AguiEvent] = Vector.empty,
      resumed: Option[String] = None
    )(start: (StreamEvent => Unit) => Result[AgentRun]): Unit =
      // a recovery before the turn has written RUN_STARTED already, with this mapper
      if !mapper.isStarted then
        mapper = newMapper(Some(config.runId), answering, clientOwned, resumed)
        // the state before the turn, read here and never on the listener; a new thread has none
        if viewing then initial = openingState(mapper)
      // after a recovery RUN_STARTED is out already: the state it left goes now, as the turn's opening snapshot
      else if viewing then mapped(m => openingState(m).fold(Vector.empty[AguiEvent])(m.stateEvents))
      if opening.nonEmpty then mapped(_ => opening)
      start(listen) match
        case Left(error) => refuse(codeOf(error), messageOf(error))
        case Right(run) =>
          messageLeft = false
          runRef.set(run)
          if cancelWanted then run.cancel()
          val awaited = run.await()
          if gone || streamFailed then uninterrupted(release(run))
          else if awaited.isLeft && Thread.currentThread().isInterrupted then
            uninterrupted {
              if run.cancelAndAwaitEnd(options.drainTimeout) then close(run.awaitEnded())
              else
                stopFollowing()
                mapped(_.failed("the run did not end after it was cancelled", AguiMapper.Codes.CancelTimeout))
            }
          else
            awaited.toOption.map(_.status).foreach {
              case AgentStatus.Suspended(suspension) => called(suspension, waited)
              case _                                 => ()
            }
            uninterrupted(close(awaited))

    /** Counts the client's calls a run ended waiting on that did not wait already: each is sent the first time. */
    private def called(suspension: Suspension, waited: Set[InterruptId]): Unit =
      count(AguiMetrics.ClientTools, "called", suspension.clientCalls.count((id, _) => !waited(id)))

    /** After a client gone or a listener failure: the run cancelled and awaited, so the thread is free. */
    private def release(run: AgentRun): Unit =
      stopFollowing()
      if run.cancelAndAwaitEnd(options.drainTimeout) then
        val _ = run.awaitEnded()

    /**
     * The closing: with a state view, the checkpoint the run ended on is marked for the writer first, so its state
     * events precede the closing snapshot and terminal event even when following stopped before its record arrived.
     */
    private def close(result: Result[AgentResult]): Unit =
      awaitTerminal()
      stopFollowing()
      val closing = latest()
      locked(mapLock) {
        val m = mapper
        send(if m.isStarted then Vector.empty else m.started(initial))
        if viewing && !m.isEnded then
          closing.foreach(c => outbound.put(Item.State(c.id, Some(c)), 0, interruptible = false))
        m.ending(result, closing, ujson.Obj()).foreach {
          // not the state now: marks still queued ahead of it would be newer than what it carried
          case AguiEvent.StateSnapshot(_) => outbound.put(Item.Standing, 0, interruptible = false)
          case event                      => enqueue(event, interruptible = false)
        }
      }

    /**
     * Remembers the thread's latest checkpoint as the one the request opens on, and gives its state. Not remembered when
     * its state could not be read: the writer then looks past it.
     */
    private def openingState(m: AguiMapper): Option[ujson.Value] =
      latest().flatMap { checkpoint =>
        shown(m, checkpoint, Map.empty, None).toOption.flatMap { state =>
          opening = Some(checkpoint.id -> state)
          valueOf(state)
        }
      }

    /** The state of a thread at rest at `checkpoint`, read on the calling thread; `None` too when a read failed. */
    private def opened(m: AguiMapper, checkpoint: Checkpoint): Option[ujson.Value] =
      shown(m, checkpoint, Map.empty, None).toOption.flatMap(valueOf)

    private def valueOf(state: Shown): Option[ujson.Value] = state match
      case Shown.Value(value)            => Some(value)
      case Shown.Settled | Shown.Nothing => None

    /**
     * The state at `checkpoint`: the view of the newest checkpoint, from it back through the thread's history, that the
     * view shows. So it depends on the thread alone, not on which checkpoints were read before: the writer skips those a
     * newer mark replaced, and a subscription that stopped following marks none.
     *
     * It goes back through the checkpoints of `run` and, from any, to the start of a turn that has not ended
     * ([[AguiTurns.open]]); so a view that shows nothing never reads a thread's earlier turns. It ends early at a
     * checkpoint of `known`, whose state is known. The history and not the parent's id, because a hook that refuses an
     * answer retracts its turn, deleting the turn's checkpoints: the closing's parent is gone, and what comes before it
     * is the turn before. A known one may be among those deleted, so a closing that failed is not matched by its parent's
     * id alone.
     *
     * `Left` when a read failed, twice.
     */
    @tailrec
    private def shown(
      m: AguiMapper,
      checkpoint: Checkpoint,
      known: Map[String, Shown],
      run: Option[String]
    ): Result[Shown] =
      def parent = checkpoint.parent.filter(_ => checkpoint.status != CheckpointStatus.Failed)
      def goesOn = checkpoint.parent.nonEmpty && (run.contains(checkpoint.runId) || AguiTurns.open(checkpoint))
      m.viewOf(checkpoint) match
        case Some(value) => Right(Shown.Value(value))
        case None =>
          known.get(checkpoint.id).orElse(parent.flatMap(known.get)) match
            case Some(state)     => Right(state)
            case None if !goesOn => Right(Shown.Nothing)
            case None =>
              before(checkpoint) match
                case Left(error) => Left(error)
                case Right(None) => Right(Shown.Nothing)
                case Right(Some(c)) =>
                  known.get(c.id) match
                    case Some(state) => Right(state)
                    case None        => shown(m, c, known, run)

    /**
     * The state events of `checkpoint`, on the writer. A closing that failed is the only one a retracted turn leaves: no
     * state there, once the run has sent one, means what was sent is gone with the turn (else the walk meets it,
     * settled), so the client goes back to the newest state before the turn, or to `{}` when none can be found. Without a
     * retraction no state means only that none can be found (a prune), and what was sent stands.
     */
    private def stateAt(checkpoint: Checkpoint, settled: Option[String]): Result[Vector[AguiEvent]] =
      val m     = mapper
      val known = opening.toMap ++ settled.map(_ -> Shown.Settled)
      shown(m, checkpoint, known, Some(config.runId.value)).map {
        case Shown.Value(value) => m.stateEvents(value)
        case Shown.Nothing if m.standing.nonEmpty && checkpoint.status == CheckpointStatus.Failed =>
          m.stateEvents(beforeTurn(m, checkpoint).getOrElse(ujson.Obj()))
        case Shown.Settled | Shown.Nothing => Vector.empty
      }

    /**
     * The newest state before the turn `closing` ended: of the last turn that was not itself retracted, read in the
     * history, since the checkpoint the request opened on is gone with the turn when the request resumed it.
     */
    @tailrec
    private def beforeTurn(m: AguiMapper, closing: Checkpoint): Option[ujson.Value] =
      before(closing).toOption.flatten match
        case None                                                                  => None
        case Some(c) if c.status == CheckpointStatus.Failed && m.viewOf(c).isEmpty => beforeTurn(m, c)
        case Some(c) => shown(m, c, Map.empty, Some(c.runId)).toOption.flatMap(valueOf)

    /**
     * Waits, within the drain timeout, for a resubscription to deliver the run's terminal durable event. An interrupt
     * ends the wait as the timeout would; the flag is set again when [[run]] returns.
     */
    private def awaitTerminal(): Unit = locked(stateLock) {
      val deadline = System.nanoTime() + options.drainTimeout.toNanos
      var waiting  = true
      while waiting && following && !terminalSeen && !gone && deadline - System.nanoTime() > 0 do
        if CancelledError.catchInterrupt(changed.awaitNanos(deadline - System.nanoTime())).isLeft then
          reinterrupt = true
          waiting = false
    }

    private def stopFollowing(): Unit =
      val sub = locked(stateLock) {
        closing = true
        following = false
        val s = active
        active = None
        s
      }
      sub.foreach(_.cancel())

    /** The listener of the run's subscription and of every resubscription: it maps, and does no I/O. */
    private def listen(event: StreamEvent): Unit =
      probe.onListen(event)
      if !locked(stateLock)(closing) then
        locked(mapLock) {
          val m   = mapper
          val out = (if m.isStarted then Vector.empty else m.started(initial)) ++ m.onEvent(event)
          val again = locked(stateLock) {
            event match
              case StreamEvent.Durable(record) if terminal(record, config.runId) => terminalSeen = true
              case StreamEvent.Disconnected(_, DisconnectReason.ListenerFailed(_)) =>
                streamFailed = true
                following = false
              case StreamEvent.Disconnected(_, reason) =>
                following = false
                active = None
                if reason == DisconnectReason.Lagging && !m.isEnded && resubscribes < options.maxResubscribes then
                  resubscribes += 1
                  following = true
              case _ => ()
            changed.signalAll()
            following && (event match
              case StreamEvent.Disconnected(_, DisconnectReason.Lagging) => true
              case _                                                     => false
            )
          }
          if streamFailed then cancelRun()
          out.foreach(enqueue(_, interruptible = true))
          // a checkpoint the run committed: its state is the writer's to read (decision 2, "Buffers"). A commit names
          // the checkpoint it wrote; other records name the one their task ran in
          event match
            case StreamEvent.Durable(record) if viewing && !m.isEnded =>
              val commit = record.event match
                case RunEvent.CheckpointCommitted(_) => true
                case _                               => terminal(record, config.runId)
              if commit then
                record.checkpointId.foreach(id => outbound.put(Item.State(id, None), 0, interruptible = true))
            case _ => ()
          event match
            case StreamEvent.Disconnected(lastSeq, _) if again =>
              outbound.put(Item.Resubscribe(lastSeq), 0, interruptible = true)
            case _ => ()
        }

    /**
     * The writer: emits each frame in order, resubscribes when asked; stops at `Done`. A throw from `emit` - any
     * throw, fatal ones and an `InterruptedException` included - means the client went away: the buffer is closed, so
     * no listener waits on it, and the run is cancelled. A failed resubscription only stops following ([[resubscribe]]).
     * Anything else that escapes is handled as a client gone too, so no listener is left waiting. A fatal error is kept
     * for [[run]] to rethrow; an interrupt stays on the writer.
     */
    private def write(): Unit =
      try
        var going = true
        // the newest checkpoint whose state was settled: the client holds it, or the newest one before it that shows
        var settled = Option.empty[String]
        while going do
          val batch = outbound.takeAll()
          // one checkpoint read per batch: the newest marked, at its mark, which follows every frame before it; more
          // only when that one shows nothing
          val marks = batch.collect { case (Item.State(id, _), _) => id }
          if marks.nonEmpty then probe.onBatch(marks)
          val newest = batch.lastIndexWhere(_._1.isInstanceOf[Item.State])
          var i      = 0
          while going && i < batch.length do
            val (item, size) = batch(i)
            item match
              case Item.Done                  => going = false
              case Item.Frame(event)          => going = emitted(event)
              case Item.Resubscribe(afterSeq) => resubscribe(afterSeq)
              case Item.Standing => going = emitted(AguiEvent.StateSnapshot(mapper.standing.getOrElse(ujson.Obj())))
              case Item.State(id, held) if i == newest && !settled.contains(id) =>
                // left unsettled when a read failed, so a later mark finds its state
                stored(id).orElse(held).flatMap(c => stateAt(c, settled).toOption).foreach { events =>
                  settled = Some(id)
                  var j = 0
                  while going && j < events.length do
                    going = emitted(events(j))
                    j += 1
                }
              case Item.State(_, _) => ()
            outbound.release(size)
            i += 1
      catch case e: Throwable => clientGone(e)

    /** `event` written to the client; `false`, the client gone, when `emit` throws anything. */
    private def emitted(event: AguiEvent): Boolean =
      try
        emit(event)
        true
      catch
        case e: Throwable =>
          clientGone(e)
          false

    /** Checkpoint `id`, for its state; `None` when it cannot be read. */
    private def stored(id: String): Option[Checkpoint] =
      stateRead(s"checkpoint $id") {
        probe.onStateRead(id)
        agent.runtime.checkpoint(threadId, id, config)
      }.toOption

    /** The checkpoint before `checkpoint` in the thread's history, for its state; `None` for the first. */
    private def before(checkpoint: Checkpoint): Result[Option[Checkpoint]] =
      stateRead(s"the checkpoint before ${checkpoint.id}") {
        agent.runtime.history(threadId, before = Some(checkpoint.id), limit = 1, config = config).map(_.headOption)
      }.tap(_.toOption.flatten.foreach(c => probe.onStateRead(c.id)))

    /**
     * A read for the state view, tried again once when it fails or throws: the closing's is the last that can find the
     * run's state. A second failure is logged and the client keeps the last state sent; the run goes on. A checkpoint
     * not in the history is not tried again: a retracted turn's marks name ones that are gone.
     */
    private def stateRead[A](what: String)(body: => Result[A]): Result[A] =
      def once = Try(read(body)).fold(
        { e =>
          logger.warn(s"Reading $what for the state view threw ${e.getClass.getSimpleName}")
          Left(ValidationError("state", e.getClass.getSimpleName))
        },
        identity
      )
      once.left
        .flatMap {
          case gone: GraphError.CheckpointNotFound => Left(gone)
          case _                                   => once
        }
        .tap(_.left.foreach { error =>
          logger.warn(s"Reading $what for the state view failed: ${error.getClass.getSimpleName}")
        })

    private def clientGone(e: Throwable): Unit =
      logger.info(
        s"An AG-UI client went away on thread ${loggable(threadId.value)} (${e.getClass.getSimpleName}); the run is cancelled"
      )
      gone = true
      outbound.close()
      locked(stateLock)(changed.signalAll())
      cancelRun()
      e match
        case _: InterruptedException => Thread.currentThread().interrupt()
        case NonFatal(_)             => ()
        case fatal                   => writerFatal.compareAndSet(null, fatal): Unit

    /**
     * Resubscribes after a lag. A refusal or a (non-fatal) throw - a store read failing, say - only stops following:
     * the run goes on, and the closing writes its terminal event from `await`.
     */
    private def resubscribe(afterSeq: Long): Unit =
      Try {
        probe.beforeResubscribe()
        agent.runtime.subscribe(threadId, afterSeq, Agent.StreamCapacity, config, nested = false)(listen)
      }.toEither.left.map(e => ValidationError("resubscribe", e.getClass.getSimpleName)).flatten match
        case Right(sub) =>
          val late = locked(stateLock) {
            if closing then true
            else
              active = Some(sub)
              false
          }
          if late then sub.cancel() else probe.onResubscribed()
        case Left(error) =>
          logger.warn(s"Resubscribing to thread ${loggable(threadId.value)} failed: ${error.getClass.getSimpleName}")
          locked(stateLock) {
            following = false
            changed.signalAll()
          }

    private def cancelRun(): Unit =
      cancelWanted = true
      Option(runRef.get).foreach(_.cancel())

    /** Maps with the run's mapper under the map lock, after `RUN_STARTED` if the listener never wrote it. */
    private def mapped(f: AguiMapper => Vector[AguiEvent]): Unit = locked(mapLock) {
      val m = mapper
      send((if m.isStarted then Vector.empty else m.started(initial)) ++ f(m))
    }

    private def send(events: Vector[AguiEvent]): Unit = events.foreach(enqueue(_, interruptible = false))

    /** Appends one event for the writer; the terminal one is counted in the metrics, once. */
    private def enqueue(event: AguiEvent, interruptible: Boolean): Unit =
      val terminal = event match
        // a client gone first is counted as `client_gone` when the request ends
        case _ if gone => false
        case AguiEvent.RunFinished(_, _, _, outcome, _) if terminalSent.compareAndSet(false, true) =>
          count(AguiMetrics.Runs, outcome.toJson("type").str)
          true
        case AguiEvent.RunError(_, code) if terminalSent.compareAndSet(false, true) =>
          count(AguiMetrics.Runs, "error")
          count(AguiMetrics.Errors, code.getOrElse(AguiMapper.Codes.Failed))
          true
        case _ => false
      outbound.put(Item.Frame(event), size(event), interruptible)
      if terminal then probe.onTerminalQueued()

    private def count(metric: org.llm4s.metrics.Metric.Counter, label: String, times: Int = 1): Unit =
      if times > 0 then options.metrics.foreach(_.increment(metric, Seq(agent.id.value, label), times.toDouble))

    private def size(event: AguiEvent): Int = ujson.write(event.toJson).length

    private def read[A](r: => Result[A]): Result[A] =
      probe.onRead()
      r

    /** The thread's latest checkpoint, for the closing `MESSAGES_SNAPSHOT`; `None` when it cannot be read. */
    private def latest(): Option[Checkpoint] =
      read(agent.runtime.history(threadId, limit = 1, config = config)).toOption.flatMap(_.headOption)

    private def codeOf(error: LLMError): String = error match
      case _: GraphError.IncompleteRun => AguiMapper.Codes.IncompleteRun
      case _: GraphError.ThreadBusy    => AguiMapper.Codes.ThreadBusy
      case _                           => AguiMapper.Codes.Failed

    private def messageOf(error: LLMError): String = error match
      case _: GraphError.IncompleteRun => "the thread's last run is incomplete"
      case _: GraphError.ThreadBusy    => "a run holds the thread; try again later"
      case e                           => if options.exposeErrors then e.message else AguiMapper.FailedMessage
