package org.llm4s.imagegeneration

import org.llm4s.media.{ ImageMediaType, MediaType }

import java.util.Base64
import scala.annotation.tailrec
import scala.util.Try

/**
 * What a generated image's own bytes say it is: its format from the magic bytes and its dimensions from the header,
 * so a [[GeneratedImage]] reports the image the provider returned rather than the one that was asked for (#3151).
 *
 * Only the header is read (PNG `IHDR`, JPEG `SOFn`, WebP `VP8`/`VP8L`/`VP8X`, GIF's logical screen); nothing is
 * decoded, so a huge declared size costs nothing. Unrecognised or truncated bytes give `None`s, never an exception.
 */
private[imagegeneration] object ImageBytes {

  /** The format and dimensions an image's bytes declare, each `None` when the bytes do not say. */
  final case class Sniffed(format: Option[ImageMediaType], dimensions: Option[(Int, Int)]) {

    /** The dimensions as an [[ImageSize]]: a named size when one matches, else `Custom`. */
    def size: Option[ImageSize] = dimensions.map { case (w, h) => fromDimensions(w, h) }
  }

  val Unknown: Sniffed = Sniffed(None, None)

  // Enough base64 for any JPEG whose SOF follows the usual EXIF and ICC segments; the rest is never decoded.
  private val Base64Prefix = 256 * 1024

  private val Named: Seq[ImageSize] = Seq(
    ImageSize.Square512,
    ImageSize.Square1024,
    ImageSize.Landscape768x512,
    ImageSize.Portrait512x768,
    ImageSize.Landscape1536x1024,
    ImageSize.Portrait1024x1536
  )

  /** `width x height` as an [[ImageSize]]: the named size with those dimensions, else `Custom(width, height)`. */
  def fromDimensions(width: Int, height: Int): ImageSize =
    Named.find(s => s.width == width && s.height == height).getOrElse(ImageSize.Custom(width, height))

  /** A `WIDTHxHEIGHT` string, as OpenAI's `size` field carries one, as an [[ImageSize]]; `auto` is `Auto`. */
  def parseSize(text: String): Option[ImageSize] =
    text.trim.toLowerCase(java.util.Locale.ROOT) match {
      case "auto" => Some(ImageSize.Auto)
      case other =>
        other.split('x') match {
          case Array(w, h) =>
            for {
              width  <- w.toIntOption.filter(_ > 0)
              height <- h.toIntOption.filter(_ > 0)
            } yield fromDimensions(width, height)
          case _ => None
        }
    }

  /** Sniff base64-encoded image data; only a prefix is decoded. */
  def sniffBase64(data: String): Sniffed = {
    val prefix = data.take(Base64Prefix)
    val usable = prefix.take(prefix.length - prefix.length % 4)
    Try(Base64.getDecoder.decode(usable)).toOption.fold(Unknown)(sniff)
  }

  /** Sniff raw image bytes. */
  def sniff(bytes: Array[Byte]): Sniffed = {
    def u8(i: Int): Int    = if (i >= 0 && i < bytes.length) bytes(i) & 0xff else -1
    def be16(i: Int): Int  = (u8(i) << 8) | u8(i + 1)
    def le16(i: Int): Int  = u8(i) | (u8(i + 1) << 8)
    def le24(i: Int): Int  = u8(i) | (u8(i + 1) << 8) | (u8(i + 2) << 16)
    def be32(i: Int): Long = (be16(i).toLong << 16) | be16(i + 2).toLong
    def ascii(i: Int, n: Int): String =
      if (i + n <= bytes.length) new String(bytes, i, n, java.nio.charset.StandardCharsets.ISO_8859_1) else ""
    def dims(w: Long, h: Long): Option[(Int, Int)] =
      if (w > 0 && h > 0 && w <= Int.MaxValue && h <= Int.MaxValue) Some((w.toInt, h.toInt)) else None
    def has(n: Int): Boolean = bytes.length >= n

    if (has(24) && u8(0) == 0x89 && ascii(1, 3) == "PNG" && ascii(12, 4) == "IHDR")
      Sniffed(Some(MediaType.Png), dims(be32(16), be32(20)))
    else if (has(3) && u8(0) == 0xff && u8(1) == 0xd8 && u8(2) == 0xff)
      Sniffed(Some(MediaType.Jpeg), jpegDimensions(bytes))
    else if (has(12) && ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP") {
      val webp = ascii(12, 4) match {
        case "VP8 " if has(30) => dims((le16(26) & 0x3fff).toLong, (le16(28) & 0x3fff).toLong)
        case "VP8L" if has(25) && u8(20) == 0x2f =>
          val (b0, b1, b2, b3) = (u8(21), u8(22), u8(23), u8(24))
          dims(1L + (((b1 & 0x3f) << 8) | b0), 1L + (((b3 & 0x0f) << 10) | (b2 << 2) | ((b1 & 0xc0) >> 6)))
        case "VP8X" if has(30) => dims(1L + le24(24), 1L + le24(27))
        case _                 => None
      }
      Sniffed(Some(MediaType.WebP), webp)
    } else if (has(10) && (ascii(0, 6) == "GIF87a" || ascii(0, 6) == "GIF89a"))
      Sniffed(Some(MediaType.Gif), dims(le16(6).toLong, le16(8).toLong))
    else Unknown
  }

  // Walk the JPEG markers to the first start-of-frame (SOF0-SOF15 bar DHT, JPG and DAC).
  private def jpegDimensions(bytes: Array[Byte]): Option[(Int, Int)] = {
    def u8(i: Int): Int   = if (i >= 0 && i < bytes.length) bytes(i) & 0xff else -1
    def be16(i: Int): Int = (u8(i) << 8) | u8(i + 1)

    @tailrec
    def walk(i: Int): Option[(Int, Int)] =
      if (i + 3 >= bytes.length || u8(i) != 0xff) None
      else {
        val marker = u8(i + 1)
        if (marker == 0xff) walk(i + 1) // fill byte
        else if (marker == 0xd8 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) walk(i + 2)
        else if (marker == 0xd9 || marker == 0xda) None // end of image, or scan data before any frame header
        else {
          val length = be16(i + 2)
          val isSof  = marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc
          if (isSof) {
            val (h, w) = (be16(i + 5), be16(i + 7))
            if (i + 8 < bytes.length && w > 0 && h > 0) Some((w, h)) else None
          } else if (length < 2) None
          else walk(i + 2 + length)
        }
      }

    walk(2)
  }
}
