package org.llm4s.imagegeneration.provider

import org.llm4s.http.{ HttpHeaders, MultipartPart }
import org.llm4s.imagegeneration._
import org.llm4s.media.MediaType
import org.llm4s.security.Secret
import org.slf4j.LoggerFactory
import java.time.{ Clock, Instant }
import java.nio.file.Path
import scala.util.Try
import scala.concurrent.duration.*
import scala.concurrent.{ Future, ExecutionContext, blocking }
import org.llm4s.error.LLMError
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.util.Redaction

/**
 * Stability AI API client for image generation.
 *
 * This client connects to Stability AI's REST API for text-to-image generation.
 * It supports models like Stable Diffusion XL, Stable Diffusion 3, and other
 * Stability AI models.
 *
 * @param config Configuration containing API key, model selection, and timeout settings
 *
 * @example
 * {{{
 * val config = StabilityAIConfig(
 *   apiKey = Secret("your-stability-api-key"),
 *   model = "stable-diffusion-xl-1024-v1-0"
 * )
 * val client = new StabilityAIClient(config)
 *
 * val options = ImageGenerationOptions(
 *   size = ImageSize.Square1024,
 *   format = MediaType.Png
 * )
 *
 * client.generateImage("a beautiful landscape", options) match {
 *   case Right(image) => println(s"Generated image: $${image.size}")
 *   case Left(error) => println(s"Error: $${error.message}")
 * }
 * }}}
 */
class StabilityAIClient(config: StabilityAIConfig, httpClient: HttpClient) extends ImageGenerationClient {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Generate a single image from a text prompt using Stability AI API.
   *
   * @param prompt The text description of the image to generate
   * @param options Optional generation parameters like size, format, etc.
   * @return Either an error or the generated image
   */
  override def generateImage(
    prompt: String,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, GeneratedImage] =
    generateImages(prompt, 1, options).flatMap(
      _.headOption.toRight(
        ImageValidationError("No images were generated")
      )
    )

  /**
   * Generate multiple images from a text prompt using Stability AI API.
   *
   * @param prompt The text description of the images to generate
   * @param count Number of images to generate (1-10)
   * @param options Optional generation parameters
   * @return Either an error or a sequence of generated images
   */
  override def generateImages(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions = ImageGenerationOptions()
  ): Either[LLMError, Seq[GeneratedImage]] = {
    logger.info(s"Generating $count image(s) with prompt: ${prompt.take(100)}...")

    val result = for {
      validPrompt <- validatePrompt(prompt)
      validCount  <- validateCount(count)
      apiKey      <- config.currentApiKey()
      _           <- ProviderConfig.nonEmpty("Stability AI image", "apiKey", apiKey.reveal)
      dimensions  <- sizeToApiFormat(options.size)
      images      <- makeApiRequest(validPrompt, validCount, options, dimensions, apiKey)
    } yield images
    result
  }

