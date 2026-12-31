package org.llm4s.imagegeneration

import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.security.Secret
import org.llm4s.types.Result
import java.time.Instant
import scala.concurrent.duration.*
import org.llm4s.media.{ ImageMediaType, MediaType }
import java.nio.file.Path
import org.llm4s.imagegeneration.provider.{
  HttpClient,
  HuggingFaceClient,
  OpenAIImageClient,
  StableDiffusionClient,
  StabilityAIClient
}

import scala.annotation.unused
import scala.util.Try
import scala.concurrent.{ Future, ExecutionContext }
import org.llm4s.metrics.MetricsCollector
import org.llm4s.trace.Tracing
import org.llm4s.error.{ CancelledError, LLMError }

// ===== ERROR HANDLING =====

/**
 * Why an image generation call failed.
 *
 * An [[org.llm4s.error.LLMError]], so the client methods can return
 * [[org.llm4s.error.CancelledError]] when their thread is interrupted - the contract of every llm4s
 * client - next to these cases: they return `Either[LLMError, _]`.
 *
 * Every case says whether trying again can help, with `isRetryable`
 * ([[org.llm4s.error.LLMError.isRetryable]], which the retry policies apply). Retryable: [[ImageRateLimitError]], and an [[ImageServiceError]] whose status
 * is transient (see [[ImageServiceError.isTransientStatus]]). Everything else is not: a rejected credential, request
 * or prompt gets the same answer on the next call, and an [[ImageUnknownError]] is not retried blindly.
 *
 * The cases that would share a name with an [[org.llm4s.error]] type carry an `Image` prefix
 * (`ImageAuthenticationError`, `ImageRateLimitError`, `ImageServiceError`, `ImageValidationError`,
 * `ImageUnknownError`): both families are `LLMError`s, so a match on the wrong one would compile and never fire.
 */
sealed trait ImageGenerationError extends LLMError {
  def message: String
}

case class ImageAuthenticationError(message: String) extends ImageGenerationError

/**
 * The provider refused the call because of a rate limit (HTTP 429).
 *
 * @param retryAfter the delay the provider asked for in its `Retry-After` header, which the retry policies wait instead
 *                   of their own backoff; `None` when it sent none, or one that cannot be read
 */
case class ImageRateLimitError(message: String, override val retryAfter: Option[FiniteDuration] = None)
    extends ImageGenerationError {
  override def isRetryable: Boolean = true
}

/**
 * The provider's service failed or refused the call, with the HTTP status it answered (`0` when it did not
 * answer at all, as in a failed health check).
 *
 * Whether trying again can help follows from the status, which a class cannot express by itself, so there
 * are two cases behind this type and [[ImageServiceError.apply]] picks one: a transient status gives an
 * error that is `isRetryable`, any other one that is not. Build it with
 * `ImageServiceError(message, status)` and match it with `case ImageServiceError(message, status)`.
 */
sealed trait ImageServiceError extends ImageGenerationError {
  def statusCode: Int
  override def code: Option[String] = Some(statusCode.toString)
}

object ImageServiceError {

  /** Statuses worth retrying: no answer (0), request timeout (408), rate limited (429) and every 5xx. */
  def isTransientStatus(statusCode: Int): Boolean =
    statusCode == 0 || statusCode == 408 || statusCode == 429 || statusCode >= 500

  def apply(message: String, statusCode: Int): ImageServiceError =
    if (isTransientStatus(statusCode)) TransientImageServiceError(message, statusCode)
    else RejectedImageServiceError(message, statusCode)

  def unapply(error: ImageServiceError): Some[(String, Int)] = Some((error.message, error.statusCode))
}

/** An [[ImageServiceError]] with a transient status: trying again can help. */
final case class TransientImageServiceError(message: String, statusCode: Int) extends ImageServiceError {
  override def isRetryable: Boolean = true
}

/** An [[ImageServiceError]] the provider refused for good: the same call gets the same answer. */
final case class RejectedImageServiceError(message: String, statusCode: Int) extends ImageServiceError

