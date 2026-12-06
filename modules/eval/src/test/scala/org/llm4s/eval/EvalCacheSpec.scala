package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/**
 * The output and judge caches (docs/design/llm4s-eval.md, "The runner", "Output cache", and "Targets", "Cache key and
 * prompt hash"): outputs under (cache key, repeat), judge and embedding scores under (scorer fingerprint, example id,
 * hash of input and reference, output hash), plus the baseline output's hash and display order for pairwise. Targets
 * whose prompt llm4s cannot see are cached only with `cacheOpaqueTargets`. Writes files, so it runs on Windows too
 * (project/PlatformTests.scala).
 */
class EvalCacheSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val capitals = Map("France" -> "Paris", "Italy" -> "Rome", "Spain" -> "Madrid")

  private def dataset(refs: Map[String, String] = capitals): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "capitals",
      description = "",
      examples = refs.toList.map { case (country, capital) =>
        Example[String, String](ExampleId(country.toLowerCase), country, Some(capital))
      },
      createdAt = Instant.EPOCH
    )

  /** The target model: answers each country's capital, from the question's last word. */
  private def model(): ScriptedLLMClient = ScriptedLLMClient.respondingTo { case c: Conversation =>
    Reply.text(capitals.getOrElse(c.messages.last.content.split(' ').last.stripSuffix("?"), "?")).withModel("target-1")
  }

  private def prompt(client: ScriptedLLMClient, template: String => String = c => s"Capital of $c?") =
    Target.prompt[String]("capital", "1", client, ModelName("target"), CompletionOptions())(c =>
      Conversation(Seq(UserMessage(template(c))))
    )

  private def judgeClient(): ScriptedLLMClient =
    ScriptedLLMClient.always(Reply.text("""{"reasoning": "fine", "score": 1}""").withModel("judge-1"))

  private def judge(client: ScriptedLLMClient) =
    JudgeScorer.graded(client, ModelName("judge"), Rubric("correct", "Is it right?", JudgeScale.PassFail))

  private def cacheDir(): Path = Files.createTempDirectory("llm4s-eval-cache").resolve("cache")

  private def options(dir: Path) = EvalOptions().withOutputCache(dir).withConcurrency(2)

  "The output cache" should "replay a prompt target's outputs on a second run, flag them and count the hits" in {
    val dir   = cacheDir()
    val first = model()
    val one   = Eval.run(dataset(), prompt(first), Seq(Scorers.exactMatch[String]), options(dir)).value
    first.callCount shouldBe 3
    one.cases.flatMap(_.cached) shouldBe Vector(false, false, false)
    one.header.cacheHits shouldBe 0

    val second = model()
    val two    = Eval.run(dataset(), prompt(second), Seq(Scorers.exactMatch[String]), options(dir)).value
    second.callCount shouldBe 0
    two.cases.flatMap(_.cached) shouldBe Vector(true, true, true)
    two.header.cacheHits shouldBe 3
    two.cases.map(_.outputs) shouldBe one.cases.map(_.outputs)
    two.metrics shouldBe one.metrics
    two.cases.map(_.promptHash) shouldBe one.cases.map(_.promptHash)
    two.header.models shouldBe Vector(ModelName("target-1")) // the models that answered, kept with the output
  }

  it should "call the model only for the cases a changed template renders differently" in {
    val dir = cacheDir()
    Eval.run(dataset(), prompt(model()), Seq(Scorers.exactMatch[String]), options(dir)).value
    val again   = model()
    val changed = prompt(again, c => if (c == "Italy") s"What is the capital of $c?" else s"Capital of $c?")
    val run     = Eval.run(dataset(), changed, Seq(Scorers.exactMatch[String]), options(dir)).value
    again.callCount shouldBe 1
    run.cases.find(_.exampleId.value == "italy").get.cached shouldBe Vector(false)
    run.header.cacheHits shouldBe 2
  }

  it should "not cache a target whose prompt llm4s cannot see, unless cacheOpaqueTargets is set" in {
    val dir   = cacheDir()
    val calls = new AtomicInteger
    val fn = Target.fn[String, String]("upper", "1") { s =>
      calls.incrementAndGet(); Right(s.toUpperCase)
    }
    Eval.run(dataset(), fn, Seq(Scorers.exactMatch[String]), options(dir)).value
    Eval.run(dataset(), fn, Seq(Scorers.exactMatch[String]), options(dir)).value.header.cacheHits shouldBe 0
    calls.get shouldBe 6

    val opted = options(dir).withCacheOpaqueTargets(true)
    Eval.run(dataset(), fn, Seq(Scorers.exactMatch[String]), opted).value
    calls.get shouldBe 9
    val cached = Eval.run(dataset(), fn, Seq(Scorers.exactMatch[String]), opted).value
    calls.get shouldBe 9
    cached.header.cacheHits shouldBe 3
    cached.cases.flatMap(_.outputs) shouldBe Vector(ujson.Str("FRANCE"), ujson.Str("ITALY"), ujson.Str("SPAIN"))
  }

  it should "not cache a failed output, so the next run asks again" in {
    val dir   = cacheDir()
    val calls = new AtomicInteger
    val flaky = Target.fn[String, String]("flaky", "1") { s =>
      if (calls.incrementAndGet() <= 3 && s == "Italy") Left(ProcessingError("t", "down")) else Right(s)
    }
    val opted = options(dir).withCacheOpaqueTargets(true).withConcurrency(1)
    Eval.run(dataset(), flaky, Seq(Scorers.exactMatch[String]), opted).value.cases.count(_.error.isDefined) shouldBe 1
    val run = Eval.run(dataset(), flaky, Seq(Scorers.exactMatch[String]), opted).value
    calls.get shouldBe 4
    run.header.cacheHits shouldBe 2
    run.cases.forall(_.error.isEmpty) shouldBe true
  }

  it should "treat a cached output its reader cannot read as a miss" in {
    val dir     = cacheDir()
    val opted   = options(dir).withCacheOpaqueTargets(true)
    val asText  = Target.fn[String, String]("t", "1")(s => Right(s))
    val asCount = Target.fn[String, Int]("t", "1")(s => Right(s.length))
    Eval.run(dataset(), asText, Seq.empty[Scorer[String, String, String]], opted).value
    val run = Eval.run(dataset(), asCount, Seq.empty[Scorer[String, String, Int]], opted).value
    run.header.cacheHits shouldBe 0
    run.cases.flatMap(_.outputs) shouldBe Vector(ujson.Num(6), ujson.Num(5), ujson.Num(5))
  }

  it should "treat a damaged entry as a miss and write it again" in {
    val dir = cacheDir()
    Eval.run(dataset(), prompt(model()), Seq(Scorers.exactMatch[String]), options(dir)).value
    val files = Files.walk(dir).iterator.asScala.filter(Files.isRegularFile(_)).toVector
    files should not be empty
    files.foreach(f => Files.write(f, "{not json".getBytes(StandardCharsets.UTF_8)))
    val again = model()
    Eval.run(dataset(), prompt(again), Seq(Scorers.exactMatch[String]), options(dir)).value.header.cacheHits shouldBe 0
    again.callCount shouldBe 3
    val third = model()
    Eval.run(dataset(), prompt(third), Seq(Scorers.exactMatch[String]), options(dir)).value.header.cacheHits shouldBe 3
    third.callCount shouldBe 0
  }

  it should "refuse, before any call, a cache directory it cannot create" in {
    val file = Files.createTempFile("llm4s-eval-cache", ".txt")
    val m    = model()
    val e    = Eval.run(dataset(), prompt(m), Seq(Scorers.exactMatch[String]), options(file.resolve("x"))).left.value
    e.message should include("cache")
    m.callCount shouldBe 0
  }

  it should "leave a run with no cache set alone: nothing cached, no hits" in {
    val m = model()
    Eval.run(dataset(), prompt(m), Seq(Scorers.exactMatch[String]), EvalOptions()).value.header.cacheHits shouldBe 0
    Eval
      .run(dataset(), prompt(m), Seq(Scorers.exactMatch[String]), EvalOptions())
      .value
      .cases
      .flatMap(_.cached) shouldBe
      Vector(false, false, false)
    m.callCount shouldBe 6
  }

  "The judge cache" should "replay judge scores, and re-score a scorer change from the cache with no model call" in {
    val dir    = cacheDir()
    val first  = judgeClient()
    val target = model()
    val one    = Eval.run(dataset(), prompt(target), Seq(judge(first)), options(dir)).value
    first.callCount shouldBe 3

    val second  = judgeClient()
    val target2 = model()
    // a deterministic scorer added: scored from the cached outputs; the judge's scores come from the cache
    val two =
      Eval.run(dataset(), prompt(target2), Seq(judge(second), Scorers.exactMatch[String]), options(dir)).value
    target2.callCount shouldBe 0
    second.callCount shouldBe 0
    two.cases.map(_.scores("judge.correct")) shouldBe one.cases.map(_.scores("judge.correct"))
    two.metric("exact_match").get.passRate shouldBe Some(1.0)
  }

  it should "judge again only the case whose reference changed" in {
    val dir = cacheDir()
    Eval.run(dataset(), prompt(model()), Seq(judge(judgeClient())), options(dir)).value
    val again  = judgeClient()
    val edited = dataset(capitals.updated("Spain", "Madrid, Spain"))
    Eval.run(edited, prompt(model()), Seq(judge(again)), options(dir)).value
    again.callCount shouldBe 1
  }

  it should "judge again when the judge's fingerprint changes" in {
    val dir = cacheDir()
    Eval.run(dataset(), prompt(model()), Seq(judge(judgeClient())), options(dir)).value
    val again = judgeClient()
    val other = JudgeScorer.graded(again, ModelName("judge-2"), Rubric("correct", "Is it right?", JudgeScale.PassFail))
    Eval.run(dataset(), prompt(model()), Seq(other), options(dir)).value
    again.callCount shouldBe 3
  }

  it should "not cache a judge's error, so the next run asks again" in {
    val dir  = cacheDir()
    val down = ScriptedLLMClient.always(Reply.failure(ProcessingError("http", "503")))
    Eval
      .run(dataset(), prompt(model()), Seq(judge(down)), options(dir))
      .value
      .metric("judge.correct")
      .get
      .errors shouldBe 3
    val up = judgeClient()
    Eval
      .run(dataset(), prompt(model()), Seq(judge(up)), options(dir))
      .value
      .metric("judge.correct")
      .get
      .errors shouldBe 0
    up.callCount shouldBe 3
  }

  it should "key a pairwise score on the baseline output too" in {
    val dir = cacheDir()
    def pairwise(client: ScriptedLLMClient, baseline: String) =
      JudgeScorer.pairwise(
        client,
        ModelName("judge"),
        Rubric("better", "Which is right?", JudgeScale.PassFail),
        _ => Some(baseline)
      )
    def tie() = ScriptedLLMClient.always(Reply.text("""{"reasoning": "same", "winner": "tie"}"""))
    Eval.run(dataset(), prompt(model()), Seq(pairwise(tie(), "old")), options(dir)).value
    val same = tie()
    Eval.run(dataset(), prompt(model()), Seq(pairwise(same, "old")), options(dir)).value
    same.callCount shouldBe 0
    val moved = tie()
    Eval.run(dataset(), prompt(model()), Seq(pairwise(moved, "new")), options(dir)).value
    moved.callCount shouldBe 3
  }

  it should "judge again only the case whose output changed" in {
    val dir = cacheDir()
    Eval.run(dataset(), prompt(model()), Seq(judge(judgeClient())), options(dir)).value
    val again = judgeClient()
    val moved = ScriptedLLMClient.respondingTo { case c: Conversation =>
      val country = c.messages.last.content.split(' ').last.stripSuffix("?")
      Reply.text(if (country == "Spain") "Barcelona" else capitals(country)).withModel("target-1")
    }
    // a new target version: every output is asked again, and only Spain's differs
    val v2 = Target.prompt[String]("capital", "2", moved, ModelName("target"), CompletionOptions())(c =>
      Conversation(Seq(UserMessage(s"Capital of $c?")))
    )
    Eval.run(dataset(), v2, Seq(judge(again)), options(dir)).value
    moved.callCount shouldBe 3
    again.callCount shouldBe 1
  }

  it should "judge again a pairwise case whose display order changed with the seed" in {
    val dir = cacheDir()
    def pairwise(client: ScriptedLLMClient) =
      JudgeScorer.pairwise(
        client,
        ModelName("judge"),
        Rubric("better", "Which is right?", JudgeScale.PassFail),
        _ => Some("old")
      )
    def tie() = ScriptedLLMClient.always(Reply.text("""{"reasoning": "same", "winner": "tie"}"""))
    val ids   = dataset().examples.map(_.id)
    // a second run seed that flips the order of some cases and keeps it for others
    def flipped(seed: Long) = ids.count(id => ((Runner.caseSeed(0L, id) ^ Runner.caseSeed(seed, id)) & 1L) != 0L)
    val seed                = (1L to 100L).find(s => flipped(s) > 0 && flipped(s) < ids.size).get
    Eval.run(dataset(), prompt(model()), Seq(pairwise(tie())), options(dir)).value
    val again = tie()
    Eval.run(dataset(), prompt(model()), Seq(pairwise(again)), options(dir).withSeed(seed)).value
    again.callCount shouldBe flipped(seed)
  }

  it should "not cache a judge seen through `on`, whose projection the key cannot see" in {
    import EvalCacheSpec.QA
    val dir   = cacheDir()
    val opted = options(dir).withCacheOpaqueTargets(true)
    val qa    = Target.fn[String, QA]("qa", "1")(c => Right(QA(capitals(c), s"atlas: $c")))
    def run(client: ScriptedLLMClient, view: QA => String) =
      Eval.run(dataset(), qa, Seq(judge(client).on[QA](view)), opted).value
    run(judgeClient(), _.answer)
    val again = judgeClient()
    run(again, _.sources)
    again.callCount shouldBe 3
  }

  it should "cache an embedding scorer's scores the same way" in {
    import org.llm4s.llmconnect.EmbeddingClient
    import org.llm4s.llmconnect.config.EmbeddingModelConfig
    import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
    import org.llm4s.llmconnect.provider.EmbeddingProvider
    import org.llm4s.model.ModelRegistryService
    given ModelRegistryService = ModelRegistryService.default().value
    val calls                  = new AtomicInteger
    val provider = new EmbeddingProvider {
      def embed(request: EmbeddingRequest) = {
        calls.incrementAndGet()
        Right(EmbeddingResponse(request.input.map(_ => Seq(1.0, 0.0))))
      }
    }
    val dir = cacheDir()
    def similarity =
      EmbeddingSimilarity[String](EmbeddingClient(provider), EmbeddingModelConfig(ModelName("e"), 2), Some(0.9))
    Eval.run(dataset(), prompt(model()), Seq(similarity), options(dir)).value
    calls.get shouldBe 3
    Eval
      .run(dataset(), prompt(model()), Seq(similarity), options(dir))
      .value
      .metric("embedding.e")
      .get
      .passRate shouldBe
      Some(1.0)
    calls.get shouldBe 3
  }
}

object EvalCacheSpec {
  final case class QA(answer: String, sources: String) derives upickle.default.ReadWriter
}
