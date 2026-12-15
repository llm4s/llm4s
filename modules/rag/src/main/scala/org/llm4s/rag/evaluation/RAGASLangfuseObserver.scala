package org.llm4s.rag.evaluation

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.llmconnect.config.LangfuseConfig
import org.llm4s.llmconnect.utils.CodePointBoundary
import org.llm4s.trace.{ LangfuseBatchSender, LangfuseHttpApiCaller, LangfuseOtlp, TraceContext }
import org.llm4s.trace.LangfuseOtlp.{ Observation, ObservationType, TraceAttributes }
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.UUID

/**
 * Observer that logs RAGAS evaluation results to Langfuse.
 *
 * Integrates with the Langfuse tracing infrastructure in `llm4s-observability`, which
 * `llm4s-rag` depends on for it, to log:
 * - Individual metric scores
 * - Composite RAGAS scores
 * - Evaluation details and metadata
 *
 * An evaluation's trace and its `Evaluation Details` span go to Langfuse's OpenTelemetry endpoint
 * (`/api/public/otel/v1/traces`) as OTLP spans, and its scores to `POST /api/public/scores`, each score naming
 * the trace's id, 32 hex digits (#2883).
 *
 * Each log call returns a `Result`: a failed or partly rejected export is a `Left`, not only a log line (#3018).
 * Each call makes at most two requests, one for its spans and one for its scores, however many evaluations it carries:
 * log a batch's results with [[logEvaluations]], not one [[logEvaluation]] per result. The observer is built with
 * [[RAGASLangfuseObserver.from]] or [[RAGASLangfuseObserver.apply]], which refuse a blank key: an observer without
 * keys used to skip every export with only a warning.
 *
 * @param langfuseUrl The Langfuse host (a URL ending in one of Langfuse's API paths names the host it is on)
 * @param publicKey Langfuse public key
 * @param secretKey Langfuse secret key
 * @param environment Environment name (e.g., "production", "development")
 * @param release Release version
 * @param version API version
 * @param batchSender what sends the requests
 *
 * @example
 * {{{{
 * for {
 *   config   <- LangfuseConfigLoader.default()
 *   observer <- RAGASLangfuseObserver.from(config)
 *   summary  <- evaluator.evaluateBatch(samples)
 *   _        <- observer.logEvaluations(summary.results)
 *   _        <- observer.logEvaluationSummary(summary)
 * } yield summary
 * }}}}
 */
