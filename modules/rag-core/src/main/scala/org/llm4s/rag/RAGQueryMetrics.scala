package org.llm4s.rag

import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk, TokenUsage }
import org.llm4s.trace.{ TraceContext, TraceEvent, TraceScope, TraceSpan, Tracing, TracingLLMClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

import java.time.Instant

import scala.concurrent.duration.*
import scala.util.Try

/**
 * What one RAG query cost, stage by stage (#2734): on every [[RAGAnswerResult]] as `metrics`, and in the
 * `TraceEvent.RAGOperationCompleted` a traced `RAG` emits, so an application gets them with or without a tracer.
 *
 * @param totalDuration       the whole call, from the query to the answer
 * @param rewriteDuration     the configured query transformers (zero with none)
 * @param embeddingDuration   embedding the query
 * @param searchDuration      the vector and keyword search and their fusion, not the embedding or the reranking
 * @param rerankDuration      the reranker, when one is configured
 * @param answerDuration      generating the answer, for a query that answers
 * @param candidatesRetrieved how many results the search returned (`rerankTopK` of them with a reranker)
 * @param chunksUsed          how many results were kept: the contexts the answer was generated from
 * @param embeddingTokens     the query embedding's tokens, when the provider reports them
 * @param promptTokens        the answer's prompt tokens, when the provider reports them
 * @param completionTokens    the answer's completion tokens, when the provider reports them
 * @param costUsd             the answer's estimated cost, when known. The rewrite and LLM-rerank calls are not in
 *                            these totals: with a tracer they are traced on their own, tagged `rag.rewrite` and
 *                            `rag.rerank`.
 */
@Experimental
final case class RAGQueryMetrics private (
  totalDuration: FiniteDuration,
  rewriteDuration: FiniteDuration,
  embeddingDuration: FiniteDuration,
  searchDuration: FiniteDuration,
  rerankDuration: Option[FiniteDuration],
  answerDuration: Option[FiniteDuration],
  candidatesRetrieved: Int,
  chunksUsed: Int,
  embeddingTokens: Option[Int],
  promptTokens: Option[Int],
  completionTokens: Option[Int],
  costUsd: Option[Double]
) {
  def withTotalDuration(d: FiniteDuration): RAGQueryMetrics          = copy(totalDuration = d)
  def withRewriteDuration(d: FiniteDuration): RAGQueryMetrics        = copy(rewriteDuration = d)
  def withEmbeddingDuration(d: FiniteDuration): RAGQueryMetrics      = copy(embeddingDuration = d)
  def withSearchDuration(d: FiniteDuration): RAGQueryMetrics         = copy(searchDuration = d)
  def withRerankDuration(d: FiniteDuration): RAGQueryMetrics         = copy(rerankDuration = Some(d))
  def withRerankDuration(d: Option[FiniteDuration]): RAGQueryMetrics = copy(rerankDuration = d)
  def withAnswerDuration(d: FiniteDuration): RAGQueryMetrics         = copy(answerDuration = Some(d))
  def withAnswerDuration(d: Option[FiniteDuration]): RAGQueryMetrics = copy(answerDuration = d)
  def withCandidatesRetrieved(n: Int): RAGQueryMetrics               = copy(candidatesRetrieved = n)
  def withChunksUsed(n: Int): RAGQueryMetrics                        = copy(chunksUsed = n)
  def withEmbeddingTokens(n: Int): RAGQueryMetrics                   = copy(embeddingTokens = Some(n))
  def withEmbeddingTokens(n: Option[Int]): RAGQueryMetrics           = copy(embeddingTokens = n)
  def withPromptTokens(n: Int): RAGQueryMetrics                      = copy(promptTokens = Some(n))
  def withPromptTokens(n: Option[Int]): RAGQueryMetrics              = copy(promptTokens = n)
  def withCompletionTokens(n: Int): RAGQueryMetrics                  = copy(completionTokens = Some(n))
  def withCompletionTokens(n: Option[Int]): RAGQueryMetrics          = copy(completionTokens = n)
  def withCostUsd(cost: Double): RAGQueryMetrics                     = copy(costUsd = Some(cost))
  def withCostUsd(cost: Option[Double]): RAGQueryMetrics             = copy(costUsd = cost)

  /** The stage durations by name - `rewrite`, `embedding`, `search`, and `rerank` and `answer` where they ran. */
  def stageDurations: Map[String, FiniteDuration] =
    Map("rewrite" -> rewriteDuration, "embedding" -> embeddingDuration, "search" -> searchDuration) ++
      rerankDuration.map("rerank" -> _) ++ answerDuration.map("answer" -> _)

  /** These metrics as the `RAGOperationCompleted` event of `operation` (`query` or `answer`). */
  def toTraceEvent(operation: String): TraceEvent.RAGOperationCompleted =
    TraceEvent.RAGOperationCompleted(
      operation,
      totalDuration,
      embeddingTokens = embeddingTokens,
      llmPromptTokens = promptTokens,
      llmCompletionTokens = completionTokens,
      totalCostUsd = costUsd,
      stageDurations = stageDurations
    )
}

@Experimental
object RAGQueryMetrics {

  def apply(
    totalDuration: FiniteDuration,
    rewriteDuration: FiniteDuration = Duration.Zero,
    embeddingDuration: FiniteDuration = Duration.Zero,
    searchDuration: FiniteDuration = Duration.Zero,
    rerankDuration: Option[FiniteDuration] = None,
    answerDuration: Option[FiniteDuration] = None,
    candidatesRetrieved: Int = 0,
    chunksUsed: Int = 0,
    embeddingTokens: Option[Int] = None,
    promptTokens: Option[Int] = None,
    completionTokens: Option[Int] = None,
    costUsd: Option[Double] = None
  ): RAGQueryMetrics =
    new RAGQueryMetrics(
      totalDuration,
      rewriteDuration,
      embeddingDuration,
      searchDuration,
      rerankDuration,
      answerDuration,
      candidatesRetrieved,
      chunksUsed,
      embeddingTokens,
      promptTokens,
      completionTokens,
      costUsd
    )
}

/**
 * Times one RAG call's stages. One per call, used on the calling thread only.
 *
 * With a tracer it also makes the call one trace (#4416): the call's span is a child of the caller's
 * [[org.llm4s.trace.TraceScope]] when there is one, else the root of a new trace. Each stage runs inside a scope of
 * its own span, a child of the call's (or of the stage it runs in), so the model and embedding calls a stage makes are
 * placed under it, and the
 * stage's span is emitted when it ends, as a placed `CustomEvent` named for the stage (`rag.rewrite`,
 * `rag.embedding`, `rag.search`, `rag.rerank`, `rag.generate`, `rag.condense`). [[complete]] emits the call's
 * `RAGOperationCompleted` as the call's span; a call that fails before it does is closed by [[traced]] with a placed
 * `ErrorOccurred`, so no stage is left under a span that was never emitted.
 */
final private[rag] class QueryMeter(tracer: Option[Tracing] = None) {
  private val startedAt                  = System.nanoTime()
  private val startedInstant             = Instant.now()
  private var rewriteNanos               = 0L
  private var embeddingNanos             = 0L
  private var searchNanos                = 0L
  private var rerankNanos                = Option.empty[Long]
  private var answerNanos                = Option.empty[Long]
  private var embeddingTokens            = Option.empty[Int]
  private var candidates                 = 0
  private var answer: Option[Completion] = None

  // the caller's span, read once: the call's span is its child
  private val caller: Option[TraceContext] = tracer.flatMap(_ => TraceScope.current)
  // the call's span, when traced
  private val span: Option[TraceContext] = tracer.map { _ =>
    caller.fold(TraceContext.random())(_.spanFor(s"llm4s.rag/${startedInstant.toEpochMilli}/$startedAt"))
  }
  private var stages    = 0
  private var completed = false

  private def timed[A](record: Long => Unit)(f: => A): A = {
    val t0 = System.nanoTime()
    val a  = f
    record(System.nanoTime() - t0)
    a
  }

  /**
   * `f` as the stage `name`: with a tracer, run inside a scope of the stage's own span, a child of the call's, which is
   * emitted when `f` returns, with its duration and whether it failed. Without one, `f` alone.
   */
  private def stage[A](name: String)(f: => A): A =
    (tracer, span) match {
      case (Some(t), Some(call)) =>
        stages += 1
        // a stage inside another (the permission search embeds as it searches) is its child, else the call's
        val parent  = TraceScope.current.filter(_.traceId == call.traceId).getOrElse(call)
        val context = call.spanFor(s"$name/$stages")
        val start   = Instant.now()
        val t0      = System.nanoTime()
        val result  = TraceScope.under(context)(f)
        // a stage's result is a Result, whose Left is the stage's failure
        val failure = result match {
          case Left(error) => Some(error)
          case _           => None
        }
        val data = ujson.Obj(
          "duration_ms" -> ((System.nanoTime() - t0) / 1e6),
          "status"      -> (if (failure.isEmpty) "ok" else "error")
        )
        failure.foreach(error => data("error_type") = error.getClass.getSimpleName)
        RAGTracing.emit(
          Some(t),
          TraceEvent.CustomEvent(name, data, Instant.now(), Some(TraceSpan(context, Some(parent), start)))
        )
        result
      case _ => f
    }

  def rewrite[A](f: => A): A = timed(n => rewriteNanos += n)(stage(RAGTracing.RewriteStage)(f))

  def embedding[A](f: => A): A = timed(n => embeddingNanos += n)(stage(RAGTracing.EmbeddingStage)(f))

  /** The search, less any embedding done inside it (the permission search embeds as it goes). */
  def search[A](f: => A): A = {
    val embeddedBefore = embeddingNanos
    timed(n => searchNanos += math.max(0L, n - (embeddingNanos - embeddedBefore)))(stage(RAGTracing.SearchStage)(f))
  }

  def rerank[A](f: => A): A =
    timed(n => rerankNanos = Some(rerankNanos.getOrElse(0L) + n))(stage(RAGTracing.RerankStage)(f))

  /** Condensing a follow-up into a standalone question: traced as a stage, not one of [[RAGQueryMetrics]]'s. */
  def condense[A](f: => A): A = stage(RAGTracing.CondenseStage)(f)

  def answering(f: => Result[Completion]): Result[Completion] = {
    val result = timed(n => answerNanos = Some(answerNanos.getOrElse(0L) + n))(stage(RAGTracing.GenerateStage)(f))
    result.foreach(c => answer = Some(c))
    result
  }

  /**
   * Runs the call's `body` inside a scope of the call's span, when traced, so whatever it traces outside a stage is
   * placed under the call too. A `body` that fails before [[complete]] emits the call's span as a placed
   * `ErrorOccurred` naming `operation`.
   */
  def traced[A](operation: String)(body: => Result[A]): Result[A] =
    (tracer, span) match {
      case (Some(t), Some(call)) =>
        val result = TraceScope.under(call)(body)
        result.left.foreach { error =>
          if (!completed)
            RAGTracing.emit(
              Some(t),
              TraceEvent.ErrorOccurred(
                error.message,
                error.getClass.getSimpleName,
                s"rag.$operation",
                timestamp = Instant.now(),
                operation = Some(s"rag.$operation"),
                span = Some(TraceSpan(call, caller, startedInstant))
              )
            )
        }
        result
      case _ => body
    }

  /** Emits `event` - the call's `RAGOperationCompleted` - as the call's span when traced; unplaced otherwise. */
  def complete(event: TraceEvent.RAGOperationCompleted): Unit = {
    completed = true
    RAGTracing.emit(tracer, span.fold(event)(call => event.withSpan(TraceSpan(call, caller, startedInstant))))
  }

  def addEmbeddingTokens(tokens: Int): Unit = embeddingTokens = Some(embeddingTokens.getOrElse(0) + tokens)

  def retrieved(n: Int): Unit = candidates = n

  def metrics(chunksUsed: Int): RAGQueryMetrics = {
    val usage: Option[TokenUsage] = answer.flatMap(_.usage)
    RAGQueryMetrics(
      totalDuration = (System.nanoTime() - startedAt).nanos,
      rewriteDuration = rewriteNanos.nanos,
      embeddingDuration = embeddingNanos.nanos,
      searchDuration = searchNanos.nanos,
      rerankDuration = rerankNanos.map(_.nanos),
      answerDuration = answerNanos.map(_.nanos),
      candidatesRetrieved = candidates,
      chunksUsed = chunksUsed,
      embeddingTokens = embeddingTokens,
      promptTokens = usage.map(_.promptTokens),
      completionTokens = usage.map(_.completionTokens),
      costUsd = answer.flatMap(_.estimatedCost).map(_.toDouble)
    )
  }
}

/** Tracing for the LLM calls a `RAG` makes. */
private[rag] object RAGTracing {

  val Answer   = "rag.answer"
  val Rerank   = "rag.rerank"
  val Rewrite  = "rag.rewrite"
  val Condense = "rag.condense"

  // the stage spans of a traced query (#4416)
  val RewriteStage   = "rag.rewrite"
  val EmbeddingStage = "rag.embedding"
  val SearchStage    = "rag.search"
  val RerankStage    = "rag.rerank"
  val GenerateStage  = "rag.generate"
  val CondenseStage  = "rag.condense"

  /**
   * `client`, traced: each call as `TracingLLMClient` traces it (a `CompletionReceived` or an `ErrorOccurred`), and
   * its usage as a `TokenUsageRecorded` tagged with `operation`, so a backend can tell the answer from the rerank,
   * rewrite and condense calls.
   */
  def llm(client: LLMClient, tracing: Tracing, operation: String): LLMClient =
    new OperationTracedClient(client, tracing, operation)

  /** Emits `event`; a tracing failure never fails the query. */
  def emit(tracing: Option[Tracing], event: => TraceEvent): Unit =
    tracing.foreach(t => Try(t.traceEvent(event)): Unit)

  final private class OperationTracedClient(underlying: LLMClient, tracing: Tracing, operation: String)
      extends LLMClient {
    private val traced = TracingLLMClient(underlying, tracing)

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      tagged(traced.complete(conversation, options))

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      tagged(traced.streamComplete(conversation, options)(onChunk))

    // the usage tagged with the operation; inside a scope (a traced query's stage, #4416), placed under its span
    private def tagged(result: Result[Completion]): Result[Completion] = {
      result.foreach { c =>
        c.usage.foreach { u =>
          val at = Instant.now()
          val placed = TraceScope.current.map(parent =>
            TraceSpan(parent.spanFor(s"llm4s.usage/${at.toEpochMilli}/${System.nanoTime()}"), Some(parent), at)
          )
          Try(tracing.traceEvent(TraceEvent.TokenUsageRecorded(u, c.model, operation, at, placed))): Unit
        }
      }
      result
    }

    def contextWindow: Int                      = underlying.contextWindow
    def reserveCompletion: Int                  = underlying.reserveCompletion
    override def validate(): Result[Unit]       = underlying.validate()
    override def close(): Unit                  = underlying.close()
    override def providerId: Option[ProviderId] = underlying.providerId
  }
}
