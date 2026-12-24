package org.llm4s.imageprocessing.provider

import org.llm4s.error.{
  ConfigurationError,
  ContentFilteredError,
  InvalidInputError,
  LLMError,
  ProcessingError,
  ServiceError
}
import org.llm4s.imageprocessing.{ DetectedObject, ImageAnalysisResult, ImageMetadata, ImageSniffer }
import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.media.{ ImageMediaType, MediaType }
import org.llm4s.types.ProviderModelTypes.ProviderId

import java.time.Instant
import java.util.Base64
import java.util.regex.Pattern
import java.nio.file.{ Files, Paths }
import scala.util.{ Try, Using }

/**
 * What every vision client shares (#3147, #3148, #3149): one image preparation, one validation, one reply parser per
 * vendor with one rule for refusals, filters, truncation and empty replies, and one copy of the keyword rules.
 */
private[imageprocessing] object VisionSupport {

  /** The output limit a vision client asks for when its config sets none. */
  val DefaultMaxOutputTokens: Int = 4096

  val DefaultPrompt: String =
    "Analyze this image in detail. Describe what you see, identify any objects, text, or people present. " +
      "Provide tags that categorize the image content."

  val OcrPrompt: String =
    "Extract and transcribe all text visible in this image. " +
      "Return only the text content, maintaining the original formatting where possible."

  val ObjectsPrompt: String =
    "Identify all objects in this image. List each object by name, one per line."

  val TagsPrompt: String =
    "Generate descriptive tags for this image. Include tags for: " +
      "- Main subjects/objects " +
      "- Setting/location " +
      "- Colors and style " +
      "- Mood/atmosphere " +
      "- Any notable features"

  /** An image ready to send: its bytes, the media type its bytes are (not its name), and facts read from the file. */
  final case class VisionImage(bytes: Array[Byte], mediaType: ImageMediaType, metadata: ImageMetadata) {
    def base64: String = Base64.getEncoder.encodeToString(bytes)
  }

  /** A model's reply text and the usage the provider reported. */
  final case class VisionReply(text: String, usage: Option[TokenUsage])

  /**
   * Reads the image at `imagePath` for upload. Its media type is sniffed from its bytes, so a JPEG named `.png` is
   * sent as JPEG. PNG, JPEG, GIF and WebP are sent as they are (WebP without a local decode: the JDK has no WebP
   * reader, but every vendor takes it); BMP and TIFF, which no vendor takes, are converted to PNG first. Anything
   * else is an `InvalidInputError`, before any request. A file over `maxBytes` is refused.
   */
  def prepare(imagePath: String, maxBytes: Long, local: LocalImageProcessor): Either[LLMError, VisionImage] =
    for {
      bytes <- BoundedImageIO
        .readBytes(imagePath, maxBytes)
        .toEither
        .left
        .map(e => ProcessingError("encode", s"Failed to read image: ${e.getMessage}", Some(e)))
      mediaType <- ImageSniffer
        .detect(bytes)
        .toRight(InvalidInputError("path", imagePath, "Not a PNG, JPEG, GIF, WebP, BMP or TIFF image"))
      metadata <- local.analyzeImage(imagePath, None).map(_.metadata) match {
        case Left(_) if mediaType == MediaType.WebP => Right(ImageMetadata(originalPath = Some(imagePath)))
        case other                                  => other
      }
      image <- mediaType match {
        case MediaType.Bmp | MediaType.Tiff =>
          local.convertFormat(imagePath, MediaType.Png).map(png => VisionImage(png.data, MediaType.Png, metadata))
        case sendable => Right(VisionImage(bytes, sendable, metadata))
      }
    } yield image

  /**
   * The media type of the file at `imagePath` from its leading bytes; when it cannot be read or is no known format,
   * the type its extension names, else JPEG.
   */
  def sniffFile(imagePath: String): ImageMediaType =
    Try(Paths.get(imagePath)).toOption
      .flatMap(path => Using(Files.newInputStream(path))(_.readNBytes(ImageSniffer.HeaderBytes)).toOption)
      .flatMap(ImageSniffer.detect)
      .orElse(MediaType.imageFromPath(imagePath))
      .getOrElse(MediaType.Jpeg)

  /** A blank API key or model is refused before any request, never sent. */
  def validate(service: String, apiKey: String, model: String): Either[LLMError, Unit] =
    if (apiKey == null || apiKey.trim.isEmpty)
      Left(ConfigurationError(s"$service API key is blank", List("apiKey")))
    else validateModel(service, model)

  /** A blank model is refused before any request. */
  def validateModel(service: String, model: String): Either[LLMError, Unit] =
    if (model == null || model.trim.isEmpty)
      Left(ConfigurationError(s"$service model name is blank", List("model")))
    else Right(())

  /** The result for `reply`: the reply is the description, and the keyword rules fill tags and objects. */
  def analysis(reply: VisionReply, metadata: ImageMetadata): ImageAnalysisResult =
    ImageAnalysisResult(
      description = reply.text,
      confidence = None,
      tags = tags(reply.text),
      objects = objects(reply.text),
      emotions = List.empty,
      text = None,
      metadata = metadata.copy(processedAt = Instant.now()),
      usage = reply.usage
    )

  /** The OCR result: the reply itself, as `text` too. */
  def ocr(reply: VisionReply, metadata: ImageMetadata): ImageAnalysisResult =
    analysis(reply, metadata).copy(text = Some(reply.text))

  private val TagKeywords: List[String] = List(
    "person",
    "people",
    "man",
    "woman",
    "child",
    "baby",
    "dog",
    "cat",
    "animal",
    "car",
    "building",
    "house",
    "tree",
    "outdoor",
    "indoor",
    "landscape",
    "portrait",
    "nature",
    "city",
    "street",
    "water",
    "sky",
    "mountain",
    "beach",
    "food",
    "restaurant",
    "kitchen",
    "bedroom",
    "living room",
    "technology",
    "computer",
    "phone",
    "book",
    "art",
    "painting"
  )

  private val ObjectKeywords: List[String] =
    List("person", "car", "dog", "cat", "building", "tree", "table", "chair")

  /** The plurals of the keywords that do not just add an "s". */
  private val Plurals: Map[String, String] = Map(
    "man"        -> "men",
    "woman"      -> "women",
    "child"      -> "children",
    "baby"       -> "babies",
    "city"       -> "cities",
    "sky"        -> "skies",
    "beach"      -> "beaches",
    "technology" -> "technologies"
  )

  /** A whole-word, case-insensitive match of `keyword` or its plural; the words of a phrase may be split by any space. */
  private def wordPattern(keyword: String): Pattern = {
    def words(phrase: String) = phrase.split(' ').map(Pattern.quote).mkString("\\s+")
    val plural                = Plurals.getOrElse(keyword, keyword + "s")
    Pattern.compile(
      s"\\b(?:${words(keyword)}|${words(plural)})\\b",
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    )
  }

  private val TagPatterns: List[(String, Pattern)]    = TagKeywords.map(k => k -> wordPattern(k))
  private val ObjectPatterns: List[(String, Pattern)] = ObjectKeywords.map(k => k -> wordPattern(k))

  /** The keywords of the fixed tag list that `text` contains as whole words ("street" is not "tree"). */
  def tags(text: String): List[String] =
    TagPatterns.collect { case (keyword, pattern) if pattern.matcher(text).find() => keyword }

  /** The object keywords `text` contains as whole words, with no made-up confidence or bounding box. */
  def objects(text: String): List[DetectedObject] =
    ObjectPatterns.collect { case (keyword, pattern) if pattern.matcher(text).find() => DetectedObject(keyword) }

  /** The reply was cut at the output limit: not a finished answer. */
  def truncated(provider: String, finishReason: String, limit: Int): LLMError =
    ProcessingError(
      "vision-reply",
      s"$provider cut the reply off at the output limit ($finishReason, $limit tokens); raise maxOutputTokens"
    )

  private def noText(provider: ProviderId, why: String): Either[LLMError, VisionReply] =
    Left(ServiceError(200, provider, s"$provider vision API returned no text: $why"))

  private def root(body: String): Option[upickle.core.LinkedHashMap[String, ujson.Value]] =
    Try(ujson.read(body)).toOption.flatMap(_.objOpt)

  private def int(obj: Option[ujson.Value], key: String): Option[Int] =
    obj.flatMap(_.objOpt).flatMap(_.get(key)).flatMap(_.numOpt).map(_.toInt)

  private def usage(prompt: Option[Int], completion: Option[Int], total: Option[Int]): Option[TokenUsage] =
    (prompt, completion) match {
      case (Some(p), Some(c)) =>
        Some(TokenUsage(promptTokens = p, completionTokens = c, totalTokens = total.getOrElse(p + c)))
      case _ => None
    }

  /**
   * An OpenAI chat-completions reply: a `refusal` or the `content_filter` finish is a `ContentFilteredError`, the
   * `length` finish a truncation, and no text, no `choices` or a body that is not JSON a `ServiceError` (status 200).
   */
  def parseOpenAI(body: String, limit: Int): Either[LLMError, VisionReply] = {
    val provider = ProviderId("openai")
    root(body) match {
      case None => noText(provider, "the response body is not a JSON object")
      case Some(json) =>
        json.get("choices").flatMap(_.arrOpt).flatMap(_.headOption).flatMap(_.objOpt) match {
          case None => noText(provider, "the response has no choices")
          case Some(choice) =>
            val message = choice.get("message").flatMap(_.objOpt)
            val text = message
              .flatMap(_.get("content"))
              .map {
                case ujson.Str(s) => s
                case ujson.Arr(parts) =>
                  parts.flatMap(_.objOpt).flatMap(_.get("text")).flatMap(_.strOpt).mkString
                case _ => ""
              }
              .getOrElse("")
            val refusal = message.flatMap(_.get("refusal")).flatMap(_.strOpt).filter(_.trim.nonEmpty)
            val finish  = choice.get("finish_reason").flatMap(_.strOpt).getOrElse("")
            val used = {
              val u = json.get("usage")
              usage(int(u, "prompt_tokens"), int(u, "completion_tokens"), int(u, "total_tokens"))
            }
            if (refusal.isDefined) Left(ContentFilteredError.reply(provider, "refusal").withUsage(used))
            else if (finish == "content_filter")
              Left(ContentFilteredError.reply(provider, finish, text.length).withUsage(used))
            else if (finish == "length") Left(truncated("openai", finish, limit))
            else if (text.trim.isEmpty) noText(provider, s"finish_reason=${if (finish.isEmpty) "none" else finish}")
            else Right(VisionReply(text, used))
        }
    }
  }

  /**
   * An Anthropic Messages reply: every `text` block, joined. The `refusal` stop is a `ContentFilteredError`, the
   * `max_tokens` stop a truncation, and no text, no `content` or a body that is not JSON a `ServiceError` (200).
   */
  def parseAnthropic(body: String, limit: Int): Either[LLMError, VisionReply] = {
    val provider = ProviderId("anthropic")
    root(body) match {
      case None => noText(provider, "the response body is not a JSON object")
      case Some(json) =>
        json.get("content").flatMap(_.arrOpt) match {
          case None => noText(provider, "the response has no content")
          case Some(blocks) =>
            val text = blocks.toSeq
              .flatMap(_.objOpt)
              .filter(_.get("type").flatMap(_.strOpt).contains("text"))
              .flatMap(_.get("text").flatMap(_.strOpt))
              .mkString
            val stop = json.get("stop_reason").flatMap(_.strOpt).getOrElse("")
            val used = {
              val u = json.get("usage")
              usage(int(u, "input_tokens"), int(u, "output_tokens"), None)
            }
            if (stop == "refusal") Left(ContentFilteredError.reply(provider, stop, text.length).withUsage(used))
            else if (stop == "max_tokens") Left(truncated("anthropic", stop, limit))
            else if (text.trim.isEmpty) noText(provider, s"stop_reason=${if (stop.isEmpty) "none" else stop}")
            else Right(VisionReply(text, used))
        }
    }
  }

  /** Gemini's filter finish reasons: a reply stopped by one is a `ContentFilteredError`, text or not. */
  private val GeminiFilterReasons: Set[String] = Set(
    "SAFETY",
    "RECITATION",
    "PROHIBITED_CONTENT",
    "BLOCKLIST",
    "SPII",
    "IMAGE_SAFETY",
    "IMAGE_PROHIBITED_CONTENT",
    "IMAGE_RECITATION"
  )

  /**
   * Gemini's `usageMetadata`, read as the chat client reads it: `thoughtsTokenCount` is billed as output but is not
   * part of `candidatesTokenCount`, which is absent when the model wrote nothing.
   */
  private def geminiUsage(metadata: Option[ujson.Value]): Option[TokenUsage] =
    int(metadata, "promptTokenCount").map { prompt =>
      val completion = int(metadata, "candidatesTokenCount").getOrElse(0)
      val thoughts   = int(metadata, "thoughtsTokenCount")
      TokenUsage(
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = int(metadata, "totalTokenCount").getOrElse(prompt + completion + thoughts.getOrElse(0)),
        thinkingTokens = thoughts,
        cachedTokens = int(metadata, "cachedContentTokenCount")
      )
    }

  /**
   * A Gemini generateContent reply: the first candidate's text parts, thoughts left out. A blocked prompt or a filter
   * finish is a `ContentFilteredError`, `MAX_TOKENS` a truncation, and no text or a body that is not JSON a
   * `ServiceError` (200) naming why.
   */
  def parseGemini(body: String, limit: Int): Either[LLMError, VisionReply] = {
    val provider = ProviderId("gemini")
    root(body) match {
      case None => noText(provider, "the response body is not a JSON object")
      case Some(json) =>
        val candidate = json.get("candidates").flatMap(_.arrOpt).flatMap(_.headOption).flatMap(_.objOpt)
        val text = candidate
          .flatMap(_.get("content"))
          .flatMap(_.objOpt)
          .flatMap(_.get("parts"))
          .flatMap(_.arrOpt)
          .map(_.toSeq.flatMap(_.objOpt).filterNot(_.get("thought").exists(_.boolOpt.contains(true))))
          .map(_.flatMap(_.get("text").flatMap(_.strOpt)).mkString)
          .getOrElse("")
        val blockReason = json.get("promptFeedback").flatMap(_.objOpt).flatMap(_.get("blockReason")).flatMap(_.strOpt)
        val finish      = candidate.flatMap(_.get("finishReason")).flatMap(_.strOpt)
        val used        = geminiUsage(json.get("usageMetadata"))
        (blockReason, finish) match {
          case (Some(b), _) => Left(ContentFilteredError.prompt(provider, b).withUsage(used))
          case (_, Some(f)) if GeminiFilterReasons.contains(f) =>
            Left(ContentFilteredError.reply(provider, f, text.length).withUsage(used))
          case (_, Some("MAX_TOKENS")) => Left(truncated("gemini", "MAX_TOKENS", limit))
          case _ if text.trim.nonEmpty => Right(VisionReply(text, used))
          case (_, Some(f))            => noText(provider, s"candidate finished with finishReason=$f and no text")
          case _                       => noText(provider, "no candidates with text in the response")
        }
    }
  }
}
