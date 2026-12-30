package org.llm4s.imagegeneration.clients

import org.llm4s.security.Secret
import org.llm4s.imagegeneration._
import org.llm4s.imagegeneration.provider._
import org.llm4s.http.{ HttpRawResponse, HttpResponse }
import org.scalamock.scalatest.MockFactory
import org.scalatest.EitherValues
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.time.{ Seconds, Span }
import scala.util.Success
import scala.concurrent.duration.*
import java.io.File
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import scala.concurrent.ExecutionContext.Implicits.global

class ImageGenerationClientsTest
    extends AnyFunSuite
    with Matchers
    with MockFactory
    with EitherValues
    with ScalaFutures {

  // The 150ms default is too tight for a loaded CI runner (it failed on Windows)
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(5, Seconds))

  // Common test data
  val prompt            = "a beautiful sunset"
  val mockResponseBytes = """{"data":[{"b64_json":"base64data","url":null}],"created":1234567890}""".getBytes

  // Response helpers
  def createResponse(statusCode: Int, body: String): HttpResponse =
    HttpResponse(statusCode = statusCode, body = body)

  // What each client makes of a 429 with these `Retry-After` headers: the server's delay, or none
  private val retryAfterCases: Seq[(Map[String, Seq[String]], Option[FiniteDuration])] = Seq(
    Map("retry-after" -> Seq("30"))   -> Some(30.seconds),
    Map("Retry-After" -> Seq("30"))   -> Some(30.seconds),
    Map("retry-after" -> Seq("soon")) -> None,
    Map.empty                         -> None
  )

  private def shouldCarryRetryAfter(
    client: HttpClient => ImageGenerationClient,
    http: Map[String, Seq[String]] => HttpClient
  ) =
    retryAfterCases.foreach { case (headers, expected) =>
      withClue(s"$headers: ") {
        val error = client(http(headers)).generateImage(prompt).left.value
        error shouldBe a[ImageRateLimitError]
        error.retryAfter shouldBe expected
        error.isRetryable shouldBe true
      }
    }

  private def rateLimitedPost(headers: Map[String, Seq[String]]): HttpClient = {
    val http = stub[HttpClient]
    (http.post _).when(*, *, *, *).returns(Success(createResponse(429, "Rate limit").withHeaders(headers)))
    http
  }

  private def rateLimitedPostRaw(headers: Map[String, Seq[String]]): HttpClient = {
    val http = stub[HttpClient]
    (http.postRaw _)
      .when(*, *, *, *)
      .returns(Success(HttpRawResponse(429, "Rate limit".getBytes).withHeaders(headers)))
    http
  }

  val mockSuccessResponse = createResponse(200, """{"data":[{"b64_json":"base64data"}],"created":1234567890}""")
  val mockErrorResponse   = createResponse(400, """{"error":{"message":"Invalid request"}}""")

  // ==========================================
  // OpenAI Client Tests
  // ==========================================

  test("OpenAIImageClient should generate single image") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val responseBody = """{
      "created": 1234567890,
      "data": [{"b64_json": "base64data"}]
    }"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImage(prompt)
    result.isRight shouldBe true
    result.value.data shouldBe "base64data"
  }

  test("OpenAIImageClient should generate multiple images") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val responseBody = """{
      "created": 1234567890,
      "data": [
        {"b64_json": "img1"},
        {"b64_json": "img2"}
      ]
    }"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImages(prompt, 2)
    result.isRight shouldBe true
    result.value.length shouldBe 2
    result.value(0).data shouldBe "img1"
    result.value(1).data shouldBe "img2"
  }

  test("OpenAIImageClient should parse a legacy model's URL response format") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"), model = "dall-e-3")
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val responseBody = """{
      "created": 1234567890,
      "data": [{"url": "http://image.url"}]
    }"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val options = ImageGenerationOptions(responseFormat = Some("url"))
    val result  = client.generateImage(prompt, options)

    result.isRight shouldBe true
    result.value.url shouldBe Some("http://image.url")
    result.value.data shouldBe empty
  }

  test("OpenAIImageClient should handle API errors") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(mockErrorResponse))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("OpenAIImageClient should handle 401 Unauthorized") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(401, "Unauthorized")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageAuthenticationError]
  }

  test("OpenAIImageClient should handle 429 Rate Limit") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(429, "Rate limit")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageRateLimitError]
  }

  test("OpenAIImageClient should carry a 429's Retry-After, and none when it is missing or invalid") {
    shouldCarryRetryAfter(new OpenAIImageClient(OpenAIConfig(apiKey = Secret("test-key")), _), rateLimitedPost)
  }

  test("OpenAIImageClient should validate prompt") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val result = client.generateImage("")
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("OpenAIImageClient should validate count") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val result = client.generateImages(prompt, 11) // Max is 10
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("OpenAIImageClient health check should return healthy") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val mapping = """{"inferenceProviderMapping":{"hf-inference":{"status":"live","task":"text-to-image"}}}"""
    (mockHttpClient.get _).when(*, *, *).returns(Success(createResponse(200, mapping)))

    val result = client.health()
    result.isRight shouldBe true
    result.value.status shouldBe HealthStatus.Healthy
  }

  test("OpenAIImageClient should support editImage") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val responseBody = """{
      "created": 1234567890,
      "data": [{"b64_json": "edited_image_base64"}]
    }"""
    (mockHttpClient.postMultipart _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val tempFile = createTempPngFile("test")
    try {
      val result = client.editImage(tempFile.toPath, "edit prompt")
      result.isRight shouldBe true
      result.value.head.data shouldBe "edited_image_base64"
    } finally tempFile.delete()
  }

  test("OpenAIImageClient should handle malformed JSON response") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, "{invalid-json")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageUnknownError]
  }

  test("OpenAIImageClient should handle empty response body") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, "")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageUnknownError]
  }

  test("OpenAIImageClient should support async methods") {
    val mockHttpClient = stub[HttpClient]
    val config         = OpenAIConfig(apiKey = Secret("test-key"))
    val client         = new OpenAIImageClient(config, mockHttpClient)

    val responseBody = """{"created": 1234567890, "data": [{"b64_json": "img1"}]}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    whenReady(client.generateImageAsync(prompt)) { result =>
      result.isRight shouldBe true
      result.value.data shouldBe "img1"
    }

    whenReady(client.generateImagesAsync(prompt, 1)) { result =>
      result.isRight shouldBe true
      result.value.length shouldBe 1
    }

    val tempFile = createTempPngFile("test")
    try {
      val editResponseBody = """{"created": 1234567890, "data": [{"b64_json": "edited"}]}"""
      (mockHttpClient.postMultipart _).when(*, *, *, *).returns(Success(createResponse(200, editResponseBody)))
      whenReady(client.editImageAsync(tempFile.toPath, "edit")) { result =>
        result.isRight shouldBe true
        result.value.head.data shouldBe "edited"
      }
    } finally tempFile.delete()
  }

  // ==========================================
  // HuggingFace Client Tests
  // ==========================================

  test("HuggingFaceClient should generate single image") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    val fakeBytes = Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte, 0xe0.toByte)
    (mockHttpClient.postRaw _).when(*, *, *, *).returns(Success(HttpRawResponse(200, fakeBytes)))

    val result = client.generateImage(prompt)
    result.isRight shouldBe true
    result.value.data should not be empty
  }

  test("HuggingFaceClient should generate multiple images (looping)") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    val fakeBytes = Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte, 0xe0.toByte)
    (mockHttpClient.postRaw _).when(*, *, *, *).returns(Success(HttpRawResponse(200, fakeBytes)))

    val result = client.generateImages(prompt, 2)
    result.isRight shouldBe true
    result.value.length shouldBe 2
  }

  test("HuggingFaceClient should map API error") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    (mockHttpClient.postRaw _)
      .when(*, *, *, *)
      .returns(Success(HttpRawResponse(400, "Invalid request".getBytes)))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
  }

  test("HuggingFaceClient should handle 401 Unauthorized") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    (mockHttpClient.postRaw _)
      .when(*, *, *, *)
      .returns(Success(HttpRawResponse(401, "Unauthorized".getBytes)))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageAuthenticationError]
  }

  test("HuggingFaceClient should handle 429 Rate Limit") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    (mockHttpClient.postRaw _)
      .when(*, *, *, *)
      .returns(Success(HttpRawResponse(429, "Rate limit".getBytes)))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageRateLimitError]
  }

  test("HuggingFaceClient should carry a 429's Retry-After, and none when it is missing or invalid") {
    shouldCarryRetryAfter(new HuggingFaceClient(HuggingFaceConfig(apiKey = Secret("test-key")), _), rateLimitedPostRaw)
  }

  test("HuggingFaceClient health check should return healthy") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    val mapping = """{"inferenceProviderMapping":{"hf-inference":{"status":"live","task":"text-to-image"}}}"""
    (mockHttpClient.get _).when(*, *, *).returns(Success(createResponse(200, mapping)))

    val result = client.health()
    result.isRight shouldBe true
    result.value.status shouldBe HealthStatus.Healthy
  }

  test("HuggingFaceClient should support async methods") {
    val mockHttpClient = stub[HttpClient]
    val config         = HuggingFaceConfig(apiKey = Secret("test-key"))
    val client         = new HuggingFaceClient(config, mockHttpClient)

    val fakeBytes = Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte, 0xe0.toByte)
    (mockHttpClient.postRaw _).when(*, *, *, *).returns(Success(HttpRawResponse(200, fakeBytes)))

    whenReady(client.generateImageAsync(prompt)) { result =>
      result.isRight shouldBe true
      result.value.data should not be empty
    }

    whenReady(client.generateImagesAsync(prompt, 1)) { result =>
      result.isRight shouldBe true
      result.value.length shouldBe 1
    }

    val tempFile = File.createTempFile("test", ".png")
    try
      whenReady(client.editImageAsync(tempFile.toPath, "edit")) { result =>
        result.isLeft shouldBe true
        result.left.value shouldBe a[UnsupportedOperation]
      }
    finally tempFile.delete()
  }

  // ==========================================
  // Stable Diffusion Client Tests
  // ==========================================

  test("StableDiffusionClient should generate single image") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    val responseBody = """{"images": ["base64data"], "parameters": {}, "info": ""}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImage(prompt)
    result.isRight shouldBe true
    result.value.data shouldBe "base64data"
  }

  test("StableDiffusionClient should generate multiple images") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    val responseBody = """{"images": ["img1", "img2"], "parameters": {}, "info": ""}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImages(prompt, 2)
    result.isRight shouldBe true
    result.value.length shouldBe 2
  }

  test("StableDiffusionClient should map API error") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(mockErrorResponse))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
  }

  test("StableDiffusionClient should handle 401 Unauthorized") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(401, "Unauthorized")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageAuthenticationError]
  }

  test("StableDiffusionClient should handle 429 Rate Limit") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(429, "Rate limit")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageRateLimitError]
  }

  test("StableDiffusionClient should carry a 429's Retry-After, and none when it is missing or invalid") {
    shouldCarryRetryAfter(
      new StableDiffusionClient(StableDiffusionConfig(baseUrl = "http://localhost:7860"), _),
      rateLimitedPost
    )
  }

  test("StableDiffusionClient should handle malformed JSON response") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, "{invalid")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageUnknownError]
  }

  test("StableDiffusionClient health check should return healthy") {
    val mockHttpClient = stub[HttpClient]
    val config         = StableDiffusionConfig(baseUrl = "http://localhost:7860")
    val client         = new StableDiffusionClient(config, mockHttpClient)

    val mapping = """{"inferenceProviderMapping":{"hf-inference":{"status":"live","task":"text-to-image"}}}"""
    (mockHttpClient.get _).when(*, *, *).returns(Success(createResponse(200, mapping)))

    val result = client.health()
    result.isRight shouldBe true
    result.value.status shouldBe HealthStatus.Healthy
  }

  // ==========================================
  // Stability AI Client Tests
  // ==========================================

  test("StabilityAIClient should generate single image") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val responseBody = """{
      "artifacts": [{"base64": "base64data", "seed": 12345}]
    }"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImage(prompt)
    result.isRight shouldBe true
    result.value.data shouldBe "base64data"
    result.value.seed shouldBe Some(12345L)
  }

  test("StabilityAIClient should generate multiple images") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val responseBody = """{
      "artifacts": [
        {"base64": "img1", "seed": 1},
        {"base64": "img2", "seed": 2}
      ]
    }"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val result = client.generateImages(prompt, 2)
    result.isRight shouldBe true
    result.value.length shouldBe 2
    result.value(0).data shouldBe "img1"
    result.value(1).data shouldBe "img2"
  }

  test("StabilityAIClient should handle API errors") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(mockErrorResponse))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("StabilityAIClient should handle 401 Unauthorized") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(401, "Unauthorized")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageAuthenticationError]
  }

  test("StabilityAIClient should handle 429 Rate Limit") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(429, "Rate limit")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageRateLimitError]
  }

  test("StabilityAIClient should carry a 429's Retry-After, and none when it is missing or invalid") {
    shouldCarryRetryAfter(new StabilityAIClient(StabilityAIConfig(apiKey = Secret("test-key")), _), rateLimitedPost)
  }

  test("StabilityAIClient should handle 402 Payment Required") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val errorBody = """{"message": "Insufficient credits"}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(402, errorBody)))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[InsufficientResourcesError]
  }

  test("StabilityAIClient should report any other error status as an ImageServiceError carrying that status") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(503, "unavailable")))

    val result = client.generateImage(prompt)
    result.left.value shouldBe ImageServiceError("API error (status 503): unavailable", 503)
    result.left.value shouldBe a[TransientImageServiceError]
  }

  test("StabilityAIClient should validate prompt") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val result = client.generateImage("")
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("StabilityAIClient should validate count") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val result = client.generateImages(prompt, 11) // Max is 10
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageValidationError]
  }

  test("StabilityAIClient health check should return healthy") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val mapping = """{"inferenceProviderMapping":{"hf-inference":{"status":"live","task":"text-to-image"}}}"""
    (mockHttpClient.get _).when(*, *, *).returns(Success(createResponse(200, mapping)))

    val result = client.health()
    result.isRight shouldBe true
    result.value.status shouldBe HealthStatus.Healthy
  }

  test("StabilityAIClient should handle malformed JSON response") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, "{invalid-json")))

    val result = client.generateImage(prompt)
    result.isLeft shouldBe true
    result.left.value shouldBe a[ImageUnknownError]
  }

  test("StabilityAIClient should support async methods") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val responseBody = """{"artifacts": [{"base64": "img1", "seed": 1}]}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    whenReady(client.generateImageAsync(prompt)) { result =>
      result.isRight shouldBe true
      result.value.data shouldBe "img1"
    }

    whenReady(client.generateImagesAsync(prompt, 1)) { result =>
      result.isRight shouldBe true
      result.value.length shouldBe 1
    }

    val tempFile = File.createTempFile("test", ".png")
    try {
      val image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
      ImageIO.write(image, "png", tempFile): Unit
      (mockHttpClient.postMultipart _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))
      whenReady(client.editImageAsync(tempFile.toPath, "edit")) { result =>
        result.isRight shouldBe true
        result.value.head.data shouldBe "img1"
      }
    } finally tempFile.delete()
  }

  test("StabilityAIClient should handle negative prompts") {
    val mockHttpClient = stub[HttpClient]
    val config         = StabilityAIConfig(apiKey = Secret("test-key"))
    val client         = new StabilityAIClient(config, mockHttpClient)

    val responseBody = """{"artifacts": [{"base64": "base64data"}]}"""
    (mockHttpClient.post _).when(*, *, *, *).returns(Success(createResponse(200, responseBody)))

    val options = ImageGenerationOptions(negativePrompt = Some("blurry, low quality"))
    val result  = client.generateImage(prompt, options)
    result.isRight shouldBe true
  }

  // ==========================================
  // HttpClient Tests
  // ==========================================

  test("HttpClient should return failure on exception") {
    val client = HttpClient.create()
    val result = client.post("http://0.0.0.0:0/invalid", Map.empty, "", 100.millis)
    result.isFailure shouldBe true
  }

  private def createTempPngFile(prefix: String): File = {
    val file  = File.createTempFile(prefix, ".png")
    val image = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB)
    ImageIO.write(image, "png", file)
    file
  }
}
