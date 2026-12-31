package org.llm4s.trace

import ch.qos.logback.classic.{ Level, Logger as LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.`export`.SpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import org.llm4s.error.ConfigurationError
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.llmconnect.config.{ OpenTelemetryConfig, TracingSettings }
import org.llm4s.llmconnect.model.{ TokenUsage, ToolCallId, UsageSummary, UserMessage }
import org.llm4s.trace.spi.TracingBackends
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.slf4j.LoggerFactory

import scala.jdk.CollectionConverters.*

/**
 * Proves this module registers itself for `TracingMode.Named("opentelemetry")` through
 * its services entry - the replacement for the `Class.forName` reflection core
 * used to load it (#1133). No collector is needed: the OTLP exporter connects
 * lazily, the backend cases export no span, and the span-mapping cases export to
 * an exporter that discards them.
 */
class OpenTelemetryTracingBackendSpec extends AnyWordSpec with Matchers with EitherValues:

  private val settings = TracingSettings(
    mode = TracingMode.fromString("opentelemetry"),
    extras = Map("serviceName" -> "backend-spec", "endpoint" -> "http://localhost:4317")
  )

  "llm4s-observability-otel" should {

    "be discovered for the opentelemetry mode through its services entry" in {
      val backends = TracingBackends.discover(getClass.getClassLoader)

      backends.find(TracingMode.Named("opentelemetry")).value.map(_.getClass) shouldBe Some(
        classOf[OpenTelemetryTracingBackend]
      )
      backends.failures shouldBe empty
      new OpenTelemetryTracingBackend().mode shouldBe OpenTelemetryConfig.Mode
    }

    "declare the otel alias itself, which core no longer knows" in {
      new OpenTelemetryTracingBackend().aliases shouldBe Set("otel")
      TracingMode.fromString("otel") shouldBe TracingMode.Named("otel")
    }

    "be selected by the otel alias too, whatever its case" in {
      val backends = TracingBackends.discover(getClass.getClassLoader)

      Seq("otel", "OTEL").foreach { name =>
        backends.find(TracingMode.fromString(name)).value.map(_.getClass) shouldBe Some(
          classOf[OpenTelemetryTracingBackend]
        )
      }
    }

    "be what Tracing.fromSettings builds for opentelemetry and for otel" in {
      Seq(settings, settings.withMode(TracingMode.fromString("otel"))).foreach { selected =>
        val checked = Tracing.fromSettings(selected).value
        checked shouldBe an[OpenTelemetryTracing]
        checked.close()
      }
    }

    "be registrable explicitly, for a shaded jar whose services files did not survive" in {
      val tracing = Tracing.fromSettings(settings, TracingBackends.of(new OpenTelemetryTracingBackend)).value
      tracing shouldBe an[OpenTelemetryTracing]
      tracing.close()
    }
  }

  "OpenTelemetryTracingBackend.create" should {

    def create(protocol: String) =
      new OpenTelemetryTracingBackend().create(settings.withExtras(settings.extras + ("protocol" -> protocol)))

    "refuse an unknown protocol, naming the setting and the accepted values (#4573)" in {
      Seq("http/json", "http", "grpcs").foreach { unknown =>
        val error = create(unknown).left.value
        error shouldBe a[ConfigurationError]
        error.message shouldBe
          s"llm4s.tracing.opentelemetry.protocol is '$unknown': it must be 'grpc' or 'http/protobuf'"
      }
    }

    "accept both protocols" in {
      Seq("grpc", "HTTP/PROTOBUF").foreach(known => create(known).value.close())
    }
  }

  "OpenTelemetryTracing" should {

    "build the exporter its protocol names, with the endpoint and headers (#4573)" in {
      val headers = Map("Authorization" -> "Bearer t", "X-Team" -> "search")

      val grpc = OpenTelemetryTracing.otlpExporter("grpc", "http://collector:4317", headers)
      grpc shouldBe an[OtlpGrpcSpanExporter]
      val http = OpenTelemetryTracing.otlpExporter("http/protobuf", "http://collector:4318/v1/traces", headers)
      http shouldBe an[OtlpHttpSpanExporter]

      // an exporter prints its endpoint and header names, with the header values hidden
      grpc.toString should include("http://collector:4317")
      http.toString should include("http://collector:4318/v1/traces")
      Seq(grpc, http).foreach { exporter =>
        exporter.toString should include("Authorization=")
        exporter.toString should include("X-Team=")
        exporter.shutdown()
      }
    }

    "warn once at startup when http/protobuf is given an endpoint with no path (#4573)" in {
      Seq("http://user:s3cret@collector:4318", "http://user:s3cret@collector:4318/").foreach { endpoint =>
        val warnings = warningsStarting("http/protobuf", endpoint)
        warnings should have size 1
        warnings.head should include("llm4s.tracing.opentelemetry.endpoint")
        (warnings.head should not).include("s3cret")
      }
    }

    "not warn about an endpoint with a path, or over grpc, which takes none" in {
      warningsStarting("http/protobuf", "http://collector:4318/v1/traces") shouldBe empty
      warningsStarting("grpc", "http://collector:4317") shouldBe empty
    }

    "not start with an unknown protocol set in code, and say so on each event (#4573)" in {
      val tracing = OpenTelemetryTracing.from(OpenTelemetryConfig(protocol = "http/json"))
      tracing.initializationFailure.map(_.getMessage).getOrElse(fail("it started")) should include("http/json")
      tracing.traceEvent(TraceEvent.CustomEvent("x", ujson.Obj())).isLeft shouldBe true
      tracing.close()
    }

    "map an ended agent run to an invoke_agent span" in {
      val tracing = inMemory()
      val usage   = UsageSummary().add(ModelName("m"), TokenUsage(10, 5, 15), None)
      val event = TraceEvent.AgentRunEnded(
        "thread-1",
        "run-1",
        "assistant",
        TraceEvent.RunStatus.Completed,
        Seq(UserMessage("hi")),
        usage
      )

      tracing.getSpanKind(event) shouldBe io.opentelemetry.api.trace.SpanKind.INTERNAL
      val (name, attributes) = tracing.mapEventToAttributes(event)
      name shouldBe "invoke_agent assistant"
      attributes.get(key("gen_ai.operation.name")) shouldBe "invoke_agent"
      attributes.get(key("gen_ai.agent.name")) shouldBe "assistant"
      attributes.get(key("gen_ai.conversation.id")) shouldBe "thread-1"
      attributes.get(key("llm4s.parent.run_id")) shouldBe null
      attributes.get(key("llm4s.parent.thread_id")) shouldBe null
      attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("thread_id")) shouldBe "thread-1"
      attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("run_id")) shouldBe "run-1"
      attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("agent")) shouldBe "assistant"
      attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("status")) shouldBe "completed"
      attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("message_count")) shouldBe 1L
      attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.input_tokens")) shouldBe 10L
      attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("gen_ai.usage.output_tokens")) shouldBe 5L

      tracing.traceEvent(event) shouldBe Right(())
      tracing.close()
    }

    "carry a child run's parent ids on its invoke_agent span" in {
      val tracing = inMemory()
      val event = TraceEvent.AgentRunEnded(
        "parent/~task/researcher/abc",
        "child-run",
        "researcher",
        TraceEvent.RunStatus.Completed,
        Seq.empty,
        UsageSummary(),
        parentThreadId = Some("parent"),
        parentRunId = Some("parent-run")
      )
      val (name, attributes) = tracing.mapEventToAttributes(event)
      name shouldBe "invoke_agent researcher"
      attributes.get(key("gen_ai.conversation.id")) shouldBe "parent/~task/researcher/abc"
      attributes.get(key("llm4s.parent.thread_id")) shouldBe "parent"
      attributes.get(key("llm4s.parent.run_id")) shouldBe "parent-run"
      tracing.close()
    }

    "map a tool execution to an execute_tool span" in {
      val tracing = inMemory()
      val (name, attributes) = tracing.mapEventToAttributes(
        TraceEvent.ToolExecuted(
          "search",
          ToolCallId("{}").asString,
          "[]",
          scala.concurrent.duration.Duration(3, "ms"),
          success = true
        )
      )
      name shouldBe "execute_tool search"
      attributes.get(key("gen_ai.operation.name")) shouldBe "execute_tool"
      attributes.get(key("gen_ai.tool.name")) shouldBe "search"
      tracing.close()
    }

    "map an agent's tool_executed event to an execute_tool span" in {
      val tracing = inMemory()
      val data = ujson.Obj(
        "threadId" -> "thread-1",
        "runId"    -> "run-1",
        "name"     -> "agent.tool_executed",
        "version"  -> 1,
        "payload"  -> ujson.Obj("agent" -> "assistant", "toolCallId" -> "call-1", "tool" -> "task")
      )
      val (name, attributes) = tracing.mapEventToAttributes(TraceEvent.CustomEvent("agent.tool_executed", data))
      name shouldBe "execute_tool task"
      attributes.get(key("gen_ai.operation.name")) shouldBe "execute_tool"
      attributes.get(key("gen_ai.tool.name")) shouldBe "task"
      attributes.get(key("gen_ai.tool.call.id")) shouldBe "call-1"
      attributes.get(key("gen_ai.agent.name")) shouldBe "assistant"
      attributes.get(key("gen_ai.conversation.id")) shouldBe "thread-1"
      tracing.close()
    }
  }

  /** What a tracing with `protocol` and `endpoint` logs at WARN or above while it starts. */
  private def warningsStarting(protocol: String, endpoint: String): List[String] =
    val logger   = LoggerFactory.getLogger(classOf[OpenTelemetryTracing]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    OpenTelemetryTracing.from(OpenTelemetryConfig(endpoint = endpoint, protocol = protocol)).close()
    logger.detachAppender(appender)
    appender.list.asScala.toList.filter(_.getLevel.isGreaterOrEqual(Level.WARN)).map(_.getFormattedMessage)

  private def key(name: String) = io.opentelemetry.api.common.AttributeKey.stringKey(name)

  // The span mapping needs no collector: a tracing exporting over gRPC to a port with nothing listening waited
  // out the exporter's retry backoff on close, seconds per case (#3216).
  private def inMemory(): OpenTelemetryTracing = OpenTelemetryTracing.exportingTo("backend-spec", Discarding)

  private object Discarding extends SpanExporter:
    def `export`(batch: java.util.Collection[SpanData]): CompletableResultCode = CompletableResultCode.ofSuccess()
    def flush(): CompletableResultCode                                         = CompletableResultCode.ofSuccess()
    def shutdown(): CompletableResultCode                                      = CompletableResultCode.ofSuccess()
