package org.llm4s.agent.graph.toolloop

import org.llm4s.annotation.Experimental
import org.llm4s.agent.graph.{ SchemaVersion, StateKey }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, ContentPart, Message, ToolCallId, ToolMessage, UserMessage }
import org.llm4s.types.Result
import upickle.default.ReadWriter

/**
 * A conversation message with a stable, graph-owned id. Core [[org.llm4s.llmconnect.model.Message]] stays id-free; ids exist
 * so operations can name the message they change, and are derived from the task that wrote the
 * message so a re-run produces the same ids.
 */
@Experimental
final case class StoredMessage(id: String, message: Message) derives ReadWriter

/** An operation on the message history, applied to the committed value in commit order. */
@Experimental
enum MessageUpdate derives ReadWriter:
  case Append(message: StoredMessage)
  case Replace(id: String, message: StoredMessage)
  case RemoveThrough(id: String)

  /**
   * Removes the message `id` and every message after it: a turn's writes - the user input, the assistant messages, the
   * tool calls and results, and the answer all come after the turn's user message. An output guardrail's
   * Block commits it for the blocked turn, so no blocked content is kept and the next turn continues from the
   * history before it. `RemoveThrough` is the opposite cut, dropping history *up to* a message.
   */
  case RemoveTurn(id: String)

  /**
   * Replaces one tool call's arguments in an assistant message - an edited approval. An operation
   * rather than a whole-message `Replace`, so two edits to calls of one message in the same
   * superstep both apply instead of the later overwriting the earlier.
   */
  case EditToolCall(messageId: String, toolCallId: ToolCallId, arguments: ujson.Value)

@Experimental
object Messages:

  /**
   * The conversation, as a typed state key. Every update is checked against the current history.
   *
   * Version 2 (#1913): a user or tool message may carry content parts. Version-1 JSON is valid
   * version 2 - core's `Message` reader takes the old string shape as one text part - so the step is
   * the identity; the version is what makes an older runtime refuse a value that may hold parts.
   */
  val key: StateKey[Vector[StoredMessage], MessageUpdate] =
    StateKey[Vector[StoredMessage], MessageUpdate]("messages", Vector.empty)(apply)
      .withStateVersion(SchemaVersion(2)(1 -> Right.apply))
      .withUpdateVersion(SchemaVersion(2)(1 -> Right.apply))

  /**
   * The most inline media bytes a thread's messages hold, in total: 20 MiB, four inline parts at
   * `ContentPart.MaxInlineBytes`. Each part and each tool result is bounded on its own, but a thread
   * gains messages turn after turn and every checkpoint copies them all, so the history is bounded
   * too. When a message appended (or replaced) would take the history past the bound, the **oldest** inline media
   * in the history is replaced first, message by message, by a text part naming what was removed, and the incoming
   * message's own media only if that is not enough (#3142): a screenshot or vision loop keeps the image it is looking
   * at, not the first ones it saw. A total update, so no run fails for it, whatever wrote the media - a tool, a
   * caller's imported history, a batch of results that each fit on their own. Each eviction is logged at WARN with
   * the message ids and the bytes freed. Evicted media is gone for good: an output Block's `RemoveTurn` that later
   * retracts the turn does not restore it.
   */
  val MaxInlineBytes: Long = 4L * ContentPart.MaxInlineBytes

  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.agent.graph.toolloop.Messages")

  /**
   * `history` and `incoming`, with inline media evicted - oldest message first, `incoming` last - as far as they
   * would together be over [[MaxInlineBytes]].
   */
  private[toolloop] def admitted(
    history: Vector[StoredMessage],
    incoming: StoredMessage
  ): (Vector[StoredMessage], StoredMessage) =
    val excess = (history :+ incoming).map(m => inlineBytes(m.message)).sum - MaxInlineBytes
    if excess <= 0 then (history, incoming)
    else
      val (evicted, freed, changed) =
        (history :+ incoming).foldLeft((Vector.empty[StoredMessage], 0L, Vector.empty[String])) {
          case ((done, freed, changed), m) =>
            if freed >= excess then (done :+ m, freed, changed)
            else
              val (parts, got) = InlineMediaEviction.evict(partsOf(m.message), excess - freed, MaxInlineBytes)
              if got == 0 then (done :+ m, freed, changed)
              else (done :+ m.copy(message = withParts(m.message, parts)), freed + got, changed :+ m.id)
        }
      if changed.nonEmpty then
        logger.warn(
          s"Thread inline media over $MaxInlineBytes bytes: evicted $freed bytes from message(s) " +
            s"${changed.mkString(", ")}, oldest first"
        )
      (evicted.init, evicted.last)

  private def partsOf(message: Message): Vector[ContentPart] = message match
    case u: UserMessage => u.parts.toVector
    case t: ToolMessage => t.parts.toVector
    case _              => Vector.empty

  private def withParts(message: Message, parts: Vector[ContentPart]): Message = message match
    case u: UserMessage => u.withParts(parts)
    case t: ToolMessage => t.withParts(parts)
    case other          => other

  private def inlineBytes(message: Message): Long = ContentPart.inlineBytes(partsOf(message))

  private def apply(history: Vector[StoredMessage], update: MessageUpdate): Result[Vector[StoredMessage]] =
    def indexOf(id: String) =
      Some(history.indexWhere(_.id == id)).filter(_ >= 0).toRight(ValidationError("messages", s"no message '$id'"))
    update match
      case MessageUpdate.Append(message) =>
        if history.exists(_.id == message.id) then
          Left(ValidationError("messages", s"message '${message.id}' already exists"))
        else
          val (kept, appended) = admitted(history, message)
          Right(kept :+ appended)
      case MessageUpdate.Replace(id, message) =>
        indexOf(id).map { i =>
          val (others, replaced) = admitted(history.patch(i, Nil, 1), message)
          others.patch(i, Vector(replaced), 0)
        }
      case MessageUpdate.RemoveThrough(id) =>
        indexOf(id).map(i => history.drop(i + 1))
      case MessageUpdate.RemoveTurn(id) =>
        indexOf(id).map(i => history.take(i))
      case MessageUpdate.EditToolCall(messageId, toolCallId, arguments) =>
        indexOf(messageId).flatMap { i =>
          history(i).message match
            case assistant: AssistantMessage if assistant.toolCalls.exists(_.id == toolCallId) =>
              val edited = assistant.toolCalls.map(c => if c.id == toolCallId then c.withArguments(arguments) else c)
              Right(history.updated(i, history(i).copy(message = assistant.withToolCalls(edited))))
            case _ => Left(ValidationError("messages", s"message '$messageId' has no tool call '$toolCallId'"))
        }
