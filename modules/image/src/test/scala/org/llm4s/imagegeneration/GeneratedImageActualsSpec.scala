package org.llm4s.imagegeneration

import org.llm4s.error.LLMError
import org.llm4s.http.HttpResponse
import org.llm4s.imagegeneration.ImageFixtures._
import org.llm4s.imagegeneration.provider.{ OpenAIImageClient, StableDiffusionClient }
import org.llm4s.media.MediaType
import org.llm4s.metrics.MetricsCollector
import org.llm4s.security.Secret
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.ExecutionContext.Implicits.global

/** A generated image reports what the provider produced, and cost tracking prices that (#3151). */
class GeneratedImageActualsSpec extends AnyFlatSpec with Matchers with EitherValues with ScalaFutures {

  private def openAI(body: String, model: String = OpenAIConfig.DefaultModel) = {
    val http = new RecordingHttpClient(HttpResponse(200, body))
    (new OpenAIImageClient(OpenAIConfig(apiKey = Secret("k"), model = model), http), http)
  }

  "OpenAIImageClient" should "report the size, format and quality OpenAI produced, and no seed" in {
    val body =
      s"""{"created":1,"size":"1024x1024","quality":"medium","output_format":"png",
         |"data":[{"b64_json":"${base64(png(1024, 1024))}"}]}""".stripMargin
    val (client, http) = openAI(body)

    val image =
      client.generateImage("a fox", ImageGenerationOptions(seed = Some(42L), format = MediaType.Jpeg)).value

    http.lastJson("size").str shouldBe "1024x1024"
    image.size shouldBe ImageSize.Square1024
    image.format shouldBe MediaType.Png
    image.quality shouldBe Some("medium")
    image.seed shouldBe None
  }

  it should "fall back to the response's size, then to the size sent, when the bytes do not say" in {
    openAI("""{"created":1,"size":"1536x1024","data":[{"b64_json":"aW1n"}]}""")._1
      .generateImage("a fox", ImageGenerationOptions(size = ImageSize.Landscape768x512))
      .value
      .size shouldBe ImageSize.Landscape1536x1024

    openAI("""{"created":1,"data":[{"b64_json":"aW1n"}]}""")._1
      .generateImage("a fox")
      .value
      .size shouldBe ImageSize.Square1024
  }

  it should "split the response's usage over its images" in {
    val body =
      s"""{"created":1,"data":[{"b64_json":"aW1n"},{"b64_json":"aW1n"}],
         |"usage":{"input_tokens":21,"output_tokens":3001,"total_tokens":3022,
         |"input_tokens_details":{"text_tokens":21,"image_tokens":0}}}""".stripMargin
    val images = openAI(body)._1.generateImages("a fox", 2).value

    images.flatMap(_.usage) shouldBe Seq(ImageTokenUsage(11, 0, 1501, 0), ImageTokenUsage(10, 0, 1500, 0))
  }

  "StableDiffusionClient" should "report the seeds A1111 used, from its info" in {
    val body =
      s"""{"images":["${base64(png(512, 768))}","${base64(png(512, 768))}"],
         |"info":"{\\"seed\\":900,\\"all_seeds\\":[900,901]}"}""".stripMargin
    val images = new StableDiffusionClient(StableDiffusionConfig(), new RecordingHttpClient(HttpResponse(200, body)))
      .generateImages("a fox", 2)
      .value

    images.map(_.seed) shouldBe Seq(Some(900L), Some(901L))
    images.map(_.size).distinct shouldBe Seq(ImageSize.Portrait512x768)
  }

  it should "report None for a random seed it cannot read" in {
    val body = s"""{"images":["${base64(png(512, 512))}"]}"""
    new StableDiffusionClient(StableDiffusionConfig(), new RecordingHttpClient(HttpResponse(200, body)))
      .generateImage("a fox")
      .value
      .seed shouldBe None
  }

  // ---- pricing

