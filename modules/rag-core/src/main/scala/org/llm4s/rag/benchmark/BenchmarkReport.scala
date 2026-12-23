package org.llm4s.rag.benchmark

import org.llm4s.rag.evaluation.EvaluationError
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.nio.file.{ Files, Paths }
import scala.util.Try
import java.time.{ Instant, ZoneId }
import java.time.format.DateTimeFormatter

/**
 * Report generator for benchmark results.
 *
 * Supports multiple output formats:
 * - Console: Formatted text for terminal display
 * - JSON: Machine-readable format for processing
 * - Markdown: Documentation-ready format
 */
object BenchmarkReport {

  private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

  /**
   * Generate console-friendly report.
   *
   * @param results Benchmark results
   * @return Formatted string for terminal display
   */
  def console(results: BenchmarkResults): String = {
    val sb = new StringBuilder

    val separator = "=" * 70

    sb.append(s"\n$separator\n")
    sb.append(s"BENCHMARK RESULTS: ${results.suite.name}\n")
    sb.append(s"${results.suite.description}\n")
    sb.append(s"$separator\n\n")

    // Summary
    sb.append(s"Started:     ${formatTime(results.startTime)}\n")
    sb.append(s"Completed:   ${formatTime(results.endTime)}\n")
    sb.append(s"Duration:    ${Fixed(results.totalDuration.toMillis / 1000.0, 2)}s\n")
    sb.append(
      s"Experiments: ${results.results.size} (${results.successCount} passed, ${results.failureCount} failed)\n"
    )
    sb.append("\n")

    // Rankings table
    if (results.successfulResults.nonEmpty) {
      sb.append("RANKINGS BY RAGAS SCORE\n")
      sb.append("-" * 70 + "\n")
      sb.append(f"${"Rank"}%-6s ${"Config"}%-25s ${"RAGAS"}%-10s ${"Faith"}%-10s ${"Relevancy"}%-10s\n")
      sb.append("-" * 70 + "\n")

      results.rankings.zipWithIndex.foreach { case (result, idx) =>
        val rank      = idx + 1
        val name      = result.config.shortName
        val ragas     = Fixed(result.ragasScore, 3)
        val faith     = result.faithfulness.map(Fixed(_, 3)).getOrElse("N/A")
        val relevancy = result.answerRelevancy.map(Fixed(_, 3)).getOrElse("N/A")

        sb.append(f"${rank.toString}%-6s $name%-25s $ragas%-10s $faith%-10s $relevancy%-10s\n")
      }
      sb.append("\n")

      // Winner announcement
      results.winner.foreach { winner =>
        sb.append(s"$separator\n")
        sb.append(s"WINNER: ${winner.config.name} (RAGAS: ${Fixed(winner.ragasScore, 3)})\n")
        sb.append(s"$separator\n")
      }
    }

    // Failed experiments
    if (results.failedResults.nonEmpty) {
      sb.append("\nFAILED EXPERIMENTS:\n")
      sb.append("-" * 70 + "\n")
      results.failedResults.foreach { result =>
        sb.append(s"  ${result.config.name}: ${result.error.getOrElse("Unknown error")}\n")
      }
    }

    sb.append("\n")
    sb.toString()
  }

