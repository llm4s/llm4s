---
layout: page
title: Production
description: "Run LLM4S in production: deployment, a reference architecture, serving over HTTP, scaling, error recovery, security and data protection, and monitoring."
search_title: "Run LLM4S applications in production"
parent: User Guide
nav_order: 550
has_children: true
redirect_from:
  - /guide/patterns/
type: guide
---

# Production

Running an LLM4S application in production: the questions every production LLM application meets - how it is deployed
and served, how it scales, how failures are survived, how keys and data are kept safe, what to monitor - and the LLM4S
component that answers each.
{: .fs-6 .fw-300 }

- **[Production Deployment](production-deployment)** - Configuration, secrets, reliability, observability, scaling and container images
- **[Reference Architecture](reference-architecture)** - Deploy behind an AI gateway: secret injection, egress policy, failover, quotas and spend, with tested Kubernetes manifests
- **[Serving an Agent over HTTP](http-reference-apps)** - Reference apps with http4s, ZIO HTTP, Tapir and Play: chat and streamed endpoints, cancellation and tests
- **[Scaling Strategies](patterns/scaling-strategies)** - Caching, local rate limits, batched embedding, parallel delegation, and a run queue with workers on several machines
- **[Error Recovery](patterns/error-recovery)** - `ReliableClient` retries, circuit breaker and deadline, falling back between providers, and recovering agent runs
- **[Security and Data Protection](data-protection)** - Keys, guardrails, tool permissions, encryption at rest, and what personal data LLM4S sends where, keeps and logs
- **[Monitoring](observability/)** - Tracing (Langfuse, OpenTelemetry), logging, metrics, health checks and cost monitoring

API keys and where they come from are under [Configuration and Credentials](configuration-and-credentials); see
[Secrets and API Keys](secrets). Related, under [Calling Models](core): [Reliable LLM Calling](reliability) and
[Cost Controls](cost-controls).

## By concern

| Challenge | Page | Shipped components |
|---|---|---|
| Several agents need to work together | [Multi-Agent Orchestration](patterns/multi-agent-orchestration) | `Handoff.to` / `Handoff.toId`, `withSubagents` and `TypedAgent`, `GraphBuilder` |
| Answering over a large document set | [RAG for Enterprise](patterns/rag-enterprise) | `RAG` with `withPgHybrid`, loaders and `sync`, reranking, permission-based RAG, RAGAS evaluation |
| Seeing what production is doing | [Monitoring](observability/) | Langfuse and OpenTelemetry tracing, `PrometheusMetrics`, `MicrometerMetrics`, `MeteredCheckpointer`, `CostTracker` |
| Handling more traffic for less money | [Scaling Strategies](patterns/scaling-strategies) | `CachingLLMClient`, `CachedEmbeddingClient`, `RateLimitConfig`, `AgentWorker` and the run queue |
| Surviving provider failures | [Error Recovery](patterns/error-recovery) | `ReliableClient`, `RetryPolicy`, `CircuitBreakerConfig`, provider fallback, `agent.recover` |
| Protecting keys and data | [Security and Data Protection](data-protection#api-keys) | `apiKeyFile`, `VaultApiKeyProvider`, `AwsSecretsManagerApiKeyProvider`, guardrails, encrypted checkpoints, the workspace sandbox |

## Combining them

- **A support desk with departments.** A triage agent hands off to department agents
  ([handoffs](patterns/multi-agent-orchestration#routing-with-handoffs)), each answering from its own documents
  ([RAG](patterns/rag-enterprise)), every client wrapped in `ReliableClient` with a fallback provider
  ([Error Recovery](patterns/error-recovery)).
- **An internal knowledge assistant.** A hybrid PostgreSQL pipeline kept current with `sync`, retrieval filtered by the
  asking user ([permission-based RAG](permission-based-rag)), PII masked on the way in and out
  ([guardrails](data-protection#untrusted-input-and-output)), and RAGAS scores tracked over time.
- **An agent service behind an API.** Agents on a shared PostgreSQL store with a run queue and a worker on every
  instance ([scaling](patterns/scaling-strategies#run-agents-on-several-machines)), checkpoints encrypted per tenant
  ([security](data-protection#data-at-rest-and-data-retention)), runs traced and run queue metrics scraped
  ([monitoring](observability/)).

## Start from a running example

- The [Cookbook](../examples/cookbook) recipes run with no API key: fallback between providers, caching, a
  multi-agent graph, document Q&A, guardrails, memory.
- The [example agent service](agents/multiple-machines#the-example-deployment) is a deployable agent service with a
  run queue, a worker and server-sent events.
