package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{
  CompletionOptions,
  Conversation,
  ModelUsage,
  SystemMessage,
  TokenUsage,
  UsageSummary,
  UserMessage
}
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.concurrent.duration._

/**
 * Run-record format 1 (docs/design/llm4s-eval.md, "The run record"; RFC 0013, item 3), pinned byte for byte.
 *
 * The two golden files under `src/test/resources/org/llm4s/eval/` were written from the format's description before
 * the writer existed, by an independent script: canonical JSON (keys sorted, no whitespace, integral numbers without a
 * fraction) for each part, `"llm4sEvalRun": 1` first, then `header`, `metrics` (one per line), `cases` (one per line,
 * sorted by id) and `cost`, and a final newline. A change to either file is a change to format 1: until llm4s-eval is
 * first released it may change; after that it bumps the version.
 */
class EvalRunGoldenSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def resource(name: String): String = {
    val in = getClass.getResourceAsStream(s"/org/llm4s/eval/$name")
    new String(in.readAllBytes(), StandardCharsets.UTF_8)
  }

  private def written(run: EvalRun): String = {
    val path = Files.createTempDirectory("eval-golden").resolve("run.json")
    EvalRun.write(run, path).value
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
  }

  private def tempFile(content: String): Path = {
    val path = Files.createTempFile("eval-run", ".json")
    Files.write(path, content.getBytes(StandardCharsets.UTF_8))
    path
  }

  // ---- format 1 from a real run: four capitals, one wrong, one with no reference, one the model fails on ----

  private val capitals = Dataset[String, String](
    id = DatasetId("ignored"),
    name = "capitals",
    description = "",
    examples = List(
      Example(ExampleId("zz"), "Atlantis", Some("Nowhere")),
      Example(ExampleId("fr"), "France", Some("Paris")),
      Example(ExampleId("it"), "Italy", Some("Rome")),
      Example(ExampleId("jp"), "Japan", None)
    ),
    createdAt = Instant.EPOCH
  )

  private def asked(conversation: Conversation, country: String): Boolean =
    conversation.messages.lastOption.exists(_.content.contains(country))

  private val client = ScriptedLLMClient.respondingTo {
    case c if asked(c, "France")   => Reply.text("Paris").withUsage(TokenUsage(10, 1, 11))
    case c if asked(c, "Italy")    => Reply.text("Milan").withUsage(TokenUsage(10, 1, 11))
    case c if asked(c, "Japan")    => Reply.text("Tokyo").withUsage(TokenUsage(10, 1, 11))
    case c if asked(c, "Atlantis") => Reply.failure(ValidationError("place", "no such place"))
  }

  private val target =
    Target.prompt[String]("capitals", "1", client, ModelName("scripted-model"), CompletionOptions().withMaxTokens(16)) {
      country =>
        Conversation(
          Seq(SystemMessage("Answer with the capital city only."), UserMessage(s"What is the capital of $country?"))
        )
    }

  /** The run with what changes between runs set to fixed values: the llm4s version, the times and the latencies. */
  private def normalised(run: EvalRun): EvalRun =
    run
      .withHeader(run.header.withLlm4sVersion("test"))
      .withCost(
        run.cost
          .withStartedAt(Instant.EPOCH)
          .withFinishedAt(Instant.EPOCH)
          .withCases(run.cost.cases.map(c => c.withLatencies(c.latencies.map(_ => Duration.Zero))))
      )

  // ---- format 1 from a hand-built record: a partial run, a judge, a large seed, a JSON output, priced usage ----

  private val judge = JudgeRecord(ModelName("judge-model"), "r1", ujson.Obj("temperature" -> 0))

  private def judged(value: Double, reason: String): Score =
    Score.of(value, reason = Some(reason), details = ujson.Obj("raw" -> "4/5"), judge = Some(judge)).value

  private def priced(requests: Long, in: Long, out: Long, cost: String): UsageSummary =
    UsageSummary(
      requestCount = requests,
      inputTokens = in,
      outputTokens = out,
      totalCost = BigDecimal(cost),
      byModel = Map(
        ModelName("m1") -> ModelUsage(
          requestCount = requests,
          inputTokens = in,
          outputTokens = out,
          totalCost = BigDecimal(cost)
        )
      )
    )

  private val partial = EvalRun(
    header = RunHeader(
      llm4sVersion = "1.1.0",
      dataset = DatasetRef("support", DatasetVersion("ab" * 32), 3),
      target = TargetFingerprint("triage", "2024-12"),
      models = Vector.empty,
      scorers = Vector(ScorerFingerprint("judge.helpfulness", "1", Some(judge))),
      seed = 9007199254740993L,
      repeats = 1,
      outcome = RunOutcome.Partial("maxCalls 2 reached"),
      cacheHits = 0,
      labels = Map("git" -> "abc", "branch" -> "main")
    ),
    metrics =
      Vector(MetricSummary("judge.helpfulness", n = 2, errors = 0, missing = 1, mean = Some(0.75), passRate = None)),
    cases = Vector(
      CaseResult(
        exampleId = ExampleId("a"),
        promptHash = None,
        outputs = Vector(ujson.Obj("steps" -> 2, "answer" -> "Héllo \"x\"\n")),
        cached = Vector(false),
        scores = Map("judge.helpfulness" -> Vector(Right(judged(0.8, "polite")))),
        error = None
      ),
      CaseResult(
        exampleId = ExampleId("b"),
        promptHash = None,
        outputs = Vector(ujson.Obj("answer" -> "Bye", "steps" -> 1)),
        cached = Vector(false),
        scores = Map("judge.helpfulness" -> Vector(Right(judged(0.7, "terse")))),
        error = None
      ),
      CaseResult(
        exampleId = ExampleId("c"),
        promptHash = None,
        outputs = Vector.empty,
        cached = Vector.empty,
        scores = Map.empty,
        error = Some("not run: maxCalls 2 reached")
      )
    ),
    cost = RunCost(
      startedAt = Instant.parse("2026-12-06T10:00:00Z"),
      finishedAt = Instant.parse("2026-12-06T10:00:01.500Z"),
      usage = priced(2, 100, 20, "0.0125"),
      calls = 2,
      embeddingCalls = 1,
      unpricedCalls = 0,
      cases = Vector(
        CaseCost(ExampleId("a"), 1, priced(1, 50, 10, "0.00625"), 0, Vector(1500.millis)),
        CaseCost(ExampleId("b"), 1, priced(1, 50, 10, "0.00625"), 0, Vector(250.millis)),
        CaseCost(ExampleId("c"), 0, UsageSummary(), 0, Vector.empty)
      )
    )
  )

  "EvalRun.write" should "write a run as format 1 pins it, byte for byte" in {
    val run = Eval
      .run(
        capitals,
        target,
        Seq(EvalRunGoldenSpec.Length, Scorers.exactMatch[String]),
        EvalOptions().withLabels(Map("git" -> "abc123"))
      )
      .value
    written(normalised(run)) shouldBe resource("run-format-1.json")
  }

  it should "write a partial run with a judge, a seed past 2^53, a JSON output and priced usage as pinned" in {
    written(partial) shouldBe resource("run-format-1-partial.json")
  }

  // #3678 merge review: an exception with no message was written as "cannot write <path>: null".
  it should "name the exception's class when a write failure has no message" in {
    val path    = java.nio.file.Paths.get("target/eval/run.json")
    val message = RunRecord.cannotWrite(path, new java.nio.file.AccessDeniedException(null)).message
    message should include("java.nio.file.AccessDeniedException")
    (message should not).endWith("null")
    RunRecord.cannotWrite(path, new java.io.IOException("disk full")).message should endWith("disk full")
  }

  it should "say why it cannot write into a directory that is a file" in {
    val file = Files.createTempFile("eval-run", ".json")
    val e    = EvalRun.write(partial, file.resolve("run.json")).left.value
    e.message should include("cannot write")
    (e.message should not).endWith("null")
  }

  it should "create the directories the file goes in" in {
    val path = Files.createTempDirectory("eval-run").resolve("target/eval/run.json")
    EvalRun.write(partial, path).value
    Files.exists(path) shouldBe true
  }

  "EvalRun.read" should "read a pinned file back to the run it was written from" in {
    EvalRun.read(tempFile(resource("run-format-1-partial.json"))).value shouldBe partial
  }

  it should "read every pinned file back to a run that writes the same bytes" in {
    Seq("run-format-1.json", "run-format-1-partial.json").foreach { name =>
      written(EvalRun.read(tempFile(resource(name))).value) shouldBe resource(name)
    }
  }

  it should "refuse a newer format, naming the version" in {
    val newer = resource("run-format-1-partial.json").replaceFirst("\"llm4sEvalRun\":1", "\"llm4sEvalRun\":2")
    EvalRun.read(tempFile(newer)).left.value.message should include("2")
  }

  it should "refuse a file with no format version" in {
    EvalRun.read(tempFile("""{"header":{}}""")).isLeft shouldBe true
  }

  it should "refuse a file that is not JSON, or misses a field, naming what is wrong" in {
    EvalRun.read(tempFile("not json")).isLeft shouldBe true
    val noCost = resource("run-format-1-partial.json").replaceFirst(",\n\"cost\":\\{.*\\}\\}\n$", "}\n")
    noCost should not be resource("run-format-1-partial.json")
    EvalRun.read(tempFile(noCost)).left.value.message should include("cost")
  }

  it should "refuse a missing file" in {
    EvalRun.read(Files.createTempDirectory("eval-run").resolve("absent.json")).isLeft shouldBe true
  }

  it should "refuse a format version of 0 or below as unknown" in {
    Seq("0", "-1").foreach { version =>
      val text = resource("run-format-1-partial.json").replaceFirst("\"llm4sEvalRun\":1", s"\"llm4sEvalRun\":$version")
      EvalRun.read(tempFile(text)).left.value.message should include(s"unknown format $version")
    }
  }

  /** The partial golden file with `from` replaced by `to` once; the edit must change the file. */
  private def edited(from: String, to: String): Path = {
    val original = resource("run-format-1-partial.json")
    val changed =
      original.replaceFirst(java.util.regex.Pattern.quote(from), java.util.regex.Matcher.quoteReplacement(to))
    changed should not be original
    tempFile(changed)
  }

  // A record's parts agree with each other: one entry per case, one output, cache flag and score per repeat, scores
  // only for the scorers the header names, and counts that are not negative.
  it should "refuse two cases with one example id" in {
    EvalRun.read(edited("\"exampleId\":\"b\",\"outputs\"", "\"exampleId\":\"a\",\"outputs\"")).left.value.message should
      include("example id 'a' is repeated")
  }

  it should "refuse two cost entries with one example id" in {
    EvalRun
      .read(edited("\"exampleId\":\"b\",\"latencyMillis\"", "\"exampleId\":\"a\",\"latencyMillis\""))
      .left
      .value
      .message should
      include("cost.cases: example id 'a' is repeated")
  }

  // #3678 merge review: `cost.cases` must list exactly the cases' ids.
  it should "refuse a cost entry for a case the record does not have" in {
    EvalRun
      .read(edited("\"calls\":0,\"exampleId\":\"c\",", "\"calls\":0,\"exampleId\":\"z\","))
      .left
      .value
      .message should include("example id 'z'")
  }

  it should "refuse a case with no cost entry" in {
    val entry = ",{\"calls\":0,\"exampleId\":\"c\",\"latencyMillis\":[],\"unpricedCalls\":0," +
      "\"usage\":{\"byModel\":{},\"cacheCreationTokens\":0,\"cachedTokens\":0,\"inputTokens\":0," +
      "\"outputTokens\":0,\"requestCount\":0,\"thinkingTokens\":0,\"totalCost\":\"0\"}}]"
    EvalRun.read(edited(entry, "]")).left.value.message should include("example id 'c'")
  }

  it should "refuse a negative count in the header or the cost" in {
    Seq(
      ("\"repeats\":1", "\"repeats\":-1", "header.repeats"),
      ("\"cacheHits\":0", "\"cacheHits\":-1", "header.cacheHits"),
      ("\"cases\":3,\"name\":\"support\"", "\"cases\":-3,\"name\":\"support\"", "header.dataset.cases"),
      ("\"embeddingCalls\":1", "\"embeddingCalls\":-1", "cost.embeddingCalls"),
      ("\"calls\":2,\"cases\"", "\"calls\":-2,\"cases\"", "cost.calls"),
      ("\"calls\":1,\"exampleId\":\"a\"", "\"calls\":-1,\"exampleId\":\"a\"", "cost.cases[0].calls"),
      ("\"inputTokens\":50", "\"inputTokens\":-50", "cost.cases[0].usage"),
      ("\"latencyMillis\":[1500]", "\"latencyMillis\":[-1500]", "cost.cases[0].latencyMillis[0]")
    ).foreach { case (from, to, at) =>
      withClue(at) {
        val message = EvalRun.read(edited(from, to)).left.value.message
        message should include(at)
        message should include("negative")
      }
    }
  }

  it should "refuse a case whose outputs and cache flags differ in number" in {
    EvalRun
      .read(
        edited(
          "\"cached\":[false],\"error\":null,\"exampleId\":\"a\"",
          "\"cached\":[false,false],\"error\":null,\"exampleId\":\"a\""
        )
      )
      .left
      .value
      .message should include("cached")
  }

  it should "refuse a case whose scores differ in number from its outputs" in {
    val twoOutputs = edited(
      "\"cached\":[false],\"error\":null,\"exampleId\":\"a\",\"outputs\":[{\"answer\":\"Héllo \\\"x\\\"\\n\",\"steps\":2}]",
      "\"cached\":[false,false],\"error\":null,\"exampleId\":\"a\",\"outputs\":[{\"answer\":\"Héllo \\\"x\\\"\\n\",\"steps\":2},1]"
    )
    EvalRun.read(twoOutputs).left.value.message should include("judge.helpfulness")
  }

  it should "refuse a score under a name no scorer in the header has" in {
    EvalRun.read(edited("\"scores\":{\"judge.helpfulness\"", "\"scores\":{\"judge.other\"")).left.value.message should
      include("judge.other")
  }

  it should "refuse a negative count in a metric" in {
    EvalRun.read(edited("\"n\":2", "\"n\":-1")).left.value.message should include("metrics[0].n: negative")
    EvalRun.read(edited("\"errors\":0", "\"errors\":-1")).left.value.message should include(
      "metrics[0].errors: negative"
    )
    EvalRun.read(edited("\"missing\":1", "\"missing\":-1")).left.value.message should
      include("metrics[0].missing: negative")
  }

  // Slice (d) adds the intervals to format 1, before its first release (design, "Delivery").
  it should "read a metric's intervals back as written" in {
    val metric = partial.metrics.head
      .withMeanInterval(Some(Interval(0.7, 0.8)))
      .withPassRate(Some(0.5)) // a pass-rate interval needs a pass rate (re-gate F5)
      .withPassRateInterval(Some(Interval(0.25, 1.0)))
    val run  = partial.withMetrics(Vector(metric))
    val text = written(run)
    text should include("\"meanInterval\":{\"lower\":0.7,\"upper\":0.8}")
    text should include("\"passRateInterval\":{\"lower\":0.25,\"upper\":1}")
    EvalRun.read(tempFile(text)).value shouldBe run
  }

  it should "refuse an interval whose lower end is above its upper end, or that is not an object" in {
    EvalRun
      .read(edited("\"meanInterval\":null", "\"meanInterval\":{\"lower\":0.9,\"upper\":0.1}"))
      .left
      .value
      .message should include("metrics[0].meanInterval")
    EvalRun.read(edited("\"passRateInterval\":null", "\"passRateInterval\":[0,1]")).left.value.message should
      include("metrics[0].passRateInterval")
  }

  it should "refuse an interval with no mean or pass rate to go with it" in {
    EvalRun
      .read(
        edited("\"mean\":0.75,\"meanInterval\":null", "\"mean\":null,\"meanInterval\":{\"lower\":0.7,\"upper\":0.8}")
      )
      .left
      .value
      .message should include("metrics[0].meanInterval")
    EvalRun
      .read(edited("\"passRateInterval\":null", "\"passRateInterval\":{\"lower\":0.1,\"upper\":0.2}"))
      .left
      .value
      .message should include("metrics[0].passRateInterval")
  }

  it should "refuse a metric with no interval fields, as a record of format 1 must have them" in {
    EvalRun.read(edited("\"meanInterval\":null,", "")).left.value.message should include("meanInterval")
  }

  "EvalRun.write" should "write the metrics sorted by name, whatever their order in the run" in {
    val a = MetricSummary("a.first", 1, 0, 0, Some(1.0), None)
    val z = MetricSummary("z.last", 1, 0, 0, Some(0.5), Some(1.0))
    written(partial.withMetrics(Vector(z, a))) shouldBe written(partial.withMetrics(Vector(a, z)))
    written(partial.withMetrics(Vector(z, a))).indexOf("a.first") should be < written(partial.withMetrics(Vector(z, a)))
      .indexOf("z.last")
  }

  "EvalRun.baselineOutput" should "give each case's first output when it is a string, and nothing otherwise" in {
    val run      = EvalRun.read(tempFile(resource("run-format-1.json"))).value
    val baseline = EvalRun.baselineOutput(run)
    baseline(ExampleId("fr")) shouldBe Some("Paris")
    baseline(ExampleId("zz")) shouldBe None
    baseline(ExampleId("absent")) shouldBe None
    EvalRun.baselineOutput(partial)(ExampleId("a")) shouldBe None
  }
}

object EvalRunGoldenSpec {

  /** A deterministic scorer with no pass flag: the output's length over 10, capped at 1. */
  object Length extends Scorer[String, String, String] {
    val name: String                                     = "length"
    def kind: ScorerKind                                 = ScorerKind.Deterministic
    def fingerprint: ScorerFingerprint                   = ScorerFingerprint(name, "1")
    def named(n: String): Scorer[String, String, String] = this
    def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
      Score.of(math.min(1.0, output.length / 10.0))
  }
}