  /**
   * Generate detailed console report with per-metric breakdown.
   *
   * @param results Benchmark results
   * @return Detailed formatted string
   */
  def consoleDetailed(results: BenchmarkResults): String = {
    val sb = new StringBuilder

    sb.append(console(results))

    // Detailed metrics for each experiment
    sb.append("\nDETAILED RESULTS\n")
    sb.append("=" * 70 + "\n")

    results.successfulResults.foreach { result =>
      sb.append(s"\n--- ${result.config.name} ---\n")
      sb.append(s"Description: ${result.config.fullDescription}\n")
      sb.append(s"RAGAS Score: ${Fixed(result.ragasScore, 4)}\n")
      sb.append("\n")

      // Metrics
      sb.append("Metrics:\n")
      result.faithfulness.foreach(s => sb.append(s"  Faithfulness:       ${Fixed(s, 4)}\n"))
      result.answerRelevancy.foreach(s => sb.append(s"  Answer Relevancy:   ${Fixed(s, 4)}\n"))
      result.contextPrecision.foreach(s => sb.append(s"  Context Precision:  ${Fixed(s, 4)}\n"))
      result.contextRecall.foreach(s => sb.append(s"  Context Recall:     ${Fixed(s, 4)}\n"))
      sb.append("\n")

      // Timing
      sb.append("Timing:\n")
      result.timings.foreach(t => sb.append(f"  ${t.phase}%-15s ${t.formatted}\n"))
      sb.append(f"  ${"Total"}%-15s ${Fixed(result.totalTime.toMillis / 1000.0, 2)}s\n")
      sb.append("\n")

      // Stats
      sb.append(s"Documents: ${result.documentCount}\n")
      sb.append(s"Chunks:    ${result.chunkCount}\n")
      sb.append(s"Queries:   ${result.queryCount}\n")
    }

    sb.toString()
  }

  /**
   * Generate JSON report.
   *
   * @param results Benchmark results
   * @param pretty Pretty-print with indentation
   * @return JSON string
   */
  def json(results: BenchmarkResults, pretty: Boolean = true): String = {
    val experiments = results.results.map { result =>
      val metricsObj = ujson.Obj(
        "ragasScore"       -> result.ragasScore,
        "faithfulness"     -> result.faithfulness.map(ujson.Num(_)).getOrElse(ujson.Null),
        "answerRelevancy"  -> result.answerRelevancy.map(ujson.Num(_)).getOrElse(ujson.Null),
        "contextPrecision" -> result.contextPrecision.map(ujson.Num(_)).getOrElse(ujson.Null),
        "contextRecall"    -> result.contextRecall.map(ujson.Num(_)).getOrElse(ujson.Null)
      )

      val configObj = ujson.Obj(
        "name"              -> result.config.name,
        "description"       -> result.config.description,
        "chunkingStrategy"  -> result.config.chunkingStrategy.name,
        "embeddingProvider" -> result.config.embeddingConfig.provider,
        "embeddingModel"    -> result.config.embeddingConfig.model,
        "topK"              -> result.config.topK
      )

      val timingsArr = ujson.Arr(result.timings.map { t =>
        ujson.Obj(
          "phase"      -> t.phase,
          "durationMs" -> t.duration.toMillis,
          "itemCount"  -> t.itemCount
        )
      }: _*)

      ujson.Obj(
        "config"        -> configObj,
        "metrics"       -> metricsObj,
        "timings"       -> timingsArr,
        "documentCount" -> result.documentCount,
        "chunkCount"    -> result.chunkCount,
        "queryCount"    -> result.queryCount,
        "success"       -> result.success,
        "error"         -> result.error.map(ujson.Str(_)).getOrElse(ujson.Null),
        // what the score left out (#3017, #3019): the runner's counts (`answer_failures`, `sample_count`), the samples
        // the evaluation could not score and the metrics that failed per sample; `partial` when any of them is non-empty
        "metadata" -> ujson.Obj.from(result.metadata.map((k, v) => k -> ujson.Str(v))),
        "partial"  -> BenchmarkReport.isPartial(result),
        "evaluationFailures" -> ujson.Arr.from(result.evalSummary.toSeq.flatMap(_.failures).map { (sample, error) =>
          ujson.Obj("sample" -> BenchmarkReport.sampleId(sample), "error" -> error.message)
        }),
        "failedMetrics" -> ujson.Arr.from(result.evalSummary.toSeq.flatMap(_.results).flatMap { r =>
          r.failedMetrics.toSeq.sortBy(_._1).map { (metric, error) =>
            ujson.Obj("sample" -> BenchmarkReport.sampleId(r.sample), "metric" -> metric, "error" -> error.message)
          }
        })
      )
    }

    val root = ujson.Obj(
      "suite" -> ujson.Obj(
        "name"        -> results.suite.name,
        "description" -> results.suite.description,
        "datasetPath" -> results.suite.datasetPath
      ),
      "summary" -> ujson.Obj(
        "startTime"       -> results.startTime.toEpochMilli,
        "endTime"         -> results.endTime.toEpochMilli,
        "durationMs"      -> results.totalDuration.toMillis,
        "experimentCount" -> results.results.size,
        "successCount"    -> results.successCount,
        "failureCount"    -> results.failureCount,
        "winner"          -> results.winner.map(w => w.config.name).map(ujson.Str(_)).getOrElse(ujson.Null),
        "winnerScore"     -> results.winner.map(_.ragasScore).map(ujson.Num(_)).getOrElse(ujson.Null)
      ),
      "experiments" -> ujson.Arr(experiments: _*)
    )

    if (pretty) ujson.write(root, indent = 2) else ujson.write(root)
  }

