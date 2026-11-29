package org.llm4s.rag.evaluation

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.rag.evaluation.metrics._
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
import org.llm4s.error.LLMError
import org.llm4s.rag.BoundedParallel

/**
 * Main RAGAS evaluator that orchestrates all metrics.
 *
 * RAGAS (Retrieval Augmented Generation Assessment) evaluates RAG pipelines
 * across four dimensions:
 * - Faithfulness: Are claims in the answer supported by context?
 * - Answer Relevancy: Does the answer address the question?
 * - Context Precision: Are relevant docs ranked at the top?
 * - Context Recall: Were all relevant docs retrieved?
 *
 * The composite RAGAS score is the mean of all evaluated metric scores.
 *
 * @param llmClient LLM client for semantic evaluation (claim verification, relevance)
 * @param embeddingClient Embedding client for similarity calculations
 * @param embeddingModelConfig Configuration for the embedding model
 * @param metrics Custom metrics to use (defaults to all four RAGAS metrics)
 * @param options Evaluation options (parallelism, timeouts)
 * @param tracer Optional tracer for cost tracking
 *
 * @example
 * {{{{
 * val evaluator = RAGASEvaluator(llmClient, embeddingClient, embeddingConfig)
 *
 * val sample = EvalSample(
 *   question = "What is the capital of France?",
 *   answer = "Paris is the capital of France.",
 *   contexts = Seq("Paris is the capital and largest city of France."),
 *   groundTruth = Some("The capital of France is Paris.")
 * )
 *
 * val result = evaluator.evaluate(sample)
 * result match {
 *   case Right(eval) =>
 *     println(s"RAGAS Score: $${eval.ragasScore}")
 *     eval.metrics.foreach { m =>
 *       println(s"  $${m.metricName}: $${m.score}")
 *     }
 *   case Left(error) =>
 *     println(s"Evaluation failed: $${error.message}")
 * }
 * }}}}
 */
