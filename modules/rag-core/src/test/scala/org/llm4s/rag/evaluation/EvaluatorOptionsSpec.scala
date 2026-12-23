package org.llm4s.rag.evaluation

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.rag.evaluation.metrics.{ ContextPrecision, Faithfulness }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * #3018: `EvaluatorOptions` is read. Evaluation runs concurrently only when asked, never above `maxConcurrency`; a
 * metric that outlasts `timeout` is a recorded failure; and the judges ask for structured output, falling back to a
 * plain call when the client refuses it.
 */
class EvaluatorOptionsSpec extends AnyFlatSpec with Matchers with EitherValues {
  private given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  /** Counts the metrics running at once; each waits at `gate` (if any) until `gate` opens. */
  final private class Concurrency(gate: Option[CountDownLatch]) {
    val running = new AtomicInteger(0)
    val peak    = new AtomicInteger(0)
    def enter(): Unit = {
      peak.accumulateAndGet(running.incrementAndGet(), math.max): Unit
      gate.foreach { g =>
        g.countDown()
        g.await(10, TimeUnit.SECONDS): Unit
      }
    }
    def exit(): Unit = running.decrementAndGet(): Unit
  }

  final private class CountingMetric(val name: String, concurrency: Concurrency, score: EvalSample => Double)
      extends RAGASMetric {
    override val description: String                = name
    override val requiredInputs: Set[RequiredInput] = Set(RequiredInput.Question)
    override def evaluate(sample: EvalSample): Result[MetricResult] = {
      concurrency.enter()
      val result = MetricResult.of(name, score(sample))
      concurrency.exit()
      result
    }
  }

  /** Blocks until interrupted, recording that it was. */
  final private class HangingMetric extends RAGASMetric {
    val interrupted                                 = new CountDownLatch(1)
    override val name: String                       = "hanging"
    override val description: String                = name
    override val requiredInputs: Set[RequiredInput] = Set(RequiredInput.Question)
    override def evaluate(sample: EvalSample): Result[MetricResult] = {
      val never = new CountDownLatch(1)
      org.llm4s.error.CancelledError.catchInterrupt(never.await()).left.foreach(_ => interrupted.countDown())
      MetricResult.of(name, 1.0)
    }
  }

