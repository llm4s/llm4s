package org.llm4s.rag.evaluation

import org.llm4s.error.CancelledError
import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.eval.{ CaseContext, Eval, Meter, ScorerKind }
import org.llm4s.rag.evaluation.metrics.{ ContextPrecision, ContextRecall, Faithfulness }
import org.llm4s.testutil.MockLLMClients
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import java.util.concurrent.{ CountDownLatch, TimeUnit }

/**
 * `RagasScorer` (docs/design/llm4s-eval.md, "RAG metrics"): a RAGAS metric as a scorer. Invariant 1: a metric that
 * fails, in any way, is a scoring error, never a zero and never a pass (#3017).
 */
class RagasScorerSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val paris = "Paris is the capital of France."

  private def example(question: String = "What is the capital of France?", reference: Option[String] = None) =
    Example[String, String](ExampleId("q1"), question, reference)

  private def context = CaseContext(ExampleId("q1"))

  /** A metric that answers what `f` says and counts its calls. */
  final private class Fixed(
    val name: String = "fixed",
    val requiredInputs: Set[RequiredInput] = Set(RequiredInput.Question, RequiredInput.Answer),
    f: EvalSample => Result[MetricResult]
  ) extends RAGASMetric {
    val calls               = new AtomicInteger
    val seen                = new AtomicReference[Option[EvalSample]](None)
    def description: String = "a fixed metric"
    def evaluate(sample: EvalSample): Result[MetricResult] = {
      calls.incrementAndGet()
      seen.set(Some(sample))
      f(sample)
    }
  }

  private def scoring(metric: RAGASMetric, output: RagOutput, ex: Example[String, String] = example()) =
    RagasScorer(metric).score(ex, output, context)

  "RagasScorer" should "turn a metric's result into a score with the metric's value and details, and no pass flag" in {
    val metric =
      new Fixed(f = _ => MetricResult.of("fixed", 0.75, Map("totalClaims" -> 4, "reason" -> "three of four")))
    val score = scoring(metric, RagOutput(paris, Seq(paris))).value
    score.value shouldBe 0.75
    score.passed shouldBe None
    score.reason shouldBe Some("three of four")
    score.details("totalClaims").num shouldBe 4
    score.details("metric").str shouldBe "fixed"
  }

  it should "build the sample from the question, the answer, the contexts and the reference" in {
    val metric = new Fixed(f = _ => MetricResult.of("fixed", 1.0))
    scoring(metric, RagOutput(paris, Seq("c1", "c2")), example(reference = Some("Paris"))).value
    val sample = metric.seen.get.get
    sample.question shouldBe "What is the capital of France?"
    sample.answer shouldBe paris
    sample.contexts shouldBe Seq("c1", "c2")
    sample.groundTruth shouldBe Some("Paris")
  }

  it should "score a real RAGAS metric (Faithfulness on a scripted judge)" in {
    val judge = new MockLLMClients.MultiResponseMock(
      Seq(
        """["Paris is the capital of France", "Paris has 10 million people"]""",
        """[{"claim": "Paris is the capital of France", "supported": true},
          | {"claim": "Paris has 10 million people", "supported": false}]""".stripMargin
      )
    )
    val score =
      scoring(Faithfulness(judge), RagOutput("Paris is the capital and has 10 million people.", Seq(paris))).value
    score.value shouldBe 0.5
    score.details("totalClaims").num shouldBe 2
  }

  // Invariant 1, every error kind
  it should "make a metric's Left a scoring error, not a zero" in {
    val metric = new Fixed(f = _ => Left(EvaluationError("the judge said nothing useful")))
    scoring(metric, RagOutput(paris, Seq(paris))).left.value.message should include("the judge said nothing useful")
  }

  it should "make a metric that throws a scoring error, not an exception" in {
    val metric = new Fixed(f = _ => throw new IllegalStateException("boom"))
    scoring(metric, RagOutput(paris, Seq(paris))).left.value.message should include("boom")
  }

  it should "make a NaN score a scoring error" in {
    val metric = new Fixed(f = _ => MetricResult.of("fixed", Double.NaN))
    scoring(metric, RagOutput(paris, Seq(paris))).isLeft shouldBe true
  }

  it should "make a score outside [0, 1] a scoring error, whether the metric returns or throws it" in {
    val returned = new Fixed(f = _ => MetricResult.of("fixed", 1.5))
    scoring(returned, RagOutput(paris, Seq(paris))).isLeft shouldBe true
    val thrown = new Fixed(f = _ => Right(MetricResult("fixed", -0.1)))
    scoring(thrown, RagOutput(paris, Seq(paris))).isLeft shouldBe true
  }

  it should "make a judge's failed call a scoring error" in {
    val faithfulness = Faithfulness(new MockLLMClients.FailingMock("judge is down"))
    scoring(faithfulness, RagOutput(paris, Seq(paris))).left.value.message should include("judge is down")
  }

  it should "make a metric that does not apply (no claim to verify) a scoring error, not a pass" in {
    val faithfulness = Faithfulness(new MockLLMClients.SimpleMock("[]"))
    scoring(faithfulness, RagOutput("I do not know.", Seq(paris))).isLeft shouldBe true
  }

  it should "make an empty answer a scoring error, without calling the metric" in {
    val metric = new Fixed(f = _ => MetricResult.of("fixed", 1.0))
    scoring(metric, RagOutput("", Seq(paris))).isLeft shouldBe true
    metric.calls.get shouldBe 0
  }

  // Faithfulness scores a blank answer 1.0 ("no claims to verify"): through the scorer it must not pass.
  it should "make a blank answer a scoring error, not Faithfulness's 1.0" in {
    val judge = new MockLLMClients.SimpleMock("[]")
    scoring(Faithfulness(judge), RagOutput("   ", Seq(paris))).isLeft shouldBe true
  }

  it should "make an empty or blank question a scoring error, without calling the metric" in {
    val metric = new Fixed(f = _ => MetricResult.of("fixed", 1.0))
    scoring(metric, RagOutput(paris, Seq(paris)), example(question = "")).isLeft shouldBe true
    scoring(metric, RagOutput(paris, Seq(paris)), example(question = "  ")).isLeft shouldBe true
    metric.calls.get shouldBe 0
  }

  it should "make a metric that needs ground truth a scoring error on a case with no reference, with no judge call" in {
    val meter  = new Meter
    val judge  = Eval.meter(new MockLLMClients.SimpleMock("""{"relevant": true}"""), meter)
    val result = scoring(ContextPrecision(judge), RagOutput(paris, Seq(paris)), example(reference = None))
    result.left.value.message should include("reference")
    meter.calls shouldBe 0
    val recall = scoring(ContextRecall(judge), RagOutput(paris, Seq(paris)), example(reference = None))
    recall.isLeft shouldBe true
    meter.calls shouldBe 0
  }

  // ContextPrecision scores a blank ground truth 0.0: through the scorer a blank reference is no reference.
  it should "make a metric that needs ground truth a scoring error on a blank reference, not ContextPrecision's 0.0" in {
    val meter = new Meter
    val judge = Eval.meter(new MockLLMClients.SimpleMock("""{"relevant": true}"""), meter)
    scoring(ContextPrecision(judge), RagOutput(paris, Seq(paris)), example(reference = Some("  "))).isLeft shouldBe true
    meter.calls shouldBe 0
  }

  it should "make missing contexts (null) a scoring error, without calling the metric" in {
    val metric = new Fixed(f = _ => MetricResult.of("fixed", 1.0))
    scoring(metric, RagOutput(paris, null)).isLeft shouldBe true
    metric.calls.get shouldBe 0
  }

  // Invariant 4: an interrupt is a cancellation, with the flag kept, never swallowed into a score
  it should "return a CancelledError and keep the interrupt flag when the metric is interrupted" in {
    val started = new CountDownLatch(1)
    val metric = new Fixed(f = _ => {
      started.countDown()
      Thread.sleep(30000)
      MetricResult.of("fixed", 1.0)
    })
    val result    = new AtomicReference[Option[Result[org.llm4s.eval.Score]]](None)
    val flagAfter = new AtomicReference[Option[Boolean]](None)
    val worker = new Thread(() => {
      result.set(Some(scoring(metric, RagOutput(paris, Seq(paris)))))
      flagAfter.set(Some(Thread.currentThread().isInterrupted))
    })
    worker.start()
    started.await(10, TimeUnit.SECONDS) shouldBe true
    worker.interrupt()
    worker.join(10000)
    worker.isAlive shouldBe false
    result.get.get.left.value shouldBe a[CancelledError]
    flagAfter.get shouldBe Some(true)
  }

  it should "make a metric's Left while the thread is interrupted a CancelledError" in {
    val metric = new Fixed(f = _ => {
      Thread.currentThread().interrupt()
      Left(EvaluationError("the call was cut short"))
    })
    val result = scoring(metric, RagOutput(paris, Seq(paris)))
    val flag   = Thread.interrupted() // clears the flag for the rest of the suite
    flag shouldBe true
    result.left.value shouldBe a[CancelledError]
  }

  it should "be named ragas.<metric>, sanitised, with a stable version that changes with the metric's class" in {
    val a = RagasScorer(new Fixed(name = "Answer Relevancy!", f = _ => MetricResult.of("x", 1.0)))
    a.name shouldBe "ragas.answer_relevancy_"
    a.fingerprint.name shouldBe a.name
    a.kind shouldBe ScorerKind.Judge
    val judge = new MockLLMClients.SimpleMock("[]")
    val f1    = RagasScorer(Faithfulness(judge))
    val f2    = RagasScorer(Faithfulness(judge))
    f1.name shouldBe "ragas.faithfulness"
    f1.fingerprint shouldBe f2.fingerprint
    RagasScorer(ContextPrecision(judge)).fingerprint.version should not be f1.fingerprint.version
  }

  it should "rename with named, fingerprint included" in {
    val renamed = RagasScorer(Faithfulness(new MockLLMClients.SimpleMock("[]"))).named("faith.v2")
    renamed.name shouldBe "faith.v2"
    renamed.fingerprint.name shouldBe "faith.v2"
  }

  // Review B1 (2026-12-13): every RAGAS scorer is a judge, so a judge's error blocks a baseline whichever overload made
  // it. The one-argument form names the model "unspecified".
  it should "pin a judge in both forms: the given model, or \"unspecified\", with the metric's descriptor hash" in {
    val judge  = new MockLLMClients.SimpleMock("[]")
    val bare   = RagasScorer(Faithfulness(judge)).fingerprint.judge.get
    val pinned = RagasScorer(Faithfulness(judge), ModelName("gpt-judge")).fingerprint.judge.get
    bare.model shouldBe ModelName("unspecified")
    pinned.model shouldBe ModelName("gpt-judge")
    bare.rubricHash shouldBe pinned.rubricHash
    RagasScorer(ContextPrecision(judge), ModelName("gpt-judge")).fingerprint.judge.get.rubricHash should not be
      pinned.rubricHash
  }

  // Review B2: Faithfulness returns a Right marked partial when a claim batch failed; a score covers every unit or is
  // an error.
  it should "make a partial Faithfulness result (a claim batch failed) a scoring error naming the unverified claims" in {
    val judge = RagEvalFixtures.inTurn(
      Right("""["Paris is the capital of France", "Paris has 10 million people"]"""),
      Right("""[{"claim": "Paris is the capital of France", "supported": true}]"""),
      Left(org.llm4s.error.NetworkError("judge dropped the call", None, "test"))
    )
    val result = scoring(
      new Faithfulness(judge, batchSize = 1),
      RagOutput("Paris is the capital, 10 million live there.", Seq(paris))
    )
    judge.calls.get shouldBe 3
    result.left.value.message should include("1 of 2")
  }

  it should "make a Faithfulness reply with a row missing (a claim left unjudged) a scoring error" in {
    val judge = RagEvalFixtures.inTurn(
      Right("""["Paris is the capital of France", "Paris has 10 million people"]"""),
      Right("""[{"claim": "Paris is the capital of France", "supported": true}]""")
    )
    scoring(Faithfulness(judge), RagOutput("Paris is the capital, 10 million live there.", Seq(paris))).isLeft shouldBe
      true
  }

  // the reviewer's suspicion: an interrupt after one batch succeeded must be a cancellation, not a partial anything
  it should "make an interrupt after one claim batch succeeded a CancelledError with the flag set" in {
    val judge = new RagEvalFixtures.ScriptedJudge((n, _) =>
      n match {
        case 0 => Right("""["Paris is the capital of France", "Paris has 10 million people"]""")
        case 1 => Right("""[{"claim": "Paris is the capital of France", "supported": true}]""")
        case _ =>
          Thread.currentThread().interrupt() // as an HTTP client does when its call is interrupted
          Left(org.llm4s.error.NetworkError("interrupted", None, "test"))
      }
    )
    val result = scoring(
      new Faithfulness(judge, batchSize = 1),
      RagOutput("Paris is the capital, 10 million live there.", Seq(paris))
    )
    Thread.interrupted() shouldBe true
    result.left.value shouldBe a[CancelledError]
  }

  // Review W1: a result over zero judged units is no score
  it should "make ContextRecall over zero facts extracted from a non-blank ground truth a scoring error, not 1.0" in {
    val result = scoring(
      ContextRecall(new MockLLMClients.SimpleMock("[]")),
      RagOutput(paris, Seq(paris)),
      example(reference = Some("Paris is the capital of France."))
    )
    result.isLeft shouldBe true
  }

  it should "make ContextRecall with fewer attributions than facts (a fact left unjudged) a scoring error" in {
    val judge = RagEvalFixtures.inTurn(
      Right("""["Paris is the capital", "France is in Europe"]"""),
      Right("""[{"fact": "Paris is the capital", "covered": true, "source": 1}]""")
    )
    scoring(
      ContextRecall(judge),
      RagOutput(paris, Seq(paris)),
      example(reference = Some("Paris; Europe."))
    ).isLeft shouldBe
      true
  }

  it should "make AnswerRelevancy over zero generated questions a scoring error, not 0.0" in {
    given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
    val embedder = org.llm4s.llmconnect.EmbeddingClient(new org.llm4s.llmconnect.provider.EmbeddingProvider {
      def embed(request: org.llm4s.llmconnect.model.EmbeddingRequest) =
        Right(org.llm4s.llmconnect.model.EmbeddingResponse(embeddings = request.input.map(_ => Seq(1.0, 0.0, 0.0))))
    })
    val metric = org.llm4s.rag.evaluation.metrics.AnswerRelevancy(
      new MockLLMClients.SimpleMock("[]"),
      embedder,
      org.llm4s.llmconnect.config.EmbeddingModelConfig(ModelName("e"), 3)
    )
    scoring(metric, RagOutput(paris, Seq(paris))).isLeft shouldBe true
  }

  it should "make ContextPrecision over zero contexts judged a scoring error, through a metric reporting totalContexts 0" in {
    val metric = new Fixed(
      name = "context_precision_like",
      f = _ =>
        MetricResult.of(
          "context_precision_like",
          0.0,
          Map("totalContexts" -> 0, "relevancePerPosition" -> Seq.empty[Double])
        )
    )
    scoring(metric, RagOutput(paris, Seq(paris))).isLeft shouldBe true
  }

  it should "keep a ContextPrecision score over every context judged, and a ContextRecall one over every fact" in {
    val precision = ContextPrecision(new MockLLMClients.SimpleMock("""[{"index": 0, "relevant": true}]"""))
    scoring(precision, RagOutput(paris, Seq(paris)), example(reference = Some("Paris"))).isRight shouldBe true
    val recall = ContextRecall(
      RagEvalFixtures.inTurn(
        Right("""["Paris is the capital"]"""),
        Right("""[{"fact": "Paris is the capital", "covered": true, "source": 1}]""")
      )
    )
    scoring(
      recall,
      RagOutput(paris, Seq(paris)),
      example(reference = Some("Paris is the capital."))
    ).value.value shouldBe 1.0
  }

  // A pipeline that retrieved nothing is a determined result (#3017): no unit to judge, and the context metrics say 0
  it should "keep ContextRecall's 0.0 for a pipeline that retrieved nothing, with no judge call" in {
    val judge = RagEvalFixtures.inTurn(Right("[]"))
    scoring(
      ContextRecall(judge),
      RagOutput(paris, Seq.empty),
      example(reference = Some("Paris."))
    ).value.value shouldBe 0.0
    judge.calls.get shouldBe 0
  }
}
