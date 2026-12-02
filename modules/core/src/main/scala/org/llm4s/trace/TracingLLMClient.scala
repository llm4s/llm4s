package org.llm4s.trace

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Experimental
import org.llm4s.error.ContentFilteredError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, FinishReason, StreamedChunk }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

import java.net.URI
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }
import scala.util.Try

/**
 * An [[org.llm4s.llmconnect.LLMClient]] that traces each of its calls (#2275): a completion - plain or streamed - as one
 * [[TraceEvent.CompletionReceived]] carrying the call's provider, request model, server address, options, duration,
 * finish reasons, usage, messages and served tier, and a failed call as one [[TraceEvent.ErrorOccurred]] naming the operation
 * (`chat`), model, provider and error type, with the usage a [[org.llm4s.error.ContentFilteredError]] was billed
 * (#2676). A backend that follows the OpenTelemetry GenAI conventions turns each into the call's `chat <model>` span;
 * backends record message content only when told to.
 *
 * {{{
 * val traced = TracingLLMClient(client, tracing, providerConfig)
 * traced.complete(conversation)   // one `chat <model>` span
 * }}}
 *
 * Called inside a [[TraceScope]] - an agent's model call is (#2950) - each event is placed in the scope's trace, as a
 * child of its span: the call's content then sits in the agent run's trace, under the run's `chat` span.
 *
 * A tracing failure never fails the call: the client returns what the wrapped client returned. `close` closes the
 * wrapped client.
 */
