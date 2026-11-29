package org.llm4s.imageprocessing

import org.llm4s.error.{ ContentFilteredError, InvalidInputError, ProcessingError, ServiceError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.image.BufferedImage
import java.nio.file.{ Files, Path }
import java.time.Instant
import javax.imageio.ImageIO
import scala.collection.mutable.ListBuffer

/** The vision adapter over an `LLMClient` (#3155). */
class LLMVisionClientSpec extends AnyFlatSpec with Matchers {

  /** Answers every call with `reply`, recording the conversations and options it was given. */
  private class Recording(reply: Result[Completion]) extends LLMClient {
    val calls = ListBuffer.empty[(Conversation, CompletionOptions)]
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls += ((conversation, options))
      reply
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int             = 100000
    override def reserveCompletion: Int         = 1000
    override def providerId: Option[ProviderId] = Some(ProviderId("fixture"))
  }

  private def completion(text: String, finish: FinishReason = FinishReason.Stop): Result[Completion] =
    Right(
      Completion(
        id = "c-1",
        created = Instant.EPOCH,
        model = ModelName("vision-model"),
        message = AssistantMessage(text),
        usage = Some(TokenUsage(promptTokens = 900, completionTokens = 40, totalTokens = 940)),
        finishReason = finish
      )
    )

  private def withImage[A](format: String, suffix: String, imageType: Int = BufferedImage.TYPE_INT_RGB)(
    f: Path => A
  ): A = {
    val path = Files.createTempFile("llm-vision", suffix)
    try {
      ImageIO.write(new BufferedImage(16, 8, imageType), format, path.toFile) shouldBe true
      f(path)
    } finally Files.deleteIfExists(path)
  }

  private def sentImage(llm: Recording): ContentPart.Image =
    llm.calls.head._1.messages.head.asInstanceOf[UserMessage].parts.collectFirst { case i: ContentPart.Image => i }.get

  "ImageProcessing.visionClient" should "send the prompt and the image as content parts, and return the usage" in
    withImage("png", ".png") { path =>
      val llm    = new Recording(completion("A person and a dog."))
      val client = ImageProcessing.visionClient(llm, CompletionOptions().withMaxTokens(2048))
      val result = client.analyzeImage(path.toString, Some("What is this?")).toOption.get

      result.description shouldBe "A person and a dog."
      result.tags.toSet shouldBe Set("person", "dog")
      result.objects.map(_.label).toSet shouldBe Set("person", "dog")
      result.confidence shouldBe None
      result.usage.map(_.totalTokens) shouldBe Some(940)
      result.metadata.originalPath shouldBe Some(path.toString)

      val (conversation, options) = llm.calls.head
      options.maxTokens shouldBe Some(2048)
      val parts = conversation.messages.head.asInstanceOf[UserMessage].parts
      parts.head shouldBe ContentPart.Text("What is this?")
      val image = sentImage(llm)
      image.mediaType shouldBe MediaType.Png
      image.source.asInstanceOf[MediaSource.Inline].bytes.toSeq shouldBe Files.readAllBytes(path).toSeq
    }

  it should "read the media type from the bytes, not the name (#3149)" in
    withImage("jpg", ".png") { path =>
      val llm = new Recording(completion("ok"))
      ImageProcessing.visionClient(llm).analyzeImage(path.toString).isRight shouldBe true
      sentImage(llm).mediaType shouldBe MediaType.Jpeg
    }

  it should "convert BMP and TIFF, which vendors refuse, to PNG (#3149)" in
    Seq("bmp" -> ".bmp", "tiff" -> ".tif").foreach { case (format, suffix) =>
      withImage(format, suffix) { path =>
        val llm = new Recording(completion("ok"))
        ImageProcessing.visionClient(llm).analyzeImage(path.toString).isRight shouldBe true
        val image = sentImage(llm)
        image.mediaType shouldBe MediaType.Png
        val bytes = Array.from(image.source.asInstanceOf[MediaSource.Inline].bytes)
        ImageSniffer.detect(bytes) shouldBe Some(MediaType.Png)
      }
    }

  it should "return the reply itself from extractText (#3148)" in
    withImage("png", ".png") { path =>
      val reply  = "OPEN LATE\nFri-Sat until 2am"
      val result = ImageProcessing.visionClient(new Recording(completion(reply))).extractText(path.toString)
      result.map(_.text) shouldBe Right(Some(reply))
      result.map(_.description) shouldBe Right(reply)
    }

  it should "fail on a reply cut at the output limit, not report it as complete (#3147)" in
    withImage("png", ".png") { path =>
      val llm    = new Recording(completion("cut", FinishReason.Length))
      val result = ImageProcessing.visionClient(llm).analyzeImage(path.toString)
      result.left.toOption.get shouldBe a[ProcessingError]
      result.left.toOption.get.message should include("maxTokens")
    }

  it should "fail on a reply with no text, and pass a filter's error through" in
    withImage("png", ".png") { path =>
      ImageProcessing
        .visionClient(new Recording(completion(" ")))
        .analyzeImage(path.toString)
        .left
        .toOption
        .get shouldBe
        a[ServiceError]
      val filtered = ContentFilteredError.reply(ProviderId("fixture"), "SAFETY")
      ImageProcessing.visionClient(new Recording(Left(filtered))).analyzeImage(path.toString) shouldBe Left(filtered)
    }

  it should "refuse a file that is not an image, without a call" in {
    val path = Files.createTempFile("llm-vision", ".png")
    try {
      Files.write(path, "not an image".getBytes("UTF-8"))
      val llm = new Recording(completion("ok"))
      ImageProcessing.visionClient(llm).analyzeImage(path.toString).left.toOption.get shouldBe a[InvalidInputError]
      llm.calls shouldBe empty
    } finally Files.deleteIfExists(path)
  }

  it should "run the local operations without a call" in
    withImage("png", ".png") { path =>
      val llm    = new Recording(completion("ok"))
      val client = ImageProcessing.visionClient(llm)
      client.resizeImage(path.toString, 8, 4).map(i => (i.width, i.height)) shouldBe Right((8, 4))
      client.convertFormat(path.toString, MediaType.Jpeg).map(_.format) shouldBe Right(MediaType.Jpeg)
      client.preprocessImage(path.toString, List(ImageOperation.Grayscale)).isRight shouldBe true
      llm.calls shouldBe empty
    }
}
