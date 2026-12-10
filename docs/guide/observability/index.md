---
layout: page
title: Monitoring
description: "Monitor LLM4S applications in production: logging, tracing with Langfuse or OpenTelemetry, metrics, token usage and cost, and provider reliability."
search_title: "Monitor LLM apps in Scala: tracing, metrics and cost"
nav_order: 7
parent: Production
grand_parent: User Guide
has_children: true
redirect_from:
  - /guide/patterns/production-monitoring
  - /guide/patterns/production-monitoring.html
---

# Monitoring LLM4S Applications
{: .no_toc }

Observability and monitoring for LLM4S applications in production, covering latency, provider reliability, token usage, and cost visibility.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

Monitoring LLM applications differs from traditional service monitoring. Key concerns include:

- **Latency variability** - LLM calls range from milliseconds to minutes depending on model and prompt size
- **Provider reliability** - External API dependencies with rate limits and outages
- **Token usage & cost** - Direct correlation between usage and spend
- **Trace debugging** - Understanding multi-turn conversations and tool executions
- **Quality signals** - Beyond uptime: response relevance, hallucinations, guardrail triggers

In production you need two views: traces, to see what one request or agent run did, and metrics, to see whether all
of them are healthy and what they cost. LLM4S ships both as modules you add, configured rather than hand-written, and
production monitoring typically combines them with your existing logging and alerting stack.

### What ships

| Need | Component | Module |
|---|---|---|
| Traces of LLM calls and agent runs in an LLM tool | Langfuse tracing backend (`TRACING_MODE=langfuse`) | `llm4s-observability` |
| Traces in your existing APM | OpenTelemetry tracing backend (`TRACING_MODE=opentelemetry`), GenAI semantic conventions | `llm4s-observability-otel` |
| Request, token, cost, error and latency metrics | `PrometheusMetrics` and its `/metrics` endpoint | `llm4s-observability-prometheus` |
| The same metrics in an existing Micrometer registry | `MicrometerMetrics` | `llm4s-observability-micrometer` |
| Runs, claims, commits and run queue metrics of the agent runtime | `MeteredCheckpointer`, and an `AgentWorker` given the collector | `llm4s-agent` |
| Spend and token totals in process, with no infrastructure | `CostTracker` | `llm4s-observability` |
| Inspecting traces in tests or in process | the trace collector (`collector` mode) | `llm4s-observability` |

All tracing backends implement the `Tracing` contract in core and can be combined with `TracingComposer.combine`;
all metrics backends implement `MetricsCollector` and can be combined with `MetricsCollector.compose`.