  /**
   * Edit an existing image based on a prompt and optional mask using Stability AI's v1 API.
   *
   * Posts a multipart form to `/v1/generation/{model}/image-to-image` when no mask is provided,
   * or to `/v1/generation/{model}/image-to-image/masking` with `mask_source=MASK_IMAGE_WHITE`
   * when a mask is provided (white mask areas are redrawn, matching the other image clients).
   * The output size cannot be changed (`options.size`, if set to anything other than `ImageSize.Auto`,
   * must match the source image; `ImageSize.Auto` keeps the source image's size),
   * and `imageStrength` applies to unmasked edits only (cannot be combined with a mask).
   */
  override def editImage(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path] = None,
    options: ImageEditOptions = ImageEditOptions()
  ): Either[LLMError, Seq[GeneratedImage]] =
    for {
      validPrompt   <- validatePrompt(prompt)
      validCount    <- validateCount(options.n)
      stOptions     <- extractStabilityEditOptions(options)
      imageStrength <- validateImageStrength(stOptions.imageStrength)
      _             <- validateImageStrengthWithMask(maskPath, imageStrength)
      sourceSize    <- ImageEditValidationUtils.readImageSize(imagePath, "source image")
      _             <- validateEditSize(sourceSize, options.size)
      _             <- ImageEditValidationUtils.validateMaskDimensions(sourceSize, maskPath)
      apiKey        <- config.currentApiKey()
      _             <- ProviderConfig.nonEmpty("Stability AI image", "apiKey", apiKey.reveal)
      images <- makeEditRequest(
        imagePath,
        validPrompt,
        maskPath,
        validCount,
        imageStrength,
        options,
        sourceSize,
        apiKey
      )
    } yield images

  /**
   * Generate an image asynchronously
   */
  override def generateImageAsync(
    prompt: String,
    options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, GeneratedImage]] =
    Future {
      blocking {
        generateImage(prompt, options)
      }
    }.recover { case ex => Left(ImageErrors.fromThrowable(ex, "stability-ai.request")(ImageUnknownError.apply)) }

  /**
   * Generate multiple images asynchronously
   */
  override def generateImagesAsync(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions = ImageGenerationOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    Future {
      blocking {
        generateImages(prompt, count, options)
      }
    }.recover { case ex => Left(ImageErrors.fromThrowable(ex, "stability-ai.request")(ImageUnknownError.apply)) }

  /**
   * Edit an existing image asynchronously
   */
  override def editImageAsync(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path] = None,
    options: ImageEditOptions = ImageEditOptions()
  )(implicit ec: ExecutionContext): Future[Either[LLMError, Seq[GeneratedImage]]] =
    Future {
      blocking {
        editImage(imagePath, prompt, maskPath, options)
      }
    }.recover { case ex => Left(ImageErrors.fromThrowable(ex, "stability-ai.request")(ImageUnknownError.apply)) }

  /**
   * Check the health/status of the Stability AI API service.
   *
   * Note: Stability AI doesn't provide a dedicated health endpoint,
   * so we use a minimal user account request as a health check.
   */
  override def health(): Either[LLMError, ServiceStatus] = config.currentApiKey().flatMap { apiKey =>
    val healthUrl = ImageUrls.endpoint(config.baseUrl, "/v1/user/account")

    httpClient
      .get(
        healthUrl,
        headers = Map("Authorization" -> s"Bearer ${apiKey.reveal}"),
        timeout = 5.seconds
      )
      .toEither
      .left
      .map(e =>
        ImageErrors.fromThrowable(e, "stability-ai.health")(ex =>
          ImageServiceError(s"Health check failed: ${ex.getMessage}", 0)
        )
      )
      .map { response =>
        if (response.statusCode == 200) {
          ServiceStatus(
            status = HealthStatus.Healthy,
            message = "Stability AI API is responding"
          )
        } else if (response.statusCode == 429) {
          ServiceStatus(
            status = HealthStatus.Degraded,
            message = "Rate limited but operational"
          )
        } else if (response.statusCode == 401) {
          ServiceStatus(
            status = HealthStatus.Unhealthy,
            message = "Authentication failed"
          )
        } else {
          ServiceStatus(
            status = HealthStatus.Unhealthy,
            message = s"API returned status ${response.statusCode}"
          )
        }
      }
  }

  /**
   * Validate the prompt to ensure it meets Stability AI's requirements.
   */
  private def validatePrompt(prompt: String): Either[LLMError, String] =
    if (prompt.trim.isEmpty) {
      Left(ImageValidationError("Prompt cannot be empty"))
    } else if (prompt.length > 10000) {
      Left(ImageValidationError("Prompt cannot exceed 10000 characters"))
    } else {
      Right(prompt)
    }

  /**
   * Validate the count based on Stability AI's limits.
   */
  private def validateCount(count: Int): Either[LLMError, Int] =
    if (count < 1 || count > 10) {
      Left(ImageValidationError("Count must be between 1 and 10 for Stability AI"))
    } else {
      Right(count)
    }

  /**
   * The width and height sent for `size`. SDXL models take only their 1024-class sizes, so each named size goes to
   * the SDXL size of its shape (`Square512`, the default, to 1024x1024) and a custom size must be one of them; other
   * engines get the size as asked (`Auto` as 1024x1024).
   */
  private def sizeToApiFormat(size: ImageSize): Either[LLMError, (Int, Int)] =
    if (StabilityAIClient.isSdxl(config.model)) StabilityAIClient.sdxlSize(size, config.model)
    else Right(otherEngineSize(size))

  private def otherEngineSize(size: ImageSize): (Int, Int) =
    // All standard ImageSize dimensions are already multiples of 64
    size match {
      case ImageSize.Auto               => (1024, 1024)
      case ImageSize.Square512          => (512, 512)
      case ImageSize.Square1024         => (1024, 1024)
      case ImageSize.Landscape768x512   => (768, 512)
      case ImageSize.Portrait512x768    => (512, 768)
      case ImageSize.Landscape1536x1024 => (1536, 1024)
      case ImageSize.Portrait1024x1536  => (1024, 1536)
      case ImageSize.Custom(w, h)       => (w, h)
    }

  /**
   * Make the actual API request to Stability AI.
   */
  private def makeApiRequest(
    prompt: String,
    count: Int,
    options: ImageGenerationOptions,
    dimensions: (Int, Int),
    apiKey: Secret
  ): Either[LLMError, Seq[GeneratedImage]] = {
    val (width, height) = dimensions

    // Immutable build - no ArrayBuffer needed
    val textPrompts =
      Seq(ujson.Obj("text" -> prompt)) ++
        options.negativePrompt.map(np => ujson.Obj("text" -> np, "weight" -> ujson.Num(-1.0)))

    val requestFields =
      Seq(
        "text_prompts" -> ujson.Arr.from(textPrompts), // Arr.from avoids the _* spread
        "cfg_scale"    -> ujson.Num(options.guidanceScale),
        "height"       -> ujson.Num(height.toDouble),
        "width"        -> ujson.Num(width.toDouble),
        "samples"      -> ujson.Num(count.toDouble),
        "steps"        -> ujson.Num(options.inferenceSteps.toDouble)
      ) ++ options.seed.map(s => "seed" -> ujson.Num(s.toDouble)) ++
        // Left out unless set: the API then picks a sampler itself; "AUTO" is not one of its values.
        options.samplerName.map(name => "sampler" -> ujson.Str(name))
    val requestBody = ujson.Obj.from(requestFields)

    val url = ImageUrls.endpoint(config.baseUrl, s"/v1/generation/${config.model}/text-to-image")

    httpClient
      .post(
        url,
        headers = Map(
          "Authorization" -> s"Bearer ${apiKey.reveal}",
          "Content-Type"  -> "application/json",
          "Accept"        -> "application/json" // Request JSON response with base64 images
        ),
        data = requestBody.toString,
        timeout = config.timeout
      )
      .toEither
      .left
      .map(e => ImageErrors.fromThrowable(e, "stability-ai.request")(ImageUnknownError.apply))
      .flatMap { response => // type of response in inferred - no import needed
        if (response.statusCode == 200) {
          parseResponseBody(response.body, prompt, options, dimensions)
        } else {
          handleErrorStatus(response.statusCode, response.body, response.headers)
        }
      }
  }

  private def extractStabilityEditOptions(
    options: ImageEditOptions
  ): Either[LLMError, ProviderImageEditOptions.StabilityAI] =
    options.providerOptions match {
      case None                                           => Right(ProviderImageEditOptions.StabilityAI())
      case Some(st: ProviderImageEditOptions.StabilityAI) => Right(st)
      case Some(_) =>
        Left(ImageValidationError("Unsupported provider-specific edit options for Stability AI image client"))
    }

  private def validateImageStrength(value: Option[Double]): Either[LLMError, Option[Double]] =
    value match {
      case None                                        => Right(None)
      case Some(s) if !s.isNaN && s >= 0.0 && s <= 1.0 => Right(Some(s))
      case Some(other) =>
        Left(ImageValidationError(s"imageStrength must be between 0.0 and 1.0, got: $other"))
    }

  private def validateImageStrengthWithMask(
    maskPath: Option[Path],
    imageStrength: Option[Double]
  ): Either[LLMError, Unit] =
    if (maskPath.isDefined && imageStrength.isDefined)
      Left(ImageValidationError("imageStrength applies to unmasked edits only and cannot be combined with a mask"))
    else Right(())

  private def validateEditSize(sourceSize: ImageSize, requested: Option[ImageSize]): Either[LLMError, Unit] =
    requested match {
      case None | Some(ImageSize.Auto) => Right(())
      case Some(size) if size.width != sourceSize.width || size.height != sourceSize.height =>
        Left(
          ImageValidationError(
            s"Stability AI cannot change image size during edit: requested ${size.width}x${size.height} " +
              s"does not match source image ${sourceSize.width}x${sourceSize.height}"
          )
        )
      case _ => Right(())
    }

  private def makeEditRequest(
    imagePath: Path,
    prompt: String,
    maskPath: Option[Path],
    count: Int,
    imageStrength: Option[Double],
    options: ImageEditOptions,
    sourceSize: ImageSize,
    apiKey: Secret
  ): Either[LLMError, Seq[GeneratedImage]] = {
    val resolvedSize = options.size.filterNot(_ == ImageSize.Auto).getOrElse(sourceSize)
    val genOptions = ImageGenerationOptions(
      size = resolvedSize,
      format = MediaType.Png
    )
    val commonParts = Seq(
      MultipartPart.FilePart("init_image", imagePath, imagePath.getFileName.toString),
      MultipartPart.TextField("text_prompts[0][text]", prompt),
      MultipartPart.TextField("cfg_scale", genOptions.guidanceScale.toString),
      MultipartPart.TextField("samples", count.toString),
      MultipartPart.TextField("steps", genOptions.inferenceSteps.toString)
    )
    val (path, parts) = maskPath match {
      case Some(mask) =>
        (
          s"/v1/generation/${config.model}/image-to-image/masking",
          commonParts ++ Seq(
            MultipartPart.FilePart("mask_image", mask, mask.getFileName.toString),
            MultipartPart.TextField("mask_source", "MASK_IMAGE_WHITE")
          )
        )
      case None =>
        (
          s"/v1/generation/${config.model}/image-to-image",
          commonParts ++
            Seq(MultipartPart.TextField("init_image_mode", "IMAGE_STRENGTH")) ++
            imageStrength.map(s => MultipartPart.TextField("image_strength", s.toString))
        )
    }

    val url = ImageUrls.endpoint(config.baseUrl, path)

    httpClient
      .postMultipart(
        url,
        headers = Map(
          "Authorization" -> s"Bearer ${apiKey.reveal}",
          "Accept"        -> "application/json"
        ),
        data = parts,
        timeout = config.timeout
      )
      .toEither
      .left
      .map(e => ImageErrors.fromThrowable(e, "stability-ai.request")(ImageUnknownError.apply))
      .flatMap { response =>
        if (response.statusCode == 200) {
          parseResponseBody(response.body, prompt, genOptions, (genOptions.size.width, genOptions.size.height))
        } else {
          handleErrorStatus(response.statusCode, response.body, response.headers)
        }
      }
  }

  /**
   * The error a non-200 answer is. The provider's `message` (or the whole body when it has none) is kept, redacted
   * and capped, so a 400 says what was wrong with the request. A rate limit carries the `Retry-After` in `headers`.
   */
  private def handleErrorStatus(
    statusCode: Int,
    body: String,
    headers: Map[String, Seq[String]]
  ): Either[LLMError, Nothing] = {
    val detail = Redaction.safeBody(
      Try(ujson.read(body)("message").str).toOption.filter(_.trim.nonEmpty).getOrElse(body)
    )
    statusCode match {
      case 401 => Left(ImageAuthenticationError(s"Invalid API key: $detail"))
      case 429 =>
        Left(ImageRateLimitError(s"Rate limit exceeded: $detail", HttpHeaders.retryAfter(headers, Clock.systemUTC())))
      case 400 => Left(ImageValidationError(s"Invalid request: $detail"))
      case 402 => Left(InsufficientResourcesError(s"Payment required or insufficient credits: $detail"))
      case code =>
        Left(ImageServiceError(s"API error (status $code): $detail", code))
    }
  }

  // Take String, not Response - no requests.Response in signature
  /**
   * The artifacts as images. An artifact whose `finishReason` is `CONTENT_FILTERED` (a blurred image) or `ERROR` is
   * no image: it is dropped with a warning, and a response with nothing else is an [[InvalidPromptError]] (filtered)
   * or an [[ImageServiceError]] (failed).
   */
  private def parseResponseBody(
    body: String,
    prompt: String,
    options: ImageGenerationOptions,
    dimensions: (Int, Int)
  ): Either[LLMError, Seq[GeneratedImage]] =
    Try {
      val json      = ujson.read(body)
      val artifacts = json("artifacts").arr.toSeq

      artifacts.map { artifact =>
        val finishReason = artifact.obj.get("finishReason").flatMap(_.strOpt)
        val base64Data   = artifact("base64").str
        val seed         = artifact.obj.get("seed").map(_.num.toLong)
        val sniffed      = ImageBytes.sniffBase64(base64Data)

        finishReason -> GeneratedImage(
          data = base64Data,
          format = sniffed.format.getOrElse(options.format),
          size = sniffed.size.getOrElse(ImageBytes.fromDimensions(dimensions._1, dimensions._2)),
          createdAt = Instant.now(),
          prompt = prompt,
          seed = seed.orElse(options.seed),
          filePath = None,
          url = None
        )
      }
    }.toEither.left
      .map(e => ImageErrors.fromThrowable(e, "stability-ai.request")(ImageUnknownError.apply))
      .flatMap { artifacts =>
        val (unusable, usable) = artifacts.partition { case (reason, _) =>
          reason.exists(r => r == "CONTENT_FILTERED" || r == "ERROR")
        }
        if (unusable.nonEmpty)
          logger.warn(
            s"Stability AI returned ${unusable.size} of ${artifacts.size} image(s) unusable: " +
              unusable.flatMap(_._1).distinct.mkString(", ")
          )
        if (usable.nonEmpty) {
          logger.info(s"Successfully generated ${usable.length} image(s)")
          Right(usable.map(_._2))
        } else if (unusable.exists(_._1.contains("CONTENT_FILTERED")))
          Left(InvalidPromptError("Stability AI filtered every image (finishReason CONTENT_FILTERED)"))
        else if (unusable.nonEmpty)
          Left(ImageServiceError("Stability AI failed every image (finishReason ERROR)", 500))
        else Left(ImageValidationError("No images were generated"))
      }
}

