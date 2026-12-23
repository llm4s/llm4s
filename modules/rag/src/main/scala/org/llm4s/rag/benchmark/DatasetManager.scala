package org.llm4s.rag.benchmark

import org.llm4s.rag.evaluation.{ EvalSample, EvaluationError, TestDataset }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.nio.file.{ Files, Path, Paths }
import scala.util.Try

/**
 * Manages loading and processing of benchmark datasets.
 *
 * Supports multiple dataset formats:
 * - RAGBench (Hugging Face JSONL format)
 * - MultiHop-RAG (JSON format)
 * - Custom JSON format (TestDataset format)
 *
 * @example
 * {{{
 * val manager = DatasetManager()
 *
 * // Load RAGBench dataset
 * val dataset = manager.loadRAGBench("data/datasets/ragbench/test.jsonl")
 *
 * // Load with subset
 * val subset = manager.loadRAGBench("data/datasets/ragbench/test.jsonl", Some(100))
 * }}}
 */
class DatasetManager {

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  /**
   * Load a dataset from a JSON/JSONL file, auto-detecting format.
   *
   * @param path Path to the dataset file
   * @param subsetSize Optional limit on samples to load
   * @param seed Random seed for subset selection
   * @return Loaded dataset or error
   */
  def load(
    path: String,
    subsetSize: Option[Int] = None,
    seed: Long = 42L
  ): Result[TestDataset] = {
    val p = Paths.get(path)

    if (!Files.exists(p)) {
      return Left(EvaluationError(s"Dataset file not found: $path"))
    }

    val format = detectFormat(p)

    val result = format match {
      case DatasetFormat.RAGBench    => loadRAGBench(path)
      case DatasetFormat.MultiHopRAG => loadMultiHopRAG(path)
      case DatasetFormat.TestDataset => TestDataset.fromJsonFile(path)
      case DatasetFormat.Unknown     => Left(EvaluationError(s"Unknown dataset format: $path"))
    }

    // Apply subset if requested
    result.map { dataset =>
      subsetSize match {
        case Some(n) if n < dataset.samples.size => dataset.sample(n, seed)
        case _                                   => dataset
      }
    }
  }

  /**
   * Load RAGBench dataset (Hugging Face JSONL format).
   *
   * RAGBench format:
   * {
   *   "question": "...",
   *   "response": "...",
   *   "documents": ["...", "..."],
   *   "answer": "..."  // ground truth
   * }
   *
   * @param path Path to JSONL file
   * @return TestDataset or error
   */
  def loadRAGBench(path: String): Result[TestDataset] =
    Try {
      // closed when read (#3020): an open file cannot be deleted on Windows
      val lines = scala.util.Using.resource(scala.io.Source.fromFile(path, "UTF-8"))(_.getLines().toVector)
      val parsed = lines.zipWithIndex.collect {
        case (line, idx) if line.trim.nonEmpty => idx -> parseRAGBenchLine(line, idx)
      }
      val samples = parsed.collect { case (_, Some(sample)) => sample }
      val skipped = parsed.collect { case (idx, None) => idx }
      reportSkipped("RAGBench", path, skipped)

      TestDataset(
        name = s"ragbench-${Paths.get(path).getFileName}",
        samples = samples,
        metadata = Map(
          "source"     -> "RAGBench",
          "sourcePath" -> path,
          "format"     -> "ragbench",
          "skipped"    -> skipped.size.toString
        )
      )
    }.toResult.left.map(e => EvaluationError(s"Failed to load RAGBench: ${e.message}")).flatMap(nonEmptyDataset)

  /** A dataset with no sample is a wrong-format file, not an empty benchmark (#3020). */
  private def nonEmptyDataset(dataset: TestDataset): Result[TestDataset] =
    if (dataset.samples.nonEmpty) Right(dataset)
    else Left(EvaluationError(s"${dataset.name}: no record could be read; is the file in the format it was loaded as?"))

  /** Logs the records a loader skipped, so a dataset never shrinks without a word (#3020). */
  private def reportSkipped(format: String, path: String, skipped: Seq[Int]): Unit =
    if (skipped.nonEmpty)
      logger.warn(
        s"$format $path: skipped ${skipped.size} record(s) with no question or contexts, or unparsable " +
          s"(first at index ${skipped.head})"
      )

  /**
   * The answer a sample carries. The benchmark writes its own answers, so a record without one keeps its ground
   * truth, or a placeholder, rather than being dropped (#3020).
   */
  private def answerOrPlaceholder(answer: String, groundTruth: Option[String]): String =
    if (answer.trim.nonEmpty) answer else groundTruth.filter(_.trim.nonEmpty).getOrElse("(no reference answer)")

