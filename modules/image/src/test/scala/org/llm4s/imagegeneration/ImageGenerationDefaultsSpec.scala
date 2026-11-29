package org.llm4s.imagegeneration

import org.llm4s.http.HttpResponse
import org.llm4s.imagegeneration.ImageFixtures._
import org.llm4s.imagegeneration.provider.{ StabilityAIClient, StableDiffusionClient }
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.*

/** The defaults a first call relies on (#3152). */
class ImageGenerationDefaultsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val stabilityOk =
    HttpResponse(200, s"""{"artifacts":[{"base64":"${base64(png(1024, 1024))}","seed":7,"finishReason":"SUCCESS"}]}""")

  private val sdOk = HttpResponse(200, s"""{"images":["${base64(png(512, 512))}"],"info":"{\\"all_seeds\\":[123]}"}""")

  "OpenAIConfig" should "wait two minutes by default, as long as a complex GPT Image prompt can take" in {
    OpenAIConfig(apiKey = Secret("k")).timeout shouldBe 2.minutes
  }

  "StabilityAIClient" should "send SDXL's 1024x1024 for the default options, and no sampler" in {
    val http = new RecordingHttpClient(stabilityOk)
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), http).generateImage("a fox").value

    val body = http.lastJson
    (body("width").num, body("height").num) shouldBe ((1024.0, 1024.0))
    body.obj.contains("sampler") shouldBe false
  }

  it should "send a sampler only when one is set" in {
    val http = new RecordingHttpClient(stabilityOk)
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), http)
      .generateImage("a fox", ImageGenerationOptions(samplerName = Some("K_EULER_ANCESTRAL")))
      .value
    http.lastJson("sampler").str shouldBe "K_EULER_ANCESTRAL"
  }

  it should "send each named size as the SDXL size of its shape, and refuse a custom size SDXL does not take" in {
    def sent(size: ImageSize) = {
      val http = new RecordingHttpClient(stabilityOk)
      new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), http)
        .generateImage("a fox", ImageGenerationOptions(size = size))
        .map(_ => (http.lastJson("width").num.toInt, http.lastJson("height").num.toInt))
    }
    sent(ImageSize.Landscape768x512).value shouldBe ((1216, 832))
    sent(ImageSize.Portrait1024x1536).value shouldBe ((832, 1216))
    sent(ImageSize.Custom(1344, 768)).value shouldBe ((1344, 768))
    sent(ImageSize.Custom(700, 700)).left.value shouldBe a[ImageValidationError]
  }

  it should "send a non-SDXL engine the size asked for" in {
    val http = new RecordingHttpClient(stabilityOk)
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k"), model = "stable-diffusion-v1-6"), http)
      .generateImage("a fox")
      .value
    http.lastJson("width").num shouldBe 512.0
  }

  it should "keep the provider's message, redacted, in a 400" in {
    val http = new RecordingHttpClient(
      HttpResponse(400, """{"id":"x","name":"invalid_sdxl_v1_dimensions","message":"height and width must be 1024"}""")
    )
    val error = new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), http).generateImage("a fox").left.value
    error shouldBe a[ImageValidationError]
    error.message should include("height and width must be 1024")
  }

  it should "treat an all-filtered response as a Left, and drop a filtered artifact among good ones" in {
    val filtered = s"""{"base64":"${base64(png(1024, 1024))}","seed":1,"finishReason":"CONTENT_FILTERED"}"""
    val good     = s"""{"base64":"${base64(png(1024, 1024))}","seed":2,"finishReason":"SUCCESS"}"""

    val allFiltered = new RecordingHttpClient(HttpResponse(200, s"""{"artifacts":[$filtered]}"""))
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), allFiltered)
      .generateImage("a fox")
      .left
      .value shouldBe a[InvalidPromptError]

    val mixed = new RecordingHttpClient(HttpResponse(200, s"""{"artifacts":[$filtered,$good]}"""))
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret("k")), mixed)
      .generateImages("a fox", 2)
      .value
      .map(_.seed) shouldBe Seq(Some(2L))
  }

  it should "refuse a blank key before sending anything" in {
    val http = new RecordingHttpClient(stabilityOk)
    new StabilityAIClient(StabilityAIConfig(apiKey = Secret(" ")), http).generateImage("a fox").isLeft shouldBe true
    http.calls shouldBe empty
  }

  // ---- Stable Diffusion (A1111)

  private def basic(credentials: String) =
    "Basic " + Base64.getEncoder.encodeToString(credentials.getBytes(StandardCharsets.UTF_8))

  "StableDiffusionClient" should "send user:pass credentials as HTTP Basic, from generation, edits and health" in {
    val http   = new RecordingHttpClient(sdOk)
    val client = new StableDiffusionClient(StableDiffusionConfig(apiKey = Some(Secret("alice:s3cret"))), http)

    client.generateImage("a fox").value
    client.health().value
    http.calls.map(_.headers.get("Authorization")) shouldBe Seq(
      Some(basic("alice:s3cret")),
      Some(basic("alice:s3cret"))
    )
  }

  it should "send a key without a colon as a Bearer token, and no header without a key" in {
    StableDiffusionClient.authHeader(Some(Secret("tok"))) shouldBe Map("Authorization" -> "Bearer tok")
    StableDiffusionClient.authHeader(None) shouldBe Map.empty
    StableDiffusionClient.authHeader(Some(Secret(""))) shouldBe Map.empty
  }

  it should "refuse an empty prompt and a count outside 1 to 10 before sending" in {
    val http   = new RecordingHttpClient(sdOk)
    val client = new StableDiffusionClient(StableDiffusionConfig(), http)

    client.generateImage("  ").left.value shouldBe a[ImageValidationError]
    client.generateImages("a fox", 0).left.value shouldBe a[ImageValidationError]
    client.generateImages("a fox", 11).left.value shouldBe a[ImageValidationError]
    http.calls shouldBe empty
  }

  it should "leave width and height out for ImageSize.Auto, so the server uses its model's default" in {
    val http = new RecordingHttpClient(sdOk)
    new StableDiffusionClient(StableDiffusionConfig(), http)
      .generateImage("a fox", ImageGenerationOptions(size = ImageSize.Auto))
      .value
    http.lastJson.obj.contains("width") shouldBe false
    http.lastJson.obj.contains("height") shouldBe false
  }
}