case class ImageValidationError(message: String)       extends ImageGenerationError
case class InvalidPromptError(message: String)         extends ImageGenerationError
case class InsufficientResourcesError(message: String) extends ImageGenerationError
case class UnsupportedOperation(message: String)       extends ImageGenerationError
case class ImageUnknownError(throwable: Throwable) extends ImageGenerationError {
  def message: String = throwable.getMessage
}

private[imagegeneration] object ImageErrors {

  /**
   * What a failed call is: a [[org.llm4s.error.CancelledError]] if `t` is a cancellation - the thread is
   * interrupted, or `t` has an interruption among its causes (design section 4.4) - otherwise
   * `otherwise(t)`.
   */
  def fromThrowable(t: Throwable, operation: String)(otherwise: Throwable => LLMError): LLMError =
    CancelledError.fromThrowable(t, operation).getOrElse(otherwise(t))
}

// ===== MODELS =====

/** Image size enumeration */
sealed trait ImageSize {
  def width: Int
  def height: Int
  def description: String = s"${width}x$height"
}

object ImageSize {
  case object Auto extends ImageSize {
    val width                        = 0
    val height                       = 0
    override def description: String = "auto"
  }
  case object Square512 extends ImageSize {
    val width  = 512
    val height = 512
  }
  case object Square1024 extends ImageSize {
    val width  = 1024
    val height = 1024
  }
  case object Landscape768x512 extends ImageSize {
    val width  = 768
    val height = 512
  }
  case object Portrait512x768 extends ImageSize {
    val width  = 512
    val height = 768
  }
  // New sizes for GPT Image models
  case object Landscape1536x1024 extends ImageSize {
    val width  = 1536
    val height = 1024
  }
  case object Portrait1024x1536 extends ImageSize {
    val width  = 1024
    val height = 1536
  }
  final case class Custom(width: Int, height: Int) extends ImageSize
}

/**
 * Options for image generation.
 *
 * What a provider does with each one differs; the [[GeneratedImage]] it returns reports what it actually produced.
 *  - `size`: what is asked for. A provider that cannot produce it sends the nearest size it can (OpenAI GPT Image
 *    models and Stability's SDXL have no 512x512, so `Square512`, the default, becomes 1024x1024 there).
 *  - `format`: only a fallback label for bytes whose format cannot be read. No provider converts the image; set
 *    `outputFormat` to ask OpenAI for JPEG or WebP.
 *  - `samplerName`: backend-specific, sent as given. Stable Diffusion (A1111) takes its sampler names (`"Euler a"`,
 *    the default there); Stability AI its v1 enum (`K_EULER_ANCESTRAL`, ...), and chooses one itself when unset.
 *    No single value is valid for both. OpenAI and Hugging Face ignore it.
 */
case class ImageGenerationOptions(
  size: ImageSize = ImageSize.Square512,
  format: ImageMediaType = MediaType.Png,
  seed: Option[Long] = None,
  guidanceScale: Double = 7.5,
  inferenceSteps: Int = 20,
  negativePrompt: Option[String] = None,
  samplerName: Option[String] = None, // Backend-specific: A1111 "Euler a", Stability "K_EULER_ANCESTRAL"
  // New options for GPT Image models
  quality: Option[String] = None,        // GPT Image: "low", "medium", "high", "auto"; DALL·E: "standard", "hd"
  style: Option[String] = None,          // DALL·E only: "vivid" or "natural"
  responseFormat: Option[String] = None, // DALL·E only: "url" or "b64_json" (GPT Image always returns base64)
  outputFormat: Option[String] = None,   // "png", "jpeg", "webp"
  background: Option[String] = None,     // "transparent", "opaque", "auto"
  outputCompression: Option[Int] = None, // 0-100
  user: Option[String] = None            // End-user identifier for abuse monitoring
)

/** Provider-specific edit options; keeps shared API provider-agnostic. */
sealed trait ProviderImageEditOptions
object ProviderImageEditOptions {
  case class OpenAI(
    responseFormat: Option[String] = None,
    quality: Option[String] = None,
    style: Option[String] = None,
    user: Option[String] = None
  ) extends ProviderImageEditOptions
  case class StableDiffusion(
    denoisingStrength: Option[Double] = None
  ) extends ProviderImageEditOptions