  private def parseRAGBenchLine(line: String, index: Int): Option[EvalSample] =
    Try {
      val json = ujson.read(line)
      val obj  = json.obj

      val question = obj.get("question").map(_.str).getOrElse("")
      val answer   = obj.get("response").map(_.str).getOrElse("")
      val contexts = obj.get("documents").map(_.arr.map(_.str).toSeq).getOrElse(Seq.empty)
      val groundTruth = obj
        .get("answer")
        .orElse(obj.get("ground_truth"))
        .map(_.str)

      if (question.nonEmpty && contexts.nonEmpty) {
        Some(
          EvalSample(
            question = question,
            answer = answerOrPlaceholder(answer, groundTruth),
            contexts = contexts,
            groundTruth = groundTruth,
            metadata = Map("sourceIndex" -> index.toString, "format" -> "ragbench")
          )
        )
      } else {
        None
      }
    }.toOption.flatten

  /**
   * Load MultiHop-RAG dataset.
   *
   * MultiHop-RAG format:
   * {
   *   "data": [
   *     {
   *       "question": "...",
   *       "answer": "...",
   *       "supporting_facts": [...]
   *     }
   *   ]
   * }
   *
   * @param path Path to JSON file
   * @return TestDataset or error
   */
  def loadMultiHopRAG(path: String): Result[TestDataset] =
    Try {
      val content = new String(Files.readAllBytes(Paths.get(path)), java.nio.charset.StandardCharsets.UTF_8)
      val json    = ujson.read(content)

      // the upstream file is a top-level array; a `{"data": [...]}` wrapper is read too
      val dataArray = json.arrOpt.getOrElse(json.obj.get("data").map(_.arr).getOrElse(json.arr))

      val parsed  = dataArray.zipWithIndex.map { case (item, idx) => idx -> parseMultiHopRAGItem(item, idx) }.toSeq
      val samples = parsed.collect { case (_, Some(sample)) => sample }
      val skipped = parsed.collect { case (idx, None) => idx }
      reportSkipped("MultiHop-RAG", path, skipped)

      TestDataset(
        name = s"multihop-rag-${Paths.get(path).getFileName}",
        samples = samples,
        metadata = Map(
          "source"     -> "MultiHop-RAG",
          "sourcePath" -> path,
          "format"     -> "multihop-rag",
          "skipped"    -> skipped.size.toString
        )
      )
    }.toResult.left
      .map(e => EvaluationError(s"Failed to load MultiHop-RAG: ${e.message}"))
      .flatMap(nonEmptyDataset)

  private def parseMultiHopRAGItem(json: ujson.Value, index: Int): Option[EvalSample] =
    Try {
      val obj = json.obj

      // the upstream MultiHop-RAG file names them `query` and `evidence_list` (objects with a `fact`, #3020)
      val question = obj.get("question").orElse(obj.get("query")).flatMap(_.strOpt).getOrElse("")
      val answer   = obj.get("answer").flatMap(_.strOpt).getOrElse("")

      // Supporting facts become contexts
      val contexts = obj
        .get("supporting_facts")
        .map(_.arr.flatMap(_.strOpt).toSeq)
        .orElse(
          obj.get("evidence_list").map(_.arr.flatMap(e => e.objOpt.flatMap(_.get("fact")).flatMap(_.strOpt)).toSeq)
        )
        .orElse(obj.get("context").flatMap(_.strOpt).map(Seq(_)))
        .getOrElse(Seq.empty)

      if (question.nonEmpty) {
        Some(
          EvalSample(
            question = question,
            answer = answerOrPlaceholder(answer, None),
            contexts = contexts,
            groundTruth = Option.when(answer.trim.nonEmpty)(answer), // Answer is the ground truth
            metadata = Map("sourceIndex" -> index.toString, "format" -> "multihop-rag")
          )
        )
      } else {
        None
      }
    }.toOption.flatten

  /**
   * Load documents from a directory for indexing.
   *
   * @param path Directory path
   * @param extensions File extensions to include (default: .txt, .md)
   * @return Sequence of (filename, content) pairs or error
   */
  def loadDocumentsFromDirectory(
    path: String,
    extensions: Set[String] = Set(".txt", ".md")
  ): Result[Seq[(String, String)]] =
    Try {
      val dir = Paths.get(path)
      if (!Files.isDirectory(dir)) {
        Left(EvaluationError(s"Not a directory: $path"))
      } else {
        import scala.jdk.CollectionConverters._
        // the walk's stream holds directory handles until closed (#3020)
        Right(
          scala.util.Using.resource(Files.walk(dir)) { walk =>
            walk
              .iterator()
              .asScala
              .filter(p => Files.isRegularFile(p))
              .filter(p => extensions.exists(ext => p.toString.toLowerCase(java.util.Locale.ROOT).endsWith(ext)))
              .map { p =>
                val filename = dir.relativize(p).toString
                val content  = new String(Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8)
                (filename, content)
              }
              .toVector
          }
        )
      }
    }.toResult.left
      .map(e => EvaluationError(s"Failed to load documents: ${e.message}"))
      .flatMap(identity)

