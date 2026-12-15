package org.llm4s.rag.evaluation

import com.sun.net.httpserver.HttpServer
import org.llm4s.error.{ ConfigurationError, LLMError, UnknownError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, LangfuseConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.rag.evaluation.metrics.{ AnswerRelevancy, ContextPrecision, ContextRecall, Faithfulness }
import org.llm4s.security.Secret
import org.llm4s.trace.{ DefaultLangfuseBatchSender, LangfuseBatchSender, LangfuseHttpApiCaller }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.immutable.ListMap
import scala.jdk.CollectionConverters.*

/** What the observer sends: its trace and details span as an OTLP export, its scores as one array (#2883). */
class RAGASLangfuseObserverSpec extends AnyFlatSpec with Matchers with LoneElement with EitherValues {

  private class RecordingBatchSender(
    tracesOutcome: Result[Unit] = Right(()),
    scoresOutcome: Result[Unit] = Right(())
  ) extends LangfuseBatchSender {
    var traces: Vector[(ujson.Obj, LangfuseHttpApiCaller)]      = Vector.empty
    var scores: Vector[(Seq[ujson.Obj], LangfuseHttpApiCaller)] = Vector.empty

    override def sendTraces(request: ujson.Obj, config: LangfuseHttpApiCaller): Result[Unit] = {
      traces :+= ((request, config))
      tracesOutcome
    }
    override def sendScores(scores: Seq[ujson.Obj], config: LangfuseHttpApiCaller): Result[Unit] = {
      this.scores :+= ((scores.toVector, config))
      scoresOutcome
    }

    /** The spans of the one export sent. */
    def spans: Seq[Span]           = Span.all(traces.loneElement._1)
    def sentScores: Seq[ujson.Obj] = scores.loneElement._1
  }

  /** A span of an OTLP export: its ids, name and attributes, string values as strings and numbers as numbers. */
  final private case class Span(
    traceId: String,
    spanId: String,
    parent: Option[String],
    name: String,
    attrs: Map[String, ujson.Value]
  ) {
    def json(key: String): ujson.Value = ujson.read(attrs(key).str)
    def input: ujson.Value             = json("langfuse.observation.input")
    def output: ujson.Value            = json("langfuse.observation.output")
  }
  private object Span {
    def all(request: ujson.Value): Seq[Span] =
      for {
        rs <- request("resourceSpans").arr.toSeq
        ss <- rs("scopeSpans").arr.toSeq
        s  <- ss("spans").arr.toSeq
      } yield Span(
        s("traceId").str,
        s("spanId").str,
        s.obj.get("parentSpanId").map(_.str),
        s("name").str,
        s("attributes").arr.map { a =>
          val v = a("value").obj
          a("key").str -> v
            .get("stringValue")
            .orElse(v.get("boolValue"))
            .orElse(v.get("doubleValue"))
            .getOrElse(
              v.get("intValue").map(i => ujson.Num(i.str.toDouble)).getOrElse(ujson.Null)
            )
        }.toMap
      )
  }

  private val httpConfig = LangfuseHttpApiCaller(
    "https://langfuse.example.test/custom",
    Secret("test-public-key"),
    Secret("test-secret-key")
  )

  private def observer(sender: LangfuseBatchSender, url: String = httpConfig.langfuseUrl): RAGASLangfuseObserver =
    RAGASLangfuseObserver(
      publicKey = httpConfig.publicKey,
      secretKey = httpConfig.secretKey,
      url = url,
      environment = "test-environment",
      release = "test-release",
      version = "test-version",
      batchSender = sender
    ).value

  private val result = EvalResult(
    sample = EvalSample(
      question = "What powers the station?",
      answer = "The station uses solar panels.",
      contexts = Seq("The station has solar panels.", "Batteries store surplus energy."),
      groundTruth = Some("Solar power"),
      metadata = Map("source" -> "station-manual")
    ),
    metrics = Seq(MetricResult("faithfulness", 0.8), MetricResult("answer_relevancy", 0.4)),
    ragasScore = 0.6,
    evaluatedAt = 1234L
  )

  private val summary = EvalSummary(
    results = Seq(
      result,
      result
        .copy(metrics = Seq(MetricResult("faithfulness", 0.6), MetricResult("answer_relevancy", 0.2)), ragasScore = 0.4)
    ),
    averages = Map("faithfulness" -> 0.7, "answer_relevancy" -> 0.3),
    overallRagasScore = 0.5,
    sampleCount = 2
  )

  private val existingTrace = "4bf92f3577b34da6a3ce929d0e0e4736"

  "logEvaluation" should "send the trace with its inputs and metadata, the details span under it, and the scores" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluation(result)

    val spans = sender.spans
    spans.map(_.name) shouldBe Seq("RAGAS Evaluation", "Evaluation Details")
    val trace = spans.head
    (trace.traceId should fullyMatch).regex("[0-9a-f]{32}")
    trace.parent shouldBe None
    trace.attrs("langfuse.trace.name").str shouldBe "RAGAS Evaluation"
    trace.attrs("langfuse.environment").str shouldBe "test-environment"
    trace.input shouldBe ujson.Obj(
      "question" -> "What powers the station?",
      "answer"   -> "The station uses solar panels.",
      "contexts" -> ujson.Arr("The station has solar panels.", "Batteries store surplus energy.")
    )
    trace.output shouldBe ujson.Obj("ragasScore" -> 0.6, "metricCount" -> 2)
    Map(
      "environment"    -> ujson.Str("test-environment"),
      "release"        -> ujson.Str("test-release"),
      "version"        -> ujson.Str("test-version"),
      "hasGroundTruth" -> ujson.Bool(true),
      "evaluatedAt"    -> ujson.Str("1234") // ujson writes a Long as a string
    ).foreach { case (k, v) => trace.attrs(s"langfuse.trace.metadata.$k") shouldBe v }
    spans(1).traceId shouldBe trace.traceId
    spans(1).parent shouldBe Some(trace.spanId)

    val scores = sender.sentScores
    scores.map(s => (s("name").str, s("value").num)) shouldBe Seq(
      "faithfulness"     -> 0.8,
      "answer_relevancy" -> 0.4,
      "ragas_score"      -> 0.6
    )
    scores.foreach { s =>
      s("traceId").str shouldBe trace.traceId
      s("dataType").str shouldBe "NUMERIC"
    }
    scores.map(_("id").str).distinct should have size 3
  }

  it should "add the details span to a supplied trace, and score it, without creating another trace" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluation(result, traceId = Some(existingTrace))

    val span = sender.spans.loneElement
    span.name shouldBe "Evaluation Details"
    span.traceId shouldBe existingTrace
    span.attrs.contains("langfuse.trace.name") shouldBe false
    sender.sentScores.foreach(_("traceId").str shouldBe existingTrace)
  }

  it should "score a supplied trace id that is not an OpenTelemetry one, sending no span" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluation(result, traceId = Some("t-1"))

    sender.traces shouldBe empty
    sender.sentScores should have size 3
    sender.sentScores.foreach(_("traceId").str shouldBe "t-1")
  }

  it should "include only the first three shortened details and explain when there are none" in {
    val details = ListMap[String, Any](
      "first"  -> ("x" * 51),
      "second" -> ("y" * 52),
      "third"  -> ("z" * 53),
      "fourth" -> "excluded"
    )
    val sender = new RecordingBatchSender
    observer(sender).logEvaluation(
      result.copy(metrics = Seq(MetricResult("with_details", 0.7, details), MetricResult("no_details", 0.3))),
      traceId = Some("t-1")
    )

    val scores = sender.sentScores
    scores.head("comment").str shouldBe s"first: ${"x" * 50}, second: ${"y" * 50}, third: ${"z" * 50}"
    scores(1)("comment").str shouldBe "No additional details"
  }

  Seq(
    ("omit an emoji crossing the detail boundary", "a" * 49 + "😀" + "tail", "a" * 49),
    ("keep an emoji ending at the detail boundary", "b" * 48 + "😀" + "tail", "b" * 48 + "😀")
  ).foreach { case (description, detail, expected) =>
    it should description in {
      val sender = new RecordingBatchSender
      observer(sender).logEvaluation(
        result.copy(metrics = Seq(MetricResult("unicode", 0.7, Map("detail" -> detail)))),
        traceId = Some("t-1")
      )

      sender.sentScores.head("comment").str shouldBe s"detail: $expected"
    }
  }

  Seq(
    ("cut a long answer at 500 UTF-16 units", "a" * 501, "a" * 500),
    ("omit an emoji crossing the answer boundary", "b" * 499 + "😀" + "tail", "b" * 499),
    ("keep an emoji ending at the answer boundary", "c" * 498 + "😀" + "tail", "c" * 498 + "😀")
  ).foreach { case (description, answer, expected) =>
    it should description in {
      val sender = new RecordingBatchSender
      observer(sender).logEvaluation(result.copy(sample = result.sample.copy(answer = answer)))

      val spans = sender.spans
      spans.head.input("answer").str shouldBe answer
      val span = spans.last
      span.name shouldBe "Evaluation Details"
      span.input shouldBe ujson.Obj(
        "question"       -> "What powers the station?",
        "answer"         -> expected,
        "contextCount"   -> 2,
        "hasGroundTruth" -> true
      )
      span.output shouldBe ujson.Obj(
        "metrics"    -> ujson.Obj("faithfulness" -> 0.8, "answer_relevancy" -> 0.4),
        "ragasScore" -> 0.6
      )
      span.json("langfuse.observation.metadata.sampleMetadata") shouldBe ujson.Obj("source" -> "station-manual")
    }
  }

  "logEvaluationSummary" should "send a batch trace, then every average and the overall score" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluationSummary(summary)

    val trace = sender.spans.loneElement
    trace.name shouldBe "RAGAS Batch Evaluation"
    trace.attrs("langfuse.trace.name").str shouldBe "RAGAS Batch Evaluation"
    trace.input shouldBe ujson.Obj("sampleCount" -> 2)
    trace.output shouldBe ujson.Obj(
      "overallRagasScore" -> 0.5,
      "averages"          -> ujson.Obj("faithfulness" -> 0.7, "answer_relevancy" -> 0.3)
    )
    trace.attrs("langfuse.trace.metadata.evaluationType").str shouldBe "batch"
    trace.attrs("langfuse.observation.metadata.release").str shouldBe "test-release"

    val scores = sender.sentScores
    scores.map(s => s("name").str -> s("value").num).toMap shouldBe Map(
      "avg_faithfulness"     -> 0.7,
      "avg_answer_relevancy" -> 0.3,
      "avg_ragas_score"      -> 0.5
    )
    scores.last("name").str shouldBe "avg_ragas_score"
    scores.foreach(_("traceId").str shouldBe trace.traceId)
  }

  // ---- each built-in metric's score comment is the one it had before #3431 slice (f) added detail keys ----

  /** The comment the observer made before slice (f), from a details map: its first three entries, shortened. */
  private def preSliceComment(details: Map[String, Any]): String =
    details
      .take(3)
      .map { case (k, v) => s"$k: ${org.llm4s.llmconnect.utils.CodePointBoundary.take(v.toString, 50)}" }
      .mkString(", ")

  private def sample = EvalSample(
    question = "What is the capital of France?",
    answer = "Paris is the capital of France. It has 2 million people.",
    contexts = Seq("Paris is the capital of France.", "Lyon is a city in France."),
    groundTruth = Some("Paris is the capital of France. Paris is in Europe.")
  )

  private given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def threeEmbeddings: EmbeddingClient = {
    val calls = new java.util.concurrent.atomic.AtomicInteger
    EmbeddingClient(new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        Right(
          EmbeddingResponse(embeddings =
            if (calls.getAndIncrement() == 0) Seq(Seq(1.0, 0.0, 0.0))
            else Seq(Seq(1.0, 0.0, 0.0), Seq(0.0, 1.0, 0.0), Seq(1.0, 1.0, 0.0))
          )
        )
    })
  }

  /**
   * Each built-in metric, run on a scripted judge, with its detail keys before slice (f) in the order origin/main's
   * `Map(...)` literal listed them (`details = Map(...)` in each metric's `evaluate`), and, where the reviewer's table
   * lists them, the keys its comment showed then. The expected comment is built from the pre-slice map, never from the
   * observer.
   */
  private def metricsBeforeSlice: Seq[(String, () => MetricResult, Seq[String], Option[Seq[String]])] = Seq(
    (
      "Faithfulness",
      () =>
        Faithfulness(
          RagEvalFixtures.inTurn(
            Right("""["Paris is the capital of France", "Paris has 2 million people"]"""),
            Right("""[{"claim": "Paris is the capital of France", "supported": true, "evidence": "ctx 1"},
                    | {"claim": "Paris has 2 million people", "supported": false}]""".stripMargin)
          )
        ).evaluate(sample).value,
      Seq("totalClaims", "supportedClaims", "unsupportedClaims", "unverifiedClaims", "partial", "claimVerifications"),
      None
    ),
    (
      "ContextPrecision",
      () =>
        ContextPrecision(
          RagEvalFixtures.inTurn(Right("""[{"index": 0, "relevant": true}, {"index": 1, "relevant": false}]"""))
        ).evaluate(sample).value,
      Seq("relevancePerPosition", "relevantCount", "totalContexts"),
      Some(Seq("relevancePerPosition", "relevantCount", "totalContexts"))
    ),
    (
      "AnswerRelevancy",
      () =>
        AnswerRelevancy(
          RagEvalFixtures.inTurn(Right("""["What is France's capital?", "How big is Paris?", "Where is Paris?"]""")),
          threeEmbeddings,
          EmbeddingModelConfig(ModelName("e"), 3)
        ).evaluate(sample).value,
      Seq("generatedQuestions", "similarities", "numQuestions"),
      Some(Seq("generatedQuestions", "similarities", "numQuestions"))
    ),
    (
      "ContextRecall",
      () =>
        ContextRecall(
          RagEvalFixtures.inTurn(
            Right("""["Paris is the capital of France", "Paris is in Europe"]"""),
            Right("""[{"fact": "Paris is the capital of France", "covered": true, "source": 1},
                    | {"fact": "Paris is in Europe", "covered": false, "source": null}]""".stripMargin)
          )
        ).evaluate(sample).value,
      Seq("totalFacts", "coveredFacts", "missingFacts", "factAttributions"),
      Some(Seq("totalFacts", "coveredFacts", "missingFacts"))
    )
  )

  metricsBeforeSlice.foreach { case (metricName, run, keysBefore, commentKeysBefore) =>
    it should s"comment on $metricName's score as it did before slice (f) added detail keys (review of #3899)" in {
      val metric                   = run()
      val before: Map[String, Any] = Map.from(keysBefore.map(k => k -> metric.details(k)))
      commentKeysBefore.foreach(keys => before.take(3).keys.toSeq shouldBe keys)

      val sender = new RecordingBatchSender
      observer(sender).logEvaluation(result.copy(metrics = Seq(metric)), traceId = Some("t-1"))

      sender.sentScores.head("comment").str shouldBe preSliceComment(before)
      // what RAGASEvaluationExample prints: the first three details
      metric.details.take(3).keys.toSeq shouldBe before.take(3).keys.toSeq
    }
  }

  "RAGASLangfuseObserver" should "pass the configured URL and keys to the sender for every request" in {
    val sender = new RecordingBatchSender
    val obs    = observer(sender)
    obs.logEvaluation(result) shouldBe Right(())
    obs.logEvaluationSummary(summary) shouldBe Right(())

    sender.traces.map(_._2) shouldBe Vector(httpConfig, httpConfig)
    sender.scores.map(_._2) shouldBe Vector(httpConfig, httpConfig)
  }

  "logEvaluation" should "return Right when both requests succeed" in {
    observer(new RecordingBatchSender).logEvaluation(result) shouldBe Right(())
  }

  it should "return the failed export's error, still sending the scores (#3018)" in {
    val failure = UnknownError("spans rejected", new RuntimeException("spans rejected"))
    val sender  = new RecordingBatchSender(tracesOutcome = Left(failure))
    observer(sender).logEvaluation(result).left.value shouldBe failure
    sender.sentScores should have size 3
  }

  it should "return the scores' error when only they fail" in {
    val failure = UnknownError("scores rejected", new RuntimeException("scores rejected"))
    observer(new RecordingBatchSender(scoresOutcome = Left(failure))).logEvaluation(result).left.value shouldBe failure
  }

  "logEvaluationSummary" should "return the sender's error (#3018)" in {
    val failure = UnknownError("down", new RuntimeException("down"))
    observer(new RecordingBatchSender(tracesOutcome = Left(failure))).logEvaluationSummary(summary).isLeft shouldBe true
  }

  "logEvaluations" should "send every result's trace in one export and every score in one array (#3018)" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluations(summary.results) shouldBe Right(())

    sender.traces should have size 1
    sender.scores should have size 1
    val spans = sender.spans
    spans.map(_.name) shouldBe Seq("RAGAS Evaluation", "Evaluation Details", "RAGAS Evaluation", "Evaluation Details")
    val traceIds = spans.map(_.traceId).distinct
    traceIds should have size 2
    sender.sentScores.map(_("traceId").str) shouldBe Seq.fill(3)(traceIds.head) ++ Seq.fill(3)(traceIds(1))
    sender.sentScores.map(_("name").str).count(_ == "ragas_score") shouldBe 2
  }

  it should "send nothing for no results" in {
    val sender = new RecordingBatchSender
    observer(sender).logEvaluations(Seq.empty) shouldBe Right(())
    sender.traces shouldBe empty
    sender.scores shouldBe empty
  }

  "RAGASLangfuseObserver.apply and from" should "refuse a blank or missing key, naming it (#3018)" in {
    def refused(r: Result[RAGASLangfuseObserver]): LLMError = r.left.value
    refused(RAGASLangfuseObserver(Secret(""), Secret("sk"))) shouldBe a[ConfigurationError]
    refused(RAGASLangfuseObserver(Secret("pk"), Secret("  "))).message should include("secret")
    refused(RAGASLangfuseObserver.from(LangfuseConfig())).message should include("LANGFUSE_PUBLIC_KEY")
    refused(RAGASLangfuseObserver.from(LangfuseConfig(publicKey = Some(Secret("pk"))))).message should include(
      "LANGFUSE_SECRET_KEY"
    )
    RAGASLangfuseObserver
      .from(LangfuseConfig(publicKey = Some(Secret("pk")), secretKey = Some(Secret("sk"))))
      .isRight shouldBe
      true
  }

  /** A local Langfuse stand-in answering every request with `status`, recording each request's path. */
  private def withLangfuse[A](status: Int)(test: (String, ConcurrentLinkedQueue[String]) => A): A = {
    val paths  = new ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange => {
        exchange.getRequestBody.readAllBytes(): Unit
        paths.add(exchange.getRequestURI.getPath): Unit
        val body = "{}".getBytes(StandardCharsets.UTF_8)
        exchange.sendResponseHeaders(status, body.length.toLong)
        exchange.getResponseBody.write(body)
        exchange.close()
      }
    )
    server.start()
    val outcome = scala.util.Try(test(s"http://127.0.0.1:${server.getAddress.getPort}", paths))
    server.stop(0)
    outcome.get
  }

  "RAGASLangfuseObserver over HTTP" should "make two requests for a batch of results, and return Right on 2xx" in {
    withLangfuse(200) { (url, paths) =>
      observer(new DefaultLangfuseBatchSender(), url).logEvaluations(summary.results) shouldBe Right(())
      paths.asScala.toSeq shouldBe Seq("/api/public/otel/v1/traces", "/api/public/scores")
    }
  }

  it should "return a Left when Langfuse answers 500, not only log it (#3018)" in {
    withLangfuse(500) { (url, paths) =>
      observer(new DefaultLangfuseBatchSender(), url).logEvaluation(result).isLeft shouldBe true
      paths.asScala.toSeq should have size 2
    }
  }
}
