package org.llm4s.agent.graph.toolloop

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ StateKey, StateUpdate, ThreadState }
import org.llm4s.agent.graph.tool.{ AgentTool, ToolCompensation, ToolContent }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.llmconnect.model.{ ContentPart, ToolCallId }
import org.llm4s.syntax.toResult
import org.llm4s.toolapi.{ IdempotencyKey, ToolCallInfo }
import org.llm4s.types.Result
import upickle.default.ReadWriter

import scala.util.Try

/**
 * Where a recorded call's compensation stands (#2454): not yet run, run and recorded as done, or run and failed with
 * the compensation's message. A failed one runs again at the next `Agent.compensate`.
 */
@Experimental
enum CompensationStatus derives ReadWriter:
  case Pending
  case Compensated
  case Failed(message: String)

/**
 * One successful call of a tool that declares a compensation (`AgentToolSpec.withCompensation`), as the loop records
 * it in the thread with the call's commit (#2454): what `Agent.compensate` needs to undo it, and how far that got.
 *
 * Growth-prone: built only by the loop; change one with the `with*` setters.
 *
 * @param agent          the agent whose tool ran the call
 * @param tool           the tool's name
 * @param toolCallId     the id the model gave the call
 * @param idempotencyKey the key the call ran with; its undo runs with `ToolCompensation.keyOf` of it
 * @param arguments      the arguments the call ran with, as JSON - an approval's edit included
 * @param result         the call's result: its JSON, or the text of a result made of content parts
 * @param status         whether the call has been compensated
 */
@Experimental
final case class CompensationRecord private (
  agent: AgentId,
  tool: String,
  toolCallId: ToolCallId,
  idempotencyKey: IdempotencyKey,
  arguments: ujson.Value,
  result: ujson.Value,
  status: CompensationStatus
) derives ReadWriter:
  def withStatus(value: CompensationStatus): CompensationRecord = copy(status = value)

  /** What the tool's compensation receives for this call. */
  def compensation: ToolCompensation =
    ToolCompensation(
      ToolCallInfo(toolCallId, idempotencyKey),
      arguments,
      result,
      ToolCompensation.keyOf(idempotencyKey)
    )

@Experimental
object CompensationRecord:
  private[agent] def apply(
    agent: AgentId,
    tool: String,
    toolCallId: ToolCallId,
    idempotencyKey: IdempotencyKey,
    arguments: ujson.Value,
    result: ujson.Value
  ): CompensationRecord =
    new CompensationRecord(agent, tool, toolCallId, idempotencyKey, arguments, result, CompensationStatus.Pending)

/** An update to [[Compensations.journal]]. */
private[agent] enum CompensationUpdate derives ReadWriter:
  /** A call that succeeded: appended, `Pending`. */
  case Recorded(record: CompensationRecord)

  /** The compensation of the call keyed `key` ran: its record takes `status`. */
  case Settled(key: IdempotencyKey, status: CompensationStatus)

/** The compensation journal (#2454): the key, and running one record's compensation. */
private[agent] object Compensations:

  /**
   * The successful calls of the thread's latest turn whose tool declares a compensation, in commit order. The loop
   * owns it: a call's record commits with the call's result, so a call whose result is stored is recorded, and one
   * cut short is not. The input clears it as a turn starts - also a turn it refuses, by an admission's block, a
   * `beforeAgent` `Left` or a blank query, so a refused turn never leaves the turn before it to be compensated; an
   * output Block's retraction leaves it, since a blocked turn's effects outlive its state. A run that stops at its
   * input having committed nothing is cleared of it when it is abandoned or settled instead. Clearing removes the
   * key ([[cleared]]), it does not store an empty journal: the key is part of the graph only when a tool of the
   * family declares a compensation, and a thread that holds a value for it does not restore into a family with none.
   */
  val journal: StateKey[Vector[CompensationRecord], CompensationUpdate] =
    StateKey[Vector[CompensationRecord], CompensationUpdate]("compensations", Vector.empty)((records, update) =>
      Right(update match
        case CompensationUpdate.Recorded(record) => records :+ record
        case CompensationUpdate.Settled(key, status) =>
          records.map(r => if r.idempotencyKey == key then r.withStatus(status) else r)
      ): Result[Vector[CompensationRecord]]
    )

  /** The update that clears `state`'s journal: its key removed, and nothing for a thread that holds none. */
  def cleared(state: ThreadState): StateUpdate =
    if state.isSet(journal) then StateUpdate.remove(journal) else StateUpdate.empty

  /** The record of `tool`'s successful call, or `None` when the tool declares no compensation. */
  def recorded(
    agent: AgentId,
    tool: AgentTool[?],
    callId: ToolCallId,
    key: IdempotencyKey,
    arguments: ujson.Value,
    content: ToolContent
  ): Option[CompensationUpdate] =
    Option.when(tool.spec.compensation.isDefined) {
      val result = content match
        case ToolContent.Json(value)  => value
        case ToolContent.Parts(parts) => ujson.Str(ContentPart.text(parts))
      CompensationUpdate.Recorded(CompensationRecord(agent, tool.spec.name, callId, key, arguments, result))
    }

  /**
   * Runs `tool`'s compensation of `record`: `Right` once it undid the call, `Left` with why not - the tool no longer
   * declares one, the arguments no longer decode, or the compensation returned `Left` or threw. A thrown interrupt is
   * `Left(CancelledError)`, with the flag set again.
   */
  def undo[A](tool: AgentTool[A], record: CompensationRecord): Result[Unit] =
    tool.spec.compensation match
      case None =>
        Left(ValidationError("compensation", s"tool '${record.tool}' no longer declares a compensation"))
      case Some(compensate) =>
        CancelledError.attempt(s"compensation of tool ${record.tool}") {
          Try(upickle.default.read[A](record.arguments)(using tool.spec.codec)).toResult
            .flatMap(args => Try(compensate(args, record.compensation)).toResult.flatten)
        }
