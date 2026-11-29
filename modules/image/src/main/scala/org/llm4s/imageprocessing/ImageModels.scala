package org.llm4s.imageprocessing

import java.nio.file.Path
import java.time.Instant
import org.llm4s.error.{ InvalidInputError, LLMError, ProcessingError }
import org.llm4s.media.ImageMediaType
import org.llm4s.llmconnect.model.TokenUsage
import cats.data.Validated
import cats.syntax.validated._

/**
 * Represents various image processing operations.
 */
sealed trait ImageOperation

object ImageOperation {

  /**
   * Resize operation with specific dimensions.
   */
  case class Resize(width: Int, height: Int, maintainAspectRatio: Boolean = true) extends ImageOperation

  /**
   * Crop operation with coordinates and dimensions.
   */
  case class Crop(x: Int, y: Int, width: Int, height: Int) extends ImageOperation

  /**
   * Rotate operation with angle in degrees.
   */
  case class Rotate(degrees: Double) extends ImageOperation

  /**
   * Apply blur filter.
   */
  case class Blur(radius: Double) extends ImageOperation

  /**
   * Adjust brightness (-100 to 100).
   */
  case class Brightness(level: Int) extends ImageOperation

  /**
   * Adjust contrast (-100 to 100).
   */
  case class Contrast(level: Int) extends ImageOperation

  /**
   * Convert to grayscale.
   */
  case object Grayscale extends ImageOperation

  /**
   * Normalize image: a linear contrast stretch, the darkest channel value to 0 and the brightest to 255.
   */
  case object Normalize extends ImageOperation
}

/**
 * Represents a processed image with metadata.
 */
case class ProcessedImage(
  data: Array[Byte],
  format: ImageMediaType,
  width: Int,
  height: Int,
  metadata: ImageMetadata
) {

  /**
   * Save the processed image to a file. The bytes are written to a temporary file in the same directory and
   * then moved into place, so a failed write never leaves a partial file. An existing file at `path` (the
   * source image included) is an `InvalidInputError` unless `overwrite` is true.
   */
  def saveToFile(path: Path, overwrite: Boolean = false): Either[LLMError, Unit] =
    // Use cats Validated for path validation, then safely write
    validatePath(path).toEither.flatMap { normalizedPath =>
      org.llm4s.imagegeneration.ImageFiles
        .writeAtomically(normalizedPath, data, overwrite)
        .left
        .map {
          case _: java.nio.file.FileAlreadyExistsException =>
            InvalidInputError("path", path.toString, "File already exists; pass overwrite = true to replace it")
          case e: java.nio.file.AccessDeniedException =>
            ProcessingError("save", s"Access denied: ${e.getMessage}", Some(e))
          case e: java.nio.file.NoSuchFileException =>
            ProcessingError("save", s"Directory does not exist: ${e.getMessage}", Some(e))
          case e: java.nio.file.FileSystemException =>
            ProcessingError("save", s"File system error: ${e.getMessage}", Some(e))
          case e =>
            ProcessingError("save", s"Unexpected error: ${e.getMessage}", Some(e))
        }
    }

  /**
   * Validate path for security using cats Validated.
   */
  private def validatePath(path: Path): Validated[LLMError, Path] = {
    val normalizedPath = path.normalize()
    val currentDir     = path.getFileSystem.getPath(".").normalize()

    if (
      normalizedPath.startsWith(currentDir.resolve("..")) ||
      normalizedPath.startsWith(currentDir.resolve("../"))
    ) {
      InvalidInputError("path", path.toString, "Path traversal detected").invalid
    } else {
      normalizedPath.valid
    }
  }

  /**
   * Get image size in bytes.
   */
  def sizeInBytes: Long = data.length
}

/**
 * Metadata associated with an image.
 */
case class ImageMetadata(
  originalPath: Option[String] = None,
  createdAt: Instant = Instant.now(),
  processedAt: Instant = Instant.now(),
  operations: List[ImageOperation] = List.empty,
  colorSpace: Option[String] = None,
  dpi: Option[Int] = None,
  hasAlpha: Boolean = false,
  compressionRatio: Option[Double] = None
)

/**
 * Result of image analysis operations.
 *
 * `description` is the model's reply (for the local processor, facts read from the file). The other fields are not
 * structured output from a model: see the image processing guide.
 *
 * @param description the model's reply
 * @param confidence a confidence the model reported; `None` from every built-in client, which has none to report
 * @param tags words of the reply found, as whole words, in a fixed keyword list
 * @param objects object names of a fixed list found, as whole words, in the reply
 * @param emotions always empty from the built-in clients
 * @param text the reply itself for `extractText`; `None` for `analyzeImage`
 * @param metadata facts read from the local file
 * @param usage the tokens the provider reported for the call, when it reported them
 */
case class ImageAnalysisResult(
  description: String,
  confidence: Option[Double],
  tags: List[String] = List.empty,
  objects: List[DetectedObject] = List.empty,
  emotions: List[DetectedEmotion] = List.empty,
  text: Option[String] = None, // OCR results
  metadata: ImageMetadata,
  usage: Option[TokenUsage] = None
)

/**
 * Represents a detected object in an image.
 *
 * @param label the object's name
 * @param confidence a confidence the model reported; `None` when it reported none
 * @param boundingBox where the model said the object is; `None` when it said nothing that was parsed
 */
case class DetectedObject(
  label: String,
  confidence: Option[Double] = None,
  boundingBox: Option[BoundingBox] = None
)

/**
 * Represents detected emotions in an image.
 */
case class DetectedEmotion(
  emotion: String,
  confidence: Double
)

/**
 * Bounding box coordinates for detected objects.
 */
case class BoundingBox(
  x: Int,
  y: Int,
  width: Int,
  height: Int
)
