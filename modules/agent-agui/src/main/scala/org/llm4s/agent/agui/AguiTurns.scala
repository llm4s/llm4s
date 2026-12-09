package org.llm4s.agent.agui

import org.llm4s.agent.{ AgentId, Suspension }
import org.llm4s.agent.graph.Checkpoint
import org.llm4s.agent.graph.toolloop.{ MiddlewareHook, ToolLoop }
import org.llm4s.llmconnect.model.{ AssistantMessage, Message, UserMessage }

/**
 * An answer stored but not yet passed by the agent's `afterAgent` hooks (its output guardrails, a review that asks):
 * what no state event and no `MESSAGES_SNAPSHOT` shows (design, decision 5, "As built").
 *
 * A turn's final model step commits the answer, and the agent's finish node then runs the `afterAgent` hooks, which
 * may block it (the block retracts the turn) or ask about it (the run suspends there). A checkpoint taken in between
 * schedules a finish task or a task a finish task raised (a resumed `afterAgent` question re-running the hooks on its
 * asked node), or parks a continuation that a finish task raised (an `afterAgent` question) or that resumes at a
 * finish node (a breakpoint before it): a run cancelled or timed out while the hooks run ends on such a checkpoint,
 * and so does one suspended by an `afterAgent` question. A breakpoint after a finish task is counted too, though its
 * hooks have passed: the safe side.
 */
private[agui] object AguiTurns:

  private val FinishSuffix = "/finish"

  /** Whether `nodeId` is an agent's finish node, by `ToolLoop.finishNode`: the root's or any handoff target's. */
  def isFinish(nodeId: String): Boolean =
    nodeId.endsWith(FinishSuffix) &&
      AgentId.of(nodeId.dropRight(FinishSuffix.length)).exists(id => ToolLoop.finishNode(id).value == nodeId)

  /**
   * Whether `checkpoint` holds a turn whose answer its `afterAgent` hooks have not passed yet: a frontier task on a
   * finish node, or one a finish task raised (a resumed `afterAgent` question re-running the hooks on its asked node),
   * or a parked continuation a finish task raised or that resumes at a finish node.
   */
  def unfinished(checkpoint: Checkpoint): Boolean =
    checkpoint.snapshot.frontier.exists(t => isFinish(t.nodeId) || t.originNode.exists(isFinish)) ||
      checkpoint.snapshot.parked.exists(p => isFinish(p.resumeNode) || isFinish(p.originNode))

  /**
   * Whether `suspension` holds an answer its hooks have not passed: an `afterAgent` question, or a breakpoint at a
   * finish node. For the result's messages, when no checkpoint can be read.
   */
  def holdsAnswer(suspension: Suspension): Boolean =
    suspension.middlewareQuestions.exists(_._2.hook == MiddlewareHook.AfterAgent) ||
      suspension.breakpoints.exists(b => isFinish(b._2.node.value))

  /**
   * `messages` without the unpassed answer: from the turn's last answer (an assistant message with no tool call, what
   * the finish reads) on, the user's own message and the turn's tool calls kept. With no such answer after the turn's
   * user message, everything after that user message is left out.
   */
  def withoutAnswer(messages: Vector[Message]): Vector[Message] =
    val user = messages.lastIndexWhere(_.isInstanceOf[UserMessage])
    val answer = messages.lastIndexWhere {
      case a: AssistantMessage => a.toolCalls.isEmpty
      case _                   => false
    }
    if answer > user then messages.take(answer)
    else if user >= 0 then messages.take(user + 1)
    else messages
