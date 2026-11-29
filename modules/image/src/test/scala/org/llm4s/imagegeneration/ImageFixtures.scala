package org.llm4s.imagegeneration

import java.util.Base64

/** Image headers with given dimensions: just enough bytes for a format and size to be read from them. */
object ImageFixtures {

  private def be32(v: Int): Seq[Int]     = Seq((v >>> 24) & 0xff, (v >>> 16) & 0xff, (v >>> 8) & 0xff, v & 0xff)
  private def be16(v: Int): Seq[Int]     = Seq((v >>> 8) & 0xff, v & 0xff)
  private def le16(v: Int): Seq[Int]     = Seq(v & 0xff, (v >>> 8) & 0xff)
  private def le24(v: Int): Seq[Int]     = Seq(v & 0xff, (v >>> 8) & 0xff, (v >>> 16) & 0xff)
  private def ascii(s: String): Seq[Int] = s.map(_.toInt)
  private def bytes(values: Seq[Int]): Array[Byte] = values.map(_.toByte).toArray

  def png(width: Int, height: Int): Array[Byte] =
    bytes(
      Seq(0x89) ++ ascii("PNG") ++ Seq(0x0d, 0x0a, 0x1a, 0x0a) ++ be32(13) ++ ascii("IHDR") ++ be32(width) ++
        be32(height) ++ Seq(8, 6, 0, 0, 0)
    )

  /** A JPEG with an APP0 segment before its SOF0 frame header. */
  def jpeg(width: Int, height: Int): Array[Byte] =
    bytes(
      Seq(0xff, 0xd8) ++ Seq(0xff, 0xe0) ++ be16(16) ++ ascii("JFIF") ++ Seq(0, 1, 1, 0) ++ be16(1) ++ be16(1) ++
        Seq(0, 0) ++ Seq(0xff, 0xc0) ++ be16(17) ++ Seq(8) ++ be16(height) ++ be16(width) ++ Seq(3) ++
        Seq.fill(9)(0) ++ Seq(0xff, 0xd9)
    )

  def webpVp8x(width: Int, height: Int): Array[Byte] =
    bytes(
      ascii("RIFF") ++ Seq(0, 0, 0, 0) ++ ascii("WEBPVP8X") ++ Seq(10, 0, 0, 0) ++ Seq(0, 0, 0, 0) ++
        le24(width - 1) ++ le24(height - 1)
    )

  def webpVp8(width: Int, height: Int): Array[Byte] =
    bytes(
      ascii("RIFF") ++ Seq(0, 0, 0, 0) ++ ascii("WEBPVP8 ") ++ Seq(0, 0, 0, 0) ++ Seq(0, 0, 0) ++
        Seq(0x9d, 0x01, 0x2a) ++ le16(width) ++ le16(height)
    )

  def webpVp8l(width: Int, height: Int): Array[Byte] = {
    val w  = width - 1
    val h  = height - 1
    val b0 = w & 0xff
    val b1 = ((w >>> 8) & 0x3f) | ((h & 0x03) << 6)
    val b2 = (h >>> 2) & 0xff
    val b3 = (h >>> 10) & 0x0f
    bytes(ascii("RIFF") ++ Seq(0, 0, 0, 0) ++ ascii("WEBPVP8L") ++ Seq(0, 0, 0, 0) ++ Seq(0x2f, b0, b1, b2, b3))
  }

  def gif(width: Int, height: Int): Array[Byte] =
    bytes(ascii("GIF89a") ++ le16(width) ++ le16(height) ++ Seq(0, 0, 0))

  def base64(data: Array[Byte]): String = Base64.getEncoder.encodeToString(data)
}
