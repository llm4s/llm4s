---
layout: page
title: Micrometer metrics
description: "Record LLM4S request, token, cost and error metrics in a Micrometer MeterRegistry, so a Spring Boot or Quarkus service shows them with its own metrics."
search_title: "LLM metrics with Micrometer in Scala and Java"
parent: Monitoring
grand_parent: Production
nav_order: 4
type: guide
module: llm4s-observability-micrometer
---

# Micrometer metrics
{: .no_toc }

Record LLM4S request, token, cost and error metrics in a Micrometer `MeterRegistry` you already have, so a Spring Boot,
Quarkus or plain JVM service shows them next to its own metrics.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## When to use it

Use `llm4s-observability-micrometer` when your application already ships metrics through Micrometer (to Prometheus,
Datadog, CloudWatch, OpenTelemetry or anything else a registry exports to) and you want the LLM metrics in the same
place. If you only want a Prometheus endpoint and have no Micrometer registry, use
[`llm4s-observability-prometheus`](index) instead.

The two modules are independent: neither depends on the other, and `llm4s-core` depends on neither. Core defines only
the `MetricsCollector` contract that every client accepts.

## Install

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-observability-micrometer" % llm4sVersion
```

It depends on `llm4s-core` and `micrometer-core`. The Micrometer jars from 1.14 to 1.17 are class-file version 52, which any
JDK can load, so the module does not raise the JDK you need. The module is built against Micrometer 1.17 and uses only the stable instrument API
(`Counter`, `Timer`, `MeterRegistry`); your application's own Micrometer version is the one that runs.

## Quick start

Create a `MicrometerMetrics` over your registry and give it to the client:

```scala
import io.micrometer.core.instrument.MeterRegistry
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import org.llm4s.metrics.MicrometerMetrics
import org.llm4s.model.ModelRegistryService

def clientWithMetrics(meterRegistry: MeterRegistry) =
  for {
    providerConfig  <- Llm4sConfig.defaultProvider()
    registryService <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registryService
    metrics                    = new MicrometerMetrics(meterRegistry)
    client <- LLMConnect.getClient(providerConfig, LlmClientOptions(metrics = metrics))
  } yield client
```

Every call through that client now records into `meterRegistry`. To read a value back, for example in a test:

```scala
val calls = meterRegistry.find("llm4s.requests").tag("status", "success").counter().count()
```

## What is recorded

| Meter | Type | Tags | Prometheus series |
|---|---|---|---|
| `llm4s.requests` | counter | `provider`, `model`, `status` | `llm4s_requests_total` |
| `llm4s.request.duration` | timer | `provider`, `model` | `llm4s_request_duration_seconds` |
| `llm4s.tokens` | counter | `provider`, `model`, `type` | `llm4s_tokens_total` |
| `llm4s.cost.usd` | counter | `provider`, `model` | `llm4s_cost_usd_total` |
| `llm4s.errors` | counter | `provider`, `error_type` | `llm4s_errors_total` |
| `llm4s.reliability.errors` | counter | `provider`, `error_type` | `llm4s_reliability_errors_total` |
| `llm4s.retries` | counter | `provider` | `llm4s_retries_total` |
| `llm4s.circuit.breaker.transitions` | counter | `provider`, `state` | `llm4s_circuit_breaker_transitions_total` |
| `llm4s.image.generations` | counter | `provider`, `model`, `operation`, `status` | `llm4s_image_generations_total` |
| `llm4s.images.generated` | counter | `provider`, `model` | `llm4s_images_generated_total` |
| `llm4s.image.generation.duration` | timer | `provider`, `model`, `operation` | `llm4s_image_generation_duration_seconds` |
| `llm4s.image.generation.cost.usd` | counter | `provider`, `model` | `llm4s_image_generation_cost_usd_total` |
| `llm4s.image.generation.errors` | counter | `provider`, `model`, `operation`, `error_type` | `llm4s_image_generation_errors_total` |

The last column is what a Micrometer `PrometheusMeterRegistry` exposes for the meter. The five image meters are
declared by `llm4s-image` (`ImageMetrics`) and recorded by its `InstrumentedImageGenerationClient` through the
collector's generic `increment` and `observe`; they are in the registry once an instrumented image client has run.
Tag values:

- `status` is `success` or `error_<kind>`, and `error_type` is `<kind>`, where `<kind>` is one of `rate_limit`, `timeout`,
  `authentication`, `network`, `validation`, `service_error`, `execution_error`, `cancelled` or `unknown`.
- `type` is `input` or `output`.
- `operation` is `generate` or `edit`.
- `state` is `open`, `closed`, `half-open` or `other`.

The request timer is published with the same bucket boundaries as the Prometheus module (0.1, 0.5, 1, 2, 5, 10, 30, 60
and 120 seconds, and 1, 2, 5, 10, 30, 60, 120 and 300 seconds for image generation), so `_bucket` series line up.

The agent runtime's run, claim, commit, child-task and run-queue metrics (`llm4s.agent.*`) are recorded through the
collector's generic `increment`, `observe` and `set` and land in the registry under their own names, with the same
series the Prometheus module exposes: see [Agent runtime metrics](metrics#agent-runtime-metrics).

## Dashboards built for the Prometheus module

If you exported `llm4s_*` series with `llm4s-observability-prometheus` and switch to this module with a Micrometer
`PrometheusMeterRegistry`, the same queries keep working. This is tested: `MicrometerPrometheusSeriesSpec` sends identical
calls to both collectors and compares the series they expose (names, label names, bucket boundaries and values).

One difference:

- A Micrometer timer also exposes a `_max` series. The Prometheus module has no equivalent.

`ReliableClient`'s retries (`llm4s_retries_total`), circuit-breaker transitions
(`llm4s_circuit_breaker_transitions_total`) and errors (`llm4s_reliability_errors_total`) are generic metrics,
`org.llm4s.reliability.ReliabilityMetrics`, which both modules export alike.

## Errors and `ReliableClient`

`llm4s.errors` counts failed requests and failed image generations, exactly as `llm4s_errors_total` does in the
Prometheus module: one increment per call the provider client observed failing. It is `MetricsCollector.Errors`, so
a module of your own can add its failed operations to it with `metrics.increment(MetricsCollector.Errors, Seq(provider, errorType))`.

`llm4s.reliability.errors` (`ReliabilityMetrics.Errors`) counts what `ReliableClient` reports instead: a
call its local rate limit or open circuit rejected, a deadline exceeded, and the final failure once retries are
exhausted. Pass the same collector to both layers:

```scala
val metrics = new MicrometerMetrics(meterRegistry)
val client = LLMConnect
  .getClient(providerConfig, LlmClientOptions(metrics = metrics))
  .map(c => ReliableClient(c, "openai", ReliabilityConfig.default).withMetrics(metrics))
