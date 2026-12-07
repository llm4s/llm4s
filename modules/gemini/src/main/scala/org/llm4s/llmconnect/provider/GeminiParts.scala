package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.llmconnect.model.{ ContentPart, Message }
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.Result

/**
 * The content parts the Gemini API and Vertex AI take, in the `parts` of a `contents` entry, shared by
 * [[GeminiClient]] and [[VertexAIClient]], which speak the same request format.
 *
 * A user message's text parts are `text` parts; an image, a document or audio is `inlineData` (`mimeType`,
 * base64 `data`) when inline, and `fileData` (`mimeType`, `fileUri`) for a reference the client resolves to a
 * URI. MP3 goes as `audio/mp3`, the type Gemini documents, not `audio/mpeg`.
 * Each client passes its own `fileUri`, because the two take different references: the Gemini API a web
 * URL or a file uploaded through its Files API, Vertex AI a Cloud Storage object. A tool result is a
 * `functionResponse`, whose `response.result` is its text: media in one is refused. Any other part fails
 * the request with an [[org.llm4s.error.UnsupportedContentPartError]] before anything is sent.
 */
private[provider] object GeminiParts {

  /** Resolves a reference to the URI sent as `fileData.fileUri`; `None` refuses it. */
  type FileUri = MediaSource => Option[String]

  /** The `parts` entry for each user-message part a client with `fileUri`, taking `documentTypes`, sends. */
  def user(fileUri: FileUri): PartialFunction[ContentPart, ujson.Value] = {
    case ContentPart.Text(text)                                     => ujson.Obj("text" -> text)
    case ContentPart.Image(source, mt) if sends(fileUri, source)    => encode(fileUri, source, mt)
    case ContentPart.Document(source, mt) if sends(fileUri, source) => encode(fileUri, source, mt)
    case ContentPart.Audio(source, mt) if sends(fileUri, source)    => encode(fileUri, source, mt)
  }

  /** `Right` when a client with `fileUri` can send every part of `messages`. */
  def check(provider: ProviderId, messages: Seq[Message], fileUri: FileUri): Result[Unit] =
    PartEncoding.check(provider, messages, user(fileUri), PartEncoding.textOnly)

  /**
   * The Gemini API's references: a file uploaded to `provider` through the Files API - by its `uri`, or by its
   * name (`files/abc`, or `abc`), resolved against `baseUrl` as the Files API forms the `uri`
   * (`<baseUrl>/files/abc`) - or a `Url` that is such a `uri`. `generateContent` does not fetch an arbitrary web
   * URL, so any other is refused: upload it, or send its bytes inline.
   */
  def geminiFileUri(provider: ProviderId, baseUrl: String): FileUri = {
    case MediaSource.Url(uri) if uri.toString.startsWith(s"${baseUrl.stripSuffix("/")}/files/") => Some(uri.toString)
    case MediaSource.ProviderFile(owner, id) if owner == provider.asString =>
      if (id.startsWith("https://")) Some(id)
      else Some(s"${baseUrl.stripSuffix("/")}/${if (id.startsWith("files/")) id else s"files/$id"}")
    case _ => None
  }

  /** Vertex AI's references: a Cloud Storage object (`gs://`). It has no file store of its own. */
  val vertexFileUri: FileUri = {
    case MediaSource.Url(uri) if PartEncoding.hasScheme(uri, "gs") => Some(uri.toString)
    case _                                                         => None
  }

  private def sends(fileUri: FileUri, source: MediaSource): Boolean = source match {
    case _: MediaSource.Inline => true
    case reference             => fileUri(reference).isDefined
  }

  private def encode(fileUri: FileUri, source: MediaSource, mediaType: MediaType): ujson.Value = source match {
    case inline: MediaSource.Inline =>
      ujson.Obj("inlineData" -> ujson.Obj("mimeType" -> mimeType(mediaType), "data" -> PartEncoding.base64(inline)))
    case reference =>
      ujson.Obj(
        "fileData" -> ujson.Obj("mimeType" -> mimeType(mediaType), "fileUri" -> fileUri(reference).getOrElse(""))
      )
  }

  // Gemini lists MP3 as audio/mp3; every other type goes as its own MIME type
  private def mimeType(mediaType: MediaType): String = mediaType match {
    case MediaType.Mp3 => "audio/mp3"
    case other         => other.mimeType
  }
}
