package org.llm4s.trace

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.error.{ ConfigurationError, LLMError, UnknownError }
import org.llm4s.llmconnect.config.TracingSettings
import org.llm4s.llmconnect.model.{ Completion, EmbeddingUsage, TokenUsage }
import org.llm4s.trace.spi.{ TracingBackend, TracingBackends }
import org.llm4s.types.Result

import java.util.Locale
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/**
 * Type-safe tracing interface for observability and debugging.
 *
 * Provides a functional approach to tracing with `Result[Unit]` return types
 * for proper error handling and composition. Supports multiple backends
 * including console output, Langfuse, OpenTelemetry and custom implementations.
 *
 * == Implementations ==
 *
 *  - [[ConsoleTracing]] - Colored console output for development (core); metadata only unless
 *    `llm4s.tracing.console.captureContent` is set
 *  - [[NoOpTracing]] - Silent implementation for testing/disabled tracing (core)
 *  - `LangfuseTracing` - Production observability via Langfuse (`llm4s-observability`)
 *  - `OpenTelemetryTracing` - OTLP export (`llm4s-observability-otel`)
 *
 * == Usage ==
 *
 * {{{
 * // Create from settings
 * val tracing: Result[Tracing] = Tracing.fromSettings(settings)
 *
 * // Or use directly
 * val tracing: Tracing = new ConsoleTracing()
 *
 * // Trace events functionally
 * for {
 *   _ <- tracing.traceEvent(TraceEvent.CustomEvent("query_received", ujson.Obj("tools" -> tools.size)))
 *   _ <- tracing.traceTokenUsage(usage, "gpt-4", "completion")
 * } yield ()
 * }}}
 *
 * == Implementing a backend ==
 *
 * `traceEvent(event: TraceEvent)` is the only abstract method: every other method
 * builds a [[TraceEvent]] and passes it there, and is `final`, so whatever a tracer does to an event - export it,
 * filter it, transform it - it does to all of them (#2799). A tracer that holds resources overrides [[close]]; one
 * that wraps other tracers overrides [[parts]] to name them; and a backend that records message content only on
 * request ([[capturesContent]]) withholds the content of an event marked [[TraceEvent.agentContent]] otherwise.
 *
 * == Agent state ==
 *
 * There is no `traceAgentState(AgentState)`. An agent run reports its end with
 * [[TraceEvent.AgentRunEnded]]; the agent's per-step events arrive as `CustomEvent`s named
 * `graph.*` and `agent.*`.
 *
 * == Composition ==
 *
 * Tracers can be composed using [[TracingComposer]]:
 *
 * {{{
 * val combined = TracingComposer.combine(consoleTracer, langfuseTracer)
 * val filtered = TracingComposer.filter(tracer)(_.eventType == "error_occurred")
 * }}}
 *
 * @see [[TraceEvent]] for available event types
 * @see [[TracingComposer]] for composition utilities
 */
@Stable
trait Tracing extends AutoCloseable {

  /**
   * Handles a structured trace event using this tracing backend: the one method an implementation writes.
   * Implementations should report tracing failures through the returned
   * result rather than throwing exceptions.
   *
   * @param event the structured event to trace
   * @return `Right(())` when the tracing call is handled successfully,
   *         including when a no-op backend discards the event, or `Left(error)`
   *         if tracing fails. Callers may ignore or log tracing failures.
   */
  def traceEvent(event: TraceEvent): Result[Unit]

  /**
   * Whether this backend records message content - prompts, completions, tool arguments and results - as its
   * `captureContent` setting says (#2950). An agent run traces its tools' content only to a backend that does, so a
   * backend that does not is never handed it. `false` unless a backend says otherwise; off by default everywhere.
   */
  def capturesContent: Boolean = false

