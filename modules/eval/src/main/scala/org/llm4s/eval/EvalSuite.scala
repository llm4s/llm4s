package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.Dataset
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.{ ConfigMap, Outcome, TestSuiteMixin }
import upickle.default.{ ReadWriter, Writer }

import java.nio.file.{ Files, Path, Paths }
import scala.util.{ DynamicVariable, Try }

/**
 * An evaluation as a ScalaTest test, gated on a committed baseline (docs/design/llm4s-eval.md, "Baselines and CI").
 * Needs ScalaTest on the classpath: `llm4s-eval` declares it optional.
 *
 * {{{
 * class SupportBotEval extends AnyFunSuite with EvalSuite {
 *   evaluate("support bot")(
 *     dataset = DatasetFile.readJsonl[String, String](Paths.get("eval/support.jsonl"), "support"),
 *     target = target,
 *     scorers = Seq(Scorers.contains("refund")),
 *     baseline = Paths.get("src/test/resources/eval/baselines/support.json"),
 *     thresholds = Seq(Threshold.NoNewFailures("contains.refund"))
 *   )
 * }
 * }}}
 *
 * Each `evaluate` registers one test. It runs the evaluation, writes the run record and a JUnit report under
 * [[evalOutputDir]], and fails with the console report when [[Regression.check]] fails. Run with
 * `testOnly *SupportBotEval -- -Dllm4s.eval.update=true`, ScalaTest's own config map, to write the run as the baseline
 * instead, for review in the pull request's diff. The library reads no environment variable or system property.
 */
@Experimental
trait EvalSuite extends TestSuiteMixin { this: AnyFunSuite =>

  /** Where the run records and JUnit reports go: `target/eval/`, relative to the test's working directory. */
  protected def evalOutputDir: Path = Paths.get("target", "eval")

  private val evalConfig = new DynamicVariable[ConfigMap](ConfigMap.empty)

  // the file name each registered test writes to, and the test's name: two that collide would overwrite each other
  private val evalFiles = scala.collection.mutable.Map.empty[String, String]

  abstract override def withFixture(test: NoArgTest): Outcome =
    evalConfig.withValue(test.configMap)(super.withFixture(test))

  /**
   * Registers the test `name`. The dataset is a `Result`, so a file that fails to load fails the test, before any call.
   */
  def evaluate[I: Writer, R: Writer, O: ReadWriter](name: String)(
    dataset: => Result[Dataset[I, R]],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    baseline: Path,
    thresholds: Seq[Threshold],
    options: EvalOptions = EvalOptions()
  ): Unit = {
    val file  = EvalSuite.filesOf(suiteId, name)
    val clash = evalFiles.get(file)
    evalFiles.getOrElseUpdate(file, name)
    test(name) {
      clash match {
        case Some(other) =>
          fail(s"$name: writes the same files under $evalOutputDir as the test '$other' ($file); rename one")
        case None =>
          val update = evalConfig.value.get(EvalSuite.UpdateKey).exists(_.toString.trim.equalsIgnoreCase("true"))
          EvalSuite.evaluate(
            name,
            file,
            dataset,
            target,
            scorers,
            baseline,
            thresholds,
            options,
            evalOutputDir,
            update
          ) match {
            case Left(message) => fail(message)
            case Right(report) => info(report)
          }
      }
    }
  }
}

@Experimental
object EvalSuite {

  /** The config-map key that writes the run as the baseline: `-Dllm4s.eval.update=true`. */
  val UpdateKey: String = "llm4s.eval.update"

  /** A suite's or test's name as part of a file name: lowercased, every character outside `[a-z0-9_.-]` replaced by `_`. */
  private[eval] def fileName(name: String): String = name.toLowerCase(java.util.Locale.ROOT).map { c =>
    if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-') c else '_'
  }

