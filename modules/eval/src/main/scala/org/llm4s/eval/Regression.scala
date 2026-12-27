package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.types.ProviderModelTypes.ModelName

import java.util.Locale

/**
 * A rule a run must keep against its baseline (docs/design/llm4s-eval.md, "Baselines and CI"). Each names a metric, a
 * scorer's name. Values are compared with a tolerance of 1e-9, so a drop of 0.05 from 0.8 to 0.75 is a drop of 0.05.
 */
@Experimental
enum Threshold {

  /** The current run's mean is at least `min`. */
  case MinMean(metric: String, min: Double)

  /** The baseline's mean minus the current run's, over the cases both have scored, is at most `drop`. */
  case MaxDrop(metric: String, drop: Double)

  /** The current run's pass rate is at least `min`; needs a pass/fail metric. */
  case MinPassRate(metric: String, min: Double)

  /** No case that passed in the baseline fails now; needs a pass/fail metric. */
  case NoNewFailures(metric: String)

  /**
   * At most `extra` baseline cases are bad now: gone from the current run, with no output, or with an erring or missing
   * score (0 without this). This is an absolute count of bad baseline cases, not "errors plus missing over the shared
   * cases exceeds the baseline's" as the design first said. The one case that does not count is a non-judge scorer's
   * error on a case with an output in both runs, such as `exactMatch` on a case with no reference. The cost: one flaky
   * judge call or target failure is a bad case, so it blocks a baseline update, and a committed baseline with a missing
   * output fails every check until it is refreshed.
   */
  case MaxErrors(metric: String, extra: Int)

  /** The metric this threshold reads. */
  def metric: String

  /** Whether it compares with the baseline, so it is not checked on a metric whose scorer changed. */
  private[eval] def relative: Boolean = this match {
    case _: MinMean | _: MinPassRate => false
    case _                           => true
  }

  /** The threshold as a person reads it. */
  def describe: String = this match {
    case MinMean(m, min)     => s"$m: mean at least ${Regression.exact(min)}"
    case MaxDrop(m, drop)    => s"$m: mean drops by at most ${Regression.exact(drop)}"
    case MinPassRate(m, min) => s"$m: pass rate at least ${Regression.exact(min)}"
    case NoNewFailures(m)    => s"$m: no case that passed in the baseline fails"
    case MaxErrors(m, extra) => s"$m: at most $extra baseline cases bad now"
  }
}

/**
 * A threshold the current run broke, or a rule every check keeps: the baseline is one update would write (`metric`
 * empty), no baseline case is bad now, and no case only the current run has is missing its output or got an error from
 * a judge.
 *
 * @param metric    the metric; empty for the baseline rule, a failure of the whole baseline
 * @param threshold the threshold broken; `None` for the errors rule, when no [[Threshold.MaxErrors]] names the metric
 * @param reason    why, for a person
 * @param cases     the cases that broke it: newly failing ones, baseline cases bad now, or added cases with no output or
 *                  a judge's error
 */
@Experimental
final case class ThresholdFailure private[eval] (
  metric: String,
  threshold: Option[Threshold],
  reason: String,
  cases: Vector[ExampleId]
)

/**
 * A metric whose scorer changed (another judge model, rubric or version), so its scores cannot be compared with the
 * baseline's until the baseline is refreshed.
 */
@Experimental
final case class Incomparable private[eval] (metric: String, baseline: ScorerFingerprint, current: ScorerFingerprint) {

  /** What changed, field by field: the version, and the judge's model, rubric hash or options. */
  def change: String = {
    def judge(f: ScorerFingerprint, part: JudgeRecord => String): String = f.judge.fold("none")(part)
    val fields = Vector(
      ("version", baseline.version, current.version),
      ("judge model", judge(baseline, _.model.asString), judge(current, _.model.asString)),
      ("rubric hash", judge(baseline, _.rubricHash), judge(current, _.rubricHash)),
      (
        "judge options",
        judge(baseline, j => CanonicalJson.write(j.options)),
        judge(current, j => CanonicalJson.write(j.options))
      )
    )
    val changed = fields.collect { case (field, b, c) if b != c => s"$field $b to $c" }
    if (changed.isEmpty) "the fingerprint" else changed.mkString(", ")
  }
}

