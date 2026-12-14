---
layout: page
title: Health, Reliability and Cost
description: "Health checks for LLM4S applications, provider failures to monitor and alert on, and tracking token usage, cost and budgets in production."
search_title: "Health, reliability and cost of LLM apps in Scala"
nav_order: 8
parent: Monitoring
grand_parent: Production
type: guide
module: llm4s-observability
---

# Health, Reliability and Cost
{: .no_toc }

Probe an application's health, watch its providers' failures, and keep track of what its calls cost.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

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
import org.llm4s.types.ProviderModelTypes.ModelName

// Track cost through tracing (pricing logic is your responsibility)
tracing.traceCost(
  costUsd = estimatedCost,
  model = ModelName("gpt-5.6-terra"),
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
