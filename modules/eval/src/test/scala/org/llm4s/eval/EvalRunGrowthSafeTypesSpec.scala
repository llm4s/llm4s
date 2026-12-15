package org.llm4s.eval

import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.UsageSummary
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

/**
 * The run record's types are growth-safe (#3888): a private constructor and `copy`, a companion `apply`, and a `with*`
 * setter per field. Each setter is checked against `apply` with only that field changed, so a setter that writes
 * another field, or leaves its own unchanged, fails.
 */
class EvalRunGrowthSafeTypesSpec extends AnyFlatSpec with Matchers {

  private val dataset   = DatasetRef("capitals", DatasetVersion("ab" * 32), 4)
  private val target    = TargetFingerprint("capitals", "1")
  private val scorer    = ScorerFingerprint("exact", "1")
  private val usage     = UsageSummary(requestCount = 2, inputTokens = 100, outputTokens = 20)
  private val started   = Instant.parse("2026-12-06T10:00:00Z")
  private val finished  = Instant.parse("2026-12-06T10:00:02Z")
  private val caseCost  = CaseCost(ExampleId("fr"), 1, usage, 0, Vector(1.second))
  private val caseFr    = CaseResult(ExampleId("fr"), None, Vector(ujson.Str("Paris")), Vector(false), Map.empty, None)
  private val metric    = MetricSummary("exact", n = 3, errors = 0, missing = 1, mean = Some(0.5), passRate = None)
  private val runCost   = RunCost(started, finished, usage, 2, 0, 0, Vector(caseCost))
  private val runHeader = header()

  private def header(
    llm4sVersion: String = "1.1.0",
    dataset: DatasetRef = dataset,
    target: TargetFingerprint = target,
    models: Vector[ModelName] = Vector.empty,
    scorers: Vector[ScorerFingerprint] = Vector(scorer),
    seed: Long = 7L,
    repeats: Int = 1,
    outcome: RunOutcome = RunOutcome.Complete,
    cacheHits: Int = 0,
    labels: Map[String, String] = Map.empty
  ): RunHeader = RunHeader(llm4sVersion, dataset, target, models, scorers, seed, repeats, outcome, cacheHits, labels)

  "EvalRun" should "set each field and nothing else" in {
    val run   = EvalRun(runHeader, Vector(metric), Vector(caseFr), runCost)
    val other = header(seed = 8L)
    run.withHeader(other) shouldBe EvalRun(other, Vector(metric), Vector(caseFr), runCost)
    run.withMetrics(Vector.empty) shouldBe EvalRun(runHeader, Vector.empty, Vector(caseFr), runCost)
    run.withCases(Vector.empty) shouldBe EvalRun(runHeader, Vector(metric), Vector.empty, runCost)
    val cheaper = runCost.withCalls(1)
    run.withCost(cheaper) shouldBe EvalRun(runHeader, Vector(metric), Vector(caseFr), cheaper)
  }

  "RunHeader" should "set each field and nothing else" in {
    val h = runHeader
    h.withLlm4sVersion("1.2.0") shouldBe header(llm4sVersion = "1.2.0")
    h.withDataset(dataset.withCases(5)) shouldBe header(dataset = DatasetRef("capitals", DatasetVersion("ab" * 32), 5))
    h.withTarget(TargetFingerprint("capitals", "2")) shouldBe header(target = TargetFingerprint("capitals", "2"))
    h.withModels(Vector(ModelName("m1"))) shouldBe header(models = Vector(ModelName("m1")))
    h.withScorers(Vector.empty) shouldBe header(scorers = Vector.empty)
    h.withSeed(8L) shouldBe header(seed = 8L)
    h.withRepeats(3) shouldBe header(repeats = 3)
    h.withOutcome(RunOutcome.Partial("maxCalls 2 reached")) shouldBe
      header(outcome = RunOutcome.Partial("maxCalls 2 reached"))
    h.withCacheHits(4) shouldBe header(cacheHits = 4)
    h.withLabels(Map("git" -> "abc")) shouldBe header(labels = Map("git" -> "abc"))
  }

  "DatasetRef" should "set each field and nothing else" in {
    val v2 = DatasetVersion("cd" * 32)
    dataset.withName("cities") shouldBe DatasetRef("cities", DatasetVersion("ab" * 32), 4)
    dataset.withVersion(v2) shouldBe DatasetRef("capitals", v2, 4)
    dataset.withCases(5) shouldBe DatasetRef("capitals", DatasetVersion("ab" * 32), 5)
  }

  "CaseResult" should "set each field and nothing else" in {
    val c       = caseFr
    val outputs = Vector(ujson.Str("Paris"))
    val scores  = Map("exact" -> Vector(Right(Score.pass())))
    c.withExampleId(ExampleId("it")) shouldBe
      CaseResult(ExampleId("it"), None, outputs, Vector(false), Map.empty, None)
    c.withOutputs(Vector.empty) shouldBe CaseResult(ExampleId("fr"), None, Vector.empty, Vector(false), Map.empty, None)
    c.withCached(Vector(true)) shouldBe CaseResult(ExampleId("fr"), None, outputs, Vector(true), Map.empty, None)
    c.withScores(scores) shouldBe CaseResult(ExampleId("fr"), None, outputs, Vector(false), scores, None)
  }

  it should "wrap a value in Some, and clear an Option field with None" in {
    val hashed = caseFr.withPromptHash("h1")
    hashed.promptHash shouldBe Some("h1")
    hashed shouldBe caseFr.withPromptHash(Some("h1"))
    hashed.withPromptHash(None) shouldBe caseFr

    val failed = caseFr.withError("target timed out")
    failed.error shouldBe Some("target timed out")
    failed shouldBe caseFr.withError(Some("target timed out"))
    failed.withError(None) shouldBe caseFr
  }

