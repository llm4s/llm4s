package org.llm4s.agent.graph.tool

import org.llm4s.annotation.Experimental
import org.llm4s.toolapi.{ IdempotencyKey, ToolCallInfo }

/**
 * One tool call to undo, as a tool's compensation receives it (#2454): the call that succeeded, the arguments it ran
 * with, the result it returned, and the key to send with the undo.
 *
 * A compensation is declared with [[AgentToolSpec.withCompensation]], or for a core `ToolFunction` with
 * `AgentTool.fromToolFunction(function, compensate)`. The agent records each successful call of such a tool, and
 * `Agent.compensate` runs the compensations of the thread's latest turn, newest call first. A compensation runs at
 * least once, never exactly once: a process that dies between the undo and its record runs it again, with the same
 * [[idempotencyKey]]. So an undo with an external side effect passes that key to the system it calls, as the original
 * call passes its own.
 *
 * Growth-prone: build it with `ToolCompensation(...)` and change it with the `with*` setters.
 *
 * @param call           the call being undone: its id and the idempotency key it ran with
 * @param arguments      the arguments the call ran with, as JSON - an approval's edit included
 * @param result         the call's result: its JSON, or the text of a result made of content parts
 * @param idempotencyKey the key of this undo: the same in every run of it, and different from the call's own key
 */
@Experimental
final case class ToolCompensation private (
  call: ToolCallInfo,
  arguments: ujson.Value,
  result: ujson.Value,
  idempotencyKey: IdempotencyKey
):
  def withCall(value: ToolCallInfo): ToolCompensation             = copy(call = value)
  def withArguments(value: ujson.Value): ToolCompensation         = copy(arguments = value)
  def withResult(value: ujson.Value): ToolCompensation            = copy(result = value)
  def withIdempotencyKey(value: IdempotencyKey): ToolCompensation = copy(idempotencyKey = value)

@Experimental
object ToolCompensation:

  /** Creates a [[ToolCompensation]]. */
  def apply(
    call: ToolCallInfo,
    arguments: ujson.Value,
    result: ujson.Value,
    idempotencyKey: IdempotencyKey
  ): ToolCompensation =
    new ToolCompensation(call, arguments, result, idempotencyKey)

  /**
   * The key of the undo of the call keyed `call`: `call` with `/compensate` appended. Derived, not random, so every
   * run of one undo - after a crash, or from a fork that copied the call's record - sends the same key.
   */
  def keyOf(call: IdempotencyKey): IdempotencyKey = IdempotencyKey(s"${call.asString}/compensate")
