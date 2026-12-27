package org.llm4s.imageprocessing.provider.geminiclient

import org.llm4s.imageprocessing._
import org.llm4s.imageprocessing.config.GeminiVisionConfig
import org.llm4s.imageprocessing.provider.{ BoundedImageIO, LocalImageProcessor, VisionSupport }
import org.llm4s.error.{ CancelledError, ConfigurationError, LLMError, ServiceError }
import org.llm4s.http.{ HttpClientOptions, Llm4sHttpClient }
import org.llm4s.media.ImageMediaType
import org.llm4s.types.ProviderModelTypes.ProviderId
import ujson.read

import java.util.Base64
import scala.util.Try
import org.llm4s.util.Redaction

/**
 * Google Gemini Vision client for AI-powered image analysis.
 *
 * Sends multimodal requests (image + text prompt) to the Gemini
 * generateContent REST endpoint and returns structured analysis results.
 *
 * The API key is sent in the `x-goog-api-key` request header, never in the URL, so it cannot
 * reach a log line or an error message through the URL.
 *
 * Failures are returned, not thrown: an HTTP error status is an [[org.llm4s.error.ServiceError]]
 * carrying the status code; a timeout, connection failure or interruption is the typed
 * [[org.llm4s.error.TimeoutError]], [[org.llm4s.error.NetworkError]] or
 * [[org.llm4s.error.CancelledError]]; a blocked prompt or a candidate stopped by a filter (`SAFETY`,
 * `RECITATION` and the others) is a [[org.llm4s.error.ContentFilteredError]]; a reply cut at
 * `config.maxOutputTokens` (`MAX_TOKENS`) is a `ProcessingError`; a reply with no text or a body that is not
 * Gemini JSON is a [[org.llm4s.error.ServiceError]] with status 200, never a made-up description.
 *
 * @param config [[org.llm4s.imageprocessing.config.GeminiVisionConfig GeminiVisionConfig]] containing the API key, model, and base URL.
 * @param httpClient the HTTP transport; defaults to the JDK client honouring `config.connectTimeout`.
 */
