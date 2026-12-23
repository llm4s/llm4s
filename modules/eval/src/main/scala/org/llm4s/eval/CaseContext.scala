package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.trace.{ NoOpTracing, Tracing }

/**
 * What a target and its scorers get for one case of a run.
 *
 * @param exampleId the case
 * @param repeat    which repeat of the case this is, from 0 (see `EvalOptions.repeats`)
 * @param seed      this repeat's seed, drawn from the run's seed, the case's id and the repeat, so concurrency never
 *                  changes it: repeat 0's is the first 8 bytes of the sha-256 of `"<run seed>\u0000<example id>"`, and
 *                  repeat `r`'s of `"<run seed>\u0000<example id>\u0000<r>"`
 * @param meter     the case meter: records the calls made for this case, for attribution only (see [[Meter]])
 * @param tracing   the run's tracing
 */
@Experimental
final case class CaseContext private (
  exampleId: ExampleId,
  repeat: Int,
  seed: Long,
  meter: Meter,
  tracing: Tracing
) {
  def withExampleId(exampleId: ExampleId): CaseContext = copy(exampleId = exampleId)
  def withRepeat(repeat: Int): CaseContext             = copy(repeat = repeat)
  def withSeed(seed: Long): CaseContext                = copy(seed = seed)
  def withMeter(meter: Meter): CaseContext             = copy(meter = meter)
  def withTracing(tracing: Tracing): CaseContext       = copy(tracing = tracing)
}

object CaseContext {

  /** A context; the defaults (repeat 0, seed 0, a fresh meter, no tracing) suit a scorer's own tests. */
  def apply(
    exampleId: ExampleId,
    repeat: Int = 0,
    seed: Long = 0L,
    meter: Meter = new Meter,
    tracing: Tracing = new NoOpTracing()
  ): CaseContext = new CaseContext(exampleId, repeat, seed, meter, tracing)
}
