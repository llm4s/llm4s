package org.llm4s.imageprocessing.provider

import java.awt.color.ColorSpace
import java.awt.image.{ BufferedImage, ComponentColorModel }

/**
 * An image's pixels as sRGB ARGB values, as `BufferedImage.getRGB` gives them, except for a greyscale image (#4368).
 *
 * The JDK takes the samples of a grey `ComponentColorModel` (`TYPE_BYTE_GRAY`, `TYPE_USHORT_GRAY`, and grey with
 * alpha, which a greyscale PNG decodes to) as linear light, so `getRGB` converts them: a stored 128 comes back as 188,
 * 64 as 137. A greyscale file holds its values as a viewer shows them, the JDK writes a grey raster's samples back as
 * they are, and drawing a grey image onto an RGB one copies them unconverted too. Here a grey sample is read as it is
 * stored, scaled to 8 bits, so an operation that reads pixels sees what the file shows.
 */
private[provider] object Pixels {

  /** Every pixel of `image`, row by row, as `image.getRGB(0, 0, width, height, null, 0, width)` lays them out. */
  def argb(image: BufferedImage): Array[Int] = {
    val width  = image.getWidth
    val height = image.getHeight
    image.getColorModel match {
      case model: ComponentColorModel if model.getColorSpace.getType == ColorSpace.TYPE_GRAY =>
        grey(image, model, width, height)
      case _ => image.getRGB(0, 0, width, height, null, 0, width)
    }
  }

  /**
   * `image`, or, when it is grey with an alpha channel, the same pixels as a `TYPE_INT_ARGB` image that `allocate`
   * makes (width, height, type). `Graphics2D.drawImage` converts a grey image with alpha as `getRGB` does (an opaque
   * grey one it copies unconverted), so one is converted here once, as it is read, for the operations that draw it.
   */
  def drawable[E](
    image: BufferedImage
  )(allocate: (Int, Int, Int) => Either[E, BufferedImage]): Either[E, BufferedImage] =
    image.getColorModel match {
      case model: ComponentColorModel if model.getColorSpace.getType == ColorSpace.TYPE_GRAY && model.hasAlpha =>
        val width  = image.getWidth
        val height = image.getHeight
        allocate(width, height, BufferedImage.TYPE_INT_ARGB).map { result =>
          result.setRGB(0, 0, width, height, grey(image, model, width, height), 0, width)
          result
        }
      case _ => Right(image)
    }

  /** Whether a sample of `image` has more than 8 bits, which the JDK's JPEG and BMP writers refuse (#4368). */
  def deeperThan8Bits(image: BufferedImage): Boolean =
    image.getColorModel.getComponentSize.exists(_ > 8)

  /**
   * An opaque `image` with 8 bits a sample, for the JDK's JPEG and BMP writers: a grey one as `TYPE_BYTE_GRAY` holding
   * its samples scaled, an RGB one drawn as `TYPE_INT_RGB`, made by `allocate` (width, height, type).
   */
  def eightBits[E](
    image: BufferedImage
  )(allocate: (Int, Int, Int) => Either[E, BufferedImage]): Either[E, BufferedImage] = {
    val width  = image.getWidth
    val height = image.getHeight
    image.getColorModel match {
      case model: ComponentColorModel if model.getColorSpace.getType == ColorSpace.TYPE_GRAY =>
        allocate(width, height, BufferedImage.TYPE_BYTE_GRAY).map { result =>
          val values = grey(image, model, width, height).map(_ & 0xff)
          result.getRaster.setSamples(0, 0, width, height, 0, values)
          result
        }
      case _ =>
        allocate(width, height, BufferedImage.TYPE_INT_RGB).map { result =>
          val g2d = result.createGraphics()
          g2d.drawImage(image, 0, 0, null)
          g2d.dispose()
          result
        }
    }
  }

  private def grey(image: BufferedImage, model: ComponentColorModel, width: Int, height: Int): Array[Int] = {
    val raster   = image.getRaster
    val values   = raster.getSamples(0, 0, width, height, 0, null: Array[Int])
    val greyMax  = (1 << model.getComponentSize(0)) - 1
    val alphas   = Option.when(model.hasAlpha)(raster.getSamples(0, 0, width, height, 1, null: Array[Int]))
    val alphaMax = if (model.hasAlpha) (1 << model.getComponentSize(1)) - 1 else 0
    Array.tabulate(values.length) { i =>
      val alpha  = alphas.fold(255)(a => to8Bits(a(i), alphaMax))
      val stored = to8Bits(values(i), greyMax)
      // a premultiplied sample holds grey times alpha; the pixel is the grey itself
      val g =
        if (!model.isAlphaPremultiplied || alpha == 255) stored
        else if (alpha == 0) 0
        else math.min(255, (stored * 255 + alpha / 2) / alpha)
      (alpha << 24) | (g << 16) | (g << 8) | g
    }
  }

  /** `sample`, of a component whose largest value is `max`, as a value from 0 to 255, rounded. */
  private def to8Bits(sample: Int, max: Int): Int =
    if (max == 255) sample else ((sample.toLong * 255 + max / 2) / max).toInt
}
