package org.llm4s.eval

import org.llm4s.eval.dataset.ExampleId
import org.llm4s.trace.{ NoOpTracing, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

/**
 * The growth-safe types a run passes to its target and scorers and records from them (#3901): each setter is checked
 * against `apply` (or `Score.of`) with only its field changed, so a setter that writes another field, or leaves its own
 * unchanged, fails. Meter and Tracing compare by reference, so one instance of each is shared.
 */
class ScoringTypesSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val judgeA         = JudgeRecord(ModelName("judge-a"), "hash-a", ujson.Obj("temperature" -> 0))
  private val judgeB         = JudgeRecord(ModelName("judge-b"), "hash-b", ujson.Obj("temperature" -> 1))
  private val meter          = new Meter
  private val meterB         = new Meter
  private val noop: Tracing  = new NoOpTracing()
  private val noopB: Tracing = new NoOpTracing()

  "Score's setters" should "change their own field and nothing else" in {
    val base = Score.of(0.5).value
    base.withPassed(true) shouldBe Score.of(0.5, passed = Some(true)).value
    base.withReason("close") shouldBe Score.of(0.5, reason = Some("close")).value
    base.withDetails(ujson.Obj("raw" -> "2/4")) shouldBe Score.of(0.5, details = ujson.Obj("raw" -> "2/4")).value
    base.withJudge(judgeA) shouldBe Score.of(0.5, judge = Some(judgeA)).value
  }

  they should "equal their Option overload with Some, and clear with None" in {
    val base = Score.of(0.5).value
    base.withPassed(false) shouldBe base.withPassed(Some(false))
    base.withReason("close") shouldBe base.withReason(Some("close"))
    base.withJudge(judgeA) shouldBe base.withJudge(Some(judgeA))

    val full = Score.of(0.5, Some(true), Some("close"), ujson.Obj("raw" -> "2/4"), Some(judgeA)).value
    full.withPassed(None) shouldBe Score.of(0.5, None, Some("close"), ujson.Obj("raw" -> "2/4"), Some(judgeA)).value
    full.withReason(None) shouldBe Score.of(0.5, Some(true), None, ujson.Obj("raw" -> "2/4"), Some(judgeA)).value
    full.withJudge(None) shouldBe Score.of(0.5, Some(true), Some("close"), ujson.Obj("raw" -> "2/4"), None).value
  }

  "ScorerFingerprint" should "have no judge by default, and each setter change only its own field" in {
    val base = ScorerFingerprint("exact_match", "1")
    base.judge shouldBe None
    base.withName("renamed") shouldBe ScorerFingerprint("renamed", "1")
    base.withVersion("2") shouldBe ScorerFingerprint("exact_match", "2")
    base.withJudge(judgeA) shouldBe ScorerFingerprint("exact_match", "1", Some(judgeA))
    base.withJudge(judgeA) shouldBe base.withJudge(Some(judgeA))
    base.withJudge(judgeA).withJudge(None) shouldBe base
  }

  "JudgeRecord" should "default its options to {}, and each setter change only its own field" in {
    JudgeRecord(ModelName("judge-a"), "hash-a").options shouldBe ujson.Obj()
    judgeA.withModel(ModelName("judge-b")) shouldBe
      JudgeRecord(ModelName("judge-b"), "hash-a", ujson.Obj("temperature" -> 0))
    judgeA.withRubricHash("hash-b") shouldBe JudgeRecord(ModelName("judge-a"), "hash-b", ujson.Obj("temperature" -> 0))
    judgeA.withOptions(ujson.Obj("temperature" -> 1)) shouldBe
      JudgeRecord(ModelName("judge-a"), "hash-a", ujson.Obj("temperature" -> 1))
    judgeA.withModel(ModelName("judge-b")).withRubricHash("hash-b").withOptions(ujson.Obj("temperature" -> 1)) shouldBe
      judgeB
  }

  "TargetFingerprint" should "have no model and options {} by default, and each setter change only its own field" in {
    val base = TargetFingerprint("prompt", "1")
    (base.model, base.options) shouldBe ((None, ujson.Obj()))
    base.withName("other") shouldBe TargetFingerprint("other", "1")
    base.withVersion("2") shouldBe TargetFingerprint("prompt", "2")
    base.withModel(ModelName("m")) shouldBe TargetFingerprint("prompt", "1", Some(ModelName("m")))
    base.withModel(ModelName("m")) shouldBe base.withModel(Some(ModelName("m")))
    base.withModel(ModelName("m")).withModel(None) shouldBe base
    base.withOptions(ujson.Obj("temperature" -> 0)) shouldBe
      TargetFingerprint("prompt", "1", options = ujson.Obj("temperature" -> 0))
  }

  "TargetOutput" should "have no models by default, and each setter change only its own field" in {
    val base = TargetOutput("answer", 120.millis)
    base.models shouldBe Set.empty
    base.withLatency(3.seconds) shouldBe TargetOutput("answer", 3.seconds)
    base.withModels(Set(ModelName("m1"), ModelName("m2"))) shouldBe
      TargetOutput("answer", 120.millis, Set(ModelName("m1"), ModelName("m2")))
  }

  it should "change the value's type with withValue and keep the latency and models" in {
    val out                        = TargetOutput("answer", 120.millis, Set(ModelName("m1")))
    val counted: TargetOutput[Int] = out.withValue(6)
    counted shouldBe TargetOutput(6, 120.millis, Set(ModelName("m1")))
  }

  "CaseContext" should "default to repeat 0, seed 0 and a meter with no calls" in {
    val context = CaseContext(ExampleId("a"))
    (context.repeat, context.seed) shouldBe ((0, 0L))
    context.meter.calls shouldBe 0L
  }

  it should "change only its own field with each setter" in {
    val base = CaseContext(ExampleId("a"), 1, 7L, meter, noop)
    base.withExampleId(ExampleId("b")) shouldBe CaseContext(ExampleId("b"), 1, 7L, meter, noop)
    base.withRepeat(2) shouldBe CaseContext(ExampleId("a"), 2, 7L, meter, noop)
    base.withSeed(9L) shouldBe CaseContext(ExampleId("a"), 1, 9L, meter, noop)
    base.withMeter(meterB) shouldBe CaseContext(ExampleId("a"), 1, 7L, meterB, noop)
    base.withTracing(noopB) shouldBe CaseContext(ExampleId("a"), 1, 7L, meter, noopB)
  }

  "The constructors and copy" should "stay private" in {
    assertDoesNotCompile("new Score(0.5, None, None, ujson.Obj(), None)")
    assertDoesNotCompile("Score.pass().copy(value = 0.5)")
    assertDoesNotCompile("new ScorerFingerprint(\"n\", \"1\", None)")
    assertDoesNotCompile("judgeA.copy(rubricHash = \"x\")")
    assertDoesNotCompile("new TargetFingerprint(\"n\", \"1\", None, ujson.Obj())")
    assertDoesNotCompile("TargetOutput(\"a\", 1.second).copy(latency = 2.seconds)")
    assertDoesNotCompile("new CaseContext(ExampleId(\"a\"), 0, 0L, meter, noop)")
    assertDoesNotCompile("CaseContext(ExampleId(\"a\")).copy(repeat = 1)")
  }

  // Paired with the public form of the same call, so a line fails to compile only because of the privacy.
  they should "stay private for the fingerprints, JudgeRecord and TargetOutput too" in {
    assertCompiles("ScorerFingerprint(\"n\", \"1\").withVersion(\"2\")")
    assertDoesNotCompile("ScorerFingerprint(\"n\", \"1\").copy(version = \"2\")")
    assertCompiles("JudgeRecord(ModelName(\"j\"), \"h\", ujson.Obj())")
    assertDoesNotCompile("new JudgeRecord(ModelName(\"j\"), \"h\", ujson.Obj())")
    assertCompiles("TargetFingerprint(\"n\", \"1\").withVersion(\"2\")")
    assertDoesNotCompile("TargetFingerprint(\"n\", \"1\").copy(version = \"2\")")
    assertCompiles("TargetOutput(\"a\", 1.second, Set.empty[ModelName])")
    assertDoesNotCompile("new TargetOutput(\"a\", 1.second, Set.empty[ModelName])")
  }

  "Score.withDetails and TargetOutput.withLatency" should "keep every other field of a base with none at its default" in {
    val score = Score.of(0.5, Some(true), Some("close"), ujson.Obj("raw" -> "2/4"), Some(judgeA)).value
    score.withDetails(ujson.Obj("raw" -> "3/4")) shouldBe
      Score.of(0.5, Some(true), Some("close"), ujson.Obj("raw" -> "3/4"), Some(judgeA)).value

    val out = TargetOutput("answer", 120.millis, Set(ModelName("m1")))
    out.withLatency(3.seconds) shouldBe TargetOutput("answer", 3.seconds, Set(ModelName("m1")))
  }
}