  /**
   * The stem of a test's files: the suite id as [[fileName]] maps it, the first 8 hex digits of the sha-256 of the raw
   * suite id (so ids that map alike, `pkg.Foo$Bar` and `pkg.Foo_Bar`, or ones differing only in case, keep apart), and
   * the test name as [[fileName]] maps it, joined by `+`, which no part can hold.
   */
  private[eval] def filesOf(suiteId: String, name: String): String = {
    val hash = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(suiteId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .take(4)
      .map(b => f"${b & 0xff}%02x")
      .mkString
    s"${fileName(suiteId)}+$hash+${fileName(name)}"
  }

  /** The test's work: the console report on success, why it failed otherwise. */
  private[eval] def evaluate[I: Writer, R: Writer, O: ReadWriter](
    name: String,
    file: String,
    dataset: => Result[Dataset[I, R]],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    baseline: Path,
    thresholds: Seq[Threshold],
    options: EvalOptions,
    outputDir: Path,
    update: Boolean
  ): Either[String, String] = {
    val junit  = outputDir.resolve(s"$file.junit.xml")
    val record = outputDir.resolve(s"$file.json")
    for {
      // the files of an earlier run would no longer describe this one, whether or not this one gets far enough to write
      _ <- Try { Files.deleteIfExists(junit); Files.deleteIfExists(record) }.toEither.left
        .map(e => s"$name: cannot remove the files of an earlier run under $outputDir: ${e.getMessage}")
      data <- dataset.left.map(e => s"$name: the dataset did not load: ${e.formatted}")
      run  <- Eval.run(data, target, scorers, options).left.map(e => s"$name: the run did not start: ${e.formatted}")
      _ <- EvalRun
        .write(run, record)
        .left
        .map(e => s"$name: ${e.formatted}")
      report <-
        if (update) updateBaseline(name, run, baseline)
        else compare(name, run, baseline, thresholds, junit)
    } yield report
  }

  private def updateBaseline(name: String, run: EvalRun, baseline: Path): Either[String, String] = {
    // a baseline that scored nothing on a metric would gate nothing on it: refuse it, naming the metric
    val unscored = run.metrics.filter(_.n == 0).map(_.name)
    run.header.outcome match {
      case RunOutcome.Partial(reason) =>
        Left(
          s"$name: the run is partial ($reason); a partial run is not written as a baseline\n${ConsoleReport.render(run)}"
        )
      case _ if run.cases.isEmpty =>
        Left(s"$name: the run has no case; an empty run is not written as a baseline\n${ConsoleReport.render(run)}")
      case _ if run.cases.exists(_.outputs.isEmpty) =>
        val ids = run.cases.filter(_.outputs.isEmpty).map(_.exampleId.value)
        Left(
          s"$name: the target gave no output for ${ids.mkString(", ")}; a run with missing cases is not written as a " +
            s"baseline (scorer errors are allowed)\n${ConsoleReport.render(run)}"
        )
      case _ if unscored.nonEmpty =>
        Left(
          s"$name: no case was scored on ${unscored.mkString(", ")}; such a run is not written as a baseline " +
            s"(check the target's and judge's errors)\n${ConsoleReport.render(run)}"
        )
      case RunOutcome.Complete =>
        EvalRun
          .write(run, baseline)
          .left
          .map(e => s"$name: ${e.formatted}")
          .map(_ => s"baseline written to $baseline; review it in the diff\n${ConsoleReport.render(run)}")
    }
  }

  private def compare(
    name: String,
    run: EvalRun,
    baseline: Path,
    thresholds: Seq[Threshold],
    junit: Path
  ): Either[String, String] =
    if (!Files.exists(baseline))
      Left(
        s"$name: no baseline at $baseline. Write one with `testOnly <this suite> -- -D$UpdateKey=true`, then commit it." +
          s"\n${ConsoleReport.render(run)}"
      )
    else
      for {
        before <- EvalRun.read(baseline).left.map(e => s"$name: cannot read the baseline at $baseline: ${e.formatted}")
        verdict = Regression.check(run, before, thresholds)
        _ <- JUnitReport.write(name, thresholds, verdict, junit).left.map(e => s"$name: ${e.formatted}")
        report = ConsoleReport.render(run, before, verdict)
        result <- if (verdict.passed) Right(report) else Left(s"$name: the evaluation regressed\n$report")
      } yield result
}
