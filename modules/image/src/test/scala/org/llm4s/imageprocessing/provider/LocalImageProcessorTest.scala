package org.llm4s.imageprocessing.provider

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.time.{ Seconds, Span }
import org.llm4s.imageprocessing._
import org.llm4s.media.MediaType

import java.nio.file.{ Files, Paths }
import java.awt.image.BufferedImage
import java.awt.Color
import javax.imageio.ImageIO

import scala.concurrent.ExecutionContext.Implicits.global

class LocalImageProcessorTest extends AnyFlatSpec with Matchers with ScalaFutures {

  // The 150ms default is too tight for a loaded CI runner (it failed on Windows)
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(5, Seconds))

  val processor = new LocalImageProcessor()

  def createTestImage(width: Int, height: Int): BufferedImage = {
    val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val g2d   = image.createGraphics()
    g2d.setColor(Color.RED)
    g2d.fillRect(0, 0, width, height)
    g2d.setColor(Color.BLUE)
    g2d.fillRect(width / 4, height / 4, width / 2, height / 2)
    g2d.dispose()
    image
  }

  def saveTestImage(image: BufferedImage, path: String): Unit =
    ImageIO.write(image, "png", Paths.get(path).toFile)

  def withTempImage(width: Int = 100, height: Int = 100)(
    test: String => Any
  ): Unit = {
    val tempFile = Files.createTempFile("test", ".png")
    val path     = tempFile.toString

    val testImage = createTestImage(width, height)
    saveTestImage(testImage, path)

    try test(path)
    finally Files.deleteIfExists(tempFile)
  }

  "LocalImageProcessor" should "analyze image with basic information" in
    withTempImage(100, 100) { path =>
      val result = processor.analyzeImage(path, None)

      result.isRight shouldBe true

      result.foreach { analysis =>
        analysis.description should include("100x100")
        analysis.description should include("color")
        analysis.confidence shouldBe None
        analysis.tags should not be empty
        analysis.metadata.originalPath shouldBe Some(path)
      }
    }

  it should "analyze image asynchronously" in
    withTempImage(100, 100) { path =>
      whenReady(processor.analyzeImageAsync(path)) { result =>
        result.isRight shouldBe true

        result.foreach { analysis =>
          analysis.description should include("100x100")
          analysis.confidence shouldBe None
          analysis.tags should not be empty
        }
      }
    }

  it should "resize image successfully" in
    withTempImage(200, 200) { path =>
      val result =
        processor.resizeImage(path, 100, 100, maintainAspectRatio = false)

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.format shouldBe MediaType.Png
        processedImage.data.length should be > 0
        processedImage.metadata.operations should contain(
          ImageOperation.Resize(100, 100, false)
        )
      }
    }

  it should "maintain aspect ratio when resizing" in
    withTempImage(200, 100) { path =>
      val result =
        processor.resizeImage(path, 100, 100, maintainAspectRatio = true)

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 50
      }
    }

  it should "crop image successfully" in
    withTempImage(200, 200) { path =>
      val result = processor.preprocessImage(
        path,
        List(ImageOperation.Crop(50, 50, 100, 100))
      )

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.metadata.operations should contain(
          ImageOperation.Crop(50, 50, 100, 100)
        )
      }
    }

  it should "rotate image successfully" in
    withTempImage(100, 200) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Rotate(90.0)))

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 200
        processedImage.height shouldBe 100
        processedImage.metadata.operations should contain(
          ImageOperation.Rotate(90.0)
        )
      }
    }

  it should "keep every pixel of an image with an odd side when it rotates by a right angle" in
    Seq((5, 4), (4, 5), (5, 5)).foreach { case (w, h) =>
      // each pixel has a colour of its own, so one that is moved, lost or left black shows
      val source = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
      for {
        x <- 0 until w
        y <- 0 until h
      } source.setRGB(x, y, new Color(40 * (x + 1), 40 * (y + 1), 255).getRGB)
      def pixels(image: BufferedImage) =
        Vector.tabulate(image.getHeight, image.getWidth)((y, x) => new Color(image.getRGB(x, y)))

      val upright = pixels(source)
      val clockwise = Map(
        90.0  -> Vector.tabulate(w, h)((y, x) => upright(h - 1 - x)(y)),
        180.0 -> upright.reverse.map(_.reverse),
        270.0 -> Vector.tabulate(w, h)((y, x) => upright(x)(w - 1 - y))
      )
      withTempImage() { path =>
        saveTestImage(source, path)
        clockwise.foreach { case (degrees, expected) =>
          val rotated = processor.preprocessImage(path, List(ImageOperation.Rotate(degrees)))
          val image   = ImageIO.read(new java.io.ByteArrayInputStream(rotated.fold(e => fail(e.message), _.data)))
          withClue(s"$w x $h by $degrees: ")(pixels(image) shouldBe expected)
        }
      }
    }

  it should "apply blur successfully" in
    withTempImage() { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Blur(5.0)))

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.format shouldBe MediaType.Png
        processedImage.data.length should be > 0
        processedImage.metadata.operations should contain(
          ImageOperation.Blur(5.0)
        )
      }
    }

  // ✅ RESTORED POSITIVE TESTS

  it should "adjust brightness successfully" in
    withTempImage(100, 100) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Brightness(20)))

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.metadata.operations should contain(
          ImageOperation.Brightness(20)
        )
      }
    }

  it should "adjust contrast successfully" in
    withTempImage(100, 100) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Contrast(20)))

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.metadata.operations should contain(
          ImageOperation.Contrast(20)
        )
      }
    }

  it should "convert to grayscale successfully" in
    withTempImage(100, 100) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Grayscale))

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        processedImage.metadata.operations should contain(
          ImageOperation.Grayscale
        )
      }
    }

  it should "convert format successfully" in
    withTempImage() { path =>
      val result = processor.convertFormat(path, MediaType.Jpeg)

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.format shouldBe MediaType.Jpeg
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
      }
    }

  it should "handle multiple operations in sequence" in
    withTempImage(200, 200) { path =>
      val operations = List(
        ImageOperation.Resize(100, 100),
        ImageOperation.Blur(3.0),
        ImageOperation.Brightness(20)
      )

      val result = processor.preprocessImage(path, operations)

      result.isRight shouldBe true

      result.foreach { processedImage =>
        processedImage.width shouldBe 100
        processedImage.height shouldBe 100
        (processedImage.metadata.operations should contain).allOf(
          ImageOperation.Resize(100, 100),
          ImageOperation.Blur(3.0),
          ImageOperation.Brightness(20)
        )
      }
    }

  it should "fail with invalid file path" in {
    processor.analyzeImage("/nonexistent/file.png", None).isLeft shouldBe true
  }

  // ✅ RESTORED NEGATIVE TESTS

  it should "fail with invalid image file" in {
    val tempFile = Files.createTempFile("invalid", ".txt")
    Files.write(tempFile, "not an image".getBytes)

    val result = processor.preprocessImage(tempFile.toString, List())

    result.isLeft shouldBe true

    Files.deleteIfExists(tempFile)
  }

  it should "fail with invalid resize dimensions" in
    withTempImage(100, 100) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Resize(-1, 200)))

      result.isLeft shouldBe true
    }

  it should "fail with invalid crop dimensions" in
    withTempImage(100, 100) { path =>
      val result =
        processor.preprocessImage(path, List(ImageOperation.Crop(0, 0, 500, 500)))

      result.isLeft shouldBe true
    }

  it should "refuse WebP output rather than label PNG bytes WebP (#3149)" in
    withTempImage() { path =>
      val result = processor.convertFormat(path, MediaType.WebP)

      result.left.toOption.get shouldBe a[org.llm4s.error.InvalidInputError]
    }
}
