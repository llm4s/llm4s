package org.llm4s.trace

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.`export`.SpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import org.llm4s.security.KnownSecrets
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * Layer A over traces (#1965): no registered credential reaches an OpenTelemetry span - its name, attributes, events,
 * recorded exceptions or status - from any field of any event, with content capture on.
 */
class OpenTelemetryTraceScrubbingSpec extends AnyWordSpec with Matchers with org.scalatest.LoneElement:
  import TraceLeakFixtures.*

  final private class Collecting extends SpanExporter:
    val spans = new ConcurrentLinkedQueue[SpanData]()
    def `export`(batch: java.util.Collection[SpanData]): CompletableResultCode =
      spans.addAll(batch)
      CompletableResultCode.ofSuccess()
    def flush(): CompletableResultCode    = CompletableResultCode.ofSuccess()
    def shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()

  "OpenTelemetryTracing" should {
    embeddings.foreach { case (form, x) =>
      s"export no registered credential, $form, from any field of any event" in KnownSecrets.isolated {
        register()
        val exporter = new Collecting
        val tracing  = OpenTelemetryTracing.exportingTo("scrub-spec", exporter, captureContent = true)
        try events(x).foreach(e => tracing.traceEvent(e) shouldBe Right(()))
        finally tracing.close()
        val spans = exporter.spans.asScala.toVector
        spans should not be empty
        // SpanData's text holds its name, attributes, events (a recorded exception's message and stack trace) and status
        val exported = spans.map(_.toString).mkString("\n")
        exported should include("REDACTED")
        leaks(exported) shouldBe empty
      }
    }

    "export no credential split across text parts, or in a media URL or a tool call id" in KnownSecrets.isolated {
      registerDerived()
      val exporter = new Collecting
      val tracing  = OpenTelemetryTracing.exportingTo("scrub-spec", exporter, captureContent = true)
      try derivedEvents.foreach(e => tracing.traceEvent(e) shouldBe Right(()))
      finally tracing.close()
      val exported = exporter.spans.asScala.toVector.map(_.toString).mkString("\n")
      exported should include("gen_ai.input.messages")
      derivedLeaks(exported) shouldBe empty
    }

    "export no provider id that is a credential, and no credential its own joins spell, without captureContent" in
      KnownSecrets.isolated {
        org.llm4s.security.Secret(ProviderSecret)
        Joined.foreach(org.llm4s.security.Secret(_))
        val exporter = new Collecting
        val tracing  = OpenTelemetryTracing.exportingTo("scrub-spec", exporter)
        try (providerEvents ++ joinedEvents).foreach(e => tracing.traceEvent(e) shouldBe Right(()))
        finally tracing.close()
        val exported = exporter.spans.asScala.toVector.map(_.toString).mkString("\n")
        exported should include("[redacted]")
        (exported should not).include(ProviderSecret)
        Joined.filter(exported.contains) shouldBe empty
      }

    "export no credential an attribute name spells, a name built from event data (#1965, Codex)" in
      KnownSecrets.isolated {
        org.llm4s.security.Secret("stage_retrieval_ms")
        val exporter = new Collecting
        val tracing  = OpenTelemetryTracing.exportingTo("scrub-spec", exporter)
        try
          tracing.traceEvent(
            TraceEvent.RAGOperationCompleted(
              "search",
              scala.concurrent.duration.Duration(5, "ms"),
              stageDurations = Map("retrieval" -> scala.concurrent.duration.Duration(3, "ms"))
            )
          ) shouldBe Right(())
        finally tracing.close()
        val span = exporter.spans.asScala.toVector.loneElement
        span.getAttributes.asMap.asScala.keys.map(_.getKey) should contain("[REDACTED]")
        (span.toString should not).include("stage_retrieval_ms")
      }

    "carry a failed call's message as its status, a registered credential scrubbed and nothing else masked" in
      KnownSecrets.isolated {
        register()
        val exporter = new Collecting
        val tracing  = OpenTelemetryTracing.exportingTo("scrub-spec", exporter)
        try
          tracing.traceEvent(
            TraceEvent.ErrorOccurred(
              s"rejected $Credential, api_key=abc12345",
              "AuthError",
              "chat",
              operation = Some("chat")
            )
          ) shouldBe Right(())
        finally tracing.close()
        exporter.spans.asScala.toVector.map(_.getStatus.getDescription) should contain(
          "rejected [REDACTED], api_key=abc12345"
        )
      }
  }