@deprecated(
  "use ImageProcessing.visionClient(llmClient), which reports usage and honours the provider's config",
  since = "1.1.0"
)
class GeminiVisionClient(config: GeminiVisionConfig, httpClient: Llm4sHttpClient)
    extends org.llm4s.imageprocessing.ImageProcessingClient {

  def this(config: GeminiVisionConfig) =
    this(config, Llm4sHttpClient.create(HttpClientOptions(connectTimeout = Some(config.connectTimeout))))

  private val localProcessor = new LocalImageProcessor()

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  /**
   * Analyses an image using the Google Gemini Vision API.
   *
   * @param imagePath Path to the image file to analyse.
   * @param prompt    Optional custom prompt; a default comprehensive prompt is used when absent.
   * @return Either an [[org.llm4s.error.LLMError LLMError]] on failure or an [[org.llm4s.imageprocessing.ImageAnalysisResult ImageAnalysisResult]].
   */
  override def analyzeImage(
    imagePath: String,
    prompt: Option[String] = None
  ): Either[LLMError, ImageAnalysisResult] =
    ask(imagePath, prompt.getOrElse(VisionSupport.DefaultPrompt)).map { case (reply, image) =>
      VisionSupport.analysis(reply, image.metadata)
    }

  /**
   * Transcribes the text visible in the image: the model's reply itself.
   *
   * @param imagePath Path to the image file containing text
   * @return Either an LLMError, or the reply
   */
  def extractText(imagePath: String): Either[LLMError, String] =
    ask(imagePath, VisionSupport.OcrPrompt).map(_._1.text)

  /**
   * The names of a fixed list of objects (person, car, dog, cat, building, tree, table, chair) the model's reply
   * mentions as whole words. Confidence and bounding box are `None`: the reply is not parsed for them.
   */
  def detectObjects(imagePath: String): Either[LLMError, List[DetectedObject]] =
    analyzeImage(imagePath, Some(VisionSupport.ObjectsPrompt)).map(_.objects)

  /** The words of a fixed tag list the model's reply to a tagging prompt contains as whole words. */
  def generateTags(imagePath: String): Either[LLMError, List[String]] =
    analyzeImage(imagePath, Some(VisionSupport.TagsPrompt)).map(_.tags)

  private def ask(
    imagePath: String,
    prompt: String
  ): Either[LLMError, (VisionSupport.VisionReply, VisionSupport.VisionImage)] =
    CancelledError.attempt("gemini-vision.analyzeImage") {
      for {
        _              <- validateConfig()
        image          <- VisionSupport.prepare(imagePath, BoundedImageIO.MaxUploadBytes, localProcessor)
        visionResponse <- callGeminiVisionAPI(image.base64, prompt, image.mediaType)
      } yield (visionResponse, image)
    }

  override def preprocessImage(
    imagePath: String,
    operations: List[ImageOperation]
  ): Either[LLMError, ProcessedImage] =
    localProcessor.preprocessImage(imagePath, operations)

  override def convertFormat(
    imagePath: String,
    targetFormat: ImageMediaType
  ): Either[LLMError, ProcessedImage] =
    localProcessor.convertFormat(imagePath, targetFormat)

  override def resizeImage(
    imagePath: String,
    width: Int,
    height: Int,
    maintainAspectRatio: Boolean = true
  ): Either[LLMError, ProcessedImage] =
    localProcessor.resizeImage(imagePath, width, height, maintainAspectRatio)

  // ---- additional Gemini-specific helpers ----

  /**
   * Encodes the image at `imagePath` to a Base64 string.
   *
   * @param imagePath Absolute or relative path to the image file.
   * @return [[scala.util.Try]] wrapping the Base64 string on success.
   */
  def encodeImageToBase64(imagePath: String): Try[String] =
    BoundedImageIO
      .readBytes(imagePath, BoundedImageIO.MaxUploadBytes)
      .map(imageBytes => Base64.getEncoder.encodeToString(imageBytes))

  /**
   * The media type of the image, read from its leading bytes; for a file that cannot be read or is no known
   * format, the one its extension names, else JPEG.
   *
   * @param imagePath Path to the image file.
   * @return the [[org.llm4s.media.MediaType MediaType]] the bytes are.
   */
  def detectMediaType(imagePath: String): ImageMediaType =
    VisionSupport.sniffFile(imagePath)

  // ---- private helpers ----

  private def validateConfig(): Either[LLMError, Unit] =
    // A key from apiKeyProvider is checked when it is read, per request.
    if (config.apiKeyProvider.isEmpty && config.apiKey.reveal.trim.isEmpty)
      Left(ConfigurationError("Gemini vision API key is blank", List("apiKey")))
    else if (config.model.trim.isEmpty)
      Left(ConfigurationError("Gemini vision model name is blank", List("model")))
    // The model is a path segment of the URL: anything but a model id's characters could change the path.
    else if (!ModelId.matches(config.model))
      Left(
        ConfigurationError(
          s"Gemini vision model name '${config.model}' is not a model id (letters, digits, '.', '-', '_')",
          List("model")
        )
      )
    else Right(())

  private val ModelId = "[A-Za-z0-9][A-Za-z0-9._-]*".r

  private def callGeminiVisionAPI(
    base64Image: String,
    prompt: String,
    mediaType: ImageMediaType
  ): Either[LLMError, VisionSupport.VisionReply] = config.currentApiKey().flatMap { apiKey =>
    val requestBody = GeminiRequestBody.serialize(prompt, base64Image, mediaType, config.maxOutputTokens)
    // The key goes in a header: a query-string key is echoed by URI parse errors and could be
    // captured by proxies and access logs.
    val url     = s"${config.baseUrl.replaceAll("/+$", "")}/models/${config.model}:generateContent"
    val headers = Map("Content-Type" -> "application/json", "x-goog-api-key" -> apiKey.reveal)

    logger.debug(s"[GeminiVisionClient] Sending request to $url")

    httpClient.post(url, headers, requestBody, config.requestTimeout).flatMap { response =>
      if (response.statusCode == 200) VisionSupport.parseGemini(response.body, config.maxOutputTokens)
      else {
        val errorMessage = describeError(response.statusCode, response.body)
        logger.error(
          "[GeminiVisionClient] HTTP error {}: {}",
          response.statusCode.asInstanceOf[AnyRef],
          Redaction.safeBody(response.body)
        )
        Left(
          ServiceError(response.statusCode, ProviderId("gemini"), s"Gemini Vision API call failed - $errorMessage")
        )
      }
    }
  }

  private def describeError(statusCode: Int, responseBody: String): String = {
    val detail = Try(read(responseBody)).toOption
      .flatMap(_.objOpt)
      .flatMap(_.get("error"))
      .flatMap(_.objOpt)
      .flatMap { err =>
        val message = err.get("message").flatMap(_.strOpt)
        val status  = err.get("status").flatMap(_.strOpt)
        (message, status) match {
          case (Some(msg), Some(st)) => Some(s"$st: $msg")
          case (Some(msg), None)     => Some(msg)
          case _                     => None
        }
      }
      .map(Redaction.safeBody(_, 512))
      .getOrElse(Redaction.safeBody(responseBody, 512))
    s"Status $statusCode: $detail"
  }
}
