package org.llm4s.trace

import org.llm4s.types.ProviderModelTypes.ModelName
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.`export`.SpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import org.llm4s.llmconnect.config.FileTracingConfig
import org.llm4s.llmconnect.model.UserMessage
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * An agent run's content (#2950) as the OpenTelemetry and file backends export it: a traced client's completion and a
 * tool call's content, placed under the run's `chat` and `execute_tool` spans, are spans with exactly those parents;
 * their messages, arguments and results are recorded only with `captureContent`.
 */
class OpenTelemetryRunContentSpec extends AnyWordSpec with Matchers:

  final private class Collecting extends SpanExporter:
    val spans = new ConcurrentLinkedQueue[SpanData]()
    def `export`(batch: java.util.Collection[SpanData]): CompletableResultCode =
      spans.addAll(batch)
      CompletableResultCode.ofSuccess()
    def flush(): CompletableResultCode    = CompletableResultCode.ofSuccess()
    def shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()

  private val t0      = Instant.parse("2026-11-30T10:00:00Z")
  private val run     = TraceContext.rootFor("run-1")
  private val chat    = run.spanFor("chat")
  private val toolRun = run.spanFor("tool")

  private def contentEvents: Seq[TraceEvent] = Seq(
    TraceEvent.CompletionReceived(
      "id-1",
      ModelName("m"),
      0,
      "secret answer",
      t0.plusSeconds(1),
      input = Seq(UserMessage("secret query")),
      span = Some(TraceSpan(chat.spanFor("content"), Some(chat), t0))
    ),
    TraceEvent.ToolExecuted(
      "probe",
      """{"text":"secret argument"}""",
      "secret result",
      1.second,
      success = true,
      t0.plusSeconds(2),
      Some(TraceSpan(toolRun.spanFor("content"), Some(toolRun), t0.plusSeconds(1)))
    )
  )

  private def exported(capture: Boolean): Vector[SpanData] =
    val exporter = new Collecting
    val tracing  = OpenTelemetryTracing.exportingTo("run-content-spec", exporter, captureContent = capture)
    try contentEvents.foreach(tracing.traceEvent)
    finally tracing.close()
    exporter.spans.asScala.toVector

  private def allAttributes(span: SpanData): String =
    span.getAttributes.asMap.asScala.map((k, v) => s"${k.getKey}=$v").mkString("\n")

  "OpenTelemetryTracing" should {

    "export a run's content spans under the run's chat and execute_tool spans, with their content when capturing" in {
      val spans = exported(capture = true)
      spans should have size 2
      val completion = spans.find(_.getName.startsWith("chat")).get
      val tool       = spans.find(_.getName.startsWith("execute_tool")).get
      completion.getParentSpanId shouldBe chat.spanId
      completion.getTraceId shouldBe run.traceId
      tool.getParentSpanId shouldBe toolRun.spanId
      Option(completion.getAttributes.get(AttributeKey.stringKey("gen_ai.input.messages"))).get should include(
        "secret query"
      )
      allAttributes(completion) should include("secret answer")
      allAttributes(tool) should include("secret argument")
      allAttributes(tool) should include("secret result")
    }

    "report the usage a placed completion carries, and none when an agent's model step left it off" in {
      val exporter = new Collecting
      val tracing  = OpenTelemetryTracing.exportingTo("run-content-spec", exporter, captureContent = true)
      val agents = contentEvents.head match
        case c: TraceEvent.CompletionReceived => c
        case other                            => fail(s"unexpected $other")
      val scoped = agents
        .withUsage(org.llm4s.llmconnect.model.TokenUsage(10, 5, 15))
        .withSpan(
          TraceSpan(toolRun.spanFor("own-call"), Some(toolRun), t0)
        )
      try
        tracing.traceEvent(agents)
        tracing.traceEvent(scoped)
      finally tracing.close()
      val byParent = exporter.spans.asScala.toVector.map(s => s.getParentSpanId -> s).toMap
      byParent(chat.spanId).getAttributes.get(AttributeKey.longKey("gen_ai.usage.input_tokens")) shouldBe null
      byParent(toolRun.spanId).getAttributes.get(AttributeKey.longKey("gen_ai.usage.input_tokens")) shouldBe 10L
    }

    "record no content without captureContent, the placement unchanged" in {
      val spans = exported(capture = false)
      spans should have size 2
      spans.map(_.getParentSpanId) should contain theSameElementsAs Seq(chat.spanId, toolRun.spanId)
      spans.map(allAttributes).foreach(attributes => (attributes should not).include("secret"))
    }

    "write a run's content into the run's own trace file, not the unplaced one (the file mode)" in {
      val dir = Files.createTempDirectory("llm4s-run-content")
      try {
        val traces = dir.resolve("traces")
        val tracing = OpenTelemetryTracing
          .toFiles(FileTracingConfig(traces).withServiceName("run-content").withCaptureContent(true))
          .fold(e => fail(e.message), identity)
        try contentEvents.foreach(tracing.traceEvent)
        finally tracing.close()
        val written = Files.list(traces).iterator().asScala.map(_.getFileName.toString).toSet
        written shouldBe Set(s"${run.traceId}.jsonl")
        val text = new String(Files.readAllBytes(traces.resolve(s"${run.traceId}.jsonl")), "UTF-8")
        text should include("secret argument")
        text should include("secret answer")
      } finally Files.walk(dir).iterator().asScala.toList.reverse.foreach(p => Files.deleteIfExists(p))
    }

    "say whether it captures content, which an agent asks before tracing its tools' content" in {
      OpenTelemetryTracing.exportingTo("x", new Collecting, captureContent = true).capturesContent shouldBe true
      OpenTelemetryTracing.exportingTo("x", new Collecting).capturesContent shouldBe false
    }
  }
