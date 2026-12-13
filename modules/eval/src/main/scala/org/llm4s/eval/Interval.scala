package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

/**
 * A 95% interval around a metric's mean or pass rate (docs/design/llm4s-eval.md, "Intervals where they are cheap").
 *
 * @param lower its lower end
 * @param upper its upper end, never below `lower`
 */
@Experimental
final case class Interval private (lower: Double, upper: Double)

object Interval {

  /** Built by llm4s only where `lower <= upper` holds; [[of]] checks it. */
  private[eval] def apply(lower: Double, upper: Double): Interval = new Interval(lower, upper)

  /** An interval, refused unless both ends are numbers and `lower` is not above `upper`, as the record reader requires. */
  def of(lower: Double, upper: Double): Result[Interval] =
    if (lower.isNaN || upper.isNaN || lower.isInfinite || upper.isInfinite)
      Left(ValidationError("interval", s"the ends of an interval are finite numbers, but were $lower and $upper"))
    else if (lower > upper) Left(ValidationError("interval", s"lower end $lower is above upper end $upper"))
    else Right(new Interval(lower, upper))

  /** The z value of a two-sided 95% interval. */
  private val Z = 1.959963984540054

  /** How many resamples a mean's bootstrap draws. */
  val Resamples: Int = 1000

  /**
   * The 95% Wilson score interval of `passed` out of `n`, in closed form: sound at small `n` and at 0% or 100%, where
   * its end is exactly 0 or 1. `None` for no cases.
   */
  private[eval] def wilson(passed: Int, n: Int): Option[Interval] =
    if (n <= 0) None
    else {
      val p      = passed.toDouble / n
      val z2     = Z * Z
      val denom  = 1.0 + z2 / n
      val center = (p + z2 / (2.0 * n)) / denom
      val half   = (Z / denom) * math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n))
      Some(
        Interval(
          if (passed <= 0) 0.0 else math.max(0.0, center - half),
          if (passed >= n) 1.0 else math.min(1.0, center + half)
        )
      )
    }

  /**
   * A 95% percentile bootstrap of the mean of every score: [[Resamples]] resamples of the cases, drawn with replacement
   * from `seed`, each resample's mean over all the scores of the cases drawn (a case's repeats stay together), and the
   * 26th and 975th of the sorted means. A case's index is the unsigned remainder of a SplitMix64 draw by the number of
   * cases, so the interval is the same on every JVM. `None` for no cases.
   */
  private[eval] def bootstrap(cases: Vector[Vector[Double]], seed: Long): Option[Interval] = {
    val units = cases.filter(_.nonEmpty)
    if (units.isEmpty) None
    else {
      val n     = units.size.toLong
      var state = seed
      val means = Array.fill(Resamples) {
        var total = 0.0
        var count = 0
        var j     = 0L
        while (j < n) {
          val (next, draw) = splitMix(state)
          state = next
          units(java.lang.Long.remainderUnsigned(draw, n).toInt).foreach { v =>
            total += v
            count += 1
          }
          j += 1
        }
        total / count
      }
      java.util.Arrays.sort(means)
      val cut = Resamples / 40 // 2.5% of the resamples fall below the interval, and 2.5% above it
      Some(Interval(means(cut), means(Resamples - cut - 1)))
    }
  }

  /** One step of SplitMix64: the next state and its output. */
  private[eval] def splitMix(state: Long): (Long, Long) = {
    val next = state + 0x9e3779b97f4a7c15L
    var z    = next
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL
    (next, z ^ (z >>> 31))
  }
}
