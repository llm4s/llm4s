package org.llm4s.imageprocessing

import org.llm4s.security.Secret
import org.llm4s.imageprocessing.config._
import org.llm4s.imageprocessing.provider._
import org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient
import org.llm4s.imageprocessing.provider.geminiclient.GeminiVisionClient
import org.llm4s.error.LLMError
import org.llm4s.media.ImageMediaType
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.CompletionOptions

import scala.concurrent.{ Future, ExecutionContext, blocking }

/**
 * Factory object for creating image processing clients.
 *
 * This provides a unified API for image preprocessing capabilities including:
 * - Image format conversion and resizing
 * - Image analysis and description generation
 * - Integration with vision-enabled LLMs: [[visionClient]] over any `LLMClient`
 */
object ImageProcessing {

  /**
   * A vision client over `llm`, any [[org.llm4s.llmconnect.LLMClient LLMClient]] whose model accepts image input:
   * the image is sent as a `ContentPart.Image` through the provider's own client, so the call uses its config,
   * credentials, retries and tracing, and the result carries the token usage it reported. This replaces the
   * three bespoke vision clients.
   *
   * @param llm the client to send the image through, e.g. from `LLMConnect.getClient`
   * @param options the options of every call; set `maxTokens` to bound the reply (a reply cut at it is a `Left`)
   * @return an [[LLMVisionClient]]
   */
  def visionClient(llm: LLMClient, options: CompletionOptions = CompletionOptions()): LLMVisionClient =
    new LLMVisionClient(llm, options)

  /**
   * Creates an OpenAI Vision client for image analysis.
   *
   * @param apiKey OpenAI API key
   * @param model Vision model to use: required, since a fixed default is retired by the vendor in time
   * @return ImageProcessingClient instance
   */
  @deprecated("use visionClient(llmClient) over an OpenAI LLMClient", since = "1.1.0")
  def openAIVisionClient(
    apiKey: String,
    model: String
  ): ImageProcessingClient = {
    val config = OpenAIVisionConfig(Secret(apiKey), model)
    new OpenAIVisionClient(config)
  }

  /**
   * Creates an Anthropic Claude Vision client for image analysis.
   *
   * @param apiKey Anthropic API key
   * @param model Claude model to use: required, since a fixed default is retired by the vendor in time
   * @return ImageProcessingClient instance
   */
  @deprecated("use visionClient(llmClient) over an Anthropic LLMClient", since = "1.1.0")
  def anthropicVisionClient(
    apiKey: String,
    model: String
  ): ImageProcessingClient = {
    val config = AnthropicVisionConfig(Secret(apiKey), model)
    new AnthropicVisionClient(config)
  }

  /**
   * Creates a Google Gemini Vision client for image analysis.
   *
   * @param apiKey Google API key
   * @param model  Gemini model to use (default: gemini-3.6-flash)
   * @return ImageProcessingClient instance
   */
  @deprecated("use visionClient(llmClient) over a Gemini LLMClient", since = "1.1.0")
  def geminiVisionClient(
    apiKey: String,
    model: String = "gemini-3.6-flash"
  ): ImageProcessingClient = {
    val config = GeminiVisionConfig(Secret(apiKey), model)
    new GeminiVisionClient(config)
  }

  /**
   * Creates a local image processor for basic image operations.
   * This doesn't require external API calls.
   *
   * @return ImageProcessingClient instance
   */
  def localImageProcessor(): ImageProcessingClient =
    new LocalImageProcessor()
}

/**
 * Main interface for image processing operations.
 */
trait ImageProcessingClient {

  /**
   * Analyzes an image and returns a description.
   *
   * @param imagePath Path to the image file
   * @param prompt Optional prompt to guide the analysis
   * @return Either error or image analysis result
   */
  def analyzeImage(
    imagePath: String,
    prompt: Option[String] = None
  ): Either[LLMError, ImageAnalysisResult]

  /**
   * Asynchronously analyzes an image and returns a description.
   *
   * Default implementation wraps the synchronous call in a Future
   * with an explicit blocking boundary to avoid starving compute pools.
   *
   * @param imagePath Path to the image file
   * @param prompt Optional prompt to guide the analysis
   * @param ec ExecutionContext for async execution
   * @return Future containing either error or image analysis result
   */
  def analyzeImageAsync(
    imagePath: String,
    prompt: Option[String] = None
  )(implicit ec: ExecutionContext): Future[Either[LLMError, ImageAnalysisResult]] =
    Future {
      blocking {
        analyzeImage(imagePath, prompt)
      }
    }.recover { case ex => Left(org.llm4s.error.Safety.fromThrowable(ex)) }

  /**
   * Preprocesses an image with specified operations.
   *
   * @param imagePath Path to the input image
   * @param operations List of preprocessing operations to apply
   * @return Either error or processed image
   */
  def preprocessImage(
    imagePath: String,
    operations: List[ImageOperation]
  ): Either[LLMError, ProcessedImage]

  /**
   * Converts image format.
   *
   * @param imagePath Path to the input image
   * @param targetFormat Target image format
   * @return Either error or converted image
   */
  def convertFormat(
    imagePath: String,
    targetFormat: ImageMediaType
  ): Either[LLMError, ProcessedImage]

  /**
   * Resizes an image to specified dimensions.
   *
   * @param imagePath Path to the input image
   * @param width Target width
   * @param height Target height
   * @param maintainAspectRatio Whether to maintain aspect ratio
   * @return Either error or resized image
   */
  def resizeImage(
    imagePath: String,
    width: Int,
    height: Int,
    maintainAspectRatio: Boolean = true
  ): Either[LLMError, ProcessedImage]
}
