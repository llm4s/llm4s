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
import org.llm4s.toolapi.ObjectSchema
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
   * example id, and options it cannot run with (`concurrency` below 1, a `caseTimeout` of zero, a negative limit). A
   * failure after that is in the record, never a `Left`: a target's error is the case's error, a scorer's is an error
   * score, and a case past `caseTimeout` is interrupted and recorded as timed out. Cases start in id order; when
   * `maxCalls` or `maxCost` is reached no new case starts, cases in flight finish, and the run ends
   * [[RunOutcome.Partial]] with the cases it did not start listed as not run.
   *
   * @param dataset the cases; `Writer[I]` and `Writer[R]` compute its [[DatasetVersion]]
   * @param target  what runs on each case; `ReadWriter[O]` writes its output to the record
   * @param scorers the metrics
   * @param options concurrency, timeout, limits, seed, run meter and labels
   * @param tracing handed to every case in its [[CaseContext]]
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

    /**
     * The client's own `completeStructured`, so a native override is used rather than bypassed. Its completion is not
     * seen, so an answer counts as one call of unknown cost (unpriced; a `maxCost` run ends `Partial("cost unknown")`)
     * and a `Left` as a failed call.
     */
    override def completeStructured[A](
      conversation: Conversation,
      schema: ObjectSchema[A],
      options: CompletionOptions
    )(implicit reader: upickle.default.Reader[A]): Result[A] = {
      val result = underlying.completeStructured(conversation, schema, options)
      result.fold(_ => meter.recordFailedCall(), _ => meter.recordUnpricedCall())
      result
    }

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