/** The models that answered, when they differ: the change being measured, which does not fail the check. */
@Experimental
final case class ModelChange private[eval] (baseline: Vector[ModelName], current: Vector[ModelName])

/**
 * The outcome of [[Regression.check]].
 *
 * @param passed        no failure, no incomparable or removed metric, and a complete current run
 * @param partial       why the current run is partial, which fails the check whatever the thresholds say
 * @param failures      the thresholds and rules broken
 * @param incomparable  metrics whose scorer changed
 * @param removedMetrics metrics only the baseline has (a scorer dropped or renamed): they fail until it is refreshed
 * @param added         cases only the current run has
 * @param removed       cases only the baseline has; each counts as missing in the errors rule
 * @param promptChanged shared cases whose prompt hash differs (both runs have one)
 * @param modelsChanged the models that answered, when they differ
 */
@Experimental
final case class Verdict private[eval] (
  passed: Boolean,
  partial: Option[String],
  failures: Vector[ThresholdFailure],
  incomparable: Vector[Incomparable],
  removedMetrics: Vector[String],
  added: Set[ExampleId],
  removed: Set[ExampleId],
  promptChanged: Set[ExampleId],
  modelsChanged: Option[ModelChange]
)

/** Compares a run with its baseline (docs/design/llm4s-eval.md, "Baselines and CI"). */
@Experimental
object Regression {

  private val Tolerance = 1e-9

  private[eval] def show(d: Double): String = String.format(Locale.ROOT, "%.4f", Double.box(d))

  /** A threshold's value as given, at full precision, so two thresholds that differ never read the same. */
  private[eval] def exact(d: Double): String =
    if (d.isNaN || d.isInfinite) d.toString else java.math.BigDecimal.valueOf(d).toPlainString

  /** How one case did on one metric. */
  private enum Status {
    case Passed, Failed, Graded, Bad
  }

  private def status(c: CaseResult, metric: String): Status = {
    val entries = c.scores.getOrElse(metric, Vector.empty)
    if (c.outputs.isEmpty || entries.isEmpty || entries.exists(_.isLeft)) Status.Bad
    else {
      val flags = entries.collect { case Right(s) => s.passed }
      if (flags.exists(_.isEmpty)) Status.Graded
      else if (flags.forall(_.contains(true))) Status.Passed
      else Status.Failed
    }
  }

  /** A case's mean over its repeats on one metric; `None` with no output, or with an erring or missing score. */
  private[eval] def caseMean(c: CaseResult, metric: String): Option[Double] =
    if (status(c, metric) == Status.Bad) None
    else {
      val values = c.scores(metric).collect { case Right(s) => s.value }
      Some(values.sum / values.size)
    }

  /**
   * The one bad shape a baseline may hold: a case with an output on which a scorer that is not a judge erred, such as
   * `exactMatch` on a case with no reference. Everything else bad (no output, a judge's error) is a problem of the run.
   */
  private def excused(c: CaseResult, scorer: ScorerFingerprint): Boolean =
    scorer.judge.isEmpty && c.outputs.nonEmpty && c.scores.getOrElse(scorer.name, Vector.empty).exists(_.isLeft)

  /** Per judge (a scorer whose fingerprint names one), the cases it erred on, when there are any. */
  private def judgeErrors(
    scorers: Vector[ScorerFingerprint],
    cases: Vector[CaseResult]
  ): Vector[(ScorerFingerprint, Vector[CaseResult])] =
    scorers.filter(_.judge.isDefined).flatMap { f =>
      val erred = cases.filter(_.scores.getOrElse(f.name, Vector.empty).exists(_.isLeft))
      if (erred.isEmpty) None else Some(f -> erred)
    }

