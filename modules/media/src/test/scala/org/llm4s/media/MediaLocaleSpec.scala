package org.llm4s.media

import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

/**
 * Under a Turkish default locale `"GIF".toLowerCase` is `"gıf"` (dotless i), so a lookup that lower-cases with the
 * default locale misses every name that contains an upper-case `I`.
 */
class MediaLocaleSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  private var savedLocale: Locale = _

  override def beforeEach(): Unit = {
    savedLocale = Locale.getDefault
    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
  }

  override def afterEach(): Unit = Locale.setDefault(savedLocale)

  "MediaType.fromExtension" should "match upper-case extensions under a Turkish default locale" in {
    MediaType.fromExtension("GIF") shouldBe Some(MediaType.Gif)
    MediaType.fromExtension(".TIFF") shouldBe Some(MediaType.Tiff)
    MediaType.fromExtension("TIF") shouldBe Some(MediaType.Tiff)
    MediaType.fromPath("photos/CAT.GIF") shouldBe Some(MediaType.Gif)
  }

  "MediaType.fromMimeType" should "match upper-case MIME strings under a Turkish default locale" in {
    MediaType.fromMimeType("IMAGE/GIF") shouldBe Some(MediaType.Gif)
    MediaType.fromMimeType("Image/Tiff; charset=binary") shouldBe Some(MediaType.Tiff)
  }

  "MediaCategory.fromMimeType" should "match upper-case top-level types under a Turkish default locale" in {
    MediaCategory.fromMimeType("IMAGE/PNG") shouldBe Some(MediaCategory.Image)
    MediaCategory.fromMimeType("VIDEO/MP4") shouldBe Some(MediaCategory.Video)
    MediaCategory.fromMimeType("APPLICATION/PDF") shouldBe Some(MediaCategory.Application)
  }
}
