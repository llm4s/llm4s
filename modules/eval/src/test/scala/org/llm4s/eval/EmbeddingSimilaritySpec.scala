package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger

/**
 * `EmbeddingSimilarity` (docs/design/llm4s-eval.md, "Scorers", "Embedding"): the cosine similarity of output and
 * reference, mapped from [-1, 1] to [0, 1] as (cosine + 1) / 2. Expected values are worked by hand from the vectors.
 */
class EmbeddingSimilaritySpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryService.default().value

  private val model = EmbeddingModelConfig(ModelName("Text Embedding/3"), 2)

  /** A provider that embeds each text by looking it up, and fails for one it does not know. */
  final private class Table(vectors: Map[String, Seq[Double]]) extends EmbeddingProvider {
    val calls = new AtomicInteger
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      calls.incrementAndGet()
      request.input.toList.map(t => vectors.get(t).toRight(t)) match {
        case found if found.forall(_.isRight) => Right(EmbeddingResponse(found.collect { case Right(v) => v }))
        case found => Left(ProcessingError("embed", s"unknown text ${found.collectFirst { case Left(t) => t }.get}"))
      }
    }
  }

  private val table = new Table(
    Map(
      "x"     -> Seq(1.0, 0.0),
      "y"     -> Seq(0.0, 1.0),
      "-x"    -> Seq(-1.0, 0.0),
      "x2"    -> Seq(2.0, 0.0),
      "34"    -> Seq(3.0, 4.0),
      "43"    -> Seq(4.0, 3.0),
      "zero"  -> Seq(0.0, 0.0),
      "three" -> Seq(1.0, 0.0, 0.0),
      "11"    -> Seq(1.0, 1.0),
      "big"   -> Seq(1e155, 1e155),
      "-big"  -> Seq(-1e155, -1e155),
      "tiny"  -> Seq(1e-170, 1e-170),
      "nan"   -> Seq(Double.NaN, 1.0),
      "inf"   -> Seq(Double.PositiveInfinity, 1.0)
    )
  )

  private def scorer(passAt: Option[Double] = None, provider: EmbeddingProvider = table) =
    EmbeddingSimilarity[String](EmbeddingClient(provider), model, passAt)

  private def example(reference: Option[String]) = Example[String, String](ExampleId("a"), "q", reference)

  private def score(out: String, ref: String, passAt: Option[Double] = None) =
    scorer(passAt).score(example(Some(ref)), out, CaseContext(ExampleId("a")))

  "EmbeddingSimilarity" should "map the cosine similarity of output and reference to [0, 1]" in {
    score("x", "x").value.value shouldBe 1.0
    score("x", "x2").value.value shouldBe 1.0 // length does not matter
    score("x", "y").value.value shouldBe 0.5
    score("x", "-x").value.value shouldBe 0.0
    score("34", "43").value.value shouldBe 0.98 +- 1e-12 // cosine 24/25
    score("34", "43").value.details("cosine").num shouldBe 0.96 +- 1e-12
  }

  it should "score an output whose embedding is the reference's exactly 1.0, so it passes a passAt of 1.0" in {
    // sqrt(2) * sqrt(2) is 2.0000000000000004: (1, 1) against itself gave a cosine of 0.9999999999999998 and failed
    score("11", "11").value.value shouldBe 1.0
    score("11", "11", passAt = Some(1.0)).value.passed shouldBe Some(true)
  }

  it should "still score vectors whose squared norms multiply past a Double's range" in {
    score("big", "big").value.value shouldBe (1.0 +- 1e-12)
    score("big", "-big").value.value shouldBe (0.0 +- 1e-12)
    score("tiny", "tiny").value.value shouldBe (1.0 +- 1e-12)
  }

  it should "be an error for an embedding with a component that is not finite" in {
    score("nan", "x").left.value.message should include("not finite")
    score("x", "inf").left.value.message should include("not finite")
  }

  it should "set a pass flag only with passAt: passed when the value reaches it" in {
    score("34", "43").value.passed shouldBe None
    score("34", "43", Some(0.98)).value.passed shouldBe Some(true)
    score("34", "43", Some(0.99)).value.passed shouldBe Some(false)
  }

  it should "embed output and reference in one call, recorded in the case meter" in {
    val provider = new Table(Map("x" -> Seq(1.0, 0.0), "y" -> Seq(0.0, 1.0)))
    val meter    = new Meter
    scorer(provider = provider).score(example(Some("y")), "x", CaseContext(ExampleId("a")).withMeter(meter)).value
    provider.calls.get shouldBe 1
    meter.embeddingCalls shouldBe 1
    val failing = new Table(Map.empty)
    scorer(provider = failing)
      .score(example(Some("y")), "x", CaseContext(ExampleId("a")).withMeter(meter))
      .isLeft shouldBe
      true
    meter.embeddingCalls shouldBe 2
  }

  it should "record a provider that throws as a failed embedding call, and return a Left" in {
    val throwing = new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = throw new IllegalStateException("socket")
    }
    val meter = new Meter
    scorer(provider = throwing)
      .score(example(Some("y")), "x", CaseContext(ExampleId("a")).withMeter(meter))
      .left
      .value
      .message should include("socket")
    meter.embeddingCalls shouldBe 1
  }

  it should "be an error, not a zero, for no reference, a zero vector, mismatched lengths or a failed call" in {
    scorer().score(example(None), "x", CaseContext(ExampleId("a"))).isLeft shouldBe true
    score("zero", "x").isLeft shouldBe true
    score("three", "x").isLeft shouldBe true
    score("unknown", "x").isLeft shouldBe true
  }

  it should "be an error for a passAt outside [0, 1]" in {
    score("x", "x", Some(1.5)).isLeft shouldBe true
    score("x", "x", Some(-0.1)).isLeft shouldBe true
  }

  // The version is "1-" and the first 8 hex digits of the sha-256 of the canonical
  // {"dimensions","model","passAt"} (Python's hashlib), so another model or threshold is another fingerprint.
  it should "be named embedding.<model>, kind Embedding, its version pinning model, dimensions and passAt" in {
    val s = scorer(Some(0.9))
    s.name shouldBe "embedding.text_embedding_3"
    s.kind shouldBe ScorerKind.Embedding
    s.fingerprint shouldBe ScorerFingerprint("embedding.text_embedding_3", "1-2451206d")
    scorer().fingerprint.version shouldBe "1-89142b37"
    s.named("sim").fingerprint shouldBe ScorerFingerprint("sim", "1-2451206d")
  }
}