  "MetricSummary" should "set each field and nothing else" in {
    def summary(
      name: String = "exact",
      n: Int = 3,
      errors: Int = 0,
      missing: Int = 1,
      mean: Option[Double] = Some(0.5),
      passRate: Option[Double] = None,
      meanInterval: Option[Interval] = None,
      passRateInterval: Option[Interval] = None
    ) = MetricSummary(name, n, errors, missing, mean, passRate, meanInterval, passRateInterval)
    val interval = Some(Interval(0.25, 0.75))

    metric shouldBe summary()
    metric.withName("judge") shouldBe summary(name = "judge")
    metric.withN(5) shouldBe summary(n = 5)
    metric.withErrors(2) shouldBe summary(errors = 2)
    metric.withMissing(4) shouldBe summary(missing = 4)
    metric.withMean(None) shouldBe summary(mean = None)
    metric.withPassRate(Some(0.9)) shouldBe summary(passRate = Some(0.9))
    metric.withMeanInterval(interval) shouldBe summary(meanInterval = interval)
    metric.withPassRateInterval(interval) shouldBe summary(passRateInterval = interval)
  }

  "RunCost" should "set each field and nothing else" in {
    val later = finished.plusSeconds(1)
    val none  = UsageSummary()
    runCost.withStartedAt(later) shouldBe RunCost(later, finished, usage, 2, 0, 0, Vector(caseCost))
    runCost.withFinishedAt(later) shouldBe RunCost(started, later, usage, 2, 0, 0, Vector(caseCost))
    runCost.withUsage(none) shouldBe RunCost(started, finished, none, 2, 0, 0, Vector(caseCost))
    runCost.withCalls(5) shouldBe RunCost(started, finished, usage, 5, 0, 0, Vector(caseCost))
    runCost.withEmbeddingCalls(6) shouldBe RunCost(started, finished, usage, 2, 6, 0, Vector(caseCost))
    runCost.withUnpricedCalls(7) shouldBe RunCost(started, finished, usage, 2, 0, 7, Vector(caseCost))
    runCost.withCases(Vector.empty) shouldBe RunCost(started, finished, usage, 2, 0, 0, Vector.empty)
  }

  "CaseCost" should "set each field and nothing else" in {
    val none = UsageSummary()
    caseCost.withExampleId(ExampleId("it")) shouldBe CaseCost(ExampleId("it"), 1, usage, 0, Vector(1.second))
    caseCost.withCalls(5) shouldBe CaseCost(ExampleId("fr"), 5, usage, 0, Vector(1.second))
    caseCost.withUsage(none) shouldBe CaseCost(ExampleId("fr"), 1, none, 0, Vector(1.second))
    caseCost.withUnpricedCalls(7) shouldBe CaseCost(ExampleId("fr"), 1, usage, 7, Vector(1.second))
    caseCost.withLatencies(Vector.empty) shouldBe CaseCost(ExampleId("fr"), 1, usage, 0, Vector.empty)
  }

  "Every record type" should "keep its constructor and copy private" in {
    assertDoesNotCompile("new DatasetRef(\"n\", DatasetVersion(\"ab\"), 1)")
    assertDoesNotCompile("dataset.copy(cases = 1)")
    assertDoesNotCompile("new MetricSummary(\"m\", 1, 0, 0, None, None, None, None)")
    assertDoesNotCompile("metric.copy(n = 1)")
    assertDoesNotCompile("caseFr.copy(error = None)")
    assertDoesNotCompile("caseCost.copy(calls = 1)")
    assertDoesNotCompile("runCost.copy(calls = 1)")
    assertDoesNotCompile("runHeader.copy(seed = 1L)")
  }

  // Each line is paired with the public form of the same call, so a line fails to compile only because the
  // constructor or copy is private, never because its arguments are wrong.
  it should "keep the constructor and copy private for every type, EvalRun included" in {
    assertCompiles("EvalRun(runHeader, Vector(metric), Vector(caseFr), runCost)")
    assertDoesNotCompile("new EvalRun(runHeader, Vector(metric), Vector(caseFr), runCost)")
    assertCompiles("EvalRun(runHeader, Vector(metric), Vector(caseFr), runCost).withCost(runCost)")
    assertDoesNotCompile("EvalRun(runHeader, Vector(metric), Vector(caseFr), runCost).copy(cost = runCost)")

    assertCompiles(
      "RunHeader(\"1.1.0\", dataset, target, Vector.empty, Vector(scorer), 7L, 1, RunOutcome.Complete, 0, Map.empty)"
    )
    assertDoesNotCompile(
      "new RunHeader(\"1.1.0\", dataset, target, Vector.empty, Vector(scorer), 7L, 1, RunOutcome.Complete, 0, Map.empty)"
    )
    assertCompiles("CaseResult(ExampleId(\"fr\"), None, Vector.empty, Vector.empty, Map.empty, None)")
    assertDoesNotCompile("new CaseResult(ExampleId(\"fr\"), None, Vector.empty, Vector.empty, Map.empty, None)")
    assertCompiles("CaseCost(ExampleId(\"fr\"), 1, usage, 0, Vector(1.second))")
    assertDoesNotCompile("new CaseCost(ExampleId(\"fr\"), 1, usage, 0, Vector(1.second))")
    assertCompiles("RunCost(started, finished, usage, 2, 0, 0, Vector(caseCost))")
    assertDoesNotCompile("new RunCost(started, finished, usage, 2, 0, 0, Vector(caseCost))")
  }
}