final class RAGASLangfuseObserver private (
  langfuseUrl: String,
  publicKey: Secret,
  secretKey: Secret,
  environment: String,
  release: String,
  version: String,
  batchSender: LangfuseBatchSender
) {

  private val logger       = LoggerFactory.getLogger(getClass)
  private def uuid: String = UUID.randomUUID().toString
  private val config       = LangfuseHttpApiCaller(langfuseUrl, publicKey, secretKey)
  private val deployment   = LangfuseOtlp.Deployment(environment, release, version)

  /** The spans in one request and the scores in another; the scores are sent even when the spans fail. */
  private def send(spans: Seq[Observation], scores: Seq[ujson.Obj]): Result[Unit] = {
    val traces =
      if (spans.isEmpty) Right(())
      else batchSender.sendTraces(LangfuseOtlp.request(spans, deployment, RAGASLangfuseObserver.Scope), config)
    val scored = if (scores.isEmpty) Right(()) else batchSender.sendScores(scores, config)
    traces.flatMap(_ => scored)
  }

  /**
   * Log a single evaluation result to Langfuse.
   *
   * Without `traceId` it creates a trace, `RAGAS Evaluation`, with the evaluation's details as a span under it. With
   * one it adds the details span to that trace. Either way it scores the trace for each metric and for the composite
   * RAGAS score.
   *
   * @param result The evaluation result to log
   * @param traceId Optional id of an existing Langfuse trace to score: for a trace llm4s sent, its OpenTelemetry trace
   *                id, 32 hex digits. The details span is sent only when the id is one; the scores are sent either way
   * @return `Left` when either request failed or Langfuse rejected part of it
   */
  def logEvaluation(result: EvalResult, traceId: Option[String] = None): Result[Unit] = {
    val (spans, scores) = pieces(result, traceId, Instant.now())
    send(spans, scores)
  }

  /**
   * Log several evaluation results, each as [[logEvaluation]] without a trace id logs it, in two requests in all: one
   * export of every trace and span, and one array of every score (#3018).
   *
   * @param results The evaluation results to log, such as an `EvalSummary`'s `results`
   * @return `Left` when either request failed or Langfuse rejected part of it; `Right` for no results
   */
  def logEvaluations(results: Seq[EvalResult]): Result[Unit] = {
    val now = Instant.now()
    val all = results.map(pieces(_, None, now))
    send(all.flatMap(_._1), all.flatMap(_._2))
  }

  private def pieces(result: EvalResult, traceId: Option[String], now: Instant): (Seq[Observation], Seq[ujson.Obj]) = {
    // the context the details span is under: a new trace's root, or a span of the given trace
    val root = traceId match {
      case None     => Some(TraceContext.random())
      case Some(id) => TraceContext.of(id, "0000000000000001").toOption.map(_.spanFor(s"ragas:$uuid"))
    }
    val effectiveTraceId = traceId.orElse(root.map(_.traceId)).getOrElse("")

    logger.debug(s"[RAGASLangfuseObserver] Logging RAGAS evaluation to Langfuse: traceId=$effectiveTraceId")
    if (root.isEmpty)
      logger.warn(
        s"[RAGASLangfuseObserver] traceId $effectiveTraceId is not an OpenTelemetry trace id (32 hex digits); " +
          "sending its scores without the Evaluation Details span"
      )

    val spans = root.toSeq.flatMap { context =>
      val trace = Option.when(traceId.isEmpty)(traceObservation(result, context, now))
      trace.toSeq :+ evaluationSpan(result, context, trace.map(_.context.spanId), now)
    }

    // a score for each metric, then the composite RAGAS score
    val scores = result.metrics.map(metric => metricScore(metric, effectiveTraceId)) :+
      score(effectiveTraceId, "ragas_score", result.ragasScore, "Composite RAGAS score (mean of all metrics)")

    (spans, scores)
  }

  /**
   * Log a batch evaluation summary to Langfuse: a trace, `RAGAS Batch Evaluation`, scored with each metric's average
   * and the overall RAGAS score.
   *
   * @param summary The evaluation summary to log
   * @return `Left` when either request failed or Langfuse rejected part of it
   */
  def logEvaluationSummary(summary: EvalSummary): Result[Unit] = {
    val context = TraceContext.random()
    val now     = Instant.now()

    logger.info(s"[RAGASLangfuseObserver] Logging RAGAS summary to Langfuse: ${summary.sampleCount} samples")

    val avgObj = ujson.Obj()
    summary.averages.foreach { case (name, score) => avgObj(name) = score }
    val metadata = ujson.Obj(
      "environment"    -> environment,
      "release"        -> release,
      "version"        -> version,
      "evaluationType" -> "batch"
    )
    val trace = Observation(
      context,
      None,
      "RAGAS Batch Evaluation",
      ObservationType.Span,
      now,
      now,
      input = Some(ujson.Obj("sampleCount" -> summary.sampleCount)),
      output = Some(ujson.Obj("overallRagasScore" -> summary.overallRagasScore, "averages" -> avgObj)),
      metadata = metadata,
      trace = Some(TraceAttributes("RAGAS Batch Evaluation", None, None, Seq.empty, metadata, public = false))
    )

    // a score for each metric's average, then the overall RAGAS score
    val scores = summary.averages.toSeq.map { case (metricName, avgScore) =>
      score(context.traceId, s"avg_$metricName", avgScore, s"Average $metricName across ${summary.sampleCount} samples")
    } :+ score(
      context.traceId,
      "avg_ragas_score",
      summary.overallRagasScore,
      s"Overall RAGAS score across ${summary.sampleCount} samples"
    )

    send(Seq(trace), scores)
  }

  private def traceObservation(result: EvalResult, context: TraceContext, now: Instant): Observation = {
    val metadata = ujson.Obj(
      "environment"    -> environment,
      "release"        -> release,
      "version"        -> version,
      "hasGroundTruth" -> result.sample.groundTruth.isDefined,
      "evaluatedAt"    -> result.evaluatedAt
    )
    Observation(
      context,
      None,
      "RAGAS Evaluation",
      ObservationType.Span,
      now,
      now,
      input = Some(
        ujson.Obj(
          "question" -> result.sample.question,
          "answer"   -> result.sample.answer,
          "contexts" -> ujson.Arr(result.sample.contexts.map(ujson.Str(_)): _*)
        )
      ),
      output = Some(ujson.Obj("ragasScore" -> result.ragasScore, "metricCount" -> result.metrics.size)),
      metadata = metadata,
      trace = Some(TraceAttributes("RAGAS Evaluation", None, None, Seq.empty, metadata, public = false))
    )
  }

  private def score(traceId: String, name: String, value: Double, comment: String): ujson.Obj =
    ujson.Obj(
      "id"       -> uuid,
      "traceId"  -> traceId,
      "name"     -> name,
      "value"    -> value,
      "dataType" -> "NUMERIC",
      "comment"  -> comment
    )

  private def metricScore(metric: MetricResult, traceId: String): ujson.Obj = {
    val commentDetails = metric.details
      .take(3)
      .map { case (k, v) =>
        s"$k: ${CodePointBoundary.take(v.toString, 50)}"
      }
      .mkString(", ")
    score(
      traceId,
      metric.metricName,
      metric.score,
      if (commentDetails.nonEmpty) commentDetails else "No additional details"
    )
  }

  private def evaluationSpan(
    result: EvalResult,
    trace: TraceContext,
    parent: Option[String],
    now: Instant
  ): Observation = {
    val metricsObj = ujson.Obj()
    result.metrics.foreach(m => metricsObj(m.metricName) = m.score)

    Observation(
      trace.spanFor(s"details:$uuid"),
      parent,
      "Evaluation Details",
      ObservationType.Span,
      now,
      now,
      input = Some(
        ujson.Obj(
          "question"       -> result.sample.question,
          "answer"         -> CodePointBoundary.take(result.sample.answer, 500),
          "contextCount"   -> result.sample.contexts.size,
          "hasGroundTruth" -> result.sample.groundTruth.isDefined
        )
      ),
      output = Some(ujson.Obj("metrics" -> metricsObj, "ragasScore" -> result.ragasScore)),
      metadata = ujson.Obj(
        "sampleMetadata" -> ujson.Obj.from(result.sample.metadata.map { case (k, v) => k -> ujson.Str(v) })
      )
    )
  }
}

