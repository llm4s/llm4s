package org.llm4s.llmconnect

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.llmconnect.config.EmbeddingProviderConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, ProviderRegistry }
import org.llm4s.model.ModelRegistryService
import org.llm4s.trace.{ TraceAttributeNames, TraceEvent, TraceScope, TraceSpan, Tracing, UsageAccounting }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.time.Instant

import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }

/**
 * Embeds text through an [[org.llm4s.llmconnect.provider.EmbeddingProvider]]. With a tracer, each call is traced: a completed call as one
 * [[org.llm4s.trace.TraceEvent.EmbeddingUsageRecorded]] (with the call's provider and duration) and, when its model's
 * pricing is known, a cost; a failed call as one [[org.llm4s.trace.TraceEvent.ErrorOccurred]] naming the `embeddings`
 * operation (#2275). Called inside a [[org.llm4s.trace.TraceScope]] - a traced RAG query runs its embedding stage in
 * one - each event is placed in the scope's trace, as a child of its span, and the cost as a child of the call (#4416);
 * inside an agent's model step, under the run's span.
 *
 * It is an [[org.llm4s.llmconnect.provider.EmbeddingProvider]] itself, so a decorator over one (such as
 * [[org.llm4s.llmconnect.caching.CachedEmbeddingClient]]) takes either, and an `EmbeddingClient` can wrap a decorator.
 *
 * Build one with [[EmbeddingClient.apply]] over a provider, or with [[EmbeddingClient.from]] from configuration,
 * then set what tracing reports with `withTracing`, `withOperation` and `withProviderId`.
 *
 * @param providerId the canonical id of the provider, which tracing reports; [[EmbeddingClient.from]] sets it
 */
@Stable
final class EmbeddingClient private (
  provider: EmbeddingProvider,
  tracer: Option[Tracing],
  operation: String,
  val providerId: Option[ProviderId]
)(using service: ModelRegistryService)
    extends EmbeddingProvider {
  private val logger = LoggerFactory.getLogger(getClass)

  /** Embeds the request's texts through the wrapped provider, tracing the call when a tracer is set. */
  override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
    logger.debug(s"[EmbeddingClient] Embedding with model=${request.model.name}, inputs=${request.input.size}")
    val startedAt = System.nanoTime()
    val result    = provider.embed(request)
    traced(result, request.model.name, request.input.size, startedAt)
  }

  // Emits the call's trace events when tracing is enabled: its usage and cost, or its failure
  private def traced(
    result: Result[EmbeddingResponse],
    model: ModelName,
    inputCount: Int,
    startedAt: Long
  ): Result[EmbeddingResponse] = {
    val elapsed  = FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)
    val duration = Some(elapsed)
    tracer.foreach { t =>
      val at = Instant.now()
      // under the caller's span, when it set one (#4416): a child of it, named for the
      // call's end; a failed call under the scope's failure parent, as TracingLLMClient places its events. Inside an
      // agent's model step the scope's span is emitted only if the step commits, so every call goes under the
      // failure parent, the run's span, which exists either way; its usage stays on it, as the step's chat span
      // reports only the model call's tokens
      val inModelStep = TraceScope.deferredFor.isDefined
      val parentSpan  = if (result.isRight && !inModelStep) TraceScope.current else TraceScope.failureParent
      // a part of our tracer the agent's tracer does not reach never receives the run's span: it gets the events
      // unplaced (#3459)
      val accountedBy = TraceScope.usageAccountedBy
      def emit(event: TraceEvent): Unit =
        accountedBy.fold(t.traceEvent(event))(UsageAccounting.route(t, event, _)(identity)): Unit
      val placed = parentSpan.map { parent =>
        TraceSpan(
          parent.spanFor(s"llm4s.embedding/${at.toEpochMilli}/${System.nanoTime()}"),
          Some(parent),
          at.minusNanos(elapsed.toNanos)
        )
      }
      result match {
        case Right(response) =>
          response.usage.foreach { usage =>
            emit(
              TraceEvent.EmbeddingUsageRecorded(
                usage = usage,
                model = model,
                operation = operation,
                inputCount = inputCount,
                timestamp = at,
                provider = providerId,
                duration = duration,
                span = placed
              )
            )

            // Try to calculate and emit cost, under the call when it is placed
            service.lookup(model).foreach { meta =>
              meta.pricing.estimateCost(usage.promptTokens, 0).foreach { cost =>
                emit(
                  TraceEvent.CostRecorded(
                    costUsd = cost,
                    model = model,
                    operation = operation,
                    tokenCount = usage.totalTokens,
                    costType = "embedding",
                    timestamp = at,
                    span = placed.map(call => TraceSpan(call.context.spanFor("cost"), Some(call.context), at))
                  )
                )
              }
            }
          }
        case Left(error) =>
          emit(
            TraceEvent.ErrorOccurred(
              error.message,
              error.getClass.getSimpleName,
              TraceAttributeNames.Embeddings,
              timestamp = at,
              operation = Some(TraceAttributeNames.Embeddings),
              model = Some(model),
              provider = providerId,
              duration = duration,
              span = placed
            )
          )
      }
    }
    result
  }

  /** Create a new client with tracing enabled. */
  def withTracing(tracer: Tracing): EmbeddingClient =
    new EmbeddingClient(provider, Some(tracer), operation, providerId)

  /** Create a new client with a specific operation label for tracing. */
  def withOperation(operation: String): EmbeddingClient =
    new EmbeddingClient(provider, tracer, operation, providerId)

  /** Create a new client whose traced calls name `providerId` as their provider. */
  def withProviderId(providerId: ProviderId): EmbeddingClient =
    new EmbeddingClient(provider, tracer, operation, Some(providerId))
}

