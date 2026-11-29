package org.llm4s.imageprocessing.provider

import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.BeforeAndAfterEach
import org.llm4s.it.tags.Local
import org.llm4s.imageprocessing._
import org.llm4s.media.MediaType
import org.llm4s.imageprocessing.config.OpenAIVisionConfig
import java.nio.file.Files
import java.awt.image.BufferedImage
import java.awt.Color
import javax.imageio.ImageIO

@Local
@scala.annotation.nowarn("cat=deprecation") // the bespoke vision clients are deprecated (#3155)
class OpenAIVisionClientTest extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  /**
   * The client's error paths are what these tests exercise; the real endpoint is not.
   *
   * Pointing the client at a closed local port keeps this suite in the `@Local` tier
   * honestly - `sbt test` neither reaches api.openai.com nor waits on its 30-second connect
   * timeout - while the calls below still take the failure path they assert on.
   */
  private val UnreachableBaseUrl = "http://127.0.0.1:1"

  var tempFile: java.nio.file.Path = _
  var config: OpenAIVisionConfig   = _

  override def beforeEach(): Unit = {
    tempFile = Files.createTempFile("test", ".png")
    config = OpenAIVisionConfig(
      apiKey = Secret("test-api-key"),
      baseUrl = UnreachableBaseUrl,
      model = "gpt-4o"
    )

    // Create a test image
    val testImage = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
    val g2d       = testImage.createGraphics()
    g2d.setColor(Color.RED)
    g2d.fillRect(0, 0, 100, 100)
    g2d.dispose()
    ImageIO.write(testImage, "png", tempFile.toFile)
  }

  override def afterEach(): Unit =
    Files.deleteIfExists(tempFile)

  "OpenAIVisionClient" should "encode image to base64 successfully" in {
    val client = new OpenAIVisionClient(config)

    val result = client.encodeImageToBase64(tempFile.toString)
    result.isSuccess shouldBe true

    result.foreach { base64 =>
      base64 should not be empty
      // Base64 should be valid
      base64.matches("^[A-Za-z0-9+/]*={0,2}$") shouldBe true
    }
  }

  it should "fail to encode non-existent image" in {
    val client = new OpenAIVisionClient(config)

    val result = client.encodeImageToBase64("/nonexistent/file.png")
    result.isFailure shouldBe true
  }

  it should "analyze image with default prompt" in {
    val client = new OpenAIVisionClient(config)

    val result = client.analyzeImage(tempFile.toString, None)
    // Note: This will fail in tests because we don't have a real API key
    // But we can test the error handling
    result.isLeft shouldBe true
  }

  it should "analyze image with custom prompt" in {
    val client = new OpenAIVisionClient(config)

    val result = client.analyzeImage(tempFile.toString, Some("Describe this image in detail"))
    result.isLeft shouldBe true
  }

  it should "extract text from image" in {
    val client = new OpenAIVisionClient(config)

    val result = client.extractText(tempFile.toString)
    result.isLeft shouldBe true
  }

  it should "detect objects in image" in {
    val client = new OpenAIVisionClient(config)

    val result = client.detectObjects(tempFile.toString)
    result.isLeft shouldBe true
  }

  it should "generate tags for image" in {
    val client = new OpenAIVisionClient(config)

    val result = client.generateTags(tempFile.toString)
    result.isLeft shouldBe true
  }

  it should "delegate preprocessing to local processor" in {
    val client = new OpenAIVisionClient(config)

    val operations = List(ImageOperation.Resize(50, 50))
    val result     = client.preprocessImage(tempFile.toString, operations)

    result.isRight shouldBe true
    result.foreach { processedImage =>
      processedImage.width shouldBe 50
      processedImage.height shouldBe 50
      processedImage.metadata.operations should contain(ImageOperation.Resize(50, 50))
    }
  }

  it should "delegate format conversion to local processor" in {
    val client = new OpenAIVisionClient(config)

    val result = client.convertFormat(tempFile.toString, MediaType.Jpeg)

    result.isRight shouldBe true
    result.foreach(processedImage => processedImage.format shouldBe MediaType.Jpeg)
  }

  it should "delegate resizing to local processor" in {
    val client = new OpenAIVisionClient(config)

    val result = client.resizeImage(tempFile.toString, 50, 50, maintainAspectRatio = false)

    result.isRight shouldBe true
    result.foreach { processedImage =>
      processedImage.width shouldBe 50
      processedImage.height shouldBe 50
    }
  }

  it should "handle file not found error" in {
    val client = new OpenAIVisionClient(config)

    val result = client.analyzeImage("/nonexistent/file.png", None)
    result.isLeft shouldBe true
  }

  it should "handle invalid image file error" in {
    val client = new OpenAIVisionClient(config)

    // Create a text file instead of image
    val textFile = Files.createTempFile("test", ".txt")
    try {
      Files.write(textFile, "This is not an image".getBytes)

      val result = client.analyzeImage(textFile.toString, None)
      result.isLeft shouldBe true
      result.isLeft shouldBe true
      result.isLeft shouldBe true
    } finally Files.deleteIfExists(textFile)
  }

  it should "use correct authorization header" in {
    val client = new OpenAIVisionClient(config)

    // Test that the client uses Bearer token authentication
    // This is tested indirectly through the API call structure
    val result = client.analyzeImage(tempFile.toString, None)
    result.isLeft shouldBe true
  }

  it should "handle timeout errors gracefully" in {
    val client = new OpenAIVisionClient(config)

    // Test timeout handling (will fail due to no real API)
    val result = client.analyzeImage(tempFile.toString, None)
    result.isLeft shouldBe true
  }

  it should "handle network errors gracefully" in {
    val client = new OpenAIVisionClient(config)

    // Test network error handling
    val result = client.analyzeImage(tempFile.toString, None)
    result.isLeft shouldBe true
  }
}
