package org.llm4s.agent.agui

import org.llm4s.agent.agui.AguiInput.given
import org.llm4s.agent.graph.{ Checkpoint, ThreadId }
import org.llm4s.agent.graph.toolloop.{ StoredMessage, ToolLoop, ToolQuestionRequest }
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  ContentPart,
  Message,
  ModelUsage,
  ToolCallId,
  ToolMessage,
  UsageSummary,
  UserMessage
}
import org.llm4s.media.{ MediaSource, MediaType }

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.{ Base64, HexFormat }
import scala.collection.immutable.{ TreeMap, TreeSet }
import scala.util.Try

/**
 * The closing `MESSAGES_SNAPSHOT` (design, decisions 3 and 5): the thread's messages as AG-UI messages, ids
 * `<thread>.<index>` over the thread's list, system messages left out. A user or tool message's `content` is its
 * text parts joined, as `Message.content` gives them, when it has only text; with an image, audio or document part it
 * is AG-UI's parts, in order, each media part's source as the message holds it: `data` (base64, with its MIME type),
 * `url` or a provider's `file`.
 */
private[agui] object AguiMessages:

  /** The agent's message state key, as the example service reads it. */
  private val MessagesKey = "messages"

  /**
   * A thread's messages, with the id the client knows each client tool's call by. `clientIds` has, for each message, the
   * ids that the model's own stand for there: those of the last call made with each, up to that message.
   */
  final case class Held(messages: Vector[Message], clientIds: Vector[Map[ToolCallId, String]])

  /**
   * The messages to show: `closing`'s when it has a readable message list, else `fallback`; `None` for neither. A
   * `fallback` with a call `isClient` picks is not shown: it has no message ids to tell its [[clientId]] from.
   */
  def held(
    threadId: ThreadId,
    closing: Option[Checkpoint],
    fallback: Option[Seq[Message]],
    isClient: String => Boolean
  ): Option[Held] =
    closing.flatMap(held(threadId, _, isClient)).orElse {
      fallback
        .filterNot(_.exists { case a: AssistantMessage => a.toolCalls.exists(c => isClient(c.name)); case _ => false })
        .map(ms => Held(ms.toVector, Vector.empty))
    }

  private def held(threadId: ThreadId, checkpoint: Checkpoint, isClient: String => Boolean): Option[Held] =
    stored(checkpoint).map(ms => Held(ms.map(_.message), clientIds(threadId, ms, isClient)))

  /**
   * The id a client tool's call has on the wire: one per call, for as long as the thread has the message that made it.
   * The model's own id is not enough, as it is unique within one message only (some servers send `call_0` each step): a
   * result sent twice would answer a later call. A message's id is not used again in its thread, not even once a
   * guardrail's block has taken its turn back; only deleting the thread and making it again starts them over. The model
   * never sees this id, unless the client's list seeds another
   * thread, so it is as short, and of the characters, that providers take.
   */
  def clientId(threadId: ThreadId, messageId: String, call: ToolCallId): String =
    val named  = ujson.write(ujson.Arr(threadId.value, messageId, call.asString), escapeUnicode = true)
    val digest = MessageDigest.getInstance("SHA-256").digest(named.getBytes(StandardCharsets.US_ASCII))
    s"call_${HexFormat.of().formatHex(digest, 0, 16)}"

  /** The id the client knows a call that waits on it by: its [[clientId]], or the model's when `isClient` knows no such tool. */
  def waitingId(threadId: ThreadId, request: ToolQuestionRequest, isClient: String => Boolean): String =
    if isClient(request.call.name) then clientId(threadId, request.assistantMessageId, request.call.id)
    else request.call.id.asString

  private def clientIds(
    threadId: ThreadId,
    messages: Vector[StoredMessage],
    isClient: String => Boolean
  ): Vector[Map[ToolCallId, String]] =
    messages
      .zip(madeUp(messages))
      .scanLeft[Map[ToolCallId, String]](TreeMap.empty[ToolCallId, String]) { case (ids, (stored, unknown)) =>
        stored.message match
          case a: AssistantMessage =>
            a.toolCalls.foldLeft(ids) { (known, c) =>
              if isClient(c.name) && !unknown(c.id) then known.updated(c.id, clientId(threadId, stored.id, c.id))
              else known.removed(c.id)
            }
          case _ => ids
      }
      .tail

  /**
   * For each message, its calls to a tool nobody had, as their results say. By the name alone such a call may be a client
   * tool's of an earlier request, but it was never the client's to run: its events were sent under the model's id.
   */
  private def madeUp(messages: Vector[StoredMessage]): Vector[Set[ToolCallId]] =
    messages
      .scanRight((TreeMap.empty[ToolCallId, String], Set.empty[ToolCallId])) { case (stored, (later, _)) =>
        stored.message match
          case t: ToolMessage => (later.updated(t.toolCallId, t.content), Set.empty)
          case a: AssistantMessage =>
            val unknown = a.toolCalls.filter(c =>
              later.get(c.id).contains(ujson.Obj("error" -> ToolLoop.unknownTool(c.name)).render())
            )
            (later -- a.toolCalls.map(_.id), unknown.map(_.id).toSet)
          case _ => (later, Set.empty)
      }
      .init
      .map(_._2)

  /** `calls` in the order the last message that makes any made them; they wait in the order they suspended. */
  def inOrder(calls: Vector[ToolQuestionRequest], messages: Option[Held]): Vector[ToolQuestionRequest] =
    val made = messages.toVector
      .flatMap(_.messages)
      .reverseIterator
      .collectFirst { case a: AssistantMessage if a.toolCalls.nonEmpty => a.toolCalls.map(_.id) }
      .getOrElse(Nil)
    calls.sortBy(r => made.indexOf(r.call.id))

  /**
   * The calls whose results the thread holds, in a message or kept until the rest of their batch has one, by the ids the
   * client knows them by.
   */
  def answered(threadId: ThreadId, checkpoint: Checkpoint, isClient: String => Boolean): Set[ToolCallId] =
    val shown = held(threadId, checkpoint, isClient).getOrElse(Held(Vector.empty, Vector.empty))
    // the batch is the last one made
    val last = shown.clientIds.lastOption.getOrElse(Map.empty)
    val waiting = checkpoint.snapshot.state
      .get("tool-results")
      .flatMap(_.value.arrOpt)
      .fold(Vector.empty[ToolCallId])(
        _.toVector.flatMap(_.objOpt).flatMap(_.get("toolCallId")).flatMap(_.strOpt).map(ToolCallId(_))
      )
    val told = shown.messages.zip(shown.clientIds).collect { case (t: ToolMessage, ids) => idIn(ids, t.toolCallId) }
    TreeSet.from((waiting.map(idIn(last, _)) ++ told).map(ToolCallId(_)))

  private def idIn(clientIds: Map[ToolCallId, String], call: ToolCallId): String =
    clientIds.getOrElse(call, call.asString)

  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.agent.agui.AguiMessages")

  /**
   * The checkpoint's messages, without an answer its `afterAgent` hooks have not passed ([[AguiTurns]]); a
   * list that does not decode is logged (without its content) and not used.
   */
  private def stored(checkpoint: Checkpoint): Option[Vector[StoredMessage]] =
    checkpoint.snapshot.state
      .get(MessagesKey)
      .flatMap { v =>
        Try(upickle.default.read[Vector[StoredMessage]](v.value)).fold(
          e =>
            logger.warn(
              s"The messages of checkpoint ${checkpoint.id} (version ${v.version}) did not decode " +
                s"(${e.getClass.getSimpleName}); the closing MESSAGES_SNAPSHOT uses the run's result, if any"
            )
            None
          ,
          Some(_)
        )
      }
      .map { ms =>
        // the answer is the last message
        if AguiTurns.unpassed(checkpoint, ms.map(_.message)) then ms.init else ms
      }

  /** `messages`, of a thread with no client tools, as AG-UI's. */
  def of(threadId: ThreadId, messages: Seq[Message]): Vector[ujson.Obj] =
    of(threadId, Held(messages.toVector, Vector.empty), Set.empty)

  /**
   * `held` as AG-UI's messages. A client tool's call that is not one of `waiting` (the ids of those that wait on the
   * client), and that has no result here, is left out, and so is a message left with neither text nor calls. Ids stay
   * the index in the thread's list.
   */
  def of(threadId: ThreadId, held: Held, waiting: Set[String]): Vector[ujson.Obj] =
    val indexed                                  = held.messages.zipWithIndex
    def ids(index: Int): Map[ToolCallId, String] = held.clientIds.lift(index).getOrElse(Map.empty)
    val answers = indexed.collect { case (t: ToolMessage, i) => idIn(ids(i), t.toolCallId) }.toSet
    indexed.flatMap { (message, index) =>
      val id  = s"${threadId.value}.$index"
      val own = ids(index)
      message match
        case u: UserMessage => Some(ujson.Obj("id" -> id, "role" -> "user", "content" -> content(u.parts, u.content)))
        case a: AssistantMessage =>
          val calls = a.toolCalls.filter(c => own.get(c.id).forall(sent => waiting(sent) || answers(sent)))
          val obj   = ujson.Obj("id" -> id, "role" -> "assistant")
          a.text.foreach(t => obj("content") = t)
          if calls.nonEmpty then
            obj("toolCalls") = ujson.Arr.from(calls.map { c =>
              ujson.Obj(
                "id"       -> idIn(own, c.id),
                "type"     -> "function",
                "function" -> ujson.Obj("name" -> c.name, "arguments" -> ujson.write(c.arguments))
              )
            })
          Option.when(calls.nonEmpty || a.toolCalls.isEmpty || a.text.exists(_.nonEmpty))(obj)
        case t: ToolMessage =>
          Some(
            ujson.Obj(
              "id"         -> id,
              "role"       -> "tool",
              "content"    -> content(t.parts, t.content),
              "toolCallId" -> idIn(own, t.toolCallId)
            )
          )
        case _ => None
    }

  /** `text` when every part is text, else the parts as AG-UI `ContentPart`s. */
  private def content(parts: Seq[ContentPart], text: String): ujson.Value =
    if parts.forall(_.isInstanceOf[ContentPart.Text]) then ujson.Str(text)
    else
      ujson.Arr.from(parts.map {
        case ContentPart.Text(t)              => ujson.Obj("type" -> "text", "text" -> t)
        case ContentPart.Image(source, mt)    => media("image", source, mt)
        case ContentPart.Audio(source, mt)    => media("audio", source, mt)
        case ContentPart.Document(source, mt) => media("document", source, mt)
      })

  private def media(kind: String, source: MediaSource, mediaType: MediaType): ujson.Obj =
    val src = source match
      case MediaSource.Inline(bytes) =>
        ujson.Obj("type" -> "data", "value" -> Base64.getEncoder.encodeToString(IArray.genericWrapArray(bytes).toArray))
      case MediaSource.Url(uri) => ujson.Obj("type" -> "url", "value" -> uri.toString)
      case MediaSource.ProviderFile(provider, fileId) =>
        ujson.Obj("type" -> "file", "value" -> fileId, "provider" -> provider)
    src("mimeType") = mediaType.mimeType
    ujson.Obj("type" -> kind, "source" -> src)

/** A run's usage as AG-UI `TokenUsage` entries, one per model, sorted by model. */
private[agui] object AguiUsage:

  def of(usage: UsageSummary): Vector[ujson.Obj] =
    usage.byModel.toVector.map((model, u) => (model.asString, u)).sortBy(_._1).map(entry)

  /** A part of a total (reasoning, cache reads, cache writes) is sent only when the provider reported one. */
  private def entry(model: String, u: ModelUsage): ujson.Obj =
    val obj = ujson.Obj(
      "model"        -> model,
      "inputTokens"  -> u.inputTokens.toDouble,
      "outputTokens" -> u.outputTokens.toDouble,
      "totalTokens"  -> (u.inputTokens + u.outputTokens).toDouble
    )
    if u.thinkingTokens > 0 then obj("reasoningTokens") = u.thinkingTokens.toDouble
    if u.cachedTokens > 0 then obj("cachedInputTokens") = u.cachedTokens.toDouble
    if u.cacheCreationTokens > 0 then obj("cacheWriteInputTokens") = u.cacheCreationTokens.toDouble
    obj
