package org.llm4s.eval

import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.http.{ HttpBody, HttpRequest, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.llmconnect.provider.Llm4sOpenAICompatibleModule
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.llmconnect.{ LLMClient, LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.testkit.{ CassetteHttpClient, CassetteMode }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using

/**
 * The offline replay of a full run, target and judge, through `llm4s-testkit`'s `CassetteHttpClient` (#459) in
 * `CassetteMode.RecordIfMissing` (docs/design/llm4s-eval.md, "Reproducibility"): a real provider client, the SDK-free
 * `OpenAICompatibleClient`, records the run's exchanges once; with the cassette present the same run replays with no
 * live call and the same record, and a changed judge request fails instead of replaying a stale answer. Writes files,
 * so it runs on Windows too (project/PlatformTests.scala).
 */
class CassetteReplaySpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryService.default().value
  private given ProviderRegistry     = ProviderRegistry.ofModules(new Llm4sOpenAICompatibleModule)

  private val capitals = Map("France" -> "Paris", "Italy" -> "Rome", "Spain" -> "Lisbon")

  private val dataset = Dataset[String, String](
    id = DatasetId("capitals"),
    name = "capitals",
    description = "",
    examples = List(
      Example(ExampleId("fr"), "France", Some("Paris")),
      Example(ExampleId("it"), "Italy", Some("Rome")),
      Example(ExampleId("es"), "Spain", Some("Madrid"))
    ),
    createdAt = Instant.EPOCH
  )

  private def completion(model: String, content: String): String =
    ujson.write(
      ujson.Obj(
        "id"      -> "chatcmpl-1",
        "object"  -> "chat.completion",
        "created" -> 1700000000,
        "model"   -> model,
        "choices" -> ujson.Arr(
          ujson.Obj(
            "index"         -> 0,
            "message"       -> ujson.Obj("role" -> "assistant", "content" -> content),
            "finish_reason" -> "stop"
          )
        ),
        "usage" -> ujson.Obj("prompt_tokens" -> 9, "completion_tokens" -> 1, "total_tokens" -> 10)
      )
    )

  /**
   * The live side of the recording: the target model answers each country's capital (Spain's wrongly); the judge,
   * asked with the answer under `<answer>`, passes an answer equal to the reference it was shown.
   */
  final private class Live extends Llm4sHttpClient {
    val calls = new AtomicInteger
    override def send(request: HttpRequest): Result[StreamingHttpResponse] = {
      calls.incrementAndGet()
      val body = request.body match {
        case HttpBody.Text(text)   => text
        case HttpBody.Bytes(bytes) => new String(bytes, UTF_8)
        case _                     => ""
      }
      val messages = ujson.read(body)("messages").arr.map(_("content").str)
      val text     = messages.last
      val reply =
        if (text.contains("<answer>")) {
          def tagged(tag: String) =
            text.substring(text.indexOf(s"<$tag>") + tag.length + 2, text.indexOf(s"</$tag>")).trim
          val passed = tagged("answer") == tagged("reference_answer")
          completion("judge-live", s"""{"reasoning": "compared", "score": ${if (passed) 1 else 0}}""")
        } else completion("target-live", capitals.getOrElse(text.stripPrefix("Capital of ").stripSuffix("?"), "?"))
      Right(
        StreamingHttpResponse(
          200,
          new ByteArrayInputStream(reply.getBytes(UTF_8)),
          Map("content-type" -> Seq("application/json"))
        )
      )
    }
  }

  /** Fails the test if replay reaches it. */
  private object NoNetwork extends Llm4sHttpClient {
    val calls = new AtomicInteger
    override def send(request: HttpRequest): Result[StreamingHttpResponse] = {
      calls.incrementAndGet()
      fail("the replay reached the network")
    }
  }

  private def client(key: String, model: String, http: Llm4sHttpClient): LLMClient =
    LLMConnect
      .getClient(
        OpenAICompatibleConfig(ModelName(model), BaseUrl("https://api.example.test/v1"), Some(Secret(key))),
        LlmClientOptions.default.withHttpClient(http)
      )
      .value

  private val correct = Rubric("correct", "Does the answer name the same city as the reference?", JudgeScale.PassFail)

  /** One full run, target and judge each on its own client over the cassette at `path`. */
  private def runOver(path: Path, live: => Llm4sHttpClient, key: String, rubric: Rubric = correct): EvalRun =
    Using.resources(
      CassetteHttpClient(path, CassetteMode.RecordIfMissing, live).value,
      CassetteHttpClient(path, CassetteMode.RecordIfMissing, live).value
    ) { (targetHttp, judgeHttp) =>
      val target = Target.prompt[String](
        "capital",
        "1",
        client(key, "target-model", targetHttp),
        ModelName("target-model"),
        CompletionOptions()
      ) { country =>
        Conversation(Seq(SystemMessage("Answer with the city only."), UserMessage(s"Capital of $country?")))
      }
      val judge = JudgeScorer.graded(client(key, "judge-model", judgeHttp), ModelName("judge-model"), rubric)
      Eval.run(dataset, target, Seq(judge, Scorers.exactMatch[String]), EvalOptions().withConcurrency(2)).value
    }

  "A full run over a cassette" should "record once, then replay target and judge with no network and the same record" in {
    val path     = Files.createTempDirectory("llm4s-eval-cassette").resolve("capitals.json")
    val live     = new Live
    val recorded = runOver(path, live, "sk-live-eval-cassette-0001")
    live.calls.get shouldBe 6 // three target calls, three judge calls
    Files.exists(path) shouldBe true
    recorded.metric("judge.correct").get.passRate shouldBe Some(2.0 / 3)
    recorded.metric("exact_match").get.passRate shouldBe Some(2.0 / 3)
    recorded.header.models shouldBe Vector(ModelName("target-live"))

    val replayed = runOver(path, NoNetwork, "sk-dummy-eval-key-0002")
    NoNetwork.calls.get shouldBe 0
    replayed.header shouldBe recorded.header
    replayed.metrics shouldBe recorded.metrics
    replayed.cases shouldBe recorded.cases
    // no run meter: the totals are the case meters', which saw the replayed calls as they saw the live ones
    replayed.cost.calls shouldBe recorded.cost.calls
    replayed.cost.cases.map(_.calls) shouldBe recorded.cost.cases.map(_.calls)
  }

  it should "fail a judge request that changed, rather than replay a stale answer" in {
    val path = Files.createTempDirectory("llm4s-eval-cassette").resolve("capitals.json")
    runOver(path, new Live, "sk-live-eval-cassette-0001")
    val edited = Rubric("correct", "Does the answer name the capital?", JudgeScale.PassFail)
    val run    = runOver(path, NoNetwork, "sk-dummy-eval-key-0002", edited)
    NoNetwork.calls.get shouldBe 0
    val judged = run.metric("judge.correct").get
    judged.errors shouldBe 3
    judged.n shouldBe 0
    run.cases.flatMap(_.scores("judge.correct")).flatMap(_.left.toOption).head should include("differs")
    run.metric("exact_match").get.n shouldBe 3 // the target's requests did not change, so they replayed
  }
}
