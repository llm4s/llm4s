package org.llm4s.trace

import org.llm4s.llmconnect.model.{ AssistantMessage, Message, ServiceTier, SystemMessage, ToolMessage, UserMessage }
import org.llm4s.security.KnownSecrets
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import java.util.IdentityHashMap
import scala.util.Try

/**
 * Layer A of the layered redaction design (#1932, #1965) for traces: every string field of a [[TraceEvent]] with each
 * credential llm4s holds (`KnownSecrets`, raw, JSON-escaped and URL-encoded) replaced by `[REDACTED]`, before any
 * backend renders or exports it. Nothing else is masked: prompts, completions and tool output are the user data
 * tracing exists to show, so no heuristic runs over them.
 *
 * '''Where it runs.''' Exactly once per event on every route:
 *  - each tracer llm4s ships (console, Langfuse, OpenTelemetry and its file exporter, the trace collector) scrubs at
 *    the top of its own `traceEvent`, so one built directly (`new ConsoleTracing()`, `new LangfuseTracing(...)`) is
 *    covered as well as one built from settings; they carry the [[TraceScrubbing.ScrubsKnownSecrets]] marker;
 *  - a third-party [[org.llm4s.trace.spi.TracingBackend]]'s tracer, built by `Tracing.fromSettings`, is wrapped in
 *    [[TraceScrubbing.Scrubbed]] unless it carries the marker.
 * Composers (`TracingComposer.combine`, `filter`, `transform`) add no pass: the tracers they reach scrub.
 */
