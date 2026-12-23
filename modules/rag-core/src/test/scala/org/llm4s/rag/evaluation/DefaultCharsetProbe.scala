package org.llm4s.rag.evaluation

import org.llm4s.rag.benchmark.{ BenchmarkReport, BenchmarkResults, BenchmarkSuite, DatasetManager, ExperimentResult }
import org.llm4s.rag.benchmark.{ RAGExperimentConfig, ReportFormat }

import java.time.Instant

/**
 * Run by [[DefaultCharsetSpec]] in a child JVM whose default charset is not UTF-8: saves or loads a dataset or a
 * report, and prints what it read as code points, so nothing it prints depends on the child's own charset.
 */
object DefaultCharsetProbe {

  /** Text no single-byte charset holds whole. */
  val Text: String = "日本 café ✓"

  def codePoints(s: String): String = s.codePoints().toArray.mkString(" ")

  def main(args: Array[String]): Unit = {
    val path = args.lift(1).getOrElse("")
    val outcome: Either[String, String] = args.headOption match {
      case Some("charset") => Right(java.nio.charset.Charset.defaultCharset().name())
      case Some("save-dataset") =>
        TestDataset
          .save(TestDataset("d", Seq(EvalSample(Text, "a", Seq("c")))), path)
          .map(_ => "saved")
          .left
          .map(_.message)
      case Some("load-dataset") =>
        TestDataset.fromJsonFile(path).map(d => codePoints(d.samples.head.question)).left.map(_.message)
      case Some("load-managed") =>
        DatasetManager().load(path).map(d => codePoints(d.samples.head.question)).left.map(_.message)
      case Some("save-report") =>
        val failed  = ExperimentResult.failed(RAGExperimentConfig(Text), "error")
        val results = BenchmarkResults(BenchmarkSuite.quickSuite("d.json"), Seq(failed), Instant.EPOCH, Instant.EPOCH)
        BenchmarkReport.save(results, path, ReportFormat.Json).map(_ => "saved").left.map(_.message)
      case other => Left(s"unknown command $other")
    }
    outcome match {
      case Right(out) => println(out)
      case Left(err) =>
        println(s"error: $err")
        sys.exit(1)
    }
  }
}
