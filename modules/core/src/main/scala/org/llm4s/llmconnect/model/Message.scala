package org.llm4s.llmconnect.model

import org.llm4s.annotation.Stable
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import upickle.default.{ macroRW, read, readwriter, write, ReadWriter => RW }

/**
 * A single turn in an LLM conversation.
 *
 * Conversations are sequences of `Message` values passed to [[org.llm4s.llmconnect.LLMClient]].
 * Each concrete subtype corresponds to one participant role:
 * [[UserMessage]], [[SystemMessage]], [[AssistantMessage]], [[ToolMessage]].
 *
 * A [[UserMessage]] and a [[ToolMessage]] carry [[ContentPart]]s - text, images and documents;
 * a [[SystemMessage]] and an [[AssistantMessage]] carry text. `content` is a message's text: for
 * a user or tool message, its text parts joined by newlines, so `""` for one that is all media.
 * Use [[validate]] or the smart constructors on the [[Message]] companion to ensure a message has
 * content. `AssistantMessage.content` returns `""` rather than `null` when the LLM response
 * contains only tool calls and no text.
 */
@Stable
sealed trait Message {
  def role: MessageRole
  def content: String

  override def toString: String = s"$role: $content"

  /**
   * Validates that this message satisfies its role-specific content constraints.
   *
   * Returns `Left(ValidationError)` when `content` is blank; `AssistantMessage`
   * additionally requires at least one of `content` or `toolCalls` to be present.
   */
  def validate: Result[Message] =
    if (content.trim.isEmpty) {
      Left(ValidationError("content", s"$role message content cannot be empty"))
    } else {
      Right(this)
    }
}

/**
 * Companion object providing smart constructors and conversation-level validation.
 *
 * The smart constructors (`system`, `user`, `assistant`, `tool`) return
 * `Left(ValidationError)` on blank content so callers get typed errors instead
 * of runtime exceptions. Prefer these over the case-class constructors in
 * application code; use case-class constructors directly only in tests or when
 * content is guaranteed non-blank.
 */
object Message {

  // An assistant message is written flat, as the other roles are: `content` (left out when the model
  // produced only tool calls), `toolCalls`, and `thinking` and `thinkingBinding` when present. Until
  // #2809 it was nested under `data` with its text under `contentOpt`; that shape is still read, so a
  // stored checkpoint or conversation loads. ThinkingReplay's fingerprint has its own encoding, so the
  // bindings made before the change stay valid.
  //
  // A user or tool message whose parts are one Text is written as `content`, the shape it had before
  // parts (#1913), and any other as `parts`; both are read. So JSON written before parts reads, and
  // a text-only conversation serialises as it did - which keeps every ThinkingReplay binding, a
  // digest of this JSON, made before the change valid.
  private[model] def partsJson(parts: Seq[ContentPart], obj: ujson.Obj): ujson.Obj = {
    parts match {
      case Seq(ContentPart.Text(text)) => obj("content") = text
      case _                           => obj("parts") = ujson.read(write(parts))
    }
    obj
  }

  private[model] def readParts(obj: collection.Map[String, ujson.Value]): Vector[ContentPart] =
    obj.get("parts") match {
      case Some(parts) => read[Vector[ContentPart]](parts)
      case None        => Vector(ContentPart.Text(obj("content").str))
    }

  implicit val rw: RW[Message] = readwriter[ujson.Value].bimap[Message](
    {
      case um: UserMessage   => partsJson(um.parts, ujson.Obj("type" -> ujson.Str("user")))
      case sm: SystemMessage => ujson.Obj("type" -> ujson.Str("system"), "content" -> ujson.Str(sm.content))
      case am: AssistantMessage =>
        val obj = ujson.Obj("type" -> ujson.Str("assistant"))
        AssistantMessage.fields(am).value.foreach { case (key, value) => obj(key) = value }
        obj
      case tm: ToolMessage =>
        partsJson(tm.parts, ujson.Obj("type" -> ujson.Str("tool"), "toolCallId" -> ujson.Str(tm.toolCallId.asString)))
    },
    json => {
      val obj = json.obj
      obj("type").str match {
        case "user"   => UserMessage(readParts(obj))
        case "system" => SystemMessage(obj("content").str)
        // nested under "data" until #2809, flat since: both are read
        case "assistant" => read[AssistantMessage](obj.getOrElse("data", json))
        case "tool"      => ToolMessage(readParts(obj), ToolCallId(obj("toolCallId").str))
      }
    }
  )