  /**
   * Why `run` is not a baseline: empty when it is one. `EvalSuite`'s update refuses to write a run with a problem, and
   * [[check]] fails against a baseline with one, so a baseline committed by hand keeps the same rule. A problem is no
   * case, no scorer, a case with no output (the target failed), an error from a judge (an outage or a rate limit must
   * not become the reference), or a metric scored on no case. A scorer that is not a judge may err on a case with an
   * output: `exactMatch` does on a case with no reference. A partial run is a problem too.
   */
  def baselineProblems(run: EvalRun): Vector[String] = {
    def ids(cs: Vector[CaseResult]): String = cs.map(_.exampleId.value).sorted.mkString(", ")
    val cases                               = run.cases
    val scorers                             = run.header.scorers.sortBy(_.name)
    val missing                             = cases.filter(_.outputs.isEmpty)
    Vector(
      run.header.outcome match {
        case RunOutcome.Partial(reason) => Some(s"the run is partial ($reason)")
        case RunOutcome.Complete        => None
      },
      if (cases.isEmpty) Some("no case") else None,
      if (scorers.isEmpty) Some("no scorer") else None,
      if (missing.nonEmpty) Some(s"no output (the target failed) for ${ids(missing)}") else None
    ).flatten ++
      judgeErrors(scorers, cases).map { case (f, erred) =>
        s"the judge ${f.name} erred on ${ids(erred)}"
      } ++
      (if (cases.isEmpty) Vector.empty
       else
         scorers
           .filter(f => cases.forall(c => status(c, f.name) == Status.Bad))
           .map(f => s"no case was scored on ${f.name}"))
  }

