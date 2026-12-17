package org.llm4s.rag.benchmark

import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.BoundedParallel
import org.llm4s.rag.evaluation.*
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import scala.concurrent.duration.Duration

/**
 * Main execution engine for RAG benchmarks.
 *
 * Orchestrates the full benchmark workflow:
 * 1. Load dataset
 * 2. For each experiment configuration:
 *    a. Create RAG pipeline with config
 *    b. Index documents
 *    c. Run queries and generate answers
 *    d. Evaluate with RAGAS metrics
 *    e. Collect timing and results
 * 3. Aggregate results and generate reports
 *
 * @param llmClient LLM client for answer generation and evaluation
 * @param embeddingClient Default embedding client
 * @param datasetManager Dataset loading manager
 * @param options Runner configuration options
 * @param embeddingModelConfig the model `embeddingClient` serves (#3019): what an experiment with the default
 *                             embedding config sends, and what every experiment is judged with. `None` keeps the
 *                             default config's model name, which suits only an OpenAI client.
 * @param reranker the reranker a `useReranker` experiment uses, borrowed: the runner never closes it, so its owner
 *                 closes it after the suite. `None` builds an [[org.llm4s.reranker.LLMReranker]] on
 *                 `llmClient` (#3019), since without one a "reranked" experiment ran the plain search
 *
 * @example
 * {{{
 * val runner = BenchmarkRunner(llmClient, embeddingClient, resolveEmbeddingProvider)
 * val suite = BenchmarkSuite.chunkingSuite("data/datasets/ragbench/test.jsonl")
 * val results = runner.runSuite(suite)
 * println(BenchmarkReport.console(results))
 * }}}
 */