  /** Whether any of `messages` carries an image or a document. */
  def hasMedia(messages: Seq[Message]): Boolean = {
    // a null part (or parts) is not plain text either: such a conversation goes to a client whose checks refuse it
    def media(parts: Seq[ContentPart]) = parts == null || parts.exists(p => p == null || ContentPart.isMedia(p))
    messages.exists {
      case um: UserMessage => media(um.parts)
      case tm: ToolMessage => media(tm.parts)
      case _               => false
    }
  }

  /**
   * `message`'s text with each media part named by its kind in place (`see [image (url, image/png)]`): for code
   * that keeps a message as text - a memory, an export - which must not let its media vanish without a trace.
   * Never the bytes. A system or assistant message is its `content`.
   */
  private[llm4s] def textWithMedia(message: Message): String = message match {
    case um: UserMessage => describe(um.parts)
    case tm: ToolMessage => describe(tm.parts)
    case other           => other.content
  }

  /** A message's content with each media part named by its kind, for `toString`. */
  private[model] def describe(parts: Seq[ContentPart]): String =
    if (parts == null) "[null parts]"
    else
      parts
        .map {
          case ContentPart.Text(text) => text
          case null                   => "[null part]"
          case media                  => s"[${media.kind}]"
        }
        .mkString(" ")

  /** Whether `parts` has content: at least one part that is media or non-blank text, and no null part. */
  private[llm4s] def hasContent(parts: Seq[ContentPart]): Boolean =
    parts != null && !parts.contains(null) && parts.exists {
      case ContentPart.Text(text) => text.trim.nonEmpty
      case _                      => true
    }

  /**
   * Validates structural consistency of a full conversation.
   *
   * Three checks are applied in order and all failures are collected before
   * returning, so callers see every problem in a single pass:
   *  1. Each message satisfies its individual [[Message.validate]] constraint.
   *  2. Conversation-flow rules: system messages only at the start; tool messages
   *     must be preceded by an assistant message that requested the matching tool call.
   *  3. Tool-call/response pairing: every tool call in an assistant message must
   *     have exactly one [[ToolMessage]] response with a matching `toolCallId`, and
   *     vice-versa.
   *
   * An empty `messages` list is considered valid.
   *
   * @param messages Messages in conversation order (oldest first).
   * @return `Right(())` when all checks pass; `Left(ValidationError)` with all
   *         violations listed in `error.violations` when any check fails.
   */
  def validateConversation(messages: Seq[Message]): Result[Unit] = {
    if (messages.isEmpty) {
      return Right(())
    }

    val validationErrors = scala.collection.mutable.ListBuffer[String]()

    // Validate individual messages first
    messages.zipWithIndex.foreach { case (message, index) =>
      message.validate match {
        case Left(error) => validationErrors += s"Message $index: ${error.formatted}"
        case Right(_)    => // OK
      }
    }

    // Validate conversation flow rules
    validationErrors ++= validateConversationFlow(messages)

    // Validate tool call consistency
    validationErrors ++= validateToolCallConsistency(messages)

    if (validationErrors.nonEmpty) {
      Left(
        ValidationError("conversation", validationErrors.toList)
      )
    } else {
      Right(())
    }
  }

