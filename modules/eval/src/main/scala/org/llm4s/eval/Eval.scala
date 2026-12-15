package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.eval.dataset.Dataset
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  Completion,
  CompletionOptions,
  Conversation,
  EmbeddingRequest,
  EmbeddingResponse,
  StreamedChunk
}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.trace.{ NoOpTracing, Tracing }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import upickle.default.{ ReadWriter, Writer }

/** Runs an evaluation, and meters the clients it uses (docs/design/llm4s-eval.md, "The runner", "Metering"). */
@Experimental
object Eval {

  /**
   * Runs `target` on every case of `dataset`, scores each output with every scorer, and returns the run's record.
   *
   * Refused as a `Left` before any call: a scorer name outside `[a-z0-9_.-]+` or used twice, a dataset with a repeated
   * example id, and options it cannot run with (`concurrency` below 1, a `caseTimeout` of zero, a negative limit,
   * `repeats` outside 1 to `EvalOptions.MaxRepeats`). A failure after that is in the record, never a `Left`: a target's
   * error is the case's error, a scorer's is an error score, and a repeat past `caseTimeout` is interrupted and recorded as timed out. Cases start in id order, and run
   * `EvalOptions.repeats` times each, one repeat after another; when `maxCalls` or `maxCost` is reached no new case or
   * repeat starts, repeats in flight finish, and the run ends [[RunOutcome.Partial]] with the cases it did not finish
   * listed as not run. A case keeps its outputs only when every repeat produced one; otherwise the first repeat without
   * one is its error. A [[CaseScorer]] scores each case once, across its repeats.
   *
   * Each case is traced as a `TraceEvent.CustomEvent` named `llm4s.eval.case` once it is recorded, whatever its repeats,
   * and the run as `llm4s.eval.run` at the end: counts, scores and totals, never an output. A tracing that returns a
   * `Left` or throws an exception is logged and never fails the run. Case events go out as each case finishes, on
   * threads of their own, so a slow tracing holds back no case; the run returns once they are all sent. A run that ends
   * in a `Left` (an output writer's fatal error, an interrupt) sends no run event, and drops case events the tracing had
   * not taken by then.
   *
   * @param dataset the cases; `Writer[I]` and `Writer[R]` compute its [[DatasetVersion]]
   * @param target  what runs on each case; `ReadWriter[O]` writes its output to the record
   * @param scorers the metrics
   * @param options concurrency, timeout, limits, seed, repeats, run meter and labels
   * @param tracing handed to every case in its [[CaseContext]], and sent the run's events
   */
  def run[I: Writer, R: Writer, O: ReadWriter](
    dataset: Dataset[I, R],
    target: Target[I, O],
    scorers: Seq[Scorer[I, R, O]],
    options: EvalOptions = EvalOptions(),
    tracing: Tracing = new NoOpTracing()
  ): Result[EvalRun] = Runner.run(dataset, target, scorers, options, tracing)

  /**
   * A client that records every call it makes into `into`: each completion, and a failed call (a `Left`) as one call
   * with no usage and no cost, never as an unpriced one, so a transient error never ends a `maxCost` run.
   */
  def meter(client: LLMClient, into: Meter): LLMClient = new MeteredClient(client, into)

  /** An embedding provider that records every call it makes into `into`, failed ones included. */
  def meter(provider: EmbeddingProvider, into: Meter): EmbeddingProvider = new MeteredEmbeddingProvider(provider, into)

  final private class MeteredClient(underlying: LLMClient, meter: Meter) extends LLMClient {
    private def recorded(result: Result[Completion]): Result[Completion] = {
      result.fold(_ => meter.recordFailedCall(), meter.record)
      result
    }

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      recorded(underlying.complete(conversation, options))

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = recorded(underlying.streamComplete(conversation, options)(onChunk))

    // completeStructured is not overridden: core's default calls this wrapper's `complete`, so a structured call is
    // metered with its cost and tokens. Forwarding to the client's own would lose both (no provider overrides it, so
    // the forward would land in the same default, unmetered); see docs/design/llm4s-eval.md, slice (c).

    def contextWindow: Int                      = underlying.contextWindow
    def reserveCompletion: Int                  = underlying.reserveCompletion
    override def validate(): Result[Unit]       = underlying.validate()
    override def providerId: Option[ProviderId] = underlying.providerId
    override def close(): Unit                  = underlying.close()
  }

  final private class MeteredEmbeddingProvider(underlying: EmbeddingProvider, meter: Meter) extends EmbeddingProvider {
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      val result = underlying.embed(request)
      result.fold(_ => meter.recordFailedEmbedding(), meter.recordEmbedding)
      result
    }
  }
}
