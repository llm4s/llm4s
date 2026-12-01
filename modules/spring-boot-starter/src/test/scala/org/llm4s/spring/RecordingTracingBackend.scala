package org.llm4s.spring

import org.llm4s.llmconnect.config.TracingSettings
import org.llm4s.trace.{ TraceEvent, Tracing, TracingMode }
import org.llm4s.trace.spi.TracingBackend
import org.llm4s.types.Result

import java.util.concurrent.CopyOnWriteArrayList

/** A tracer that keeps the events it is given, and the settings its backend was configured with. */
final class RecordingTracing(val extras: Map[String, String]) extends Tracing {
  val events: CopyOnWriteArrayList[TraceEvent] = new CopyOnWriteArrayList[TraceEvent]()
  @volatile var shutDown: Boolean              = false

  override def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
  override def close(): Unit                               = shutDown = true
}

object RecordingTracing {

  /**
   * The recording tracer a configured `Tracing` bean holds: `Tracing.fromSettings` hands back a third-party backend's
   * tracer wrapped so that each event is scrubbed of registered credentials first (#1965).
   */
  def of(tracing: Tracing): RecordingTracing = tracing match {
    case scrubbed: org.llm4s.trace.TraceScrubbing.Scrubbed => of(scrubbed.underlying)
    case recording: RecordingTracing                       => recording
    case other => throw new ClassCastException(s"${other.getClass.getName} is not a RecordingTracing")
  }
}

/**
 * The `spring-recording` tracing mode, registered by this module's test `META-INF/services`: what the starter's
 * `llm4s.tracing.*` properties configure when a `TracingBackend` such as `llm4s-observability-otel`'s is present (#2279).
 */
final class RecordingTracingBackend extends TracingBackend {
  override def mode: TracingMode = TracingMode.Named(RecordingTracingBackend.Mode)

  override def create(settings: TracingSettings): Result[Tracing] = Right(new RecordingTracing(settings.extras))
}

object RecordingTracingBackend {
  final val Mode = "spring-recording"
}