  /**
   * Validates conversation flow rules
   */
  private def validateConversationFlow(messages: Seq[Message]): List[String] = {
    val errors = scala.collection.mutable.ListBuffer[String]()

    messages.zipWithIndex.foreach { case (message, index) =>
      message match {
        case _: SystemMessage =>
          // System messages belong at the start: any number of them may lead, as a system prompt followed by history
          // digests does, and every client sends each one (#4148). One after the conversation has begun is refused
          // when another system message leads, as before; a lone one stays accepted, as it always was.
          val before = messages.take(index)
          if (before.exists(_.isInstanceOf[SystemMessage]) && before.exists(m => !m.isInstanceOf[SystemMessage])) {
            errors += s"System message at index $index follows a non-system message - system messages belong at the start"
          }

        case toolMsg: ToolMessage =>
          // Tool messages must follow assistant messages with tool calls
          // Multiple consecutive tool messages are allowed if they belong to the same batch of tool calls
          if (index == 0) {
            errors += "Tool messages cannot be the first message in a conversation"
          } else {
            // Find the most recent AssistantMessage with tool calls before this ToolMessage
            val previousMessages = messages.take(index).reverse
            val recentAssistantWithToolCalls = previousMessages.collectFirst {
              case am: AssistantMessage if am.toolCalls.nonEmpty => am
            }

            recentAssistantWithToolCalls match {
              case Some(assistantMsg) =>
                // Check if this tool message's ID matches one of the tool calls
                if (!assistantMsg.toolCalls.exists(_.id == toolMsg.toolCallId)) {
                  errors += s"Tool message at index $index with call ID '${toolMsg.toolCallId}' does not match any tool calls from recent assistant message"
                }
              case None =>
                errors += s"Tool message at index $index must have an assistant message with tool calls before it"
            }
          }

        case _: UserMessage =>
        // User messages are generally always valid in any position

        case _: AssistantMessage =>
        // Assistant messages are generally always valid in any position
      }
    }

    errors.toList
  }

  /**
   * Validates tool call consistency
   */
  private def validateToolCallConsistency(messages: Seq[Message]): List[String] = {
    val errors = scala.collection.mutable.ListBuffer[String]()

    // Collect all tool calls and their responses
    val toolCalls     = scala.collection.mutable.Map[ToolCallId, (AssistantMessage, Int)]()
    val toolResponses = scala.collection.mutable.Map[ToolCallId, (ToolMessage, Int)]()

    messages.zipWithIndex.foreach { case (message, index) =>
      message match {
        case assistantMsg: AssistantMessage =>
          assistantMsg.toolCalls.foreach(toolCall => toolCalls.put(toolCall.id, (assistantMsg, index)))

        case toolMsg: ToolMessage =>
          toolResponses.put(toolMsg.toolCallId, (toolMsg, index))

        case _ => // Other message types don't affect tool call consistency
      }
    }

    // Each call has exactly one response: two results answering the same call (the latest assistant message before
    // them that made it) are refused: which of the two a provider reads is not defined (#4148). A provider may reuse a call id in a
    // later message, so a result is matched to its own call, not to every call with its id.
    messages.zipWithIndex
      .collect { case (toolMsg: ToolMessage, index) =>
        val owner = messages.take(index).lastIndexWhere {
          case a: AssistantMessage => a.toolCalls.exists(_.id == toolMsg.toolCallId)
          case _                   => false
        }
        (owner, toolMsg.toolCallId) -> index
      }
      .groupBy(_._1)
      .toSeq
      .collect { case ((owner, id), answers) if owner >= 0 && answers.size > 1 => (owner, id, answers.map(_._2)) }
      .sortBy(_._1)
      .foreach { case (owner, id, at) =>
        errors += s"Tool call '$id' at $owner has ${at.size} tool responses, at messages ${at.mkString(", ")}; it must have exactly one"
      }

    // Check for tool calls without responses
    toolCalls.foreach { case (toolCallId, (assistantMsg, assistantIndex)) =>
      if (!toolResponses.contains(toolCallId)) {
        errors += s"Tool call '$toolCallId' at $assistantIndex has no corresponding tool response; Message: $assistantMsg"
      }
    }

    // Check for tool responses without calls
    toolResponses.foreach { case (toolCallId, (toolMsg, toolIndex)) =>
      if (!toolCalls.contains(toolCallId)) {
        errors += s"Tool response at message $toolIndex references unknown tool call '$toolCallId'; Message: $toolMsg"
      }
    }

    errors.toList
  }

