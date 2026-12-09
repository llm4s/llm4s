package org.llm4s.agent.agui

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.Checkpoint
import org.llm4s.agent.graph.toolloop.{ StoredMessage, ToolLoop }
import org.llm4s.llmconnect.model.UserMessage

/**
 * A turn whose answer is stored but not yet passed by the agent's `afterAgent` hooks (its output guardrails, a
 * review that asks): what no state event and no `MESSAGES_SNAPSHOT` shows (design, decision 5, "As built").
 *
 * A turn's final model step commits the answer, and the agent's finish node then runs the `afterAgent` hooks, which
 * may block it (the block retracts the turn) or ask about it (the run suspends there). A checkpoint taken in between
 * schedules a finish task, or parks a continuation that a finish task raised (an `afterAgent` question, which resumes
 * at its own asked node) or that resumes at a finish node (a breakpoint before it): a run cancelled or timed out while
 * the hooks run ends on such a checkpoint, and so does one suspended by an `afterAgent` question. A breakpoint after a
 * finish task is counted too, though its hooks have passed: the safe side.
 */
private[agui] object AguiTurns:

  private val FinishSuffix = "/finish"

  /** Whether `nodeId` is an agent's finish node, by `ToolLoop.finishNode`: the root's or any handoff target's. */
  def isFinish(nodeId: String): Boolean =
    nodeId.endsWith(FinishSuffix) &&
      AgentId.of(nodeId.dropRight(FinishSuffix.length)).exists(id => ToolLoop.finishNode(id).value == nodeId)

  /** Whether `checkpoint` holds a turn whose answer its `afterAgent` hooks have not passed yet. */
  def unfinished(checkpoint: Checkpoint): Boolean =
    checkpoint.snapshot.frontier.exists(t => isFinish(t.nodeId)) ||
      checkpoint.snapshot.parked.exists(p => isFinish(p.resumeNode) || isFinish(p.originNode))

  /**
   * `messages` without the unfinished turn: from its user message on, as a block would retract it (the runtime's
   * retraction removes the turn from its last user message). All of them when there is no user message.
   */
  def withoutTurn(messages: Vector[StoredMessage]): Vector[StoredMessage] =
    messages.take(math.max(0, messages.lastIndexWhere(_.message.isInstanceOf[UserMessage])))
