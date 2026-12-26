package org.llm4s.agent.agui

import org.llm4s.agent.{ AgentResult, AgentStatus }
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.{ Checkpoint, DisconnectReason, EventRecord, RunEvent, RunId, StreamEvent, ThreadId }
import org.llm4s.agent.graph.GraphError
import org.llm4s.agent.graph.toolloop.ToolLoop
import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.model.{ ToolCallId, UsageSummary }
import org.llm4s.types.Result

import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

/**
 * The mapping of one llm4s run to AG-UI events (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * decisions 2, 3, 4 and 6). A per-run state machine: the open text or reasoning message, the text message of the
 * current model call, the attempts seen per task and the tool calls started. Pure: each call takes a value and
 * answers the events to write, with no I/O. Not thread-safe: one run, one caller at a time, except [[stateDelta]],
 * which may be called from another thread (a writer's) beside the others: it touches only the state last sent.
 *
 *  - [[started]] opens the run: `RUN_STARTED`, then a `STATE_SNAPSHOT` when a state is given.
 *  - [[onEvent]] maps each `StreamEvent` of the run's subscription. Live events give the content events (text,
 *    reasoning, tool calls and results); durable events give structure only (`CUSTOM`, and `RAW` with
 *    [[AguiOptions.raw]]). Before any event of another kind, an open text or reasoning message is closed, so every
 *    message is Start, Content, End with nothing in between.
 *  - [[stateDelta]] answers the state events of a checkpoint the run committed, through [[AguiOptions.stateView]]
 *    (decision 5): the caller reads the checkpoint, so the mapper still does no I/O.
 *  - A call that a client tool takes (RFC 0017) is never mapped from its live events, since middleware may still hold,
 *    change or refuse it: [[finished]] sends it, from what the suspension stored, once it waits on the client.
 *  - [[finished]] closes it from the run's result: the closing `MESSAGES_SNAPSHOT`, and for an interrupt a
 *    `STATE_SNAPSHOT` before it, then the terminal `RUN_FINISHED` or `RUN_ERROR`.
 *
 * Call order: [[started]] once, then [[onEvent]] for each subscription event, then [[finished]] once. Before
 * [[started]], [[onEvent]] and [[finished]] answer no events, so nothing can precede `RUN_STARTED`; a second
 * [[started]] answers none either. Nothing is written after a `RUN_ERROR` or after [[finished]]: later calls answer no
 * events.
 *
 * Ids (decision 3): a text message is `<llm4s run>.<task>.<attempt>`, its reasoning the same with `r` appended, and a
 * tool result `<llm4s run>.<tool call>.result`. A call's id is the model's, but a client tool's has one of its own, the
 * same in the events, the snapshots and `pendingToolCallIds`: the model's may repeat, and a late result would then answer
 * another call. A model call whose text is interrupted by reasoning or a tool call
 * continues in a new message, `.<n>` appended for the n-th. `MESSAGES_SNAPSHOT` ids are `<thread>.<index>` over the
 * thread's message list.
 *
 * @param threadId the run's thread
 * @param runId the client's label for the run, echoed in `RUN_STARTED` and `RUN_FINISHED`; never an llm4s `RunId`
 * @param llm4sRunId the llm4s run, sent as `metadata.llm4s.runId` on `RUN_STARTED`; `None` when no run starts
 * @param options what else to send
 * @param answering the tool calls whose interrupts this run resumes: their `TOOL_CALL_START` was sent by the run that
 *   suspended, so here a `ToolCallStarted` for one gives nothing and its result only `TOOL_CALL_RESULT`
 */