  /**
   * Stability AI edit options.
   *
   * @param imageStrength How closely an unmasked edit adheres to the source image (`0.0` to `1.0`).
   *                      Applies to unmasked edits only and cannot be combined with a mask.
   */
  case class StabilityAI(
    imageStrength: Option[Double] = None
  ) extends ProviderImageEditOptions
}

/** Options for image editing */
case class ImageEditOptions(
  size: Option[ImageSize] = None,
  n: Int = 1,
  providerOptions: Option[ProviderImageEditOptions] = None
)

/** Service health status */
sealed trait HealthStatus
object HealthStatus {
  case object Healthy   extends HealthStatus
  case object Degraded  extends HealthStatus
  case object Unhealthy extends HealthStatus
  case object Unknown   extends HealthStatus
}

/** Represents the status of the image generation service */
case class ServiceStatus(
  status: HealthStatus,
  message: String,
  lastChecked: Instant = Instant.now(),
  queueLength: Option[Int] = None,
  averageGenerationTime: Option[FiniteDuration] = None
)

/**
 * The token usage OpenAI reported for a GPT Image call, this image's share of it: a call that returned `n` images
 * reports `1/n` of the call's tokens on each, so the images' usages add up to the call's.
 *
 * @param inputTextTokens   prompt tokens
 * @param inputImageTokens  input image tokens (an edit's source image and mask)
 * @param outputImageTokens image tokens generated
 * @param outputTextTokens  text tokens generated, when the response splits them out
 */
final case class ImageTokenUsage(
  inputTextTokens: Long,
  inputImageTokens: Long,
  outputImageTokens: Long,
  outputTextTokens: Long
)

/**
 * A generated image, described by what the provider returned rather than by what was asked for (#3151): `format`
 * and `size` are read from the image's own bytes, or from the provider's response, and only fall back to what was
 * sent when neither says.
 */
case class GeneratedImage(
  /** Base64 encoded image data */
  data: String,
  /** Image format: from the image's bytes, else the provider's response, else the requested label */
  format: ImageMediaType,
  /** Image dimensions: from the image's bytes, else the provider's response, else the size sent */
  size: ImageSize,
  /** Generation timestamp */
  createdAt: Instant = Instant.now(),
  /** Original prompt used */
  prompt: String,
  /** The seed the image was generated with, when it is known: `None` when the provider does not report it */
  seed: Option[Long] = None,
  /** Optional file path if saved to disk */
  filePath: Option[Path] = None,
  /** Optional URL if generated via URL method */
  url: Option[String] = None,
  /** The quality the provider used (OpenAI's `quality`), when it reports or was sent one */
  quality: Option[String] = None,
  /** This image's share of the call's token usage, when the provider reports it (OpenAI GPT Image models) */
  usage: Option[ImageTokenUsage] = None
) {

  /**
   * The decoded image, or a `Left` (`ImageValidationError`) when `data` is empty, as for a response that
   * carried only a `url`, or is not valid base64.
   */
  def bytes: Either[ImageGenerationError, Array[Byte]] =
    if (data.isEmpty)
      Left(
        ImageValidationError(
          "The image has no inline data" + url.fold("")(u => s"; the provider returned it as a URL: $u")
        )
      )
    else
      Try(java.util.Base64.getDecoder.decode(data)).toEither.left
        .map(e => ImageValidationError(s"The image data is not valid base64: ${e.getMessage}"))

  /** Get the image data as bytes; throws `IllegalArgumentException` on invalid base64. */
  @deprecated("use bytes, which returns a Left instead of throwing", since = "1.1.0")
  def asBytes: Array[Byte] = {
    import java.util.Base64
    Base64.getDecoder.decode(data)
  }

  /**
   * Save the image to `path` and return it with `filePath` set. The bytes are written to a temporary file in
   * the same directory and then moved into place, so a failed write never leaves a partial file at `path`.
   * An existing file at `path` is a `Left` unless `overwrite` is true. An image with no inline data is a
   * `Left` and writes nothing.
   */
  def saveToFile(path: Path, overwrite: Boolean = false): Either[ImageGenerationError, GeneratedImage] =
    for {
      decoded <- bytes
      _ <- ImageFiles.writeAtomically(path, decoded, overwrite).left.map {
        case e: java.nio.file.FileAlreadyExistsException =>
          ImageValidationError(s"File already exists: ${e.getFile}; pass overwrite = true to replace it")
        case e => ImageUnknownError(e)
      }
    } yield copy(filePath = Some(path))
}