To trace an agent, read the tracer from configuration and give it to the builder: `Llm4sConfig.tracing()` reads
`llm4s.tracing.mode` (bound to `TRACING_MODE`), `Tracing.fromSettings` builds the selected backend, and an agent built
`withTracing` records each run's model calls, tool calls and token usage and ends each run with one
`TraceEvent.AgentRunEnded`. [Agent tracing and metrics](agents#turning-it-on) has the code. `Tracing.fromSettings`
returns an error when the backend is missing or cannot start; if tracing must never stop the application, log the
error and fall back: `Tracing.fromSettings(settings).getOrElse(new NoOpTracing())`.

---

## Logging in Production

LLM4S logs through the SLF4J API and does not bring a logging backend: add one to your application, such as `libraryDependencies += "ch.qos.logback" % "logback-classic" % "1.5.34"`. Without one, SLF4J logs nothing and prints a single warning. Configure the backend for structured JSON output in production environments.

### Logback Configuration

```xml
<!-- logback.xml -->
<configuration>
  <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
    <encoder class="net.logstash.logback.encoder.LogstashEncoder"/>
  </appender>

  <!-- LLM4S logs at INFO for operational visibility -->
  <logger name="org.llm4s" level="INFO"/>
  
  <!-- Reduce noise from HTTP clients -->
  <logger name="sttp.client3" level="WARN"/>
  
  <root level="WARN">
    <appender-ref ref="JSON"/>
  </root>
</configuration>
```

### What Gets Logged

At `INFO` level, LLM4S logs:

- Client initialization and shutdown
- Tracing backend connection status
- Configuration validation results

At `DEBUG` level (not recommended for production):

- Request/response payloads
- Token counts per request
- Tracing event details

### Capturing Provider Requests and Responses

To see the exact request body a client sent and the exact body that came back, opt in to
[Provider Exchange Logging](provider-exchange-logging): each completed call is handed to a sink, and a
ready-made sink appends JSON Lines to a file. It is off by default, and what it writes contains your
prompts and the model's answers, so read its privacy notes before enabling it.

---

## Tracing for Observability

LLM4S supports six tracing backends:

| Mode | Use Case | Configuration | Module |
|------|----------|---------------|--------|
| `langfuse` | Production LLM observability | `TRACING_MODE=langfuse` | `llm4s-observability` |
| `opentelemetry` | Integration with existing APM | `TRACING_MODE=opentelemetry` | `llm4s-observability-otel` |
| `file` | Each trace in a local OTLP JSON Lines file, no service needed ([Trace files](../../getting-started/configuration#trace-files-no-tracing-service)) | `TRACING_MODE=file` | `llm4s-observability-otel` |
| `console` (default) | Local development/debugging; metadata only unless `llm4s.tracing.console.captureContent = true` | `TRACING_MODE=console` | `llm4s-core` |
| `noop` | Disabled | `TRACING_MODE=noop` | `llm4s-core` |
| `collector` | In-process queryable store | Programmatic (see below) | `llm4s-observability` |

What each mode records, and which settings keep personal data out of traces, is in
[Data protection](../data-protection#logging-and-tracing-defaults).

All backends implement the `Tracing` trait and can be composed with `TracingComposer.combine()`.
`llm4s-core` holds the contract - `Tracing`, `TraceEvent`, `TracingComposer`, `TracingMode`, the
`TracingBackend` SPI - and builds only `console` and `noop` itself. Every other mode is a
`TracingMode.Named` (`TracingMode.Named("langfuse")`, `TracingMode.Named("opentelemetry")`) served
by a backend its module registers, so adding the dependency is all it takes:

```scala
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-observability"      % llm4sVersion, // Langfuse, trace collector/store, CostTracker
  "org.llm4s" %% "llm4s-observability-otel" % llm4sVersion  // OpenTelemetry
)
```


### Configuration

Core reads only `llm4s.tracing.mode`, and hands the selected mode's block to its backend as
`TracingSettings.extras`. Each block, with its variable bindings, ships in the `reference.conf`
of the module that reads it - `langfuse` in `llm4s-observability`, `opentelemetry` in
`llm4s-observability-otel` - so the keys and variables below apply once the
module is on the classpath:

```hocon
llm4s {
  tracing {
    mode = ${?TRACING_MODE}
    
    langfuse {
      url       = ${?LANGFUSE_URL}
      publicKey = ${?LANGFUSE_PUBLIC_KEY}
      secretKey = ${?LANGFUSE_SECRET_KEY}
    }
    
    opentelemetry {
      serviceName    = ${?OTEL_SERVICE_NAME}
      endpoint       = ${?OTEL_EXPORTER_OTLP_ENDPOINT}
      captureContent = false  # ${?OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT}
    }

    file {
      dir            = "llm4s-traces"  # ${?LLM4S_TRACE_DIR}
      serviceName    = ${?OTEL_SERVICE_NAME}
      captureContent = false  # ${?OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT}
    }
  }
}
```

### OpenTelemetry Integration

For teams with existing APM infrastructure (Jaeger, Grafana Tempo, Datadog), the `opentelemetry` mode (or `otel`, an alias the module's backend declares) exports traces via OTLP:

```bash
TRACING_MODE=opentelemetry
OTEL_SERVICE_NAME=my-llm-service
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317
```

This requires the `llm4s-observability-otel` module:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability-otel" % llm4sVersion
```

The module registers itself for `opentelemetry` through a `META-INF/services` entry, so the
dependency is all it takes. Its backend builds an `OpenTelemetryConfig` from the
`llm4s.tracing.opentelemetry` block with `OpenTelemetryConfig.fromExtras`.

#### GenAI semantic conventions

Model calls follow the [OpenTelemetry GenAI semantic conventions](https://opentelemetry.io/docs/specs/semconv/gen-ai/gen-ai-spans/),
version `1.37.0` (`OpenTelemetryTracing.SemconvVersion`, also the tracer's schema URL). The GenAI conventions are
still in Development status, so an attribute name may change when llm4s moves to a later version.

A plain or streamed completion is traced by wrapping the client in `TracingLLMClient`; an `EmbeddingClient` with a
tracer traces its own calls:

```scala
import org.llm4s.trace.TracingLLMClient
import org.llm4s.types.ProviderModelTypes.ProviderId

val traced     = TracingLLMClient(client, tracing, providerConfig) // request model and server.address from the config
val embeddings = EmbeddingClient.from(embeddingConfig.withProviderId(ProviderId("openai"))).map(_.withTracing(tracing))
```

A `RAG` built `withTracing(tracing)` traces every model call it makes the same way, with the call's usage also
recorded as a `TokenUsageRecorded` tagged with its operation: `rag.answer` (the answer), `rag.rerank` (the LLM
reranker), `rag.rewrite` (an `LLMQueryRewriter`) and `rag.condense` (a `QuestionCondenser.llm`). Each `query`, `queryWithAnswer`, their permission and streaming
variants ends with one `RAGOperationCompleted` (`query` or `answer`) carrying the total duration, the stage durations
(`rewrite`, `embedding`, `search`, `rerank`, `answer`), the embedding and answer tokens and the answer's estimated cost.
The same numbers are on every `RAGAnswerResult` as `metrics` (`RAGQueryMetrics`), with or without a tracer, along with
the candidates retrieved and the chunks kept.

| Span | Kind | Attributes |
|------|------|------------|
| `chat <model>` (a completion, plain or streamed) | `CLIENT` | `gen_ai.operation.name` = `chat`, `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.response.id`, `gen_ai.response.finish_reasons`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`, `gen_ai.request.temperature`, `gen_ai.request.top_p`, `gen_ai.request.max_tokens` (when set), `gen_ai.request.presence_penalty`, `gen_ai.request.frequency_penalty`, `server.address`, `llm4s.model_call.tool_calls`, `llm4s.model_call.streamed`, `llm4s.service_tier` (the tier the provider reports serving it at, when it reports one) and, for OpenAI and Azure OpenAI, `openai.response.service_tier`; with `captureContent`, `gen_ai.input.messages` and `gen_ai.output.messages` |
| `embeddings <model>` | `CLIENT` | `gen_ai.operation.name` = `embeddings`, `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.usage.input_tokens`, `operation` (the client's label), `input_count` |
| `chat <model>` / `embeddings <model>` of a failed call | `CLIENT`, status `ERROR` (the error message, redacted) | `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model`, `error.type` (the `LLMError`'s type, e.g. `RateLimitError`) |

An agent run's spans (`invoke_agent <agent>`, its `chat <model>` and `execute_tool <tool>` spans, and the
`graph.*` and `agent.*` events) are listed, attribute by attribute, in
[Agent tracing and metrics](agents#span-names-and-attributes).

Only model, embedding and image generation calls (and their failures) are `CLIENT` spans; every other span, such as cost,
cache, RAG, a plain `Error` or a custom event, is `INTERNAL`.

`gen_ai.provider.name` is the conventions' well-known value where there is one (`gemini` is `gcp.gemini`, `vertexai`
`gcp.vertex_ai`, `bedrock` `aws.bedrock`, `azure` `azure.ai.openai`, `watsonx` `ibm.watsonx.ai`, `mistral`
`mistral_ai`, `xai` `x_ai`), else the llm4s provider id (`openai`, `anthropic`, `ollama`, ...). A client reports its
provider through `LLMClient.providerId`.

**Message content is opt-in.** Prompts and completions often hold personal or confidential data, so by default no span
carries them. Set `llm4s.tracing.opentelemetry.captureContent = true`
(or `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=true`) to record them as `gen_ai.input.messages` /
`gen_ai.output.messages`, in the conventions' JSON form; every piece of text passes through llm4s' secret redaction
first and is cut to 1000 characters. The setting applies to `TracingLLMClient`'s spans and to the
`TraceEvent.AgentInitialized` (its query) and `TraceEvent.ToolExecuted` (`tool.input`, `tool.output`) events. It does
not apply to an agent run's spans, which never carry message content in OpenTelemetry
([Content](agents#content)).

`TokenUsageRecorded` remains an `INTERNAL` span `Token Usage - <operation>`: it records usage, not a call. GenAI
metrics (call duration and token usage) are not spans: [`llm4s-observability-micrometer`](micrometer) records them.

### Adding a Tracing Backend

A backend is a `TracingBackend` - the extension point `llm4s-observability` and
`llm4s-observability-otel` use - so adding one needs no change to llm4s:

```scala
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.config.TracingSettings
import org.llm4s.trace.{ Tracing, TracingMode }
import org.llm4s.trace.spi.TracingBackend
import org.llm4s.types.Result

// A class with a public no-arg constructor - not an object: ServiceLoader instantiates it
final class DatadogTracingBackend extends TracingBackend:
  val mode: TracingMode = TracingMode.Named("datadog")
  def create(settings: TracingSettings): Result[Tracing] =
    settings.extras.get("apiKey") match
      case Some(key) => Right(new DatadogTracing(key, settings.extras.getOrElse("site", "datadoghq.com")))
      case None      => Left(ConfigurationError("llm4s.tracing.datadog.apiKey is not set"))
```

The backend's settings live under `llm4s.tracing.<mode>`, and it reads them from
`settings.extras`: that block for the selected mode, flattened to strings keyed by path within it
(`site`, `tags.team`). Only the selected mode's block is read. Ship the defaults and variable
bindings in the backend module's own `reference.conf`, which HOCON merges with the application's:

```hocon
llm4s.tracing.datadog {
  site   = "datadoghq.com"
  site   = ${?DD_SITE}
  apiKey = ${?DD_API_KEY}
}
```

Declare it in `src/main/resources/META-INF/services/org.llm4s.trace.spi.TracingBackend`:

```
com.example.DatadogTracingBackend
```

`TRACING_MODE=datadog` then selects it. `Tracing.fromSettings(settings)` returns a
`ConfigurationError` when no backend serves the configured mode, and the backend's own error when
`create` fails. A backend that answers to more than one name declares the others as `aliases`
(`override val aliases = Set("dd")`); `Llm4sConfig.tracing` replaces an alias by the backend's mode, so the backend
always reads its own `llm4s.tracing.<mode>` block. Two backends that answer to one name are a `ConfigurationError`
naming both when that name is selected. Where
services files do not survive packaging (some shaded jars), register the backend explicitly:
`Tracing.fromSettings(settings, TracingBackends.of(new DatadogTracingBackend))`.

---

## In-Process Trace Collection

`TraceCollectorTracing` + `InMemoryTraceStore` provide a fully queryable trace store
that runs entirely within the JVM — no external service required. They ship in
`llm4s-observability` (`org.llm4s.trace`, `org.llm4s.trace.store`, `org.llm4s.trace.model`). Recorded spans can be
filtered, paginated, and serialized to JSON.

This is the primary backend for **unit testing** and for **in-process analytics** (latency
breakdowns, cache hit rates, token cost per span kind).

### Quick Start

```scala
import org.llm4s.trace._
import org.llm4s.trace.store._
import org.llm4s.trace.model._

val store  = InMemoryTraceStore()
// apply returns Result[TraceCollectorTracing]; InMemoryTraceStore never fails
val tracer = TraceCollectorTracing(store).getOrElse(sys.error("tracing init failed"))

// give the tracer to the agent: every run it makes is traced
val result = for {
  agent  <- Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
  result <- agent.run("query")
} yield result

// retrieve all spans; an agent's runs are recorded as `graph.*` custom events,
// spans named `custom:graph.run_started`, `custom:graph.task_completed`, ...
val spans = store.getSpans(tracer.traceId)
```

### Querying Traces

`TraceStore.queryTraces` accepts a `TraceQuery` with optional filters and cursor-based
pagination. All filters combine with AND semantics.

```scala
import java.time.Instant

// recent traces
val page = store.queryTraces(
  TraceQuery.withTimeRange(Instant.now.minusSeconds(3600), Instant.now)
)

// by metadata tag (e.g. experiment grouping)
val traceIds = store.searchByMetadata("experiment", "v2")

// combined filter with pagination
val q = TraceQuery(
  startTimeFrom = Some(Instant.now.minusSeconds(3600)),
  metadata      = Map("experiment" -> "v2"),
  limit         = 10
)
val first = store.queryTraces(q)
if (first.hasNext) {
  val second = store.queryTraces(q.copy(cursor = first.nextCursor))
}
```

`TraceCollectorTracing` records failures on individual spans and leaves the trace status at
`SpanStatus.Running`. To find failures, filter the spans for the trace ID you want to inspect.

```scala
val failedSpans = store.getSpans(traceId).filter(_.status.isInstanceOf[SpanStatus.Error])
```

`TraceQuery.withStatus` matches the whole trace status, including the message in `SpanStatus.Error`.
To query by a trace-level failure status, set it with `trace.withStatus(...)` and save the returned trace.

### Span Analytics

Every `Span` carries `startTime`, `endTime`, `kind`, `status`, and typed `attributes`,
making it straightforward to compute aggregates without an external system.

```scala
val allSpans = store.getSpans(tracer.traceId)

// total milliseconds spent in LLM calls
val llmMs = allSpans
  .filter(_.kind == SpanKind.LlmCall)
  .flatMap(s => s.endTime.map(e => e.toEpochMilli - s.startTime.toEpochMilli))
  .sum

// prompt tokens across the run
val promptTokens = allSpans
  .filter(_.kind == SpanKind.LlmCall)
  .flatMap(_.attributes.get("prompt_tokens").flatMap(_.asLong))
  .sum

// semantic cache hit rate
val cacheSpans = allSpans.filter(_.kind == SpanKind.Cache)
val hitRate = if (cacheSpans.isEmpty) 0.0
  else cacheSpans.count(
    _.attributes.get("hit").flatMap(_.asBoolean).contains(true)
  ).toDouble / cacheSpans.size
```

### Deterministic Agent Testing

Wire `TraceCollectorTracing` in ScalaTest specs to assert on recorded spans without
mocking external services or parsing console output.

```scala
import org.llm4s.trace.model.SpanKind
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.BeforeAndAfterEach

class AgentBehaviourSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  val store  = InMemoryTraceStore()
  val tracer = TraceCollectorTracing(store).getOrElse(fail("tracing init failed"))

  override def afterEach(): Unit = store.clear()

  // built once per spec, with a scripted client and the tracer
  def agent = Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
    .getOrElse(fail("agent build failed"))

  /** One span per graph task the agent's `call-tool` node completed: one per tool call. */
  def toolCalls = store.getSpans(tracer.traceId).filter { s =>
    s.name == "custom:graph.task_completed" &&
    s.attributes.get("nodeId").flatMap(_.asString).exists(_.endsWith("/call-tool"))
  }

  "agent" should "call a tool exactly once" in {
    agent.run("what is 6 * 7?") shouldBe a[Right[_, _]]

    toolCalls should have size 1
  }

  "agent" should "record no failed task on a valid query" in {
    agent.run("hello") shouldBe a[Right[_, _]]

    store.getSpans(tracer.traceId).map(_.name) should not contain "custom:graph.task_failed"
  }
}
```

### Composing with External Backends

`TracingComposer.combine()` fans events out to multiple backends simultaneously.
Use this to keep a local in-process snapshot while also forwarding to Langfuse or OpenTelemetry.

```scala
val store     = InMemoryTraceStore()
val collector = TraceCollectorTracing(store).getOrElse(sys.error("tracing init failed"))
// LangfuseConfigLoader reads llm4s.tracing.langfuse whatever TRACING_MODE selects
val langfuse  = LangfuseTracing.from(LangfuseConfigLoader.default().getOrElse(sys.error("bad langfuse config")))

val tracer = TracingComposer.combine(collector, langfuse)
val agent  = Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
agent.flatMap(_.run("query"))

// local span queries still work
val graphSpans = store.getSpans(collector.traceId).filter(_.name.startsWith("custom:graph."))
```

### Span JSON Round-Trip

`TraceModelJson` serialises and deserialises every span type losslessly via `ujson`.
Use this to write spans to disk, ship them to a custom HTTP endpoint, or reload them
for offline analysis.

```scala
import org.llm4s.trace.model.TraceModelJson._

val json   = span.toJson                      // ujson.Value
val parsed = TraceModelJson.parseSpan(json)   // Result[Span]

parsed match {
  case Right(s)    => println(s.name)
  case Left(error) => println(s"Parse error: ${error.formatted}")
}
```

---

## Langfuse Monitoring Workflow

Langfuse provides purpose-built LLM observability. The `langfuse` backend sends each event as OpenTelemetry spans, over OTLP/HTTP with JSON,
to Langfuse's [OpenTelemetry endpoint](https://langfuse.com/integrations/native/opentelemetry),
`<LANGFUSE_URL>/api/public/otel/v1/traces`, with `Authorization: Basic` (the public key and secret key) and
`x-langfuse-ingestion-version: 4`, which Langfuse v4 needs to show the data in real time. Each span is a Langfuse
observation whose `langfuse.*` attributes carry its type, input, output, metadata, level, model and usage; a run's
span also sets the trace's name, session, user, tags, metadata and visibility. Langfuse
[removed its legacy batch ingestion API](https://langfuse.com/docs/compatibility), `/api/public/ingestion`, from
Langfuse Cloud on 2026-11-16, and this backend no longer uses it, so it works with Langfuse Cloud and with a
self-hosted Langfuse v3.22 or later. It needs no OpenTelemetry SDK, and it is not the
[OpenTelemetry backend](#opentelemetry-integration), which exports over gRPC.

> **Checked 2026-11-24: Langfuse Cloud no longer accepts what this backend sends.** `llm4s-observability` posts
> trace, span, generation and event objects to Langfuse's legacy batch ingestion API, `POST /api/public/ingestion`.
> Langfuse [removed it from Langfuse Cloud on 2026-11-16](https://langfuse.com/docs/compatibility), and a
> self-hosted Langfuse v4 in its default `events_only` write mode rejects it too; only a self-hosted v3 server still
> takes it. Langfuse's replacement is its OpenTelemetry endpoint, `/api/public/otel/v1/traces`
> ([OpenTelemetry integration](https://langfuse.com/integrations/native/opentelemetry)), over OTLP/HTTP only (no
> gRPC). Until the `langfuse` mode moves to it, reach Langfuse Cloud through the
> [OpenTelemetry backend](#opentelemetry-integration), which exports OTLP over gRPC: point it at an OpenTelemetry
> Collector whose `otlphttp` exporter sends to Langfuse's endpoint with the `Authorization: Basic` and
> `x-langfuse-ingestion-version: 4` headers.

### What Gets Captured

When configured, LLM4S automatically traces:

| Langfuse object | From | Data included |
|------------|-------------|---------------|
| **Trace** | An agent run (`TraceEvent.AgentRunEnded`) | Set on the run's span: session = the thread, input = the turn's first user message, output = its last assistant message, the run's user, and one span per message of the turn |
| **Generation** | A completion outside an agent run (`TraceEvent.CompletionReceived`) | Model, token usage when the completion reports it, and the completion's content; not the prompt |
| **Generation** | An agent's model call (`agent.model_call_completed`) | Model and token usage; the event's data as metadata. No prompt or completion |
| **Generation** | A `TraceEvent.ErrorOccurred` that carries `usage`: a failed call that billed tokens, such as a content-filtered reply | Level `ERROR`, the error as input, its model and token usage: counted in usage totals, and in cost totals when the event carries its model |
| **Span** | An agent's tool call (`agent.tool_executed`) | The event's data as metadata. No tool input or output |
| **Span** | A `TraceEvent.ToolExecuted` you trace yourself (`traceToolCall`); an agent run sends none | The tool's arguments and result |
| **Span** | Cache hits and misses, image generations, RAG operations | The event's figures as input, output and metadata |
| **Event** | Every other event, your own `CustomEvent`s included | The event's data |

The span attributes are Langfuse's: `langfuse.observation.type` (`span`, `generation` or `event`),
`langfuse.observation.input` and `.output` (JSON text), `langfuse.observation.metadata.<key>`,
`langfuse.observation.level` and `.status_message`, `langfuse.observation.model.name`,
`langfuse.observation.usage_details` (`input`, `output` as billed, thinking included, and `total`), and
`langfuse.environment`, `langfuse.release` and `langfuse.version` from `LANGFUSE_ENV`, `_RELEASE` and `_VERSION`. A
run's span adds `langfuse.trace.name`, `session.id`, `user.id`, `langfuse.trace.tags`, `langfuse.trace.public` and
`langfuse.trace.metadata.<key>`.

An event placed in a trace keeps that trace's ids, so the spans of an agent run and of its subagents form one tree.
A run with no placement is the trace `TraceContext.rootFor(runId)`, whose ids derive from the run id; any other
event with none is a trace of its own. Each `traceEvent` call is one POST. Nothing is retried: a failed export, or
spans Langfuse reports as rejected, is logged with the response body redacted and returned as a `Left`.

`RAGASLangfuseObserver` (`llm4s-rag`) sends an evaluation's trace the same way, and its scores to
`/api/public/scores`, each naming the trace's 32-hex-digit id. Its `log*` methods return a `Result`, and
`logEvaluations` sends a whole batch's results in those two requests
([RAG evaluation](../rag-evaluation#sending-results-to-langfuse)).

### What an agent run sends

An agent built with `Agent.builder(...).withTracing(tracing)` sends each run as one trace: the run is an
`invoke_agent <agent>` span, and each of its durable events is a span under it (`chat <model>`,
`execute_tool <tool>`, `graph.*`, `agent.*`), with a subagent's run nested under the `task` tool call that started
it. **[Agent tracing and metrics](agents)** is the description of that trace: the
[span names and attributes](agents#span-names-and-attributes) in OpenTelemetry and in Langfuse, the
[run's status](agents#the-runs-status) values, how handoffs, suspensions, resumes and recoveries appear, and
[which content is recorded](agents#content). It is kept in one place so that it stays right; in short:

- The events are `graph.*` for the runtime's own (run, task and checkpoint lifecycle) and `agent.*` for the agent's
  durable events: `agent.model_call_completed`, `agent.tool_executed`, `agent.handed_off`,
  `agent.guardrail_blocked` and, for a delegated subagent, `agent.task_ended`. A `TokenUsageRecorded` follows each
  model call that reports usage.
- One `TraceEvent.AgentRunEnded` ends the run, with the root agent and the agent active at the end, a status of
  `completed`, `step_limit_reached`, `token_limit_reached`, `truncated`, `suspended`, `blocked` (the guardrail is
  `blockedBy`), `cancelled`, `timed_out` or `failed`, the run's own usage, and `userId`, the run's
  `RunConfig.principal`.
- The durable events carry none of the messages, tool arguments or tool results. They are not free of data about
  the run: `graph.run_started`, `graph.run_resumed` and `graph.run_recovered` carry its `tenantId` and `principal`,
  and `graph.task_failed` and `graph.run_failed` carry the error's message (a guardrail block's names only the
  guardrail, `Guardrail '<name>' blocked`, never its reason; any other error's is sent as it is).
- Message content reaches tracing only in `AgentRunEnded.messages`. Langfuse records it, as the trace's input and
  output and one span per message; OpenTelemetry records only a message count.
- In Langfuse a trace is private: `langfuse.trace.public` is `false` unless `llm4s.tracing.langfuse.public = true`.

A run that crashes without a terminal event is traced as `ErrorOccurred`, with a WARN, and has no `AgentRunEnded`.
(The kernel's own `TracingSubscriber`, used for graphs that are not agents, names agent events `graph.custom`;
`withTracing` on an agent names them `agent.*`.)

The two backends the agent guide does not cover show `AgentRunEnded` like this:

| Backend | What `AgentRunEnded` shows |
|---------|----------------------------|
| `TraceCollector` | A `SpanKind.AgentCall` span with the same attributes, token totals as `input_tokens`/`output_tokens`, and no cost; like every event of the run it is stored in the run's own trace, with its span id, parent and start |
| Console | A multi-line "Agent Run Ended" block: agent, status, thread, run, message count, token totals |

### Environment Setup

Langfuse is served by `llm4s-observability`:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability" % llm4sVersion
```

```bash
TRACING_MODE=langfuse
LANGFUSE_PUBLIC_KEY=<your-langfuse-public-key>
LANGFUSE_SECRET_KEY=<your-langfuse-secret-key>
LANGFUSE_URL=https://cloud.langfuse.com  # the default; https://us.cloud.langfuse.com, or a self-hosted base URL
```

Both keys are required. With either missing, `Tracing.fromSettings` returns a
`ConfigurationError` naming what is unset - e.g. `llm4s.tracing.langfuse.publicKey
(LANGFUSE_PUBLIC_KEY)`. An application that would rather run untraced than stop says so where it
builds the tracer: `Tracing.fromSettings(settings).getOrElse(new NoOpTracing())`.
Without `llm4s-observability` on the classpath, the error names the artifact to add instead.
`LANGFUSE_URL` is the host: the backend appends `/api/public/otel/v1/traces`. A URL that still ends in the legacy
`/api/public/ingestion` path is read as the host it is on.

**Traces are private.** Every trace is sent with `langfuse.trace.public = false`, so only members of your Langfuse project can
open it. Langfuse serves a *public* trace to anyone holding its URL, without signing in, and an agent run's trace
holds the turn's messages; to share traces by link all the same, set it in `application.conf`:

```hocon
llm4s.tracing.langfuse.public = true
```

Only `true` turns it on. A trace's user is the run's `RunConfig.principal`
(`agent.run(query, RunConfig().withPrincipal(Principal("user-42")))`), which Langfuse's per-user views and costs
group by; a run without a principal sends no `user.id`. Send an id you are content for Langfuse to hold - an opaque
one, not an email address.

To read the Langfuse settings whatever `TRACING_MODE` selects (for example to combine Langfuse with
another tracer), use `LangfuseConfigLoader.default()` from `org.llm4s.config`.

### Tracing API

LLM4S exposes a `Tracing` trait for custom instrumentation:

```scala
import org.llm4s.trace.{Tracing, TraceEvent}
import scala.concurrent.duration.*

// Trace custom events
tracing.traceEvent(TraceEvent.CustomEvent("cache_hit", ujson.Obj("key" -> "query_123")))

// Trace token usage explicitly
tracing.traceTokenUsage(usage, model = "gpt-5.6-terra", operation = "completion")

// Trace a finished agent run (an agent built withTracing does this itself, once per run)
tracing.traceEvent(TraceEvent.AgentRunEnded(threadId, runId, agent, status, messages, usage))

// Trace costs
tracing.traceCost(
  costUsd = 0.0234,
  model = "gpt-5.6-terra",
  operation = "completion",
  tokenCount = 1500,
  costType = "total"
)

// Trace RAG operations
tracing.traceRAGOperation(
  operation = "search",
  duration = 150.millis,
  embeddingTokens = Some(128),
  llmPromptTokens = None,
  llmCompletionTokens = None,
  totalCostUsd = Some(0.0001)
)
```

`traceEvent(event: TraceEvent)` is the only method a tracer implements. Every other one - `traceError`,
`traceCompletion`, `traceTokenUsage`, `traceToolCall(name, input, output, duration, success)`, `traceCost` and the
rest - is `final`: it builds a `TraceEvent` and passes it to `traceEvent`, so a `TracingComposer.filter` or
`transform` sees everything traced through it.

```scala
val recording = new Tracing {
  def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
}
```

A tracer that wraps another also says what it wraps, so that llm4s can tell which backends two tracers share
(an agent's and its client's, to [count each model call once](agents#content)):

```scala
final class Tagged(underlying: Tracing) extends Tracing {
  def traceEvent(event: TraceEvent): Result[Unit] = underlying.traceEvent(event)
  override def parts: Seq[Tracing]                = Seq(underlying)
}
```

A backend that records message content only on request withholds the content of an event whose `agentContent` is
true unless it captures content (`capturesContent`).

`Tracing` is `AutoCloseable`. `close()` does nothing unless a backend holds resources: OpenTelemetry's flushes and
stops its exporter, and a composed tracer closes the ones it wraps. Close the tracer once, when the application stops.

---

## Metrics

Tracing records what happened inside one request. Metrics count what happens across all of them: requests, tokens, cost, errors and latency, per provider and model. They are cheap enough to alert on, and they answer "is a provider failing right now?" faster than a trace search.

The contract is `MetricsCollector` in `llm4s-core` (`@Stable`): `observeRequest`, `addTokens` and `recordCost`, and the generic `increment`, `observe` and `set` through which `ReliableClient` records its retries, circuit-breaker transitions and errors (`ReliabilityMetrics`), `llm4s-image` records image generation (`ImageMetrics`) and other modules record metrics of their own ([below](#agent-runtime-metrics)). Its `provider` argument is a metrics label, not a `ProviderId`: usually a provider's id, but for a `ReliableClient` whatever name you built it with. Every chat client calls the collector it was built with, and collectors are expected not to throw. The default is `MetricsCollector.noop`, so metrics cost nothing until you pass one in. `llm4s-observability-prometheus` provides the implementation, `PrometheusMetrics`, and the HTTP endpoint that serves it, `PrometheusEndpoint`. If your application already has a Micrometer `MeterRegistry` (Spring Boot Actuator, Quarkus), use `llm4s-observability-micrometer` instead: its `MicrometerMetrics` records the same series into that registry, and the Spring Boot starter wires it with no code. See [Micrometer metrics](micrometer).

### Add the module

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability-prometheus" % llm4sVersion
```



### Turn it on from configuration

Metrics are off unless asked for, because turning them on starts an HTTP server. To turn them on:

```hocon
llm4s {
  metrics {
    enabled = true
    prometheus {
      enabled = true
      port    = 9090
    }
  }
}
```

The module's `reference.conf` ships `enabled = false`, `prometheus.enabled = true` and `port = 9090`, so setting only `enabled = true` is enough: the Prometheus backend is used on port `9090`. `MetricsConfigLoader.default()` reads the block and returns `Result[(MetricsCollector, Option[PrometheusEndpoint])]`:

| `llm4s.metrics` | Collector | Endpoint |
|---|---|---|
| `enabled = false` (the default) | `MetricsCollector.noop` | none, no server is started |
| `enabled = true`, `prometheus.enabled = false` | `MetricsCollector.noop` | none |
| `enabled = true` | `PrometheusMetrics` | started on `prometheus.port`; `Left(ConfigurationError)` if the port is taken |

Pass the collector to the client when you build it:

```scala
import org.llm4s.config.{Llm4sConfig, MetricsConfigLoader}
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import org.llm4s.model.ModelRegistryService

val application = for {
  providerConfig  <- Llm4sConfig.defaultProvider()
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  configured <- MetricsConfigLoader.default()
  (metrics, endpoint) = configured
  client <- LLMConnect.getClient(providerConfig, LlmClientOptions(metrics = metrics)).left.map { error =>
    endpoint.foreach(_.stop()) // release the server if client creation fails
    error
  }
} yield (client, endpoint)
```

On success, retain the returned endpoint alongside the client and call `endpoint.foreach(_.stop())` during application shutdown. The collector and endpoint from the loader share the same registry.

`LlmClientOptions(metrics = ...)` is the same thing through the options overload of `LLMConnect.getClient`. The endpoint that `MetricsConfigLoader` starts stays up until you call `PrometheusEndpoint.stop()`, which is safe to call twice.

### Or build the pieces yourself

If you already own a `PrometheusRegistry`, create the collector on it and start the endpoint on the same registry:

```scala
import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.llm4s.metrics.{ PrometheusEndpoint, PrometheusMetrics }

val registry = new PrometheusRegistry()
val metrics  = new PrometheusMetrics(registry)

val endpoint: Option[PrometheusEndpoint] =
  PrometheusEndpoint.start(9090, registry) match { // Result[PrometheusEndpoint]; serves /metrics
    case Right(ep) => Some(ep)
    case Left(error) =>
      // the port could not be bound: report this as a startup failure rather than
      // running with metrics configured but nothing to scrape
      None
  }
// retain the handle: endpoint.foreach(_.stop()) at application shutdown (safe to call twice)
```

### What a call records

- **Every call**, successful or not, records one request with its latency and its outcome. A failure is classified into an error kind (`rate_limit`, `timeout`, `authentication`, `network`, `validation`, `service_error`, `execution_error`, `cancelled` or `unknown`) from the error the client returned.
- **Tokens and cost are recorded only on success**, and only when the completion carries them: tokens when the provider reported usage, cost when the client attached an estimated cost. A call with neither adds nothing to those series.
- **A streamed call is recorded once, when the stream has finished**, with the total latency, not as it goes.
- **Embedding calls are not recorded, and no RAG- or reranking-specific series exists.** The chat calls that RAG and the LLM reranker make through an instrumented client are recorded as ordinary requests - `RAG`'s answer generation and `LLMReranker`'s scoring both go through the client's `complete` - so that traffic does show up in the request series under the provider and model. The Cohere reranker calls Cohere's API directly, not through an LLM client, and is not recorded. Image generation is recorded through `InstrumentedImageGenerationClient`, which wraps an image client.

### The series

| Series | Type | Labels |
|---|---|---|
| `llm4s_requests_total` | counter | `provider`, `model`, `status` (`success` or `error_<kind>`) |
| `llm4s_tokens_total` | counter | `provider`, `model`, `type` (`input` or `output`) |
| `llm4s_cost_usd_total` | counter | `provider`, `model` |
| `llm4s_errors_total` | counter | `provider`, `error_type` |
| `llm4s_request_duration_seconds` | histogram | `provider`, `model`; buckets 0.1, 0.5, 1, 2, 5, 10, 30, 60 and 120 seconds |
| `llm4s_image_generations_total` | counter | `provider`, `model`, `operation` (`generate` or `edit`), `status`; this and the four below are `ImageMetrics`, recorded by `llm4s-image`'s `InstrumentedImageGenerationClient` |
| `llm4s_images_generated_total` | counter | `provider`, `model` |
| `llm4s_image_generation_duration_seconds` | histogram | `provider`, `model`, `operation`; buckets 1, 2, 5, 10, 30, 60, 120 and 300 seconds |
| `llm4s_image_generation_cost_usd_total` | counter | `provider`, `model` |
| `llm4s_image_generation_errors_total` | counter | `provider`, `model`, `operation`, `error_type` |
| `llm4s_retries_total` | counter | `provider`; a `ReliableClient` retry |
| `llm4s_circuit_breaker_transitions_total` | counter | `provider`, `state` (`open`, `closed` or `half-open`) |
| `llm4s_reliability_errors_total` | counter | `provider`, `error_type`; what a `ReliableClient` call ended on |

After one successful call and one rate-limited call to `gpt-5.6-terra`, the chat series on `/metrics` look like this (comment lines left out; the second call took 90 seconds):

```text
llm4s_cost_usd_total{model="gpt-5.6-terra",provider="openai"} 0.0021
llm4s_errors_total{error_type="rate_limit",provider="openai"} 1.0
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="0.1"} 0
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="0.5"} 0
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="1.0"} 0
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="2.0"} 1
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="5.0"} 1
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="10.0"} 1
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="30.0"} 1
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="60.0"} 1
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="120.0"} 2
llm4s_request_duration_seconds_bucket{model="gpt-5.6-terra",provider="openai",le="+Inf"} 2
llm4s_request_duration_seconds_count{model="gpt-5.6-terra",provider="openai"} 2
llm4s_request_duration_seconds_sum{model="gpt-5.6-terra",provider="openai"} 91.5
llm4s_requests_total{model="gpt-5.6-terra",provider="openai",status="error_rate_limit"} 1.0
llm4s_requests_total{model="gpt-5.6-terra",provider="openai",status="success"} 1.0
llm4s_tokens_total{model="gpt-5.6-terra",provider="openai",type="input"} 120.0
llm4s_tokens_total{model="gpt-5.6-terra",provider="openai",type="output"} 30.0
```

### Scrape it and alert on it

Point Prometheus at the endpoint:

```yaml
scrape_configs:
  - job_name: 'llm4s'
    static_configs:
      - targets: ['localhost:9090']
```

Queries to start from (standard PromQL over the series above):

```promql
# Requests per second, by provider
sum by (provider) (rate(llm4s_requests_total[5m]))

# Share of requests that failed
sum(rate(llm4s_requests_total{status!="success"}[5m])) / sum(rate(llm4s_requests_total[5m]))

# 95th percentile latency, by provider
histogram_quantile(0.95, sum by (le, provider) (rate(llm4s_request_duration_seconds_bucket[5m])))

# Rate-limit errors per second
sum(rate(llm4s_errors_total{error_type="rate_limit"}[5m]))

# Estimated spend over the last hour, by model
sum by (model) (increase(llm4s_cost_usd_total[1h]))
```

### Send metrics to more than one place

`MetricsCollector.compose` forwards every `MetricsCollector` method, the generic `increment`, `observe` and `set` included, to each collector it is given, so Prometheus can run next to `CostTracker` (in `llm4s-observability`) or a collector of your own, and a composed collector handed to `InstrumentedImageGenerationClient` records image metrics in every child. A collector that throws does not stop the others:

```scala
import org.llm4s.metrics.MetricsCollector

val both = MetricsCollector.compose(metrics, myCollector)
// LLMConnect.getClient(providerConfig, LlmClientOptions(metrics = both))
```

### Agent runtime metrics

The agent runtime (`llm4s-agent`) reports runs, claims, commits, child tasks and its run queue through the same
collector, as generic `Metric`s (`MetricsCollector.increment`, `observe` and `set`), so `PrometheusMetrics` and
`MicrometerMetrics` export them without depending on `llm4s-agent` ([design 4.59](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.59-stage-5-slice-o2-run-claim-queue-and-child-task-metrics.md)).
Two things record them: a `MeteredCheckpointer` wrapped around the store every runtime and worker of the process
shares, and an `AgentWorker` given the collector.

```scala
import org.llm4s.agent.metrics.MeteredCheckpointer

val metered = MeteredCheckpointer(store.checkpointer, metrics) // every GraphRuntime and the worker use `metered`
// AgentWorker(queue, metered, agents, metrics = metrics)
```

| Metric (Prometheus series) | Type | Labels | Recorded by |
|---|---|---|---|
| `llm4s_agent_runs_started_total` | counter | `graph`, `trigger` (`start`, `resume`, `recover`) | checkpointer |
| `llm4s_agent_runs_ended_total` | counter | `graph`, `status` (`completed`, `step_limit_reached`, `token_limit_reached`, `truncated`, `suspended`, `blocked`, `cancelled`, `timed_out`, `failed`) | checkpointer |
| `llm4s_agent_run_duration_seconds` | histogram | `graph`, `status` | checkpointer |
| `llm4s_agent_claims_total` | counter | `result` (`acquired`, `taken_over`, `busy`, `failed`) | checkpointer |
| `llm4s_agent_claim_renewals_total` | counter | `result` (`renewed`, `lost`, `failed`) | checkpointer |
| `llm4s_agent_commit_duration_seconds` | histogram | `result` (`ok`, `conflict`, `claim_lost`, `failed`) | checkpointer |
| `llm4s_agent_tasks_started_total` | counter | `agent` | checkpointer |
| `llm4s_agent_tasks_ended_total` | counter | `agent`, `status` | checkpointer |
| `llm4s_agent_task_duration_seconds` | histogram | `agent`, `status` | checkpointer |
| `llm4s_agent_queue_depth` | gauge | `agent`, `state` (`waiting`, `leased`) | worker |
| `llm4s_agent_queue_oldest_seconds` | gauge | `agent` | worker |
| `llm4s_agent_queue_wait_seconds` | histogram | `agent` | worker |
| `llm4s_agent_queue_attempts_total` | counter | `agent`, `result` (`recorded`, `exhausted`, `thread_deleted`) | worker |
| `llm4s_agent_queue_plans_total` | counter | `agent`, `plan` (`start`, `recover`, `close`) | worker |
| `llm4s_agent_queue_deferrals_total` | counter | `agent`, `reason` (`busy`, `unrunnable`) | worker |
| `llm4s_agent_queue_lease_expiries_total` | counter | `agent` | worker |
| `llm4s_agent_queue_lease_lapses_total` | counter | `agent` | worker |
| `llm4s_agent_queue_lease_losses_total` | counter | `agent`, `reason` (`refused`, `unrenewed`) | worker |
| `llm4s_agent_queue_closed_total` | counter | `agent`, `outcome`, `reason` | worker |
| `llm4s_agent_sweep_passes_total` | counter | `result` (`done`, `skipped`, `failed`) | worker |
| `llm4s_agent_sweep_threads_examined_total`, `..._tombstones_reclaimed_total`, `..._entries_reclaimed_total` | counter | none | worker |
| `llm4s_agent_worker_drained_total` | counter | `result` (`finished`, `cancelled`, `abandoned`) | worker |
| `llm4s_agent_schedule_firings_total` | counter | `agent`, `outcome` (`submitted`, `skipped_busy`, `skipped_missed`, `abandoned`, `refused`) | scheduler |
| `llm4s_agent_schedule_missed_total`, `..._redrives_total` | counter | `agent` | scheduler |
| `llm4s_agent_schedule_lateness_seconds` | histogram | `agent` | scheduler |
| `llm4s_agent_schedule_ticks_total` | counter | `result` (`done`, `failed`) | scheduler |
| `llm4s_agent_schedule_unreadable_total` | counter | none | scheduler |

Dead letters are `llm4s_agent_queue_closed_total{outcome="failed",reason="attempts_exhausted"}`. The queue gauges are
store-wide: every worker of a fleet reports the same numbers, every `llm4s.agent.worker.metrics.queueDepthEvery`
(15 seconds), so aggregate them with `max`. `graph` and `agent` are ids your code fixes; no thread, run, entry or
tenant id is ever a label, and no metric carries message content. Every backend caps a label at
`MetricsCollector.MaxLabelValues` (256) distinct values and records the rest as `other`.

### Limits

- **Request and error rates are per attempt, not per logical call.** `ReliableClient` takes its own collector (`withMetrics`) and reports its retries, circuit-breaker transitions and the errors its calls end on as `llm4s_retries_total`, `llm4s_circuit_breaker_transitions_total` and `llm4s_reliability_errors_total`; pass it the same collector as the client it wraps. The request series see every attempt as well: `ReliableClient` calls the wrapped client once per attempt, and a metrics-enabled client records each of those calls, so a call that fails twice and then succeeds adds three requests - two `error_*`, one `success` - three latency observations and two retries. `llm4s_errors_total` counts the failed attempts, `llm4s_reliability_errors_total` only the final failure.
- **The latency buckets are fixed** (0.1 to 120 seconds); there is no way to configure them.
- **Counters live in the process.** A restart starts them from zero, which is what `rate()` and `increase()` expect.
- **The endpoint has no authentication and no TLS**: llm4s starts it with only a port and a registry. Keep it off the public network and let your network policy decide who can scrape it.
- **Labels are provider and model.** The number of series grows with the number of distinct models you call, not with traffic.

---

## Health Checks

### Startup Validation

`client.validate()` sends the provider one cheap request, with the client's credentials, and no completion: it uses
no tokens. `Right(())` means the provider accepted that request. A client never returns it without having checked.

| Provider | The request | A wrong key | A model that does not exist |
|---|---|---|---|
| `openai` | `GET /models/<model>` | `AuthenticationError` | `ServiceError` 404 |
| `anthropic` | `GET /v1/models/<model>` | `AuthenticationError` | `ServiceError` 404 |
| `gemini` | `GET /models/<model>` | `AuthenticationError` | `ServiceError` 404 |
| `ollama` | `POST /api/show` | no key | `ServiceError` 404, with the `ollama pull` hint |
| `openai-compatible`, `deepseek`, `mistral`, `xai`, `requesty` | `GET /models` | `AuthenticationError` | not checked |
| `openrouter` | `GET /key` | `AuthenticationError` | not checked |
| `cohere` | `GET /v1/models/<model>` on the native API | `AuthenticationError` | `ServiceError` 404 |
| `perplexity` | `GET /v1/models` | `AuthenticationError` | not checked |
| `azure` | `GET <endpoint>/openai/models` (`/openai/v1/models` on a v1 endpoint) | `AuthenticationError` | not checked: `model` is a deployment, which the listing does not hold |
| `vertexai` | `GET /v1/publishers/google/models/<model>` | `AuthenticationError` | `ServiceError` 404 |
| `watsonx` | the IAM token exchange, afresh on every call | `AuthenticationError` | not checked, nor the project or the watsonx endpoint |
| `jlama` | none: it loads the model, downloading it first if it is not there | no key | `ProcessingError` |
| `bedrock`, `zai` | none | `Left(ValidationUnsupportedError)` | |

A provider in the last row has no cheap authenticated request, so its client returns
`Left(ValidationUnsupportedError)`: nothing was checked, and the client may well work.

- **`bedrock`**: the runtime API the client calls has no request that reads without generating and that the
  permission a completion needs (`bedrock:InvokeModel`) authorises. `GetFoundationModel` is a control-plane request:
  another SDK, another endpoint and another permission, so a client that works could fail it.
- **`zai`**: Z.ai's API reference documents no model listing and no other request that neither generates nor bills.

So does a client that does not implement the check, such as a test double. An endpoint that does not answer is a
`NetworkError` or `TimeoutError` (the request waits ten seconds at most; `jlama`'s load takes as long as it takes).
Wrappers (`ReliableClient`, `CachingLLMClient`, a traced client) return what the client they wrap returns.

Use it at startup to fail fast on misconfiguration, treating "cannot check" as its own case:

```scala
import org.llm4s.error.ValidationUnsupportedError

val clientResult = for {
  config   <- Llm4sConfig.defaultProvider()
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client   <- LLMConnect.getClient(config)
  _ <- client.validate() match {
    case Left(_: ValidationUnsupportedError) => Right(()) // this provider has no validation request
    case checked                             => checked
  }
} yield client

clientResult match {
  case Left(error) =>
    logger.error(s"LLM client validation failed: ${error.formatted}")
    System.exit(1)
  case Right(client) =>
    logger.info("LLM client ready")
}
```

To check a provider in the last row, or that a model answers, send a small completion once at startup, or run
[`llm4s-doctor` with `--live`](../../getting-started/installation#checking-your-setup-the-doctor), which does that
and says what to change.

### Readiness Probes

For Kubernetes deployments, include LLM connectivity in readiness checks. `validate()` is a network call, so cache
its result for a few seconds rather than calling the provider on every probe:

```scala
// Integrate with your framework's health check mechanism
def isLLMReady(): Boolean =
  client.validate() match {
    case Right(())                           => true
    case Left(_: ValidationUnsupportedError) => true // nothing to check with: do not fail the pod for it
    case Left(_)                             => false
  }
```

### Liveness vs Readiness

- **Liveness**: Application process is healthy (standard JVM checks)
- **Readiness**: Can serve LLM requests (the last scheduled provider check succeeded)

Keep provider failures out of liveness: that prevents pod restarts during temporary provider outages.

---

## Provider Reliability Signals

### Failures to Monitor

| Signal | Meaning | Action |
|--------|---------|--------|
| `429 Too Many Requests` | Rate limited | Back off, check quotas |
| `503 Service Unavailable` | Provider outage | Failover or queue |
| Connection timeout | Network issue | Retry with backoff |
| Response timeout | Slow generation | Increase timeout or reduce prompt |

### Logging Provider Failures

```scala
import org.llm4s.error._

def logProviderFailure(error: LLMError): Unit = error match {
  case rle: RateLimitError =>
    logger.warn(s"Rate limited: ${rle.message}, retry after: ${rle.retryAfter.fold("unknown")(_.toString)}")
    
  case ServiceError(message, httpStatus, provider, requestId, retryAfter) =>
    logger.error(s"Provider API error [$httpStatus]: $message")
    
  case NetworkError(message, cause, endpoint) =>
    logger.error(
      s"Network failure from $endpoint: $message" +
        cause.map(c => s" - ${c.getMessage}").getOrElse("")
    )
    
  case timeout: TimeoutError =>
    logger.warn(s"Request timeout: ${timeout.message}")
    
  case other =>
    logger.error(s"LLM error: $other")
}
```

### Alerting Thresholds

Recommended alert conditions for LLM services:

| Metric | Warning | Critical |
|--------|---------|----------|
| Error rate | > 1% | > 5% |
| P95 latency | > 10s | > 30s |
| Rate limit events | > 10/min | > 50/min |
| Daily token spend | > 80% budget | > 95% budget |

---

## Token & Cost Monitoring

### Token Usage Tracking

LLM4S traces token usage through the tracing infrastructure. With Langfuse, usage appears automatically in the dashboard.

For programmatic access:

```scala
completion.usage match {
  case Some(usage) =>
    logger.info(
      s"Tokens - prompt: ${usage.promptTokens}, " +
      s"completion: ${usage.completionTokens}, " +
      s"total: ${usage.totalTokens}"
    )
    
    // Trace for aggregation
    tracing.traceTokenUsage(usage, model, "completion")
    
  case None =>
    logger.warn("Token usage not available from provider")
}
```

### Cost Estimation

Pricing varies by provider and changes over time. For cost tracking:

- **Langfuse** automatically calculates costs when model pricing is configured in its dashboard
- **Provider billing APIs** offer authoritative usage and spend data
- **Manual tracking** can use `tracing.traceCost()` with your own pricing logic

```scala
// Track cost through tracing (pricing logic is your responsibility)
tracing.traceCost(
  costUsd = estimatedCost,
  model = "gpt-5.6-terra",
  operation = "completion",
  tokenCount = usage.totalTokens,
  costType = "total"
)
```

### Spend in process, per thread and across the fleet

- **Per process:** `CostTracker.create()` (`llm4s-observability`) is a `MetricsCollector`; pass it, or compose it with
  Prometheus, to `LLMConnect.getClient`, then read `totalCost`, `byModel` or `summary`.
- **Per conversation:** `AgentResult.usage` carries the token usage and cost accumulated over the thread, and
  `runUsage` what this run added; a traced agent sends each model call's usage to its tracing backend as
  `TokenUsageRecorded`. See [Usage and cost](agents#usage-and-cost).
- **Fleet-wide:** the Prometheus series include estimated spend by model (`llm4s_cost_usd_total`).
- **Reducing it:** [Cost controls](../cost-controls) and [Caching](../caching).

### Budget Awareness

Use context budget methods to prevent runaway costs:

```scala
import org.llm4s.agent.{Agent, ContextWindowConfig}
import org.llm4s.agent.graph.middleware.ContextWindowMiddleware
import org.llm4s.types.HeadroomPercent

// Get available tokens considering model limits and safety margin
val budget = client.contextBudget(HeadroomPercent.Standard)
val config = ContextWindowConfig(maxTokens = Some(budget))

// ContextWindowMiddleware counts tokens with cl100k_base by default
// or accepts a custom tokenCounter function for more accurate estimation
val agent = Agent.builder("assistant", client)
  .withMiddleware(new ContextWindowMiddleware(config))
  .build()
```

---

## Production Checklist

Before deploying, verify monitoring coverage:

### Tracing

- [ ] `TRACING_MODE` set to `langfuse` or `opentelemetry`
- [ ] Tracing credentials configured and tested
- [ ] Traces visible in dashboard (test with sample request)

### Metrics

- [ ] `llm4s.metrics.enabled = true`, and Prometheus scrapes the `/metrics` endpoint
- [ ] The endpoint is reachable only from your monitoring network
- [ ] Error-ratio and latency alerts use `llm4s_requests_total` and `llm4s_request_duration_seconds`

### Logging

- [ ] Structured JSON logging enabled
- [ ] Log levels appropriate (`INFO` for `org.llm4s`)
- [ ] Logs shipping to aggregation system

### Alerting

- [ ] Error rate alerts configured
- [ ] Latency (P95/P99) alerts configured
- [ ] Rate limit event alerts configured
- [ ] Cost/budget alerts configured

### Health

- [ ] Client built at startup, failing fast on a `Left`
- [ ] Readiness reflects a scheduled provider check, not a call per probe
- [ ] Graceful degradation for provider outages

---

## Known Limitations

Current monitoring limitations in LLM4S:

- **Prometheus metrics cover LLM and image-generation calls, not traces** (see [Metrics](#metrics)) - `PrometheusMetrics` (`llm4s-observability-prometheus`) records requests, tokens, cost, errors and latency through `MetricsCollector`; for span-level data, read `InMemoryTraceStore` and push to your Prometheus client, or implement a custom `TraceStore` that writes directly to a metrics registry
- **Cost is aggregated per process, not per trace** - `CostTracker` totals spend by model in process and Langfuse in its dashboard; for a per-trace total, sum `cost_usd` attributes from `SpanKind.Rag` and `SpanKind.LlmCall` spans in `InMemoryTraceStore`
- **No real-time streaming metrics** - Streaming completions are traced on completion, not in-flight
- **Guardrail metrics require custom tracing** - Add `traceEvent` calls in guardrail implementations; the resulting spans are then queryable via `InMemoryTraceStore`

---

## Related Documentation

- [Agent tracing and metrics](agents) - The trace each agent run sends, the agent runtime and run queue metrics, usage, cost and what to alert on
- [Provider Exchange Logging](provider-exchange-logging) - Capture raw provider requests and responses for debugging
- [In-Process Tracing Use Cases](enhanced-tracing-use-cases) - Full catalogue of `TraceCollectorTracing` + `InMemoryTraceStore` scenarios
- [Configuration Guide](../../getting-started/configuration) - Complete configuration reference
- [Roadmap](../../reference/roadmap) - Project roadmap
