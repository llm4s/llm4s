package org.llm4s.imagegeneration.provider

import org.llm4s.http.{ HttpRawResponse, HttpResponse, MultipartPart }
import org.llm4s.imagegeneration.{
  ImageAuthenticationError,
  ImageEditOptions,
  ImageRateLimitError,
  ImageSize,
  ImageValidationError,
  ProviderImageEditOptions,
  StabilityAIConfig
}
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.image.BufferedImage
import java.nio.file.{ Files, Path }
import javax.imageio.ImageIO
import scala.concurrent.duration.*
import scala.util.{ Failure, Success, Try, Using }

class StabilityAIClientEditTest extends AnyFlatSpec with Matchers {

  private val cannedArtifacts =
    """{"artifacts": [{"base64": "Zm9v", "seed": 42, "finishReason": "SUCCESS"}]}"""

  private def newClient(http: HttpClient, baseUrl: String = "https://api.stability.ai"): StabilityAIClient =
    new StabilityAIClient(
      StabilityAIConfig(apiKey = Secret("test-key"), baseUrl = baseUrl, model = "stable-diffusion-xl-1024-v1-0"),
      http
    )

  "editImage" should "post multipart form to image-to-image without a mask and parse artifacts" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http, baseUrl = "https://api.stability.ai/")

    withTempFiles("stability-source", "stability-mask") { (source, _) =>
      writePng(source, width = 64, height = 64)

      val result = client.editImage(
        imagePath = source,
        prompt = "add glowing stars",
        options = ImageEditOptions(
          n = 2,
          providerOptions = Some(ProviderImageEditOptions.StabilityAI(imageStrength = Some(0.35)))
        )
      )

      result.map(_.size) shouldBe Right(1)
      val image = result.toOption.get.head
      image.data shouldBe "Zm9v"
      image.seed shouldBe Some(42L)
      image.prompt shouldBe "add glowing stars"
      image.size shouldBe ImageSize.Custom(64, 64)

      http.callCount shouldBe 1
      http.lastUrl shouldBe "https://api.stability.ai/v1/generation/stable-diffusion-xl-1024-v1-0/image-to-image"
      http.lastHeaders.get("Authorization") shouldBe Some("Bearer test-key")
      http.lastHeaders.get("Accept") shouldBe Some("application/json")

      http.fileParts.map { case (name, filename) => name -> filename } shouldBe Seq(
        "init_image" -> source.getFileName.toString
      )
      http.textFields.get("text_prompts[0][text]") shouldBe Some("add glowing stars")
      http.textFields.get("init_image_mode") shouldBe Some("IMAGE_STRENGTH")
      http.textFields.get("image_strength") shouldBe Some("0.35")
      http.textFields.get("samples") shouldBe Some("2")
      http.textFields.get("cfg_scale") shouldBe Some("7.5")
      http.textFields.get("steps") shouldBe Some("20")
      http.textFields.contains("mask_source") shouldBe false
    }
  }

  it should "omit image_strength when unset on image-to-image" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-default", "stability-mask-unused") { (source, _) =>
      writePng(source, width = 64, height = 64)

      val result = client.editImage(imagePath = source, prompt = "warmer lighting")

      result.isRight shouldBe true
      http.callCount shouldBe 1
      http.textFields.get("init_image_mode") shouldBe Some("IMAGE_STRENGTH")
      http.textFields.contains("image_strength") shouldBe false
    }
  }

  it should "post multipart form to image-to-image/masking with MASK_IMAGE_WHITE when a mask is provided" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-mask", "stability-mask") { (source, mask) =>
      writePng(source, width = 64, height = 64)
      writePng(mask, width = 64, height = 64)

      val result = client.editImage(
        imagePath = source,
        prompt = "replace sky with aurora",
        maskPath = Some(mask),
        options = ImageEditOptions(n = 3)
      )

      result.map(_.size) shouldBe Right(1)
      http.callCount shouldBe 1
      http.lastUrl shouldBe "https://api.stability.ai/v1/generation/stable-diffusion-xl-1024-v1-0/image-to-image/masking"
      http.lastHeaders.get("Authorization") shouldBe Some("Bearer test-key")
      http.lastHeaders.get("Accept") shouldBe Some("application/json")

      http.fileParts.map { case (name, filename) => name -> filename } shouldBe Seq(
        "init_image" -> source.getFileName.toString,
        "mask_image" -> mask.getFileName.toString
      )
      http.textFields.get("mask_source") shouldBe Some("MASK_IMAGE_WHITE")
      http.textFields.get("text_prompts[0][text]") shouldBe Some("replace sky with aurora")
      http.textFields.get("samples") shouldBe Some("3")
      http.textFields.get("cfg_scale") shouldBe Some("7.5")
      http.textFields.get("steps") shouldBe Some("20")
      http.textFields.contains("init_image_mode") shouldBe false
      http.textFields.contains("image_strength") shouldBe false
    }
  }

  it should "map HTTP 400 and 401 errors the same way as generation" in {
    withTempFiles("stability-source-err", "stability-mask-err") { (source, _) =>
      writePng(source, width = 64, height = 64)

      val http400   = new RecordingEditHttpClient(HttpResponse(400, """{"message": "bad image"}"""))
      val result400 = newClient(http400).editImage(source, "edit")
      result400 should matchPattern { case Left(_: ImageValidationError) => }
      result400.left.toOption.get.message should include("bad image")

      val http401   = new RecordingEditHttpClient(HttpResponse(401, """{"message": "unauthorized"}"""))
      val result401 = newClient(http401).editImage(source, "edit")
      result401 should matchPattern { case Left(_: ImageAuthenticationError) => }
      result401.left.toOption.get.message should include("unauthorized")
    }
  }

  it should "preserve Retry-After delay on HTTP 429 rate-limit responses" in {
    withTempFiles("stability-source-429", "stability-mask-429") { (source, _) =>
      writePng(source, width = 64, height = 64)

      val response429 =
        HttpResponse(429, """{"message": "rate limited"}""").withHeaders(Map("Retry-After" -> Seq("12")))
      val http429   = new RecordingEditHttpClient(response429)
      val result429 = newClient(http429).editImage(source, "edit")

      result429 should matchPattern { case Left(_: ImageRateLimitError) => }
      val error = result429.left.toOption.get.asInstanceOf[ImageRateLimitError]
      error.retryAfter shouldBe Some(12.seconds)
    }
  }

  it should "fail before any HTTP request when requested output size differs from source image" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-resize", "stability-mask-resize") { (source, _) =>
      writePng(source, width = 512, height = 512)

      val result = client.editImage(
        source,
        "edit",
        options = ImageEditOptions(size = Some(ImageSize.Square1024))
      )

      result should matchPattern { case Left(_: ImageValidationError) => }
      http.callCount shouldBe 0
    }
  }

  it should "accept ImageSize.Auto and keep the source image size without sending width or height" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-auto", "stability-mask-auto") { (source, _) =>
      writePng(source, width = 512, height = 512)

      val result = client.editImage(
        source,
        "edit",
        options = ImageEditOptions(size = Some(ImageSize.Auto))
      )

      result.map(_.size) shouldBe Right(1)
      result.toOption.get.head.size shouldBe ImageSize.Square512
      http.callCount shouldBe 1
      http.textFields.contains("width") shouldBe false
      http.textFields.contains("height") shouldBe false
    }
  }

  it should "fail before any HTTP request when imageStrength is combined with a mask" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-masked-strength", "stability-mask-masked-strength") { (source, mask) =>
      writePng(source, width = 64, height = 64)
      writePng(mask, width = 64, height = 64)

      val result = client.editImage(
        source,
        "edit",
        maskPath = Some(mask),
        options = ImageEditOptions(
          providerOptions = Some(ProviderImageEditOptions.StabilityAI(imageStrength = Some(0.35)))
        )
      )

      result should matchPattern { case Left(_: ImageValidationError) => }
      http.callCount shouldBe 0
    }
  }

  it should "fail before any HTTP request when source image does not exist" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    val result = client.editImage(Path.of("does-not-exist.png"), "add clouds")

    result should matchPattern { case Left(_: ImageValidationError) => }
    http.callCount shouldBe 0
  }

  it should "fail before any HTTP request when mask dimensions do not match source image dimensions" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-mismatch", "stability-mask-mismatch") { (source, mask) =>
      writePng(source, width = 64, height = 64)
      writePng(mask, width = 32, height = 32)

      val result = client.editImage(source, "inpaint sky", maskPath = Some(mask))

      result should matchPattern { case Left(_: ImageValidationError) => }
      http.callCount shouldBe 0
    }
  }

  it should "fail before any HTTP request when imageStrength is out of range or NaN" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-strength", "stability-mask-strength") { (source, _) =>
      writePng(source, width = 64, height = 64)

      for (bad <- Seq(-0.1, 1.1, Double.NaN, Double.PositiveInfinity)) {
        val result = client.editImage(
          source,
          "edit",
          options = ImageEditOptions(
            providerOptions = Some(ProviderImageEditOptions.StabilityAI(imageStrength = Some(bad)))
          )
        )
        result shouldBe Left(ImageValidationError(s"imageStrength must be between 0.0 and 1.0, got: $bad"))
      }
      http.callCount shouldBe 0
    }
  }

  it should "accept boundary imageStrength values 0.0 and 1.0" in {
    withTempFiles("stability-source-bounds", "stability-mask-bounds") { (source, _) =>
      writePng(source, width = 64, height = 64)

      for (value <- Seq(0.0, 1.0)) {
        val http = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
        val result = newClient(http).editImage(
          source,
          "edit",
          options = ImageEditOptions(
            providerOptions = Some(ProviderImageEditOptions.StabilityAI(imageStrength = Some(value)))
          )
        )
        result.isRight shouldBe true
        http.textFields.get("image_strength") shouldBe Some(value.toString)
      }
    }
  }

  it should "fail before any HTTP request when provider options are for another provider" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    val result = client.editImage(
      Path.of("does-not-matter.png"),
      "add clouds",
      options = ImageEditOptions(
        providerOptions = Some(ProviderImageEditOptions.OpenAI(responseFormat = Some("b64_json")))
      )
    )

    result shouldBe Left(
      ImageValidationError("Unsupported provider-specific edit options for Stability AI image client")
    )
    http.callCount shouldBe 0
  }

  it should "fail before any HTTP request for an empty prompt or invalid sample count" in {
    val http   = new RecordingEditHttpClient(HttpResponse(200, cannedArtifacts))
    val client = newClient(http)

    withTempFiles("stability-source-args", "stability-mask-args") { (source, _) =>
      writePng(source, width = 64, height = 64)

      client.editImage(source, "   ") should matchPattern { case Left(_: ImageValidationError) => }
      client.editImage(source, "edit", options = ImageEditOptions(n = 0)) should matchPattern {
        case Left(_: ImageValidationError) =>
      }
      client.editImage(source, "edit", options = ImageEditOptions(n = 11)) should matchPattern {
        case Left(_: ImageValidationError) =>
      }
      http.callCount shouldBe 0
    }
  }

  private def writePng(path: Path, width: Int, height: Int): Unit = {
    val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    ImageIO.write(image, "png", path.toFile): Unit
  }

  private def withTempFiles[A](sourcePrefix: String, maskPrefix: String)(f: (Path, Path) => A): A =
    Using.Manager { use =>
      val source = use(TempFile(Files.createTempFile(sourcePrefix, ".png")))
      val mask   = use(TempFile(Files.createTempFile(maskPrefix, ".png")))
      f(source.path, mask.path)
    }.get

  private case class TempFile(path: Path) extends AutoCloseable {
    override def close(): Unit = Files.deleteIfExists(path)
  }

  private class RecordingEditHttpClient(response: HttpResponse) extends HttpClient {
    @volatile var callCount: Int                   = 0
    @volatile var lastUrl: String                  = ""
    @volatile var lastHeaders: Map[String, String] = Map.empty
    @volatile var lastParts: Seq[MultipartPart]    = Nil

    def textFields: Map[String, String] =
      lastParts.collect { case MultipartPart.TextField(name, value) => name -> value }.toMap

    def fileParts: Seq[(String, String)] =
      lastParts.collect { case MultipartPart.FilePart(name, _, filename, _) => name -> filename }

    override def post(
      url: String,
      headers: Map[String, String],
      data: String,
      timeout: FiniteDuration
    ): Try[HttpResponse] = Failure(new UnsupportedOperationException("unexpected post"))

    override def postBytes(
      url: String,
      headers: Map[String, String],
      data: Array[Byte],
      timeout: FiniteDuration
    ): Try[HttpResponse] = Failure(new UnsupportedOperationException("unexpected postBytes"))

    override def postMultipart(
      url: String,
      headers: Map[String, String],
      data: Seq[MultipartPart],
      timeout: FiniteDuration
    ): Try[HttpResponse] = {
      callCount += 1
      lastUrl = url
      lastHeaders = headers
      lastParts = data
      Success(response)
    }

    override def get(url: String, headers: Map[String, String], timeout: FiniteDuration): Try[HttpResponse] =
      Failure(new UnsupportedOperationException("unexpected get"))

    override def postRaw(
      url: String,
      headers: Map[String, String],
      data: String,
      timeout: FiniteDuration
    ): Try[HttpRawResponse] = Failure(new UnsupportedOperationException("unexpected postRaw"))
  }
}
