---
layout: page
title: Metrics
description: "Prometheus metrics for LLM4S: turn them on from configuration, the request, token, cost and latency series, scraping, alerting and their limits."
search_title: "Prometheus metrics for LLM calls in Scala"
nav_order: 3
parent: Monitoring
grand_parent: Production
type: guide
module: llm4s-observability-prometheus
---

# Metrics
{: .no_toc }

Request, token, cost, error and latency metrics of every call, served for Prometheus to scrape.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Tracing records what happened inside one request. Metrics count what happens across all of them: requests, tokens, cost, errors and latency, per provider and model. They are cheap enough to alert on, and they answer "is a provider failing right now?" faster than a trace search.

The contract is `MetricsCollector` in `llm4s-core` (`@Stable`): `observeRequest`, `addTokens` and `recordCost`, and the generic `increment`, `observe` and `set` through which `ReliableClient` records its retries, circuit-breaker transitions and errors (`ReliabilityMetrics`), `llm4s-image` records image generation (`ImageMetrics`) and other modules record metrics of their own ([below](#agent-runtime-metrics)). Its `provider` argument is a metrics label, not a `ProviderId`: usually a provider's id, but for a `ReliableClient` whatever name you built it with. Every chat client calls the collector it was built with, and collectors are expected not to throw. The default is `MetricsCollector.noop`, so metrics cost nothing until you pass one in. `llm4s-observability-prometheus` provides the implementation, `PrometheusMetrics`, and the HTTP endpoint that serves it, `PrometheusEndpoint`. If your application already has a Micrometer `MeterRegistry` (Spring Boot Actuator, Quarkus), use `llm4s-observability-micrometer` instead: its `MicrometerMetrics` records the same series into that registry, and the Spring Boot starter wires it with no code. See [Micrometer metrics](micrometer).

## Add the module

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability-prometheus" % llm4sVersion
```



## Turn it on from configuration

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
| `enabled = true` | `PrometheusMetrics` | started on `prometheus.port`, bound to `prometheus.host` if set; `Left(ConfigurationError)` if it cannot bind |

Set `llm4s.metrics.prometheus.host` (for example `127.0.0.1`) to limit which interface serves `/metrics`. When it is unset, the endpoint listens on every interface.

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

## Or build the pieces yourself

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

## What a call records

- **Every call**, successful or not, records one request with its latency and its outcome. A failure is classified into an error kind (`rate_limit`, `timeout`, `authentication`, `network`, `validation`, `service_error`, `execution_error`, `cancelled` or `unknown`) from the error the client returned.
- **Tokens and cost are recorded only on success**, and only when the completion carries them: tokens when the provider reported usage, cost when the client attached an estimated cost. A call with neither adds nothing to those series.
- **A streamed call is recorded once, when the stream has finished**, with the total latency, not as it goes.
- **Embedding calls are not recorded, and no RAG- or reranking-specific series exists.** The chat calls that RAG and the LLM reranker make through an instrumented client are recorded as ordinary requests - `RAG`'s answer generation and `LLMReranker`'s scoring both go through the client's `complete` - so that traffic does show up in the request series under the provider and model. The Cohere reranker calls Cohere's API directly, not through an LLM client, and is not recorded. Image generation is recorded through `InstrumentedImageGenerationClient`, which wraps an image client.

## The series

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

## Scrape it and alert on it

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

## Send metrics to more than one place

`MetricsCollector.compose` forwards every `MetricsCollector` method, the generic `increment`, `observe` and `set` included, to each collector it is given, so Prometheus can run next to `CostTracker` (in `llm4s-observability`) or a collector of your own, and a composed collector handed to `InstrumentedImageGenerationClient` records image metrics in every child. A collector that throws does not stop the others:

```scala
import org.llm4s.metrics.MetricsCollector

val both = MetricsCollector.compose(metrics, myCollector)
// LLMConnect.getClient(providerConfig, LlmClientOptions(metrics = both))
```

## Agent runtime metrics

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
| `llm4s_relay_published_total`, `llm4s_relay_received_total` | counter | none | `LiveRelay` |
| `llm4s_relay_dropped_total` | counter | `reason` | `LiveRelay` |
| `llm4s_relay_rejected_total` | counter | `reason` | `LiveRelay` |
| `llm4s_relay_outbound_frames` | gauge | `queue` (`runtime`, `transport`) | `LiveRelay` |
| `llm4s_relay_silent_total` | counter | none | `PostgresLiveRelay` |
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

## Limits

- **Request and error rates are per attempt, not per logical call.** `ReliableClient` takes its own collector (`withMetrics`) and reports its retries, circuit-breaker transitions and the errors its calls end on as `llm4s_retries_total`, `llm4s_circuit_breaker_transitions_total` and `llm4s_reliability_errors_total`; pass it the same collector as the client it wraps. The request series see every attempt as well: `ReliableClient` calls the wrapped client once per attempt, and a metrics-enabled client records each of those calls, so a call that fails twice and then succeeds adds three requests - two `error_*`, one `success` - three latency observations and two retries. `llm4s_errors_total` counts the failed attempts, `llm4s_reliability_errors_total` only the final failure.
- **The latency buckets are fixed** (0.1 to 120 seconds); there is no way to configure them.
- **Counters live in the process.** A restart starts them from zero, which is what `rate()` and `increase()` expect.
- **The endpoint has no authentication and no TLS.** By default it listens on every interface; set `llm4s.metrics.prometheus.host` to limit it. Keep it off the public network and let your network policy decide who can scrape it.
- **Labels are provider and model.** The number of series grows with the number of distinct models you call, not with traffic.
