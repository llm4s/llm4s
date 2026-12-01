package org.llm4s.testkit

import org.llm4s.http.{ HttpRequest, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, StreamedChunk, UserMessage }
import org.llm4s.llmconnect.provider.Llm4sOpenAICompatibleModule
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.llmconnect.{ LLMClient, LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ArrayBuffer

/**
 * A real provider client, the SDK-free `OpenAICompatibleClient`, over a `CassetteHttpClient` (#459): what is
 * recorded from it is replayed to it, with no live client and a different key, and a request that no longer matches
 * the recording fails with the field that changed.
 */
class CassetteProviderSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryService.default().value
  private given ProviderRegistry     = ProviderRegistry.ofModules(new Llm4sOpenAICompatibleModule)

  private val RealKey  = "sk-live-cassette-key-0001"
  private val DummyKey = "sk-dummy-cassette-key-02"

  private def config(key: String): OpenAICompatibleConfig =
    OpenAICompatibleConfig(ModelName("test-model"), BaseUrl("https://api.example.test/v1"), Some(Secret(key)))

  private def client(key: String, http: Llm4sHttpClient): LLMClient =
    LLMConnect.getClient(config(key), LlmClientOptions.default.withHttpClient(http)).value

  private val completionJson =
    """{"id":"chatcmpl-1","object":"chat.completion","created":1700000000,"model":"test-model",""" +
      """"choices":[{"index":0,"message":{"role":"assistant","content":"Paris"},"finish_reason":"stop"}],""" +
      """"usage":{"prompt_tokens":9,"completion_tokens":1,"total_tokens":10}}"""

  private def event(delta: String, finish: String = "null"): String =
    s"""data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"test-model",""" +
      s""""choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}"""

  private val sseBody =
    Seq(
      event("""{"role":"assistant","content":"Hello"}"""),
      event("""{"content":", world"}"""),
      event("""{}""", "\"stop\""),
      "data: [DONE]"
    ).mkString("", "\n\n", "\n\n")

  /** The live side of a recording: answers every request with `body`, and counts them. */
  final private class Live(body: String, contentType: String) extends Llm4sHttpClient {
    val calls = new AtomicInteger(0)
    override def send(request: HttpRequest): Result[StreamingHttpResponse] = {
      calls.incrementAndGet()
      Right(
        StreamingHttpResponse(
          200,
          new ByteArrayInputStream(body.getBytes(UTF_8)),
          Map("content-type" -> Seq(contentType))
        )
      )
    }
  }

  private val question = Conversation(Seq(UserMessage("Capital of France?")))

  private def recorded(): (Path, Live) = {
    val path     = Files.createTempDirectory("cassette-provider").resolve("capital.json")
    val live     = new Live(completionJson, "application/json")
    val cassette = CassetteHttpClient(path, CassetteMode.Record, live).value
    client(RealKey, cassette).complete(question).value.content shouldBe "Paris"
    (path, live)
  }

  "An OpenAICompatibleClient over a CassetteHttpClient" should "replay a recorded completion with no live client" in {
    val (path, live) = recorded()
    live.calls.get shouldBe 1

    val replayed = client(DummyKey, CassetteHttpClient.replay(path).value).complete(question)

    replayed.value.content shouldBe "Paris"
    replayed.value.usage.map(_.totalTokens) shouldBe Some(10)
    live.calls.get shouldBe 1
  }

  it should "write the request the client sent, and not its API key" in {
    val (path, _) = recorded()
    val text      = Files.readString(path, UTF_8)

    (text should not).include(RealKey)
    val request = ujson.read(text)("interactions")(0)("request")
    request("url").str shouldBe "https://api.example.test/v1/chat/completions"
    request("headers")("Authorization").str shouldBe "[REDACTED]"
    request("body")("json")("model").str shouldBe "test-model"
    request("body")("json")("messages")(0)("content").str shouldBe "Capital of France?"
  }

  it should "fail with the changed field when the request no longer matches the recording" in {
    val (path, _) = recorded()

    val result = client(DummyKey, CassetteHttpClient.replay(path).value)
      .complete(question, CompletionOptions().withTemperature(0.2))

    val error = result.left.value
    error shouldBe a[CassetteMismatchError]
    error.asInstanceOf[CassetteMismatchError].reason shouldBe
      "the body differs from the recorded one at $.temperature: recorded (absent), sent 0.2"
  }

  it should "replay a streamed completion chunk by chunk" in {
    val path = Files.createTempDirectory("cassette-provider").resolve("stream.json")
    val live = new Live(sseBody, "text/event-stream")
    client(RealKey, CassetteHttpClient(path, CassetteMode.Record, live).value)
      .streamComplete(question)(_ => ())
      .value
      .content shouldBe "Hello, world"

    val chunks     = ArrayBuffer.empty[StreamedChunk]
    val completion = client(DummyKey, CassetteHttpClient.replay(path).value).streamComplete(question)(chunks += _)

    completion.value.content shouldBe "Hello, world"
    chunks.flatMap(_.contentDelta).mkString shouldBe "Hello, world"
    live.calls.get shouldBe 1
    ujson.read(Files.readString(path, UTF_8))("interactions")(0)("response")("body")("text").str shouldBe sseBody
  }
}
