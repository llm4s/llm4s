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
        s"on ${h.target.name} ${h.target.version}"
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
            m.mean.fold("-")(v => String.format(Locale.ROOT, "%.3f", Double.box(v))),
            m.passRate.fold("-")(v => String.format(Locale.ROOT, "%.1f%%", Double.box(v * 100)))
          )
        )
      )
    }

    val problems = run.cases.flatMap { c =>
      c.error.map(e => s"  ${c.exampleId.value}: $e").toVector ++
        c.scores.toVector.sortBy(_._1).flatMap { case (name, perRepeat) =>
          perRepeat.zipWithIndex.collect {
            case (Left(e), _) => s"  ${c.exampleId.value} $name: error: $e"
            case (Right(s), _) if s.passed.contains(false) =>
              s"  ${c.exampleId.value} $name: fail${s.reason.fold("")(r => s": $r")}"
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
}