  "ImagePricingRegistry.tokenCost" should "price the current GPT Image models, snapshots included, by token" in {
    val usage =
      ImageTokenUsage(inputTextTokens = 1000, inputImageTokens = 0, outputImageTokens = 1000, outputTextTokens = 0)
    ImagePricingRegistry.tokenCost("gpt-image-2.6-sunburst", usage).get shouldBe ((1000 * 5.0 + 1000 * 30.0) / 1e6)
    ImagePricingRegistry.tokenCost("gpt-image-2-2026-04-21", usage) shouldBe
      ImagePricingRegistry.tokenCost("gpt-image-2", usage)
    ImagePricingRegistry.tokenCost("dall-e-3", usage) shouldBe None
    ImagePricingRegistry.tokenCost("gpt-image-2", usage.copy(outputTextTokens = 5)) shouldBe None
  }

  "ImagePricingRegistry.imageCost" should "price by the quality and size an image reports, and Stability's SDXL at any size" in {
    val image = GeneratedImage(data = "", format = MediaType.Png, size = ImageSize.Square1024, prompt = "p")
    ImagePricingRegistry.imageCost("gpt-image-1.5", image.copy(quality = Some("medium")), None) shouldBe Some(0.034)
    ImagePricingRegistry.imageCost("dall-e-3", image, None) shouldBe Some(0.040)
    ImagePricingRegistry.imageCost(
      "stable-diffusion-xl-1024-v1-0",
      image.copy(size = ImageSize.Custom(1216, 832)),
      None
    ) shouldBe
      Some(0.002)
  }

  final private class Recorder extends Tracing {
    val events: mutable.Buffer[TraceEvent]                   = mutable.Buffer.empty
    override def traceEvent(event: TraceEvent): Result[Unit] = { events += event; Right(()) }
  }

  "InstrumentedImageGenerationClient" should "price the default OpenAI model from the usage it reports" in {
    val body =
      """{"created":1,"quality":"medium","size":"1024x1024","data":[{"b64_json":"aW1n"}],
        |"usage":{"input_tokens":1000,"output_tokens":1000,"input_tokens_details":{"text_tokens":1000,"image_tokens":0}}}""".stripMargin
    val config  = OpenAIConfig(apiKey = Secret("k"))
    val tracing = new Recorder
    val client = new InstrumentedImageGenerationClient(
      new OpenAIImageClient(config, new RecordingHttpClient(HttpResponse(200, body))),
      config,
      MetricsCollector.noop,
      tracing
    )

    client.generateImage("a fox", ImageGenerationOptions()).value

    val event = tracing.events.collectFirst { case e: TraceEvent.ImageGenerationCompleted => e }.get
    event.costUsd.get shouldBe (1000 * 5.0 + 1000 * 30.0) / 1e6 +- 1e-12
    event.size shouldBe "1024x1024"
    event.quality shouldBe "medium"
  }

  it should "record an async call whose Future fails, and pass the failure on" in {
    val failing = new ImageGenerationClient {
      def generateImage(prompt: String, options: ImageGenerationOptions): Either[LLMError, GeneratedImage] = ???
      def generateImages(
        prompt: String,
        count: Int,
        options: ImageGenerationOptions
      ): Either[LLMError, Seq[GeneratedImage]] = ???
      override def generateImageAsync(prompt: String, options: ImageGenerationOptions)(implicit
        ec: ExecutionContext
      ): Future[Either[LLMError, GeneratedImage]] = Future.failed(new IllegalStateException("boom"))
    }
    val tracing = new Recorder
    val client =
      new InstrumentedImageGenerationClient(failing, OpenAIConfig(apiKey = Secret("k")), MetricsCollector.noop, tracing)

    client.generateImageAsync("a fox", ImageGenerationOptions()).failed.futureValue.getMessage shouldBe "boom"

    val event = tracing.events.collectFirst { case e: TraceEvent.ImageGenerationCompleted => e }.get
    event.success shouldBe false
    event.errorMessage shouldBe Some("boom")
  }
}
