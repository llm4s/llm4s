package org.llm4s.agent.delegation

import org.llm4s.agent.graph.{ FencingToken, RunConfig, RunId, RunOrigin, ThreadId }
import org.llm4s.types.Result

/** Execution boundary for background children; live ownership only, never a second task journal. */
private[agent] trait BackgroundDriver:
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
  ): Result[ThreadId]

  /** Non-blocking ownership attempt: an already owned/busy child is not continued twice. */
  def ensureRunning[I, O](
    bound: BoundAgent[I, O],
    child: ThreadId,
    config: RunConfig,
    parentRun: Option[RunId] = None
  ): Result[Unit]

  def cancel[I, O](bound: BoundAgent[I, O], child: ThreadId, config: RunConfig): Result[Unit]
