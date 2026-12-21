package org.llm4s.imagegeneration

import org.llm4s.imagegeneration.provider.{ ImageUrls, OpenAIImageClient, StabilityAIClient, StableDiffusionClient }
import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.image.BufferedImage
import java.nio.file.{ Files, Path }
import javax.imageio.ImageIO

/** A base URL that ends in `/` or `//` reaches the same endpoints as one that does not (#4086). */
class ImageClientsBaseUrlSpec extends AnyFlatSpec with Matchers {

  // A def, so each Secret is made inside KnownSecrets.isolated.
  private def apiKey = Secret("img-key-0123456789abcdef")

  /** The URL of every request that `call` makes through `http`. */
  private def urls(call: RecordingHttpClient => Any): Seq[String] = {
    val http = new RecordingHttpClient()
    call(http): Unit
    http.calls.map(_.url).toSeq
  }

  /** Asserts that `call` sends exactly one request, to `expected`, for `baseUrl`, `baseUrl/` and `baseUrl//`. */
  private def sameUrl(baseUrl: String, expected: String)(call: (String, RecordingHttpClient) => Any): Unit =
    Seq(baseUrl, s"$baseUrl/", s"$baseUrl//").foreach { base =>
      withClue(s"base URL $base: ")(urls(http => call(base, http)) shouldBe Seq(expected))
    }

  private def withPng[A](f: Path => A): A = {
    val png = Files.createTempFile("image-base-url", ".png")
    try {
      ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB), "png", png.toFile): Unit
      f(png)
    } finally Files.deleteIfExists(png): Unit
  }

  "ImageUrls.endpoint" should "remove every trailing slash of the base URL before it appends the path" in {
    ImageUrls.endpoint("http://host", "/a") shouldBe "http://host/a"
    ImageUrls.endpoint("http://host/", "/a") shouldBe "http://host/a"
    ImageUrls.endpoint("http://host///", "/a") shouldBe "http://host/a"
    ImageUrls.endpoint("http://host/prefix/", "/a") shouldBe "http://host/prefix/a"
  }

  "StableDiffusionClient" should "call the same txt2img, img2img and options URLs for a base URL ending in /" in {
    def client(base: String, http: RecordingHttpClient) =
      new StableDiffusionClient(StableDiffusionConfig(baseUrl = base), http)

    sameUrl("http://host:7860", "http://host:7860/sdapi/v1/txt2img")((b, h) => client(b, h).generateImage("a cat"))
    withPng { png =>
      sameUrl("http://host:7860", "http://host:7860/sdapi/v1/img2img")((b, h) =>
        client(b, h).editImage(png, "add clouds")
      )
    }
    sameUrl("http://host:7860", "http://host:7860/sdapi/v1/options")((b, h) => client(b, h).health())
  }

  "StabilityAIClient" should "call the same generation and health URLs for a base URL ending in /" in
    KnownSecrets.isolated {
      def client(base: String, http: RecordingHttpClient) =
        new StabilityAIClient(StabilityAIConfig(apiKey = apiKey, baseUrl = base), http)

      sameUrl(
        "https://api.stability.ai",
        "https://api.stability.ai/v1/generation/stable-diffusion-xl-1024-v1-0/text-to-image"
      )((b, h) => client(b, h).generateImage("a cat"))
      sameUrl("https://api.stability.ai", "https://api.stability.ai/v1/user/account")((b, h) => client(b, h).health())
    }

  "OpenAIImageClient" should "call the same generation, edit and health URLs for a base URL ending in /" in
    KnownSecrets.isolated {
      def client(base: String, http: RecordingHttpClient) =
        new OpenAIImageClient(OpenAIConfig(apiKey = apiKey, baseUrl = base), http)

      sameUrl("https://api.openai.com/v1", "https://api.openai.com/v1/images/generations")((b, h) =>
        client(b, h).generateImage("a cat")
      )
      withPng { png =>
        sameUrl("https://api.openai.com/v1", "https://api.openai.com/v1/images/edits")((b, h) =>
          client(b, h).editImage(png, "add clouds")
        )
      }
      sameUrl("https://api.openai.com/v1", "https://api.openai.com/v1/models")((b, h) => client(b, h).health())
      // The health check also strips a base URL that names the generations endpoint, with or without the slash.
      sameUrl("https://api.openai.com/v1/images/generations", "https://api.openai.com/v1/models")((b, h) =>
        client(b, h).health()
      )
    }
}
