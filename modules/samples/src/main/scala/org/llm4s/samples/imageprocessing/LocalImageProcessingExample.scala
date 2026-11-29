package org.llm4s.samples.imageprocessing

import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.imageprocessing.{ ImageAnalysisResult, ImageOperation, ImageProcessing, ProcessedImage }
import org.llm4s.media.MediaType
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.{ Files, Path }
import javax.imageio.ImageIO
import scala.util.Try

/**
 * `llm4s-image`'s local processor, offline: no API key, no network and no image file to download.
 *
 * It draws a 320x200 test image, saves it as a PNG in a work directory, then runs the processor's four calls on it:
 *  1. `analyzeImage`: size, orientation and colour, read from the file's header (a vision model is what describes
 *     what is in the picture; the local processor only reports facts about the file);
 *  1. `resizeImage` into a 160x160 box, keeping the aspect ratio, so the result is 160x100;
 *  1. `preprocessImage` with a `Crop`, a 90 degree `Rotate` and `Grayscale`, applied in that order;
 *  1. `convertFormat` to JPEG.
 *
 * Then a `Crop` that reaches past the image's edge, which comes back as a `Left`, not an exception. Every output is
 * saved next to the source image, and `main` prints where.
 *
 * {{{
 * sbt "samples/runMain org.llm4s.samples.imageprocessing.LocalImageProcessingExample"
 * }}}
 */
object LocalImageProcessingExample {

  private val logger = LoggerFactory.getLogger(getClass)

  /** The test image's size. */
  private[samples] val SourceWidth  = 320
  private[samples] val SourceHeight = 200

  /** The box the resize fits the image into. */
  private[samples] val ResizeBox = 160

  /** The crop: a 200x100 rectangle from (60, 50), inside the 320x200 image. */
  private[samples] val CropOp = ImageOperation.Crop(x = 60, y = 50, width = 200, height = 100)

  /** A crop that starts inside the image and ends 60 pixels past its right edge. */
  private[samples] val OutOfBoundsCrop = ImageOperation.Crop(x = 260, y = 0, width = 120, height = 100)

  /**
   * What the sample produced.
   *
   * @param source       the PNG the sample drew
   * @param analysis     `analyzeImage` on the source
   * @param resized      `resizeImage` into a `ResizeBox` square, keeping the aspect ratio
   * @param processed    `preprocessImage` with crop, rotate and grayscale
   * @param processedAnalysis `analyzeImage` on the processed image, once saved: it is grayscale now
   * @param jpeg         `convertFormat` of the source to JPEG
   * @param outOfBounds  the error the out-of-bounds crop returned
   * @param saved        every file written, the source first
   */
  final case class Report(
    source: Path,
    analysis: ImageAnalysisResult,
    resized: ProcessedImage,
    processed: ProcessedImage,
    processedAnalysis: ImageAnalysisResult,
    jpeg: ProcessedImage,
    outOfBounds: LLMError,
    saved: List[Path]
  )

  def main(args: Array[String]): Unit = {
    val outcome = for {
      workDir <- Try(Files.createTempDirectory("llm4s-image-sample")).toResult
      report  <- run(workDir)
    } yield report

    outcome.fold(
      error => logger.error("[LocalImageProcessingExample] Failed: {}", error.formatted),
      report => render(report).foreach(line => logger.info(line))
    )
  }

  /** Draws the test image in `workDir`, runs every step on it and saves the outputs there too. */
  private[samples] def run(workDir: Path): Result[Report] = {
    val processor = ImageProcessing.localImageProcessor()
    for {
      source <- drawTestImage(workDir.resolve("source.png"))
      path = source.toString
      analysis  <- processor.analyzeImage(path)
      resized   <- processor.resizeImage(path, ResizeBox, ResizeBox, maintainAspectRatio = true)
      processed <- processor.preprocessImage(path, List(CropOp, ImageOperation.Rotate(90), ImageOperation.Grayscale))
      jpeg      <- processor.convertFormat(path, MediaType.Jpeg)
      // Here the error is the result this step wants: a crop that succeeded would be the failure.
      outOfBounds <- processor
        .preprocessImage(path, List(OutOfBoundsCrop))
        .fold(
          error => Right(error),
          image => Left(ProcessingError("crop", s"expected a Left, got a ${image.width}x${image.height} image"))
        )
      resizedPath   = workDir.resolve("resized.png")
      processedPath = workDir.resolve("processed.png")
      jpegPath      = workDir.resolve("converted.jpg")
      _                 <- resized.saveToFile(resizedPath)
      _                 <- processed.saveToFile(processedPath)
      _                 <- jpeg.saveToFile(jpegPath)
      processedAnalysis <- processor.analyzeImage(processedPath.toString)
    } yield Report(
      source = source,
      analysis = analysis,
      resized = resized,
      processed = processed,
      processedAnalysis = processedAnalysis,
      jpeg = jpeg,
      outOfBounds = outOfBounds,
      saved = List(source, resizedPath, processedPath, jpegPath)
    )
  }

  /**
   * A 320x200 PNG with no asset file: a sky-blue background, a red rectangle in the top left and a green one in the
   * bottom right, so a rotation or a crop is visible when you open the outputs.
   */
  private[samples] def drawTestImage(path: Path): Result[Path] =
    Try {
      val image = new BufferedImage(SourceWidth, SourceHeight, BufferedImage.TYPE_INT_RGB)
      val g     = image.createGraphics()
      g.setColor(new Color(135, 206, 235))
      g.fillRect(0, 0, SourceWidth, SourceHeight)
      g.setColor(Color.RED)
      g.fillRect(20, 20, 100, 60)
      g.setColor(new Color(0, 160, 0))
      g.fillRect(200, 120, 100, 60)
      g.dispose()
      ImageIO.write(image, "png", path.toFile)
    }.toResult.flatMap(written =>
      if (written) Right(path) else Left(ProcessingError("draw", "no PNG writer in this JDK"))
    )

  /** The lines `main` prints. */
  private[samples] def render(report: Report): List[String] = {
    def dims(image: ProcessedImage) =
      s"${image.width}x${image.height} ${image.format.mimeType}, ${image.sizeInBytes} bytes"
    List(
      "=== Local image processing, no API key ===",
      s"Source:     ${report.source}",
      s"1. analyzeImage:    ${report.analysis.description}",
      s"                    tags: ${report.analysis.tags.mkString(", ")}",
      s"2. resizeImage:     into a ${ResizeBox}x$ResizeBox box, keeping the aspect ratio: ${dims(report.resized)}",
      s"3. preprocessImage: crop ${CropOp.width}x${CropOp.height} at (${CropOp.x}, ${CropOp.y}), rotate 90, grayscale: " +
        dims(report.processed),
      s"                    analyzed again: ${report.processedAnalysis.description}",
      s"4. convertFormat:   ${dims(report.jpeg)}",
      s"5. An out-of-bounds crop is a value, not an exception: ${report.outOfBounds.formatted}",
      s"Files written to ${report.source.getParent}:",
    ) ++ report.saved.map(p => s"  ${p.getFileName}")
  }
}
