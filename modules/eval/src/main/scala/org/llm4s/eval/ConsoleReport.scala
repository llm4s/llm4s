package org.llm4s.eval

import org.llm4s.annotation.Experimental

import java.time.Duration
import java.util.Locale

/**
 * A run as plain text for a terminal or a CI log: what ran, each metric, the cases that failed, erred or were missing,
 * and the cost. It rounds for display; the record never does.
 */
@Experimental
object ConsoleReport {

  /** At most this many failed, erred or missing cases are listed; the rest are counted. */
  val MaxListedCases: Int = 20

  /** The report. Print it with `println`. */
  def render(run: EvalRun): String = {
    val h                     = run.header
    val sb                    = new StringBuilder
    def line(s: String): Unit = { sb.append(s); sb.append('\n') }

    line(
      s"llm4s-eval: ${h.dataset.name} (${h.dataset.cases} cases, version ${h.dataset.version.value.take(12)}) " +
        s"on ${h.target.name} ${h.target.version}" + (if (h.repeats > 1) s", ${h.repeats} repeats" else "")
    )
    line(h.outcome match {
      case RunOutcome.Complete        => "outcome: complete"
      case RunOutcome.Partial(reason) => s"outcome: partial: $reason"
    })
    line("")

    val nameWidth = (run.metrics.map(_.name.length) :+ "metric".length).max
    def row(cells: Seq[String]): String =
      cells.head.padTo(nameWidth, ' ') + cells.tail
        .zip(Seq(6, 7, 8, 7, 10))
        .map { case (c, w) =>
          " " * math.max(1, w - c.length + 1) + c
        }
        .mkString
    line(row(Seq("metric", "n", "errors", "missing", "mean", "pass rate")))
    run.metrics.foreach { m =>
      line(
        row(
          Seq(
            m.name,
            m.n.toString,
            m.errors.toString,
            m.missing.toString,
            m.mean.fold("-")(fixed),
            m.passRate.fold("-")(percent)
          )
        )
      )
    }

    val intervals = run.metrics.filter(m => m.meanInterval.isDefined || m.passRateInterval.isDefined)
    if (intervals.nonEmpty) {
      line("")
      line("95% intervals:")
      intervals.foreach { m =>
        val parts = m.meanInterval.map(i => s"mean [${fixed(i.lower)}, ${fixed(i.upper)}]").toVector ++
          m.passRateInterval.map(i => s"pass rate [${percent(i.lower)}, ${percent(i.upper)}]")
        line(s"  ${m.name}: ${parts.mkString(", ")}")
      }
    }

    val problems = run.cases.flatMap { c =>
      c.error.map(e => s"  ${c.exampleId.value}: $e").toVector ++
        c.scores.toVector.sortBy(_._1).flatMap { case (name, perRepeat) =>
          val problems = perRepeat.map {
            case Left(e)                              => Some(s"error: $e")
            case Right(s) if s.passed.contains(false) => Some(s"fail${s.reason.fold("")(r => s": $r")}")
            case Right(_)                             => None
          }
          // one problem on every repeat (a case scorer's is written into each) is listed once; others name their repeat
          if (perRepeat.size > 1 && problems.forall(_.isDefined) && problems.distinct.size == 1)
            problems.head.map(p => s"  ${c.exampleId.value} $name: $p (every repeat)").toVector
          else
            problems.zipWithIndex.collect { case (Some(p), r) =>
              val repeat = if (perRepeat.size > 1) s" repeat $r" else ""
              s"  ${c.exampleId.value} $name$repeat: $p"
            }
        }
    }
    if (problems.nonEmpty) {
      line("")
      line("failed, erred or missing:")
      problems.take(MaxListedCases).foreach(line)
      if (problems.size > MaxListedCases) line(s"  and ${problems.size - MaxListedCases} more")
    }

    val c        = run.cost
    val tokens   = c.usage.inputTokens + c.usage.outputTokens
    val seconds  = Duration.between(c.startedAt, c.finishedAt).toMillis / 1000.0
    val cost     = c.usage.totalCost.bigDecimal.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString
    val unpriced = if (c.unpricedCalls > 0) s" (${c.unpricedCalls} calls unpriced)" else ""
    line("")
    line(
      s"cost: ${c.calls} calls, ${c.embeddingCalls} embedding calls, $tokens tokens, $$$cost$unpriced, " +
        String.format(Locale.ROOT, "%.1f s", Double.box(seconds))
    )
    sb.toString
  }

