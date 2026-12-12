package org.llm4s.samples.rag

import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{ EmbeddingClient, LLMConnect }
import org.llm4s.rag.benchmark.{ BenchmarkReport, BenchmarkRunner, BenchmarkSuite, DatasetManager }
import org.llm4s.error.ConfigurationError
import org.slf4j.LoggerFactory

import scala.util.chaining.*

/**
 * CLI entrypoint for running RAG benchmarks from the samples module.
 *
 * Usage:
 * {{{
 * sbt '++3.7.1 samples/runMain org.llm4s.samples.rag.BenchmarkRunnerCli <dataset-path> [--quick]'
 * }}}
 *
 * Requires a default named provider and an embedding provider (`EMBEDDING_MODEL`)
 * configured via Llm4sConfig - see docs/getting-started/configuration.md#running-the-samples.
 *
 * @needs provider a configured provider and an embedding model (`EMBEDDING_MODEL`), and a dataset
 *
 * @run sbt "samples/runMain org.llm4s.samples.rag.BenchmarkRunnerCli <dataset-path> [--quick]"
 */
object BenchmarkRunnerCli {

  private val logger = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit = {
    val datasetPath = args.headOption.getOrElse {
      logger.info("Usage: BenchmarkRunnerCli <dataset-path> [--quick]")
      logger.info("Checking for available datasets...")

      val available = DatasetManager.checkDatasets()
      available.foreach { case (name, exists) =>
        val status = if (exists) "OK" else "MISSING"
        logger.info("  [{}] {}", status, name)
      }

      if (available.values.forall(!_)) {
        logger.info("{}", DatasetManager.downloadInstructions)
      }

      sys.exit(1)
    }

    val isQuick = args.contains("--quick")

    logger.info("Loading benchmark runner...")

    val runnerResult = for {
      providerCfg     <- Llm4sConfig.defaultProvider()
      registryService <- Llm4sConfig.modelRegistryService()
      given org.llm4s.model.ModelRegistryService = registryService
      llmClient       <- LLMConnect.getClient(providerCfg)
      embeddingResult <- Llm4sConfig.embeddings()
      providerConfig = embeddingResult
      embeddingClient <- EmbeddingClient.from(providerConfig)
      resolveEmbedding = (name: String) =>
        if (name.equalsIgnoreCase(providerConfig.providerId.asString)) Right(providerConfig)
        else Left(ConfigurationError(s"No embedding credentials for provider '$name'"))
    } yield BenchmarkRunner(llmClient, embeddingClient, resolveEmbedding)

    runnerResult match {
      case Right(runner) =>
        val suite = (if (isQuick) {
                       BenchmarkSuite.quickSuite(datasetPath)
                     } else {
                       BenchmarkSuite.chunkingSuite(datasetPath)
                     })
          .tap(s => logger.info("Running suite: {}", s.name))
          .tap(s => logger.info("Experiments: {}", s.experiments.map(_.name).mkString(", ")))

        runner.runSuite(suite) match {
          case Right(results) =>
            logger.debug("Benchmark report:\n{}", BenchmarkReport.console(results))
          case Left(error) =>
            logger.error("Benchmark failed: {}", error.message)
            sys.exit(1)
        }

      case Left(error) =>
        logger.error("Failed to initialize: {}", error.message)
        logger.error(
          "Ensure a default named provider and EMBEDDING_MODEL are configured - see docs/getting-started/configuration.md#running-the-samples"
        )
        sys.exit(1)
    }
  }
}