  /**
   * The tracers this one hands its events to, when it is a wrapper: the tracers it composes, or the one it filters,
   * transforms or decorates (RFC 0011, #3459). `Nil`, the default, says this tracer is a backend: what it is handed
   * ends here. The tracers [[TracingComposer]] builds declare theirs.
   *
   * '''Override it in a tracer of your own that wraps another''' - `override def parts: Seq[Tracing] = Seq(underlying)`
   * - and nothing else changes: `traceEvent` still does the forwarding. llm4s reads it to work out which backends two
   * tracers share, comparing tracers by identity (`eq`): an agent traced to one tracer whose client is traced to
   * another reports each model call's usage once per backend, and places the call's content under the run's span only
   * on a backend that receives that span. A wrapper that leaves `parts` at `Nil` is taken for a backend of its own,
   * sharing nothing with any other tracer: a model call's completion then reaches it with its usage and unplaced, so
   * a backend behind it that the agent also traces to counts that usage twice.
   *
   * A wrapper of your own is handed each event whole, for all of its parts at once. When the agent's tracer reaches
   * every part, it gets an agent step's completion without the usage, placed; when it reaches none, with the usage,
   * unplaced; when it reaches only some, with the usage, placed - so a part the agent traces to counts that call
   * twice, rather than a part it does not trace to losing it. Compose with [[TracingComposer.combine]] instead to
   * have each part treated on its own.
   *
   * Must not include this tracer, directly or through a part's own parts.
   */
  def parts: Seq[Tracing] = Nil

  /**
   * Records a tool call: a [[TraceEvent.ToolExecuted]] passed to `traceEvent`.
   *
   * @param toolName the name of the tool that was called
   * @param input the input supplied to the tool
   * @param output the output the tool returned, or its error
   * @param duration how long the call took
   * @param success whether the call succeeded
   */
  final def traceToolCall(
    toolName: String,
    input: String,
    output: String,
    duration: FiniteDuration,
    success: Boolean
  ): Result[Unit] =
    this.traceEvent(TraceEvent.ToolExecuted(toolName, input, output, duration, success))

  /**
   * Records an error with where it occurred: a [[TraceEvent.ErrorOccurred]] passed to `traceEvent`.
   *
   * @param error the error to record
   * @param context the operation in which the error occurred, such as "fetching weather data"
   */
  final def traceError(error: Throwable, context: String = ""): Result[Unit] =
    this.traceEvent(TraceEvent.ErrorOccurred.of(error, context))

  /**
   * Records an `LLMError` - the `Left` of a `Result`, which is not an exception - with where it occurred: a
   * [[TraceEvent.ErrorOccurred]] with its message and type, passed to `traceEvent`.
   *
   * @param error the error to record
   * @param context the operation in which the error occurred, such as "fetching weather data"
   */
  final def traceError(error: LLMError, context: String): Result[Unit] =
    this.traceEvent(TraceEvent.ErrorOccurred.of(error, context))

  /**
   * Records a completion received from a model: a [[TraceEvent.CompletionReceived]] - the completion's id, `model`,
   * the number of tool calls in its message, the message content and the served tier - passed to `traceEvent`.
   *
   * @param completion the model response whose details are to be traced
   * @param model the model identifier to associate with this completion
   */
  final def traceCompletion(completion: Completion, model: ModelName): Result[Unit] =
    this.traceEvent(
      TraceEvent.CompletionReceived(
        id = completion.id,
        model = model,
        toolCalls = completion.message.toolCalls.size,
        content = completion.message.content,
        servedTier = completion.servedTier
      )
    )

  /**
   * Records token usage for a model operation: a [[TraceEvent.TokenUsageRecorded]] passed to `traceEvent`.
   *
   * @param usage the token usage reported for the operation
   * @param model the model identifier to associate with this usage
   * @param operation a caller-defined label describing the operation, such as "completion"
   */
  final def traceTokenUsage(usage: TokenUsage, model: ModelName, operation: String): Result[Unit] =
    this.traceEvent(TraceEvent.TokenUsageRecorded(usage, model, operation))

  /**
   * Emits a named `CustomEvent` with no additional data payload.
   *
   * Wraps the string in a `TraceEvent.CustomEvent` with an empty JSON object
   * as its data field before delegating to `traceEvent(TraceEvent)`.
   * Use the typed overload for events that carry structured data.
   *
   * @param event Human-readable event name forwarded as `CustomEvent.name`
   */
  final def traceEvent(event: String): Result[Unit] = {
    val customEvent = TraceEvent.CustomEvent(event, ujson.Obj())
    this.traceEvent(customEvent)
  }