private[provider] object StabilityAIClient {

  /** The sizes Stability's SDXL v1 engines accept (its text-to-image reference). */
  val SdxlSizes: Seq[(Int, Int)] =
    Seq(
      (1024, 1024),
      (1152, 896),
      (896, 1152),
      (1216, 832),
      (832, 1216),
      (1344, 768),
      (768, 1344),
      (1536, 640),
      (640, 1536)
    )

  def isSdxl(model: String): Boolean = model.startsWith("stable-diffusion-xl")

  /** The SDXL size sent for `size`: a named size goes to the SDXL size of its shape; a custom one must be listed. */
  def sdxlSize(size: ImageSize, model: String): Either[LLMError, (Int, Int)] =
    size match {
      case ImageSize.Auto | ImageSize.Square512 | ImageSize.Square1024 => Right((1024, 1024))
      case ImageSize.Landscape768x512 | ImageSize.Landscape1536x1024   => Right((1216, 832))
      case ImageSize.Portrait512x768 | ImageSize.Portrait1024x1536     => Right((832, 1216))
      case ImageSize.Custom(w, h) if SdxlSizes.contains((w, h))        => Right((w, h))
      case ImageSize.Custom(w, h) =>
        Left(
          ImageValidationError(
            s"$model does not take ${w}x$h. Sizes it takes: ${SdxlSizes.map { case (a, b) => s"${a}x$b" }.mkString(", ")}"
          )
        )
    }
}
