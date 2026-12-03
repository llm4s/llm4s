package org.llm4s.agent.graph

import org.llm4s.annotation.Experimental
import upickle.default.ReadWriter

/**
 * Where a static breakpoint holds a task: before its node runs, or after it ran.
 *
 * A run's [[RunConfig.interruptBefore]] and [[RunConfig.interruptAfter]] name the nodes. A task held
 * before its node runs has done nothing; once its interrupt is answered it runs, and that breakpoint
 * does not hold it again. A task held after its node ran has its update committed, so the state shows
 * what it did, but its routes, static edges and join arrivals wait: once its interrupt is answered they
 * are made, without running the node again. Either way the held task is parked like a task that
 * suspended - one interrupt per task, keyed by its task id - and the run pauses at the end of the
 * superstep, so breakpoints and typed interrupts are answered together, any non-empty subset at a time.
 */
@Experimental
enum BreakpointPhase derives ReadWriter:
  case Before
  case After

/**
 * The answers to a task a static breakpoint holds ([[BreakpointPhase]]), given to [[CompiledGraph.resume]] and
 * [[GraphRuntime.resume]] by its interrupt id:
 *
 *  - [[proceed]] continues it: held before, its node runs with the input it was held with; held after, its
 *    routes, static edges and join arrivals are made.
 *  - [[skip]] passes over it: its node does not run (held before), or the routes it returned are dropped (held
 *    after, its update stays committed). Either way it counts as completed: its node's static edges and its join
 *    arrivals are made, so a barrier waiting for it is not left waiting.
 *  - [[edit]] runs a task held before with another input, which must decode with its node's input codec. A task
 *    held after already ran, so it is not edited: change what it wrote with [[GraphRuntime.updateState]].
 *
 * A skip or an edit commits no event of its own: the run's `RunResumed` names the interrupts it skipped and
 * edited ([[RunResumedDetails]]), never the edited input. An agent's graph takes only [[proceed]]: skipping a
 * model or tool step would leave the conversation without its reply, so an agent continues or rejects a step
 * with its own answers ([[org.llm4s.agent.AgentResult]]). Any answer that is not one of these is refused with
 * [[GraphError.InvalidResume]], the thread unchanged.
 */
@Experimental
object Breakpoint:

  /** Continues a held task: JSON `null`. */
  val proceed: ujson.Value = ujson.Null

  /** Passes over a held task: its node does not run, or its routes are dropped. */
  def skip: ujson.Value = ujson.Obj(Tag -> SkipTag)

  /** Runs a task held before it ran with `input`, as its node's input codec writes it. */
  def edit(input: ujson.Value): ujson.Value = ujson.Obj(Tag -> EditTag, InputField -> input)

  /** Runs a task of `node` held before it ran with `input`, written with the node's codec. */
  def edit[A](node: NodeRef[A], input: A): ujson.Value =
    edit(upickle.default.writeJs(input)(using node.codec))

  private val Tag        = "breakpoint"
  private val SkipTag    = "skip"
  private val EditTag    = "edit"
  private val InputField = "input"

  /** A breakpoint answer, read from its JSON. */
  private[graph] enum Answer:
    case Proceed
    case Skip
    case Edit(input: ujson.Value)

  /** `json` as a breakpoint answer, or `None` if it is not one. */
  private[graph] def read(json: ujson.Value): Option[Answer] =
    json match
      case ujson.Null => Some(Answer.Proceed)
      case ujson.Obj(fields) =>
        (fields.get(Tag), fields.keySet.toSet) match
          case (Some(ujson.Str(SkipTag)), keys) if keys == Set(Tag) => Some(Answer.Skip)
          case (Some(ujson.Str(EditTag)), keys) if keys == Set(Tag, InputField) =>
            Some(Answer.Edit(fields(InputField)))
          case _ => None
      case _ => None
