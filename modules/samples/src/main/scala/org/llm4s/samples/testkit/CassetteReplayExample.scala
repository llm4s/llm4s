package org.llm4s.samples.testkit

import org.llm4s.error.ValidationError
import org.llm4s.http.{ HttpRequest, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.llmconnect.provider.Llm4sOpenAICompatibleModule
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.syntax.toResult
import org.llm4s.testkit.{ CassetteHttpClient, CassetteMismatchError, CassetteMode }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import scala.util.{ Try, Using }

/**
 * Records a provider call into a cassette file with `CassetteHttpClient`, then replays it.
 *
 * A fake provider stands in for the real one, so this runs with no API key and no network. See "Record and replay a
 * provider's HTTP" in `docs/guide/testing-with-the-testkit.md`.
 *
 * Run it with `sbt "samples/runMain org.llm4s.samples.testkit.CassetteReplayExample"`
 */
object CassetteReplayExample {

  val RealKey  = "sk-real-key-for-recording"
  val DummyKey = "sk-dummy-key"

  val question = Conversation(Seq(UserMessage("What is the capital of France?")))

  // LLMConnect finds the openai-compatible provider here.
  given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sOpenAICompatibleModule)

  /** What the sample saw, for the spec to check. */
  final case class Summary(
    recorded: String,
    replayed: String,
    liveCalls: Int,
    mismatch: String,
    cassetteText: String,
    cassettePath: Path
  )

  /** A fake provider: it answers every request with the same reply, and counts the requests. */
  class FakeProvider extends Llm4sHttpClient {
    var calls = 0

    override def send(request: HttpRequest): Result[StreamingHttpResponse] = {
      calls += 1
      val reply =
        """{"id":"chatcmpl-1","object":"chat.completion","created":1700000000,"model":"demo-model",""" +
          """"choices":[{"index":0,"message":{"role":"assistant","content":"Paris"},"finish_reason":"stop"}],""" +
          """"usage":{"prompt_tokens":9,"completion_tokens":1,"total_tokens":10}}"""
      val headers = Map("content-type" -> Seq("application/json"))
      Right(StreamingHttpResponse(200, new ByteArrayInputStream(reply.getBytes(UTF_8)), headers))
    }
  }

  /** Asks the question with a client that sends its HTTP through `http`, then closes the client. */
  def ask(http: Llm4sHttpClient, key: String, options: CompletionOptions = CompletionOptions())(using
    ModelRegistryService
  ): Result[String] = {
    val config =
      OpenAICompatibleConfig(ModelName("demo-model"), BaseUrl("https://api.example.test/v1"), Some(Secret(key)))
    LLMConnect
      .getClient(config, LlmClientOptions.default.withHttpClient(http))
      .flatMap(client => Using.resource(client)(_.complete(question, options)))
      .map(_.content)
  }

  def run(): Result[Summary] =
    Try(Files.createTempDirectory("llm4s-cassette")).toResult.flatMap { dir =>
      val path = dir.resolve("capital.json")

      val summary = Using.resource(new FakeProvider) { live =>
        for {
          // The model details that ship with llm4s. Read from the classpath, so no network is needed.
          registry <- ModelRegistryService.default()
          given ModelRegistryService = registry

          // Step 1: record. The request goes to the fake provider, and the exchange is saved to the file.
          recorder <- CassetteHttpClient(path, CassetteMode.Record, live)
          recorded <- Using.resource(recorder)(ask(_, RealKey))
          text     <- Try(Files.readString(path)).toResult

          // Step 2: replay. Same question, another key. The answer comes from the file, not the provider.
          player   <- CassetteHttpClient.replay(path)
          replayed <- Using.resource(player)(ask(_, DummyKey))

          // Step 3: a changed request. With a temperature added it no longer matches the recording, so it is refused.
          player2 <- CassetteHttpClient.replay(path)
          mismatch <- Using.resource(player2)(ask(_, DummyKey, CompletionOptions().withTemperature(0.2))) match {
            case Left(error: CassetteMismatchError) => Right(error.reason)
            case Left(error)                        => Left(error)
            case Right(_) => Left(ValidationError("step 3", "the changed request should not match the recording"))
          }
        } yield Summary(recorded, replayed, live.calls, mismatch, text, path)
      }

      // Delete the file and its folder, even if a step failed.
      Try(Files.deleteIfExists(path)).flatMap(_ => Try(Files.deleteIfExists(dir))).toResult.flatMap(_ => summary)
    }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(s) =>
        println(s"1. Recorded: ${s.recorded} (saved to ${s.cassettePath})")
        println(s"2. Replayed: ${s.replayed} (calls to the fake provider: ${s.liveCalls})")
        println(s"3. Refused:  ${s.mismatch}")
      case Left(error) =>
        println(s"Failed: ${error.formatted}")
        sys.exit(1)
    }
}