  /**
   * Whether an experiment's score covers less than it was given (#3017, #3019): answers that failed, samples the
   * evaluation could not score, or metrics that failed for a sample.
   */
  def isPartial(result: ExperimentResult): Boolean =
    result.metadata.get("answer_failures").flatMap(_.toIntOption).exists(_ > 0) ||
      result.evalSummary.exists(s => s.failures.nonEmpty || s.results.exists(_.failedMetrics.nonEmpty))

  /** A sample's dataset index when it has one, else its question. */
  private def sampleId(sample: org.llm4s.rag.evaluation.EvalSample): String =
    sample.metadata.get("sourceIndex").fold(sample.question)(i => s"#$i ${sample.question}")

  /**
   * Generate Markdown report.
   *
   * @param results Benchmark results
   * @return Markdown string
   */
  def markdown(results: BenchmarkResults): String = {
    val sb = new StringBuilder

    sb.append(s"# Benchmark Results: ${results.suite.name}\n\n")
    sb.append(s"${results.suite.description}\n\n")

    // Summary
    sb.append("## Summary\n\n")
    sb.append(s"| Metric | Value |\n")
    sb.append(s"|--------|-------|\n")
    sb.append(s"| Started | ${formatTime(results.startTime)} |\n")
    sb.append(s"| Duration | ${results.totalDuration.toMillis / 1000.0}s |\n")
    sb.append(s"| Experiments | ${results.results.size} |\n")
    sb.append(s"| Passed | ${results.successCount} |\n")
    sb.append(s"| Failed | ${results.failureCount} |\n")
    results.winner.foreach(w => sb.append(s"| **Winner** | **${w.config.name}** (${Fixed(w.ragasScore, 3)}) |\n"))
    sb.append("\n")

    // Rankings table
    if (results.successfulResults.nonEmpty) {
      sb.append("## Rankings\n\n")
      sb.append(
        "| Rank | Configuration | RAGAS | Faithfulness | Answer Relevancy | Context Precision | Context Recall |\n"
      )
      sb.append(
        "|------|---------------|-------|--------------|------------------|-------------------|----------------|\n"
      )

      results.rankings.zipWithIndex.foreach { case (result, idx) =>
        val rank   = idx + 1
        val name   = result.config.name
        val ragas  = Fixed(result.ragasScore, 3)
        val faith  = result.faithfulness.map(Fixed(_, 3)).getOrElse("-")
        val rel    = result.answerRelevancy.map(Fixed(_, 3)).getOrElse("-")
        val prec   = result.contextPrecision.map(Fixed(_, 3)).getOrElse("-")
        val recall = result.contextRecall.map(Fixed(_, 3)).getOrElse("-")

        sb.append(s"| $rank | $name | $ragas | $faith | $rel | $prec | $recall |\n")
      }
      sb.append("\n")
    }

    // Configuration details
    sb.append("## Configuration Details\n\n")
    results.successfulResults.foreach { result =>
      sb.append(s"### ${result.config.name}\n\n")
      sb.append(s"${result.config.fullDescription}\n\n")
      sb.append(s"- **Chunking**: ${result.config.chunkingStrategy.name}\n")
      sb.append(s"- **Embeddings**: ${result.config.embeddingConfig.provider}/${result.config.embeddingConfig.model}\n")
      sb.append(s"- **Top K**: ${result.config.topK}\n")
      sb.append(s"- **Documents**: ${result.documentCount}\n")
      sb.append(s"- **Chunks**: ${result.chunkCount}\n")
      sb.append(s"- **Total Time**: ${Fixed(result.totalTime.toMillis / 1000.0, 2)}s\n")
      result.metadata.get("answer_failures").filter(_ != "0").foreach { n =>
        sb.append(s"- **Failed answers**: $n of ${result.metadata.getOrElse("sample_count", "?")}\n")
      }
      sb.append("\n")
    }

    // a failed experiment is listed with its error, not left out (#3019)
    if (results.failedResults.nonEmpty) {
      sb.append("## Failed Experiments\n\n")
      results.failedResults.foreach { result =>
        sb.append(s"- **${result.config.name}**: ${result.error.getOrElse("no evaluation result")}\n")
      }
      sb.append("\n")
    }

    sb.toString()
  }