  // Individual message constructors with validation
  def system(content: String): Result[SystemMessage] =
    if (content.trim.isEmpty) {
      Left(ValidationError("content", "System message content cannot be empty"))
    } else {
      Right(SystemMessage(content = content))
    }

  def user(content: String): Result[UserMessage] =
    if (content.trim.isEmpty) {
      Left(ValidationError("content", "User message content cannot be empty"))
    } else {
      Right(UserMessage(content = content))
    }

  def assistant(content: String, toolCalls: Seq[ToolCall] = Seq.empty): Result[AssistantMessage] =
    if (content.trim.isEmpty && toolCalls.isEmpty) {
      Left(
        ValidationError("content", "Assistant message must have either content or tool calls")
      )
    } else {
      Right(AssistantMessage(content, toolCalls))
    }

  def tool(content: String, toolCallId: ToolCallId): Result[ToolMessage] =
    if (content.trim.isEmpty) {
      Left(ValidationError("content", "Tool message content cannot be empty"))
    } else if (toolCallId.asString.trim.isEmpty) {
      Left(ValidationError("toolCallId", "Tool call ID cannot be empty"))
    } else {
      Right(ToolMessage(content = content, toolCallId = toolCallId))
    }
}

/**
 * Identifies the participant that authored a [[Message]].
 *
 * Maps directly to the `role` field in provider API payloads.
 * The string representation returned by `toString` is the lowercase name
 * forwarded verbatim to the provider (e.g. `"user"`, `"assistant"`).
 *
 * A Scala 3 `enum`, as the sum types of this package are when every case is a plain value or plain data
 * ([[FinishReason]], [[ServiceTier]], [[ThinkingBlock]], [[RequestAdjustment]]). The ones that stay a `sealed trait`
 * need what an `enum` case cannot have: [[Thinking.Budget]] a constructor only its validating factory may call,
 * [[ResponseFormat.JsonSchema]] the private `copy` and setters of a growth-safe type, and [[ReasoningEffort]] its own
 * ordered `values: Seq`, where an `enum`'s is an `Array`.
 */
@Stable
enum MessageRole(val name: String) {
  case System    extends MessageRole("system")
  case User      extends MessageRole("user")
  case Assistant extends MessageRole("assistant")
  case Tool      extends MessageRole("tool")

  override def toString: String = name
}

/**
 * A user message: text, images and documents, as [[ContentPart]]s.
 *
 * `UserMessage(text)` is the one-part message. A provider that cannot send one of the parts fails
 * the request with an [[org.llm4s.error.UnsupportedContentPartError]].
 *
 * '''Not a case class, on purpose.''' It has no extractor, so `case UserMessage(content) =>` does not
 * compile: before content parts that pattern bound the text, and an extractor of the parts would
 * have kept code compiling that used the binder only in a string - and so sent `Vector(Text(...))`
 * as the text, or silently dropped the media. Match the type, `case u: UserMessage`, and read
 * `u.content` (the text) or `u.parts`. Equality is by parts.
 *
 * @param parts the message's content, in order.
 */
@Stable
final class UserMessage(val parts: Seq[ContentPart]) extends Message with Serializable {
  val role: MessageRole = MessageRole.User

  /** This message with `parts` instead. */
  def withParts(parts: Seq[ContentPart]): UserMessage = new UserMessage(parts)

  override def equals(other: Any): Boolean = other match {
    case that: UserMessage => parts == that.parts
    case _                 => false
  }

  override def hashCode: Int = ("UserMessage", parts).hashCode

  /** The message's text parts, joined by newlines; `""` when it is all media. */
  def content: String = ContentPart.text(parts)

  override def toString: String = s"$role: ${Message.describe(parts)}"

  override def validate: Result[Message] =
    if (Message.hasContent(parts)) Right(this)
    else Left(ValidationError("content", s"$role message content cannot be empty"))
}

object UserMessage {

  /** A user message of `parts`. */
  def apply(parts: Seq[ContentPart]): UserMessage = new UserMessage(parts)

  /** A user message of one text part. */
  def apply(content: String): UserMessage = new UserMessage(Vector(ContentPart.Text(content)))

