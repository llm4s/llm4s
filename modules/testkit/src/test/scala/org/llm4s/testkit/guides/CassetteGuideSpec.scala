package org.llm4s.testkit.guides

// The page shows these imports as one block: keep them together and in this order.
import org.llm4s.testkit.{ CassetteHttpClient, CassetteMismatchError, CassetteMode }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import scala.util.Using

import org.llm4s.http.{ HttpRequest, StreamingHttpResponse }
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.llmconnect.provider.Llm4sOpenAICompatibleModule
import org.llm4s.llmconnect.spi.ProviderRegistry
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

/**
 * The cassette section of `docs/guide/testing-with-the-testkit.md` ("Record and replay a provider's HTTP"), compiled
 * and run. `TestingWithTestkitGuideSpec` in `modules/samples` fails when a `scala` block of the page is not a run of
 * lines of this file (or of the other specs it lists), so change the page and this spec together.
 *
 * The cassette is recorded first from a canned reply, so the page's `RecordIfMissing` finds it and replays: its live
 * client, `Llm4sHttpClient.create()`, is never sent through, and nothing here reaches a network.
 */
class CassetteGuideSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryService.default().value
  private given ProviderRegistry     = ProviderRegistry.ofModules(new Llm4sOpenAICompatibleModule)

  private val providerConfig =
    OpenAICompatibleConfig(
      ModelName("test-model"),
      BaseUrl("https://api.example.test/v1"),
      Some(Secret("sk-guide-key-0001"))
    )

  private val conversation = Conversation(Seq(UserMessage("Capital of France?")))

  private val cassettePath: Path = {
    val path = Files.createTempDirectory("cassette-guide").resolve("capital.json")
    val canned = new Llm4sHttpClient {
      override def send(request: HttpRequest): Result[StreamingHttpResponse] =
        Right(
          StreamingHttpResponse(
            200,
            new ByteArrayInputStream(
              ("""{"id":"c1","object":"chat.completion","created":1700000000,"model":"test-model",""" +
                """"choices":[{"index":0,"message":{"role":"assistant","content":"Paris"},"finish_reason":"stop"}]}""")
                .getBytes(UTF_8)
            ),
            Map("content-type" -> Seq("application/json"))
          )
        )
    }
    val recording = CassetteHttpClient(path, CassetteMode.Record, canned).value
    LLMConnect
      .getClient(providerConfig, LlmClientOptions.default.withHttpClient(recording))
      .value
      .complete(conversation)
    path
  }

  "The cassette example of the guide" should "replay the recorded answer, then catch a changed request" in {
    Files.exists(cassettePath) shouldBe true

    Using.resource(Llm4sHttpClient.create()) { live =>
      val client = for {
        cassette <- CassetteHttpClient(cassettePath, CassetteMode.RecordIfMissing, live)
        client   <- LLMConnect.getClient(providerConfig, LlmClientOptions.default.withHttpClient(cassette))
      } yield client

      client.flatMap(_.complete(conversation)).map(_.content) shouldBe Right("Paris")

      val changed = client.flatMap(_.complete(conversation, CompletionOptions().withTemperature(0.2)))
      changed.swap.toOption.collect { case e: CassetteMismatchError => e.reason } shouldBe
        Some("the body differs from the recorded one at $.temperature: recorded (absent), sent 0.2")
    }
  }
}
