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
type: guide
module: [llm4s-observability, llm4s-observability-otel, llm4s-observability-prometheus]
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

## Tracing

`TRACING_MODE` selects a tracing backend: `langfuse`, `opentelemetry`, `file`, `console` (the default) or `noop`;
a backend other than `console` and `noop` comes with its module. Configuring each backend, the GenAI semantic
conventions, writing a backend of your own and the Langfuse workflow are on [Tracing Backends](tracing). The
`collector` backend keeps traces in the JVM, to query in tests and in process: [In-Process Trace
Collection](trace-collection).

Moved: <a id="tracing-for-observability"></a>[Tracing for Observability](tracing#tracing-for-observability), <a id="configuration"></a>[Configuration](tracing#configuration), <a id="opentelemetry-integration"></a>[OpenTelemetry Integration](tracing#opentelemetry-integration), <a id="genai-semantic-conventions"></a>[GenAI semantic conventions](tracing#genai-semantic-conventions), <a id="adding-a-tracing-backend"></a>[Adding a Tracing Backend](tracing#adding-a-tracing-backend), <a id="in-process-trace-collection"></a>[In-Process Trace Collection](trace-collection), <a id="quick-start"></a>[Quick Start](trace-collection#quick-start), <a id="querying-traces"></a>[Querying Traces](trace-collection#querying-traces), <a id="span-analytics"></a>[Span Analytics](trace-collection#span-analytics), <a id="deterministic-agent-testing"></a>[Deterministic Agent Testing](trace-collection#deterministic-agent-testing), <a id="composing-with-external-backends"></a>[Composing with External Backends](trace-collection#composing-with-external-backends), <a id="span-json-round-trip"></a>[Span JSON Round-Trip](trace-collection#span-json-round-trip), <a id="langfuse-monitoring-workflow"></a>[Langfuse Monitoring Workflow](tracing#langfuse-monitoring-workflow), <a id="what-gets-captured"></a>[What Gets Captured](tracing#what-gets-captured), <a id="what-an-agent-run-sends"></a>[What an agent run sends](tracing#what-an-agent-run-sends), <a id="environment-setup"></a>[Environment Setup](tracing#environment-setup), <a id="tracing-api"></a>[Tracing API](tracing#tracing-api).

---

## Metrics

`llm4s-observability-prometheus` records requests, tokens, cost, errors and latency of every call and serves them
at a `/metrics` endpoint for Prometheus to scrape. Turning it on, the series and the alerts to write on them are on
[Metrics](metrics).

Moved: <a id="add-the-module"></a>[Add the module](metrics#add-the-module), <a id="turn-it-on-from-configuration"></a>[Turn it on from configuration](metrics#turn-it-on-from-configuration), <a id="or-build-the-pieces-yourself"></a>[Or build the pieces yourself](metrics#or-build-the-pieces-yourself), <a id="what-a-call-records"></a>[What a call records](metrics#what-a-call-records), <a id="the-series"></a>[The series](metrics#the-series), <a id="scrape-it-and-alert-on-it"></a>[Scrape it and alert on it](metrics#scrape-it-and-alert-on-it), <a id="send-metrics-to-more-than-one-place"></a>[Send metrics to more than one place](metrics#send-metrics-to-more-than-one-place), <a id="agent-runtime-metrics"></a>[Agent runtime metrics](metrics#agent-runtime-metrics), <a id="limits"></a>[Limits](metrics#limits).

---

## Health, reliability and cost

Validating the configuration at startup, readiness and liveness probes, the provider failures to watch and alert
on, and tracking token usage and spend are on [Health, Reliability and Cost](health-and-cost).

Moved: <a id="health-checks"></a>[Health Checks](health-and-cost#health-checks), <a id="startup-validation"></a>[Startup Validation](health-and-cost#startup-validation), <a id="readiness-probes"></a>[Readiness Probes](health-and-cost#readiness-probes), <a id="liveness-vs-readiness"></a>[Liveness vs Readiness](health-and-cost#liveness-vs-readiness), <a id="provider-reliability-signals"></a>[Provider Reliability Signals](health-and-cost#provider-reliability-signals), <a id="failures-to-monitor"></a>[Failures to Monitor](health-and-cost#failures-to-monitor), <a id="logging-provider-failures"></a>[Logging Provider Failures](health-and-cost#logging-provider-failures), <a id="alerting-thresholds"></a>[Alerting Thresholds](health-and-cost#alerting-thresholds), <a id="token--cost-monitoring"></a>[Token & Cost Monitoring](health-and-cost#token--cost-monitoring), <a id="token-usage-tracking"></a>[Token Usage Tracking](health-and-cost#token-usage-tracking), <a id="cost-estimation"></a>[Cost Estimation](health-and-cost#cost-estimation), <a id="spend-in-process-per-thread-and-across-the-fleet"></a>[Spend in process, per thread and across the fleet](health-and-cost#spend-in-process-per-thread-and-across-the-fleet), <a id="budget-awareness"></a>[Budget Awareness](health-and-cost#budget-awareness).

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

- **Prometheus metrics cover LLM and image-generation calls, not traces** (see [Metrics](metrics)) - `PrometheusMetrics` (`llm4s-observability-prometheus`) records requests, tokens, cost, errors and latency through `MetricsCollector`; for span-level data, read `InMemoryTraceStore` and push to your Prometheus client, or implement a custom `TraceStore` that writes directly to a metrics registry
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
