package org.llm4s.imageprocessing.provider

import java.awt.image.BufferedImage

/**
 * A JPEG's EXIF orientation (tag 0x0112), and the transform that shows the image upright (#3149). A phone stores a
 * portrait photo as landscape pixels plus this tag; `ImageIO` ignores the tag, so without it a resize, crop or
 * save writes the photo sideways.
 *
 * The values are EXIF's: 1 upright, 2 mirrored, 3 rotated 180, 4 flipped, 5 transposed, 6 rotated 90 clockwise to
 * be upright, 7 transversed, 8 rotated 90 anticlockwise to be upright.
 */
private[imageprocessing] object ExifOrientation {

  /** The bytes of a file read for its orientation: every APP segment fits in the first 64 KiB after the SOI. */
  val ScanBytes: Int = 128 * 1024

  /** The orientation the EXIF block of the JPEG `bytes` start with declares, 1 when there is none or it is invalid. */
  def read(bytes: Array[Byte]): Int = {
    def u8(i: Int): Int    = if (i >= 0 && i < bytes.length) bytes(i) & 0xff else -1
    def u16be(i: Int): Int = (u8(i) << 8) | u8(i + 1)

    // Walks the JPEG segments from the SOI to the first APP1 holding `Exif\0\0`, stopping at the scan.
    def findExif(pos: Int): Option[Int] =
      if (pos + 4 > bytes.length || u8(pos) != 0xff) None
      else {
        val marker = u8(pos + 1)
        val length = u16be(pos + 2)
        if (marker == 0xda || marker == 0xd9 || length < 2) None
        else if (marker == 0xe1 && isExifHeader(pos + 4)) Some(pos + 10)
        else findExif(pos + 2 + length)
      }

    def isExifHeader(i: Int): Boolean =
      u8(i) == 'E' && u8(i + 1) == 'x' && u8(i + 2) == 'i' && u8(i + 3) == 'f' && u8(i + 4) == 0 && u8(i + 5) == 0

    def orientationAt(tiff: Int): Option[Int] = {
      val little = u8(tiff) == 'I' && u8(tiff + 1) == 'I'
      val big    = u8(tiff) == 'M' && u8(tiff + 1) == 'M'
      def u16(i: Int): Int =
        if (little) u8(tiff + i) | (u8(tiff + i + 1) << 8) else (u8(tiff + i) << 8) | u8(tiff + i + 1)
      def u32(i: Int): Long =
        if (little) (u16(i).toLong & 0xffff) | ((u16(i + 2).toLong & 0xffff) << 16)
        else ((u16(i).toLong & 0xffff) << 16) | (u16(i + 2).toLong & 0xffff)
      if (!(little || big) || u16(2) != 42) None
      else {
        val ifd = u32(4)
        if (ifd < 8 || ifd > bytes.length) None
        else {
          val count = u16(ifd.toInt)
          (0 until count).iterator
            .map(n => ifd.toInt + 2 + n * 12)
            .takeWhile(entry => tiff + entry + 12 <= bytes.length)
            .collectFirst { case entry if u16(entry) == 0x0112 && u16(entry + 2) == 3 => u16(entry + 8) }
        }
      }
    }

    if (u8(0) != 0xff || u8(1) != 0xd8) 1
    else findExif(2).flatMap(orientationAt).filter(o => o >= 1 && o <= 8).getOrElse(1)
  }

  /** Whether `orientation` swaps width and height. */
  def swapsSides(orientation: Int): Boolean = orientation >= 5 && orientation <= 8

  /**
   * `image` shown upright for `orientation`, into an image `allocate` makes (width, height, type); `image` itself
   * for orientation 1.
   */
  def upright[E](image: BufferedImage, orientation: Int)(
    allocate: (Int, Int, Int) => Either[E, BufferedImage]
  ): Either[E, BufferedImage] =
    if (orientation <= 1 || orientation > 8) Right(image)
    else {
      val w         = image.getWidth
      val h         = image.getHeight
      val (dw, dh)  = if (swapsSides(orientation)) (h, w) else (w, h)
      val imageType = if (image.getColorModel.hasAlpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
      allocate(dw, dh, imageType).map { result =>
        // a greyscale JPEG keeps its grey values (#4368)
        val source = Pixels.argb(image)
        val target = new Array[Int](source.length)
        (0 until h).foreach { y =>
          (0 until w).foreach { x =>
            // the target index (ty * dw + tx) of source pixel (x, y)
            val index = orientation match {
              case 2 => y * dw + (w - 1 - x)
              case 3 => (h - 1 - y) * dw + (w - 1 - x)
              case 4 => (h - 1 - y) * dw + x
              case 5 => x * dw + y
              case 6 => x * dw + (h - 1 - y)
              case 7 => (w - 1 - x) * dw + (h - 1 - y)
              case _ => (w - 1 - x) * dw + y // 8
            }
            target(index) = source(y * w + x)
          }
        }
        result.setRGB(0, 0, dw, dh, target, 0, dw)
        result
      }
    }
}
