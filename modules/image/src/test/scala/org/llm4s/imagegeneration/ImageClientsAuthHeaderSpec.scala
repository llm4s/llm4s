package org.llm4s.imagegeneration

import org.llm4s.http.{ HttpRawResponse, HttpResponse, MultipartPart }
import org.llm4s.imagegeneration.provider.*
import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Failure, Try }

/** The configured `Secret` key, not its masked `***`, is what each image-generation client sends. */
class ImageClientsAuthHeaderSpec extends AnyFlatSpec with Matchers {

  private val apiKeyValue = "img-key-0123456789abcdef"

  private object Recording extends HttpClient {
    val seen = new ConcurrentLinkedQueue[Map[String, String]]()
    private def record[A](headers: Map[String, String]): Try[A] = {
      seen.add(headers)
      Failure(new RuntimeException("stop"))
    }
    def post(url: String, headers: Map[String, String], data: String, timeout: FiniteDuration): Try[HttpResponse] =
      record(headers)
    def postBytes(
      url: String,
      headers: Map[String, String],
      data: Array[Byte],
      timeout: FiniteDuration
    ): Try[HttpResponse] = record(headers)
    def postMultipart(
      url: String,
      headers: Map[String, String],
      data: Seq[MultipartPart],
      timeout: FiniteDuration
    ): Try[HttpResponse] = record(headers)
    def get(url: String, headers: Map[String, String], timeout: FiniteDuration): Try[HttpResponse] = record(headers)
    def postRaw(
      url: String,
      headers: Map[String, String],
      data: String,
      timeout: FiniteDuration
    ): Try[HttpRawResponse] = record(headers)
  }

  "each image-generation client" should "send the real key in Authorization" in KnownSecrets.isolated {
    val s = Secret(apiKeyValue)
    Seq[ImageGenerationClient](
      new OpenAIImageClient(OpenAIConfig(apiKey = s), Recording),
      new StabilityAIClient(StabilityAIConfig(apiKey = s), Recording),
      new HuggingFaceClient(HuggingFaceConfig(apiKey = s), Recording),
      new StableDiffusionClient(StableDiffusionConfig(apiKey = Some(s)), Recording)
    ).foreach { client =>
      Recording.seen.clear()
      client.generateImage("a cat"): Unit
      val auth = Recording.seen.asScala.flatMap(_.get("Authorization")).toSeq
      withClue(client.getClass.getSimpleName + ": ")(auth should contain(s"Bearer $apiKeyValue"))
    }
  }

  they should "send an ApiKeyProvider's current key, asked on every request (#3107)" in KnownSecrets.isolated {
    val rotated = "img-rotated-key-000001"
    val keys = new org.llm4s.llmconnect.auth.ApiKeyProvider {
      def current(): org.llm4s.types.Result[org.llm4s.types.ProviderModelTypes.ApiKey] =
        Right(org.llm4s.types.ProviderModelTypes.ApiKey(rotated))
    }
    val placeholder = Secret("")
    Seq[ImageGenerationClient](
      new OpenAIImageClient(OpenAIConfig(apiKey = placeholder).withApiKeyProvider(keys), Recording),
      new StabilityAIClient(StabilityAIConfig(apiKey = placeholder).withApiKeyProvider(keys), Recording),
      new HuggingFaceClient(HuggingFaceConfig(apiKey = placeholder).withApiKeyProvider(keys), Recording),
      new StableDiffusionClient(StableDiffusionConfig().withApiKeyProvider(keys), Recording)
    ).foreach { client =>
      Recording.seen.clear()
      client.generateImage("a cat"): Unit
      val auth = Recording.seen.asScala.flatMap(_.get("Authorization")).toSeq
      withClue(client.getClass.getSimpleName + ": ")(auth should contain(s"Bearer $rotated"))
    }
  }

  "OpenAIImageClient" should "check and send the same key, resolving it once per operation" in KnownSecrets.isolated {
    val calls = new java.util.concurrent.atomic.AtomicInteger()
    val keys = new org.llm4s.llmconnect.auth.ApiKeyProvider {
      def current(): org.llm4s.types.Result[org.llm4s.types.ProviderModelTypes.ApiKey] = {
        // Blank on every other call: a client that checks one key and sends another would send a blank one.
        val n = calls.incrementAndGet()
        Right(org.llm4s.types.ProviderModelTypes.ApiKey(if (n % 2 == 0) "" else s"img-per-call-key-0000$n"))
      }
    }
    val client = new OpenAIImageClient(OpenAIConfig(apiKey = Secret("")).withApiKeyProvider(keys), Recording)
    Recording.seen.clear()
    client.generateImage("a cat"): Unit
    calls.get shouldBe 1
    Recording.seen.asScala.flatMap(_.get("Authorization")).toSeq shouldBe Seq("Bearer img-per-call-key-00001")
    Recording.seen.clear()
    client.health(): Unit
    calls.get shouldBe 2
    Recording.seen.asScala shouldBe empty
  }
}