private[llm4s] object TraceScrubbing {

  /**
   * Marks a tracer that scrubs every event itself (with [[event]], first thing in `traceEvent`), so that
   * `Tracing.fromSettings` does not wrap it a second time.
   */
  trait ScrubsKnownSecrets { self: Tracing => }

  /** A tracer that hands `underlying` each event scrubbed: for a backend that does not scrub itself. */
  final class Scrubbed(val underlying: Tracing) extends Tracing with ScrubsKnownSecrets {
    def traceEvent(event: TraceEvent): Result[Unit] = underlying.traceEvent(TraceScrubbing.event(event))
    override def close(): Unit                      = underlying.close()
  }

  /** `tracer`, scrubbing every event: itself when it scrubs already, otherwise wrapped once. */
  def wrap(tracer: Tracing): Tracing = tracer match {
    case _: ScrubsKnownSecrets => tracer
    case other                 => new Scrubbed(other)
  }

  /** `text` with every registered credential replaced; `null` stays `null`. */
  def text(text: String): String = Redaction.scrubKnown(text)

  /**
   * `event` with every string field scrubbed: names, ids, operations, model names, content, messages (their text,
   * tool calls, thinking), tool input and output, error messages and their cause, custom event data (keys and string
   * values at any depth). The event itself when nothing is registered. A `CompletionReceived`'s `options` are kept as
   * they are: they hold sampling numbers, tool definitions and schemas, none of them free text a call fills.
   */
  def event(event: TraceEvent): TraceEvent =
    if (event == null || KnownSecrets.size == 0) event
    else
      event match {
        case e: TraceEvent.CompletionReceived =>
          e.withId(text(e.id))
            .withModel(model(e.model))
            .withContent(text(e.content))
            .withServerAddress(e.serverAddress.map(text))
            .withResponseModel(e.responseModel.map(model))
            .withFinishReasons(e.finishReasons.map(text))
            .withInput(messages(e.input))
            .withServedTier(e.servedTier.map(tier))
        case e: TraceEvent.ToolExecuted =>
          e.withName(text(e.name)).withInput(text(e.input)).withOutput(text(e.output))
        case e: TraceEvent.ErrorOccurred =>
          e.withMessage(text(e.message))
            .withErrorType(text(e.errorType))
            .withContext(text(e.context))
            .withCause(e.cause.map(throwable))
            .withOperation(e.operation.map(text))
            .withModel(e.model.map(model))
        case e: TraceEvent.TokenUsageRecorded =>
          e.withModel(model(e.model)).withOperation(text(e.operation))
        case e: TraceEvent.AgentRunEnded =>
          e.withThreadId(text(e.threadId))
            .withRunId(text(e.runId))
            .withAgent(text(e.agent))
            .withMessages(messages(e.messages))
            .withParentThreadId(e.parentThreadId.map(text))
            .withParentRunId(e.parentRunId.map(text))
            .withUserId(e.userId.map(text))
            .withBlockedBy(e.blockedBy.map(text))
            .withActiveAgent(e.activeAgent.map(text))
        case e: TraceEvent.CustomEvent =>
          e.withName(text(e.name)).withData(json(e.data))
        case e: TraceEvent.EmbeddingUsageRecorded =>
          e.withModel(model(e.model)).withOperation(text(e.operation))
        case e: TraceEvent.CostRecorded =>
          e.withModel(model(e.model)).withOperation(text(e.operation)).withCostType(text(e.costType))
        case e: TraceEvent.RAGOperationCompleted =>
          e.withOperation(text(e.operation)).withStageDurations(e.stageDurations.map { case (k, d) => text(k) -> d })
        case e: TraceEvent.ImageGenerationCompleted =>
          e.withModel(model(e.model))
            .withOperation(text(e.operation))
            .withSize(text(e.size))
            .withQuality(text(e.quality))
            .withErrorMessage(e.errorMessage.map(text))
        case e: TraceEvent.CacheHit  => e
        case e: TraceEvent.CacheMiss => e
      }

  private def model(m: ModelName): ModelName = ModelName(text(m.asString))

  private def tier(t: ServiceTier): ServiceTier = t match {
    case ServiceTier.Other(raw) => ServiceTier.Other(text(raw))
    case other                  => other
  }

  /** `value` with every string and every object key scrubbed, at any depth. */
  def json(value: ujson.Value): ujson.Value = value match {
    case ujson.Str(s) => ujson.Str(text(s))
    case o: ujson.Obj => ujson.Obj.from(o.value.iterator.map { case (k, v) => text(k) -> json(v) })
    case a: ujson.Arr => ujson.Arr.from(a.value.iterator.map(json))
    case other        => other
  }

  private def messages(ms: Seq[Message]): Seq[Message] = ms.map(message)

  /**
   * `m` with every string in it scrubbed, through its stored JSON, which names every field: itself when nothing in it
   * is registered. A message the scrubbed JSON no longer reads as (a masked base64 image) keeps its role and its
   * scrubbed text, and loses the rest: dropping is the safe direction.
   */
  private def message(m: Message): Message =
    if (m == null) m
    else {
      val original = upickle.default.writeJs(m)
      val scrubbed = json(original)
      if (scrubbed == original) m
      else
        Try(upickle.default.read[Message](scrubbed)).getOrElse {
          val content = text(m.content)
          m match {
            case _: SystemMessage    => SystemMessage(content)
            case _: AssistantMessage => AssistantMessage(content)
            case t: ToolMessage      => ToolMessage(content, t.toolCallId)
            case _: UserMessage      => UserMessage(content)
          }
        }
    }

  /**
   * `t` itself when no message in its chain (causes and suppressed) holds a registered credential; otherwise a
   * stand-in of the same shape - each throwable's class name, scrubbed message and stack trace - since an exporter
   * records the whole chain (OpenTelemetry's `recordException`). A stand-in's class is [[ScrubbedThrowable]]; its
   * `toString`, and so a printed stack trace, names the original class.
   */
  private[trace] def throwable(t: Throwable): Throwable =
    if (t == null || !chainHolds(t, new IdentityHashMap[Throwable, Unit]())) t
    else standIn(t, new IdentityHashMap[Throwable, Throwable]())

  private def messageOf(t: Throwable): String = Try(t.getMessage).toOption.flatMap(Option(_)).orNull
  private def described(t: Throwable): String = Try(t.toString).getOrElse("")

  private def holds(s: String): Boolean = s != null && text(s) != s

  private def chainHolds(t: Throwable, seen: IdentityHashMap[Throwable, Unit]): Boolean =
    if (t == null || seen.containsKey(t)) false
    else {
      seen.put(t, ())
      holds(messageOf(t)) || holds(described(t)) ||
      chainHolds(Try(t.getCause).getOrElse(null), seen) ||
      Try(t.getSuppressed.toSeq).getOrElse(Seq.empty).exists(chainHolds(_, seen))
    }

  private def standIn(t: Throwable, done: IdentityHashMap[Throwable, Throwable]): Throwable =
    Option(done.get(t)).getOrElse {
      val copy = new ScrubbedThrowable(t.getClass.getName, text(messageOf(t)))
      done.put(t, copy)
      copy.setStackTrace(Try(t.getStackTrace).getOrElse(Array.empty))
      Option(Try(t.getCause).getOrElse(null)).filter(_ ne t).foreach(c => copy.cause = standIn(c, done))
      Try(t.getSuppressed.toSeq).getOrElse(Seq.empty).foreach(s => copy.addSuppressed(standIn(s, done)))
      copy
    }

  /** A throwable's stand-in once a registered credential is scrubbed from its message. */
  final private[trace] class ScrubbedThrowable(val originalClassName: String, message: String)
      extends Throwable(message) {
    // set once, after construction, since a cause chain may loop back to this stand-in
    private[TraceScrubbing] var cause: Throwable = null
    override def getCause: Throwable             = cause
    override def toString: String = Option(message).fold(originalClassName)(m => s"$originalClassName: $m")
  }
}