// ===== CONFIGURATION =====

/** Providers for image generation */
sealed trait ImageGenerationProvider

object ImageGenerationProvider {
  case object StableDiffusion extends ImageGenerationProvider
  case object DALLE           extends ImageGenerationProvider
  case object HuggingFace     extends ImageGenerationProvider
  case object StabilityAI     extends ImageGenerationProvider
}

trait ImageGenerationConfig {
  def provider: ImageGenerationProvider
  def model: String

  /** Request timeout */
  def timeout: FiniteDuration = 30.seconds
}

/** Configuration for Stable Diffusion */
case class StableDiffusionConfig(
  /** Base URL of the Stable Diffusion server (e.g., http://localhost:7860) */
  baseUrl: String = "http://localhost:7860",
  /**
   * Credentials, if the server needs them. A1111's `--api-auth user:pass` takes HTTP Basic, so a key holding a `:`
   * is sent as `Basic` credentials; any other key as a `Bearer` token, for a proxy that checks one.
   */
  apiKey: Option[Secret] = None,
  /** Model name (informational for Stable Diffusion web UI) */
  model: String = "stable-diffusion-v1-5",
  /** Request timeout */
  override val timeout: FiniteDuration = 60.seconds,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageGenerationConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): StableDiffusionConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Option[Secret]] =
    apiKeyProvider.fold[Result[Option[Secret]]](Right(apiKey))(keys =>
      ApiKeyProvider.currentSecret(Secret.unregistered(""), Some(keys)).map(Some(_))
    )

  def provider: ImageGenerationProvider = ImageGenerationProvider.StableDiffusion
  override def toString: String =
    s"StableDiffusionConfig(baseUrl=$baseUrl, apiKey=$apiKey, timeout=$timeout)"
}

/**
 * Configuration for Hugging Face Inference Providers, through Hugging Face's own `hf-inference` provider.
 *
 * Requests go to `<baseUrl>/models/<model>` on the Inference Providers router
 * ([[https://huggingface.co/docs/inference-providers/tasks/text-to-image text-to-image task]]); the token needs the
 * "Make calls to Inference Providers" permission. The model must be one `hf-inference` serves for text-to-image.
 *
 * @param apiKey Your Hugging Face access token. This is required for authentication.
 * @param model The identifier of the model on the Hugging Face Hub, e.g. "stabilityai/stable-diffusion-3-medium-diffusers".
 * @param timeout Request timeout. Defaults to a higher value suitable for cloud APIs.
 * @param baseUrl The `hf-inference` route on the Inference Providers router; override it for a proxy or a test server.
 */
case class HuggingFaceConfig(
  /** Hugging Face access token */
  apiKey: Secret,
  /** Model to use (default: stable-diffusion-3-medium-diffusers) */
  model: String = HuggingFaceConfig.DefaultModel,
  /** Request timeout */
  override val timeout: FiniteDuration = 2.minutes,
  /** The hf-inference route on the router */
  baseUrl: String = HuggingFaceConfig.DefaultBaseUrl,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageGenerationConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): HuggingFaceConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)

  def provider: ImageGenerationProvider = ImageGenerationProvider.HuggingFace
  override def toString: String =
    s"HuggingFaceConfig(apiKey=$apiKey, model=$model, timeout=$timeout, baseUrl=$baseUrl)"
}

/** Defaults for [[HuggingFaceConfig]]. */
object HuggingFaceConfig {

