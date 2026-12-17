package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result

/** The cosine similarity the embedding scorers share: [[EmbeddingSimilarity]] and [[SelfConsistency.embedding]]. */
private[eval] object Cosine {

  /**
   * The cosine similarity of `a` and `b`, in [-1, 1], or the error when either has no direction (all zeros) or a
   * component that is not finite.
   *
   * Each vector is first divided by its largest component, so no square overflows or underflows, whatever the
   * magnitude. The dot product is then divided by one square root of the product of the squared norms, not by the
   * product of two roots (#4105): `sqrt(x * x)` is exactly `x`, so a vector scores exactly 1.0 against itself, where
   * `sqrt(2) * sqrt(2)`, `2.0000000000000004`, made `(1, 1)` score 0.9999999999999998 and fail a `passAt` of 1.0.
   */
  def of(a: Seq[Double], b: Seq[Double]): Result[Double] =
    if (a.exists(x => x.isNaN || x.isInfinite) || b.exists(x => x.isNaN || x.isInfinite))
      Left(ProcessingError("embedding", "an embedding has a component that is not finite"))
    else
      (scaled(a), scaled(b)) match {
        case (Some(x), Some(y)) =>
          val dot   = x.lazyZip(y).map(_ * _).sum
          val norms = math.sqrt(x.map(c => c * c).sum * y.map(c => c * c).sum)
          Right(math.max(-1.0, math.min(1.0, dot / norms)))
        case _ => Left(ProcessingError("embedding", "an embedding is all zeros, so has no direction"))
      }

  /** `v` divided by its largest component's magnitude, so that component is 1; `None` for a zero vector. */
  private def scaled(v: Seq[Double]): Option[Seq[Double]] = {
    val largest = v.map(math.abs).maxOption.getOrElse(0.0)
    if (largest == 0.0) None else Some(v.map(_ / largest))
  }
}