  implicit val rw: RW[UserMessage] = readwriter[ujson.Value].bimap[UserMessage](
    um => Message.partsJson(um.parts, ujson.Obj()),
    json => UserMessage(Message.readParts(json.obj))
  )
}

/**
 * Represents a system message, which is typically used to set context or instructions for the LLM.
 *
 * A system prompt provides the foundational instructions and behavioral guidelines that shape how the
 * LLM should respond to a user request, including its personality, capabilities, constraints, and communication style.
 * It acts as the model's "operating manual," establishing context about what it should and shouldn't do,
 * how to handle various scenarios, and what information it has access to.
 *
 * @param content Content of the system message.
 */
@Stable
final case class SystemMessage private (content: String) extends Message {
  val role: MessageRole = MessageRole.System

  /** Sets the content. */
  def withContent(content: String): SystemMessage = copy(content = content)
}

object SystemMessage {

  /** Creates a [[SystemMessage]] of `content`. */
  def apply(content: String): SystemMessage = new SystemMessage(content)

  implicit val rw: RW[SystemMessage] = macroRW
}

/**
 * A response from the LLM, optionally containing text, tool-call requests, or both, and the
 * reasoning the model produced before them.
 *
 * `text` is the text of the response, `None` when the model produced only tool calls. `content`
 * is the same text as a non-null `String`, `""` for `None`, as every [[Message]] has one. Code that
 * displays assistant output should check for an empty string rather than null-guarding.
 *
 * A well-formed `AssistantMessage` must satisfy at least one of:
 *  - `text.exists(_.trim.nonEmpty)` — the LLM produced text.
 *  - `toolCalls.nonEmpty` — the LLM requested one or more tool invocations.
 *
 * Thinking alone does not make a message well-formed.
 *
 * Construct one with the companion `apply` and change it with the `with*` setters.
 *
 * '''Sealed thinking.''' A signed [[ThinkingBlock.Text]], a [[ThinkingBlock.Redacted]] or a
 * [[ThinkingBlock.Opaque]] block is valid only in the conversation the provider produced it in. Anthropic signs a thinking block over
 * everything sent before it - the system prompt, the tools and every earlier message - and rejects
 * it once any of those changes; Bedrock documents its reasoning signature as a hash of all the
 * messages in the conversation. Both also reject a block sent beside content or tool calls other
 * than the ones it came with. Two rules keep llm4s from sending a signed turn that no longer holds:
 *
 *  - '''Its own message.''' `withContent` and `withToolCalls`, given a value different from the
 *    current one, '''unseal''' the thinking: they drop redacted and opaque blocks, the signatures
 *    of text blocks and the binding, keeping the reasoning text.
 *  - '''Everything before it.''' The client that receives sealed thinking records, in
 *    `thinkingBinding`, a fingerprint of the request it answered and of who answered it: the
 *    provider and model, the system messages, the tools, the response format and every earlier
 *    message. When the message is sent again, the client replays its sealed thinking only if it is
 *    calling that provider and model and the conversation before it still has that fingerprint, and
 *    sends it unsealed otherwise - so a signature is never sent to a provider or model that did not
 *    produce it. So pruning, compression, summarisation, an edit or an insertion
 *    anywhere earlier in the history - by any code, through any API - unseals every later turn,
 *    without the code that made the change having to know about thinking.
 *
 * Unsealed thinking keeps its text, which Anthropic and Bedrock leave out of the request and the
 * other providers still receive. Earlier turns whose history is unchanged keep their sealed thinking,
 * as Anthropic recommends: the blocks it accepts back are an unbroken run of the original sequence,
 * and these rules never leave a gap, because unsealing one turn changes the history of every later
 * one. To keep signed thinking, leave the message and everything before it as they are; to replace
 * it deliberately, use `withThinking`.
 *
 * @param text      Text portion of the response; `None` when the model produced
 *                   only tool calls.
 * @param toolCalls  Tool invocations requested by the model; each carries an `id`
 *                   that must be matched by a subsequent [[ToolMessage]].
 * @param thinking   The model's reasoning, as the provider returned it; empty when there was none
 *                   or the provider does not report it. Clients put it here so that it stays in
 *                   the conversation history, and send it back where their provider accepts it
 *                   (see [[ThinkingBlock]]).
 * @param thinkingBinding A fingerprint of the request the sealed thinking was produced for, set by
 *                   the client that received it; `None` when the thinking is not sealed or was not
 *                   bound. Opaque. Sealed thinking without a binding matching the conversation
 *                   before the message is not replayed (see "Sealed thinking" above).
 */
