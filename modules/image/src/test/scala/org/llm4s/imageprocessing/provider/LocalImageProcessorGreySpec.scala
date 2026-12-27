package org.llm4s.imageprocessing.provider

import org.llm4s.imageprocessing.ImageOperation
import org.llm4s.media.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.Transparency
import java.awt.color.ColorSpace
import java.awt.image.{ BufferedImage, ComponentColorModel, DataBuffer }
import java.io.{ ByteArrayInputStream, ByteArrayOutputStream }
import java.nio.file.{ Files, Path }
import javax.imageio.ImageIO

/**
 * A greyscale image keeps its grey values through every operation (#4368). The JDK reads a grey raster as linear light,
 * so `BufferedImage.getRGB` gives a stored 128 back as 188: an operation that read pixels that way made a greyscale
 * image lighter, even when it should have changed nothing. The values here are the ones the file holds and a viewer
 * shows.
 */
class LocalImageProcessorGreySpec extends AnyFlatSpec with Matchers {

  private val processor = new LocalImageProcessor()

  /** The three kinds of greyscale image ImageIO decodes a PNG to, holding `values` in a row; alpha is opaque. */
  private val kinds: Seq[(String, Seq[Int] => BufferedImage)] = Seq(
    "8-bit grey"         -> (values => grey(values, DataBuffer.TYPE_BYTE, alpha = false)),
    "16-bit grey"        -> (values => grey(values, DataBuffer.TYPE_USHORT, alpha = false)),
    "8-bit grey, alpha"  -> (values => grey(values, DataBuffer.TYPE_BYTE, alpha = true)),
    "16-bit grey, alpha" -> (values => grey(values, DataBuffer.TYPE_USHORT, alpha = true))
  )

  /** `values` (0 to 255) in a row, with as many bits a sample as `dataType` has; a 16-bit sample repeats the byte. */
  private def grey(values: Seq[Int], dataType: Int, alpha: Boolean): BufferedImage = {
    val model = new ComponentColorModel(
      ColorSpace.getInstance(ColorSpace.CS_GRAY),
      alpha,
      false,
      if (alpha) Transparency.TRANSLUCENT else Transparency.OPAQUE,
      dataType
    )
    val raster = model.createCompatibleWritableRaster(values.size, 1)
    val scale  = if (dataType == DataBuffer.TYPE_USHORT) 257 else 1
    values.zipWithIndex.foreach { case (v, x) =>
      raster.setSample(x, 0, 0, v * scale)
      if (alpha) raster.setSample(x, 0, 1, 255 * scale)
    }
    new BufferedImage(model, raster, false, null)
  }