  /**
   * Trace embedding token usage for cost tracking.
   *
   * @param usage Token usage from embedding operation
   * @param model Embedding model name
   * @param operation Type: "indexing", "query", "evaluation"
   * @param inputCount Number of texts embedded
   */
  final def traceEmbeddingUsage(
    usage: EmbeddingUsage,
    model: ModelName,
    operation: String,
    inputCount: Int
  ): Result[Unit] = {
    val event = TraceEvent.EmbeddingUsageRecorded(usage, model, operation, inputCount)
    this.traceEvent(event)
  }

  /**
   * Trace cost in USD for any operation.
   *
   * @param costUsd Cost in US dollars
   * @param model Model name
   * @param operation Type: "embedding", "completion", "evaluation"
   * @param tokenCount Total tokens used
   * @param costType Category: "embedding", "completion", "total"
   */
  final def traceCost(
    costUsd: Double,
    model: ModelName,
    operation: String,
    tokenCount: Int,
    costType: String
  ): Result[Unit] = {
    val event = TraceEvent.CostRecorded(costUsd, model, operation, tokenCount, costType)
    this.traceEvent(event)
  }

  /**
   * Trace completion of a RAG operation with metrics.
   *
   * @param operation Type: "index", "search", "answer", "evaluate"
   * @param duration Wall-clock duration
   * @param embeddingTokens Optional embedding token count
   * @param llmPromptTokens Optional LLM prompt tokens
   * @param llmCompletionTokens Optional LLM completion tokens
   * @param totalCostUsd Optional total cost in USD
   */
  final def traceRAGOperation(
    operation: String,
    duration: scala.concurrent.duration.FiniteDuration,
    embeddingTokens: Option[Int] = None,
    llmPromptTokens: Option[Int] = None,
    llmCompletionTokens: Option[Int] = None,
    totalCostUsd: Option[Double] = None
  ): Result[Unit] = {
    val event = TraceEvent.RAGOperationCompleted(
      operation,
      duration,
      embeddingTokens,
      llmPromptTokens,
      llmCompletionTokens,
      totalCostUsd
    )
    this.traceEvent(event)
  }

  /**
   * Releases what the tracer holds - an exporter's threads and connections - flushing what it has buffered. Does
   * nothing unless a backend overrides it; a tracer that wraps others closes them. Call it once, when the
   * application is done tracing.
   */
  def close(): Unit = ()
}

/**
 * Utilities for composing multiple tracers.
 *
 * Provides functional composition patterns for combining, filtering,
 * and transforming trace events across multiple tracing backends.
 *
 * == Combining Tracers ==
 *
 * Send events to multiple backends simultaneously:
 *
 * {{{
 * val combined = TracingComposer.combine(consoleTracer, langfuseTracer)
 * combined.traceEvent(event) // Sends to both
 * }}}
 *
 * == Filtering Events ==
 *
 * Only trace events matching a predicate:
 *
 * {{{
 * val errorsOnly = TracingComposer.filter(tracer)(_.eventType == "error_occurred")
 * }}}
 *
 * == Transforming Events ==
 *
 * Modify events before tracing:
 *
 * {{{
 * val enriched = TracingComposer.transform(tracer) {
 *   case e: TraceEvent.CustomEvent => e.withName("prefix_" + e.name)
 *   case other => other
 * }
 * }}}
 */
@Stable
object TracingComposer {

  /** Combine multiple tracers into one that sends events to all backends. */
  def combine(tracers: Tracing*): Tracing = new CompositeTracing(tracers.toVector)

  /** Filter events before sending to the underlying tracer. */
  def filter(tracer: Tracing)(predicate: TraceEvent => Boolean): Tracing =
    new FilteredTracing(tracer, predicate)

  /** Transform events before sending to the underlying tracer. */
  def transform(tracer: Tracing)(f: TraceEvent => TraceEvent): Tracing =
    new TransformedTracing(tracer, f)
}

