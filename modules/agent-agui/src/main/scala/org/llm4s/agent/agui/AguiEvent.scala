package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

/**
 * An AG-UI event, as `llm4s-agent-agui` writes it (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * decisions 2 to 6). [[toJson]] is the event's wire form, checked against the AG-UI 1.0 schema
 * (`https://ag-ui.com/spec/1.0/schema.json`): each object names its `type` and the fields its schema definition takes,
 * an optional field is left out rather than written `null`, and no `timestamp` is set. [[AguiSse.frame]] wraps it for
 * an SSE response.
 *
 * Ids are the client's or llm4s's own strings: `runId` on [[AguiEvent.RunStarted]] and [[AguiEvent.RunFinished]] is
 * the client's label, and `llm4sRunId` the llm4s run, sent as `metadata.llm4s.runId` when a run started (design,
 * decision 7).
 */
@Experimental
enum AguiEvent:

  /** Opens a run; `llm4sRunId` is `None` when no llm4s run starts. */
  case RunStarted(threadId: String, runId: String, llm4sRunId: Option[String])

  /** Closes a run that did not fail; `usage` is one entry per model (AG-UI `TokenUsage`), left out when empty. */
  case RunFinished(
    threadId: String,
    runId: String,
    result: Option[ujson.Value],
    outcome: AguiOutcome,
    usage: Vector[ujson.Obj]
  )

  /** Ends a run that failed; `code` is an `llm4s:*` code. */
  case RunError(message: String, code: Option[String])
  case TextMessageStart(messageId: String)
  case TextMessageContent(messageId: String, delta: String)
  case TextMessageEnd(messageId: String)
  case ReasoningStart(messageId: String)
  case ReasoningMessageStart(messageId: String)
  case ReasoningMessageContent(messageId: String, delta: String)
  case ReasoningMessageEnd(messageId: String)
  case ReasoningEnd(messageId: String)
  case ToolCallStart(toolCallId: String, toolCallName: String, parentMessageId: Option[String])
  case ToolCallArgs(toolCallId: String, delta: String)
  case ToolCallEnd(toolCallId: String)

  /** A tool's result; `isError` is sent as `metadata.llm4s.isError`, since AG-UI's event has no field for it. */
  case ToolCallResult(messageId: String, toolCallId: String, content: String, isError: Boolean)
  case StateSnapshot(snapshot: ujson.Value)

  /** An RFC 6902 patch, sent as the event's `delta`. */
  case StateDelta(patch: Vector[ujson.Obj])
  case MessagesSnapshot(messages: Vector[ujson.Obj])
  case Custom(name: String, value: ujson.Value)

  /** A durable llm4s event as it is, `source: "llm4s"`. */
  case Raw(event: ujson.Value)

  /** The AG-UI `type` of this event, such as `RUN_STARTED`. */
  def eventType: String = this match
    case _: RunStarted              => "RUN_STARTED"
    case _: RunFinished             => "RUN_FINISHED"
    case _: RunError                => "RUN_ERROR"
    case _: TextMessageStart        => "TEXT_MESSAGE_START"
    case _: TextMessageContent      => "TEXT_MESSAGE_CONTENT"
    case _: TextMessageEnd          => "TEXT_MESSAGE_END"
    case _: ReasoningStart          => "REASONING_START"
    case _: ReasoningMessageStart   => "REASONING_MESSAGE_START"
    case _: ReasoningMessageContent => "REASONING_MESSAGE_CONTENT"
    case _: ReasoningMessageEnd     => "REASONING_MESSAGE_END"
    case _: ReasoningEnd            => "REASONING_END"
    case _: ToolCallStart           => "TOOL_CALL_START"
    case _: ToolCallArgs            => "TOOL_CALL_ARGS"
    case _: ToolCallEnd             => "TOOL_CALL_END"
    case _: ToolCallResult          => "TOOL_CALL_RESULT"
    case _: StateSnapshot           => "STATE_SNAPSHOT"
    case _: StateDelta              => "STATE_DELTA"
    case _: MessagesSnapshot        => "MESSAGES_SNAPSHOT"
    case _: Custom                  => "CUSTOM"
    case _: Raw                     => "RAW"

  /** The event's AG-UI JSON. A fresh object on each call. */
  def toJson: ujson.Obj =
    val obj = ujson.Obj("type" -> eventType)
    this match
      case RunStarted(threadId, runId, llm4sRunId) =>
        obj("threadId") = threadId
        obj("runId") = runId
        obj("protocolVersion") = AguiEvent.ProtocolVersion
        llm4sRunId.foreach(id => obj("metadata") = ujson.Obj("llm4s" -> ujson.Obj("runId" -> id)))
      case RunFinished(threadId, runId, result, outcome, usage) =>
        obj("threadId") = threadId
        obj("runId") = runId
        result.filter(_ != ujson.Null).foreach(r => obj("result") = ujson.copy(r))
        obj("outcome") = outcome.toJson
        if usage.nonEmpty then obj("usage") = ujson.Arr.from(usage.map(ujson.copy))
        outcome match
          // an interrupt outcome has no field for them
          case AguiOutcome.ClientTools(ids, interrupts) if interrupts.nonEmpty =>
            obj("metadata") = ujson.Obj("llm4s" -> ujson.Obj("pendingToolCallIds" -> ujson.Arr.from(ids)))
          case _ => ()
      case RunError(message, code) =>
        obj("message") = message
        code.foreach(c => obj("code") = c)
      case TextMessageStart(id) =>
        obj("messageId") = id
        obj("role") = "assistant"
      case TextMessageContent(id, delta) =>
        obj("messageId") = id
        obj("delta") = delta
      case TextMessageEnd(id) => obj("messageId") = id
      case ReasoningStart(id) => obj("messageId") = id
      case ReasoningMessageStart(id) =>
        obj("messageId") = id
        obj("role") = "reasoning"
      case ReasoningMessageContent(id, delta) =>
        obj("messageId") = id
        obj("delta") = delta
      case ReasoningMessageEnd(id) => obj("messageId") = id
      case ReasoningEnd(id)        => obj("messageId") = id
      case ToolCallStart(id, name, parent) =>
        obj("toolCallId") = id
        obj("toolCallName") = name
        parent.foreach(p => obj("parentMessageId") = p)
      case ToolCallArgs(id, delta) =>
        obj("toolCallId") = id
        obj("delta") = delta
      case ToolCallEnd(id) => obj("toolCallId") = id
      case ToolCallResult(messageId, toolCallId, content, isError) =>
        obj("messageId") = messageId
        obj("toolCallId") = toolCallId
        obj("content") = content
        obj("role") = "tool"
        obj("metadata") = ujson.Obj("llm4s" -> ujson.Obj("isError" -> isError))
      case StateSnapshot(snapshot) => obj("snapshot") = ujson.copy(snapshot)
      case StateDelta(patch)       => obj("delta") = ujson.Arr.from(patch.map(ujson.copy))
      case MessagesSnapshot(msgs)  => obj("messages") = ujson.Arr.from(msgs.map(ujson.copy))
      case Custom(name, value) =>
        obj("name") = name
        obj("value") = ujson.copy(value)
      case Raw(event) =>
        obj("event") = ujson.copy(event)
        obj("source") = "llm4s"
    obj

