---
layout: page
title: Tracing Backends
description: "Trace LLM4S calls and agent runs with Langfuse, OpenTelemetry, trace files or the console: configuration, GenAI conventions and your own backend."
search_title: "LLM tracing in Scala: Langfuse and OpenTelemetry"
nav_order: 1
parent: Monitoring
grand_parent: Production
type: guide
module: llm4s-observability-otel
---

# Tracing Backends
{: .no_toc }

Send traces of LLM calls and agent runs to Langfuse, an OpenTelemetry collector, local files or the console.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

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
| `collector` | In-process queryable store | Programmatic ([In-Process Trace Collection](trace-collection)) | `llm4s-observability` |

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

#### Tracing a RAG query

With a tracer, each RAG query is one trace ([#4416](https://github.com/llm4s/llm4s/issues/4416)), with a span for each
stage that ran and each model and embedding call under the stage that made it:

```
rag.answer                    the RAGOperationCompleted: the whole query
├── rag.condense              a QuestionCondenser.llm's call, for a follow-up question
├── rag.rewrite               the query transformers' calls
├── rag.embedding             embeddings <model>, and its cost
├── rag.search                vector and keyword search and their fusion
├── rag.rerank                the LLM reranker's call
└── rag.generate              chat <model>: the answer, plain or streamed
```

- **Where it sits.** Run inside a `TraceScope` (an agent's tool call is one), the query is a child of the scope's span,
  in the caller's trace, with its sampling flag. Otherwise it is the root of a new trace.
- **Which paths.** `query`, `queryWithAnswer` and `queryWithAnswerStreaming`, the three `queryWithPermissions*` methods,
  and `queryWithGraphRAGMode`'s hybrid mode (`graph`, its stages the vector half's). The permission search embeds as it
  searches, so its `rag.embedding` is a child of `rag.search`.
- **A failure.** A failed stage's span has `status` `error` and the error's type, and a failed model call's error is
  placed under its stage. A query that fails is closed by an `ErrorOccurred` in place of its `RAGOperationCompleted`.
- **Usage, once.** The tokens stay on the calls that bill them; the stage spans carry their duration and status only.
- **Content.** The answer's completion is now placed in a trace, so Langfuse records its messages only with
  `captureContent`, as it does for an agent run's model calls. OpenTelemetry records message content only with
  `captureContent` in any case.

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
import org.llm4s.types.ProviderModelTypes.ModelName
import scala.concurrent.duration.*

// Trace custom events
tracing.traceEvent(TraceEvent.CustomEvent("cache_hit", ujson.Obj("key" -> "query_123")))

// Trace token usage explicitly
tracing.traceTokenUsage(usage, model = ModelName("gpt-5.6-terra"), operation = "completion")

// Trace a finished agent run (an agent built withTracing does this itself, once per run)
tracing.traceEvent(TraceEvent.AgentRunEnded(threadId, runId, agent, status, messages, runUsage))

// Trace costs
tracing.traceCost(
  costUsd = 0.0234,
  model = ModelName("gpt-5.6-terra"),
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
