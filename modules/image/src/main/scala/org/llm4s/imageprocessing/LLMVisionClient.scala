package org.llm4s.imageprocessing

import org.llm4s.error.{ CancelledError, ProcessingError, ServiceError }
import org.llm4s.imageprocessing.provider.{ LocalImageProcessor, VisionSupport }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, ContentPart, Conversation, FinishReason, UserMessage }
import org.llm4s.media.{ ImageMediaType, MediaSource }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

/**
 * An [[ImageProcessingClient]] over any vision-capable [[org.llm4s.llmconnect.LLMClient LLMClient]] (#3155): the
 * image goes to the model as a `ContentPart.Image` beside the prompt, through the provider's own client, so the
 * call honours its config, credentials, retries and tracing, and the result carries the provider's token usage.
 *
 * The image's media type is read from its bytes; BMP and TIFF, which no vendor takes, are converted to PNG, and
 * WebP is sent as it is. An image part is at most `ContentPart.MaxInlineBytes` (5 MiB): a larger file is refused
 * before any call, so resize it first with [[preprocessImage]] or [[resizeImage]].
 *
 * A reply cut at the output limit (`FinishReason.Length`) is a `ProcessingError`: raise `maxTokens` in `options`.
 * A reply with no text is a `ServiceError` (status 200). A filtered reply is the client's `ContentFilteredError`.
 *
 * `preprocessImage`, `convertFormat` and `resizeImage` run locally, with no call.
 *
 * @param llm the client the image is sent through; its model must accept image input
 * @param options the options of every call, for example `CompletionOptions().withMaxTokens(4096)`
 * @param local the processor that reads, converts and transforms the image
 */
final class LLMVisionClient(
  llm: LLMClient,
  options: CompletionOptions = CompletionOptions(),
  local: LocalImageProcessor = new LocalImageProcessor()
) extends ImageProcessingClient {

  override def analyzeImage(imagePath: String, prompt: Option[String] = None): Result[ImageAnalysisResult] =
    ask(imagePath, prompt.getOrElse(VisionSupport.DefaultPrompt)).map { case (reply, image) =>
      VisionSupport.analysis(reply, image.metadata)
    }

  /**
   * Transcribes the text visible in the image: the model's reply itself, also in the result's `text`.
   *
   * @param imagePath the image file
   * @return the analysis, whose `description` and `text` are the transcription
   */
  def extractText(imagePath: String): Result[ImageAnalysisResult] =
    ask(imagePath, VisionSupport.OcrPrompt).map { case (reply, image) => VisionSupport.ocr(reply, image.metadata) }

  /**
   * The names of a fixed list of objects (person, car, dog, cat, building, tree, table, chair) that the model's
   * reply mentions as whole words. Their confidence and bounding box are `None`: the reply is not parsed for them.
   */
  def detectObjects(imagePath: String): Result[List[DetectedObject]] =
    analyzeImage(imagePath, Some(VisionSupport.ObjectsPrompt)).map(_.objects)

  /** The words of a fixed tag list that the model's reply to a tagging prompt contains as whole words. */
  def generateTags(imagePath: String): Result[List[String]] =
    analyzeImage(imagePath, Some(VisionSupport.TagsPrompt)).map(_.tags)

  override def preprocessImage(imagePath: String, operations: List[ImageOperation]): Result[ProcessedImage] =
    local.preprocessImage(imagePath, operations)

  override def convertFormat(imagePath: String, targetFormat: ImageMediaType): Result[ProcessedImage] =
    local.convertFormat(imagePath, targetFormat)

  override def resizeImage(
    imagePath: String,
    width: Int,
    height: Int,
    maintainAspectRatio: Boolean = true
  ): Result[ProcessedImage] =
    local.resizeImage(imagePath, width, height, maintainAspectRatio)

  private def ask(imagePath: String, prompt: String): Result[(VisionSupport.VisionReply, VisionSupport.VisionImage)] =
    CancelledError.attempt("vision.analyzeImage") {
      for {
        image      <- VisionSupport.prepare(imagePath, ContentPart.MaxInlineBytes.toLong, local)
        part       <- ContentPart.image(MediaSource.Inline(IArray.from(image.bytes)), image.mediaType)
        completion <- llm.complete(Conversation(Seq(UserMessage(Vector(ContentPart.Text(prompt), part)))), options)
        reply <- completion.finishReason match {
          case FinishReason.Length =>
            Left(
              ProcessingError(
                "vision-reply",
                s"the reply was cut off at the output limit (maxTokens ${options.maxTokens.fold("unset")(_.toString)}); " +
                  "raise maxTokens in the options"
              )
            )
          case _ if completion.content.trim.isEmpty =>
            Left(
              ServiceError(
                200,
                llm.providerId.getOrElse(ProviderId("unknown")),
                s"the model returned no text (finish reason ${completion.finishReason.name})"
              )
            )
          case _ => Right(VisionSupport.VisionReply(completion.content, completion.usage))
        }
      } yield (reply, image)
    }
}