@Experimental
final class AguiMapper private[agui] (
  threadId: ThreadId,
  runId: String,
  llm4sRunId: Option[RunId],
  options: AguiOptions,
  answering: Set[ToolCallId],
  /** Whether a call to a tool of this name is one a client tool takes. */
  isClientCall: String => Boolean,
  /** The client tools' calls this run resumes: neither their start nor their result is sent. */
  clientOwned: Set[ToolCallId],
  /** The id of the stored message whose calls this run resumes. */
  resumed: Option[String] = None
):
  import AguiMapper.*

  /**
   * A mapper that knows no client tools (RFC 0017): it maps a call to one like any other, from its live events, also
   * while an approval holds it. So it is not for an agent offering client tools (`Agent.withClientTools`), whose runs
   * [[AguiRun]] maps.
   */
  def this(
    threadId: ThreadId,
    runId: String,
    llm4sRunId: Option[RunId],
    options: AguiOptions,
    answering: Set[ToolCallId]
  ) = this(threadId, runId, llm4sRunId, options, answering, _ => false, Set.empty)

  // a client tool's call was not sent by the run that held it, so its id is not one whose start the client has
  private val answeringIds: Set[String] = (answering -- clientOwned).map(_.asString)
  private var clientIds: Set[String]    = clientOwned.map(_.asString)
  // no agent offers a tool of this name, so it is a client call exactly when the agent can have any
  private val offersClientTools: Boolean = isClientCall(UnknownTool)
  // results whose call was never seen, in order: a client tool's call with invalid arguments is refused before it starts.
  // Kept until the durable record names the tool
  private var unnamed: Vector[(String, String, String, Boolean)] = Vector.empty
  // the calls that record has named: an id is unique within one message only, so a later result for one of them, with no
  // start since, is another call's
  private var done: Set[String] = Set.empty

  // the id of the stored message that made the calls now run
  private var calledIn: Option[String] = resumed

  private var open: Option[Open]         = None
  private var parentText: Option[String] = None
  // the llm4s run whose attempts of a task are kept below
  private var taskRuns: Map[String, String]                    = Map.empty
  private var attempts: Map[String, Int]                       = Map.empty
  private var textSegments: Map[(String, Int), Vector[String]] = Map.empty
  private var reasoningSegments: Map[(String, Int), Int]       = Map.empty
  private var toolCalls: Set[String]                           = Set.empty
  private var announced: Set[String]                           = Set.empty
  private var results: Map[String, Int]                        = Map.empty
  @volatile private var begun: Boolean                         = false
  private val lastState                                        = new AtomicReference[Option[ujson.Value]](None)
  private[agui] val viewing                                    = !(options.stateView eq AguiStateView.none)
  private var ended: Boolean                                   = false
  // of the llm4s runs of this AG-UI run before the one that ends it
  private var spent: UsageSummary = UsageSummary()

  /**
   * `RUN_STARTED`, then `STATE_SNAPSHOT` of `state` when one is given, which later [[stateDelta]]s patch; nothing when
   * called again.
   */
  def started(state: Option[ujson.Value]): Vector[AguiEvent] =
    if ended || begun then Vector.empty
    else
      begun = true
      lastState.set(state.map(ujson.copy))
      Vector(AguiEvent.RunStarted(threadId.value, runId, llm4sRunId.map(_.value))) ++
        state.map(AguiEvent.StateSnapshot(_)).toVector

  /** The events for one event of the run's subscription. */
  def onEvent(event: StreamEvent): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      event match
        case StreamEvent.Live(live) =>
          event match
            case AgentEvents.ModelCallStarted(call) =>
              calledIn = Some(ToolLoop.assistantMessageId(live.taskId))
              runSeen(live.runId, live.taskId) ++ modelCallStarted(live.taskId, call.attempt)
            case AgentEvents.TextDelta(delta) =>
              runSeen(live.runId, live.taskId) ++ attemptSeen(live.taskId, delta.attempt) ++
                text(live.runId, live.taskId, delta.attempt, delta.text)
            case AgentEvents.ThinkingDelta(delta) =>
              runSeen(live.runId, live.taskId) ++ attemptSeen(live.taskId, delta.attempt) ++
                reasoning(live.runId, live.taskId, delta.attempt, delta.text)
            case AgentEvents.ToolCallStarted(call) =>
              toolCallStarted(call.toolCallId.asString, call.tool, call.arguments)
            case AgentEvents.ToolCallResult(result) =>
              toolCallResult(live.runId, result.toolCallId.asString, result.content, result.isError)
            case _ => close() :+ AguiEvent.Custom(live.name, ujson.copy(live.payload))
        case StreamEvent.Durable(record) => durable(record)
        case StreamEvent.LiveGap(dropped) =>
          parentText = None
          close() :+ AguiEvent.Custom(LiveGap, ujson.Obj("dropped" -> dropped, "lagging" -> false))
        case StreamEvent.Nested(_, _) => Vector.empty
        case StreamEvent.Disconnected(_, DisconnectReason.Lagging) =>
          parentText = None
          close() :+ AguiEvent.Custom(LiveGap, ujson.Obj("dropped" -> ujson.Null, "lagging" -> true))
        case StreamEvent.Disconnected(_, DisconnectReason.ListenerFailed(_)) =>
          val out = close() :+ AguiEvent.RunError("the event stream failed", Some(Codes.StreamFailed))
          ended = true
          out
        case StreamEvent.Disconnected(_, _) => Vector.empty

  /**
   * The state events of `checkpoint`, one the run committed (decision 5): nothing without a state view, or when the
   * view shows nothing or what was last sent; else `STATE_SNAPSHOT` when nothing was sent yet, or when the patch
   * would be longer than the value; else `STATE_DELTA`, the [[JsonPatch]] from the state last sent. A view that
   * returns `Left` or throws is logged by class and gives nothing, the last state standing.
   *
   * The writer's, once per batch (decision 2, "Buffers"): it may run on another thread than [[onEvent]], and it still
   * answers after [[finished]], for a checkpoint committed before the run ended, whose events the caller writes before
   * the terminal ones. Nothing before [[started]].
   */
  def stateDelta(checkpoint: Checkpoint): Vector[AguiEvent] =
    if !viewing || !begun then Vector.empty
    else viewOf(checkpoint).fold(Vector.empty[AguiEvent])(stateEvents)

  /**
   * [[stateDelta]] of a checkpoint whose own event has long been answered, as it could not be read then: a message may
   * have been opened since, and is closed first. For the caller of [[onEvent]] only.
   */
  private[agui] def lateState(checkpoint: Checkpoint): Vector[AguiEvent] =
    val events = stateDelta(checkpoint)
    if events.isEmpty then Vector.empty else close() ++ events

  /** [[stateDelta]] for a state the caller has viewed already: what takes the client from the state last sent to it. */
  private[agui] def stateEvents(value: ujson.Value): Vector[AguiEvent] =
    if !viewing || !begun then Vector.empty
    else
      lastState.getAndSet(Some(value)) match
        case None => Vector(AguiEvent.StateSnapshot(value))
        case Some(before) =>
          val patch = JsonPatch.diff(before, value)
          if patch.isEmpty then Vector.empty
          else if ujson.write(ujson.Arr.from(patch)).length > ujson.write(value).length then
            Vector(AguiEvent.StateSnapshot(value))
          else Vector(AguiEvent.StateDelta(patch))

  /** The state last sent, `None` before any: what the client holds once every event answered so far is written. */
  private[agui] def standing: Option[ujson.Value] = lastState.get.map(ujson.copy)

  /**
   * The view of `checkpoint`; `None` when it shows nothing, returns `Left` or throws (logged by class only), and,
   * without calling the view, when the checkpoint holds an answer its `afterAgent` hooks have not passed
   * ([[AguiTurns]]): the client keeps the last state sent. `AguiRun` goes back through the history then, so which
   * state that is does not depend on how many checkpoints the writer skipped.
   *
   * It touches no mapper state, so `AguiRun` may call it on the calling thread (for the state a request opens with) as
   * well as on the writer.
   */
  private[agui] def viewOf(checkpoint: Checkpoint): Option[ujson.Value] =
    if AguiTurns.unpassed(checkpoint) then None
    else viewed(checkpoint)

  private def viewed(checkpoint: Checkpoint): Option[ujson.Value] =
    Try(options.stateView.view(checkpoint)).toEither.left.map(_.getClass.getSimpleName) match
      case Right(Right(value)) => value.map(ujson.copy)
      case Right(Left(error)) =>
        logger.warn(
          s"The state view refused checkpoint ${checkpoint.id} (${error.getClass.getSimpleName}); no state sent"
        )
        None
      case Left(thrown) =>
        logger.warn(s"The state view threw on checkpoint ${checkpoint.id} ($thrown); no state sent")
        None

  /**
   * The closing events, from the run's result: `MESSAGES_SNAPSHOT` of the thread's messages (read from `closing`, the
   * run's closing checkpoint, when given; else from the result's messages; left out when neither can be read), then
   * the terminal event. An interrupt ending is `STATE_SNAPSHOT` (`{}`), `MESSAGES_SNAPSHOT`, `RUN_FINISHED` with the
   * interrupt outcome; with a state view that snapshot is the view of `closing`, or the state last sent when it cannot
   * be read or viewed, or `{}`. Decision 6 gives the terminal event for each result. A completed turn's `result` is
   * its answer as a JSON string: the mapper does not know whether the agent has a response format, so the typed
   * output's JSON that decision 6 names is left to the caller that does (`AguiRun`, slice U2).
   *
   * Calls that wait on the client (`Suspension.clientCalls`) are sent first, `TOOL_CALL_START`, `_ARGS` and `_END` each;
   * with no interrupt beside them the run then ends `success`, naming them ([[AguiOutcome.ClientTools]]). The snapshot
   * lists a client tool's call only when it is one of those or has its result there, so a client that runs the calls it
   * finds in a snapshot runs none that is held, refused or answered.
   */
  def finished(result: Result[AgentResult], closing: Option[Checkpoint]): Vector[AguiEvent] =
    ending(
      result,
      closing,
      if viewing then closing.flatMap(viewOf).orElse(standing).getOrElse(ujson.Obj()) else ujson.Obj()
    )

  /**
   * [[finished]], with the state an interrupt ending's `STATE_SNAPSHOT` carries given by the caller; it is the only
   * state event answered, and `state` is evaluated only for that ending.
   */
  private[agui] def ending(
    result: Result[AgentResult],
    closing: Option[Checkpoint],
    state: => ujson.Value
  ): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      val closed = close()
      // the result's messages, when the closing checkpoint cannot be read: a trailing answer only when the turn passed
      val fallback = result.toOption.map { r =>
        r.status match
          case status if AguiTurns.passed(status) => r.messages
          case _                                  => AguiTurns.withoutAnswer(r.messages.toVector)
      }
      val held = AguiMessages.held(threadId, closing, fallback, isClientCall)
      val waiting = result.toOption.map(_.status) match
        case Some(AgentStatus.Suspended(suspension)) =>
          AguiMessages
            .inOrder(suspension.clientCalls.map(_._2), held)
            .map(r => AguiMessages.waitingId(threadId, r, isClientCall) -> r.call)
        case _ => Vector.empty
      val waitingIds = waiting.map(_._1)
      val messages =
        held.toVector.map(ms => AguiEvent.MessagesSnapshot(AguiMessages.of(threadId, ms, waitingIds.toSet)))
      val usage = AguiUsage.of(result.fold(_ => spent, r => spent.merge(r.runUsage)))
      def finishedWith(result: Option[ujson.Value], outcome: AguiOutcome) =
        messages :+ AguiEvent.RunFinished(threadId.value, runId, result, outcome, usage)
      def failedWith(message: String, code: String) = messages :+ AguiEvent.RunError(message, Some(code))
      val terminal = result match
        case Right(r) =>
          r.status match
            case AgentStatus.Completed(answer) => finishedWith(Some(ujson.Str(answer)), AguiOutcome.Success)
            case AgentStatus.Truncated(partial) =>
              finishedWith(
                Some(ujson.Obj("status" -> "truncated", "partialAnswer" -> partial)),
                AguiOutcome.Success
              )
            case AgentStatus.StepLimitReached =>
              finishedWith(Some(ujson.Obj("status" -> "step_limit_reached")), AguiOutcome.Success)
            case AgentStatus.TokenLimitReached =>
              finishedWith(Some(ujson.Obj("status" -> "token_limit_reached")), AguiOutcome.Success)
            case AgentStatus.Blocked(guardrail, _) =>
              failedWith(s"the turn was blocked by guardrail '$guardrail'", Codes.Blocked)
            case AgentStatus.Suspended(suspension) =>
              val interrupts = AguiInterrupts.of(suspension, isClientCall)
              // a mapper that knows no client tools has sent them live already
              val calls = waiting
                .filter((id, c) => isClientCall(c.name) || !toolCalls.contains(id))
                .flatMap((id, c) => callEvents(id, c.name, parentText, c.arguments))
              if interrupts.isEmpty && waiting.isEmpty then failedWith(FailedMessage, Codes.Failed)
              else if interrupts.isEmpty then
                calls ++ finishedWith(None, AguiOutcome.ClientTools(waitingIds, Vector.empty))
              else
                val outcome =
                  if waiting.isEmpty then AguiOutcome.Interrupt(interrupts)
                  else AguiOutcome.ClientTools(waitingIds, interrupts)
                calls ++ (AguiEvent.StateSnapshot(state) +: finishedWith(None, outcome))
        case Left(_: GraphError.Cancelled)        => finishedWith(None, AguiOutcome.Cancelled)
        case Left(_: GraphError.DeadlineExceeded) => failedWith("the run timed out", Codes.TimedOut)
        case Left(error) =>
          failedWith(if options.exposeErrors then error.message else FailedMessage, Codes.Failed)
      ended = true
      closed ++ terminal

  /**
   * Ends the run with `RUN_ERROR` `code`, for a refusal or failure the run's result does not give: the open message
   * is closed first. Nothing before [[started]] or after the terminal event, as for [[finished]].
   */
  private[agui] def failed(message: String, code: String): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      ended = true
      close() :+ AguiEvent.RunError(message, Some(code))

  /**
   * Ends a run that completed but whose closing checkpoint can no longer be read (pruned): `RUN_FINISHED` `success`
   * with no `result`, since the answer cannot be read, and no `MESSAGES_SNAPSHOT`, since an empty one would clear the
   * client's list. Nothing before [[started]] or after the terminal event, as for [[finished]].
   */
  private[agui] def completedUnread(): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      ended = true
      close() :+ AguiEvent.RunFinished(threadId.value, runId, None, AguiOutcome.Success, Vector.empty)

  /**
   * Goes on with another llm4s run of the same AG-UI run: the open message is closed, and what is kept by task is
   * forgotten, since the next run's tasks are its own.
   */
  private[agui] def nextRun(used: UsageSummary = UsageSummary()): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      val closed = runOver(used)
      parentText = None
      taskRuns = Map.empty
      attempts = Map.empty
      textSegments = Map.empty
      reasoningSegments = Map.empty
      unnamed = Vector.empty
      closed

  /** Closes the open message of an llm4s run that is over, `used` its usage: the terminal event gives all runs' together. */
  private[agui] def runOver(used: UsageSummary): Vector[AguiEvent] =
    if ended || !begun then Vector.empty
    else
      spent = spent.merge(used)
      close()

  /** Whether the run's terminal event has been answered: a `RUN_ERROR`, or [[finished]]'s. */
  private[agui] def isEnded: Boolean = ended

  /** Whether [[started]] has answered `RUN_STARTED`. */
  private[agui] def isStarted: Boolean = begun

  private def modelCallStarted(taskId: String, attempt: Int): Vector[AguiEvent] =
    parentText = None
    val previous = attempts.get(taskId)
    attempts = attempts.updated(taskId, previous.fold(attempt)(math.max(_, attempt)))
    previous match
      case Some(p) if attempt > p => discarded(taskId, _ < attempt)
      case _                      => Vector.empty

  /** Says, once for each, that the text messages of those attempts of the task are void. */
  private def discarded(taskId: String, which: Int => Boolean): Vector[AguiEvent] =
    val ids = textSegments
      .collect { case ((t, a), segments) if t == taskId && which(a) => segments }
      .flatten
      .toVector
      .filterNot(announced)
      .sorted
    announced ++= ids
    if ids.isEmpty then Vector.empty
    else close() ++ ids.map(id => AguiEvent.Custom(AttemptDiscarded, ujson.Obj("messageId" -> id)))

  /**
   * `run` is at the task. When another run was before it, a queued run is being done again (its worker died, say) from
   * its last checkpoint, and with it the task, which that run did not commit: what it wrote for the task is void, and
   * the attempts are counted from the start.
   */
  private def runSeen(run: String, taskId: String): Vector[AguiEvent] =
    val before = taskRuns.get(taskId)
    taskRuns = taskRuns.updated(taskId, run)
    if before.forall(_ == run) then Vector.empty
    else
      // closed also when it is reasoning, which has no event that voids it
      val events = close() ++ discarded(taskId, _ => true)
      parentText = None
      attempts -= taskId
      textSegments = textSegments.filterNot { case ((t, _), _) => t == taskId }
      reasoningSegments = reasoningSegments.filterNot { case ((t, _), _) => t == taskId }
      events

  private def text(run: String, taskId: String, attempt: Int, delta: String): Vector[AguiEvent] =
    if delta.isEmpty || superseded(taskId, attempt) then Vector.empty
    else
      val key = (taskId, attempt)
      open match
        case Some(Open.Text(id, `key`)) => Vector(AguiEvent.TextMessageContent(id, delta))
        case _ =>
          val closed   = close()
          val segments = textSegments.getOrElse(key, Vector.empty)
          val base     = s"$run.$taskId.$attempt"
          val id       = if segments.isEmpty then base else s"$base.${segments.size + 1}"
          textSegments = textSegments.updated(key, segments :+ id)
          open = Some(Open.Text(id, key))
          parentText = Some(id)
          closed ++ Vector(AguiEvent.TextMessageStart(id), AguiEvent.TextMessageContent(id, delta))

  private def reasoning(run: String, taskId: String, attempt: Int, delta: String): Vector[AguiEvent] =
    if delta.isEmpty || superseded(taskId, attempt) then Vector.empty
    else
      val key = (taskId, attempt)
      open match
        case Some(Open.Reasoning(id, `key`)) => Vector(AguiEvent.ReasoningMessageContent(id, delta))
        case _ =>
          val closed = close()
          val n      = reasoningSegments.getOrElse(key, 0) + 1
          val base   = s"$run.$taskId.${attempt}r"
          val id     = if n == 1 then base else s"$base.$n"
          reasoningSegments = reasoningSegments.updated(key, n)
          open = Some(Open.Reasoning(id, key))
          closed ++ Vector(
            AguiEvent.ReasoningStart(id),
            AguiEvent.ReasoningMessageStart(id),
            AguiEvent.ReasoningMessageContent(id, delta)
          )

  /**
   * A delta of an attempt above the highest seen for its task: its `ModelCallStarted` was lost (a `LiveGap`), so it
   * is taken as one, discarding the earlier attempts' text. The first attempt seen for a task is recorded.
   */
  private def attemptSeen(taskId: String, attempt: Int): Vector[AguiEvent] =
    attempts.get(taskId) match
      case Some(p) if attempt > p => modelCallStarted(taskId, attempt)
      case Some(_)                => Vector.empty
      case None =>
        attempts = attempts.updated(taskId, attempt)
        Vector.empty

  /** A delta of an attempt a later one of its task replaced: discarded, as the runtime discards it. */
  private def superseded(taskId: String, attempt: Int): Boolean = attempts.get(taskId).exists(_ > attempt)

  private def toolCallStarted(id: String, tool: String, arguments: ujson.Value): Vector[AguiEvent] =
    done -= id
    if isClientCall(tool) then
      clientIds += id
      Vector.empty
    else
      // a server tool's call may reuse the id of a client's that is done
      clientIds -= id
      if answeringIds.contains(id) || toolCalls.contains(id) then Vector.empty
      else
        toolCalls += id
        close() ++ callEvents(id, tool, parentText, arguments)

  private def callEvents(id: String, tool: String, parent: Option[String], arguments: ujson.Value): Vector[AguiEvent] =
    Vector(
      AguiEvent.ToolCallStart(id, tool, parent),
      AguiEvent.ToolCallArgs(id, ujson.write(arguments)),
      AguiEvent.ToolCallEnd(id)
    )

  private def toolCallResult(run: String, id: String, content: String, isError: Boolean): Vector[AguiEvent] =
    val seen = !done(id) && (clientIds.contains(id) || answeringIds.contains(id) || toolCalls.contains(id))
    if offersClientTools && !seen then
      unnamed = unnamed :+ (run, id, content, isError)
      Vector.empty
    else if clientIds.contains(id) then Vector.empty
    else serverResult(run, id, content, isError)

  /** The kept results of call `id`, now that `tool` is known: sent, unless it is the client's own tool. */
  private def named(id: String, tool: String): Vector[AguiEvent] =
    val (now, later) = unnamed.partition(_._2 == id)
    unnamed = later
    // the runtime names a tool the agent does not have `<unknown>`; the snapshot has such a call by its client id
    val sent =
      if tool == UnknownTool then calledIn.fold(id)(AguiMessages.clientId(threadId, _, ToolCallId(id))) else id
    if tool != UnknownTool && isClientCall(tool) then Vector.empty
    else now.flatMap((run, _, content, isError) => serverResult(run, sent, content, isError))

  private def serverResult(run: String, id: String, content: String, isError: Boolean): Vector[AguiEvent] =
    val start =
      if answeringIds.contains(id) || toolCalls.contains(id) then Vector.empty
      else
        toolCalls += id
        Vector(
          AguiEvent.ToolCallStart(id, UnknownTool, None),
          AguiEvent.ToolCallArgs(id, ""),
          AguiEvent.ToolCallEnd(id)
        )
    // a second result for one call (a tool task run again) mints a second tool message, so it needs its own id
    val n         = results.getOrElse(id, 0) + 1
    val messageId = if n == 1 then s"$run.$id.result" else s"$run.$id.result.$n"
    results = results.updated(id, n)
    close() ++ start :+ AguiEvent.ToolCallResult(messageId, id, content, isError)

  /**
   * A durable record. With a state view, a commit (`CheckpointCommitted`, or a run's closing event) first closes the
   * open message: the writer may send the state of the checkpoint it names right after it (decision 2, "Buffers").
   */
  private def durable(record: EventRecord): Vector[AguiEvent] =
    val commit = record.event match
      case RunEvent.CheckpointCommitted(_) | RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunFailed(_) |
          RunEvent.RunCancelled(_) | RunEvent.RunTimedOut(_) =>
        true
      case _ => false
    val closed = if viewing && commit && record.checkpointId.isDefined then close() else Vector.empty
    val results = StreamEvent.Durable(record) match
      // also when the live start was lost
      case AgentEvents.ModelCallCompleted(_) =>
        calledIn = record.taskId.map(ToolLoop.assistantMessageId).orElse(calledIn)
        Vector.empty
      case AgentEvents.ToolExecuted(t) if offersClientTools =>
        done += t.toolCallId.asString
        named(t.toolCallId.asString, t.tool)
      case _ => Vector.empty
    closed ++ results ++ mapped(record)

  private def mapped(record: EventRecord): Vector[AguiEvent] =
    record.event match
      case RunEvent.Custom(name, _, _) if name == AgentEvents.HandedOff.name =>
        StreamEvent.Durable(record) match
          case AgentEvents.HandedOff(h) =>
            close() :+ AguiEvent.Custom(HandedOff, ujson.Obj("from" -> h.from, "to" -> h.to))
          case _ =>
            logger.warn(
              s"A durable ${AgentEvents.HandedOff.name} event (seq ${record.seq}) did not decode; it is not sent"
            )
            Vector.empty
      case RunEvent.Custom(name, version, payload) =>
        close() :+ AguiEvent.Custom(name, ujson.Obj("version" -> version, "payload" -> ujson.copy(payload)))
      case RunEvent.CheckpointCommitted(_) => Vector.empty
      case other if options.raw =>
        val shown = other match
          case RunEvent.TaskFailed(_) if !options.exposeErrors => record.withEvent(RunEvent.TaskFailed(FailedMessage))
          case RunEvent.RunFailed(details) if !options.exposeErrors =>
            record.withEvent(RunEvent.RunFailed(details.withMessage(FailedMessage)))
          case _ => record
        close() :+ AguiEvent.Raw(upickle.default.writeJs(shown))
      case _ => Vector.empty

  /** The end events of the open message, if any; it is then closed. */
  private def close(): Vector[AguiEvent] =
    val out = open match
      case Some(Open.Text(id, _))      => Vector(AguiEvent.TextMessageEnd(id))
      case Some(Open.Reasoning(id, _)) => Vector(AguiEvent.ReasoningMessageEnd(id), AguiEvent.ReasoningEnd(id))
      case None                        => Vector.empty
    open = None
    out