/**
 * A tracer of llm4s's own that hands its events on to others: a composition, a filter, a transform, the scrubbing
 * wrapper. What it does to an event on the way - which tracers get it, and as what - is written once, in [[relay]]:
 * `traceEvent` is that with each tracer's own `traceEvent`, and [[UsageAccounting.trace]], which descends into a
 * wrapper to treat its parts apart (#3438), is that with itself. So no route hands a tracer an event this one would
 * have dropped, changed or scrubbed (#3459).
 */
private[llm4s] trait RelayingTracing extends Tracing {

  /** The tracers this one hands events to. */
  private[trace] def relaysTo: Seq[Tracing]

  /**
   * Hands `event`, as this tracer passes it on, to each tracer that is to get it, through `deliver`; the result is
   * this tracer's own for the event.
   */
  private[trace] def relay(event: TraceEvent)(deliver: (Tracing, TraceEvent) => Result[Unit]): Result[Unit]

  final def traceEvent(event: TraceEvent): Result[Unit] = relay(event)(_.traceEvent(_))

  final override def parts: Seq[Tracing] = relaysTo
}

/**
 * Fans a single event out to multiple [[Tracing]] backends.
 *
 * `traceEvent` returns `Right(())` as long as at least one backend succeeds.
 * Only when every backend returns a `Left` does this implementation propagate
 * a failure (the first error in the list).  Use this soft-failure behaviour to
 * prevent a single broken backend from silencing all observability.
 */
private class CompositeTracing(tracers: Vector[Tracing]) extends RelayingTracing {
  // any part that records content: each part that does not drops the content it is handed (#2950)
  override def capturesContent: Boolean = tracers.exists(_.capturesContent)

  private[trace] def relaysTo: Seq[Tracing] = tracers

  /** Hands each part the event: a failure only when every part fails, the first one's. */
  private[trace] def relay(event: TraceEvent)(deliver: (Tracing, TraceEvent) => Result[Unit]): Result[Unit] = {
    val results = tracers.map(deliver(_, event))
    val errors  = results.collect { case Left(error) => error }
    if (errors.size == results.size) Left(errors.head) else Right(())
  }

  // every tracer is closed, whatever an earlier one's close throws
  override def close(): Unit = tracers.foreach(t => scala.util.Try(t.close()))
}

private class FilteredTracing(underlying: Tracing, predicate: TraceEvent => Boolean) extends RelayingTracing {
  override def capturesContent: Boolean = underlying.capturesContent

  private[trace] def relaysTo: Seq[Tracing] = Seq(underlying)

  private[trace] def relay(event: TraceEvent)(deliver: (Tracing, TraceEvent) => Result[Unit]): Result[Unit] =
    if (predicate(event)) deliver(underlying, event) else Right(())

  override def close(): Unit = underlying.close()
}

private class TransformedTracing(underlying: Tracing, transform: TraceEvent => TraceEvent) extends RelayingTracing {
  override def capturesContent: Boolean = underlying.capturesContent

  private[trace] def relaysTo: Seq[Tracing] = Seq(underlying)

  private[trace] def relay(event: TraceEvent)(deliver: (Tracing, TraceEvent) => Result[Unit]): Result[Unit] =
    deliver(underlying, transform(event))

  override def close(): Unit = underlying.close()
}

/**
 * An event of an agent's model step, routed to each part of the client's tracer by what the agent's tracer reaches
 * (#3438, #3459, RFC 0011). The step runs under one of the run's spans, which the agent's tracer emits - a committed
 * step's `chat` span with the call's usage. So a part the agent's tracer '''reaches''' has that span: it gets the
 * event placed under it, and a committed completion without its usage, which the span reports. Every other part - a
 * second backend the agent does not trace to - never receives the span: it gets the event unplaced, with its usage.
 * The event's content is an agent run's either way ([[TraceEvent.agentContent]]), which is what a backend withholds
 * content by; placement no longer has to say it.
 *
 * A tracer reaches a part when it is that part or, through any depth of [[Tracing.parts]], wraps it. llm4s's own
 * wrappers ([[TracingComposer]]'s, [[TraceScrubbing.wrap]]'s) are [[RelayingTracing]]s: each part's event goes through
 * the wrapper's own step, one part at a time. A wrapper of an application's own has no such step: it is handed one
 * event for all its parts ([[whole]]). A filter is taken to pass the run's span: its predicate is not asked.
 */
