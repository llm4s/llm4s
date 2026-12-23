package org.llm4s.rag.evaluation

import org.llm4s.error.NetworkError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.eval.{ Eval, EvalOptions, Meter, RunOutcome }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, EmbeddingRequest, EmbeddingResponse, UserMessage }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.evaluation.metrics.{ ContextRecall, Faithfulness }
import org.llm4s.rag.{ RAG, RAGConfig }
import org.llm4s.testutil.MockLLMClients
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * `RagTarget` and `RagasScorer` under `Eval.run`: the record, the run meter (invariant 3), order and timeouts
 * (invariant 4), and errors kept out of the mean (invariants 1 and 2).
 */
class RagEvalRunSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val paris = "Paris is the capital of France."

  private def dataset(cases: (String, String, Option[String])*): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("rag"),
      name = "rag",
      description = "",
      examples = cases.toList.map { case (id, q, ref) => Example[String, String](ExampleId(id), q, ref) },
      createdAt = Instant.EPOCH
    )

  private val claims  = """["Paris is the capital of France"]"""
  private val verdict = """[{"claim": "Paris is the capital of France", "supported": true}]"""

  /** A Faithfulness judge that answers every case's two calls (claims, then their verification). */
  private def faithfulJudge = new MockLLMClients.MultiResponseMock(Seq(claims, verdict))

  // Invariant 3: the pipeline's and the RAGAS judge's calls are in the run meter, so maxCalls counts them.
  "A RAG evaluation" should "count the pipeline's and the RAGAS judge's calls in the run meter, so maxCalls stops it" in {
    val meter    = new Meter
    val pipeline = Eval.meter(new MockLLMClients.SimpleMock(paris), meter)
    val target = RagTarget.of("rag", "1") { q =>
      pipeline
        .complete(Conversation(Seq(UserMessage(q))), CompletionOptions())
        .map(c => RagOutput(c.content, Seq(paris)))
    }
    val scorer = RagasScorer(Faithfulness(Eval.meter(faithfulJudge, meter)))
    val run = Eval
      .run(
        dataset(("a", "q a?", None), ("b", "q b?", None), ("c", "q c?", None), ("d", "q d?", None)),
        target,
        Seq(scorer),
        EvalOptions().withConcurrency(1).withMeter(meter).withMaxCalls(6L)
      )
      .value
    // each case makes 3 calls: the answer, the claims and their verification; 6 are reached after two cases
    run.header.outcome shouldBe RunOutcome.Partial("maxCalls 6 reached")
    run.cost.calls shouldBe 6
    run.cases.map(_.exampleId.value) shouldBe Vector("a", "b", "c", "d")
    run.cases.drop(2).flatMap(_.error) shouldBe Vector("not run: maxCalls 6 reached", "not run: maxCalls 6 reached")
    run.metric("ragas.faithfulness").get.mean shouldBe Some(1.0)
    run.metric("ragas.faithfulness").get.n shouldBe 2
  }

  it should "count a real RAG pipeline's embedding and answer calls in the run meter" in {
    val meter    = new Meter
    val embedded = new AtomicInteger
    val provider = new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
        embedded.incrementAndGet()
        Right(EmbeddingResponse(embeddings = request.input.map(t => Seq(1.0, (t.length % 7).toDouble, 0.5))))
      }
    }
    val config = RAGConfig.default.copy(llmClient = Some(Eval.meter(new MockLLMClients.SimpleMock(paris), meter)))
    val rag    = RAG.buildWithClient(config, EmbeddingClient(Eval.meter(provider, meter))).value
    rag.ingestText(paris, "doc-1").value should be > 0
    val before = (meter.calls, meter.embeddingCalls)
    val run = Eval
      .run(
        dataset(("a", "What is the capital of France?", None), ("b", "Which city is the capital?", None)),
        RagTarget("rag", "1", rag),
        Seq(RagasScorer(Faithfulness(Eval.meter(faithfulJudge, meter)))),
        EvalOptions().withConcurrency(1).withMeter(meter)
      )
      .value
    run.cases.flatMap(_.error) shouldBe Vector.empty
    run.cases.head.outputs.head("answer").str shouldBe paris
    run.cases.head.outputs.head("contexts").arr.map(_.str) should contain(paris)
    // per case: one query embedding, one answer, two judge calls
    (meter.calls - before._1) shouldBe 6
    (meter.embeddingCalls - before._2) shouldBe 2
    run.cost.calls shouldBe meter.calls
  }

  // Invariant 1 in the record: an error is counted under errors and left out of the mean
  it should "count a RAGAS error under errors, out of the mean, and never as a zero" in {
    val recall  = RagasScorer(ContextRecall(new MockLLMClients.SimpleMock("""["Paris is the capital"]""")))
    val target  = RagTarget.of("rag", "1")(_ => Right(RagOutput(paris, Seq(paris))))
    val failing = RagasScorer(Faithfulness(new MockLLMClients.FailingMock("judge down"))).named("ragas.down")
    val run = Eval
      .run(dataset(("a", "q?", None), ("b", "q?", None)), target, Seq(recall, failing))
      .value
    // no case has a reference, so context recall cannot apply: every case is an error
    run.metric(recall.name).get.errors shouldBe 2
    run.metric(recall.name).get.n shouldBe 0
    run.metric(recall.name).get.mean shouldBe None
    run.metric("ragas.down").get.errors shouldBe 2
    run.metric("ragas.down").get.mean shouldBe None
    run.cases.head.scores("ragas.down").head.left.value should include("judge down")
  }

  // Invariant 2 in the record: a failed pipeline or no answer is missing, not scored
  it should "record a failed pipeline and an empty answer as the case's error, missing for every metric" in {
    val metricCalls = new AtomicInteger
    val counting = new RAGASMetric {
      def name                    = "counting"
      def description             = "counts"
      def requiredInputs          = Set(RequiredInput.Question, RequiredInput.Answer)
      def evaluate(s: EvalSample) = { metricCalls.incrementAndGet(); MetricResult.of(name, 1.0) }
    }
    val target = RagTarget.of("rag", "1") {
      case "fail"  => Left(NetworkError("store down", None, "test"))
      case "empty" => Right(RagOutput("", Seq(paris)))
      case _       => Right(RagOutput(paris, Seq(paris)))
    }
    val run = Eval
      .run(dataset(("a", "fail", None), ("b", "empty", None), ("c", "ok", None)), target, Seq(RagasScorer(counting)))
      .value
    run.cases(0).error.get should include("store down")
    run.cases(1).error shouldBe defined
    run.cases(1).outputs shouldBe Vector.empty
    run.metric("ragas.counting").get.missing shouldBe 2
    run.metric("ragas.counting").get.n shouldBe 1
    metricCalls.get shouldBe 1
  }

  // Invariant 4: a pipeline past caseTimeout is interrupted and recorded as timed out, its scorer never called
  it should "end a pipeline that runs past caseTimeout with an error and not score it" in {
    val metricCalls = new AtomicInteger
    val counting = new RAGASMetric {
      def name                    = "counting"
      def description             = "counts"
      def requiredInputs          = Set(RequiredInput.Question, RequiredInput.Answer)
      def evaluate(s: EvalSample) = { metricCalls.incrementAndGet(); MetricResult.of(name, 1.0) }
    }
    val target = RagTarget.of("rag", "1") { q =>
      if (q == "slow") Thread.sleep(30000)
      Right(RagOutput(paris, Seq(paris)))
    }
    val started = System.nanoTime()
    val run = Eval
      .run(
        dataset(("a", "slow", None), ("b", "fast", None)),
        target,
        Seq(RagasScorer(counting)),
        EvalOptions().withCaseTimeout(300.millis)
      )
      .value
    (System.nanoTime() - started).nanos should be < 10.seconds
    run.cases.head.error.get should include("timed out")
    run.metric("ragas.counting").get.missing shouldBe 1
    metricCalls.get shouldBe 1
  }

  it should "list the cases in id order, whatever the dataset's order and how long each took" in {
    val target = RagTarget.of("rag", "1") { q =>
      Thread.sleep((q.length % 5) * 20L)
      Right(RagOutput(s"answer $q", Seq.empty))
    }
    val ids = Seq("e", "c", "a", "d", "b")
    val run = Eval
      .run(dataset(ids.map(id => (id, s"q-$id" * (ids.indexOf(id) + 1), None))*), target, Seq.empty, EvalOptions())
      .value
    run.cases.map(_.exampleId.value) shouldBe Vector("a", "b", "c", "d", "e")
  }
}