object RAGASLangfuseObserver {

  /** The instrumentation scope of the spans the observer sends. */
  private val Scope = "org.llm4s.rag.evaluation.RAGASLangfuseObserver"

  /** Langfuse Cloud's host, where [[apply]] sends by default. */
  val CloudUrl: String = "https://cloud.langfuse.com"

  /**
   * Create an observer from Langfuse configuration.
   *
   * `org.llm4s.config.LangfuseConfigLoader.default()` reads it from
   * `llm4s.tracing.langfuse` (the `LANGFUSE_*` variables) whatever `TRACING_MODE` is.
   * This replaced `fromTracingSettings(TracingSettings)` when the typed
   * `TracingSettings.langfuse` field left core (#1133).
   *
   * @param config The Langfuse configuration
   * @param batchSender what sends the requests
   * @return the observer, or a `ConfigurationError` when the public or secret key is missing or blank (#3018)
   */
  def from(
    config: LangfuseConfig,
    batchSender: LangfuseBatchSender = new org.llm4s.trace.DefaultLangfuseBatchSender()
  ): Result[RAGASLangfuseObserver] =
    build(
      config.url,
      config.publicKey,
      config.secretKey,
      config.env,
      config.release,
      config.version,
      batchSender
    )

  /**
   * Create an observer with explicit credentials.
   *
   * @param publicKey Langfuse public key
   * @param secretKey Langfuse secret key
   * @param url Langfuse host (defaults to Langfuse Cloud)
   * @param environment Environment name (e.g., "production", "development")
   * @param release Release version
   * @param version API version
   * @param batchSender what sends the requests
   * @return the observer, or a `ConfigurationError` when either key is blank (#3018)
   */
  def apply(
    publicKey: Secret,
    secretKey: Secret,
    url: String = CloudUrl,
    environment: String = "development",
    release: String = "1.0.0",
    version: String = "1.0",
    batchSender: LangfuseBatchSender = new org.llm4s.trace.DefaultLangfuseBatchSender()
  ): Result[RAGASLangfuseObserver] =
    build(url, Some(publicKey), Some(secretKey), environment, release, version, batchSender)

  private def build(
    url: String,
    publicKey: Option[Secret],
    secretKey: Option[Secret],
    environment: String,
    release: String,
    version: String,
    batchSender: LangfuseBatchSender
  ): Result[RAGASLangfuseObserver] = {
    def key(value: Option[Secret], name: String): Result[Secret] =
      value
        .filter(_.reveal.trim.nonEmpty)
        .toRight(
          ConfigurationError(
            s"RAGASLangfuseObserver needs a Langfuse $name key: set llm4s.tracing.langfuse.${name}Key " +
              s"(LANGFUSE_${name.toUpperCase(java.util.Locale.ROOT)}_KEY)"
          )
        )
    for {
      pk <- key(publicKey, "public")
      sk <- key(secretKey, "secret")
    } yield new RAGASLangfuseObserver(url, pk, sk, environment, release, version, batchSender)
  }
}
