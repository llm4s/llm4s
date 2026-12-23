package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.types.Result

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.util.Try

/**
 * A verdict as JUnit XML, which CI systems show as test results (docs/design/llm4s-eval.md, "Baselines and CI"). One
 * `testsuite` named after the evaluation, holding a test case for each check every verdict makes (the run is complete,
 * the baseline is one update would write, no baseline case is bad now and no added case lacks an output or has a judge
 * error, scorers are unchanged), one per threshold, and one failing test case per case that passed in the baseline and
 * fails now. A threshold the check did not compare (a relative one on a metric whose scorer changed) is a skipped test
 * case with its reason, never a pass.
 */
@Experimental
object JUnitReport {

  /** The report for `verdict`, which [[Regression.check]] gave under `thresholds`. */
  def render(name: String, thresholds: Seq[Threshold], verdict: Verdict): String = {
    val builtIn = verdict.failures.filter(_.threshold.isEmpty)
    val checks = Vector(
      ("run is complete", verdict.partial.map(r => s"the run is partial: $r").toVector),
      ("the baseline is one update would write", builtIn.filter(_.metric.isEmpty).map(_.reason)),
      (
        "no baseline case is bad now, no added case lacks an output or has a judge error",
        builtIn.filter(_.metric.nonEmpty).map(_.reason)
      ),
      (
        "scorers are unchanged",
        verdict.incomparable.map(i => s"${i.metric}: the scorer changed (${i.change}); refresh the baseline") ++
          verdict.removedMetrics.map(m => s"$m: in the baseline, not in this run; refresh the baseline")
      )
    )
    // matched by how a threshold reads: a NaN value equals nothing, so `==` would show its failure as a pass
    val incomparable = verdict.incomparable.map(i => i.metric -> i).toMap
    val perThreshold = thresholds.toVector.distinctBy(_.describe).map { t =>
      val problems = verdict.failures.filter(_.threshold.exists(_.describe == t.describe)).map(_.reason)
      // a relative threshold on a metric whose scorer changed is not checked: shown skipped, never as a pass
      val skipped =
        if (problems.nonEmpty || !t.relative) None
        else incomparable.get(t.metric).map(i => s"not compared: the scorer changed (${i.change})")
      (t.describe, problems, skipped)
    }
    val perCase = verdict.failures.distinct
      .collect { case f @ ThresholdFailure(_, Some(_: Threshold.NoNewFailures), _, _) =>
        f.cases.map(id =>
          (
            s"${f.metric}: ${id.value}",
            Vector(s"${id.value} passed in the baseline and fails now"),
            Option.empty[String]
          )
        )
      }
      .flatten
      .distinct
    val cases = checks.map { case (n, p) => (n, p, Option.empty[String]) } ++ perThreshold ++ perCase

    val sb = new StringBuilder
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    sb.append(
      s"""<testsuite name="${escape(name)}" tests="${cases.size}" failures="${cases.count(_._2.nonEmpty)}" """ +
        s"""errors="0" skipped="${cases.count(_._3.isDefined)}">"""
    )
    sb.append('\n')
    cases.foreach { case (test, problems, skipped) =>
      val open = s"""  <testcase classname="${escape(name)}" name="${escape(test)}""""
      if (problems.isEmpty && skipped.isEmpty) sb.append(open).append("/>\n")
      else if (problems.isEmpty) {
        sb.append(open).append(">\n")
        sb.append(s"""    <skipped message="${escape(skipped.getOrElse(""))}"/>\n""")
        sb.append("  </testcase>\n")
      } else {
        val message = problems.mkString("; ")
        sb.append(open).append(">\n")
        sb.append(s"""    <failure message="${escape(message)}">${escape(problems.mkString("\n"))}</failure>\n""")
        sb.append("  </testcase>\n")
      }
    }
    sb.append("</testsuite>\n")
    sb.toString
  }

  /** Writes the report to `path`, replacing it and creating its directories. */
  def write(name: String, thresholds: Seq[Threshold], verdict: Verdict, path: Path): Result[Unit] = {
    val bytes = render(name, thresholds, verdict).getBytes(StandardCharsets.UTF_8)
    Try(Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))).toEither
      .flatMap(_ => DatasetFile.replaceAtomically(path, bytes))
      .left
      .map(e => ProcessingError("eval-junit-write", s"cannot write $path: ${LLMError.describeCause(e)}", Some(e)))
  }

  /** Text as XML 1.0 holds it: markup escaped, and every character XML cannot hold replaced by `?`. */
  private[eval] def escape(text: String): String = {
    val sb = new StringBuilder
    text.codePoints().forEach { cp =>
      cp match {
        case '&'  => sb.append("&amp;")
        case '<'  => sb.append("&lt;")
        case '>'  => sb.append("&gt;")
        case '"'  => sb.append("&quot;")
        case '\'' => sb.append("&apos;")
        case '\t' => sb.append("&#9;")
        case '\n' => sb.append("&#10;")
        case '\r' => sb.append("&#13;")
        case c if (c >= 0x20 && c <= 0xd7ff) || (c >= 0xe000 && c <= 0xfffd) || (c >= 0x10000 && c <= 0x10ffff) =>
          sb.appendAll(Character.toChars(c))
        case _ => sb.append('?')
      }
    }
    sb.toString
  }
}
