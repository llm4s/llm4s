package org.llm4s.imageprocessing.provider

import org.llm4s.error.{ InvalidInputError, ProcessingError }
import org.llm4s.imageprocessing.{ ImageOperation, ImageSniffer }
import org.llm4s.media.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.{ ByteArrayInputStream, ByteArrayOutputStream }
import java.nio.file.{ Files, Path }
import javax.imageio.ImageIO

/** Media type sniffing, keyword rules, alpha, EXIF orientation and encoding (#3148, #3149). */
class VisionFixesSpec extends AnyFlatSpec with Matchers {

  private val processor = new LocalImageProcessor()

  private def encoded(image: BufferedImage, format: String): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    ImageIO.write(image, format, out) shouldBe true
    out.toByteArray
  }

  private def withFile[A](bytes: Array[Byte], suffix: String)(f: Path => A): A = {
    val path = Files.createTempFile("vision-fixes", suffix)
    try {
      Files.write(path, bytes)
      f(path)
    } finally Files.deleteIfExists(path)
  }

  /** A 40 x 20 image: the left half red, the right half blue, fully opaque or half transparent. */
  private def halves(imageType: Int, alpha: Int = 255): BufferedImage = {
    val image = new BufferedImage(40, 20, imageType)
    val g     = image.createGraphics()
    g.setColor(new Color(255, 0, 0, alpha)); g.fillRect(0, 0, 20, 20)
    g.setColor(new Color(0, 0, 255, alpha)); g.fillRect(20, 0, 20, 20)
    g.dispose()
    image
  }

  private def decode(bytes: Array[Byte]): BufferedImage = ImageIO.read(new ByteArrayInputStream(bytes))

  "ImageSniffer" should "name each format from its leading bytes" in {
    val image = halves(BufferedImage.TYPE_INT_RGB)
    ImageSniffer.detect(encoded(image, "png")) shouldBe Some(MediaType.Png)
    ImageSniffer.detect(encoded(image, "jpg")) shouldBe Some(MediaType.Jpeg)
    ImageSniffer.detect(encoded(image, "gif")) shouldBe Some(MediaType.Gif)
    ImageSniffer.detect(encoded(image, "bmp")) shouldBe Some(MediaType.Bmp)
    ImageSniffer.detect(encoded(image, "tiff")) shouldBe Some(MediaType.Tiff)
    ImageSniffer.detect("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".getBytes("ISO-8859-1")) shouldBe Some(MediaType.WebP)
    ImageSniffer.detect("RIFF\u0000\u0000\u0000\u0000WAVEfmt ".getBytes("ISO-8859-1")) shouldBe None
    ImageSniffer.detect("hello".getBytes("UTF-8")) shouldBe None
    ImageSniffer.detect(Array.emptyByteArray) shouldBe None
  }

  "VisionSupport keyword rules" should "match whole words, plurals and phrases, never a substring (#3148)" in {
    VisionSupport.tags("A street with personal items, a category list and a city") shouldBe List("city", "street")
    VisionSupport.tags("Two dogs in the living  room") shouldBe List("dog", "living room")
    VisionSupport.objects("a catalogue on the tablet").map(_.label) shouldBe Nil
    VisionSupport.objects("Cats sit on a chair").map(_.label) shouldBe List("cat", "chair")
    VisionSupport.objects("a dog").foreach(o => (o.confidence, o.boundingBox) shouldBe ((None, None)))
  }

  it should "match the plurals that do not just add an s, and no word that only looks like one (#3148)" in {
    VisionSupport.tags("Two men, three women, children and babies") shouldBe List("man", "woman", "child", "baby")
    VisionSupport.tags("Clear skies over cities, beaches and new technologies") shouldBe
      List("city", "sky", "beach", "technology")
    VisionSupport.tags("The lion's manes, and nobody cares") shouldBe Nil
    VisionSupport.objects("nobody cares").map(_.label) shouldBe Nil
  }

  "LocalImageProcessor" should "keep transparency through a resize, crop, rotate, blur, brightness and grayscale" in
    withFile(encoded(halves(BufferedImage.TYPE_INT_ARGB, alpha = 128), "png"), ".png") { path =>
      val operations = List(
        ImageOperation.Resize(20, 10),
        ImageOperation.Crop(0, 0, 10, 10),
        ImageOperation.Rotate(90),
        ImageOperation.Blur(1),
        ImageOperation.Brightness(10),
        ImageOperation.Contrast(10),
        ImageOperation.Grayscale
      )
      operations.foreach { op =>
        val out = processor.preprocessImage(path.toString, List(op)).toOption.get
        withClue(op.toString) {
          val image = decode(out.data)
          image.getColorModel.hasAlpha shouldBe true
          ((image.getRGB(image.getWidth / 2, image.getHeight / 2) >>> 24) & 0xff) should ((be > 100).and(be < 160))
        }
      }
    }

  it should "flatten transparency onto white for JPEG and BMP, never return empty bytes (#3149)" in
    withFile(encoded(halves(BufferedImage.TYPE_INT_ARGB, alpha = 0), "png"), ".png") { path =>
      Seq(MediaType.Jpeg, MediaType.Bmp).foreach { format =>
        val out = processor.convertFormat(path.toString, format).toOption.get
        withClue(format.toString) {
          out.data should not be empty
          ImageSniffer.detect(out.data) shouldBe Some(format)
          val rgb = decode(out.data).getRGB(5, 5) & 0xffffff
          ((rgb >> 16) & 0xff) should be > 240 // white, not black
          (rgb & 0xff) should be > 240
        }
      }
    }

  it should "write what each format says it is" in
    withFile(encoded(halves(BufferedImage.TYPE_INT_RGB), "png"), ".png") { path =>
      Seq(MediaType.Png, MediaType.Jpeg, MediaType.Gif, MediaType.Bmp, MediaType.Tiff).foreach { format =>
        ImageSniffer.detect(processor.convertFormat(path.toString, format).toOption.get.data) shouldBe Some(format)
      }
      processor.convertFormat(path.toString, MediaType.WebP).left.toOption.get shouldBe a[InvalidInputError]
    }

  it should "stretch the contrast for Normalize" in {
    val image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB)
    image.setRGB(0, 0, 0x404040)
    image.setRGB(1, 0, 0x808080)
    withFile(encoded(image, "png"), ".png") { path =>
      val out = decode(processor.preprocessImage(path.toString, List(ImageOperation.Normalize)).toOption.get.data)
      out.getRGB(0, 0) & 0xffffff shouldBe 0x000000
      out.getRGB(1, 0) & 0xffffff shouldBe 0xffffff
    }
  }

  /** `jpeg` with an EXIF APP1 segment declaring `orientation` inserted after its APP0. */
  private def withOrientation(jpeg: Array[Byte], orientation: Int): Array[Byte] = {
    val tiff = Array[Int](
      'M',
      'M',
      0x00,
      0x2a,
      0,
      0,
      0,
      8, // big-endian header, IFD0 at 8
      0,
      1, // one entry
      0x01,
      0x12,
      0,
      3,
      0,
      0,
      0,
      1,
      0,
      orientation,
      0,
      0, // Orientation, SHORT, 1, value
      0,
      0,
      0,
      0 // no next IFD
    )
    val payload = "Exif\u0000\u0000".getBytes("ISO-8859-1") ++ tiff.map(_.toByte)
    val length  = payload.length + 2
    val app1    = Array[Byte](0xff.toByte, 0xe1.toByte, (length >> 8).toByte, length.toByte) ++ payload
    // after the JFIF APP0 segment the JDK writer puts first
    val app0End = 4 + (((jpeg(4) & 0xff) << 8) | (jpeg(5) & 0xff))
    jpeg.take(app0End) ++ app1 ++ jpeg.drop(app0End)
  }

  "ExifOrientation" should "read the orientation a JPEG declares, and 1 for none" in {
    val jpeg = encoded(halves(BufferedImage.TYPE_INT_RGB), "jpg")
    ExifOrientation.read(jpeg) shouldBe 1
    (1 to 8).foreach(o => ExifOrientation.read(withOrientation(jpeg, o)) shouldBe o)
    ExifOrientation.read(encoded(halves(BufferedImage.TYPE_INT_RGB), "png")) shouldBe 1
  }

  "LocalImageProcessor" should "turn a JPEG upright for its EXIF orientation before an operation (#3149)" in
    withFile(withOrientation(encoded(halves(BufferedImage.TYPE_INT_RGB), "jpg"), 6), ".jpg") { path =>
      // Orientation 6: rotate 90 degrees clockwise to show it, so the red left half becomes the top.
      val header = processor.analyzeImage(path.toString).toOption.get
      header.description should include("20x40")
      val out = processor.preprocessImage(path.toString, List(ImageOperation.Grayscale)).toOption.get
      (out.width, out.height) shouldBe ((20, 40))
      val upright = decode(processor.convertFormat(path.toString, MediaType.Png).toOption.get.data)
      (upright.getWidth, upright.getHeight) shouldBe ((20, 40))
      val top    = upright.getRGB(10, 5)
      val bottom = upright.getRGB(10, 35)
      ((top >> 16) & 0xff) should be > ((top & 0xff) + 100)       // red
      (bottom & 0xff) should be > (((bottom >> 16) & 0xff) + 100) // blue
    }

  "VisionSupport.prepare" should "refuse a file that is no known image format before any request" in
    withFile("plain text".getBytes("UTF-8"), ".png") { path =>
      VisionSupport.prepare(path.toString, 1024, processor).left.toOption.get shouldBe a[InvalidInputError]
    }

  it should "report a missing file as a ProcessingError" in {
    VisionSupport.prepare("/no/such/image.png", 1024, processor).left.toOption.get shouldBe a[ProcessingError]
  }
}