private[llm4s] object UsageAccounting {

  /** Whether an event traced to `tracer` reaches `part`: it is `part`, or wraps it ([[Tracing.parts]]). */
  def reaches(tracer: Tracing, part: Tracing): Boolean = reaches(tracer, part, Nil)

  // `seen` ends a walk through a tracer that lists itself among its parts
  private def reaches(tracer: Tracing, part: Tracing, seen: List[Tracing]): Boolean =
    (tracer eq part) ||
      (!seen.exists(_ eq tracer) && tracer.parts.exists(reaches(_, part, tracer :: seen)))

  /** The tracers `tracer`'s events end in: itself when it declares no parts, else its parts' own. */
  private def ends(tracer: Tracing, seen: List[Tracing]): Seq[Tracing] =
    if (seen.exists(_ eq tracer)) Nil
    else
      tracer.parts match {
        case Seq() => Seq(tracer)
        case parts => parts.flatMap(ends(_, tracer :: seen))
      }

  /**
   * Traces a committed step's `event` to `tracing`: placed and without its usage on each part `accountedBy` reaches,
   * unplaced and with it on every other.
   */
  def trace(tracing: Tracing, event: TraceEvent, accountedBy: Tracing): Result[Unit] =
    route(tracing, event, accountedBy)(withoutUsage)

  /**
   * Traces `event` to `tracing`: as `reached` makes it on each part `accountedBy` reaches, which has the span the
   * event is placed under, and unplaced on every other.
   */
  def route(tracing: Tracing, event: TraceEvent, accountedBy: Tracing)(
    reached: TraceEvent => TraceEvent
  ): Result[Unit] =
    if (reaches(accountedBy, tracing)) tracing.traceEvent(reached(event))
    else
      tracing match {
        // the wrapper's own step, the one `traceEvent` takes: its parts get what it would have handed them
        case relaying: RelayingTracing => relaying.relay(event)(route(_, _, accountedBy)(reached))
        case other                     => other.traceEvent(whole(other, event, accountedBy)(reached))
      }

  /**
   * The one event a tracer that is not llm4s's own is handed for everything behind it. A backend, or a wrapper that
   * declares no parts, has nothing the agent's tracer reaches: unplaced. A wrapper whose every end the agent's tracer
   * reaches: as a reached part's. One with some ends reached and some not cannot be given both: it gets the event as
   * emitted - placed, with its usage - which is what 1.0 handed every wrapper of an application's own. A reached end
   * then counts a committed call twice (its `chat` span, and this event), and an unreached one shows the event under a
   * span it never received; the other way, without the usage, an unreached end would lose the call's usage with no
   * other record of it (RFC 0011).
   */
  private def whole(tracer: Tracing, event: TraceEvent, accountedBy: Tracing)(
    reached: TraceEvent => TraceEvent
  ): TraceEvent = {
    val behind = ends(tracer, Nil).filterNot(_ eq tracer)
    val has    = behind.count(reaches(accountedBy, _))
    if (has == 0) unplaced(event)
    else if (has == behind.size) reached(event)
    else event
  }

  private def withoutUsage(event: TraceEvent): TraceEvent = event match {
    case completion: TraceEvent.CompletionReceived => completion.withUsage(None)
    case other                                     => other
  }

  /** `event` on its own, for a tracer that never receives the span it was placed under. */
  private def unplaced(event: TraceEvent): TraceEvent = event match {
    case completion: TraceEvent.CompletionReceived    => completion.withSpan(None)
    case error: TraceEvent.ErrorOccurred              => error.withSpan(None)
    case embedding: TraceEvent.EmbeddingUsageRecorded => embedding.withSpan(None)
    case cost: TraceEvent.CostRecorded                => cost.withSpan(None)
    case other                                        => other
  }
}

