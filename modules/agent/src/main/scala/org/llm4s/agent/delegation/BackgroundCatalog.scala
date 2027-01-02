package org.llm4s.agent.delegation

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.RunOrigin
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

/** Family-wide real bound agents used to restore a background child through its recorded origin. */
final private[agent] class BackgroundCatalog:
  // AgentBuilder binds the entire handoff family before any tool can run. Publish one immutable snapshot
  // on first use, after the last family member has contributed its subagents.
  private val entries    = Map.newBuilder[(AgentId, AgentId), BoundAgent[?, ?]]
  private lazy val bound = entries.result()

  private[agent] def add(parent: AgentId, child: BoundAgent[?, ?]): Unit =
    entries.addOne((parent, child.id) -> child): Unit

  def probe: Option[BoundAgent[?, ?]] = bound.values.headOption

  def resolve(origin: RunOrigin): Result[BoundAgent[?, ?]] =
    for
      parent <- origin.background.toRight(ValidationError("task_id", "the child is not a background child"))
      found <- bound
        .get(parent -> origin.agent)
        .toRight(
          ValidationError(
            "task_id",
            s"no bound subagent '${origin.agent.value}' for background parent '${parent.value}'"
          )
        )
    yield found
