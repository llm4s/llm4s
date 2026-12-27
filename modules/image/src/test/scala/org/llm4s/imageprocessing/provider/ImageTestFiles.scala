package org.llm4s.imageprocessing.provider

/** Image files the image specs build. */
object ImageTestFiles {

  /** `jpeg` with an EXIF APP1 segment declaring `orientation` inserted after its APP0. */
  def withOrientation(jpeg: Array[Byte], orientation: Int): Array[Byte] = {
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
}
