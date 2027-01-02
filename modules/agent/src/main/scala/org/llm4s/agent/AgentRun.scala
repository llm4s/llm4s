package org.llm4s.agent

import org.llm4s.util.Deadlines

import org.llm4s.annotation.{ Experimental, Stable }
import org.llm4s.agent.delegation.{ DelegatedQuestion, DelegatedRequest }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.GuardrailBlocked
import org.llm4s.agent.graph.toolloop.{ LoopKeys, Messages, StoredMessage, ToolLoop, TurnOutcome, TurnOutput }
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.llmconnect.model.{ AssistantMessage, Message, ModelUsage, ToolCallId, UsageSummary, UserMessage }
import org.llm4s.trace.{ TraceContext, Tracing }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.Exception.ultimately

/**
 * A running agent turn, from [[Agent.start]]: cancel it, or await its [[AgentResult]]. The turn runs
 * on its own thread, owned by the runtime, whether or not anyone awaits it.
 */
@Stable
final class AgentRun private[agent] (
  handle: RunHandle[TurnOutput],
  loop: ToolLoop,
  root: AgentId,
  runtime: GraphRuntime,
  tracing: Option[AgentTracing],
  listening: Option[RunScope],
  refused: Option[GuardrailBlocked]
):
  // the listener scopes `await` drains: the `stream*` listener's, and every `subscribe`'s
  private val scopes = new ConcurrentLinkedQueue[RunScope]()
  listening.foreach(scopes.add)

  def threadId: ThreadId = handle.threadId
  def runId: RunId       = handle.runId

  /** Non-blocking: `Running` until the turn ends, then how it ended. */
  def status: RunStatus = handle.status

  /**
   * Cancels the turn; see [[org.llm4s.agent.graph.RunHandle.cancel]]. The thread is left for `recover`, as
   * it is after a turn that lost its claim (`GraphError.ClaimLost`) once the thread is free: `recover` is
   * refused with `ThreadBusy` while another runtime holds it.
   */
  def cancel(): Unit = handle.cancel()

  /**
   * Stops a queued turn and settles it (Stage 5 W3, design 4.57): with `atBoundary`, at its next superstep boundary - an
   * in-flight model call is cut, tool calls already started finish and keep their results, and no later superstep
   * starts - else at once, as [[cancel]] does. The turn then commits, under its claim, a `Failed` checkpoint with
   * `outcome`, every tool call of the turn left without a result given `result` ([[toolloop.SettledTurn]]), so the
   * thread is at rest for the queue's next entry. A turn already committing its outcome ends with it. See
   * [[org.llm4s.agent.graph.RunHandle.stopSettling]].
   */
  private[agent] def stopSettling(result: String, outcome: RunOutcome, atBoundary: Boolean): Unit =
    val settlement =
      StopSettlement(outcome, state => toolloop.SettledTurn.closing(state, s"${runId.value}/settled", result))
    handle.stopSettling(settlement, Option.when(atBoundary)(loop.cuttable))

  /** Wait for an already requested settlement without issuing a second, ordinary cancellation. */
  private[agent] def awaitEnd(within: FiniteDuration): Boolean = DefaultRunHandle.awaitEnd(handle, within)

  /**
   * Cancels the turn and waits, within `within` and whatever interrupts the waiting thread, for it to
   * end, so the thread is free for `recover` when this returns. A turn still running then - its
   * provider ignored the interrupt - is logged at WARN and left to end on its own, and the thread is
   * `ThreadBusy` until it does. Returns whether the turn ended.
   */
  private[llm4s] def cancelAndAwaitEnd(within: FiniteDuration = AgentRun.Drain): Boolean =
    handle.cancel()
    val ended = awaitEnd(within)
    if !ended then
      AgentRun.logger.warn(
        s"Run ${runId.value} on ${threadId.value} did not end within $within of being cancelled; returning without it"
      )
    ended

  /**
   * [[await]] for a turn that has ended - after [[cancelAndAwaitEnd]] returned `true` - from a thread
   * that may be interrupted: the flag is cleared while it waits, so `await` drains the turn's listeners
   * and lets its tracing deliver the turn's last events and detach, and is set again on return. The
   * turn's own outcome: `Left` for a cancelled turn, but a turn that began committing its outcome
   * before the cancel reached it ended as that outcome.
   */
  private[llm4s] def awaitEnded(): Result[AgentResult] =
    AgentRun.uninterrupted(await())

  /**
   * Subscribes `listener` to this turn's events: its durable events replayed from the turn's start,
   * then live; its live events from now on (a live event sent before this call is missed - use
   * [[Agent.stream]] to receive every one). Run-scoped: nothing of another run on the thread is
   * delivered - so the cross-runtime ordering caveat of
   * [[org.llm4s.agent.graph.GraphRuntime.subscribe]] does not arise here: another runtime's commits
   * are not part of this turn - and the subscription ends itself after the turn's terminal event, or after a
   * `Disconnected` - which reaches the listener only if it fell behind (`Lagging`), threw
   * (`ListenerFailed`), or the replay could not read the thread's log (`ReplayFailed`). A turn
   * that ends without a terminal event (a crash, or a failed commit) ends the subscription as soon
   * as it has delivered the turn's last event - also when it subscribed after the turn ended - and
   * cancelling the returned subscription ends it at once.
   * [[await]] returns only once `listener` has returned from the turn's last event (or the
   * subscription was cancelled), waiting at most 5 seconds. A turn that lost its claim
   * (`GraphError.ClaimLost`) ends its subscription at its end, which never waits on a hung store: a
   * `Durability.Async` write it abandoned may land afterwards, and is then not one of the turn's events
   * - it is never delivered here, even by a replay - but is visible only in the thread's log
   * ([[org.llm4s.agent.graph.GraphRuntime.subscribe]]).
   *
   * With `nested`, it also receives every event of each child the turn delegates to after this call, as
   * `StreamEvent.Nested` (design 4.47; see [[Agent.stream]]).
   */
  @Experimental
  def subscribe(capacity: Int = Agent.StreamCapacity, nested: Boolean = false)(
    listener: StreamEvent => Unit
  ): Result[Subscription] =
    subscribeEnding(capacity, () => (), nested)(listener)

  /**
   * [[subscribe]], calling `onEnd` once when the subscription ends - after the turn's terminal event or
   * a `Disconnected` has been passed to `listener`, at the turn's end-of-run barrier, or when the
   * returned subscription is cancelled. For the bridges (fs2, ZIO, Pekko) that observe a run they do
   * not own and must end without a terminal event too.
   */
  private[llm4s] def subscribeEnding(capacity: Int, onEnd: () => Unit, nested: Boolean = false)(
    listener: StreamEvent => Unit
  ): Result[Subscription] =
    val scope = RunScope(runId, listener, onEnd)
    handle.subscribe(capacity, nested)(scope).map { s =>
      scope.attach(s)
      scopes.add(scope)
      // the caller's cancel ends the scope too, or `await` would wait out the drain for a terminal event it never sees
      new Subscription:
        def cancel(): Unit = scope.cancel()
    }

  /**
   * Blocks until the turn ends, then returns its result - `Suspended` included - or the error it
   * failed with; the outcome is retained, so every call made once the turn has ended returns the
   * same value. A call whose awaiting thread is interrupted before then returns
   * `Left(CancelledError)` instead, with the interrupt flag still set, and the turn keeps running: a
   * later call returns its outcome, and only [[cancel]] stops it ([[Agent.run]], [[Agent.recover]]
   * and [[Agent.resume]] cancel it, then await its end). With tracing, the turn's trace is
   * complete when a call returns the turn's outcome.
   *
   * With a listener - from [[Agent.stream]], [[Agent.streamResume]], [[Agent.streamRecover]] or
   * [[subscribe]] - a call that returns the outcome returns only once each listener has returned
   * from the turn's last event (its terminal event, a `Disconnected`, or, for a turn that ended
   * without a terminal event, its last delivered one), waiting at most 5 seconds in all;
   * past that it logs a WARN and returns. A call made from a listener does not wait for that
   * listener. For a turn that lost its claim, the turn's last event is the last one it delivered
   * before it ended; a write it abandoned that lands later is not the turn's (see [[subscribe]]).
   */
  def await(): Result[AgentResult] =
    val ended = handle.await()
    if handle.status != RunStatus.Running then
      drain()
      tracing.foreach(_.detach())
    // the turn's outcome, decided once (#3251): a later turn on the thread never changes it
    Option(retained.get).getOrElse {
      val (decided, read) = outcomeOf(ended)
      // only a call that obtained the turn's own result, and read the store for it without failing, decides it: one
      // whose wait was interrupted got a CancelledError of its own, even if the turn ended meanwhile, and one whose
      // store read failed got that failure - each call's own, never another caller's (Codex, round 2)
      if ended.isRight && read then retained.compareAndSet(null, decided)
      Option(retained.get).getOrElse(decided)
    }

  /** The outcome [[await]] retains once the turn has ended; `null` until then. */
  private val retained = new java.util.concurrent.atomic.AtomicReference[Result[AgentResult]](null)

  /**
   * The turn's outcome from `ended`, and whether every store read it made succeeded - so whether the outcome is the
   * turn's own, which [[await]] may retain.
   */
  private def outcomeOf(ended: Result[RunResult[TurnOutput]]): (Result[AgentResult], Boolean) =
    // only a kernel Block - the run closed its thread Failed - is a blocked turn; a GuardrailBlocked
    // that failed the run another way (from a model or tool wrapper) leaves it for recover, so it is Left
    val isBlock: Result[Boolean] = ended match
      case Right(RunResult.Failed(_, _: GuardrailBlocked)) => runtime.endedBlocked(threadId, runId)
      case _                                               => Right(false)
    val outcome =
      for
        result  <- ended
        blocked <- isBlock
        status  <- AgentRun.status(result, blocked, loop, refused)
        agentResult <- result match
          case RunResult.Completed(state, output, _) => summary(state, Some(output.activeAgent), status)
          case suspended: RunResult.Suspended        => summary(suspended.state, None, status)
          // a blocked turn: the thread as the Block committed it - an input block stores nothing of the
          // turn, an output block removes it - with the usage the turn's model calls added
          case RunResult.Failed(state, _) => summary(state, None, status)
      yield agentResult
    outcome -> isBlock.isRight

  /** Waits, within [[AgentRun.Drain]] in all, for every listener scope to end; see [[await]]. */
  private def drain(): Unit =
    val deadline = System.nanoTime() + AgentRun.Drain.toNanos
    @tailrec def next(open: List[RunScope]): Unit = open match
      case Nil => ()
      case scope :: rest =>
        scope.awaitEnd(math.max(0L, deadline - System.nanoTime()).nanos) match
          case Left(_)     => Thread.currentThread().interrupt() // stop waiting; the outcome is still returned
          case Right(true) => next(rest)
          case Right(false) =>
            if !scope.isEnded && Deadlines.passed(deadline) then
              AgentRun.logger.warn(
                s"A listener of run ${runId.value} on ${threadId.value} did not return from the run's last event within ${AgentRun.Drain}; await returns without it"
              )
            next(rest)
    next(scopes.asScala.toList)

  /**
   * The turn's result: `state`'s messages and usage, with `active` or else the thread's active agent; the run's own
   * usage is counted from the state it was admitted with.
   */
  private def summary(state: ThreadState, active: Option[AgentId], status: AgentStatus): Result[AgentResult] =
    AgentRun.result(threadId, runId, root, state, active, status, handle.admitted)

