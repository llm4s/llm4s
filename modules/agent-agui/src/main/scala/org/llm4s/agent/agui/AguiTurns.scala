package org.llm4s.agent.agui

import org.llm4s.agent.AgentStatus
import org.llm4s.agent.graph.{ Checkpoint, CheckpointStatus, RunOutcome }
import org.llm4s.agent.graph.toolloop.{ LoopKeys, StoredMessage, TurnOutcome, TurnState }
import org.llm4s.llmconnect.model.{ AssistantMessage, Message }

import scala.util.Try

/**
 * An answer the agent's `afterAgent` hooks (its output guardrails, a review that asks) have not passed: what no state
 * event and no `MESSAGES_SNAPSHOT` shows (design, decision 5, "As built"). Decided from the content, not from where
 * the graph stands.
 *
 * A turn's answer is the thread's trailing assistant message with no tool call: the model step stores it, and the
 * finish node reads it and runs the hooks. Two writes of the tool loop bracket that, each atomic with its commit: the
 * turn's input appends the user message and resets the `turn` key's outcome to none, and the finish, once every hook
 * passed, sets it to `Completed` or `Truncated` with the answer as it keeps it. So a trailing answer has passed
 * exactly when the turn's outcome is `Completed` or `Truncated`. The one exception is a turn a guardrail blocked: the
 * block retracts the turn (its messages and keys back to before it) but leaves the `turn` key with no outcome; its
 * closing checkpoint is `Failed` with `RunOutcome.Blocked` or `OutputInvalid`, which on a top-level thread only the
 * block writes (a delegated child's settlement can write `OutputInvalid` too, on the child's thread, which this stream
 * never reads), and the trailing answer there is an earlier turn's, which passed. Every other `Failed` closing is not taken as a retraction:
 * an abandon, a queue worker's stop or exhausted entry, and a delegated child's settlement all close the turn's tool
 * calls but keep its answer, with a `RunOutcome.Failed`; a block for another reason (a blank answer) writes one too,
 * and its earlier answer is then held back as well, on the safe side.
 *
 * What this does not see: an unpassed answer that a later turn has buried, after the application's own
 * `Agent.abandon` or a worker's settlement kept it as history; it is no longer trailing.
 *
 * Wherever a run stops (a cancel or a deadline while the hooks run, a breakpoint after the model step or before the
 * finish, an `afterAgent` question, a wrapper's question), the answer it stored has no passing outcome yet, whatever
 * node the graph is held at.
 */
private[agui] object AguiTurns:

  /** Whether `message` is an answer: an assistant message with no tool call. */
  private def isAnswer(message: Message): Boolean = message match
    case a: AssistantMessage => a.toolCalls.isEmpty
    case _                   => false

  /** The turn's outcome in `checkpoint`'s state; `None` when it has none or the key does not decode. */
  private def turnOutcome(checkpoint: Checkpoint): Option[TurnOutcome] =
    val key = LoopKeys.turn
    checkpoint.snapshot.state
      .get(key.id.value)
      .flatMap(v => key.stateVersion.upgrade(v.version, v.value).toOption)
      .flatMap(json => Try(upickle.default.read[TurnState](json)(using key.stateCodec)).toOption)
      .flatMap(_.outcome)

  /** Whether `checkpoint` closes a run a hook blocked, whose turn was retracted. */
  private def retracted(checkpoint: Checkpoint): Boolean =
    checkpoint.status == CheckpointStatus.Failed && checkpoint.outcome.exists {
      case RunOutcome.Blocked(_) | RunOutcome.OutputInvalid(_) => true
      case _                                                   => false
    }

  /** Whether `checkpoint`'s trailing answer, if any, has passed the hooks. */
  private def passed(checkpoint: Checkpoint): Boolean =
    retracted(checkpoint) || turnOutcome(checkpoint).exists {
      case TurnOutcome.Completed | TurnOutcome.Truncated => true
      case _                                             => false
    }

  /** Whether `checkpoint`'s messages end with an answer its hooks have not passed. */
  def unpassed(checkpoint: Checkpoint, messages: Vector[Message]): Boolean =
    messages.lastOption.exists(isAnswer) && !passed(checkpoint)

  /** [[unpassed]], reading the checkpoint's own messages; `true` when they do not decode, on the safe side. */
  def unpassed(checkpoint: Checkpoint): Boolean =
    stored(checkpoint).exists(_.forall(ms => unpassed(checkpoint, ms)))

  /**
   * Whether `checkpoint` belongs to a turn that has not ended, or closes one whose answer is held back ([[unpassed]]):
   * the state there is what the checkpoints before it show. A closing whose messages do not decode is not one, so a
   * thread that cannot be read is not searched past the turn.
   */
  def open(checkpoint: Checkpoint): Boolean = checkpoint.status match
    case CheckpointStatus.Running | CheckpointStatus.Suspended => true
    case _ => stored(checkpoint).exists(_.exists(ms => unpassed(checkpoint, ms)))

  /** The checkpoint's messages: `None` with no such key, `Some(None)` when they do not decode. */
  private def stored(checkpoint: Checkpoint): Option[Option[Vector[Message]]] =
    checkpoint.snapshot.state
      .get("messages")
      .map(v => Try(upickle.default.read[Vector[StoredMessage]](v.value)).toOption.map(_.map(_.message)))

  /** Whether the result's messages end with an answer its hooks passed: a completed turn's, or after a block. */
  def passed(status: AgentStatus): Boolean = status match
    case AgentStatus.Completed(_) | AgentStatus.Truncated(_) | AgentStatus.Blocked(_, _) => true
    case _                                                                               => false

  /** `messages` without a trailing answer: the user's message, the turn's tool calls and their results kept. */
  def withoutAnswer(messages: Vector[Message]): Vector[Message] =
    if messages.lastOption.exists(isAnswer) then messages.init else messages