  /**
   * Checks `current` against `baseline` under `thresholds`. Comparison is per case id over the cases both runs have.
   * The check fails when the current run is partial, when a metric is incomparable or only the baseline has it, when a
   * threshold is broken (or names a metric a run lacks, or reads a pass rate of a graded metric), and when more baseline
   * cases are bad now on a metric (gone, no output, or an erring or missing score) than [[Threshold.MaxErrors]] allows (0
   * without one); the one case that does not count is a non-judge scorer's error on a case with an output, in both
   * runs. And it fails against a baseline with any of [[baselineProblems]], which `EvalSuite`'s update refuses.
   */
  def check(current: EvalRun, baseline: EvalRun, thresholds: Seq[Threshold]): Verdict = {
    val currentById  = current.cases.map(c => c.exampleId -> c).toMap
    val baselineById = baseline.cases.map(c => c.exampleId -> c).toMap
    val shared       = current.cases.map(_.exampleId).filter(baselineById.contains).sortBy(_.value)
    val removed      = baseline.cases.map(_.exampleId).filterNot(currentById.contains).sortBy(_.value)

    val currentScorers  = current.header.scorers.map(s => s.name -> s).toMap
    val baselineScorers = baseline.header.scorers.map(s => s.name -> s).toMap
    val incomparable = current.header.scorers.sortBy(_.name).flatMap { c =>
      baselineScorers.get(c.name).filter(_ != c).map(b => Incomparable(c.name, b, c))
    }
    val incomparableNames = incomparable.map(_.metric).toSet
    // a metric only the baseline has: a dropped scorer would otherwise stop being checked without a word
    val removedMetrics = baseline.header.scorers.map(_.name).filterNot(currentScorers.contains).sorted
    // metrics both runs have with the same scorer: the ones a relative rule can read
    val comparable =
      currentScorers.keySet.intersect(baselineScorers.keySet).diff(incomparableNames).toVector.sorted

    // the baseline's mean and the current run's, over the same cases: a case only one run scored is in neither mean
    def sharedMeans(metric: String): Option[(Double, Double)] = {
      val pairs = shared.flatMap(id => caseMean(baselineById(id), metric).zip(caseMean(currentById(id), metric)))
      if (pairs.isEmpty) None else Some((pairs.map(_._1).sum / pairs.size, pairs.map(_._2).sum / pairs.size))
    }
    def graded(metric: String): Boolean = {
      val scores = (current.cases ++ baseline.cases).flatMap(_.scores.getOrElse(metric, Vector.empty)).collect {
        case Right(s) => s
      }
      scores.nonEmpty && scores.forall(_.passed.isEmpty)
    }

    def fail(t: Threshold, reason: String, cases: Vector[ExampleId] = Vector.empty) =
      Some(ThresholdFailure(t.metric, Some(t), reason, cases))

    def errorsRule(metric: String, extra: Int, t: Option[Threshold]): Option[ThresholdFailure] = {
      val scorer = baselineScorers(metric)
      // every baseline case bad now (gone, no output, or an erring or missing score) counts, unless it is bad in the one
      // excused way in both runs: a non-judge scorer's error on a case with an output. A case whose output is gone
      // now always counts, whatever the baseline held.
      def badNow(b: CaseResult): Boolean = currentById.get(b.exampleId) match {
        case None    => true
        case Some(c) => status(c, metric) == Status.Bad && !(excused(b, scorer) && excused(c, scorer))
      }
      val newly = baseline.cases.sortBy(_.exampleId.value).filter(badNow).map(_.exampleId)
      if (newly.size <= extra) None
      else {
        val allowed = if (extra == 0) "" else s" (allowed $extra)"
        Some(
          ThresholdFailure(
            metric,
            t,
            s"$metric: ${newly.size} baseline cases are bad now (gone, no output, or an erring or missing score)$allowed: " +
              newly.map(_.value).mkString(", "),
            newly
          )
        )
      }
    }

    def one(t: Threshold): Option[ThresholdFailure] = {
      val m            = t.metric
      lazy val summary = current.metric(m)
      val inCurrent    = currentScorers.contains(m)
      val inBaseline   = baselineScorers.contains(m)
      val relative     = t.relative
      val values = t match {
        case Threshold.MinMean(_, v)     => Seq(v)
        case Threshold.MaxDrop(_, v)     => Seq(v)
        case Threshold.MinPassRate(_, v) => Seq(v)
        case _                           => Seq.empty
      }
      val negative = t match {
        case Threshold.MaxErrors(_, extra) => extra < 0
        case _                             => values.exists(_ < 0)
      }
      if (values.exists(v => v.isNaN || v.isInfinite)) fail(t, s"${t.describe}: the value is not a finite number")
      else if (negative) fail(t, s"${t.describe}: the value is negative")
      else if (!inCurrent) fail(t, s"${t.describe}: the current run has no metric $m")
      else if (relative && !inBaseline) fail(t, s"${t.describe}: the baseline has no metric $m; refresh it")
      else if (relative && incomparableNames.contains(m)) None // reported as incomparable
      else
        t match {
          case Threshold.MinMean(_, min) =>
            summary.flatMap(_.mean) match {
              case None                                 => fail(t, s"${t.describe}: $m has no mean")
              case Some(mean) if mean < min - Tolerance => fail(t, s"${t.describe}: the mean is ${show(mean)}")
              case _                                    => None
            }
          case Threshold.MinPassRate(_, min) =>
            summary.flatMap(_.passRate) match {
              case None if graded(m)                    => fail(t, s"${t.describe}: $m is graded, with no pass/fail")
              case None                                 => fail(t, s"${t.describe}: $m has no pass rate")
              case Some(rate) if rate < min - Tolerance => fail(t, s"${t.describe}: the pass rate is ${show(rate)}")
              case _                                    => None
            }
          case Threshold.MaxDrop(_, drop) =>
            sharedMeans(m) match {
              case Some((b, c)) if b - c > drop + Tolerance =>
                fail(t, s"${t.describe}: over the cases both runs scored it fell from ${show(b)} to ${show(c)}")
              case Some(_) => None
              case None    => fail(t, s"${t.describe}: no case has a score in both runs to compare")
            }
          case Threshold.NoNewFailures(_) =>
            if (graded(m)) fail(t, s"${t.describe}: $m is graded, with no pass/fail")
            else {
              val newly = shared.filter(id =>
                status(baselineById(id), m) == Status.Passed && status(currentById(id), m) == Status.Failed
              )
              if (newly.isEmpty) None
              else
                fail(
                  t,
                  s"${t.describe}: ${newly.map(_.value).mkString(", ")} passed in the baseline and fail now",
                  newly
                )
            }
          case Threshold.MaxErrors(_, extra) => errorsRule(m, extra, Some(t))
        }
    }

    // by how it reads, so a threshold listed twice is checked once even when its value is NaN (which equals nothing)
    val distinct       = thresholds.distinctBy(_.describe)
    val explicitErrors = distinct.collect { case Threshold.MaxErrors(m, _) => m }.toSet
    val ruleFailures   = comparable.filterNot(explicitErrors).flatMap(errorsRule(_, 0, None))
    // a baseline update would not write gates nothing reliable, whoever committed it
    val problems = baselineProblems(baseline)
    val notABaseline =
      if (problems.isEmpty) Vector.empty
      else
        Vector(
          ThresholdFailure(
            "",
            None,
            s"the baseline is not one update would write: ${problems.mkString("; ")}; refresh it",
            Vector.empty
          )
        )
    // a case only the current run has, which a judge erred on, is left out of every mean: an outage on exactly the new
    // bad answers would otherwise raise one, so it fails as it would in a baseline
    val addedIds = currentById.keySet -- baselineById.keySet
    val addedJudgeErrors =
      judgeErrors(current.header.scorers.sortBy(_.name), current.cases.filter(c => addedIds.contains(c.exampleId)))
        .map { case (f, erred) =>
          val ids = erred.map(_.exampleId).sortBy(_.value)
          ThresholdFailure(
            f.name,
            None,
            s"${f.name}: the judge erred on cases the baseline lacks: ${ids.map(_.value).mkString(", ")}",
            ids
          )
        }
    // a case only the current run has with no output (the target failed or timed out) is left out of every mean too,
    // so a target failing on exactly the new cases would pass any threshold: it fails, per metric, whatever MaxErrors
    val addedMissing = current.cases.filter(c => addedIds.contains(c.exampleId) && c.outputs.isEmpty)
    val addedMissingFailures =
      if (addedMissing.isEmpty) Vector.empty
      else {
        val ids = addedMissing.map(_.exampleId).sortBy(_.value)
        current.header.scorers.map(_.name).sorted.map { m =>
          ThresholdFailure(
            m,
            None,
            s"$m: the target gave no output for cases the baseline lacks: ${ids.map(_.value).mkString(", ")}",
            ids
          )
        }
      }
    val failures =
      notABaseline ++ ruleFailures ++ addedJudgeErrors ++ addedMissingFailures ++ distinct.toVector.flatMap(one)

    val partial = current.header.outcome match {
      case RunOutcome.Partial(reason) => Some(reason)
      case RunOutcome.Complete        => None
    }
    val promptChanged = shared.filter { id =>
      (currentById(id).promptHash, baselineById(id).promptHash) match {
        case (Some(c), Some(b)) => c != b
        case _                  => false
      }
    }.toSet
    val models = (current.header.models.distinct.sorted, baseline.header.models.distinct.sorted)

    Verdict(
      passed = partial.isEmpty && failures.isEmpty && incomparable.isEmpty && removedMetrics.isEmpty,
      partial = partial,
      failures = failures,
      incomparable = incomparable,
      removedMetrics = removedMetrics,
      added = currentById.keySet -- baselineById.keySet,
      removed = removed.toSet,
      promptChanged = promptChanged,
      modelsChanged = if (models._1 == models._2) None else Some(ModelChange(models._2, models._1))
    )
  }
}