@Stable
final case class AssistantMessage private (
  text: Option[String],
  toolCalls: Seq[ToolCall],
  thinking: Seq[ThinkingBlock],
  thinkingBinding: Option[String]
) extends Message {
  val role: MessageRole = MessageRole.Assistant

  /** [[text]], or `""` when the model produced only tool calls. */
  def content: String = text.getOrElse("")

  /** Sets the content; a changed content unseals the thinking (see "Sealed thinking" above). */
  def withContent(content: String): AssistantMessage = withContent(Some(content))

  /** Sets the content; a changed content unseals the thinking (see "Sealed thinking" above). */
  def withContent(content: Option[String]): AssistantMessage =
    if (content == text) this else unsealed.copy(text = content)

  /** Sets the tool calls; changed tool calls unseal the thinking (see "Sealed thinking" above). */
  def withToolCalls(toolCalls: Seq[ToolCall]): AssistantMessage =
    if (toolCalls == this.toolCalls) this else unsealed.copy(toolCalls = toolCalls)

  /**
   * Replaces the thinking, sealed or not, as given, and clears the binding: sealed thinking set here
   * is not replayed until a client binds it (see "Sealed thinking" above).
   */
  def withThinking(thinking: Seq[ThinkingBlock]): AssistantMessage = copy(thinking = thinking, thinkingBinding = None)

  /** Sets the thinking to `text` as one unsigned [[ThinkingBlock.Text]], or to none when it is empty. */
  def withThinking(text: String): AssistantMessage =
    copy(thinking = if (text.isEmpty) Seq.empty else Seq(ThinkingBlock.Text(text)), thinkingBinding = None)

  /** Sets the binding of the sealed thinking; used by the clients that receive and replay it. */
  private[llm4s] def withThinkingBinding(binding: Option[String]): AssistantMessage = copy(thinkingBinding = binding)

  /**
   * This message with its thinking unsealed: redacted and opaque blocks, signatures and the binding dropped,
   * the reasoning text kept. Itself when the thinking is not sealed.
   */
  private[llm4s] def unsealed: AssistantMessage =
    if (!hasSealedThinking && thinkingBinding.isEmpty) this
    else copy(thinking = unsealedThinking, thinkingBinding = None)

  /** The text of the thinking blocks, concatenated; `None` when there is none. */
  def thinkingText: Option[String] = ThinkingBlock.text(thinking)

  /** Whether the message carries any thinking, text or redacted. */
  def hasThinking: Boolean = thinking.nonEmpty

  /**
   * Whether the thinking is sealed: it holds a signed text block or a redacted block, valid only with
   * this exact content and these tool calls, after the history it was produced after (see "Sealed
   * thinking" above).
   */
  def hasSealedThinking: Boolean = thinking.exists(ThinkingBlock.isSealed)

  // the thinking with redacted and opaque blocks and signatures dropped, keeping the reasoning text
  private def unsealedThinking: Seq[ThinkingBlock] =
    if (!hasSealedThinking) thinking
    else thinking.collect { case ThinkingBlock.Text(text, _) if text.nonEmpty => ThinkingBlock.Text(text) }

  override def toString: String = {
    val toolCallsStr = if (toolCalls.nonEmpty) {
      s"\nTool Calls: ${toolCalls.map(tc => s"[${tc.id}: ${tc.name}(${tc.arguments})]").mkString(", ")}"
    } else " - no tool calls"

    s"$role: $content$toolCallsStr"
  }

  def hasToolCalls: Boolean = toolCalls.nonEmpty

  override def validate: Result[Message] =
    if (content.trim.isEmpty && toolCalls.isEmpty) {
      Left(ValidationError("content", "Assistant message must have either content or tool calls"))
    } else if (
      thinking.exists {
        case ThinkingBlock.Text(text, signature)  => text.isEmpty && !signature.exists(_.nonEmpty)
        case ThinkingBlock.Redacted(data)         => data.isEmpty
        case ThinkingBlock.Opaque(provider, data) => provider.asString.isEmpty || data.isEmpty
      }
    ) {
      Left(ValidationError("thinking", "an assistant message's thinking block must not be empty"))
    } else {
      Right(this)
    }
}