class BenchmarkRunner(
  llmClient: LLMClient,
  embeddingClient: EmbeddingClient,
  resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
  datasetManager: DatasetManager = DatasetManager(),
  val options: BenchmarkRunnerOptions = BenchmarkRunnerOptions(),
  embeddingModelConfig: Option[EmbeddingModelConfig] = None,
  reranker: Option[org.llm4s.reranker.Reranker] = None
)(using ModelRegistryService) {

  /** The model the runner's own embedding client serves, which judges every experiment (#3019). */
  private val judgeModelConfig: EmbeddingModelConfig =
    embeddingModelConfig.getOrElse(RAGPipeline.modelConfigOf(RAGExperimentConfig.default))

  private val logger = LoggerFactory.getLogger(getClass)

  private def logVerbose(msg: => String): Unit =
    if (options.verbose) logger.info(msg)

  /**
   * Run a complete benchmark suite.
   *
   * @param suite The benchmark suite to run
   * @return Aggregated results for all experiments
   */
  def runSuite(suite: BenchmarkSuite): Result[BenchmarkResults] = {
    logger.info(s"Starting benchmark suite: ${suite.name}")
    logger.info(s"Running ${suite.experiments.size} experiments")

    val startTime = java.time.Instant.now()

    // Load dataset, once the options are known to be usable
    val datasetResult = for {
      _ <- Either.cond(
        options.maxConcurrentExperiments >= 1,
        (),
        org.llm4s.error.ValidationError(
          "maxConcurrentExperiments",
          s"must be at least 1, was ${options.maxConcurrentExperiments}"
        )
      )
      dataset <- datasetManager.load(suite.datasetPath, suite.subsetSize, suite.seed)
    } yield dataset

    datasetResult.flatMap { dataset =>
      logger.info(s"Loaded ${dataset.samples.size} samples from ${suite.datasetPath}")
      logVerbose(s"Dataset contains ${dataset.samples.flatMap(_.contexts).size} context passages")

      // Run each experiment: one after another, or with parallelExperiments up to maxConcurrentExperiments at once,
      // the results in the suite's order either way (#3019)
      val concurrency = if (options.parallelExperiments) options.maxConcurrentExperiments else 1
      val outcomes = BoundedParallel.map(suite.experiments, concurrency, "rag-benchmark") { config =>
        logger.info(s"Running experiment: ${config.name}")
        logVerbose(s"  Config: ${config.fullDescription}")
        val result = runExperiment(config, dataset) match {
          case Right(result) =>
            logger.info(s"  ${config.name}: RAGAS Score ${Fixed(result.ragasScore, 3)}")
            result
          case Left(error) =>
            logger.warn(s"  ${config.name}: experiment failed: ${error.message}")
            ExperimentResult.failed(config, error.message)
        }
        if (options.saveIntermediateResults) saveIntermediate(suite, result)
        Right(result)
      }((config, e) =>
        org.llm4s.error.ProcessingError("benchmark", s"experiment ${config.name} threw: ${e.getMessage}")
      )
      // an interrupt of the caller cancels the suite: no further experiment starts, and the suite is a Left
      outcomes.map { outcomes =>
        val results = suite.experiments.zip(outcomes).map { (config, outcome) =>
          outcome.fold(e => ExperimentResult.failed(config, e.message), identity)
        }
        BenchmarkResults(suite = suite, results = results, startTime = startTime, endTime = java.time.Instant.now())
      }
    }
  }

  /**
   * Run a single experiment.
   *
   * @param config Experiment configuration
   * @param dataset Evaluation dataset
   * @return Experiment result
   */
  def runExperiment(
    config: RAGExperimentConfig,
    dataset: TestDataset
  ): Result[ExperimentResult] = {
    val timings = scala.collection.mutable.ArrayBuffer[TimingInfo]()

    // Create embedding client for this config (may differ from default). The default config uses the runner's
    // client with the runner's model, not the OpenAI name the default config carries (#3019)
    val experimentEmbeddings = if (config.embeddingConfig == EmbeddingConfig.default) {
      Right((embeddingClient, judgeModelConfig))
    } else {
      RAGPipeline
        .createEmbeddingClient(config.embeddingConfig, resolveEmbeddingProvider)
        .map(_ -> RAGPipeline.modelConfigOf(config))
    }
    // the caller's reranker is the caller's to close, and serves every experiment; one the runner builds is closed
    // when its experiment ends
    val builtReranker = Option.when(config.useReranker && reranker.isEmpty)(org.llm4s.reranker.LLMReranker(llmClient))
    val experimentReranker = if (config.useReranker) reranker.orElse(builtReranker) else None

    experimentEmbeddings.flatMap { case (embedClient, modelConfig) =>
      RAGPipeline.fromConfigWith(config, llmClient, embedClient, modelConfig, experimentReranker).flatMap { pipeline =>
        // closed whatever happens, a throw included (#3017): it holds the in-memory stores
        val result = scala.util.Try(runExperimentWithPipeline(config, dataset, pipeline, timings))
        pipeline.close()
        builtReranker.foreach(r => scala.util.Try(r.close()))
        result.toEither.left
          .map(e => org.llm4s.error.ProcessingError("benchmark", s"experiment ${config.name} threw: ${e.getMessage}"))
          .flatten
      }
    }
  }

  private def runExperimentWithPipeline(
    config: RAGExperimentConfig,
    dataset: TestDataset,
    pipeline: RAGPipeline,
    timings: scala.collection.mutable.ArrayBuffer[TimingInfo]
  ): Result[ExperimentResult] = {
    // Extract documents from dataset samples for indexing
    val documents = extractDocuments(dataset)

    // Index documents
    val indexStart = System.nanoTime()
    pipeline.indexDocuments(documents) match {
      case Left(error) =>
        Left(error)
      case Right(chunkCount) =>
        val indexTiming = TimingInfo(
          "indexing",
          scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - indexStart),
          documents.size
        )
        timings += indexTiming

        // Generate answers for each sample, timing retrieval and generation apart, over the answers that completed
        // (#3019); a failed answer, or a blank one, is counted, not dropped (#3017)
        val attempts = dataset.samples.map { sample =>
          pipeline.answerTimed(sample.question, Some(config.topK)).flatMap { timed =>
            EvalSample
              .of(
                question = sample.question,
                answer = timed.answer.answer,
                contexts = timed.answer.contexts,
                groundTruth = sample.groundTruth,
                metadata = sample.metadata
              )
              .map(_ -> timed)
          }
        }
        val answered    = attempts.collect { case Right(a) => a }
        val failures    = attempts.collect { case Left(e) => e }
        val evalSamples = answered.map(_._1)
        timings += TimingInfo("search", answered.map(_._2.retrieval).foldLeft(Duration.Zero)(_ + _), answered.size)
        timings += TimingInfo("generation", answered.map(_._2.generation).foldLeft(Duration.Zero)(_ + _), answered.size)

        // every answer failed: the experiment failed, not a success scoring 0.0 with the error lost (#3017)
        if (evalSamples.isEmpty && failures.nonEmpty) Left(failures.head)
        else evaluateAnswers(config, documents.size, chunkCount, evalSamples, failures, dataset.samples.size, timings)
    }
  }

  private def evaluateAnswers(
    config: RAGExperimentConfig,
    documentCount: Int,
    chunkCount: Int,
    evalSamples: Seq[EvalSample],
    failures: Seq[org.llm4s.error.LLMError],
    sampleCount: Int,
    timings: scala.collection.mutable.ArrayBuffer[TimingInfo]
  ): Result[ExperimentResult] = {
    if (failures.nonEmpty)
      logger.warn(s"  ${failures.size} of $sampleCount answers failed: ${failures.head.message}")

    // Judged with the runner's embedding client and model, the same for every experiment (#3019): judging each
    // with its own embedding model made embedding experiments incomparable
    val evaluator = RAGASEvaluator(llmClient, embeddingClient, judgeModelConfig).withOptions(options.evaluatorOptions)

    val (evalResult, evalTiming) = TimingInfo.measure("evaluation", evalSamples.size) {
      evaluator.evaluateBatch(evalSamples)
    }
    timings += evalTiming

    evalResult.map { summary =>
      ExperimentResult
        .success(
          config = config,
          evalSummary = summary,
          timings = timings.toSeq,
          documentCount = documentCount,
          chunkCount = chunkCount,
          queryCount = evalSamples.size
        )
        .copy(metadata =
          Map(
            "answer_failures" -> failures.size.toString,
            "sample_count"    -> sampleCount.toString
          ) ++ failures.headOption.map(e => "first_answer_error" -> e.message)
        )
    }
  }

  /**
   * Run a quick validation with minimal samples.
   *
   * @param config Experiment configuration
   * @param datasetPath Path to dataset
   * @param sampleCount Number of samples to test
   * @return Experiment result
   */
  def quickTest(
    config: RAGExperimentConfig,
    datasetPath: String,
    sampleCount: Int = 5
  ): Result[ExperimentResult] =
    datasetManager.load(datasetPath, Some(sampleCount)).flatMap(dataset => runExperiment(config, dataset))

  /**
   * Compare two configurations head-to-head.
   *
   * @param config1 First configuration
   * @param config2 Second configuration
   * @param datasetPath Path to dataset
   * @param sampleCount Number of samples (optional)
   * @return Comparison result
   */
  def compareConfigs(
    config1: RAGExperimentConfig,
    config2: RAGExperimentConfig,
    datasetPath: String,
    sampleCount: Option[Int] = None
  ): Result[ExperimentComparison] =
    datasetManager.load(datasetPath, sampleCount).flatMap { dataset =>
      for {
        result1 <- runExperiment(config1, dataset)
        result2 <- runExperiment(config2, dataset)
      } yield ExperimentComparison(result1, result2)
    }

  /** Writes an experiment's result to `outputDir` as soon as it ends, so a crash later in a suite loses none (#3019). */
  private def saveIntermediate(suite: BenchmarkSuite, result: ExperimentResult): Unit = {
    val dir  = java.nio.file.Paths.get(options.outputDir)
    val name = s"${suite.name}-${result.config.name}".replaceAll("[^A-Za-z0-9._-]", "_") + ".json"
    scala.util
      .Try {
        java.nio.file.Files.createDirectories(dir)
        val partial = BenchmarkResults(suite, Seq(result))
        java.nio.file.Files.writeString(dir.resolve(name), BenchmarkReport.json(partial))
      }
      .failed
      .foreach(e => logger.warn(s"Could not save ${result.config.name}'s result to $dir: ${e.getMessage}"))
  }

  /**
   * Extract unique documents from dataset samples.
   */
  private def extractDocuments(
    dataset: TestDataset
  ): Seq[(String, String, Map[String, String])] = {
    // Collect unique contexts across all samples
    val documentMap = scala.collection.mutable.LinkedHashMap[String, (String, Map[String, String])]()

    dataset.samples.zipWithIndex.foreach { case (sample, sampleIdx) =>
      sample.contexts.zipWithIndex.foreach { case (context, contextIdx) =>
        val docId = s"doc-$sampleIdx-$contextIdx"
        if (!documentMap.contains(context)) {
          documentMap(context) = (docId, Map("sampleIndex" -> sampleIdx.toString))
        }
      }
    }

    documentMap.map { case (content, (id, metadata)) =>
      (id, content, metadata)
    }.toSeq
  }
}