class RAGASEvaluator(
  llmClient: LLMClient,
  embeddingClient: EmbeddingClient,
  embeddingModelConfig: EmbeddingModelConfig,
  metrics: Seq[RAGASMetric] = Seq.empty,
  options: EvaluatorOptions = EvaluatorOptions(),
  private val tracer: Option[Tracing] = None
) {

  // Traced embedding client for metrics that use embeddings
  private val tracedEmbeddingClient: EmbeddingClient = tracer match {
    case Some(t) => embeddingClient.withTracing(t).withOperation("evaluation")
    case None    => embeddingClient
  }

  private val defaultMetrics: Seq[RAGASMetric] = Seq(
    Faithfulness(llmClient),
    AnswerRelevancy(llmClient, tracedEmbeddingClient, embeddingModelConfig),
    ContextPrecision(llmClient),
    ContextRecall(llmClient)
  )

  private val activeMetrics: Seq[RAGASMetric] = if (metrics.isEmpty) defaultMetrics else metrics

  /**
   * Get the list of active metrics.
   */
  def getActiveMetrics: Seq[RAGASMetric] = activeMetrics

  /**
   * Evaluate a single sample against all applicable metrics.
   *
   * Only metrics whose required inputs are present in the sample will be evaluated.
   * For example, Context Precision requires ground_truth, so it will be skipped
   * if the sample doesn't have ground_truth.
   *
   * With `options.parallelEvaluation` the metrics run at the same time, at most `options.maxConcurrency` at once.
   * Each metric has `options.timeout`: one that takes longer is a failed metric (code `TIMED_OUT`, in
   * `failedMetrics`), not a hang (#3018).
   *
   * @param sample The evaluation sample
   * @return Evaluation result with all metric scores and composite RAGAS score
   */
  def evaluate(sample: EvalSample): Result[EvalResult] =
    RAGASEvaluator.validate(options).flatMap(_ => evaluateWith(sample, metricsInParallel = options.parallelEvaluation))

  private def evaluateWith(sample: EvalSample, metricsInParallel: Boolean): Result[EvalResult] = {
    val startTime         = System.nanoTime()
    val applicableMetrics = activeMetrics.filter(_.canEvaluate(sample))

    if (applicableMetrics.isEmpty) {
      return Left(EvaluationError("No applicable metrics for this sample"))
    }

    // a metric that throws (a score its result refuses, a judge reply its parser chokes on) fails that metric, not
    // the batch (#3017); one that outlasts the timeout fails the same way (#3018)
    val concurrency = if (metricsInParallel) options.maxConcurrency else 1
    // an interrupt of the caller cancels the whole evaluation: a Left, never a partial score (#3018)
    val evalResult =
      BoundedParallel
        .map(applicableMetrics, concurrency, "ragas-metric")(runMetric(_, sample))((metric, e) =>
          RAGASEvaluator.metricFailed(metric.name, e)
        )
        .flatMap(scores => RAGASEvaluator.summarizeNamed(sample, applicableMetrics.map(_.name).zip(scores)))

    // Emit trace event for evaluation completion
    evalResult.foreach { _ =>
      val duration = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
      tracer.foreach(
        _.traceRAGOperation(
          operation = "evaluate",
          duration = duration
        )
      )
    }

    evalResult
  }

  /** One metric on one sample, within `options.timeout`. */
  private def runMetric(metric: RAGASMetric, sample: EvalSample): Result[MetricResult] =
    BoundedParallel.withTimeout(options.timeout, s"ragas-${metric.name}")(metric.evaluate(sample))(
      onTimeout = EvaluationError.timedOut(metric.name, options.timeout),
      failure = e => RAGASEvaluator.metricFailed(metric.name, e)
    )

  /**
   * Evaluate multiple samples.
   *
   * With `options.parallelEvaluation` the samples are evaluated at the same time, at most `options.maxConcurrency` at
   * once, each sample's metrics one after another, so no more than `maxConcurrency` metrics are ever running. The
   * results keep the order of `samples` (#3018).
   *
   * @param samples The evaluation samples
   * @return Summary with individual results and aggregate statistics
   */
  def evaluateBatch(samples: Seq[EvalSample]): Result[EvalSummary] =
    RAGASEvaluator.validate(options).flatMap(_ => evaluateAll(samples))

  private def evaluateAll(samples: Seq[EvalSample]): Result[EvalSummary] = {
    if (samples.isEmpty) {
      return Right(
        EvalSummary(
          results = Seq.empty,
          averages = Map.empty,
          overallRagasScore = 0.0,
          sampleCount = 0
        )
      )
    }

    val concurrency = if (options.parallelEvaluation) options.maxConcurrency else 1
    BoundedParallel
      .map(samples, concurrency, "ragas-sample")(evaluateWith(_, metricsInParallel = false))((_, e) =>
        EvaluationError(Some("EVALUATION_FAILED"), s"evaluation failed: ${e.getMessage}")
      )
      .flatMap(evaluated => summarize(samples.zip(evaluated)))
  }

  /** The summary of a batch's outcomes, in the order of its samples. */
  private def summarize(results: Seq[(EvalSample, Result[EvalResult])]): Result[EvalSummary] = {

    // Collect all successes, and keep the failures with their samples (#3017)
    val successes = results.collect { case (_, Right(r)) => r }
    val failed    = results.collect { case (sample, Left(e)) => sample -> e }
    val failures  = failed.map(_._2)

    if (successes.isEmpty && failures.nonEmpty) {
      Left(failures.head)
    } else {
      // Calculate average per metric
      val metricNames = activeMetrics.map(_.name)
      val averages = metricNames.flatMap { metricName =>
        val scores = successes.flatMap(_.getMetric(metricName)).map(_.score)
        if (scores.nonEmpty) {
          Some(metricName -> scores.sum / scores.size)
        } else {
          None
        }
      }.toMap

      val overallScore = if (successes.isEmpty) 0.0 else successes.map(_.ragasScore).sum / successes.size

      Right(
        EvalSummary(
          results = successes,
          averages = averages,
          overallRagasScore = overallScore,
          sampleCount = successes.size,
          failures = failed
        )
      )
    }
  }

  /**
   * Evaluate from a test dataset.
   *
   * @param dataset The test dataset containing samples
   * @return Summary with individual results and aggregate statistics
   */
  def evaluateDataset(dataset: TestDataset): Result[EvalSummary] =
    evaluateBatch(dataset.samples)

  /**
   * Evaluate a single metric on a sample.
   *
   * Useful for debugging or when only one metric is needed.
   *
   * @param sample The evaluation sample
   * @param metricName The name of the metric to evaluate
   * @return The metric result or an error
   */
  def evaluateMetric(sample: EvalSample, metricName: String): Result[MetricResult] =
    activeMetrics.find(_.name == metricName) match {
      case None =>
        Left(EvaluationError(s"Unknown metric: $metricName. Available: ${activeMetrics.map(_.name).mkString(", ")}"))
      case Some(metric) if !metric.canEvaluate(sample) =>
        Left(EvaluationError(s"Metric '$metricName' cannot be evaluated: missing required inputs"))
      case Some(metric) =>
        RAGASEvaluator.validate(options).flatMap(_ => runMetric(metric, sample))
    }

  /**
   * Create a new evaluator with only specific metrics enabled.
   *
   * @param metricNames The names of metrics to enable
   * @return A new evaluator with only the specified metrics
   */
  def withMetrics(metricNames: Set[String]): RAGASEvaluator =
    withMetricsOf(metricNames).fold(e => throw new IllegalArgumentException(e.message), identity)

  /**
   * As [[withMetrics]], with a `Left` for an empty set or a name no active metric has (#3018): a misspelt
   * `"faithfullness"` selected nothing, which read as "the defaults" and ran all four metrics.
   */
  def withMetricsOf(metricNames: Set[String]): Result[RAGASEvaluator] = {
    val known   = activeMetrics.map(_.name).toSet
    val unknown = metricNames -- known
    if (metricNames.isEmpty) Left(EvaluationError("withMetrics needs at least one metric name"))
    else if (unknown.nonEmpty)
      Left(
        EvaluationError(
          s"Unknown metric(s): ${unknown.toSeq.sorted.mkString(", ")}. Known: ${known.toSeq.sorted.mkString(", ")}"
        )
      )
    else {
      val selectedMetrics = activeMetrics.filter(m => metricNames.contains(m.name))
      Right(new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig, selectedMetrics, options, tracer))
    }
  }

  /**
   * Create a new evaluator with different options.
   *
   * @param newOptions The new evaluation options
   * @return A new evaluator with the specified options
   */
  def withOptions(newOptions: EvaluatorOptions): RAGASEvaluator =
    new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig, activeMetrics.toSeq, newOptions, tracer)

  /**
   * Create a new evaluator with tracing enabled.
   *
   * @param newTracer The tracer to use for cost tracking
   * @return A new evaluator with tracing enabled
   */
  def withTracing(newTracer: Tracing): RAGASEvaluator =
    new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig, metrics, options, Some(newTracer))
}