  private def encoded(image: BufferedImage, format: String): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    ImageIO.write(image, format, out) shouldBe true
    out.toByteArray
  }

  private def withFile[A](bytes: Array[Byte], suffix: String)(body: Path => A): A = {
    val path = Files.createTempFile("llm4s-grey", suffix)
    try {
      Files.write(path, bytes)
      body(path)
    } finally Files.deleteIfExists(path): Unit
  }

  /**
   * The grey values a processed PNG holds: a grey raster's samples as stored (scaled to 8 bits), or the red channel of
   * an RGB one, read without `getRGB`'s conversion of grey.
   */
  private def greyValues(png: Array[Byte]): Seq[Int] = {
    val image  = ImageIO.read(new ByteArrayInputStream(png))
    val raster = image.getRaster
    val bits   = image.getColorModel.getComponentSize(0)
    (0 until image.getWidth).map { x =>
      if (image.getColorModel.getColorSpace.getType == ColorSpace.TYPE_GRAY)
        math.round(raster.getSample(x, 0, 0) * 255.0 / ((1 << bits) - 1)).toInt
      else (image.getRGB(x, 0) >> 16) & 0xff
    }
  }

  private def processed(image: BufferedImage, operations: ImageOperation*): Seq[Int] =
    withFile(encoded(image, "png"), ".png") { path =>
      greyValues(processor.preprocessImage(path.toString, operations.toList).fold(e => fail(e.message), _.data))
    }

  private val unchanged: Seq[(String, ImageOperation)] = Seq(
    "Brightness(0)" -> ImageOperation.Brightness(0),
    "Contrast(0)"   -> ImageOperation.Contrast(0),
    "Blur(0)"       -> ImageOperation.Blur(0.0),
    "Grayscale"     -> ImageOperation.Grayscale,
    "Rotate(0)"     -> ImageOperation.Rotate(0.0),
    // the operations that draw the image, which converts a grey image with alpha as getRGB does
    "Resize to its own size" -> ImageOperation.Resize(3, 1, maintainAspectRatio = false),
    "Crop to the whole"      -> ImageOperation.Crop(0, 0, 3, 1)
  )

  "An operation that changes nothing" should "leave the grey values of a greyscale image as they are" in
    kinds.foreach { case (kind, make) =>
      unchanged.foreach { case (name, operation) =>
        withClue(s"$kind, $name: ")(processed(make(Seq(128, 128, 128)), operation) shouldBe Seq(128, 128, 128))
      }
    }

  "Brightness and Contrast" should "start from the grey values the image holds" in
    kinds.foreach { case (kind, make) =>
      withClue(s"$kind: ") {
        // 20 percent of 255 is 51
        processed(make(Seq(64, 128)), ImageOperation.Brightness(20)) shouldBe Seq(115, 179)
        // a contrast of 50 scales by 259 * 305 / (255 * 209), about 1.48, about 128
        processed(make(Seq(64, 128)), ImageOperation.Contrast(50)) shouldBe Seq(33, 128)
      }
    }

  "Normalize" should "stretch the grey values the image holds" in
    kinds.foreach { case (kind, make) =>
      // 64 becomes 0, 192 becomes 255, and 128, halfway, 128 (127.5 rounded)
      withClue(s"$kind: ")(processed(make(Seq(64, 128, 192)), ImageOperation.Normalize) shouldBe Seq(0, 128, 255))
    }

  "Blur" should "average the grey values the image holds" in
    kinds.foreach { case (kind, make) =>
      // a 3-pixel window, cut short at either end: (0 + 96) / 2, (0 + 96 + 192) / 3, (96 + 192) / 2
      withClue(s"$kind: ")(processed(make(Seq(0, 96, 192)), ImageOperation.Blur(0.0)) shouldBe Seq(48, 96, 144))
    }

  "Grayscale followed by another operation" should "keep the grey Grayscale made" in {
    val rgb = new BufferedImage(3, 1, BufferedImage.TYPE_INT_RGB)
    Seq(0x404040, 0x808080, 0xc0c0c0).zipWithIndex.foreach { case (p, x) => rgb.setRGB(x, 0, p) }
    processed(rgb, ImageOperation.Grayscale, ImageOperation.Brightness(0)) shouldBe Seq(64, 128, 192)
    processed(rgb, ImageOperation.Grayscale, ImageOperation.Normalize) shouldBe Seq(0, 128, 255)
  }

  "convertFormat" should "keep a greyscale image's grey values in every format it writes" in
    kinds.foreach { case (kind, make) =>
      withFile(encoded(make(Seq(64, 128, 192)), "png"), ".png") { path =>
        Seq(MediaType.Png, MediaType.Jpeg, MediaType.Bmp, MediaType.Gif, MediaType.Tiff).foreach { format =>
          val out = processor.convertFormat(path.toString, format).fold(e => fail(e.message), _.data)
          val png = encoded(ImageIO.read(new ByteArrayInputStream(out)), "png")
          // JPEG is lossy: within 2 of each value
          withClue(s"$kind as $format: ")(greyValues(png).zip(Seq(64, 128, 192)).foreach { case (got, want) =>
            math.abs(got - want) should be <= (if (format == MediaType.Jpeg) 2 else 0)
          })
        }
      }
    }

  "A greyscale JPEG with an EXIF orientation" should "be turned upright with its grey values as they are" in {
    val jpeg = encoded(grey(Seq.fill(8)(128), DataBuffer.TYPE_BYTE, alpha = false), "jpg")
    withFile(ImageTestFiles.withOrientation(jpeg, 3), ".jpg") { path =>
      // orientation 3 turns it half a turn, which needs no change to its size
      greyValues(processor.preprocessImage(path.toString, Nil).fold(e => fail(e.message), _.data)) shouldBe
        Seq.fill(8)(128)
    }
  }

  "Pixels.argb" should "give what getRGB gives for an image that is not greyscale" in
    Seq(
      BufferedImage.TYPE_INT_RGB,
      BufferedImage.TYPE_INT_ARGB,
      BufferedImage.TYPE_3BYTE_BGR,
      BufferedImage.TYPE_BYTE_INDEXED
    )
      .foreach { imageType =>
        val image = new BufferedImage(4, 2, imageType)
        Seq(0xff102030, 0x80405060, 0xff000000, 0xffffffff, 0xff7f7f7f, 0x00000000, 0xffc08040, 0xff123456).zipWithIndex
          .foreach { case (p, i) => image.setRGB(i % 4, i / 4, p) }
        withClue(s"type $imageType: ")(Pixels.argb(image).toSeq shouldBe image.getRGB(0, 0, 4, 2, null, 0, 4).toSeq)
      }

  it should "give a grey image's samples as they are stored, scaled to 8 bits, with its alpha" in {
    Pixels.argb(grey(Seq(0, 64, 128, 255), DataBuffer.TYPE_BYTE, alpha = false)).toSeq shouldBe
      Seq(0xff000000, 0xff404040, 0xff808080, 0xffffffff)
    Pixels.argb(grey(Seq(0, 64, 128, 255), DataBuffer.TYPE_USHORT, alpha = false)).toSeq shouldBe
      Seq(0xff000000, 0xff404040, 0xff808080, 0xffffffff)

    val translucent = grey(Seq(128, 128), DataBuffer.TYPE_BYTE, alpha = true)
    translucent.getRaster.setSample(1, 0, 1, 64)
    Pixels.argb(translucent).toSeq shouldBe Seq(0xff808080, 0x40808080)
  }

  it should "give a premultiplied grey sample's grey, not grey times alpha" in {
    val model = new ComponentColorModel(
      ColorSpace.getInstance(ColorSpace.CS_GRAY),
      true,
      true,
      Transparency.TRANSLUCENT,
      DataBuffer.TYPE_BYTE
    )
    val raster = model.createCompatibleWritableRaster(3, 1)
    // grey 128 at alpha 128 is stored as 64; at alpha 0 nothing is stored
    Seq((64, 128), (128, 255), (0, 0)).zipWithIndex.foreach { case ((g, a), x) =>
      raster.setSample(x, 0, 0, g); raster.setSample(x, 0, 1, a)
    }
    Pixels.argb(new BufferedImage(model, raster, true, null)).toSeq shouldBe Seq(0x80808080, 0xff808080, 0x00000000)
  }

  private def decoded(bytes: Array[Byte]): BufferedImage = ImageIO.read(new ByteArrayInputStream(bytes))

  /** An 8 x 1 image whose left half is opaque and right half fully transparent. */
  private def halfTransparent(model: ComponentColorModel, opaque: Seq[Int]): BufferedImage = {
    val raster = model.createCompatibleWritableRaster(8, 1)
    val max    = (1 << model.getComponentSize(0)) - 1
    (0 until 8).foreach { x =>
      opaque.indices.foreach(band => raster.setSample(x, 0, band, if (x < 4) opaque(band) else 0))
      raster.setSample(x, 0, opaque.size, if (x < 4) max else 0)
    }
    new BufferedImage(model, raster, false, null)
  }

  private def withAlpha(space: Int, dataType: Int) =
    new ComponentColorModel(ColorSpace.getInstance(space), true, false, Transparency.TRANSLUCENT, dataType)

  "convertFormat to GIF" should "keep a transparent pixel transparent, whatever the depth (review of #4370)" in {
    val images = Seq(
      "8-bit RGBA"         -> halfTransparent(withAlpha(ColorSpace.CS_sRGB, DataBuffer.TYPE_BYTE), Seq(255, 0, 0)),
      "16-bit RGBA"        -> halfTransparent(withAlpha(ColorSpace.CS_sRGB, DataBuffer.TYPE_USHORT), Seq(65535, 0, 0)),
      "8-bit grey, alpha"  -> halfTransparent(withAlpha(ColorSpace.CS_GRAY, DataBuffer.TYPE_BYTE), Seq(128)),
      "16-bit grey, alpha" -> halfTransparent(withAlpha(ColorSpace.CS_GRAY, DataBuffer.TYPE_USHORT), Seq(128 * 257))
    )
    images.foreach { case (kind, image) =>
      withFile(encoded(image, "png"), ".png") { path =>
        val gif = decoded(processor.convertFormat(path.toString, MediaType.Gif).fold(e => fail(e.message), _.data))
        withClue(s"$kind: ") {
          (gif.getRGB(6, 0) >>> 24) shouldBe 0 // transparent, not opaque black
          (gif.getRGB(1, 0) >>> 24) shouldBe 255
          val opaque = gif.getRGB(1, 0) & 0xffffff
          opaque shouldBe (if (kind.contains("grey")) 0x808080 else 0xff0000)
        }
      }
    }
  }

  /**
   * A greyscale TIFF of 32-bit `dataType` samples (integer or floating point), a quarter, half and three quarters of
   * full scale: not uniform, so Normalize makes a new image (a uniform one it returns as it is, which no PNG writer
   * takes in floating point, on main too).
   */
  private def grey32Tiff(dataType: Int): Array[Byte] = {
    val model =
      new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY), false, false, Transparency.OPAQUE, dataType)
    val raster = model.createCompatibleWritableRaster(3, 1)
    (0 until 3).foreach { x =>
      if (dataType == DataBuffer.TYPE_FLOAT) raster.setSample(x, 0, 0, (x + 1) / 4.0f)
      else raster.setSample(x, 0, 0, (Int.MaxValue / 4) * (x + 1))
    }
    encoded(new BufferedImage(model, raster, false, null), "tiff")
  }

  "A greyscale TIFF of 32-bit samples" should "be processed and converted as before, never failing on its depth (review of #4370)" in
    Seq("float" -> DataBuffer.TYPE_FLOAT, "integer" -> DataBuffer.TYPE_INT).foreach { case (kind, dataType) =>
      withFile(grey32Tiff(dataType), ".tiff") { path =>
        Seq(
          ImageOperation.Brightness(0),
          ImageOperation.Contrast(0),
          ImageOperation.Blur(0.0),
          ImageOperation.Normalize
        ).foreach { operation =>
          val result = processor.preprocessImage(path.toString, List(operation))
          // Integer samples are read by getRGB as on main, which gives them back as near one value, so Normalize
          // returns the 32-bit image as it is and the PNG writer refuses it: a Left, as on main
          val succeeds = kind == "float" || operation != ImageOperation.Normalize
          withClue(s"$kind, $operation: ")(if (succeeds) result.isRight shouldBe true else result.isLeft shouldBe true)
        }
        Seq(MediaType.Png, MediaType.Jpeg, MediaType.Bmp, MediaType.Gif, MediaType.Tiff).foreach { format =>
          // a Left at most, never a thrown exception
          withClue(s"$kind as $format: ")(noException should be thrownBy processor.convertFormat(path.toString, format))
        }
      }
    }

  "A grey image with alpha that no operation draws" should "keep its depth and its two channels (review of #4370)" in
    Seq(DataBuffer.TYPE_BYTE -> 8, DataBuffer.TYPE_USHORT -> 16).foreach { case (dataType, bits) =>
      val stored = if (bits == 16) 15879 else 62
      val model  = withAlpha(ColorSpace.CS_GRAY, dataType)
      val raster = model.createCompatibleWritableRaster(2, 1)
      (0 until 2).foreach { x =>
        raster.setSample(x, 0, 0, stored); raster.setSample(x, 0, 1, (1 << bits) - 1)
      }
      withFile(encoded(new BufferedImage(model, raster, false, null), "png"), ".png") { path =>
        val outputs = Seq(
          "convertFormat PNG"  -> processor.convertFormat(path.toString, MediaType.Png),
          "convertFormat TIFF" -> processor.convertFormat(path.toString, MediaType.Tiff),
          "no operation"       -> processor.preprocessImage(path.toString, Nil)
        )
        outputs.foreach { case (what, result) =>
          val image = decoded(result.fold(e => fail(e.message), _.data))
          withClue(s"$bits-bit, $what: ") {
            image.getColorModel.getColorSpace.getType shouldBe ColorSpace.TYPE_GRAY
            image.getRaster.getNumBands shouldBe 2
            image.getColorModel.getComponentSize(0) shouldBe bits
            image.getRaster.getSample(0, 0, 0) shouldBe stored
          }
        }
      }
    }

  /** An opaque TIFF of 32-bit integer samples, grey or RGB, holding a smooth ramp from dark to light. */
  private def int32Tiff(space: Int): Array[Byte] = {
    val model =
      new ComponentColorModel(ColorSpace.getInstance(space), false, false, Transparency.OPAQUE, DataBuffer.TYPE_INT)
    val raster = model.createCompatibleWritableRaster(8, 1)
    (0 until 8).foreach { x =>
      (0 until raster.getNumBands).foreach(band => raster.setSample(x, 0, band, (Int.MaxValue / 8) * x))
    }
    encoded(new BufferedImage(model, raster, false, null), "tiff")
  }

  "A TIFF of 32-bit integer samples" should "be refused as JPEG or BMP, as on main, not written as a wrong picture (review of #4370)" in
    Seq("grey" -> ColorSpace.CS_GRAY, "RGB" -> ColorSpace.CS_sRGB).foreach { case (kind, space) =>
      withFile(int32Tiff(space), ".tiff") { path =>
        Seq(MediaType.Jpeg, MediaType.Bmp).foreach { format =>
          // the JDK misreads such samples when it draws them, turning a ramp into black and white
          withClue(s"$kind as $format: ")(processor.convertFormat(path.toString, format).isLeft shouldBe true)
        }
      }
    }
}