  private def fixed(v: Double): String   = String.format(Locale.ROOT, "%.3f", Double.box(v))
  private def percent(v: Double): String = String.format(Locale.ROOT, "%.1f%%", Double.box(v * 100))

  /**
   * The current run's report, then the verdict against `baseline`: passed or failed and why (a partial run, an
   * incomparable metric, each broken threshold), the cases added, removed or whose prompt changed, a model change, and
   * the shared cases whose score moved, worst first: a case that lost its score, then the largest drops.
   */
  def render(current: EvalRun, baseline: EvalRun, verdict: Verdict): String = {
    val sb                                                      = new StringBuilder(render(current))
    def line(s: String): Unit                                   = { sb.append(s); sb.append('\n') }
    def ids(set: Set[org.llm4s.eval.dataset.ExampleId]): String = set.map(_.value).toVector.sorted.mkString(", ")

    line("")
    line(if (verdict.passed) "verdict: passed" else "verdict: failed")
    verdict.partial.foreach(r => line(s"  the run is partial: $r"))
    verdict.removedMetrics.foreach { m =>
      line(s"  $m: metric removed, the baseline has it and this run does not; refresh the baseline")
    }
    verdict.incomparable.foreach { i =>
      line(
        s"  ${i.metric}: incomparable, the scorer changed (${i.change}); refresh the baseline"
      )
    }
    verdict.failures.foreach(f => line(s"  ${f.reason}"))
    if (verdict.added.nonEmpty) line(s"added: ${ids(verdict.added)}")
    if (verdict.removed.nonEmpty) line(s"removed: ${ids(verdict.removed)}")
    if (verdict.promptChanged.nonEmpty) line(s"prompt changed: ${ids(verdict.promptChanged)}")
    verdict.modelsChanged.foreach { c =>
      line(
        s"models changed: ${c.baseline.map(_.asString).mkString(", ")} -> ${c.current.map(_.asString).mkString(", ")}"
      )
    }

    val baselineById = baseline.cases.map(c => c.exampleId -> c).toMap
    val incomparable = verdict.incomparable.map(_.metric).toSet
    def caseMean(c: CaseResult, metric: String): Option[Double] = {
      val entries = c.scores.getOrElse(metric, Vector.empty)
      if (c.outputs.isEmpty || entries.isEmpty || entries.exists(_.isLeft)) None
      else Some(entries.collect { case Right(s) => s.value }.sum / entries.size)
    }
    val metrics = current.header.scorers.map(_.name).filter(n => baseline.header.scorers.exists(_.name == n))
    val moved = for {
      c      <- current.cases
      b      <- baselineById.get(c.exampleId).toVector
      metric <- metrics.filterNot(incomparable)
      before = caseMean(b, metric)
      after  = caseMean(c, metric)
      if before != after
    } yield {
      val key = (before, after) match {
        case (Some(x), Some(y)) => y - x
        case (Some(_), None)    => Double.NegativeInfinity
        case _                  => Double.PositiveInfinity
      }
      val text = s"  ${c.exampleId.value} $metric: ${before.fold("none")(fixed)} -> ${after.fold("none")(fixed)}"
      (key, c.exampleId.value, text)
    }
    if (moved.nonEmpty) {
      line("")
      line("cases that moved, worst first:")
      val sorted = moved.sortBy(m => (m._1, m._2))
      sorted.take(MaxListedCases).foreach(m => line(m._3))
      if (sorted.size > MaxListedCases) line(s"  and ${sorted.size - MaxListedCases} more")
    }
    sb.toString
  }
}