object RAGASEvaluator {

  /** A metric that threw: that metric's failure, not the batch's (#3017). */
  private def metricFailed(name: String, e: Throwable): LLMError =
    EvaluationError(Some("METRIC_FAILED"), s"$name failed: ${e.getMessage}")

  /** Options the evaluator cannot run with (#3018). */
  private[evaluation] def validate(options: EvaluatorOptions): Result[Unit] =
    if (options.maxConcurrency < 1)
      Left(
        EvaluationError(Some("INVALID_OPTIONS"), s"maxConcurrency must be at least 1, was ${options.maxConcurrency}")
      )
    else if (options.timeout.toMillis < 1)
      Left(EvaluationError(Some("INVALID_OPTIONS"), s"timeout must be at least 1 ms, was ${options.timeout}"))
    else Right(())

  /**
   * Combine per-metric results into a single evaluation outcome: fail if every
   * metric failed, otherwise average the successful scores into the RAGAS score.
   */
  private[evaluation] def summarizeResults(
    sample: EvalSample,
    results: Seq[Result[MetricResult]]
  ): Result[EvalResult] =
    summarizeNamed(sample, results.zipWithIndex.map((r, i) => s"metric-$i" -> r))

  /**
   * As [[summarizeResults]], keeping each failed metric's error by name on the result (#3017). A metric that does not
   * apply (`NOT_APPLICABLE`) is neither a score nor a failure.
   */
  private[evaluation] def summarizeNamed(
    sample: EvalSample,
    results: Seq[(String, Result[MetricResult])]
  ): Result[EvalResult] = {
    val successes = results.collect { case (_, Right(r)) => r }
    val failures = results.collect {
      case (name, Left(e)) if !e.code.contains(EvaluationError.NotApplicable) => name -> e
    }

    if (successes.isEmpty && failures.nonEmpty) {
      Left(failures.head._2)
    } else if (successes.isEmpty) {
      Left(EvaluationError(Some(EvaluationError.NotApplicable), "No metric applies to this sample"))
    } else {
      val ragasScore = successes.map(_.score).sum / successes.size
      Right(EvalResult(sample = sample, metrics = successes, ragasScore = ragasScore, failedMetrics = failures.toMap))
    }
  }

  /**
   * Create a new RAGAS evaluator with default metrics.
   *
   * @param llmClient LLM client for semantic evaluation
   * @param embeddingClient Embedding client for similarity calculations
   * @param embeddingModelConfig Configuration for the embedding model
   * @return A new evaluator with all four RAGAS metrics enabled
   */
  def apply(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig
  ): RAGASEvaluator = new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig)

  /**
   * Create a new RAGAS evaluator with specific metrics.
   *
   * @param llmClient LLM client for semantic evaluation
   * @param embeddingClient Embedding client for similarity calculations
   * @param embeddingModelConfig Configuration for the embedding model
   * @param metrics Custom metrics to use
   * @return A new evaluator with the specified metrics
   */
  def apply(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    metrics: Seq[RAGASMetric]
  ): RAGASEvaluator = new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig, metrics)

  /**
   * Create an evaluator with only Faithfulness and Answer Relevancy metrics.
   * These metrics don't require ground truth.
   *
   * @param llmClient LLM client for semantic evaluation
   * @param embeddingClient Embedding client for similarity calculations
   * @param embeddingModelConfig Configuration for the embedding model
   * @return A new evaluator with basic metrics only
   */
  def basic(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig
  ): RAGASEvaluator = {
    val metrics = Seq(
      Faithfulness(llmClient),
      AnswerRelevancy(llmClient, embeddingClient, embeddingModelConfig)
    )
    new RAGASEvaluator(llmClient, embeddingClient, embeddingModelConfig, metrics)
  }

  /**
   * Metric names for reference.
   */
  val FAITHFULNESS: String      = "faithfulness"
  val ANSWER_RELEVANCY: String  = "answer_relevancy"
  val CONTEXT_PRECISION: String = "context_precision"
  val CONTEXT_RECALL: String    = "context_recall"
}
