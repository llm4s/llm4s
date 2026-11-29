package org.llm4s.imagegeneration

import org.llm4s.imagegeneration.ImageFixtures._
import org.llm4s.media.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ImageBytesSpec extends AnyFlatSpec with Matchers {

  "ImageBytes.sniff" should "read the format and size of PNG, JPEG, WebP and GIF headers" in {
    ImageBytes.sniff(png(1024, 1536)) shouldBe ImageBytes.Sniffed(Some(MediaType.Png), Some((1024, 1536)))
    ImageBytes.sniff(jpeg(1792, 1024)) shouldBe ImageBytes.Sniffed(Some(MediaType.Jpeg), Some((1792, 1024)))
    ImageBytes.sniff(webpVp8x(1536, 1024)) shouldBe ImageBytes.Sniffed(Some(MediaType.WebP), Some((1536, 1024)))
    ImageBytes.sniff(webpVp8(640, 480)) shouldBe ImageBytes.Sniffed(Some(MediaType.WebP), Some((640, 480)))
    ImageBytes.sniff(webpVp8l(1000, 3000)) shouldBe ImageBytes.Sniffed(Some(MediaType.WebP), Some((1000, 3000)))
    ImageBytes.sniff(gif(32, 16)) shouldBe ImageBytes.Sniffed(Some(MediaType.Gif), Some((32, 16)))
  }

  it should "say nothing about bytes it does not recognise, or a header cut short" in {
    ImageBytes.sniff(Array.emptyByteArray) shouldBe ImageBytes.Unknown
    ImageBytes.sniff("not an image".getBytes) shouldBe ImageBytes.Unknown
    ImageBytes.sniff(png(10, 10).take(20)) shouldBe ImageBytes.Unknown
    ImageBytes.sniff(jpeg(10, 10).take(12)) shouldBe ImageBytes.Sniffed(Some(MediaType.Jpeg), None)
  }

  it should "name a standard size by its ImageSize and any other as Custom" in {
    ImageBytes.sniff(png(1024, 1024)).size shouldBe Some(ImageSize.Square1024)
    ImageBytes.sniff(png(1536, 1024)).size shouldBe Some(ImageSize.Landscape1536x1024)
    ImageBytes.sniff(png(1216, 832)).size shouldBe Some(ImageSize.Custom(1216, 832))
  }

  "ImageBytes.sniffBase64" should "read base64 data, and give Unknown for data that is not base64" in {
    ImageBytes.sniffBase64(base64(jpeg(800, 600))).dimensions shouldBe Some((800, 600))
    ImageBytes.sniffBase64("img1") shouldBe ImageBytes.Unknown
    ImageBytes.sniffBase64("%%%%") shouldBe ImageBytes.Unknown
    ImageBytes.sniffBase64("") shouldBe ImageBytes.Unknown
  }

  "ImageBytes.parseSize" should "read OpenAI's size field" in {
    ImageBytes.parseSize("1024x1024") shouldBe Some(ImageSize.Square1024)
    ImageBytes.parseSize("1792x1024") shouldBe Some(ImageSize.Custom(1792, 1024))
    ImageBytes.parseSize("auto") shouldBe Some(ImageSize.Auto)
    ImageBytes.parseSize("wide") shouldBe None
    ImageBytes.parseSize("0x10") shouldBe None
  }
}
