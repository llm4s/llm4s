package org.llm4s.agent.delegation

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ RunConfig, RunEvent, StateUpdate, ThreadId, ThreadState }
import org.llm4s.agent.graph.toolloop.LoopKeys
import org.llm4s.llmconnect.model.UsageSummary
import org.llm4s.types.Result

import scala.annotation.tailrec

/** Whole-life child usage shared by synchronous delegation and background collection. */
private[delegation] object ChildUsage:
  private val EventPage = 256

  def total(agent: Agent, child: ThreadId, config: RunConfig): Result[UsageSummary] =
    agent.runtime.childAtRest(child, agent.loop.graph, config).flatMap {
      case None => Right(UsageSummary())
      case Some((_, execution)) =>
        for
          committed <- execution.state.get(LoopKeys.usage)
          prior     <- execution.state.get(DelegationKeys.priorUsage)
          lost      <- terminals(agent, child, prior.foldedThrough)
        yield committed.merge(prior.total).merge(lost.foldLeft(UsageSummary())((sum, t) => sum.merge(t._2)))
    }

  def lostSteps(agent: Agent, child: ThreadId, config: RunConfig): Result[Long] =
    agent.runtime.childAtRest(child, agent.loop.graph, config).flatMap {
      case None => Right(0L)
      case Some((_, execution)) =>
        for
          prior <- execution.state.get(DelegationKeys.priorUsage)
          lost  <- terminals(agent, child, prior.foldedThrough)
        yield prior.failedSteps + lost.map(_._3).sum
    }

  def foldLost(agent: Agent, child: ThreadId)(state: ThreadState): Result[StateUpdate] =
    for
      prior     <- state.get(DelegationKeys.priorUsage)
      terminals <- terminals(agent, child, prior.foldedThrough)
    yield
      val folded = terminals.foldLeft(prior)((p, t) => p.fold(t._1, t._2, t._3))
      if folded == prior then StateUpdate.empty else StateUpdate.update(DelegationKeys.priorUsage, folded)

  private def terminals(agent: Agent, child: ThreadId, afterSeq: Long): Result[Vector[(Long, UsageSummary, Long)]] =
    @tailrec def pages(
      after: Long,
      found: Vector[(Long, UsageSummary, Long)]
    ): Result[Vector[(Long, UsageSummary, Long)]] =
      agent.runtime.storedEvents(child, after, EventPage) match
        case Left(org.llm4s.agent.graph.GraphError.ReplayUnavailable(_, earliest)) if earliest - 1 > after =>
          pages(earliest - 1, found)
        case Left(error) => Left(error)
        case Right(page) =>
          val terminal = page.flatMap { record =>
            val lost = record.event match
              case RunEvent.RunFailed(details)    => Some(details.usage -> details.steps)
              case RunEvent.RunCancelled(details) => Some(details.usage -> details.steps)
              case RunEvent.RunTimedOut(details)  => Some(details.usage -> details.steps)
              case _                              => None
            lost.map((usage, steps) => (record.seq, usage.getOrElse(UsageSummary()), steps))
          }
          val all = found ++ terminal
          if page.size < EventPage then Right(all) else pages(page.last.seq, all)
    pages(afterSeq, Vector.empty)
