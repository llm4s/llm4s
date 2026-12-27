package org.llm4s.rag.benchmark

import org.llm4s.eval.dataset.{ ExampleSelector, InMemoryDatasetStore, JsonSchemaValidator, JsonlCodec }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.evaluation.{ EvalSample, TestDataset }
import org.llm4s.reranker.{ RerankRequest, RerankResponse, RerankResult, Reranker }
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/**
 * #3019 and #3020 on the success path: a reranked experiment reranks, every experiment is judged with the runner's
 * embedding model, timings split retrieval from generation, failures are reported, and datasets keep their ids.
 */
class BenchmarkCorrectnessSpec extends AnyFlatSpec with Matchers {
  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  /** Records the model of every request; fewer vectors than inputs while `short` is set. */
  final private class RecordingEmbeddings(short: Boolean = false) extends EmbeddingProvider {
    val models = new ConcurrentLinkedQueue[String]()
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      models.add(request.model.name.asString)
      val vectors = request.input.map(t => Seq(1.0, (t.length % 5).toDouble, 0.5, 0.25))
      Right(EmbeddingResponse(embeddings = if (short) vectors.drop(1) else vectors))
    }
  }

  /** Answers a RAG question with `answer`, and the judges with JSON that parses. */
  final private class JudgeLLM(answer: () => Result[String]) extends LLMClient {
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val system = conversation.messages.collectFirst { case m: SystemMessage => m.content }.getOrElse("")
      val text =
        if (system.contains("helpful assistant that answers")) answer()
        else if (system.contains("generating questions")) Right("""["What is it?"]""")
        else if (system.contains("breaking down text") || system.contains("extracting factual"))
          Right("""["a fact"]""")
        else if (system.contains("document relevance")) Right("""[{"index":0,"relevant":true}]""")
        else Right("""[{"claim":"a fact","supported":true,"fact":"a fact","covered":true,"source":1}]""")
      text.map(t => Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(text = Some(t))))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 512
  }

  final private class CountingReranker extends Reranker {
    val calls = new AtomicInteger(0)
    override def rerank(request: RerankRequest): Result[RerankResponse] = {
      calls.incrementAndGet()
      Right(RerankResponse(request.documents.indices.reverse.map(i => RerankResult(i, 1.0 / (i + 1), ""))))
    }
  }

  private val dataset = TestDataset(
    "t",
    Seq(
      EvalSample("What is Scala?", "x", Seq("Scala is a language."), Some("A language.")),
      EvalSample("What is Java?", "x", Seq("Java is a language."), Some("A language."))
    )
  )

  private val voyage = EmbeddingModelConfig(ModelName("voyage-3"), 4)

  private def runner(
    embeddings: RecordingEmbeddings,
    llm: LLMClient,
    reranker: Option[Reranker] = None,
    options: BenchmarkRunnerOptions = BenchmarkRunnerOptions()
  ) =
    new BenchmarkRunner(
      llm,
      EmbeddingClient(embeddings),
      _ => Left(org.llm4s.error.ValidationError("provider", "not used")),
      options = options,
      embeddingModelConfig = Some(voyage),
      reranker = reranker
    )

  "BenchmarkRunner" should "send the runner's model for the default embedding config, and judge with it (#3019)" in {
    val embeddings = new RecordingEmbeddings
    val result = runner(embeddings, new JudgeLLM(() => Right("An answer."))).runExperiment(
      RAGExperimentConfig("default"),
      dataset
    )
    result.map(_.success) shouldBe Right(true)
    embeddings.models.asScala.toSet shouldBe Set("voyage-3")
  }

  it should "rerank a useReranker experiment, and time retrieval and generation apart" in {
    val reranker = new CountingReranker
    val result = runner(new RecordingEmbeddings, new JudgeLLM(() => Right("An answer.")), Some(reranker))
      .runExperiment(RAGExperimentConfig("reranked", useReranker = true, topK = 1, rerankTopK = 2), dataset)
      .toOption
      .get
    reranker.calls.get shouldBe dataset.samples.size
    result.getTiming("search").map(_.itemCount) shouldBe Some(2)
    result.getTiming("generation").map(_.itemCount) shouldBe Some(2)
  }

  it should "leave a caller's reranker open across experiments, for its owner to close (#3008)" in {

    /** Refuses to rerank once closed, as a CohereReranker with a closed HTTP client would fail. */
    final class ClosingReranker extends Reranker {
      val calls  = new AtomicInteger(0)
      val closes = new AtomicInteger(0)
      override def rerank(request: RerankRequest): Result[RerankResponse] =
        if (closes.get > 0) Left(org.llm4s.error.ValidationError("reranker", "closed"))
        else {
          calls.incrementAndGet()
          Right(RerankResponse(request.documents.indices.map(i => RerankResult(i, 1.0 / (i + 1), ""))))
        }
      override def close(): Unit = closes.incrementAndGet()
    }
    val reranker = new ClosingReranker
    val r        = runner(new RecordingEmbeddings, new JudgeLLM(() => Right("An answer.")), Some(reranker))
    val configs  = Seq("first", "second").map(n => RAGExperimentConfig(n, useReranker = true, topK = 1, rerankTopK = 2))
    configs.map(c => r.runExperiment(c, dataset).map(_.success)) shouldBe Seq(Right(true), Right(true))
    reranker.calls.get shouldBe 2 * dataset.samples.size
    reranker.closes.get shouldBe 0 // borrowed: the runner never closes it
    reranker.close()
    reranker.closes.get shouldBe 1
  }

  it should "fail an experiment whose every answer failed, and count partial failures (#3017)" in {
    val failing = runner(new RecordingEmbeddings, new JudgeLLM(() => Right("")))
      .runExperiment(RAGExperimentConfig("blank"), dataset)
    failing.isLeft shouldBe true

    val n = new AtomicInteger(0)
    val partial = runner(
      new RecordingEmbeddings,
      new JudgeLLM(() =>
        if (n.getAndIncrement() == 0)
          Left(org.llm4s.error.ServiceError(500, org.llm4s.types.ProviderModelTypes.ProviderId("llm"), "down"))
        else Right("ok")
      )
    ).runExperiment(RAGExperimentConfig("partial"), dataset).toOption.get
    partial.metadata("answer_failures") shouldBe "1"
    partial.queryCount shouldBe 1
  }

  it should "save each experiment's result as it ends, and list a failed one in the Markdown report" in {
    val dir = Files.createTempDirectory("llm4s-bench")
    val suite = BenchmarkSuite(
      "s",
      "d",
      Seq(RAGExperimentConfig("ok"), RAGExperimentConfig("blank-run", topK = 1)),
      "unused"
    )
    val stub = new DatasetManager {
      override def load(path: String, subsetSize: Option[Int], seed: Long): Result[TestDataset] = Right(dataset)
    }
    val answers = new AtomicInteger(0)
    val llm     = new JudgeLLM(() => if (answers.getAndIncrement() < 2) Right("fine") else Right(""))
    val r = new BenchmarkRunner(
      llm,
      EmbeddingClient(new RecordingEmbeddings),
      _ => Left(org.llm4s.error.ValidationError("provider", "not used")),
      stub,
      BenchmarkRunnerOptions(saveIntermediateResults = true, outputDir = dir.toString),
      Some(voyage)
    )
    val results = r.runSuite(suite).toOption.get
    Files.list(dir).iterator().asScala.map(_.getFileName.toString).toSet shouldBe Set("s-ok.json", "s-blank-run.json")
    BenchmarkReport.markdown(results) should include("## Failed Experiments")
    BenchmarkReport.markdown(results) should include("blank-run")
  }

  it should "save what an experiment's score left out: answer failures, sample count and a partial flag" in {
    val dir     = Files.createTempDirectory("llm4s-bench-partial")
    val ten     = TestDataset("ten", (1 to 10).map(i => EvalSample(s"Question $i?", "x", Seq(s"Fact $i."), Some("A."))))
    val answers = new AtomicInteger(0)
    val llm = new JudgeLLM(() =>
      if (answers.getAndIncrement() < 9) Left(org.llm4s.error.ServiceError(500, ProviderId("llm"), "down"))
      else Right("fine")
    )
    val stub = new DatasetManager {
      override def load(path: String, subsetSize: Option[Int], seed: Long): Result[TestDataset] = Right(ten)
    }
    val r = new BenchmarkRunner(
      llm,
      EmbeddingClient(new RecordingEmbeddings),
      _ => Left(org.llm4s.error.ValidationError("provider", "not used")),
      stub,
      BenchmarkRunnerOptions(saveIntermediateResults = true, outputDir = dir.toString),
      Some(voyage)
    )
    r.runSuite(BenchmarkSuite("p", "d", Seq(RAGExperimentConfig("nine-failed")), "unused")).isRight shouldBe true
    val saved = ujson.read(Files.readString(dir.resolve("p-nine-failed.json")))("experiments")(0)
    saved("success").bool shouldBe true
    saved("queryCount").num shouldBe 1
    saved("metadata")("answer_failures").str shouldBe "9"
    saved("metadata")("sample_count").str shouldBe "10"
    saved("partial").bool shouldBe true
    saved("evaluationFailures").arr shouldBe empty
  }

  "BenchmarkReport.json" should "list the samples and metrics an evaluation could not score" in {
    import org.llm4s.rag.evaluation.{ EvalResult, EvalSummary, EvaluationError, MetricResult }
    val good = EvalSample("Q1?", "a", Seq("c"), metadata = Map("sourceIndex" -> "1"))
    val bad  = EvalSample("Q2?", "a", Seq("c"))
    val result = EvalResult(
      good,
      Seq(MetricResult("m", 0.5)),
      0.5,
      failedMetrics = Map("faithfulness" -> EvaluationError("judge down"))
    )
    val summary = EvalSummary(Seq(result), Map("m" -> 0.5), 0.5, 1, failures = Seq(bad -> EvaluationError("no metric")))
    val exp     = ExperimentResult.success(RAGExperimentConfig("e"), summary)
    val json =
      ujson.read(BenchmarkReport.json(BenchmarkResults(BenchmarkSuite("s", "d", Seq(exp.config), "x"), Seq(exp))))
    val e = json("experiments")(0)
    e("partial").bool shouldBe true
    e("evaluationFailures")(0)("sample").str shouldBe "Q2?"
    e("evaluationFailures")(0)("error").str should include("no metric")
    e("failedMetrics")(0)("sample").str shouldBe "#1 Q1?"
    e("failedMetrics")(0)("metric").str shouldBe "faithfulness"
  }

  "RAGPipeline" should "count each document once, and refuse a reply with fewer vectors than chunks (#3019)" in {
    val pipeline = RAGPipeline
      .fromConfigWith(
        RAGExperimentConfig("p"),
        new JudgeLLM(() => Right("a")),
        EmbeddingClient(new RecordingEmbeddings),
        voyage,
        None
      )
      .toOption
      .get
    pipeline.indexDocuments(Seq(("a", "Some text.", Map.empty), ("b", "More text.", Map.empty))) shouldBe Right(2)
    pipeline.getDocumentCount shouldBe 2
    pipeline.close()

    val short = RAGPipeline
      .fromConfigWith(
        RAGExperimentConfig("p"),
        new JudgeLLM(() => Right("a")),
        EmbeddingClient(new RecordingEmbeddings(short = true)),
        voyage,
        None
      )
      .toOption
      .get
    short.indexDocument("a", "Some text.").isLeft shouldBe true
    short.close()
  }

  "InMemoryDatasetStore" should "keep ids through export and import, validate schemas, and copy values (#3020)" in {
    val store = InMemoryDatasetStore()
    val src   = store.create("src", "", inputSchema = Some(ujson.Obj("type" -> "object", "required" -> ujson.Arr("q"))))
    val value = ujson.Obj("q" -> "question")
    val id    = store.addExample(src, value, None)
    value("q") = "changed"
    store.getExamples(src, ExampleSelector.All).head.input("q").str shouldBe "question"
    store.getExamples(src, ExampleSelector.All).head.input("q") = "mutated"
    store.getExamples(src, ExampleSelector.All).head.input("q").str shouldBe "question"

    an[IllegalArgumentException] should be thrownBy store.addExample(src, ujson.Obj("other" -> 1), None)

    val dst = store.create("dst", "")
    store.importJsonl(dst, store.exportJsonl(src)) shouldBe ((1, 0))
    store.getExamples(dst, ExampleSelector.ByIds(Set(id))).map(_.id) shouldBe List(id)
    store.importJsonl(dst, store.exportJsonl(src)) shouldBe ((0, 1)) // the id is already there
    JsonlCodec.decode(store.exportJsonl(src).next()).map(_.id) shouldBe Some(id)
  }

  "JsonSchemaValidator" should "check integer, an array of types, and items" in {
    JsonSchemaValidator.validate(ujson.Num(1.5), ujson.Obj("type" -> "integer")).isLeft shouldBe true
    JsonSchemaValidator.validate(ujson.Num(2), ujson.Obj("type" -> "integer")).isRight shouldBe true
    JsonSchemaValidator.validate(ujson.Null, ujson.Obj("type" -> ujson.Arr("string", "null"))).isRight shouldBe true
    JsonSchemaValidator
      .validate(ujson.Arr(1, "x"), ujson.Obj("type" -> "array", "items" -> ujson.Obj("type" -> "number")))
      .left
      .toOption
      .get
      .head should include("[1]")
  }

  "DatasetManager" should "count the records it skipped" in {
    val path = Files.createTempFile("ragbench", ".jsonl")
    Files.writeString(path, """{"question":"Q?","documents":["c"]}""" + "\nnot json\n")
    val ds = DatasetManager().loadRAGBench(path.toString).toOption.get
    ds.samples.map(_.question) shouldBe Seq("Q?")
    ds.metadata("skipped") shouldBe "1"
    Files.delete(path) // closed after reading, so this works on Windows too
  }

  "GroundTruthGenerator.generateMultiHop" should "give up to count samples, beyond documents.size - 1 (#3020)" in {
    val llm = new LLMClient {
      override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        Right(
          Completion(
            "id",
            Instant.EPOCH,
            ModelName("m"),
            AssistantMessage(text = Some("""{"question":"Q?","answer":"A."}"""))
          )
        )
      override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
        complete(c, o)
      override def contextWindow: Int     = 8192
      override def reserveCompletion: Int = 512
    }
    val docs = Seq("a" -> "A", "b" -> "B", "c" -> "C")
    new GroundTruthGenerator(llm).generateMultiHop(docs, count = 3).map(_.size) shouldBe Right(3)
  }

  "BenchmarkRunner.runSuite" should "run experiments one after another by default (#3019)" in {
    val (peak, results) = suiteRun(BenchmarkRunnerOptions(), gate = None)
    peak shouldBe 1
    results.results.map(_.config.name) shouldBe Seq("e1", "e2", "e3")
  }

  it should "run experiments concurrently with parallelExperiments, at most maxConcurrentExperiments at once" in {
    // the first two experiments' first answers wait for each other: they pass only if two run at once
    val (peak, results) =
      suiteRun(BenchmarkRunnerOptions(parallelExperiments = true, maxConcurrentExperiments = 2), gate = Some(2))
    peak shouldBe 2
    results.results.map(_.config.name) shouldBe Seq("e1", "e2", "e3")
    results.results.foreach(_.success shouldBe true)
  }

  it should "stop a suite when the caller is interrupted: no further experiment, and a Left (#3019)" in {
    val caller  = Thread.currentThread()
    val answers = new AtomicInteger(0)
    val llm = new JudgeLLM(() => {
      if (answers.incrementAndGet() == 1) caller.interrupt()
      Right("An answer.")
    })
    val stub = new DatasetManager {
      override def load(path: String, subsetSize: Option[Int], seed: Long): Result[TestDataset] = Right(dataset)
    }
    val r = new BenchmarkRunner(
      llm,
      EmbeddingClient(new RecordingEmbeddings),
      _ => Left(org.llm4s.error.ValidationError("provider", "not used")),
      stub,
      BenchmarkRunnerOptions(),
      Some(voyage)
    )
    val suite  = BenchmarkSuite("s", "d", Seq("e1", "e2", "e3").map(RAGExperimentConfig(_)), "unused")
    val result = r.runSuite(suite)
    Thread.interrupted() shouldBe true
    result.left.toOption.get shouldBe a[org.llm4s.error.CancelledError]
    // only the first experiment's answers: the next experiments never started
    answers.get should be <= dataset.samples.size
  }

  it should "refuse a maxConcurrentExperiments below 1" in {
    val r = runner(
      new RecordingEmbeddings,
      new JudgeLLM(() => Right("fine")),
      options = BenchmarkRunnerOptions(parallelExperiments = true, maxConcurrentExperiments = 0)
    )
    r.runSuite(BenchmarkSuite("s", "d", Seq(RAGExperimentConfig("e")), "unused")).isLeft shouldBe true
  }

  /** The most answers in flight at once over a three-experiment suite, and its results. */
  private def suiteRun(options: BenchmarkRunnerOptions, gate: Option[Int]): (Int, BenchmarkResults) = {
    val running = new AtomicInteger(0)
    val peak    = new AtomicInteger(0)
    val latch   = gate.map(n => new java.util.concurrent.CountDownLatch(n))
    val llm = new JudgeLLM(() => {
      peak.accumulateAndGet(running.incrementAndGet(), math.max): Unit
      latch.foreach { l =>
        l.countDown()
        l.await(10, java.util.concurrent.TimeUnit.SECONDS): Unit
      }
      running.decrementAndGet(): Unit
      Right("An answer.")
    })
    val stub = new DatasetManager {
      override def load(path: String, subsetSize: Option[Int], seed: Long): Result[TestDataset] = Right(dataset)
    }
    val r = new BenchmarkRunner(
      llm,
      EmbeddingClient(new RecordingEmbeddings),
      _ => Left(org.llm4s.error.ValidationError("provider", "not used")),
      stub,
      options,
      Some(voyage)
    )
    val suite   = BenchmarkSuite("s", "d", Seq("e1", "e2", "e3").map(RAGExperimentConfig(_)), "unused")
    val results = r.runSuite(suite).toOption.get
    (peak.get, results)
  }
}
