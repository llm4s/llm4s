package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.model.{ Completion, EmbeddingResponse, TokenUsage, UsageSummary }

/**
 * Counts the model calls of an evaluation, their tokens and their cost (docs/design/llm4s-eval.md, "Metering").
 *
 * Thread-safe: an agent, a judge or a RAG pipeline may record from other threads. Two kinds are in use. The **run
 * meter** is one `Meter` the caller creates, wraps every client the evaluation uses with [[Eval.meter]], and passes as
 * [[EvalOptions.meter]]; the limits and the run's totals read it. A **case meter** is the one [[CaseContext.meter]]
 * hands a target or scorer; it attributes calls to a case and is never added to the run meter, so no call counts twice.
 *
 *  - A `Completion` with no `estimatedCost` is **unpriced**: its call adds no cost, and `maxCost` cannot be checked.
 *  - A failed call (a `Left`, through a metered client) counts as a call, never as unpriced: it has no cost to be
 *    unknown.
 *  - An embedding call counts under [[embeddingCalls]], with no cost and not as unpriced: an `EmbeddingResponse`
 *    carries none.
 */
@Experimental
final class Meter {
  private val lock                  = new Object
  private var callCount: Long       = 0L
  private var embeddingCount: Long  = 0L
  private var unpriced: Long        = 0L
  private var summary: UsageSummary = UsageSummary()
  private val NoTokens: TokenUsage  = TokenUsage(0, 0, 0)

  /** Records one completed call: its tokens (none when the completion reports none) and its cost, if priced. */
  def record(completion: Completion): Unit = lock.synchronized {
    callCount += 1
    summary = summary.add(completion.model, completion.usage.getOrElse(NoTokens), completion.estimatedCost)
    if (completion.estimatedCost.isEmpty) unpriced += 1
  }

  /**
   * Records the calls a summary reports, for a target that reports a summary rather than completions. Per model in
   * `byModel`, a model with requests and a cost of 0 counts its requests as unpriced, since 0 cannot tell free from
   * unknown; requests no model accounts for count the same way, against the cost no model accounts for.
   */
  def record(usage: UsageSummary): Unit = lock.synchronized {
    val models       = usage.byModel.values
    val byModel      = models.filter(m => m.requestCount > 0 && m.totalCost == 0).map(_.requestCount).sum
    val rest         = usage.requestCount - models.map(_.requestCount).sum
    val restCost     = usage.totalCost - models.map(_.totalCost).sum
    val restUnpriced = if (rest > 0 && restCost == 0) rest else 0L
    callCount += usage.requestCount
    unpriced += byModel + restUnpriced
    summary = summary.merge(usage)
  }

  /** Records one embedding call. */
  def recordEmbedding(response: EmbeddingResponse): Unit = lock.synchronized {
    val _ = response
    embeddingCount += 1
  }

  /** Chat calls recorded, failed ones included. */
  def calls: Long = lock.synchronized(callCount)

  /** Embedding calls recorded, failed ones included. */
  def embeddingCalls: Long = lock.synchronized(embeddingCount)

  /** Tokens and cost of the recorded chat calls; a failed call adds nothing here. */
  def usage: UsageSummary = lock.synchronized(summary)

  /** Recorded chat calls whose cost is unknown. */
  def unpricedCalls: Long = lock.synchronized(unpriced)

  /** A failed chat call: one call, no usage, not unpriced. */
  private[eval] def recordFailedCall(): Unit = lock.synchronized(callCount += 1)

  /** A call that answered but whose completion is not seen (a client's own `completeStructured`): unpriced. */
  private[eval] def recordUnpricedCall(): Unit = lock.synchronized {
    callCount += 1
    unpriced += 1
  }

  /** A failed embedding call. */
  private[eval] def recordFailedEmbedding(): Unit = lock.synchronized(embeddingCount += 1)

  /** Everything at one instant. */
  private[eval] def snapshot: Meter.Snapshot =
    lock.synchronized(Meter.Snapshot(callCount, embeddingCount, summary, unpriced))
}

private[eval] object Meter {
  final case class Snapshot(calls: Long, embeddingCalls: Long, usage: UsageSummary, unpricedCalls: Long) {
    def +(other: Snapshot): Snapshot =
      Snapshot(
        calls + other.calls,
        embeddingCalls + other.embeddingCalls,
        usage.merge(other.usage),
        unpricedCalls + other.unpricedCalls
      )
  }
  val Empty: Snapshot = Snapshot(0L, 0L, UsageSummary(), 0L)
}