  final private class NoEmbeddings extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map(_ => Seq(1.0, 0.0))))
  }

  /** Records each call's response format; refuses a JSON schema with a `ValidationError` while `refuseSchema`. */
  final private class RecordingJudge(refuseSchema: Boolean, reply: String => String) extends LLMClient {
    val formats = new ConcurrentLinkedQueue[Option[ResponseFormat]]()
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      formats.add(options.responseFormat)
      val system = conversation.messages.collectFirst { case m: SystemMessage => m.content }.getOrElse("")
      options.responseFormat match {
        case Some(_: ResponseFormat.JsonSchema) if refuseSchema =>
          Left(ValidationError("Structured output (JSON schema) not supported for model judge", "options"))
        case _ =>
          Right(Completion("id", Instant.EPOCH, ModelName("judge"), AssistantMessage(text = Some(reply(system)))))
      }
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 512
  }

  private val embeddings = EmbeddingClient(new NoEmbeddings)
  private val embedModel = EmbeddingModelConfig(ModelName("e"), 2)
  private val unusedLLM  = new RecordingJudge(refuseSchema = false, _ => "[]")

  private def evaluator(metrics: Seq[RAGASMetric], options: EvaluatorOptions) =
    new RAGASEvaluator(unusedLLM, embeddings, embedModel, metrics, options)

  private val samples = (1 to 6).map(i => EvalSample(s"Question $i?", s"Answer $i.", Seq("ctx")))

  "EvaluatorOptions" should "default to sequential evaluation with a timeout per metric" in {
    EvaluatorOptions() shouldBe EvaluatorOptions(parallelEvaluation = false, maxConcurrency = 4, timeout = 2.minutes)
  }

  "RAGASEvaluator.evaluateBatch" should "evaluate one sample at a time by default" in {
    val concurrency = new Concurrency(None)
    val summary =
      evaluator(Seq(new CountingMetric("m", concurrency, _ => 0.5)), EvaluatorOptions()).evaluateBatch(samples)
    summary.value.sampleCount shouldBe 6
    concurrency.peak.get shouldBe 1
  }

  it should "evaluate samples concurrently with parallelEvaluation, never more than maxConcurrency at once" in {
    // the first two samples wait for each other: they pass only if two run at once
    val concurrency = new Concurrency(Some(new CountDownLatch(2)))
    val scores      = samples.map(s => s -> s.question.filter(_.isDigit).toInt / 10.0).toMap
    val options     = EvaluatorOptions(parallelEvaluation = true, maxConcurrency = 2, timeout = 30.seconds)
    val summary     = evaluator(Seq(new CountingMetric("m", concurrency, scores)), options).evaluateBatch(samples).value

    concurrency.peak.get shouldBe 2
    summary.failures shouldBe empty
    // in the order of the samples, whatever order they finished in
    summary.results.map(_.sample) shouldBe samples
    summary.results.map(_.ragasScore) shouldBe samples.map(scores)
  }

  "RAGASEvaluator.evaluate" should "run a sample's metrics concurrently with parallelEvaluation" in {
    val concurrency = new Concurrency(Some(new CountDownLatch(2)))
    val metrics     = Seq("a", "b").map(n => new CountingMetric(n, concurrency, _ => 1.0))
    val options     = EvaluatorOptions(parallelEvaluation = true, maxConcurrency = 2, timeout = 30.seconds)
    val result      = evaluator(metrics, options).evaluate(samples.head).value

    concurrency.peak.get shouldBe 2
    result.metrics.map(_.metricName) shouldBe Seq("a", "b")
  }

  it should "record a metric that outlasts the timeout as failed, interrupt it, and keep the other scores" in {
    val hanging = new HangingMetric
    val metrics = Seq(new CountingMetric("quick", new Concurrency(None), _ => 0.75), hanging)
    val result  = evaluator(metrics, EvaluatorOptions(timeout = 50.millis)).evaluate(samples.head).value

    result.metrics.map(_.metricName) shouldBe Seq("quick")
    result.ragasScore shouldBe 0.75
    result.failedMetrics("hanging").code shouldBe Some(EvaluationError.TimedOut)
    result.failedMetrics("hanging").message should include("50 ms")
    hanging.interrupted.await(10, TimeUnit.SECONDS) shouldBe true
  }

  it should "fail a batch whose every sample timed out with the timeout's error" in {
    val hanging = new HangingMetric
    val summary = evaluator(Seq(hanging), EvaluatorOptions(timeout = 20.millis)).evaluateBatch(samples.take(1))
    summary.left.value.code shouldBe Some(EvaluationError.TimedOut)
  }

  it should "refuse options it cannot run with" in {
    val metric = Seq(new CountingMetric("m", new Concurrency(None), _ => 1.0))
    evaluator(metric, EvaluatorOptions(maxConcurrency = 0)).evaluate(samples.head).left.value.message should include(
      "maxConcurrency"
    )
    evaluator(metric, EvaluatorOptions(timeout = Duration.Zero))
      .evaluateBatch(samples)
      .left
      .value
      .message should include(
      "timeout"
    )
  }

  /** On its first call interrupts `caller`, then waits until it is interrupted itself; counts every call. */
  final private class InterruptingMetric(val name: String, caller: () => Thread) extends RAGASMetric {
    val calls                                       = new AtomicInteger(0)
    val interrupted                                 = new CountDownLatch(1)
    override val description: String                = name
    override val requiredInputs: Set[RequiredInput] = Set(RequiredInput.Question)
    override def evaluate(sample: EvalSample): Result[MetricResult] = {
      if (calls.incrementAndGet() == 1) caller().interrupt()
      org.llm4s.error.CancelledError
        .catchInterrupt(new CountDownLatch(1).await(10, TimeUnit.SECONDS))
        .left
        .foreach(_ => interrupted.countDown())
      MetricResult.of(name, 1.0)
    }
  }

  "An interrupt of the caller" should "cancel a sample's evaluation: no further metric, and a Left, not a partial score" in {
    val caller  = Thread.currentThread()
    val first   = new InterruptingMetric("first", () => caller)
    val counter = new Concurrency(None)
    val second  = new CountingMetric("second", counter, _ => 1.0)
    val result  = evaluator(Seq(first, second), EvaluatorOptions()).evaluate(samples.head)
    Thread.interrupted() shouldBe true
    result.left.value shouldBe a[org.llm4s.error.CancelledError]
    counter.peak.get shouldBe 0
    first.interrupted.await(10, TimeUnit.SECONDS) shouldBe true
  }

  it should "stop a sequential batch after the sample it interrupted" in {
    val caller = Thread.currentThread()
    val metric = new InterruptingMetric("m", () => caller)
    val result = evaluator(Seq(metric), EvaluatorOptions()).evaluateBatch(samples)
    Thread.interrupted() shouldBe true
    result.left.value shouldBe a[org.llm4s.error.CancelledError]
    metric.calls.get shouldBe 1
  }

  it should "stop a parallel batch: queued samples never start and those in flight are interrupted" in {
    val callerRef = new java.util.concurrent.atomic.AtomicReference[Thread]()
    val metric    = new InterruptingMetric("m", () => callerRef.get)
    val options   = EvaluatorOptions(parallelEvaluation = true, maxConcurrency = 2, timeout = 30.seconds)
    val outcome   = new java.util.concurrent.atomic.AtomicReference[Result[EvalSummary]]()
    val caller =
      Thread.ofPlatform().unstarted(() => outcome.set(evaluator(Seq(metric), options).evaluateBatch(samples)))
    callerRef.set(caller)
    caller.start()
    caller.join(10000)
    caller.isAlive shouldBe false
    outcome.get.left.value shouldBe a[org.llm4s.error.CancelledError]
    // at most the two the pool had started; each is interrupted, not left waiting
    metric.calls.get should be <= 2
    metric.interrupted.await(10, TimeUnit.SECONDS) shouldBe true
  }

  it should "leave a timed-out metric a recorded failure, not a cancellation" in {
    val result = evaluator(
      Seq(new HangingMetric, new CountingMetric("quick", new Concurrency(None), _ => 0.5)),
      EvaluatorOptions(timeout = 20.millis)
    )
      .evaluate(samples.head)
    result.value.failedMetrics("hanging").code shouldBe Some(EvaluationError.TimedOut)
    Thread.currentThread().isInterrupted shouldBe false
  }

  "The judges" should "ask for a strict JSON schema, and read the object it returns (#3018)" in {
    val judge = new RecordingJudge(
      refuseSchema = false,
      system =>
        if (system.contains("breaking down text")) """{"claims": ["Paris is in France"]}"""
        else """{"verifications": [{"claim": "Paris is in France", "supported": true, "evidence": null}]}"""
    )
    val sample = EvalSample("Where is Paris?", "Paris is in France.", Seq("Paris is the capital of France."))
    Faithfulness(judge).evaluate(sample).value.score shouldBe 1.0

    val formats = judge.formats.asScala.toSeq
    formats should have size 2
    val schemas = formats.collect { case Some(s: ResponseFormat.JsonSchema) => s }
    schemas.map(_.name) shouldBe Seq("ragas_claims", "ragas_verifications")
    schemas.foreach(_.strict shouldBe true)
    schemas.head.schema("required") shouldBe ujson.Arr("claims")
    schemas(1).schema("properties")("verifications")("items")("required") shouldBe
      ujson.Arr("claim", "supported", "evidence")
  }

  it should "ask again without the format when the client refuses it, and read a bare array" in {
    val judge  = new RecordingJudge(refuseSchema = true, _ => """[{"index": 0, "relevant": true}]""")
    val sample = EvalSample("Where is Paris?", "Paris.", Seq("Paris is in France."), Some("France"))
    ContextPrecision(judge).evaluate(sample).value.score shouldBe 1.0
    judge.formats.asScala.toSeq.map(_.map(_.getClass.getSimpleName)) shouldBe Seq(Some("JsonSchema"), None)
  }

  "Judge.readArray" should "read the named field, a bare array, a fenced reply, or an array in prose" in {
    Judge.readArray("""{"facts": ["a", "b"]}""", "facts").value.map(_.str) shouldBe Seq("a", "b")
    Judge.readArray("""["a"]""", "facts").value.map(_.str) shouldBe Seq("a")
    Judge.readArray("```json\n{\"facts\": [\"a\"]}\n```", "facts").value.map(_.str) shouldBe Seq("a")
    Judge.readArray("""Here you go: ["a", "b"] - done""", "facts").value.map(_.str) shouldBe Seq("a", "b")
    Judge.readArray("no json", "facts").isLeft shouldBe true
  }
}