@Experimental
object AguiMapper:

  /**
   * The `RUN_ERROR` codes the mapper and [[AguiRun]] write: `llm4s:failed` for a run that failed or a store error, the
   * others for the one case each names. `llm4s:history_pruned` and `llm4s:superseded` are `AguiRun.follow`'s, for a
   * suspended entry whose interrupts cannot be offered though the run did not fail.
   */
  object Codes:
    val Failed: String       = "llm4s:failed"
    val Blocked: String      = "llm4s:blocked"
    val TimedOut: String     = "llm4s:timed_out"
    val StreamFailed: String = "llm4s:stream_failed"

    // AguiRun's, for input it refuses before a run starts, and for a run it cannot close (design, decisions 4, 7)
    val InvalidRunId: String        = "llm4s:invalid_run_id"
    val UnsupportedVersion: String  = "llm4s:unsupported_version"
    val NoUserMessage: String       = "llm4s:no_user_message"
    val UnsupportedRole: String     = "llm4s:unsupported_role"
    val UnsupportedContent: String  = "llm4s:unsupported_content"
    val ResumeIncomplete: String    = "llm4s:resume_incomplete"
    val InterruptNotPending: String = "llm4s:interrupt_not_pending"
    val ResumeRequired: String      = "llm4s:resume_required"
    val InvalidPayload: String      = "llm4s:invalid_payload"
    val CancelUnsupported: String   = "llm4s:cancel_unsupported"
    val IncompleteRun: String       = "llm4s:incomplete_run"
    val ThreadBusy: String          = "llm4s:thread_busy"
    val CancelTimeout: String       = "llm4s:cancel_timeout"

    // AguiRun's for client tools (RFC 0017): tools its policy or the agent refuses, and a message with a result missing
    // under AguiUnanswered.Refuse
    val InvalidClientTool: String   = "llm4s:invalid_client_tool"
    val ClientResultMissing: String = "llm4s:client_result_missing"

    // AguiRun.follow's, for a suspended entry whose interrupts cannot be offered though the run did not fail: its
    // closing checkpoint was pruned, or a later turn on its thread answered some or all of them
    val HistoryPruned: String = "llm4s:history_pruned"
    val Superseded: String    = "llm4s:superseded"

  /**
   * `CUSTOM` `llm4s.live_gap`: live events were lost; the closing `MESSAGES_SNAPSHOT` repairs the text. Its value is
   * always `{dropped, lagging}`: `{dropped: n, lagging: false}` when the subscription's queue dropped `n` live events,
   * `{dropped: null, lagging: true}` when the subscription fell behind on a durable event and ended (how many were
   * lost is unknown).
   */
  val LiveGap: String = "llm4s.live_gap"

  /**
   * `CUSTOM` `llm4s.attempt_discarded`: a model call was retried, or done again by the next attempt of a queued run, and
   * the text message `messageId` is void.
   */
  val AttemptDiscarded: String = "llm4s.attempt_discarded"

  /** `CUSTOM` `llm4s.handed_off`: the thread's active agent changed (`{from, to}`, agent ids). */
  val HandedOff: String = "llm4s.handed_off"

  /**
   * `CUSTOM` `llm4s.message_not_taken`: the input's user message was not taken, and is not in the thread. It came with the
   * results of client tools, or while the thread waited on them, and the thread still waits (on an approval or a question
   * beside them, or on what the run that took the results came to), or that run failed, was blocked or was cancelled, or
   * the thread could not be read, or another run took it, before the message's turn. Send it again: in the first case
   * with the answers the thread waits for.
   */
  val MessageNotTaken: String = "llm4s.message_not_taken"

  /** The tool name of a `TOOL_CALL_START` made up for a result whose call was never seen. */
  val UnknownTool: String = "<unknown>"

  /** The message an error is shown with unless `AguiOptions.exposeErrors` is set. */
  val FailedMessage: String = "the run failed"

  /** The message of `RUN_ERROR` [[Codes.HistoryPruned]]. */
  val HistoryPrunedMessage: String = "the run's history was pruned"

  /** The `RUN_ERROR` message of [[Codes.Superseded]]: a later turn answered some or all of a followed entry's interrupts. */
  val SupersededMessage: String = "a later turn answered some or all of its interrupts"

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[AguiMapper])

  private enum Open:
    case Text(id: String, key: (String, Int))
    case Reasoning(id: String, key: (String, Int))
