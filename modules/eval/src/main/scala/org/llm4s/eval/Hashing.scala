package org.llm4s.eval

import org.llm4s.llmconnect.model.{
  AssistantMessage,
  CompletionOptions,
  ContentPart,
  Conversation,
  Message,
  ResponseFormat,
  ServiceTier,
  SystemMessage,
  Thinking,
  ToolMessage,
  UserMessage
}
import org.llm4s.media.MediaSource
import org.llm4s.toolapi.ToolFunction

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** The hashes and minimal forms `llm4s-eval` pins in a run record, each over [[CanonicalJson]]. */
private[eval] object Hashing {

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  def sha256Hex(text: String): String = sha256Hex(text.getBytes(StandardCharsets.UTF_8))

  def sha256Hex(json: ujson.Value): String = sha256Hex(CanonicalJson.write(json))

  /**
   * A conversation's prompt hash: the sha-256 of its minimal form, not `Message`'s wire JSON, so an additive change to
   * that format in an llm4s upgrade does not change it (docs/design/llm4s-eval.md, "Cache key and prompt hash").
   */
  def prompt(conversation: Conversation): String = sha256Hex(ujson.Arr.from(conversation.messages.map(message)))

  private def message(m: Message): ujson.Value = m match {
    case s: SystemMessage => ujson.Obj("role" -> "system", "content" -> s.content)
    case u: UserMessage   => ujson.Obj("role" -> "user", "parts" -> ujson.Arr.from(u.parts.map(part)))
    case a: AssistantMessage =>
      ujson.Obj(
        "role" -> "assistant",
        "text" -> a.text.filter(_.nonEmpty).fold[ujson.Value](ujson.Null)(ujson.Str(_)), // "" and no text alike
        "toolCalls" -> ujson.Arr.from(
          a.toolCalls.map(c => ujson.Obj("name" -> c.name, "arguments" -> c.arguments))
        )
      )
    case t: ToolMessage =>
      ujson.Obj(
        "role"       -> "tool",
        "toolCallId" -> t.toolCallId.asString,
        "parts"      -> ujson.Arr.from(t.parts.map(part))
      )
  }

  private def part(p: ContentPart): ujson.Value = p match {
    case ContentPart.Text(text)                  => ujson.Obj("text" -> text)
    case ContentPart.Image(source, mediaType)    => media(source, mediaType.mimeType)
    case ContentPart.Document(source, mediaType) => media(source, mediaType.mimeType)
    case ContentPart.Audio(source, mediaType)    => media(source, mediaType.mimeType)
  }

  private def media(source: MediaSource, mimeType: String): ujson.Value = source match {
    case inline: MediaSource.Inline =>
      ujson.Obj("mediaType" -> mimeType, "sha256" -> sha256Hex(IArray.genericWrapArray(inline.bytes).toArray))
    case MediaSource.Url(uri) => ujson.Obj("mediaType" -> mimeType, "url" -> uri.toString)
    case MediaSource.ProviderFile(provider, id) =>
      ujson.Obj("mediaType" -> mimeType, "providerFile" -> ujson.Obj("provider" -> provider, "id" -> id))
  }

  /**
   * The options a prompt target records in its fingerprint and cache key: only those set, so an option a later llm4s
   * adds leaves existing fingerprints alone. Tools are their definitions (name, description, parameter schema).
   */
  def options(options: CompletionOptions): ujson.Obj = {
    val fields = Seq[Option[(String, ujson.Value)]](
      options.temperature.map(v => "temperature" -> ujson.Num(v)),
      options.topP.map(v => "topP" -> ujson.Num(v)),
      options.maxTokens.map(v => "maxTokens" -> ujson.Num(v.toDouble)),
      options.presencePenalty.map(v => "presencePenalty" -> ujson.Num(v)),
      options.frequencyPenalty.map(v => "frequencyPenalty" -> ujson.Num(v)),
      Option(options.tools).filter(_.nonEmpty).map(ts => "tools" -> ToolFunction.toolDefinitions(ts, strict = false)),
      options.reasoning.map(r => "reasoning" -> ujson.Str(r.name)),
      options.thinking.map(t => "thinking" -> upickle.default.writeJs[Thinking](t)),
      options.responseFormat.map(f => "responseFormat" -> responseFormat(f)),
      options.promptCache.map(c =>
        "promptCache" -> ujson.Obj(
          "scope" -> ujson.Arr.from(c.scope.toSeq.map(_.toString).sorted.map(ujson.Str(_))),
          "ttl"   -> ujson.Str(c.ttl.toString)
        )
      ),
      options.serviceTier.map(t => "serviceTier" -> ujson.Str(serviceTier(t)))
    ).flatten
    ujson.Obj.from(fields)
  }

  private def responseFormat(format: ResponseFormat): ujson.Value = format match {
    case ResponseFormat.Json => ujson.Str("json")
    case s: ResponseFormat.JsonSchema =>
      ujson.Obj("jsonSchema" -> ujson.Obj("name" -> s.name, "schema" -> s.schema, "strict" -> s.strict))
  }

  private def serviceTier(tier: ServiceTier): String = tier match {
    case ServiceTier.Other(raw) => raw
    case named                  => named.toString.toLowerCase(java.util.Locale.ROOT)
  }
}