  /**
   * Save report to file.
   *
   * @param results Benchmark results
   * @param path Output file path
   * @param format Output format (console, json, markdown)
   * @return Unit or error
   */
  def save(
    results: BenchmarkResults,
    path: String,
    format: ReportFormat = ReportFormat.Json
  ): Result[Unit] = {
    val content = format match {
      case ReportFormat.Console  => console(results)
      case ReportFormat.Json     => json(results)
      case ReportFormat.Markdown => markdown(results)
    }

    Try {
      val p = Paths.get(path)
      Option(p.getParent).foreach(Files.createDirectories(_))
      // UTF-8, whatever the JVM's default charset (#4060)
      Files.write(p, content.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      ()
    }.toResult.left.map(e => EvaluationError(s"Failed to save report: ${e.message}"))
  }

  /**
   * Generate comparison report between two results.
   */
  def comparison(comparison: ExperimentComparison): String = {
    val sb = new StringBuilder

    sb.append("\n" + "=" * 50 + "\n")
    sb.append("EXPERIMENT COMPARISON\n")
    sb.append("=" * 50 + "\n\n")

    sb.append(s"Baseline:   ${comparison.baseline.config.name}\n")
    sb.append(s"Comparison: ${comparison.comparison.config.name}\n")
    sb.append("\n")

    sb.append("RAGAS Score:\n")
    sb.append(s"  Baseline:   ${Fixed(comparison.baseline.ragasScore, 4)}\n")
    sb.append(s"  Comparison: ${Fixed(comparison.comparison.ragasScore, 4)}\n")
    sb.append(s"  Difference: ${Fixed.signed(comparison.ragasDiff, 4)}")
    sb.append(s" (${comparison.direction})")
    sb.append(s" (${Fixed.signed(comparison.relativeImprovement, 1)}%)\n")
    sb.append("\n")

    sb.append("Per-Metric Differences:\n")
    comparison.metricDiffs.foreach { case (metric, diff) =>
      // `metricDiffs` counts a metric with no score as 0, which reads here as a large gain or loss
      val change =
        if (comparison.baseline.metricScore(metric).isEmpty) "N/A (no score in baseline)"
        else if (comparison.comparison.metricScore(metric).isEmpty) "N/A (no score in comparison)"
        else s"${if (diff >= 0) "+" else ""}${Fixed(diff, 4)}"
      sb.append(f"  $metric%-20s $change\n")
    }

    sb.append("\n" + "=" * 50 + "\n")
    sb.toString()
  }

  private def formatTime(timestamp: Instant): String =
    dateFormatter.format(timestamp)
}

/**
 * Report output format.
 */
sealed trait ReportFormat

object ReportFormat {
  case object Console  extends ReportFormat
  case object Json     extends ReportFormat
  case object Markdown extends ReportFormat
}