/**
 * Selects a tracing backend.
 *
 * `NoOp` and `Console` are built by core itself, and are the only modes core has a
 * case for. Every other mode is a [[TracingMode.Named]] served by a
 * [[org.llm4s.trace.spi.TracingBackend]] found on the classpath: `Named("langfuse")`
 * by `llm4s-observability`, `Named("opentelemetry")` by `llm4s-observability-otel`,
 * and any third-party backend the same way (D2, #1133). `TracingMode.Langfuse` and
 * `TracingMode.OpenTelemetry` were removed when their backends left core.
 *
 * The `TRACING_MODE` environment variable (`llm4s.tracing.mode`) is the standard
 * way to select a mode; see `Llm4sConfig.tracing`.
 */
@Stable
sealed trait TracingMode extends Product with Serializable {

  /** The canonical config value for this mode, as [[TracingMode.fromString]] reads it. */
  def name: String
}

/**
 * Defines built-in and named tracing modes and provides case-insensitive
 * parsing of mode strings.
 */
object TracingMode {
  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  case object Console extends TracingMode { val name = "console" }
  case object NoOp    extends TracingMode { val name = "noop"    }

  /**
   * A mode served by a [[org.llm4s.trace.spi.TracingBackend]] rather than by core.
   *
   * This is what makes the set of modes open: a backend declares
   * `TracingMode.Named("datadog")` and `TRACING_MODE=datadog` selects it, with no
   * edit to core. Langfuse (`Named("langfuse")`, in `llm4s-observability`) and
   * OpenTelemetry (`Named("opentelemetry")`, in `llm4s-observability-otel`) are
   * registered exactly this way. Matching against a backend is case-insensitive.
   *
   * @param name the mode's config value; [[fromString]] produces it lower-cased
   */
  final case class Named(name: String) extends TracingMode

  /**
   * Parses a mode string into a `TracingMode`, case-insensitively.
   *
   * `"console"` gives `Console`; `"none"` and `"noop"` give `NoOp`.
   * Any other non-blank value, `"langfuse"` and `"opentelemetry"` included, becomes
   * [[Named]], lower-cased, for a backend outside core to claim by its mode or one of
   * its [[org.llm4s.trace.spi.TracingBackend.aliases aliases]]; whether one does is
   * decided when the tracer is built, by `Tracing.fromSettings`. Core knows no alias:
   * `"otel"` is `Named("otel")`, which `llm4s-observability-otel`'s backend answers to.
   * A blank value logs a warning and returns `NoOp`.
   *
   * @param mode mode string, typically the value of the `TRACING_MODE` environment variable
   * @return the matching `TracingMode`
   */
  def fromString(mode: String): TracingMode = mode.trim.toLowerCase(Locale.ROOT) match {
    case "console"       => Console
    case "none" | "noop" => NoOp
    case "" =>
      logger.warn("Blank tracing mode, falling back to NoOp")
      NoOp
    case other => Named(other)
  }
}

/**
 * Factory for creating [[Tracing]] instances.
 *
 * {{{
 * // From TracingSettings: a missing or failing backend is an error the caller sees
 * val checked: Result[Tracing] = Tracing.fromSettings(settings)
 *
 * // A caller that would rather run untraced than not at all says so where it builds the tracer
 * val tracing: Tracing = checked.getOrElse(new NoOpTracing())
 *
 * // Direct instantiation
 * val console = new ConsoleTracing()
 * val noop = new NoOpTracing()
 * }}}
 *
 * @see [[TracingMode]] for available modes
 * @see [[org.llm4s.trace.spi.TracingBackend]] for adding a backend
 */
object Tracing {

  // The llm4s artifact that registers each well-known mode name, named in the missing-backend
  // error. Message text only: dispatch never consults it, a third-party mode needs no entry,
  // and `otel` is here as a name an operator may have written, not as an alias core resolves.
  private val knownArtifacts: Map[String, String] = Map(
    "langfuse"      -> "llm4s-observability",
    "opentelemetry" -> "llm4s-observability-otel",
    "otel"          -> "llm4s-observability-otel"
  )