@Experimental
final class TracingLLMClient private (
  underlying: LLMClient,
  tracing: Tracing,
  requestModel: Option[ModelName],
  serverAddress: Option[String]
) extends LLMClient {

  def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
    val startedAt = System.nanoTime()
    val result    = underlying.complete(conversation, options)
    traced(conversation, options, result, elapsed(startedAt), streamed = false, finishReason = None)
  }

  def streamComplete(conversation: Conversation, options: CompletionOptions)(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] = {
    val finishReason = new AtomicReference[Option[FinishReason]](None)
    val startedAt    = System.nanoTime()
    val result = underlying.streamComplete(
      conversation,
      options
    ) { chunk =>
      Option(chunk).flatMap(_.finishReason).filter(_.name.nonEmpty).foreach(r => finishReason.set(Some(r)))
      onChunk(chunk)
    }
    traced(conversation, options, result, elapsed(startedAt), streamed = true, finishReason.get)
  }

  def contextWindow: Int                      = underlying.contextWindow
  def reserveCompletion: Int                  = underlying.reserveCompletion
  override def validate(): Result[Unit]       = underlying.validate()
  override def close(): Unit                  = underlying.close()
  override def providerId: Option[ProviderId] = underlying.providerId

  private def elapsed(startedAt: Long): FiniteDuration =
    FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)

  /**
   * Traces `event` placed and without its usage on each part of our tracer that `accountedBy` reaches, and unplaced
   * and with it on every other part (#3438, #3459).
   */
  private def trace(event: TraceEvent, accountedBy: Tracing): Result[Unit] =
    UsageAccounting.trace(tracing, event, accountedBy)

  private def traced(
    conversation: Conversation,
    options: CompletionOptions,
    result: Result[Completion],
    duration: FiniteDuration,
    streamed: Boolean,
    finishReason: Option[FinishReason]
  ): Result[Completion] = {
    val at = Instant.now()
    // under the caller's span, when it set one (an agent's model call): a child of it, named for the call's end; a
    // failed call under the scope's failure parent, which exists whether or not the call succeeded
    val parentSpan = if (result.isRight) TraceScope.current else TraceScope.failureParent
    val placed = parentSpan.map { parent =>
      TraceSpan(
        parent.spanFor(s"llm4s.completion/${at.toEpochMilli}/${System.nanoTime()}"),
        Some(parent),
        at.minusNanos(duration.toNanos)
      )
    }
    val event: TraceEvent = result match {
      case Right(completion) =>
        TraceEvent.CompletionReceived(
          id = completion.id,
          model = requestModel.getOrElse(completion.model),
          toolCalls = Option(completion.message).map(_.toolCalls.size).getOrElse(completion.toolCalls.size),
          content = completion.content,
          timestamp = at,
          provider = providerId,
          serverAddress = serverAddress,
          streamed = streamed,
          duration = Some(duration),
          responseModel = Option(completion.model).filter(_.asString.nonEmpty),
          // a stream's last chunk reason, else the Completion's; an empty Other (none read) is left out
          finishReasons = finishReason.orElse(Option(completion.finishReason)).map(_.name).filter(_.nonEmpty).toSeq,
          // a scope that says the usage is reported elsewhere, for every tracer, leaves it out (#2950); an agent's
          // model step names its tracer, and only what that tracer reaches leaves it out (#3438)
          usage = completion.usage.filterNot(_ => TraceScope.usageAccountedEverywhere),
          options = Some(options),
          input = conversation.messages,
          servedTier = completion.servedTier,
          span = placed,
          // a call made inside a scope is a run's: its content is recorded only by a backend that captures content,
          // also where the event arrives unplaced (#3459)
          agentContent = placed.isDefined
        )
      case Left(error) =>
        TraceEvent.ErrorOccurred(
          error.message,
          error.getClass.getSimpleName,
          TraceAttributeNames.Chat,
          timestamp = at,
          operation = Some(TraceAttributeNames.Chat),
          model = requestModel,
          provider = providerId,
          duration = Some(duration),
          // a filtered reply is billed: its tokens reach the trace, as a success's do (#2676)
          usage = error match {
            case filtered: ContentFilteredError => filtered.usage
            case _                              => None
          },
          span = placed
        )
    }
    // the tracer that reports the call's usage, when the scope names one: read now, as the release runs elsewhere
    val accountedBy = TraceScope.usageAccountedBy
    (event, TraceScope.deferredFor) match {
      // an agent's model step: held until its run's tracing knows whether the step committed (#2950)
      case (completion: TraceEvent.CompletionReceived, Some((run, span))) =>
        val failure = TraceScope.failureParent.getOrElse(span)
        val full    = completion.withUsage(completion.usage.orElse(result.toOption.flatMap(_.usage)))
        TraceScope.Pending.hold(
          run,
          span.spanId,
          committed =>
            Try(
              // committed: under the step's chat span, whose tracer reports the usage - billed by every part of ours
              // it does not reach (#3438); else under the run, billed here. Either way a part the run's tracer does
              // not reach never receives the span, and gets the event unplaced (#3459)
              if (committed) accountedBy.fold(tracing.traceEvent(full.withUsage(None)))(by => trace(full, by))
              else {
                val underRun = full.withSpan(
                  full.span.map(s => TraceSpan(failure.spanFor(s.context.spanId), Some(failure), s.startedAt))
                )
                accountedBy.fold(tracing.traceEvent(underRun))(UsageAccounting.route(tracing, underRun, _)(identity))
              }
            ): Unit
        )
      case _ => Try(accountedBy.fold(tracing.traceEvent(event))(by => trace(event, by))): Unit
    }
    result
  }
}

@Experimental
object TracingLLMClient {

  /** Traces `client`'s calls to `tracing`; the request model is each completion's own, and no server address. */
  def apply(client: LLMClient, tracing: Tracing): TracingLLMClient =
    new TracingLLMClient(client, tracing, None, None)

  /**
   * Traces `client`'s calls to `tracing`, with `config`'s model as the request model and the host of its endpoint, when
   * it has one, as the server address.
   */
  def apply(client: LLMClient, tracing: Tracing, config: ProviderConfig): TracingLLMClient =
    new TracingLLMClient(
      client,
      tracing,
      Option(config.model).filter(_.asString.nonEmpty),
      config.endpointUrl.map(_.asUrl).flatMap(host)
    )

  private def host(url: String): Option[String] =
    Try(Option(URI.create(url).getHost)).toOption.flatten.filter(_.nonEmpty)
}

/** The GenAI conventions' operation names that core's events carry. */
private[llm4s] object TraceAttributeNames {
  val Chat       = "chat"
  val Embeddings = "embeddings"
}