private[agent] object AgentRun:
  private val logger = LoggerFactory.getLogger(classOf[AgentRun])

  /**
   * The result of run `runId` on `threadId`, which ended with `status`: `state`'s messages and usage, with `active` or
   * else the thread's active agent, else `root`. What [[AgentRun.await]] returns, and what the child runner rebuilds
   * from a child thread's latest checkpoint (design 4.42). `admitted` is the thread's state as the run was admitted,
   * which its own usage is counted from ([[usageSince]]); with `None` - a result rebuilt from a checkpoint, or a
   * handle the runtime did not make - the run's usage is the thread's.
   */
  def result(
    threadId: ThreadId,
    runId: RunId,
    root: AgentId,
    state: ThreadState,
    active: Option[AgentId],
    status: AgentStatus,
    admitted: Option[ThreadState] = None
  ): Result[AgentResult] =
    for
      messages <- state.get(Messages.key).map(_.map(_.message))
      usage    <- state.get(LoopKeys.usage)
      start    <- admitted.fold[Result[UsageSummary]](Right(UsageSummary()))(_.get(LoopKeys.usage))
      stored   <- state.get(LoopKeys.activeAgent)
    yield AgentResult(
      threadId,
      runId,
      active.orElse(stored).getOrElse(root),
      status,
      messages,
      usage,
      usageSince(start, usage)
    )

  /**
   * What a run recorded (#2922): the thread's usage at its end, `now`, less the thread's usage as the run was
   * admitted, `start`. [[LoopKeys.usage]] only ever grows - every task's update is merged in, and a blocked turn's
   * retraction keeps it - so the difference is exactly the updates this run's tasks committed, per model; it is the
   * amount `RunBudgets.maxTokens` counts (`ToolLoop.runTokens`). A model the run did not call is left out of `byModel`.
   */
  private[agent] def usageSince(start: UsageSummary, now: UsageSummary): UsageSummary =
    val byModel = now.byModel.flatMap { (model, total) =>
      val before = start.byModel.getOrElse(model, ModelUsage())
      val own = ModelUsage(
        requestCount = total.requestCount - before.requestCount,
        inputTokens = total.inputTokens - before.inputTokens,
        outputTokens = total.outputTokens - before.outputTokens,
        thinkingTokens = total.thinkingTokens - before.thinkingTokens,
        totalCost = total.totalCost - before.totalCost,
        cachedTokens = total.cachedTokens - before.cachedTokens,
        cacheCreationTokens = total.cacheCreationTokens - before.cacheCreationTokens
      )
      Option.when(own != ModelUsage())(model -> own)
    }
    UsageSummary(
      requestCount = now.requestCount - start.requestCount,
      inputTokens = now.inputTokens - start.inputTokens,
      outputTokens = now.outputTokens - start.outputTokens,
      thinkingTokens = now.thinkingTokens - start.thinkingTokens,
      totalCost = now.totalCost - start.totalCost,
      byModel = byModel,
      cachedTokens = now.cachedTokens - start.cachedTokens,
      cacheCreationTokens = now.cacheCreationTokens - start.cacheCreationTokens
    )

  /**
   * `body`, run with the calling thread's interrupt flag cleared; a flag that was set is set again
   * afterwards - also when `body` throws - so the caller still sees the interrupt.
   */
  def uninterrupted[A](body: => A): A =
    val wasInterrupted = Thread.interrupted()
    ultimately(if wasInterrupted then Thread.currentThread().interrupt())(body)

  /** How long [[AgentRun.await]] waits, after the run ends, for its listeners to return from its last event. */
  val Drain: FiniteDuration = 5.seconds

  /**
   * `handle` as an agent run, traced to `tracing` when given. `scope`, when given, is the listener
   * of the observer the run was admitted with, and ends the handle's observation after the run;
   * `await` drains it when `drain` is set. The bridges (fs2, ZIO) pass `drain = false`: they end on
   * the scope's `onEnd`, and their release awaits the run without waiting on their own listener.
   * `parent` is a delegated child run's parent thread and run, which its tracing names (design 4.47); `continues` the
   * trace context the run's span takes as its parent (design 4.58). `refused` is the block of an admission stage that
   * refused the turn's query before the turn was stored (#2854): the run's own block names the same guardrail and has
   * no reason, so the result takes its reason from here.
   */
  def apply(
    handle: RunHandle[TurnOutput],
    loop: ToolLoop,
    root: AgentId,
    runtime: GraphRuntime,
    tracing: Option[Tracing],
    scope: Option[RunScope],
    drain: Boolean,
    parent: Option[(ThreadId, RunId)] = None,
    continues: Option[TraceContext] = None,
    refused: Option[GuardrailBlocked] = None
  ): AgentRun =
    scope.foreach(s => handle.observation.foreach(s.attach))
    new AgentRun(
      handle,
      loop,
      root,
      runtime,
      tracing.map(AgentTracing(handle, root, loop, _, parent, continues)),
      scope.filter(_ => drain),
      refused
    )

  /**
   * How a turn ended, from its run's result: the status [[AgentRun.await]] reports, or the error it
   * returns. The one derivation of a turn's status - `await` and [[AgentTracing]] both use it.
   * `isBlock` is whether a failed result is the run's guardrail Block: `await` reads it from the
   * thread's closing checkpoint, tracing from the run's own `agent.guardrail_blocked` event. A
   * completed turn without an assistant message is a `ValidationError`. A block with no reason of its own - the
   * run's input step raised it for a query an admission stage had refused (#2854) - takes `refused`'s, when that is
   * the same guardrail's.
   */
  def status(
    result: RunResult[TurnOutput],
    isBlock: Boolean,
    loop: ToolLoop,
    refused: Option[GuardrailBlocked] = None
  ): Result[AgentStatus] =
    result match
      case RunResult.Completed(state, output, _) =>
        output.outcome match
          case TurnOutcome.Completed         => completedStatus(state)
          case TurnOutcome.Truncated         => truncatedStatus(state)
          case TurnOutcome.StepLimitReached  => Right(AgentStatus.StepLimitReached)
          case TurnOutcome.TokenLimitReached => Right(AgentStatus.TokenLimitReached)
      case suspended: RunResult.Suspended =>
        for
          approvals   <- loop.requests(suspended)
          questions   <- loop.questions(suspended)
          middleware  <- loop.middlewareQuestions(suspended)
          breakpoints <- loop.breakpoints(suspended)
          delegated   <- delegatedOf(loop, suspended)
          clientCalls <- loop.clientCalls(suspended)
        yield AgentStatus.Suspended(
          Suspension(
            approvals,
            questions,
            middleware,
            breakpoints,
            delegated.flatMap(_._2),
            taskCalls(delegated),
            clientCalls
          )
        )
      case RunResult.Failed(_, blocked: GuardrailBlocked) if isBlock =>
        val live = refused.filter(_.guardrail == blocked.guardrail).flatMap(_.reason)
        Right(AgentStatus.Blocked(blocked.guardrail, blocked.reason.orElse(live)))
      case RunResult.Failed(_, error) => Left(error)

  /** Each root interrupt waiting on a child, with its `task` call's id, and the child's interrupts flattened under it. */
  private type Delegated = Vector[((InterruptId, ToolCallId), Vector[(InterruptId, DelegatedRequest)])]

  /**
   * The interrupts of the children `suspended`'s `task` calls wait on, flattened under composite ids (design 4.46),
   * grouped by the root interrupt each goes through, with that interrupt's `task` call: read from the call's request
   * before flattening, since a nested interrupt's `ChildRef` names the child's own `task` call (#2451).
   */
  private def delegatedOf(loop: ToolLoop, suspended: RunResult.Suspended): Result[Delegated] =
    loop.delegatedQuestions(suspended).flatMap { asks =>
      asks.foldLeft[Result[Delegated]](Right(Vector.empty)) { case (acc, (id, request)) =>
        acc.flatMap(found =>
          ToolLoop
            .question[DelegatedQuestion](request)
            .map(q => found :+ ((id, request.call.id) -> DelegatedQuestion.flatten(id, q)))
        )
      }
    }

  /** Each root interrupt that lists a delegated interrupt, mapped to its `task` call (`Suspension.taskCalls`). */
  private def taskCalls(delegated: Delegated): Map[InterruptId, ToolCallId] =
    delegated.collect { case (root, flattened) if flattened.nonEmpty => root }.toMap

  /**
   * The status of a settled turn, rebuilt from the thread alone (design 4.41): `outcome`, recorded on the turn's
   * terminal checkpoint ([[org.llm4s.agent.graph.Checkpoint.outcome]]), and `state`, that checkpoint's state, where
   * an answer is. Equal to the status [[AgentRun.await]] returned live: `Completed` with the last assistant message's
   * content, `Truncated` with it, `StepLimitReached`, `TokenLimitReached`, or `Blocked` - without the reason the live
   * status had, which is never stored (#2853). A turn whose live result was `Left` - its answer
   * failed its output schema, or a hook's failure blocked it - is `Left` again: `GraphError.OutputInvalid` with every error, or a
   * `ProcessingError` naming the failure's kind and message.
   */
  def settledStatus(outcome: RunOutcome, state: ThreadState): Result[AgentStatus] = outcome match
    case RunOutcome.Answered           => completedStatus(state)
    case RunOutcome.Truncated          => truncatedStatus(state)
    case RunOutcome.StepLimitReached   => Right(AgentStatus.StepLimitReached)
    case RunOutcome.TokenLimitReached  => Right(AgentStatus.TokenLimitReached)
    case RunOutcome.Blocked(guardrail) => Right(AgentStatus.Blocked(guardrail, None))
    case RunOutcome.OutputInvalid(es)  => Left(GraphError.OutputInvalid(es))
    case RunOutcome.Failed(kind, msg)  => Left(ProcessingError("agent turn", s"$kind: $msg"))

  private def completedStatus(state: ThreadState): Result[AgentStatus] = lastAnswer(state).map(AgentStatus.Completed(_))

  /**
   * `Truncated` with the cut-off answer: the thread's last message, when that is an answer. A reply cut off before the
   * model wrote any text is not stored (#2933) - the thread then ends with the turn's query or a tool result - and its
   * partial answer is empty, never an earlier turn's answer.
   */
  private def truncatedStatus(state: ThreadState): Result[AgentStatus] =
    state.get(Messages.key).map { stored =>
      val partial = stored.lastOption.collect {
        case StoredMessage(_, a: AssistantMessage) if a.toolCalls.isEmpty => a.content
      }
      AgentStatus.Truncated(partial.getOrElse(""))
    }

  private def lastAnswer(state: ThreadState): Result[String] =
    state.get(Messages.key).flatMap { stored =>
      stored.reverseIterator
        .collectFirst { case StoredMessage(_, a: AssistantMessage) => a.content }
        .toRight(ValidationError("agent", "the turn completed without an assistant message"))
    }

  /** The current turn's messages: from the last user message on. */
  def turnMessages(state: ThreadState): Result[Vector[Message]] =
    state.get(Messages.key).map { stored =>
      val all = stored.map(_.message)
      all.lastIndexWhere { case _: UserMessage => true; case _ => false } match
        case -1 => all
        case at => all.drop(at)
    }