  /**
   * Builds the tracer `settings` select, reporting a missing or failing backend as an error.
   *
   * `NoOp` and `Console` are built directly; `Console` reads `captureContent` from the extras
   * (`llm4s.tracing.console`), and a value other than `true` or `false` is a
   * [[org.llm4s.error.ConfigurationError]]. Any other mode is dispatched to the
   * [[org.llm4s.trace.spi.TracingBackend]] discovered for it on the classpath.
   *
   * Every tracer this returns replaces each credential llm4s holds (an API key, a token, a store password) with
   * `[REDACTED]` in every string field of every event before its backend sees it (#1965): llm4s's own backends do so
   * themselves, however they are built, and a third-party backend's tracer is wrapped to do so. Nothing else in an
   * event is masked.
   *
   * @return the tracer, or a [[org.llm4s.error.ConfigurationError]] when no backend
   *         is registered for the mode - naming the llm4s module to add for `langfuse`
   *         (`llm4s-observability`) and `opentelemetry` (`llm4s-observability-otel`) - or when
   *         more than one answers to it, or the backend's own error when it cannot start
   */
  def fromSettings(settings: TracingSettings): Result[Tracing] =
    resolve(settings, TracingBackends.discover())

  /**
   * As [[fromSettings(settings:*]], dispatching to `backends` rather than to what
   * is discovered - for an explicitly registered backend, or a shaded jar whose
   * services files did not survive.
   */
  def fromSettings(settings: TracingSettings, backends: TracingBackends): Result[Tracing] =
    resolve(settings, backends)

  // `backends` is by-name so NoOp and Console never pay for a classpath scan.
  private def resolve(settings: TracingSettings, backends: => TracingBackends): Result[Tracing] =
    canonical(settings.mode) match {
      case TracingMode.NoOp    => Right(new NoOpTracing())
      case TracingMode.Console => ConsoleTracing.fromExtras(settings.extras)
      case mode =>
        val available = backends
        available.find(mode).flatMap {
          // a backend's tracer that does not scrub registered credentials itself is wrapped once (#1965)
          case Some(backend) => createWith(backend, settings).map(TraceScrubbing.wrap)
          case None          => Left(missingBackend(mode, available))
        }
    }

  // A hand-built `Named("console")` means the built-in mode, as `fromString("console")` does.
  private def canonical(mode: TracingMode): TracingMode = mode match {
    case TracingMode.Named(name) => TracingMode.fromString(name)
    case other                   => other
  }

  // scalafix:off DisableSyntax.NoKeywordCatch
  private def createWith(backend: TracingBackend, settings: TracingSettings): Result[Tracing] =
    try backend.create(settings)
    catch {
      // A LinkageError here is a backend jar built against another llm4s, or missing its own
      // dependency; either way it is this backend's failure, not the application's.
      case error: LinkageError =>
        Left(UnknownError(s"Tracing backend ${backend.getClass.getName} failed to start: $error", error))
      case NonFatal(error) =>
        Left(UnknownError(s"Tracing backend ${backend.getClass.getName} failed to start: $error", error))
    }
  // scalafix:on DisableSyntax.NoKeywordCatch

  private def missingBackend(mode: TracingMode, backends: TracingBackends): ConfigurationError = {
    val hint = knownArtifacts
      .get(mode.name.toLowerCase(Locale.ROOT))
      .fold("")(artifact => s" Add the 'org.llm4s' %% '$artifact' dependency.")
    val registered = backends.modes.map(_.name) ++ Seq(TracingMode.Console.name, TracingMode.NoOp.name)
    val failures =
      if (backends.failures.isEmpty) ""
      else s" Discovery reported: ${backends.failures.mkString("; ")}."
    ConfigurationError(
      s"Tracing mode '${mode.name}' is configured but no TracingBackend for it is on the classpath.$hint " +
        s"Available modes: ${registered.mkString(", ")}.$failures"
    )
  }
}
