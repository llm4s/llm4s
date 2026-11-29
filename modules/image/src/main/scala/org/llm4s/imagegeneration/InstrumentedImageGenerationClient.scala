package org.llm4s.imagegeneration

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.error.{ CancelledError, LLMError }
import org.llm4s.metrics.{ MetricsCollector, Outcome, ErrorKind }
import org.llm4s.trace.{ Tracing, TraceEvent }
import org.llm4s.types.ProviderModelTypes.ProviderId

import java.nio.file.Path
import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration._

/**
 * Decorator that wraps an [[ImageGenerationClient]] with metrics collection
 * and trace event emission.
 *
 * Records:
 *  - the [[ImageMetrics]] of every generate/edit call (success or failure), through the collector's generic
 *    `increment` and `observe`
 *  - [[ImageMetrics.CostUsd]] when pricing is available via [[ImagePricingRegistry]]
 *  - `TraceEvent.ImageGenerationCompleted` for observability
 *
 * Cost is priced per returned image by [[ImagePricingRegistry.imageCost]]: from the token usage the provider
 * reports, else by the quality and size the image reports (what was produced, not what was asked for). A call with
 * any image the registry cannot price records no cost. An async call whose `Future` fails is recorded as an error,
 * and the failure passed on.
 *
 * @param delegate   The underlying client to delegate actual generation to
 * @param config     Image generation configuration (provides model/provider info)
 * @param metrics    Metrics collector; any backend that exports generic metrics exports these
 * @param tracing    Tracing backend for structured event emission
 */