@Experimental
object AguiEvent:

  /** The AG-UI protocol version the module speaks, sent on `RUN_STARTED`. */
  val ProtocolVersion: String = "1.0"

/**
 * Why a run ended, as `RUN_FINISHED.outcome` says it: `success`, `interrupt` with at least one [[AguiInterrupt]], or
 * `cancelled`.
 */
@Experimental
enum AguiOutcome:
  case Success
  case Interrupt(interrupts: Vector[AguiInterrupt])

  /**
   * The run waits on the client to run the tool calls `pendingToolCallIds`, in the order they were made (RFC 0017): a
   * `success` that names them. With `interrupts`, approvals or questions pending beside them, an `interrupt`, and the
   * ids are in the event's `metadata.llm4s.pendingToolCallIds`, since AG-UI's interrupt outcome has no field for them.
   */
  case ClientTools(pendingToolCallIds: Vector[String], interrupts: Vector[AguiInterrupt])
  case Cancelled

  /** The outcome's AG-UI JSON. */
  def toJson: ujson.Obj = this match
    case Success       => ujson.Obj("type" -> "success")
    case Interrupt(is) => ujson.Obj("type" -> "interrupt", "interrupts" -> ujson.Arr.from(is.map(_.toJson)))
    case ClientTools(ids, Vector()) => ujson.Obj("type" -> "success", "pendingToolCallIds" -> ujson.Arr.from(ids))
    case ClientTools(_, is)         => Interrupt(is).toJson
    case Cancelled                  => ujson.Obj("type" -> "cancelled")