```

and a call that fails on all three attempts records three `llm4s.errors` (one per attempt), one
`llm4s.reliability.errors` (the final failure) and two `llm4s.retries`. The counters are separate so that neither counts
the same failure twice: `llm4s_errors_total` is failed provider calls, `llm4s_reliability_errors_total` is what the
caller of `ReliableClient` saw fail.

## Tag cardinality

Tags are provider, model and values from a fixed set, so the number of meters stays small. Prompts, user ids and request
ids are never tags. Guards apply to values the caller supplies:

- A null or blank provider or model is recorded as `unknown` (Micrometer rejects null tag values).
- A generic metric's tags (the image meters', the agent runtime's) are capped at 256 distinct values each, and a
  null or blank value is recorded as `unknown`.
- `provider` and `model` come from your configuration, so they are normally a handful of values. They are capped anyway:
  one collector records at most 64 distinct providers and 256 distinct models, and records any further value as `other`
  (logged once at WARN). A value seen before the cap was reached keeps its own series.

If you need a tighter bound, add Micrometer's own `MeterFilter.maximumAllowableTags`.

## Failures never reach the caller

Like every `MetricsCollector`, no method throws. If the registry rejects a meter, for example because a `MeterFilter` throws,
the problem is logged at WARN and the metric is dropped. Negative or non-finite amounts for tokens and cost are ignored
instead of corrupting a counter.

## Names and the OpenTelemetry GenAI conventions

The OpenTelemetry GenAI semantic conventions define metric names such as `gen_ai.client.operation.duration`. They are
still in Development status, and they are changing: the token metric `gen_ai.client.token.usage` has since been replaced
by `gen_ai.client.inference.usage.input_tokens` and `gen_ai.client.inference.usage.output_tokens`, and the conventions
have moved to their own repository, `open-telemetry/semantic-conventions-genai`. This module therefore keeps the stable
`llm4s.*` names above, which match the existing Prometheus series, and does not freeze names that are still moving. The
concepts map as follows, and a Micrometer `MeterFilter` can rename a meter if you need the OpenTelemetry names today:

| llm4s | OpenTelemetry GenAI |
|---|---|
| `provider` tag | `gen_ai.provider.name` |
| `model` tag | `gen_ai.request.model` |
| `llm4s.request.duration` | `gen_ai.client.operation.duration` |
| `llm4s.tokens` with `type=input` / `type=output` | `gen_ai.client.inference.usage.input_tokens` / `.output_tokens` |
| `error_type` tag | `error.type` |

The `provider` tag is the llm4s provider id (`gemini`); OpenTelemetry spans report the conventions' well-known value for
it (`gcp.gemini`) where there is one, as [the span tables](tracing#genai-semantic-conventions) list.

## Spring Boot

With `llm4s-spring-boot-starter`, add this module next to `spring-boot-starter-actuator` and there is nothing to write:
the starter's `LlmMetricsAutoConfiguration` registers a `MicrometerMetrics` over the application's `MeterRegistry` (the
bean `llm4sMetricsCollector`) and builds its client with it, so the meters above are on `/actuator/metrics` and in
whatever the registry exports to. The starter declares this module `provided`, like Actuator, so it reaches your
classpath only when you add it:

```xml
<dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-observability-micrometer_3</artifactId>
    <version>{{ site.data.project.latest_release }}</version>
</dependency>
```

A `MetricsCollector` bean of your own replaces `llm4sMetricsCollector`, and the client reports to every `MetricsCollector`
bean in the context. `llm4s.enabled=false` switches it off with the rest of the starter. See
[Spring Boot](../spring-boot#metrics).

## Quarkus

With the `quarkus-llm4s` extension, add this module next to a Micrometer registry extension such as
`quarkus-micrometer-registry-prometheus` (or `quarkus-micrometer` with a `MeterRegistry` of your own: alone it has no
registry, and the meters are recorded nowhere): the extension registers a `MicrometerMetrics` over
Quarkus's `MeterRegistry` and its client beans report to it, so the meters above are on `/q/metrics` with the
Prometheus registry. A `MetricsCollector` bean of your own, with no qualifier, replaces it. See [Quarkus](../quarkus#metrics).
