package org.llm4s.imageprocessing.provider

import org.llm4s.imageprocessing._
import org.llm4s.error.{ InvalidInputError, LLMError }
import org.llm4s.media.{ ImageMediaType, MediaType }

import java.awt.image.BufferedImage
import java.awt.RenderingHints
import java.time.Instant

/**
 * Local image processor that uses Java's built-in image processing capabilities.
 * This implementation doesn't require external API calls and provides basic
 * image manipulation operations.
 *
 * An image is read with limits: a file over `maxFileBytes`, or one whose header declares more than
 * `maxPixels` pixels, is refused with `InvalidInputError` before it is decoded, and so is an operation
 * whose result would be over `maxPixels`. `analyzeImage` reads only the header. Every failure is a `Left`.
 *
 * @param maxPixels the largest width x height decoded or produced; 50 million by default
 * @param maxFileBytes the largest file read; 50 MiB by default
 */
class LocalImageProcessor(
  maxPixels: Long = LocalImageProcessor.DefaultMaxPixels,
  maxFileBytes: Long = LocalImageProcessor.DefaultMaxFileBytes
) extends org.llm4s.imageprocessing.ImageProcessingClient {

  override def analyzeImage(
    imagePath: String,
    prompt: Option[String] = None
  ): Either[LLMError, ImageAnalysisResult] =
    // Local processor can only provide basic metadata analysis, from the header: nothing is decoded.
    // For AI-powered analysis, use OpenAI or Anthropic clients
    BoundedImageIO.header(imagePath, "analyze", maxFileBytes).map { header =>
      ImageAnalysisResult(
        description = generateBasicAnalysis(header, prompt),
        confidence = None, // facts read from the header, not a model's estimate
        tags = extractBasicTags(header),
        objects = List.empty,
        emotions = List.empty,
        text = None,
        metadata = extractImageMetadata(imagePath, header)
      )
    }

  override def preprocessImage(
    imagePath: String,
    operations: List[ImageOperation]
  ): Either[LLMError, ProcessedImage] =
    for {
      originalImage <- BoundedImageIO.read(imagePath, "process", maxFileBytes, maxPixels)
      processedImage <- operations.foldLeft[Either[LLMError, BufferedImage]](Right(originalImage)) { case (acc, op) =>
        acc.flatMap(img => BoundedImageIO.guarded("process")(applyOperationEither(img, op)).flatten)
      }
      format = MediaType.Png // Default output format
      imageData <- convertToByteArray(processedImage, format)
    } yield ProcessedImage(
      data = imageData,
      format = format,
      width = processedImage.getWidth,
      height = processedImage.getHeight,
      metadata = ImageMetadata(
        originalPath = Some(imagePath),
        processedAt = Instant.now(),
        operations = operations
      )
    )

  override def convertFormat(
    imagePath: String,
    targetFormat: ImageMediaType
  ): Either[LLMError, ProcessedImage] =
    for {
      originalImage <- BoundedImageIO.read(imagePath, "convert", maxFileBytes, maxPixels)
      imageData     <- convertToByteArray(originalImage, targetFormat)
    } yield ProcessedImage(
      data = imageData,
      format = targetFormat,
      width = originalImage.getWidth,
      height = originalImage.getHeight,
      metadata = ImageMetadata(
        originalPath = Some(imagePath),
        processedAt = Instant.now(),
        operations = List.empty
      )
    )

  override def resizeImage(
    imagePath: String,
    width: Int,
    height: Int,
    maintainAspectRatio: Boolean = true
  ): Either[LLMError, ProcessedImage] = {
    val resizeOperation = ImageOperation.Resize(width, height, maintainAspectRatio)
    preprocessImage(imagePath, List(resizeOperation))
  }

  // Private helper methods

  private def allocate(operation: String, width: Int, height: Int, imageType: Int) =
    BoundedImageIO.allocate(operation, width, height, imageType, maxPixels)

  /** The type of an operation's result: ARGB when `image` has an alpha channel, so transparency is kept. */
  /** `image` as an operation that draws it must draw it: a grey image with alpha with its grey values (#4368). */
  private def drawable(image: BufferedImage): Either[LLMError, BufferedImage] =
    Pixels.drawable(image)((w, h, imageType) => allocate("process", w, h, imageType))

  private def typeFor(image: BufferedImage): Int =
    if (image.getColorModel.hasAlpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB

  private def applyOperationEither(image: BufferedImage, operation: ImageOperation): Either[LLMError, BufferedImage] =
    operation match {
      case ImageOperation.Resize(width, height, maintainAspectRatio) =>
        if (width <= 0 || height <= 0)
          Left(InvalidInputError("resize", s"${width}x${height}", "Width and height must be > 0"))
        else drawable(image).flatMap(resizeBufferedImage(_, width, height, maintainAspectRatio))

      case ImageOperation.Crop(x, y, width, height) =>
        val withinBounds = x >= 0 && y >= 0 && width > 0 && height > 0 &&
          (x.toLong + width) <= image.getWidth && (y.toLong + height) <= image.getHeight
        if (!withinBounds)
          Left(InvalidInputError("crop", s"x=$x y=$y w=$width h=$height", "Crop rectangle out of bounds"))
        else drawable(image).flatMap(cropBufferedImage(_, x, y, width, height))

      case ImageOperation.Rotate(degrees) =>
        if (degrees.isNaN || degrees.isInfinite)
          Left(InvalidInputError("rotate", degrees.toString, "Angle must be a finite number of degrees"))
        else drawable(image).flatMap(rotateBufferedImage(_, degrees))

      case ImageOperation.Blur(radius) =>
        if (radius.isNaN || radius < 0 || radius > LocalImageProcessor.MaxBlurRadius)
          Left(
            InvalidInputError("blur", radius.toString, s"Radius must be from 0 to ${LocalImageProcessor.MaxBlurRadius}")
          )
        else blurBufferedImage(image, radius)

      case ImageOperation.Brightness(level) =>
        if (level < -100 || level > 100)
          Left(InvalidInputError("brightness", level.toString, "Level must be -100 to 100"))
        else adjustBrightness(image, level)

      case ImageOperation.Contrast(level) =>
        if (level < -100 || level > 100)
          Left(InvalidInputError("contrast", level.toString, "Level must be -100 to 100"))
        else adjustContrast(image, level)

      case ImageOperation.Grayscale =>
        convertToGrayscale(image)

      case ImageOperation.Normalize =>
        normalizeImage(image)
    }

  private def resizeBufferedImage(
    image: BufferedImage,
    targetWidth: Int,
    targetHeight: Int,
    maintainAspectRatio: Boolean
  ): Either[LLMError, BufferedImage] = {
    val (newWidth, newHeight) = if (maintainAspectRatio) {
      val aspectRatio = image.getWidth.toDouble / image.getHeight.toDouble
      // A very elongated image fitted into a small box keeps at least one pixel on its short side.
      if (targetWidth / aspectRatio <= targetHeight) {
        (targetWidth, math.max(1, (targetWidth / aspectRatio).toInt))
      } else {
        (math.max(1, (targetHeight * aspectRatio).toInt), targetHeight)
      }
    } else {
      (targetWidth, targetHeight)
    }

    allocate("resize", newWidth, newHeight, typeFor(image)).map { resizedImage =>
      val g2d = resizedImage.createGraphics()
      g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
      g2d.drawImage(image, 0, 0, newWidth, newHeight, null)
      g2d.dispose()
      resizedImage
    }
  }

  private def cropBufferedImage(
    image: BufferedImage,
    x: Int,
    y: Int,
    width: Int,
    height: Int
  ): Either[LLMError, BufferedImage] = {
    val croppedImage = image.getSubimage(x, y, width, height)

    // Create a new BufferedImage to avoid issues with subimage
    allocate("crop", croppedImage.getWidth, croppedImage.getHeight, typeFor(image)).map { result =>
      val g2d = result.createGraphics()
      g2d.drawImage(croppedImage, 0, 0, null)
      g2d.dispose()
      result
    }
  }

  private def rotateBufferedImage(image: BufferedImage, degrees: Double): Either[LLMError, BufferedImage] = {
    val radians = Math.toRadians(degrees)
    val sin     = Math.abs(Math.sin(radians))
    val cos     = Math.abs(Math.cos(radians))

    val newWidth  = math.max(1, (image.getWidth * cos + image.getHeight * sin).toInt)
    val newHeight = math.max(1, (image.getWidth * sin + image.getHeight * cos).toInt)

    allocate("rotate", newWidth, newHeight, typeFor(image)).map { rotatedImage =>
      val g2d = rotatedImage.createGraphics()
      g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
      // the exact centres: rounded, an odd side is moved by a pixel, which cuts one edge off and leaves a blank line
      g2d.translate(newWidth / 2.0, newHeight / 2.0)
      g2d.rotate(radians)
      g2d.translate(-image.getWidth / 2.0, -image.getHeight / 2.0)
      g2d.drawImage(image, 0, 0, null)
      g2d.dispose()
      rotatedImage
    }
  }

  /**
   * A box blur, as two one-dimensional passes with running sums: O(width x height) whatever the radius.
   * Each output pixel is the average of the in-bounds pixels in its window, as for a direct 2-D box.
   */
  private def blurBufferedImage(image: BufferedImage, radius: Double): Either[LLMError, BufferedImage] = {
    val kernelSize = math.max(3, (radius * 2 + 1).toInt)
    val half       = kernelSize / 2
    val width      = image.getWidth
    val height     = image.getHeight

    allocate("blur", width, height, typeFor(image)).map { result =>
      // Averaged premultiplied by alpha, so a transparent pixel's colour does not bleed into a visible one (a dark
      // halo where opaque white meets transparent black), then divided back.
      val source     = Pixels.argb(image).map(premultiply)
      val horizontal = new Array[Int](source.length)
      boxPass(source, horizontal, lines = height, length = width, stride = 1, lineStride = width, half)
      val vertical = new Array[Int](source.length)
      boxPass(horizontal, vertical, lines = width, length = height, stride = width, lineStride = 1, half)
      result.setRGB(0, 0, width, height, vertical.map(unpremultiply), 0, width)
      result
    }
  }

  /** `argb` with each colour channel multiplied by alpha / 255. */
  private[provider] def premultiply(argb: Int): Int = {
    val a             = (argb >>> 24) & 0xff
    def c(shift: Int) = ((((argb >> shift) & 0xff) * a + 127) / 255) << shift
    (a << 24) | c(16) | c(8) | c(0)
  }

  /** `argb`, premultiplied, with each colour channel divided by alpha / 255 again; a transparent pixel is all zero. */
  private[provider] def unpremultiply(argb: Int): Int = {
    val a = (argb >>> 24) & 0xff
    if (a == 0) 0
    else {
      def c(shift: Int) = math.min(255, (((argb >> shift) & 0xff) * 255 + a / 2) / a) << shift
      (a << 24) | c(16) | c(8) | c(0)
    }
  }

  /**
   * Averages each of `lines` lines of `length` pixels over a window of `half` on each side, per channel, alpha
   * included.
   */
  private def boxPass(
    in: Array[Int],
    out: Array[Int],
    lines: Int,
    length: Int,
    stride: Int,
    lineStride: Int,
    half: Int
  ): Unit =
    (0 until lines).foreach { line =>
      val base       = line * lineStride
      def at(i: Int) = in(base + i * stride)
      var a, r, g, b = 0L
      var count      = 0
      def add(p: Int, sign: Int): Unit = {
        a += sign * ((p >>> 24) & 0xff); r += sign * ((p >> 16) & 0xff); g += sign * ((p >> 8) & 0xff)
        b += sign * (p & 0xff); count += sign
      }
      // The window of position 0 is [0, half].
      (0 to math.min(half, length - 1)).foreach(i => add(at(i), 1))
      (0 until length).foreach { i =>
        out(base + i * stride) =
          ((a / count).toInt << 24) | ((r / count).toInt << 16) | ((g / count).toInt << 8) | (b / count).toInt
        val leaving  = i - half
        val entering = i + half + 1
        if (leaving >= 0) add(at(leaving), -1)
        if (entering < length) add(at(entering), 1)
      }
    }

  private def adjustBrightness(image: BufferedImage, level: Int): Either[LLMError, BufferedImage] = {
    val adjustment = (level / 100.0f * 255).toInt
    mapChannels("brightness", image)(c => c + adjustment)
  }

  private def adjustContrast(image: BufferedImage, level: Int): Either[LLMError, BufferedImage] = {
    // level is -100..100, so 259 - level is never 0.
    val factor = (259.0 * (level + 255)) / (255 * (259 - level))
    mapChannels("contrast", image)(c => (factor * (c - 128) + 128).toInt)
  }

  /**
   * Applies `f` to each colour channel of every pixel, clamping to 0..255, into a new image of the same kind; the
   * alpha channel is kept as it is.
   */
  private def mapChannels(operation: String, image: BufferedImage)(f: Int => Int): Either[LLMError, BufferedImage] = {
    val width  = image.getWidth
    val height = image.getHeight
    allocate(operation, width, height, typeFor(image)).map { result =>
      val pixels          = Pixels.argb(image)
      def channel(v: Int) = math.max(0, math.min(255, f(v)))
      pixels.indices.foreach { i =>
        val p = pixels(i)
        pixels(i) = (p & 0xff000000) | (channel((p >> 16) & 0xff) << 16) | (channel((p >> 8) & 0xff) << 8) |
          channel(p & 0xff)
      }
      result.setRGB(0, 0, width, height, pixels, 0, width)
      result
    }
  }

  /**
   * An 8-bit greyscale image; an image with an alpha channel stays ARGB, with each pixel's grey (Rec. 601 luma) in
   * its three colour channels and its alpha kept.
   */
  private def convertToGrayscale(image: BufferedImage): Either[LLMError, BufferedImage] =
    if (image.getColorModel.hasAlpha) {
      mapPixels("grayscale", image) { p =>
        val luma = (0.299 * ((p >> 16) & 0xff) + 0.587 * ((p >> 8) & 0xff) + 0.114 * (p & 0xff)).round.toInt
        (p & 0xff000000) | (luma << 16) | (luma << 8) | luma
      }
    } else
      allocate("grayscale", image.getWidth, image.getHeight, BufferedImage.TYPE_BYTE_GRAY).map { result =>
        val g2d = result.createGraphics()
        g2d.drawImage(image, 0, 0, null)
        g2d.dispose()
        result
      }

  /**
   * A linear contrast stretch: the darkest colour channel value in the image becomes 0 and the brightest 255, every
   * channel scaled alike so colours keep their balance. An image of one value is returned unchanged.
   */
  private def normalizeImage(image: BufferedImage): Either[LLMError, BufferedImage] = {
    val pixels = Pixels.argb(image)
    val (low, high) = pixels.foldLeft((255, 0)) { case ((lo, hi), p) =>
      val r = (p >> 16) & 0xff; val g = (p >> 8) & 0xff; val b = p & 0xff
      (math.min(lo, math.min(r, math.min(g, b))), math.max(hi, math.max(r, math.max(g, b))))
    }
    if (high <= low || (low == 0 && high == 255)) Right(image)
    else mapChannels("normalize", image)(c => ((c - low) * 255.0 / (high - low)).round.toInt)
  }

  /** Applies `f` to every ARGB pixel, into a new image of the same kind. */
  private def mapPixels(operation: String, image: BufferedImage)(f: Int => Int): Either[LLMError, BufferedImage] = {
    val width  = image.getWidth
    val height = image.getHeight
    allocate(operation, width, height, typeFor(image)).map { result =>
      val pixels = Pixels.argb(image)
      pixels.indices.foreach(i => pixels(i) = f(pixels(i)))
      result.setRGB(0, 0, width, height, pixels, 0, width)
      result
    }
  }

  /**
   * `image` encoded as `format`. JPEG and BMP have no alpha channel, so a transparent image is first flattened onto
   * white. JPEG, BMP and GIF hold 8 bits a sample, so a 16-bit image is brought down to 8 first, a grey one keeping its
   * grey values. WebP is refused: the JDK has no WebP writer, and PNG bytes labelled WebP would be sent as WebP. A writer
   * that writes nothing is a `Left`, never empty bytes.
   */
  private def convertToByteArray(image: BufferedImage, format: ImageMediaType): Either[LLMError, Array[Byte]] =
    format match {
      case MediaType.WebP =>
        Left(
          InvalidInputError(
            "targetFormat",
            MediaType.WebP.mimeType,
            "the JDK has no WebP encoder; convert to PNG, JPEG or GIF, or add an ImageIO WebP plugin and encode it yourself"
          )
        )
      case MediaType.Jpeg | MediaType.Bmp if image.getColorModel.hasAlpha =>
        flattenOntoWhite(image).flatMap(BoundedImageIO.encode(_, formatNameOf(format), "encode"))
      // JPEG's and BMP's writers take 8 bits a sample, and GIF's reads 16-bit grey, and grey with alpha, as linear
      // light, so such an image is brought down first, keeping its alpha for GIF (#4368)
      case MediaType.Jpeg | MediaType.Bmp | MediaType.Gif
          if Pixels.deeperThan8Bits(image) || (format == MediaType.Gif && Pixels.greyWithAlpha(image)) =>
        BoundedImageIO
          .guarded("encode")(Pixels.eightBits(image)((w, h, imageType) => allocate("encode", w, h, imageType)))
          .flatten
          .flatMap(BoundedImageIO.encode(_, formatNameOf(format), "encode"))
      case other =>
        BoundedImageIO.encode(image, formatNameOf(other), "encode")
    }

  /** The `ImageIO` writer name: every image media type's extension, except JPEG's `jpg` written as `jpeg`. */
  private def formatNameOf(format: ImageMediaType): String = format match {
    case MediaType.Jpeg => "jpeg"
    case other          => other.extension
  }

  private def flattenOntoWhite(image: BufferedImage): Either[LLMError, BufferedImage] =
    Pixels.drawable(image)((w, h, imageType) => allocate("encode", w, h, imageType)).flatMap(flattened)

  private def flattened(image: BufferedImage): Either[LLMError, BufferedImage] =
    allocate("encode", image.getWidth, image.getHeight, BufferedImage.TYPE_INT_RGB).map { result =>
      val g2d = result.createGraphics()
      g2d.setColor(java.awt.Color.WHITE)
      g2d.fillRect(0, 0, image.getWidth, image.getHeight)
      g2d.drawImage(image, 0, 0, null)
      g2d.dispose()
      result
    }

  private def extractImageMetadata(imagePath: String, image: BoundedImageIO.Header): ImageMetadata =
    ImageMetadata(
      originalPath = Some(imagePath),
      createdAt = Instant.now(),
      processedAt = Instant.now(),
      operations = List.empty,
      colorSpace = Some(if (image.numComponents == 1) "GRAYSCALE" else "RGB"),
      hasAlpha = image.hasAlpha
    )

  private def generateBasicAnalysis(image: BoundedImageIO.Header, prompt: Option[String]): String = {
    val width           = image.width
    val height          = image.height
    val aspectRatio     = width.toDouble / height.toDouble
    val hasAlpha        = image.hasAlpha
    val colorComponents = image.numComponents

    val orientation =
      if (aspectRatio > 1.3) "landscape"
      else if (aspectRatio < 0.77) "portrait"
      else "square"

    val colorDescription = if (colorComponents == 1) "grayscale" else "color"

    s"A ${width}x${height} ${colorDescription} image in ${orientation} orientation" +
      (if (hasAlpha) " with transparency" else "") +
      prompt.map(p => s". Analysis prompt: $p").getOrElse("")
  }

  private def extractBasicTags(image: BoundedImageIO.Header): List[String] = {
    val tags = scala.collection.mutable.ListBuffer[String]()

    val width       = image.width.toLong
    val height      = image.height.toLong
    val aspectRatio = width.toDouble / height.toDouble

    // Basic size tags
    if (width * height > 2000000) tags += "high-resolution"
    else if (width * height < 100000) tags += "low-resolution"

    // Orientation tags
    if (aspectRatio > 1.3) tags += "landscape"
    else if (aspectRatio < 0.77) tags += "portrait"
    else tags += "square"

    // Color tags
    if (image.numComponents == 1) tags += "grayscale"
    else tags += "color"

    if (image.hasAlpha) tags += "transparent"

    tags.toList
  }
}

object LocalImageProcessor {

  /** The default limit on width x height: 50 megapixels, about 200 MB decoded as ARGB. */
  val DefaultMaxPixels: Long = 50_000_000L

  /** The default limit on an image file's size: 50 MiB. */
  val DefaultMaxFileBytes: Long = 50L * 1024 * 1024

  /** The largest `Blur` radius accepted. */
  val MaxBlurRadius: Double = 100.0
}