object AssistantMessage {

  /**
   * Creates an [[AssistantMessage]]. `text` has no default: a message with neither text nor tool calls fails
   * [[Message.validate]], so "no text" is said, `AssistantMessage(None, toolCalls)`, never left out.
   */
  def apply(
    text: Option[String],
    toolCalls: Seq[ToolCall] = Seq.empty,
    thinking: Seq[ThinkingBlock] = Seq.empty
  ): AssistantMessage =
    new AssistantMessage(text, toolCalls, thinking, None)

  def apply(content: String): AssistantMessage =
    new AssistantMessage(Some(content), Seq.empty, Seq.empty, None)
  def apply(content: String, toolCalls: Seq[ToolCall]): AssistantMessage =
    new AssistantMessage(Some(content), toolCalls, Seq.empty, None)

  /**
   * The message's JSON fields, without a `type`: `content` when there is text, `toolCalls`, and `thinking` and
   * `thinkingBinding` when present.
   */
  private[model] def fields(msg: AssistantMessage): ujson.Obj = {
    val obj = ujson.Obj()
    msg.text.foreach(text => obj("content") = text)
    obj("toolCalls") = ujson.read(write(msg.toolCalls))
    if (msg.thinking.nonEmpty) obj("thinking") = ujson.read(write(msg.thinking))
    msg.thinkingBinding.foreach(b => obj("thinkingBinding") = b)
    obj
  }

  // Manual ReadWriter: `content`, `thinking` and `thinkingBinding` are written only when present and read as
  // empty when absent. The text is read from `content`, or from `contentOpt`, its key until #2809, so JSON
  // written before still reads.
  implicit val rw: RW[AssistantMessage] = readwriter[ujson.Value].bimap[AssistantMessage](
    fields,
    json => {
      val obj = json.obj
      val text = obj.get("content").orElse(obj.get("contentOpt")) match {
        case Some(ujson.Str(content)) => Some(content)
        case _                        => None
      }
      val toolCalls = obj.get("toolCalls") match {
        case Some(toolCallsJson) => read[Seq[ToolCall]](toolCallsJson)
        case _                   => Seq.empty
      }
      val thinking = obj.get("thinking") match {
        case Some(ujson.Null) | None => Seq.empty
        case Some(thinkingJson)      => read[Seq[ThinkingBlock]](thinkingJson)
      }
      val binding = obj.get("thinkingBinding").flatMap(_.strOpt)
      new AssistantMessage(text, toolCalls, thinking, binding)
    }
  )
}

/**
 * The result of a tool call: text, images and documents, as [[ContentPart]]s.
 *
 * `ToolMessage(text, toolCallId)` is the one-part result. A provider that cannot send one of the
 * parts in a tool result fails the request with an [[org.llm4s.error.UnsupportedContentPartError]].
 *
 * Not a case class, for the reason [[UserMessage]] gives: `case ToolMessage(content, id) =>` does not
 * compile. Match `case t: ToolMessage` and read `t.content` or `t.parts`. Equality is by parts and id.
 *
 * @param parts      the result, in order; usually one text part, e.g. a JSON response.
 * @param toolCallId Unique identifier for the tool call (as provided by the ToolCall).
 */
