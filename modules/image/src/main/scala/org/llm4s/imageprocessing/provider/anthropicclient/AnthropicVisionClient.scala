package org.llm4s.imageprocessing.provider.anthropicclient

import org.llm4s.imageprocessing._
import org.llm4s.imageprocessing.config.AnthropicVisionConfig
import org.llm4s.imageprocessing.provider.{ BoundedImageIO, LocalImageProcessor, VisionSupport }
import org.llm4s.media.ImageMediaType
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError, ServiceError }
import org.llm4s.http.{ HttpClientOptions, Llm4sHttpClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.security.Secret
import org.llm4s.types.Result
import ujson.read

import java.util.Base64
import scala.util.Try
import org.llm4s.util.Redaction

/**
 * Anthropic Claude Vision client: sends an image and a prompt to Anthropic's Messages API.
 *
 * The image's media type is read from its bytes, BMP and TIFF are converted to PNG, and WebP is sent as it is. The
 * reply limit is `config.maxOutputTokens`; a reply cut at it, a refusal and a reply with no text are each a `Left`.
 * A blank API key or model is a `ConfigurationError` before any request.
 */
@deprecated(
  "use ImageProcessing.visionClient(llmClient), which reports usage and honours the provider's config",
  since = "1.1.0"
)
class AnthropicVisionClient(config: AnthropicVisionConfig) extends org.llm4s.imageprocessing.ImageProcessingClient {

  private val localProcessor = new LocalImageProcessor()

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  private val httpClient = Llm4sHttpClient.create(HttpClientOptions(connectTimeout = Some(config.connectTimeout)))

  /**
   * Analyzes an image using Anthropic's Claude Vision API.
   *
   * @param imagePath Path to the image file to analyze
   * @param prompt Optional custom prompt for the analysis. If not provided, uses a default comprehensive prompt
   * @return Either an LLMError if the analysis fails, or an ImageAnalysisResult with the analysis details
   */
  override def analyzeImage(
    imagePath: String,
    prompt: Option[String] = None
  ): Either[LLMError, ImageAnalysisResult] =
    ask(imagePath, prompt.getOrElse(VisionSupport.DefaultPrompt)).map { case (reply, image) =>
      VisionSupport.analysis(reply, image.metadata)
    }

  private def ask(imagePath: String, prompt: String): Result[(VisionSupport.VisionReply, VisionSupport.VisionImage)] =
    CancelledError.attempt("anthropic-vision.analyzeImage") {
      for {
        // one key per operation: the one checked is the one sent
        apiKey         <- config.currentApiKey()
        _              <- VisionSupport.validate("Anthropic vision", apiKey.reveal, config.model)
        image          <- VisionSupport.prepare(imagePath, BoundedImageIO.MaxUploadBytes, localProcessor)
        visionResponse <- callAnthropicVisionAPI(image.base64, prompt, image.mediaType, apiKey)
      } yield (visionResponse, image)
    }

  /**
   * Preprocesses an image by applying a sequence of operations.
   *
   * @param imagePath Path to the image file to preprocess
   * @param operations List of image operations to apply (resize, crop, rotate, etc.)
   * @return Either an LLMError if preprocessing fails, or a ProcessedImage with the result
   */
  override def preprocessImage(
    imagePath: String,
    operations: List[ImageOperation]
  ): Either[LLMError, ProcessedImage] =
    // Delegate preprocessing to local processor
    localProcessor.preprocessImage(imagePath, operations)

  /**
   * Converts an image from one format to another.
   *
   * @param imagePath Path to the source image file
   * @param targetFormat The desired output format (JPEG, PNG, GIF, BMP)
   * @return Either an LLMError if conversion fails, or a ProcessedImage in the new format
   */
  override def convertFormat(
    imagePath: String,
    targetFormat: ImageMediaType
  ): Either[LLMError, ProcessedImage] =
    // Delegate format conversion to local processor
    localProcessor.convertFormat(imagePath, targetFormat)

  /**
   * Resizes an image to specified dimensions.
   *
   * @param imagePath Path to the image file to resize
   * @param width Target width in pixels
   * @param height Target height in pixels
   * @param maintainAspectRatio If true, maintains the original aspect ratio (default: true)
   * @return Either an LLMError if resizing fails, or a ProcessedImage with new dimensions
   */
  override def resizeImage(
    imagePath: String,
    width: Int,
    height: Int,
    maintainAspectRatio: Boolean = true
  ): Either[LLMError, ProcessedImage] =
    // Delegate resizing to local processor
    localProcessor.resizeImage(imagePath, width, height, maintainAspectRatio)

  // Additional methods specific to Anthropic Vision

  /**
   * Performs Optical Character Recognition (OCR) on the image using Claude Vision.
   * Extracts and transcribes all visible text from the image.
   *
   * @param imagePath Path to the image file containing text
   * @return Either an LLMError if extraction fails, or the extracted text as a String
   */
  def extractText(imagePath: String): Either[LLMError, String] =
    ask(imagePath, VisionSupport.OcrPrompt).map(_._1.text)

  /**
   * Identifies and describes objects in the image with confidence scores.
   * Uses Claude Vision to detect and locate objects within the image.
   *
   * @param imagePath Path to the image file to analyze
   * @return Either an LLMError if detection fails, or a List of DetectedObject with labels and confidence scores
   */
  def detectObjects(imagePath: String): Either[LLMError, List[DetectedObject]] =
    analyzeImage(imagePath, Some(VisionSupport.ObjectsPrompt)).map(_.objects)

  /**
   * Generates descriptive tags for the image content.
   * Creates semantic tags that categorize and describe the image's content, style, and mood.
   *
   * @param imagePath Path to the image file to analyze
   * @return Either an LLMError if tagging fails, or a List of descriptive tags
   */
  def generateTags(imagePath: String): Either[LLMError, List[String]] =
    analyzeImage(imagePath, Some(VisionSupport.TagsPrompt)).map(_.tags)

  // Private helper methods

  /**
   * Encodes an image file to Base64 format for API transmission.
   *
   * @param imagePath Path to the image file to encode
   * @return Try containing the Base64-encoded string, or failure if encoding fails
   */
  def encodeImageToBase64(imagePath: String): Try[String] =
    BoundedImageIO
      .readBytes(imagePath, BoundedImageIO.MaxUploadBytes)
      .map(imageBytes => Base64.getEncoder.encodeToString(imageBytes))

  /**
   * The media type of an image file, read from its leading bytes; for a file that cannot be read or is not a known
   * image format, the one its extension names, else JPEG. `analyzeImage` reads the bytes itself and refuses a file
   * that is no known format.
   *
   * @param imagePath Path to the image file
   * @return the image media type the bytes are
   */
  def detectMediaType(imagePath: String): ImageMediaType =
    VisionSupport.sniffFile(imagePath)

  private def callAnthropicVisionAPI(
    base64Image: String,
    prompt: String,
    mediaType: ImageMediaType,
    apiKey: Secret
  ): Result[VisionSupport.VisionReply] =
    // Serializing is the only step that can throw; the HTTP client returns failures as a Left
    Try(
      AnthropicRequestBody.serialize(
        model = config.model,
        maxTokens = config.maxOutputTokens,
        prompt = prompt,
        base64Image = base64Image,
        mediaType = mediaType
      )
    ).toEither.left
      .map(e =>
        ProcessingError("vision-request", s"Anthropic Vision API request could not be built: ${e.getMessage}", Some(e))
      )
      .flatMap { requestBody =>
        // a trailing "/" on the base URL would otherwise double the separator
        val endpoint = s"${config.baseUrl.replaceAll("/+$", "")}/v1/messages"
        val headers =
          Map(
            "Content-Type"      -> "application/json",
            "x-api-key"         -> apiKey.reveal,
            "anthropic-version" -> "2023-06-01"
          )
        httpClient.post(endpoint, headers, requestBody, config.requestTimeout) match {
          // A failure of the call itself (cancelled, timed out, not connected) is the HTTP client's error, as it is.
          case Left(error)     => Left(error)
          case Right(response) =>
            // As the `Try(...).flatMap` this replaced did: an exception while reading the reply (a 200
            // without `choices`, an error body that is not an object) is a failed call, not a throw.
            Try(response.statusCode match {
              case 200 =>
                VisionSupport.parseAnthropic(response.body, config.maxOutputTokens)
              case statusCode =>
                val responseBody = response.body
                val errorMessage =
                  Try(read(responseBody)).toOption
                    .flatMap(js => js.obj.get("error"))
                    .map { err =>
                      val message   = err.obj.get("message").flatMap(_.strOpt)
                      val errorType = err.obj.get("type").flatMap(_.strOpt)
                      (message, errorType) match {
                        case (Some(msg), Some(typ)) => s"$typ: $msg"
                        case (Some(msg), None)      => msg
                        case _                      => responseBody
                      }
                    }
                    .map(d => s"Status $statusCode: ${Redaction.safeBody(d)}")
                    .getOrElse(s"Status $statusCode: ${Redaction.safeBody(responseBody)}")

                // Log a redacted, truncated version to avoid leaking very large or sensitive payloads
                logger.error(
                  "[AnthropicVisionClient] HTTP error {}: {}",
                  statusCode.asInstanceOf[AnyRef],
                  Redaction.safeBody(responseBody)
                )
                Left(visionFailed(statusCode, s"Anthropic API call failed - $errorMessage"))
            }).fold(e => Left(visionFailed(response.statusCode, e.getMessage)), identity)
        }
      }

  private def visionFailed(statusCode: Int, detail: String): LLMError =
    ServiceError(statusCode, ProviderId("anthropic"), s"Anthropic Vision API call failed: $detail")
}
