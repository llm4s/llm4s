package org.llm4s.imageprocessing

import org.llm4s.media.{ ImageMediaType, MediaType }

/**
 * The format of an image from its leading bytes (its magic number), not from a file name: a JPEG saved as
 * `photo.png` is a JPEG (#3149). `llm4s-media` holds the vocabulary and does no sniffing; the sniffing is here.
 *
 * Recognised: PNG, JPEG, GIF, WebP, BMP and TIFF. Anything else is `None`.
 */
private[llm4s] object ImageSniffer {

  /**
   * The number of leading bytes to read for [[detect]]: more than the longest prefix any format it checks needs (14
   * for BMP's file header), so a reader of a file's head never cuts a format off.
   */
  val HeaderBytes: Int = 32

  /** The format `bytes` start with, if it is one of the image formats `MediaType` names. */
  def detect(bytes: Array[Byte]): Option[ImageMediaType] = {
    def at(i: Int): Int = if (i < bytes.length) bytes(i) & 0xff else -1
    def startsWith(offset: Int, expected: Int*): Boolean =
      expected.indices.forall(i => at(offset + i) == expected(i))
    def ascii(offset: Int, text: String): Boolean = startsWith(offset, text.map(_.toInt)*)

    if (bytes == null) None
    else if (startsWith(0, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) Some(MediaType.Png)
    else if (startsWith(0, 0xff, 0xd8, 0xff)) Some(MediaType.Jpeg)
    else if (ascii(0, "GIF87a") || ascii(0, "GIF89a")) Some(MediaType.Gif)
    else if (ascii(0, "RIFF") && ascii(8, "WEBP")) Some(MediaType.WebP)
    else if (ascii(0, "BM") && bytes.length >= 14) Some(MediaType.Bmp)
    else if (startsWith(0, 0x49, 0x49, 0x2a, 0x00) || startsWith(0, 0x4d, 0x4d, 0x00, 0x2a)) Some(MediaType.Tiff)
    else None
  }
}
