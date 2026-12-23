package org.llm4s.agent.agui

import org.llm4s.agent.graph.Checkpoint
import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

/**
 * Which part of a thread's state an AG-UI client may see (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * decision 5; RFC 0012 section 3): a function of the thread's checkpoint, set with [[AguiOptions.withStateView]]. The
 * application chooses it; nothing the client sends does (`RunAgentInput.state` is ignored). The default,
 * [[AguiStateView.none]], shows nothing, and no state event is sent then except the `{}` snapshot an interrupt ending
 * requires.
 *
 * With a view, [[AguiRun]] sends its value of the thread's latest checkpoint as `STATE_SNAPSHOT` after `RUN_STARTED` (a
 * new thread has none: its first value is a `STATE_SNAPSHOT` when the run first commits), then, as the run commits
 * checkpoints, a `STATE_DELTA` (an RFC 6902 patch, [[JsonPatch]]) whenever the value changes. The run's state ends at
 * the checkpoint the run ended on or, when the view does not show that one, at the newest before it that it shows,
 * however far the client lags: a slow client may skip states on the way, never the last. A checkpoint that holds an
 * answer the agent's `afterAgent` hooks (its output guardrails, a review that asks) have not passed yet is never given
 * to the view: the model step commits the answer before the finish runs them, and a run cancelled, timed out or
 * suspended there ends on that checkpoint. The checkpoint holds content (the messages, a middleware's keys): a view
 * that shows `messages` shows each committed step's messages as they commit, a blocked turn's earlier steps included,
 * where the closing `MESSAGES_SNAPSHOT` shows only what the thread keeps.
 *
 * `view` runs on [[AguiRun]]'s writer thread for the deltas, and on the calling thread for the opening snapshot and
 * when a suspended thread's interrupts are sent again; never on the run's listener. It must not block for long: the
 * client's frames wait behind it. A `Left` or a throw is logged (by class only) and skipped, and `Right(None)` shows
 * nothing for that checkpoint: the state of the checkpoint before it stands. Experimental: a member added later gets a
 * default (RFC 0012).
 */
@Experimental
trait AguiStateView:

  /** The state the client may see at `checkpoint`; `None` to show nothing for it. */
  def view(checkpoint: Checkpoint): Result[Option[ujson.Value]]

@Experimental
object AguiStateView:

  /** No state is shown: the default. */
  val none: AguiStateView = new AguiStateView:
    def view(checkpoint: Checkpoint): Result[Option[ujson.Value]] = Right(None)
    override def toString: String                                 = "AguiStateView.none"

  /** A view from a function. */
  def apply(f: Checkpoint => Result[Option[ujson.Value]]): AguiStateView = new AguiStateView:
    def view(checkpoint: Checkpoint): Result[Option[ujson.Value]] = f(checkpoint)

  /**
   * The state keys `ids`, as one object of each present key's stored JSON (`{id: value}`, the version left out); a key
   * the checkpoint does not hold is left out. Always a value, `{}` when none is present.
   */
  def keys(ids: String*): AguiStateView =
    val wanted = ids.distinct
    apply { checkpoint =>
      val state = checkpoint.snapshot.state
      Right(Some(ujson.Obj.from(wanted.flatMap(id => state.get(id).map(v => id -> ujson.copy(v.value))))))
    }