@Stable
final class ToolMessage(
  val parts: Seq[ContentPart],
  val toolCallId: ToolCallId
) extends Message
    with Serializable {
  val role: MessageRole = MessageRole.Tool

  /** This result with `parts` instead. */
  def withParts(parts: Seq[ContentPart]): ToolMessage = new ToolMessage(parts, toolCallId)

  override def equals(other: Any): Boolean = other match {
    case that: ToolMessage => parts == that.parts && toolCallId == that.toolCallId
    case _                 => false
  }

  override def hashCode: Int = ("ToolMessage", parts, toolCallId).hashCode

  /** The result's text parts, joined by newlines; `""` when it is all media. */
  def content: String = ContentPart.text(parts)

  override def toString: String = s"$role: ${Message.describe(parts)}"

  /**
   * Resolves the tool name for this response by scanning `contextMessages` for
   * the [[ToolCall]] whose `id` matches [[toolCallId]].
   *
   * `None` when no matching tool call is found, which can happen if
   * `contextMessages` does not include the assistant message that issued the
   * request (e.g. after context pruning).
   *
   * @param contextMessages The conversation history to search; all
   *                        [[AssistantMessage]] entries are scanned.
   */
  def findToolCallName(contextMessages: Seq[Message]): Option[String] =
    contextMessages
      .collect { case am: AssistantMessage => am.toolCalls }
      .flatten
      .find(_.id == toolCallId)
      .map(_.name)

  override def validate: Result[Message] = {
    val validations = List(
      if (!Message.hasContent(parts)) Some("Tool message content cannot be empty") else None,
      if (toolCallId.asString.trim.isEmpty) Some("Tool call ID cannot be empty") else None
    ).flatten

    if (validations.nonEmpty) {
      Left(
        ValidationError("toolMessage", validations)
      )
    } else {
      Right(this)
    }
  }
}

object ToolMessage {

  /** A tool result of `parts`. */
  def apply(parts: Seq[ContentPart], toolCallId: ToolCallId): ToolMessage = new ToolMessage(parts, toolCallId)

  /** A tool result of one text part. */
  def apply(content: String, toolCallId: ToolCallId): ToolMessage =
    new ToolMessage(Vector(ContentPart.Text(content)), toolCallId)

  implicit val rw: RW[ToolMessage] = readwriter[ujson.Value].bimap[ToolMessage](
    tm => Message.partsJson(tm.parts, ujson.Obj("toolCallId" -> ujson.Str(tm.toolCallId.asString))),
    json => ToolMessage(Message.readParts(json.obj), ToolCallId(json("toolCallId").str))
  )
}

/**
 * A single tool invocation requested by the LLM.
 *
 * The LLM generates `id` to correlate this request with its [[ToolMessage]] response;
 * the agent framework forwards `id` unchanged when constructing [[ToolMessage]] values,
 * so do not modify it.
 *
 * `arguments` is a parsed `ujson.Value` (typically a JSON object), not a raw string. Its numbers are doubles, so
 * a whole number above 2^53 is already rounded; a tool that takes large identifiers declares them as strings.
 * Use `arguments.obj` to access fields or pass it directly to
 * [[org.llm4s.toolapi.ToolRegistry.execute]] via a [[org.llm4s.toolapi.ToolCallRequest]].
 *
 * @param id        Provider-generated identifier; matched by the corresponding [[ToolMessage.toolCallId]].
 * @param name      Name of the tool to invoke; must match a registered [[org.llm4s.toolapi.ToolFunction]].
 * @param arguments Parsed JSON arguments; the schema is defined by the tool's [[org.llm4s.toolapi.Schema]].
 */
@Stable
final case class ToolCall private (
  id: ToolCallId,
  name: String,
  arguments: ujson.Value
) {
  override def toString: String = s"ToolCall($id, $name, $arguments)"

  /** Sets the identifier. */
  def withId(id: ToolCallId): ToolCall = copy(id = id)

  /** Sets the tool name. */
  def withName(name: String): ToolCall = copy(name = name)

  /** Sets the parsed arguments. */
  def withArguments(arguments: ujson.Value): ToolCall = copy(arguments = arguments)
}

object ToolCall {

  /** Creates a [[ToolCall]] of tool `name` with `arguments`, correlated by `id`. */
  def apply(id: ToolCallId, name: String, arguments: ujson.Value): ToolCall = new ToolCall(id, name, arguments)

  implicit val rw: RW[ToolCall] = macroRW
}