  /** The `hf-inference` provider's route on the Inference Providers router. */
  val DefaultBaseUrl: String = "https://router.huggingface.co/hf-inference"

  /** The text-to-image model Hugging Face's own `hf-inference` provider serves (checked 2026-11-24). */
  val DefaultModel: String = "stabilityai/stable-diffusion-3-medium-diffusers"
}

/**
 * Configuration for the OpenAI Images API.
 *
 * @param apiKey Your OpenAI API key. This is required for authentication.
 * @param model The image model, for both generation and editing: a GPT Image model (any id starting `gpt-image`);
 *              defaults to [[OpenAIConfig.DefaultModel]].
 * @param timeout Request timeout.
 */
case class OpenAIConfig(
  /** OpenAI API key */
  apiKey: Secret,
  /** Image model, used for generation and editing */
  model: String = OpenAIConfig.DefaultModel,
  /** Base URL for OpenAI API */
  baseUrl: String = "https://api.openai.com/v1",
  /** Request timeout: a complex prompt can take up to about two minutes (OpenAI's image generation guide) */
  override val timeout: FiniteDuration = 2.minutes,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageGenerationConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): OpenAIConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)

  def provider: ImageGenerationProvider = ImageGenerationProvider.DALLE
  override def toString: String = s"OpenAIConfig(apiKey=$apiKey, model=$model, baseUrl=$baseUrl, timeout=$timeout)"
}

object OpenAIConfig {

  /**
   * The default image model: the default of OpenAI's image edits endpoint, and the replacement its deprecations page
   * names for the GPT Image models it is shutting down (checked 2026-11-24).
   */
  val DefaultModel: String = "gpt-image-2.6-sunburst"
}

/**
 * Configuration for Stability AI API.
 *
 * @param apiKey Your Stability AI API key. This is required for authentication.
 * @param model The engine/model ID to use (e.g., "stable-diffusion-xl-1024-v1-0", "stable-diffusion-v1-6").
 * @param baseUrl Base URL for Stability AI API (default: https://api.stability.ai).
 * @param timeout Request timeout.
 */
