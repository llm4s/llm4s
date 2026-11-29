package org.llm4s.samples.imageprocessing

import org.llm4s.error.InvalidInputError
import org.llm4s.media.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.file.{ Files, Path }
import java.util.Comparator
import javax.imageio.ImageIO
import scala.util.{ Try, Using }

/**
 * The sample, run for real in a temporary directory: the facts below hold for the image it draws, on any platform.
 */
class LocalImageProcessingExampleSpec extends AnyFlatSpec with Matchers {

  private val PngMagic  = Seq(0x89, 0x50, 0x4e, 0x47).map(_.toByte)
  private val JpegMagic = Seq(0xff, 0xd8).map(_.toByte)

  private def withReport(test: (LocalImageProcessingExample.Report, Path) => Any): Unit = {
    val dir = Files.createTempDirectory("llm4s-image-sample-spec")
    val outcome = Try {
      val report = LocalImageProcessingExample.run(dir).fold(e => fail(e.formatted), identity)
      test(report, dir)
    }
    Using.resource(Files.walk(dir))(_.sorted(Comparator.reverseOrder()).forEach(p => Files.delete(p)))
    outcome.fold(error => throw error, _ => ())
  }

  "LocalImageProcessingExample" should "draw its source image as a PNG in the work directory" in withReport {
    (report, dir) =>
      report.source.getParent shouldBe dir
      Files.readAllBytes(report.source).take(4).toSeq shouldBe PngMagic
      report.analysis.description should include(
        s"${LocalImageProcessingExample.SourceWidth}x${LocalImageProcessingExample.SourceHeight} color image"
      )
      (report.analysis.tags should contain).allOf("landscape", "color")
  }

  it should "resize into the box and keep the aspect ratio" in withReport { (report, _) =>
    val box = LocalImageProcessingExample.ResizeBox
    // 320x200 into 160x160: the width fills the box and the height follows the 8:5 ratio.
    (report.resized.width, report.resized.height) shouldBe ((box, 100))
    report.resized.width * LocalImageProcessingExample.SourceHeight shouldBe
      report.resized.height * LocalImageProcessingExample.SourceWidth
    report.resized.data.take(4).toSeq shouldBe PngMagic
  }

  it should "crop, rotate a quarter turn and convert to grayscale, in that order" in withReport { (report, _) =>
    val crop = LocalImageProcessingExample.CropOp
    // The 200x100 crop, turned 90 degrees, is 100 wide and 200 high.
    (report.processed.width, report.processed.height) shouldBe ((crop.height, crop.width))
    report.processed.format shouldBe MediaType.Png
    report.processed.data.take(4).toSeq shouldBe PngMagic

    val image = Using.resource(new ByteArrayInputStream(report.processed.data))(ImageIO.read)
    image.getColorModel.getNumComponents shouldBe 1
    report.processedAnalysis.tags should contain("grayscale")

    // The red patch is the crop's top-left corner and the green one its bottom-right; a clockwise quarter turn moves
    // them to the top-right and the bottom-left. The sky is everywhere else, and the lightest of the three.
    def grey(x: Int, y: Int) = image.getRaster.getSample(x, y, 0)
    val red                  = grey(90, 20)
    val green                = grey(10, 180)
    val sky                  = grey(50, 100)
    grey(10, 20) shouldBe sky  // top-left
    grey(90, 180) shouldBe sky // bottom-right
    red should be < green
    green should be < sky
  }

  it should "convert the source to JPEG" in withReport { (report, dir) =>
    report.jpeg.format shouldBe MediaType.Jpeg
    report.jpeg.data.take(2).toSeq shouldBe JpegMagic
    (report.jpeg.width, report.jpeg.height) shouldBe
      ((LocalImageProcessingExample.SourceWidth, LocalImageProcessingExample.SourceHeight))
    Files.readAllBytes(dir.resolve("converted.jpg")).take(2).toSeq shouldBe JpegMagic
  }

  it should "return an out-of-bounds crop as a Left, not throw" in withReport { (report, _) =>
    report.outOfBounds shouldBe an[InvalidInputError]
    report.outOfBounds.formatted should include("out of bounds")
  }

  it should "save every output beside the source and print each step" in withReport { (report, dir) =>
    report.saved
      .map(_.getFileName.toString) shouldBe List("source.png", "resized.png", "processed.png", "converted.jpg")
    report.saved.foreach(p => Files.size(dir.resolve(p.getFileName)) should be > 0L)

    val lines = LocalImageProcessingExample.render(report)
    Seq("1. analyzeImage", "2. resizeImage", "3. preprocessImage", "4. convertFormat", "5. An out-of-bounds crop")
      .foreach(step => lines.exists(_.contains(step)) shouldBe true)
  }
}