  /**
   * Detect dataset format from file.
   */
  private def detectFormat(path: Path): DatasetFormat = {
    val filename = path.getFileName.toString.toLowerCase(java.util.Locale.ROOT)

    if (filename.endsWith(".jsonl")) {
      DatasetFormat.RAGBench
    } else if (filename.contains("multihop") || filename.contains("multi_hop")) {
      DatasetFormat.MultiHopRAG
    } else {
      // Try to detect from content: a top-level array is MultiHop-RAG's shape, so test for one first (#3020)
      Try {
        val firstLine =
          scala.util.Using.resource(scala.io.Source.fromFile(path.toFile, "UTF-8"))(_.getLines().take(1).mkString)
        if (firstLine.trim.startsWith("[")) throw new IllegalStateException("an array: read the whole file")
        val json = ujson.read(firstLine)

        if (json.obj.contains("question") && json.obj.contains("documents")) {
          DatasetFormat.RAGBench
        } else if (json.obj.contains("samples")) {
          DatasetFormat.TestDataset
        } else {
          DatasetFormat.Unknown
        }
      }.getOrElse {
        // Try full JSON parse
        Try {
          val content = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8)
          val json    = ujson.read(content)

          if (json.arrOpt.exists(_.nonEmpty)) {
            DatasetFormat.MultiHopRAG
          } else if (json.obj.contains("samples")) {
            DatasetFormat.TestDataset
          } else if (json.obj.contains("data")) {
            DatasetFormat.MultiHopRAG
          } else {
            DatasetFormat.Unknown
          }
        }.getOrElse(DatasetFormat.Unknown)
      }
    }
  }
}

/**
 * Supported dataset formats.
 */
sealed trait DatasetFormat

object DatasetFormat {
  case object RAGBench    extends DatasetFormat
  case object MultiHopRAG extends DatasetFormat
  case object TestDataset extends DatasetFormat
  case object Unknown     extends DatasetFormat
}

object DatasetManager {

  /** Create a new dataset manager */
  def apply(): DatasetManager = new DatasetManager()

  /**
   * Standard dataset paths.
   */
  object Paths {
    val dataRoot: String     = "data"
    val datasetsDir: String  = s"$dataRoot/datasets"
    val ragbenchDir: String  = s"$datasetsDir/ragbench"
    val multihopDir: String  = s"$datasetsDir/multihop-rag"
    val generatedDir: String = s"$dataRoot/generated"
    val resultsDir: String   = s"$dataRoot/results"

    def ragbenchTest: String  = s"$ragbenchDir/test.jsonl"
    def ragbenchTrain: String = s"$ragbenchDir/train.jsonl"
    def multihopTest: String  = s"$multihopDir/test.json"
  }

  /**
   * Check if standard datasets are available.
   */
  def checkDatasets(): Map[String, Boolean] =
    Map(
      "RAGBench (test)"  -> Files.exists(java.nio.file.Paths.get(Paths.ragbenchTest)),
      "RAGBench (train)" -> Files.exists(java.nio.file.Paths.get(Paths.ragbenchTrain)),
      "MultiHop-RAG"     -> Files.exists(java.nio.file.Paths.get(Paths.multihopTest))
    )

  /**
   * Get instructions for downloading datasets.
   */
  def downloadInstructions: String =
    """
      |=== Dataset Download Instructions ===
      |
      |Run the download script:
      |  ./scripts/download-datasets.sh all
      |
      |Or download individually:
      |  ./scripts/download-datasets.sh ragbench    # RAGBench from Hugging Face
      |  ./scripts/download-datasets.sh multihop    # MultiHop-RAG from GitHub
      |
      |Manual download:
      |
      |1. RAGBench:
      |   - Visit: https://huggingface.co/datasets/rungalileo/ragbench
      |   - Download test.jsonl and train.jsonl
      |   - Place in: data/datasets/ragbench/
      |
      |2. MultiHop-RAG:
      |   - Clone: https://github.com/yixuantt/MultiHop-RAG
      |   - Copy dataset to: data/datasets/multihop-rag/
      |""".stripMargin
}
