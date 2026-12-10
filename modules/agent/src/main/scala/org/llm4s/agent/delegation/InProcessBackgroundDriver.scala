package org.llm4s.agent.delegation

import org.llm4s.agent.AgentRun
import org.llm4s.agent.events.{ BackgroundTaskStarted, SubagentEvents }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.toolloop.{ AgentInput, LoopKeys }
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.time.Duration as JDuration
import java.util.concurrent.{ ConcurrentHashMap, TimeUnit }
import scala.concurrent.duration.*

/** Real in-process child execution over B1 registration and unfenced recovery. */
final private[agent] class InProcessBackgroundDriver extends BackgroundDriver:
  private val handles = new ConcurrentHashMap[String, AgentRun]()

  // A fixed stripe table serializes each child without retaining one lock per completed child forever.
  private val admissions = Array.fill(64)(new Object)

  private def lock(child: ThreadId): Object = admissions(Math.floorMod(child.value.hashCode, admissions.length))

  def register[I, O](
    bound: BoundAgent[I, O],
    input: I,
    origin: RunOrigin,
    config: RunConfig,
    grant: ChildGrant,
    digest: String,
    parentClaim: Option[FencingToken],
    drive: Boolean = true,
    parentRun: Option[RunId] = None
  ): Result[ThreadId] =
    val child = ThreadId.child(origin.parent, origin.agent, origin.call)
    val query = AgentInput(bound.definition.rendered(input))
    lock(child).synchronized {
      bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, config).flatMap {
        case None =>
          val registered = bound.agent.runtime.registerChild(
            child,
            bound.agent.loop.graph,
            query,
            origin,
            config,
            parentClaim,
            _ =>
              Right(
                StateUpdate
                  .update(DelegationKeys.input, Some(digest))
                  .combine(StateUpdate.update(DelegationKeys.grant, Some(grant)))
              )
          )
          registered
            .flatMap(_ => if drive then ensureRunning(bound, child, config, parentRun) else Right(()))
            .map(_ => child)
        case Some((checkpoint, execution)) =>
          for
            _ <- Either.cond(
              checkpoint.origin.exists(o =>
                o.parent == origin.parent && o.call == origin.call && o.agent == origin.agent && o.background == origin.background
              ),
              (),
              ValidationError("task_id", s"'${child.value}' is not this start call's background child")
            )
            stored <- execution.state.get(DelegationKeys.input)
            _ <- Either.cond(
              stored.contains(digest),
              (),
              ValidationError("input", s"background child '${child.value}' was started with other input")
            )
            _ <- if drive then ensureRunning(bound, child, config, parentRun) else Right(())
          yield child
      }
    }

  def ensureRunning[I, O](
    bound: BoundAgent[I, O],
    child: ThreadId,
    config: RunConfig,
    parentRun: Option[RunId] = None
  ): Result[Unit] =
    lock(child).synchronized {
      if Option(handles.get(child.value)).exists(_.status == RunStatus.Running) then Right(())
      else
        bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, config).flatMap {
          case None => Left(ValidationError("task_id", s"unknown background task '${child.value}'"))
          case Some((checkpoint, execution)) =>
            checkpoint.status match
              case CheckpointStatus.Completed | CheckpointStatus.Failed | CheckpointStatus.Suspended => Right(())
              case CheckpointStatus.Running =>
                for
                  origin <- checkpoint.origin
                    .toRight(ValidationError("task_id", s"child '${child.value}' has no background origin"))
                  grant <- execution.state
                    .get(DelegationKeys.grant)
                    .flatMap(
                      _.toRight(ValidationError("task_id", s"background child '${child.value}' has no recorded grant"))
                    )
                  usage <- ChildUsage.total(bound.agent, child, config)
                  lost  <- ChildUsage.lostSteps(bound.agent, child, config)
                  turn  <- execution.state.get(LoopKeys.turn)
                  consumed = usage.inputTokens + usage.outputTokens
                  counted  = grant.copy(lostSteps = lost)
                  outcome =
                    if counted.tokens.exists(consumed >= _) then Some(RunOutcome.TokenLimitReached)
                    else if counted.steps.exists(turn.steps + lost >= _) then Some(RunOutcome.StepLimitReached)
                    else if grant.deadline.exists(d => !bound.agent.runtime.now().isBefore(d)) then
                      Some(RunOutcome.Failed("DeadlineExceeded", "the child's granted time is spent"))
                    else None
                  result <- outcome match
                    case Some(limit) => settle(bound, child, limit, limit.toString, config)
                    case None        => recover(bound, child, origin, counted, consumed, config, parentRun)
                yield result
        }
    }

  private def recover[I, O](
    bound: BoundAgent[I, O],
    child: ThreadId,
    origin: RunOrigin,
    grant: ChildGrant,
    consumed: Long,
    config: RunConfig,
    parentRun: Option[RunId]
  ): Result[Unit] =
    val now       = bound.agent.runtime.now()
    val remaining = grant.deadline.map(d => JDuration.between(now, d).toNanos.max(1.millis.toNanos).nanos)
    val tokens    = grant.tokens.map(_ - consumed).map(_.max(1L))
    val run = bound.agent
      .configured(config)
      .withRunId(RunId.random())
      .withTraceContext(origin.trace)
      .withBudgets(
        config.budgets
          .withTimeout(remaining)
          .withMaxTokens(tokens)
          .withMaxConcurrency(grant.concurrency.getOrElse(config.budgets.maxConcurrency))
      )
    val admitted = bound.agent.holdingContent(child, run) {
      bound.agent.runtime
        .recoverChild(
          child,
          bound.agent.loop.graph,
          run,
          observer = None,
          amend = state =>
            ChildUsage
              .foldLost(bound.agent, child)(state)
              .map(_.combine(StateUpdate.update(DelegationKeys.grant, Some(grant)))),
          parentClaim = None
        )
        .map(handle =>
          val parent = parentRun.orElse(startedParent(bound, child, origin)).map(origin.parent -> _)
          bound.agent.agentRun(handle, None, drain = false, parent = parent)
        )
    }
    admitted match
      case Right(agentRun) =>
        handles.put(child.value, agentRun)
        // maxLifetime bounds the await; removal is conditional so an old reaper cannot remove a newer owner.
        Thread.ofVirtual().start { () =>
          agentRun.await(): Unit
          handles.remove(child.value, agentRun): Unit
        }
        Right(())
      case Left(_: GraphError.ThreadBusy | _: GraphError.NothingToRecover | _: GraphError.IncompleteRun) => Right(())
      case Left(error)                                                                                   => Left(error)

  /** The parent run named by the committed durable start event, for AgentRunEnded metadata after a restart. */
  private def startedParent(
    bound: BoundAgent[?, ?],
    child: ThreadId,
    origin: RunOrigin
  ): Option[RunId] =
    def isStart(record: EventRecord): Boolean = record.event match
      case RunEvent.Custom(SubagentEvents.BackgroundTaskStarted.name, _, payload) =>
        scala.util.Try(upickle.default.read[BackgroundTaskStarted](payload)).toOption.exists(_.child.threadId == child)
      case _ => false
    def page(after: Long): Option[RunId] =
      bound.agent.runtime.storedEvents(origin.parent, after, 256).toOption.flatMap { records =>
        records
          .collectFirst { case record if isStart(record) => RunId(record.runId) }
          .orElse(if records.size < 256 then None else page(records.last.seq))
      }
    page(0L)

  def cancel[I, O](bound: BoundAgent[I, O], child: ThreadId, config: RunConfig): Result[Unit] =
    lock(child).synchronized {
      val message = "cancelled by cancel_task"
      Option(handles.get(child.value)).filter(_.status == RunStatus.Running) match
        case Some(run) =>
          run.stopSettling(message, RunOutcome.Failed("Cancelled", message), atBoundary = false)
          // A terminal commit is normally immediate; bound the wait so cancellation cannot hang a parent turn.
          val deadline = System.nanoTime() + AgentRun.Drain.toNanos
          while run.status == RunStatus.Running && System.nanoTime() < deadline do TimeUnit.MILLISECONDS.sleep(1L)
          Right(())
        case None =>
          bound.agent.runtime.settleChild(
            child,
            bound.agent.loop.graph,
            RunOutcome.Failed("Cancelled", message),
            message,
            config.withRunId(RunId.random()),
            amend = ChildUsage.foldLost(bound.agent, child),
            parentClaim = None
          )
    }

  private def settle[I, O](
    bound: BoundAgent[I, O],
    child: ThreadId,
    outcome: RunOutcome,
    message: String,
    config: RunConfig
  ): Result[Unit] =
    bound.agent.runtime.settleChild(
      child,
      bound.agent.loop.graph,
      outcome,
      message,
      config.withRunId(RunId.random()),
      amend = ChildUsage.foldLost(bound.agent, child),
      parentClaim = None
    ) match
      case Left(_: GraphError.ThreadBusy) => Right(()) // the current owner will finish; never launch another
      case other                          => other