case class StabilityAIConfig(
  apiKey: Secret,
  model: String = "stable-diffusion-xl-1024-v1-0",
  baseUrl: String = "https://api.stability.ai",
  /** Request timeout */
  override val timeout: FiniteDuration = 2.minutes,
  /** Asked for the key on every request in place of `apiKey`, when set (#3107). */
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ImageGenerationConfig {

  /**
   * The client asks `provider` for the key on every request instead of sending `apiKey`, so a key rotated by a
   * secret store or an `ApiKeyProvider.file` is used without rebuilding the client (#3107).
   */
  def withApiKeyProvider(provider: ApiKeyProvider): StabilityAIConfig = copy(apiKeyProvider = Some(provider))

  /** The key the next request sends: `apiKeyProvider`'s current one, else `apiKey`. */
  def currentApiKey(): Result[Secret] =
    ApiKeyProvider.currentSecret(apiKey, apiKeyProvider)

  def provider: ImageGenerationProvider = ImageGenerationProvider.StabilityAI
  override def toString: String = s"StabilityAIConfig(apiKey=$apiKey, model=$model, baseUrl=$baseUrl, timeout=$timeout)"
}

// ===== CLIENT INTERFACE =====

trait ImageGenerationClient {

  /** Generate an image from a text prompt */
  def generateImage(
    prompt: String,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, GeneratedImage]

  /** Generate multiple images from a text prompt */
  def generateImages(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, Seq[GeneratedImage]]

  /** Edit an existing image based on a prompt and optional mask */
  def editImage(
    @unused imagePath: Path,
    @unused prompt: String,
    @unused maskPath: Option[Path] = None,
    @unused options: ImageEditOptions = ImageEditOptions()
  ): Either[LLMError, Seq[GeneratedImage]] =
    Left(UnsupportedOperation("Image editing is not supported by this provider"))

  /** Generate an image asynchronously */
  def generateImageAsync(
    @unused prompt: String,
    @unused options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit @unused ec: ExecutionContext): Future[Either[LLMError, GeneratedImage]] =
    Future.successful(Left(UnsupportedOperation("Async generation is not supported by this provider")))

  /** Generate multiple images asynchronously */
  def generateImagesAsync(
    @unused prompt: String,
    @unused count: Int,
    @unused options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit @unused ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    Future.successful(Left(UnsupportedOperation("Async generation is not supported by this provider")))

  /** Edit an existing image asynchronously */
  def editImageAsync(
    @unused imagePath: Path,
    @unused prompt: String,
    @unused maskPath: Option[Path] = None,
    @unused options: ImageEditOptions = ImageEditOptions()
  )(implicit @unused ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    Future.successful(Left(UnsupportedOperation("Async editing is not supported by this provider")))

  /** Check the health/status of the image generation service */
  def health(): Either[LLMError, ServiceStatus] =
    Right(ServiceStatus(HealthStatus.Unknown, "Health check not implemented"))
}

// ===== FACTORY OBJECT =====

object ImageGeneration {

  /** Factory method for getting a client with the right configuration */
  def client(
    config: ImageGenerationConfig
  ): Either[LLMError, ImageGenerationClient] =
    createBaseClient(config)

  /** Factory method for getting an instrumented client with metrics and tracing */
  def client(
    config: ImageGenerationConfig,
    metrics: MetricsCollector,
    tracing: Tracing
  ): Either[LLMError, ImageGenerationClient] =
    createBaseClient(config).map(c => new InstrumentedImageGenerationClient(c, config, metrics, tracing))

  private def createBaseClient(
    config: ImageGenerationConfig
  ): Either[LLMError, ImageGenerationClient] = config match {
    case sdConfig: StableDiffusionConfig =>
      val httpClient = HttpClient.create()
      Right(new StableDiffusionClient(sdConfig, httpClient))
    case hfConfig: HuggingFaceConfig =>
      val httpClient = HttpClient.create()
      Right(new HuggingFaceClient(hfConfig, httpClient))
    case openAIConfig: OpenAIConfig =>
      val httpClient = HttpClient.create()
      Right(new OpenAIImageClient(openAIConfig, httpClient))
    case stabilityAIConfig: StabilityAIConfig =>
      val httpClient = HttpClient.create()
      Right(new StabilityAIClient(stabilityAIConfig, httpClient))
    case _ =>
      Left(UnsupportedOperation(s"Provider ${config.provider} is not supported."))
  }

  /** Convenience method for quick image generation */
  def generateImage(
    prompt: String,
    config: ImageGenerationConfig,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, GeneratedImage] =
    client(config).flatMap(_.generateImage(prompt, options))

  /** Convenience method for generating multiple images */
  def generateImages(
    prompt: String,
    count: Int,
    config: ImageGenerationConfig,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, Seq[GeneratedImage]] =
    client(config).flatMap(_.generateImages(prompt, count, options))

  /** Convenience method for edit image */
  def editImage(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path] = None,
    config: ImageGenerationConfig,
    options: ImageEditOptions = ImageEditOptions()
  ): Either[LLMError, Seq[GeneratedImage]] =
    client(config).flatMap(_.editImage(imagePath, prompt, maskPath, options))

  /** Convenience method for generating an image asynchronously */
  def generateImageAsync(
    prompt: String,
    config: ImageGenerationConfig,
    options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, GeneratedImage]] =
    client(config) match {
      case Right(c) => c.generateImageAsync(prompt, options)
      case Left(e)  => Future.successful(Left(e))
    }

  /** Convenience method for generating multiple images asynchronously */
  def generateImagesAsync(
    prompt: String,
    count: Int,
    config: ImageGenerationConfig,
    options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    client(config) match {
      case Right(c) => c.generateImagesAsync(prompt, count, options)
      case Left(e)  => Future.successful(Left(e))
    }

  /** Convenience method for editing an image asynchronously */
  def editImageAsync(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path] = None,
    config: ImageGenerationConfig,
    options: ImageEditOptions = ImageEditOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    client(config) match {
      case Right(c) => c.editImageAsync(imagePath, prompt, maskPath, options)
      case Left(e)  => Future.successful(Left(e))
    }

  /** Get a Stable Diffusion client with default local configuration */
  def stableDiffusionClient(
    baseUrl: String = "http://localhost:7860",
    apiKey: Option[String] = None
  ): Either[LLMError, ImageGenerationClient] = {
    val config = StableDiffusionConfig(baseUrl = baseUrl, apiKey = apiKey.map(Secret(_)))
    client(config)
  }

  /**
   * Get a HuggingFace client with the required API key.
   *
   * This is a convenience method for creating a client that connects to Hugging Face
   * Inference Providers (`hf-inference`) for image generation.
   *
   * @param apiKey Your HuggingFace API token (required).
   * @param model The specific model to use for generation. Defaults to [[HuggingFaceConfig.DefaultModel]].
   * @return Either an error or an `ImageGenerationClient` instance configured for HuggingFace.
   */
  def huggingFaceClient(
    apiKey: String,
    model: String = HuggingFaceConfig.DefaultModel
  ): Either[LLMError, ImageGenerationClient] = {
    val config = HuggingFaceConfig(apiKey = Secret(apiKey), model = model)
    client(config)
  }

  /**
   * Get an OpenAI client with the required API key.
   *
   * This is a convenience method for creating a client that connects to the
   * OpenAI API for image generation.
   *
   * @param apiKey Your OpenAI API key (required).
   * @param model The image model to use. Defaults to [[OpenAIConfig.DefaultModel]].
   * @return Either an error or an `ImageGenerationClient` instance configured for OpenAI.
   */
  def openAIClient(
    apiKey: String,
    model: String = OpenAIConfig.DefaultModel
  ): Either[LLMError, ImageGenerationClient] = {
    val config = OpenAIConfig(apiKey = Secret(apiKey), model = model)
    client(config)
  }

  /** Convenience method for quick Stable Diffusion image generation */
  def generateWithStableDiffusion(
    prompt: String,
    options: ImageGenerationOptions = ImageGenerationOptions(),
    baseUrl: String = "http://localhost:7860"
  ): Either[LLMError, GeneratedImage] = {
    val config = StableDiffusionConfig(baseUrl = baseUrl)
    generateImage(prompt, config, options)
  }

  /** Convenience method for quick OpenAI image generation */
  def generateWithOpenAI(
    prompt: String,
    apiKey: String,
    options: ImageGenerationOptions = ImageGenerationOptions(),
    model: String = OpenAIConfig.DefaultModel
  ): Either[LLMError, GeneratedImage] = {
    val config = OpenAIConfig(apiKey = Secret(apiKey), model = model)
    generateImage(prompt, config, options)
  }

  /**
   * Get a Stability AI client with the required API key.
   *
   * This is a convenience method for creating a client that connects to the
   * Stability AI API for image generation.
   *
   * @param apiKey Your Stability AI API key (required).
   * @param model The specific engine/model to use for generation. Defaults to stable-diffusion-xl-1024-v1-0.
   * @return Either an error or an `ImageGenerationClient` instance configured for Stability AI.
   */
  def stabilityAIClient(
    apiKey: String,
    model: String = "stable-diffusion-xl-1024-v1-0"
  ): Either[LLMError, ImageGenerationClient] = {
    val config = StabilityAIConfig(apiKey = Secret(apiKey), model = model)
    client(config)
  }

  /** Convenience method for quick Stability AI image generation */
  def generateWithStabilityAI(
    prompt: String,
    apiKey: String,
    options: ImageGenerationOptions = ImageGenerationOptions(),
    model: String = "stable-diffusion-xl-1024-v1-0"
  ): Either[LLMError, GeneratedImage] = {
    val config = StabilityAIConfig(apiKey = Secret(apiKey), model = model)
    generateImage(prompt, config, options)
  }

  /** Check service health */
  def healthCheck(config: ImageGenerationConfig): Either[LLMError, ServiceStatus] =
    client(config).flatMap(_.health())
}
