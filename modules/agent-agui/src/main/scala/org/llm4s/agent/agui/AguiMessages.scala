package org.llm4s.agent.agui

import org.llm4s.agent.graph.{ Checkpoint, ThreadId }
import org.llm4s.agent.graph.toolloop.StoredMessage
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  ContentPart,
  Message,
  ModelUsage,
  ToolMessage,
  UsageSummary,
  UserMessage
}
import org.llm4s.media.{ MediaSource, MediaType }

import java.util.Base64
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
   * The snapshot, from `closing`'s messages when it has a readable message list, else from `fallback`; `None` when
   * neither gives one.
   */
  def snapshot(
    threadId: ThreadId,
    closing: Option[Checkpoint],
    fallback: Option[Seq[Message]]
  ): Option[AguiEvent] =
    closing.flatMap(stored).orElse(fallback).map(ms => AguiEvent.MessagesSnapshot(of(threadId, ms)))

  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.agent.agui.AguiMessages")

  /**
   * The checkpoint's messages, without an answer its `afterAgent` hooks have not passed ([[AguiTurns]]); a
   * list that does not decode is logged (without its content) and not used.
   */
  private def stored(checkpoint: Checkpoint): Option[Seq[Message]] =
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
        val messages = ms.map(_.message)
        if AguiTurns.unpassed(checkpoint, messages) then AguiTurns.withoutAnswer(messages) else messages
      }

  def of(threadId: ThreadId, messages: Seq[Message]): Vector[ujson.Obj] =
    messages.toVector.zipWithIndex.flatMap { (message, index) =>
      val id = s"${threadId.value}.$index"
      message match
        case u: UserMessage => Some(ujson.Obj("id" -> id, "role" -> "user", "content" -> content(u.parts, u.content)))
        case a: AssistantMessage =>
          val obj = ujson.Obj("id" -> id, "role" -> "assistant")
          a.text.foreach(t => obj("content") = t)
          if a.toolCalls.nonEmpty then
            obj("toolCalls") = ujson.Arr.from(a.toolCalls.map { c =>
              ujson.Obj(
                "id"       -> c.id.asString,
                "type"     -> "function",
                "function" -> ujson.Obj("name" -> c.name, "arguments" -> ujson.write(c.arguments))
              )
            })
          Some(obj)
        case t: ToolMessage =>
          Some(
            ujson.Obj(
              "id"         -> id,
              "role"       -> "tool",
              "content"    -> content(t.parts, t.content),
              "toolCallId" -> t.toolCallId.asString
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
