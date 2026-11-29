package org.llm4s.imageprocessing.provider

import org.llm4s.imageprocessing.ImageSniffer
import org.llm4s.media.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.util.Using

/** `sniffFile` reads enough of a file's head for every format `ImageSniffer.detect` checks, whatever its name. */
class VisionSniffFileSpec extends AnyFlatSpec with Matchers {

  private def bytes(ints: Int*): Array[Byte] = ints.map(_.toByte).toArray

  private val heads = Seq(
    MediaType.Png  -> bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a),
    MediaType.Jpeg -> bytes(0xff, 0xd8, 0xff, 0xe0),
    MediaType.Gif  -> "GIF89a".getBytes("US-ASCII"),
    MediaType.WebP -> ("RIFF".getBytes("US-ASCII") ++ bytes(0, 0, 0, 0) ++ "WEBPVP8 ".getBytes("US-ASCII")),
    MediaType.Bmp  -> ("BM".getBytes("US-ASCII") ++ Array.fill[Byte](52)(0)),
    MediaType.Tiff -> bytes(0x49, 0x49, 0x2a, 0x00)
  )

  private def withFile[A](suffix: String, content: Array[Byte])(f: Path => A): A = {
    val file = Files.createTempFile("llm4s-sniff", suffix)
    Using.resource(new AutoCloseable { def close(): Unit = Files.deleteIfExists(file): Unit }) { _ =>
      Files.write(file, content ++ Array.fill[Byte](64)(0))
      f(file)
    }
  }

  "VisionSupport.sniffFile" should "detect every supported format from the file's bytes, under a wrong extension" in {
    heads.foreach { case (expected, head) =>
      val wrong = if (expected == MediaType.Png) ".jpg" else ".png"
      withFile(wrong, head)(file => withClue(expected)(VisionSupport.sniffFile(file.toString) shouldBe expected))
    }
  }

  it should "read at least as many bytes as the longest prefix detect checks" in {
    ImageSniffer.HeaderBytes should be >= 14
  }
}