object EmbeddingClient {

  /**
   * A client over `provider`, with no tracing, the operation label `embedding` and no provider id.
   */
  def apply(provider: EmbeddingProvider)(using ModelRegistryService): EmbeddingClient =
    new EmbeddingClient(provider, tracer = None, operation = "embedding", providerId = None)

  /**
   * Typed factory: builds the client of the provider `cfg.providerId` names from its typed config.
   * Avoids reading any additional configuration at runtime.
   *
   * The provider is resolved through the [[org.llm4s.llmconnect.spi.ProviderRegistry]],
   * so an embedding provider that ships in its own module is reachable here
   * with nothing in `llm4s-core` edited — see
   * [[org.llm4s.llmconnect.spi.EmbeddingProviderDescriptor]]. Applications that
   * register providers explicitly pass their own registry:
   *
   * {{{
   * given ProviderRegistry = ProviderRegistry.default.withEmbeddingProvider(JinaEmbeddings)
   * EmbeddingClient.from(cfg)   // cfg.providerId is ProviderId("jina")
   * }}}
   *
   * @param cfg     the provider's config; its `providerId` names the provider, e.g. the `openai` in
   *                 `EMBEDDING_MODEL=openai/text-embedding-3-small`. An alias is folded onto the
   *                 canonical id.
   * @param options  construction options: `EmbeddingClientOptions().withHttpClient(client)` sends the
   *                 provider's requests through the caller's own HTTP client, which the caller closes.
   * @return the client; a `ConfigurationError` from the registry when no embedding provider has that name
   *         (it lists the registered ones), or the provider's own error when it cannot be built from `cfg`
   */
  def from(
    cfg: EmbeddingProviderConfig,
    options: EmbeddingClientOptions = EmbeddingClientOptions.default
  )(using
    ModelRegistryService,
    ProviderRegistry
  ): Result[EmbeddingClient] = {
    val registry = summon[ProviderRegistry]
    val id       = registry.canonicalEmbeddingId(cfg.providerId.asString)
    registry
      .resolveEmbedding(id, Some("llm4s.embeddings.model"))
      .flatMap(_.build(cfg, EmbeddingBuildContext(options)))
      .map(EmbeddingClient(_).withProviderId(id))
  }

}