/**
 * Configuration options for the benchmark runner.
 *
 * @param verbose Enable verbose logging
 * @param parallelExperiments Run a suite's experiments at the same time, at most `maxConcurrentExperiments` at once
 *                            (#3019). Each experiment has its own pipeline and stores, and the results keep the
 *                            suite's order. The clients and a caller's reranker are shared, so they must be safe to
 *                            call from several threads, as llm4s's own are. Timings are wall-clock, so experiments
 *                            that share a provider measure each other's load: leave this off to compare latencies
 * @param saveIntermediateResults Save results after each experiment
 * @param outputDir Directory for saving results
 * @param maxConcurrentExperiments The most experiments run at once with `parallelExperiments`; at least 1
 * @param evaluatorOptions The options every experiment is judged with: concurrency and the per-metric timeout (#3018)
 */
final case class BenchmarkRunnerOptions(
  verbose: Boolean = false,
  parallelExperiments: Boolean = false,
  saveIntermediateResults: Boolean = false,
  outputDir: String = "data/results",
  maxConcurrentExperiments: Int = 4,
  evaluatorOptions: EvaluatorOptions = EvaluatorOptions()
)

object BenchmarkRunner {

  /**
   * Create a benchmark runner with specific clients.
   *
   * @param llmClient LLM client
   * @param embeddingClient Embedding client
   * @param options Runner options
   * @return BenchmarkRunner
   */
  def apply(
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig],
    options: BenchmarkRunnerOptions = BenchmarkRunnerOptions()
  )(using ModelRegistryService): BenchmarkRunner =
    new BenchmarkRunner(llmClient, embeddingClient, resolveEmbeddingProvider, options = options)
}