class InstrumentedImageGenerationClient(
  delegate: ImageGenerationClient,
  config: ImageGenerationConfig,
  metrics: MetricsCollector,
  tracing: Tracing
) extends ImageGenerationClient {

  private val providerName: String = config.provider match {
    case ImageGenerationProvider.StableDiffusion => "stable-diffusion"
    case ImageGenerationProvider.DALLE           => "openai"
    case ImageGenerationProvider.HuggingFace     => "huggingface"
    case ImageGenerationProvider.StabilityAI     => "stability-ai"
  }

  override def generateImage(
    prompt: String,
    options: ImageGenerationOptions
  ): Either[LLMError, GeneratedImage] = {
    val (result, duration) = timed(delegate.generateImage(prompt, options))
    recordMetricsAndTrace("generate", result.map(Seq(_)), Some(options.size), options.quality, duration)
    result
  }

  override def generateImages(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions
  ): Either[LLMError, Seq[GeneratedImage]] = {
    val (result, duration) = timed(delegate.generateImages(prompt, count, options))
    recordMetricsAndTrace("generate", result, Some(options.size), options.quality, duration)
    result
  }

  override def editImage(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path],
    options: ImageEditOptions
  ): Either[LLMError, Seq[GeneratedImage]] = {
    val (result, duration) = timed(delegate.editImage(imagePath, prompt, maskPath, options))
    recordMetricsAndTrace("edit", result, options.size, editQuality(options), duration)
    result
  }

  override def generateImageAsync(
    prompt: String,
    options: ImageGenerationOptions
  )(implicit ec: ExecutionContext): Future[Either[LLMError, GeneratedImage]] =
    timedAsync(delegate.generateImageAsync(prompt, options)) { (result, duration) =>
      recordMetricsAndTrace("generate", result.map(Seq(_)), Some(options.size), options.quality, duration)
    }

  override def generateImagesAsync(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    timedAsync(delegate.generateImagesAsync(prompt, count, options)) { (result, duration) =>
      recordMetricsAndTrace("generate", result, Some(options.size), options.quality, duration)
    }

  override def editImageAsync(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path],
    options: ImageEditOptions
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    timedAsync(delegate.editImageAsync(imagePath, prompt, maskPath, options)) { (result, duration) =>
      recordMetricsAndTrace("edit", result, options.size, editQuality(options), duration)
    }

  override def health(): Either[LLMError, ServiceStatus] =
    delegate.health()

  /** Runs `operation`, pairing its result with the elapsed wall time. */
  private def timed[A](operation: => A): (A, FiniteDuration) = {
    val startNanos = System.nanoTime()
    val result     = operation
    (result, Duration.fromNanos(System.nanoTime() - startNanos))
  }

  private def editQuality(options: ImageEditOptions): Option[String] =
    options.providerOptions.collect { case o: ProviderImageEditOptions.OpenAI => o.quality }.flatten

  /**
   * Runs a `Future`-producing `operation` and records its result with the elapsed wall time. A failed `Future`
   * (or one the delegate threw instead of returning) is recorded as an error and passed on unchanged.
   */
  private def timedAsync[A](operation: => Future[Either[LLMError, A]])(
    record: (Either[LLMError, A], FiniteDuration) => Unit
  )(implicit ec: ExecutionContext): Future[Either[LLMError, A]] = {
    val startNanos = System.nanoTime()
    def elapsed    = Duration.fromNanos(System.nanoTime() - startNanos)
    Future
      .fromTry(scala.util.Try(operation))
      .flatten
      .transform { outcome =>
        outcome match {
          case scala.util.Success(result) => record(result, elapsed)
          case scala.util.Failure(t) =>
            record(Left(ImageErrors.fromThrowable(t, "image.async")(ImageUnknownError.apply)), elapsed)
        }
        outcome
      }
  }

  private def errorKindFromImageError(err: LLMError): ErrorKind = err match {
    case _: CancelledError             => ErrorKind.Cancelled
    case _: ImageAuthenticationError   => ErrorKind.Authentication
    case _: ImageRateLimitError        => ErrorKind.RateLimit
    case _: ImageServiceError          => ErrorKind.ServiceError
    case _: ImageValidationError       => ErrorKind.Validation
    case _: InvalidPromptError         => ErrorKind.Validation
    case _: InsufficientResourcesError => ErrorKind.ServiceError
    case _: UnsupportedOperation       => ErrorKind.Validation
    case _: ImageUnknownError          => ErrorKind.Unknown
    case other                         => ErrorKind.fromLLMError(other)
  }

  private def recordMetricsAndTrace(
    operation: String,
    result: Either[LLMError, Seq[GeneratedImage]],
    size: Option[ImageSize],
    quality: Option[String],
    duration: FiniteDuration
  ): Unit = {
    val model      = config.model
    val images     = result.getOrElse(Seq.empty)
    val imageCount = images.size
    // What the provider reports it produced, else what was asked for.
    val qualityStr = images.headOption.flatMap(_.quality).orElse(quality).getOrElse("standard")
    val sizeStr    = images.headOption.map(_.size).orElse(size).map(_.description).getOrElse("unknown")

    val outcome = result match {
      case Right(_)  => Outcome.Success
      case Left(err) => Outcome.Error(errorKindFromImageError(err))
    }

    ImageMetrics.observed(metrics, providerName, model, operation, outcome, duration, imageCount)

    // Each image priced by its reported usage, or its reported quality and size; all of them or no cost at all.
    val costUsd = result match {
      case Right(_) =>
        val perImage = images.map(ImagePricingRegistry.imageCost(model, _, quality))
        val cost     = Option.when(perImage.forall(_.isDefined))(perImage.flatten.sum)
        cost.foreach { c =>
          // Record to both the image-specific cost counter (for a per-provider/model image
          // breakdown) and the unified cost counter (so total spend across all operations,
          // LLM and image, stays correct). This dual recording is intentional, not double
          // counting within a single series.
          ImageMetrics.cost(metrics, providerName, model, c)
          metrics.recordCost(providerName, model, c)
        }
        cost
      case Left(_) => None
    }

    val event = TraceEvent.ImageGenerationCompleted(
      model = ModelName(model),
      operation = operation,
      imageCount = imageCount,
      size = sizeStr,
      quality = qualityStr,
      duration = duration,
      costUsd = costUsd,
      success = result.isRight,
      errorMessage = result.left.toOption.map(_.message),
      provider = Some(ProviderId(providerName))
    )
    tracing.traceEvent(event)
  }
}
