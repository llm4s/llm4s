---
layout: page
title: 1.0 Scope
description: "Which parts of the LLM4S API are safe to build on ahead of 1.0: maturity tiers, the package map and what frozen means."
search_title: "LLM4S 1.0 scope: stable, beta and experimental APIs"
parent: Reference
nav_order: 6
cites_open_issues: [2280]
type: evaluate
---

# 1.0 Scope

This page states which parts of the LLM4S API are safe to build on ahead of a 1.0 freeze.

Until 0.4.1 all of it shipped in one `core` Maven artifact of roughly 84k lines — agent runtime, RAG, MCP, speech, image, knowledge graph, and eleven provider clients together. There was no way to tell from the artifact alone which parts of that surface are meant to be a long-term contract and which are still moving fast.

The modularisation programme tracked in [#1126](https://github.com/llm4s/llm4s/issues/1126) split it up, and is complete. Every row below names the module that ships the package today: **carved** marks a package that moved out of the old `core` artifact, **new** one that did not exist there.

The carves, all published from 0.5.0:

| Slice | Modules carved | Status |
|---|---|---|
| [1](https://github.com/llm4s/llm4s/issues/1128) | `llm4s-rag`, `llm4s-knowledgegraph` | published in 0.5.0 |
| [2](https://github.com/llm4s/llm4s/issues/1129) | `llm4s-memory`, `llm4s-memory-postgres` | published in 0.5.0 |
| [3](https://github.com/llm4s/llm4s/issues/1130) | `llm4s-mcp`, `llm4s-media`, `llm4s-image`, `llm4s-speech` | published in 0.5.0 |
| [4](https://github.com/llm4s/llm4s/issues/1131) | none - the provider registration SPI (`ProviderDescriptor`, discovered through `META-INF/services`) that slice 5's modules register through | published in 0.5.0 |
| [5](https://github.com/llm4s/llm4s/issues/1132) | `llm4s-ollama`, `llm4s-gemini`, `llm4s-anthropic`, `llm4s-openai`, `llm4s-openai-compatible` (with Mistral and Cohere), `llm4s-voyage` - `llm4s-core` now holds no provider client | published in 0.5.0 |
| [6](https://github.com/llm4s/llm4s/issues/1133) | `llm4s-observability` (Langfuse, the trace collector, `CostTracker`); `OpenTelemetryConfig` joins the existing `llm4s-observability-otel`; `llm4s-observability-prometheus` (Prometheus). The tracing and metrics contracts stay in `llm4s-core`, which declares no observability dependency | published in 0.5.0 |
| [7](https://github.com/llm4s/llm4s/issues/1242) | `llm4s-agent-tools` (the built-in tools and their config), `llm4s-agent` (`agent`, `assistant`) | published in 0.5.0 |

**0.5.0** is the first release to publish separate module artifacts (0.4.x was a single `llm4s-core`; 0.4.0 was the artifact rename only, [#1141](https://github.com/llm4s/llm4s/issues/1141)). It set no MiMa baseline, and neither did 0.5.1 or 0.6.0: the first baseline is **0.7.0**, for all seven frozen modules, `llm4s-agent` included, and **1.0.0** was the next release after it ([#1281](https://github.com/llm4s/llm4s/issues/1281); [After the baseline](api-stability#after-the-baseline)). 1.0.0 is released, so "Frozen at 1.0" is the tier a module now holds: the compatibility promise started there. The build compares each frozen module with its 1.0.0 artifact, with no filter; the baseline moved from 0.7.0 once 1.0.0 was on Maven Central.

## Maturity Legend

These definitions are shared with the [Roadmap](roadmap) so the two pages agree.

| Status | Meaning |
|--------|---------|
| **Frozen at 1.0** | Source and binary compatible within the 1.x series. This is the compatibility promise 1.0 makes. |
| **Beta** | Implemented and usable, but API, provider behavior, or docs still need hardening before v1.0. |
| **Experimental** | Useful prototype or advanced feature; expect changes. |
| **Planned** | Roadmap item, design, issue, or PR queue item; not a stable user contract. |

## Package Map

Every top-level package of the published modules, the module that ships it, and its tier.

| Package | Target module | Tier |
|---------|---------------|------|
| `types` | `llm4s-core` | Frozen at 1.0 |
| `error` | `llm4s-core` | Frozen at 1.0 |
| `config` | `llm4s-core` | Frozen at 1.0 |
| `model` | `llm4s-core` | Frozen at 1.0 |
| `toolapi` — the tool API: `ToolFunction`, `ToolRegistry`, schemas, execution | `llm4s-core` | Frozen at 1.0 |
| `toolapi/builtin`, `toolapi/tools` — the built-in tools (core utilities, filesystem, HTTP, shell, Brave/DuckDuckGo/Exa search) and `ToolsConfigLoader` — **carved** | `llm4s-agent-tools` | Beta |
| `context` — token counting: `ConversationTokenCounter`, `context.tokens` | `llm4s-core` | Frozen at 1.0 |
| `context` — the compression pipeline: `ContextManager`, `TokenWindow`, the compressors, `SemanticBlocks`, `ArtifactStore` ([#2818](https://github.com/llm4s/llm4s/issues/2818)) | `llm4s-core` | Experimental |
| `util` — internal helpers: every type is `private[llm4s]`, so the package has no public API | `llm4s-core` | Internal: no promise <!-- tier-drift: ignore --> |
| `syntax` | `llm4s-core` | Frozen at 1.0 |
| `core/safety` — `UsingOps` — **carved** | `llm4s-agent-tools` | Beta |
| `http` | `llm4s-core` | Frozen at 1.0 |
| `security` | `llm4s-core` | Frozen at 1.0 |
| `llmconnect` (API only — see provider split below) | `llm4s-core` | Frozen at 1.0 |
| `reliability` | `llm4s-core` | Frozen at 1.0 |
| `agent` (excludes `agent/memory`), the stable core: `Agent`, `AgentBuilder`, `AgentResult`, `AgentStatus`, `AgentRun`, `Handoff`, `AgentId`; the ids `ThreadId`, `RunId`, `InterruptId`, `NodeId`, `TenantId`, `Principal`, and `RunConfig`, `RunBudgets`, `RetentionPolicy`, `RunStatus` in `agent/graph`; `Guardrail`, `InputGuardrail`, `OutputGuardrail` and the validators `LengthCheck`, `ProfanityFilter`, `JSONValidator`, `RegexValidator` — **carved** | `llm4s-agent` | Frozen at 1.0 |
| `agent`, the rest: the graph runtime, checkpoints and `Checkpointer`, events and streaming, middleware, tools and the tool loop, human review, delegation, the harness, `agent/service`, encryption, metrics, the other guardrails | `llm4s-agent` | Experimental |
| `assistant` — **carved** | `llm4s-agent` | Beta |
| `trace` — the contract: `Tracing`, `TraceEvent`, `TracingComposer`, `TracingMode`, the `trace/spi` `TracingBackend` SPI, `NoOpTracing`, `ConsoleTracing`, and `TracingSettings` (in `llmconnect/config`) | `llm4s-core` | Frozen at 1.0 |
| `metrics` — the contract: `MetricsCollector` | `llm4s-core` | Frozen at 1.0 |
| `trace` — Langfuse (`LangfuseTracing`, its batch sender and `TracingBackend`), `TraceCollectorTracing`, `trace/model`, `trace/store`; `metrics` — `CostTracker` — **carved** | `llm4s-observability` | Beta |
| `trace` — OpenTelemetry (`OpenTelemetryTracing`, `OpenTelemetryConfig`) — **carved** | `llm4s-observability-otel` (`modules/trace-opentelemetry`) | Beta |
| `metrics` — Prometheus (`PrometheusMetrics`, `PrometheusEndpoint`, `MetricsConfigLoader`) — **carved** | `llm4s-observability-prometheus` | Beta |
| `metrics` — Micrometer (`MicrometerMetrics`), a `MetricsCollector` over a `MeterRegistry` — **new** | `llm4s-observability-micrometer` | Beta |
| `llmconnect/provider` — OpenAI, Azure and Requesty (the providers sharing `OpenAIClient`) — **carved** | `llm4s-openai` | Frozen at 1.0 |
| `spiffe` — `SpiffeWorkloadApi`, `SpiffeIdentityReader`: JWT-SVIDs from the SPIFFE Workload API ([#4294](https://github.com/llm4s/llm4s/issues/4294)) — **new** | `llm4s-spiffe` (`modules/spiffe`); carries `java-spiffe` and gRPC | Experimental |
| `llmconnect/auth/azure` — `AzureEntraId`: Microsoft Entra ID tokens (`DefaultAzureCredential`, any `TokenCredential`) for the `azure` provider's `authentication = "entra-id"` ([#2274](https://github.com/llm4s/llm4s/issues/2274)) — **new** | `llm4s-azure-identity` (`modules/providers/azure-identity`); carries Azure's `azure-identity` | Experimental |
| `llmconnect/auth/vault` — `VaultApiKeyProvider`, `VaultSettings`: an `ApiKeyProvider` reading the key from HashiCorp Vault's KV engine over its HTTP API ([#2479](https://github.com/llm4s/llm4s/issues/2479)) — **new** | `llm4s-secrets-vault` (`modules/secrets-vault`) | Experimental |
| `llmconnect/auth/aws` — `AwsSecretsManagerApiKeyProvider`, `AwsSecretsManagerSettings`, `AwsCredentials`: an `ApiKeyProvider` reading the key from AWS Secrets Manager with `GetSecretValue`, signed with SigV4, no AWS SDK ([#2479](https://github.com/llm4s/llm4s/issues/2479)) — **new** | `llm4s-secrets-aws` (`modules/secrets-aws`) | Experimental |
| `llmconnect/provider` — OpenRouter, DeepSeek, Z.ai and the generic `openai-compatible` provider, on one SDK-free `OpenAICompatibleClient` — **carved** | `llm4s-openai-compatible` | Frozen at 1.0 |
| `llmconnect/provider` — Anthropic — **carved** | `llm4s-anthropic` | Frozen at 1.0 |
| `llmconnect/provider` — Gemini (and Vertex AI) — **carved** | `llm4s-gemini` | Frozen at 1.0 |
| `llmconnect/provider` — Ollama — **carved** | `llm4s-ollama` | Frozen at 1.0 |
| `llmconnect/provider` — Mistral and Cohere, as dialects on `OpenAICompatibleClient`, and Mistral embeddings — **carved** | `llm4s-openai-compatible` | Beta |
| `llmconnect/provider` — xAI (Grok), as a dialect on `OpenAICompatibleClient` ([#1023](https://github.com/llm4s/llm4s/issues/1023)) — **new** | `llm4s-openai-compatible` | Beta |
| `llmconnect/provider` — Voyage AI embeddings — **carved** | `llm4s-voyage` (`modules/providers/voyage`) | Beta |
| `llmconnect/provider` — AWS Bedrock (Converse, ConverseStream; Titan and Cohere embeddings) — **new** | `llm4s-bedrock` (`modules/providers/bedrock`) | Beta |
| `llmconnect/provider` — Jina AI embeddings — **new** | `llm4s-jina` (`modules/providers/jina`) | Beta |
| `llmconnect/provider` — Cohere embeddings, on Cohere's native `/v2/embed` (Cohere chat is a dialect in `llm4s-openai-compatible`) — **new** | `llm4s-cohere` (`modules/providers/cohere`) | Beta |
| `llmconnect/provider` — IBM watsonx.ai, on the chat endpoints (never run against the live service) — **new** | `llm4s-watsonx` (`modules/providers/watsonx`) | Beta |
| `llmconnect/provider` — Perplexity Agent API (`/v1/agent`), with web search and citations (never run against the live service) — **new** | `llm4s-perplexity` (`modules/providers/perplexity`) | Beta |
| `llmconnect/provider` — a local model run in-process by Jlama, on the JDK Vector API (incubator; a JDK upgrade can break it) — **new** | `llm4s-jlama` (`modules/providers/jlama`) | Experimental |
| `llmconnect/provider` — other community providers | `llm4s-openai-compatible` dialects, or `modules/providers/<name>` | Beta |
| `jev` — typed client for TypeSafe's Jev decision model (Noul, Choice, Score); not a chat provider — **new** | `llm4s-jev` (`modules/providers/jev`) | Beta |
| `testkit` — the checks a provider module's `Llm4s<Name>ModuleSpec` makes (`ProviderModuleChecks`, `ProviderTestConfig`, `CredentialsRoundTrip`, `LocalProviderTestServer`), formerly unpublished helpers in core's test sources — **new** | `llm4s-provider-testkit` (`modules/provider-testkit`), a test-scope dependency; requires JDK 21 (virtual threads) | Beta |
| `agent/graph/sqlite` — `SqliteCheckpointer`, the first durable `Checkpointer`: threads, events and run claims in one SQLite file that survives a restart and that several processes on one host can share — **new** | `llm4s-agent-checkpoint-sqlite` (`modules/agent-checkpoint-sqlite`); carries the SQLite JDBC driver | Beta |
| `agent/graph/postgres` — `PostgresCheckpointer`: threads, events and run claims in a PostgreSQL schema that runtimes on several machines share, claims and retention by the database's clock — **new** | `llm4s-agent-checkpoint-postgres` (`modules/agent-checkpoint-postgres`); carries the PostgreSQL JDBC driver and HikariCP | Beta |
| `schema` — `SchemaOf`, a JSON schema derived from a case class with `derives`, and `completeStructuredOf`; builds core's `ObjectSchema` and adds no dependency (Map, recursive types and sealed hierarchies with fields are refused at compile time; a recursion through a hand-written given that derives its type fails on first use) — **new** | `llm4s-schema-derivation` (`modules/schema-derivation`) | Experimental |
| `schema.iron` — `SchemaOf` and a uPickle `ReadWriter` for Iron refinement types: the constraint's bounds in the derived schema, a reply that breaks them refused; a constraint with no JSON Schema form refused at compile time. In a module of its own so `llm4s-schema-derivation` does not bring Iron — **new** | `llm4s-schema-iron` (`modules/schema-iron`) | Experimental |
| `prompt` — the `prompt"..."` and `system"..."` interpolators: each value rendered by a `Promptable` found at compile time (`derives Promptable` for case classes and enums), `Untrusted` values fenced, `PromptTemplate`; adds no dependency — **new** | `llm4s-prompt` (`modules/prompt`) | Experimental |
| `capability` — `Capable[C]`, a client whose model was checked once for the capability set `C` (`client.requireCapabilities[Vision & Tools](provider, model)`, or `Capable.assume`), `ModelRef[C]` from the compile-time `model"provider/model"` literal, and the operations a capability gates (`describe`, `completeWithTools`, `completeStructuredOf`) — **new** | `llm4s-capabilities` (`modules/capabilities`) | Experimental |
| `sttp` — `SttpLlm4sHttpClient`: the provider clients' `Llm4sHttpClient` over a caller's sttp 4 synchronous backend (pool, proxy, logging, tracing, stub), passed with `LlmClientOptions.withHttpClient`; depends on core and sttp client 4's core only — **new** | `llm4s-sttp` (`modules/sttp`) | Experimental |
| `ziohttp` — `ChatRoutes` and `HttpErrors`: mountable ZIO HTTP routes for a chat completion and a streamed one, and the HTTP status and `Retry-After` of every `LLMError`; depends on core, agent and `llm4s-zio` — **new** | `llm4s-zio-http` (`modules/zio-http`) | Experimental |
| `tapir` — `EndpointTools`, `EndpointTool`: tapir endpoints as tools, each schema derived from the endpoint's inputs and each call made through sttp client 3; depends on core's tool API, not on the agent runtime — **new** | `llm4s-tapir` (`modules/tapir`) | Experimental |
| `testkit` — a scriptable fake `LLMClient` for the tests of code that uses llm4s (`ScriptedLLMClient`, `Reply`, `RecordedCall`, `UnscriptedCallError`) — **new** | `llm4s-testkit` (`modules/testkit`), a test-scope dependency | Beta |
| `doctor` — the setup checker: `DoctorCli` (its options, text report, JSON output and exit codes are a user contract), `Doctor.run` and its report, run on the application's own classpath — **new** | `llm4s-doctor` (`modules/doctor`), usually a test-scope dependency | Experimental |
| `repl` — one-import helpers for the Scala CLI REPL, Metals worksheets and scripts (`Session`, `ask`, `extract`, `chat()`, `history`, `lastUsage`, `strict`, `Outcome`, `CallStats`, `History`); not for production code and never a dependency of another module — **new** | `llm4s-repl` (`modules/repl`); depends on `llm4s-schema-derivation` and `llm4s-testkit` | Experimental |
| `agent/harness/memory` — `SemanticMemoryMiddleware`: recall before a turn, recording and consolidation after it, one store per tenant, each write a replayable effect on a `TransactionalMemoryStore` — **new** | `llm4s-agent-memory` (`modules/agent-memory`); depends on `llm4s-agent`, `llm4s-memory` and `llm4s-prompt` | Experimental |
| `agent.a2a` — `A2aServer`: an agent served over the A2A (Agent2Agent) 1.0 JSON-RPC binding, transport-free: the agent card, tasks on threads, streamed answers, input-required on suspensions, cancel; `A2aClient`: a remote A2A agent called over `Llm4sHttpClient`; `A2aTool`: that agent as a tool ([RFC 0014](../rfcs/0014-a2a-protocol)) — **new** | `llm4s-agent-a2a` (`modules/agent-a2a`); depends on `llm4s-agent` | Experimental |
| `agent/agui` — AG-UI protocol support ([RFC 0012](../rfcs/0012-agui-protocol), [#2451](https://github.com/llm4s/llm4s/issues/2451)): `AguiEvent`, `AguiOutcome`, `AguiInterrupt`, `AguiMapper` (an agent run's stream events and result as AG-UI events), `AguiSse` (SSE frames), `AguiOptions`; no HTTP library — **new** | `llm4s-agent-agui` (`modules/agent-agui`); depends on `llm4s-agent` | Experimental |
| `agent/testkit` — `CheckpointerContract`, the contract every `Checkpointer` must pass (commits, event numbering, compaction, run-claim leases and fencing, two runtimes over one store), `ManualClock`, and `MiddlewareTestKit`, which calls a middleware's hooks with no agent or model — **new** | `llm4s-agent-testkit` (`modules/agent-testkit`), a test-scope dependency; requires JDK 21 (virtual threads) | Beta |
| build — the bill of materials that pins every published artifact to one version (no code) — **new** | `llm4s-bom` (`modules/bom`) | Beta |
| build — the [Scalafix migration rules](scalafix#migration-rules): one umbrella rule per starting version (`Llm4sMigrateFrom_0_7`, ...) that rewrites application code across the breaking changes. The rule names and the rewrites the page lists are the contract; the rule classes (`org.llm4s.scalafix`) are not an API. A Scala 2.13 build-tool artifact that Scalafix loads, never on an application's classpath and not in the BOM — **new** | `llm4s-scalafix` (`modules/scalafix-rules/rules`), published as `llm4s-scalafix_2.13` | Beta |
| `rag`, `vectorstore`, `chunking`, `reranker` — **carved** | `llm4s-rag-core` (`modules/rag-core`) | Beta |
| `extract.TikaDocumentExtractor` — **carved** from `llm4s-rag-core` ([#4300](https://github.com/llm4s/llm4s/issues/4300)) | `llm4s-rag-documents` (`modules/rag-documents`) | Beta |
| `rag.loader.s3` — **carved** from `llm4s-rag-core` ([#4300](https://github.com/llm4s/llm4s/issues/4300)) | `llm4s-rag-s3` (`modules/rag-s3`) | Beta |
| No code of its own: all of RAG as one dependency, on `llm4s-rag-core` and every module split out of it ([#4300](https://github.com/llm4s/llm4s/issues/4300)) | `llm4s-rag` (`modules/rag`) | Beta |
| `eval.dataset` — `Dataset`, `Example`, `DatasetStore`, `JsonlCodec`, `JsonSchemaValidator`; carved into `llm4s-rag`, then moved to `llm4s-eval` with its package unchanged ([#3431](https://github.com/llm4s/llm4s/issues/3431)), and `llm4s-rag` depends on it — **carved** | `llm4s-eval` (`modules/eval`); depends on `llm4s-core` | Beta |
| `eval`, the rest — evaluation of prompts, agents and RAG pipelines over a dataset ([RFC 0013](../rfcs/0013-llm4s-eval)); `Eval.run`, scorers, judges, the run record and baselines; `eval.agent` (`AgentTarget`, `Trajectory`) needs `llm4s-agent`, an optional dependency — **new** | `llm4s-eval` (`modules/eval`) | Experimental |
| `extract` (consolidated from `rag/extract` + `llmconnect/extractors`) and `rag/embed` (from `llmconnect/encoding`) — **carved** | `llm4s-rag-core` | Beta |
| `vectorstore.chroma` — `ChromaVectorStore`, a `VectorStore` over the Chroma REST API v2 (similarity search, metadata filters, batched upserts), with `ChromaConfig` and `ChromaVectorStoreConfigLoader`; no Chroma client library — **new** | `llm4s-vectorstore-chroma` (`modules/vectorstore-chroma`) | Experimental |
| `vectorstore.elasticsearch` — `ElasticsearchVectorStore`, a `VectorStore` over the Elasticsearch REST API (`dense_vector` kNN, metadata filters, `_bulk`), with `ElasticsearchConfig` and `ElasticsearchVectorStoreConfigLoader`; no Elasticsearch client library — **new** | `llm4s-vectorstore-elasticsearch` (`modules/vectorstore-elasticsearch`) | Experimental |
| `vectorstore.opensearch` — `OpenSearchVectorStore`, the OpenSearch dialect of the same store (`knn_vector` with the k-NN plugin, the `knn` query, efficient or post-filtering per engine), with `OpenSearchConfig` and `OpenSearchVectorStoreConfigLoader` — **new** | `llm4s-vectorstore-elasticsearch` (`modules/vectorstore-elasticsearch`) | Experimental |
| `vectorstore.redis` — `RedisVectorStore`, a `VectorStore` over Redis Query Engine (Redis Stack, Redis 8+) or Valkey's `valkey-search` (`FT.CREATE` vector index over hashes, KNN `FT.SEARCH`, metadata filters as `TAG` clauses), with `RedisConfig` and `RedisVectorStoreConfigLoader`; Jedis, kept out of the API — **new** | `llm4s-vectorstore-redis` (`modules/vectorstore-redis`) | Experimental |
| `vectorstore.skunk`: `SkunkVectorStore`, a non-blocking pgvector store over Skunk on the table `PgVectorStore` uses — **new** | `llm4s-vectorstore-skunk` (`modules/vectorstore-skunk`) | Experimental |
| `rag/loader`, the connector contract — `SourceConnector` (paged changes and deletions from a cursor, reading by id, readers), with `DocumentSource`, `DocumentRef` and `DocumentVersion`, moved from `llm4s-rag`, which depends on it ([#4290](https://github.com/llm4s/llm4s/issues/4290)) — **new** | `llm4s-rag-loader-api` (`modules/rag-loader-api`); depends on `llm4s-core` only | Experimental |
| `rag/loader/testkit` — `SourceConnectorContract`, the contract every `SourceConnector` must pass: stopping after any page and going on from the last saved cursor misses no change and no deletion — **new** | `llm4s-rag-loader-testkit` (`modules/rag-loader-testkit`), a test-scope dependency | Experimental |
| `vectorstore/testkit` — `VectorStoreContract` and `KeywordIndexContract`, the contracts every `VectorStore` and `KeywordIndex` must pass (reads and writes, the filter matrix `MetadataFilterMatrix`, metadata round trips, search order and scores, zero vectors, `list` paging, large batches, re-indexing and query syntax), with known failures marked pending against their issues — **new** | `llm4s-rag-testkit` (`modules/rag-testkit`), a test-scope dependency | Experimental |
| `agent/memory` (excluding `PostgresMemoryStore`) — **carved** | `llm4s-memory` | Beta |
| `agent/memory/PostgresMemoryStore` — **carved** | `llm4s-memory-postgres` | Beta |
| `agent/memory/testkit` — `MemoryStoreContract` and `TransactionalMemoryStoreContract`, the contracts every `MemoryStore` and `TransactionalMemoryStore` must pass (writes, the filter matrix `MemoryFilterMatrix`, the `Preceding` keyset cursor and consolidation paging, durability, scores, applied writes, fencing, eviction and eviction against concurrent writers), with known failures marked pending against their issues — **new** | `llm4s-memory-testkit` (`modules/memory-testkit`), a test-scope dependency | Experimental |
| `mcp` - **carved** | `llm4s-mcp` | Beta |
| `knowledgegraph/neo4j` — the Neo4j graph store (`Neo4jGraphStore`) | `llm4s-knowledgegraph-neo4j` (`modules/knowledgegraph-neo4j`) | Experimental |
| `knowledgegraph/postgres` — the PostgreSQL graph store (`PostgresGraphStore`): nodes, edges and provenance tables in a schema of the database pgvector RAG uses, traversal in one recursive query — **new** | `llm4s-knowledgegraph-postgres` (`modules/knowledgegraph-postgres`); carries the PostgreSQL JDBC driver and HikariCP | Experimental |
| `workspace`, `shared`, `codegen`, `agent/harness/workspace` — containerised workspace execution: the client (`ContainerisedWorkspace`, the harness backends `WorkspaceFileBackend` and `WorkspaceSandboxBackend`, the code-generation worker) and the wire protocol it speaks to the runner image (`WorkspaceAgentProtocol`, `WorkspaceAgentInterface`) | `llm4s-workspace-client`, `llm4s-workspace-shared` (`modules/workspace`) | Experimental |
| `media` - **new** | `llm4s-media` | Beta |
| `speech` - **carved** | `llm4s-speech` | Experimental |
| `imagegeneration`, `imageprocessing` - **carved** | `llm4s-image` | Experimental |
| `knowledgegraph` — **carved** (`knowledgegraph/graphrag` ships in `llm4s-rag`) | `llm4s-knowledgegraph` | Experimental |
| `javaapi` — the Java facade (`Llm4s`, `JLlmClient`, `JAgent`, `AgentStream`, `AgentStreamListener`, `StreamEvents`, `Answer`, `PendingInterrupt`, `InterruptKind`, `BreakpointPhase`, `ConversationBuilder`, `LlmResult`, `LlmException`) — **new** | `llm4s-java-api` (`modules/java-api`) | Beta |
| `javaapi.rag` — the Java facade for RAG (`JRag`, `JRagBuilder`, `JRagStore`, `JRagAnswer`, `JRagSource`) over `llm4s-rag`, in a module of its own so a chat-only Java user does not receive `llm4s-rag`'s dependencies — **new** | `llm4s-java-rag` (`modules/java-rag`) | Experimental |
| `javaapi.reactor` — Reactor for the Java facade (`Streams.toFlux`: a streamed reply as a `Flux<String>`), in a module of its own so `llm4s-java-api` does not bring `reactor-core` — **new** | `llm4s-reactor` (`modules/reactor`) | Experimental |
| `spring` — Spring Boot auto-configuration (`Llm4sAutoConfiguration`, `Llm4sProperties`, `LLM4STemplate`, `LlmHealthIndicator`) — **new** | `llm4s-spring-boot-starter` (`modules/spring-boot-starter`) | Beta |
| `springai` — Spring AI interop: `Llm4sChatModel` and `Llm4sEmbeddingModel` (an llm4s client as a Spring AI `ChatModel`, `StreamingChatModel` and `EmbeddingModel`), `SpringAiLlmClient` (a Spring AI `ChatModel` as an llm4s `LLMClient`) and `Llm4sSpringAiAutoConfiguration`; Spring AI is a provided dependency — **new** | `llm4s-spring-ai` (`modules/spring-ai`) | Experimental |
| `effect.cats` — `LLMClientIO`, `AgentIO` (cats-effect 3, fs2) — **new** | `llm4s-effect` (`modules/llm4s-effect`) | Beta |
| `zio` — `LLMClientZ`, `AgentZ` (ZIO 2, ZIO Streams) — **new** | `llm4s-zio` (`modules/llm4s-zio`) | Beta |
| `kotlin` — coroutine API (`LLMClientKt`, `AgentKt`, `AgentStreamItem`); a separate Gradle build, not part of sbt or the MiMa baseline, published with each release at the release's version (no `_3` suffix; managed by `llm4s-bom`) — **new** <!-- tier-drift: ignore (a Gradle-built artifact, not an sbt project; see PublishedArtifacts.Gradle) --> | `llm4s-kotlin-api` (`modules/kotlin-api`) | Experimental |
| `kotlin.ktor` — Ktor server plugin (`Llm4s`, `Llm4sPluginConfig`, `llm4sChatRoutes`, `llm4sChat`, `llm4sStream`, `respondLlm4sSse`); a subproject of `modules/kotlin-api`, published with each release at the release's version (no `_3` suffix; managed by `llm4s-bom`) — **new** <!-- tier-drift: ignore (a Gradle-built artifact, not an sbt project; see PublishedArtifacts.Gradle) --> | `llm4s-ktor` (`modules/kotlin-api/ktor`) | Experimental |
| `pekko` — `LLMClientPekko`, `AgentPekko` (Apache Pekko Streams) — **new** | `llm4s-pekko` (`modules/llm4s-pekko`) | Beta |
| `ox` — `LLMClientOx` (`streamFlow`, `parComplete`, `raceProviders`), `RetrySchedule`, `LLMException` (direct style with Ox on JDK 21 virtual threads) — **new** | `llm4s-ox` (`modules/llm4s-ox`) | Experimental |

Notes:

- `llmconnect/provider` in `llm4s-core` now holds only the plumbing every provider module shares - cost estimation, HTTP error mapping, metrics recording, the `EmbeddingProvider` trait, exchange recording - and no client. With the registration SPI in `llmconnect/spi` from [slice 4](https://github.com/llm4s/llm4s/issues/1131) and the streaming and request helpers providers build on, it is a **frozen provider-author SPI**, public so that a provider can be published outside this repository: a provider is a `ProviderDescriptor` listed in its own module's `Llm4sProviderModule`, so adding one adds a dependency and edits nothing in core. See [Writing a provider](../guide/writing-a-provider). Helpers specific to one wire format live with it - `ResponseFormatMapper` and `ToolCallDeserializer` in `llm4s-openai-compatible`, OpenAI's model-name rules in `llm4s-openai` - and helpers only llm4s's own modules use, such as `ProviderResultOps`, are `private[llm4s]`. Vendor API keys (`llm4s.credentials.<provider>.apiKey`) are read by core's `config`, but each key is bound in its provider module's `reference.conf`, beside the descriptor that uses it.
- The tracing and metrics **contracts** stay in `llm4s-core`, and they are what is frozen: `llmconnect`, the agent runtime and every provider module trace and record metrics through them alone. The **integrations** are separate modules that plug into that contract - a tracing backend is a `TracingBackend` registered in `META-INF/services`, discovered by `TRACING_MODE`, the way a provider is a `ProviderDescriptor`. They are Beta, like every integration module other than the frozen provider modules: Langfuse's ingestion format and OpenTelemetry's SDK move on their vendors' schedule, not ours, and a new tracing backend should be a new module rather than a change to the frozen surface. See the [migration guide](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#slice-6-llm4s-observability---langfuse-the-trace-collector-and-costtracker-leave-core).
- `llm4s-agent` is frozen type by type, and narrowly ([#2778](https://github.com/llm4s/llm4s/issues/2778), [#2785](https://github.com/llm4s/llm4s/issues/2785)): the Frozen `agent` row is the small core the code marks `@Stable` - building an agent, running, continuing and recovering a thread, handoffs, the run ids and settings, and attaching guardrails (`withInputGuardrails`, `withOutputGuardrails`). Everything else is `@Experimental`, so the runtime can keep improving in 1.x minors: streaming, human review and durable persistence are usable at 1.0 but not promised, and the members of the Stable types that reach them (`withMiddleware`, `withRuntime`, `withStreaming`, `stream`, `resume`, `AgentStatus.Suspended`, ...) are `@Experimental` members. See [Tiers in the Code](api-stability#tiers-in-the-code).
- Rows marked **carved** already live in their target sbt module. Their package names are unchanged, so this is a build-file change for users, not an import rewrite — with one exception, `org.llm4s.extract`, described in the [migration guide](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#slice-1-llm4s-rag-and-llm4s-knowledgegraph).
- `org.llm4s.media` is a new package, not a carve. It consolidates the three overlapping image-format enumerations `llm4s-core` had accumulated, so that `llm4s-image` and `llm4s-speech` carve as pure file moves rather than moves plus a vocabulary change. It is the one part of slice 3 with a source break, described in the [migration guide](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#slice-3-llm4s-media); it is deliberate and taken now rather than after 1.0.
- `org.llm4s.extract` is a new package name, not a rename of an existing one — see [Slice 1](https://github.com/llm4s/llm4s/issues/1128) for why the two extractors were consolidated rather than just moved.
- `org.llm4s.knowledgegraph.graphrag` keeps its package name but ships in `llm4s-rag`, not `llm4s-knowledgegraph`. `GraphRAG` and `vectorstore` referenced each other, which made the two modules inseparable; moving the one file that reaches into `vectorstore` broke the cycle. Package names track the API; module boundaries track the dependency graph, and here they disagree.
- `llm4s-memory` splits in two. `PostgresMemoryStore` was the only file in `agent/memory` that needed a connection pool and a server-side driver, so it ships as `llm4s-memory-postgres`; keeping it with the rest would mean anyone using agent memory at all inherits HikariCP and the Postgres JDBC driver. `llm4s-memory` itself carries only sqlite-jdbc, for the two file-backed stores.
- `org.llm4s.vectorstore.PostgresVectorHelpers` ships in `llm4s-core`, not in `llm4s-rag` with the rest of `org.llm4s.vectorstore`. It is a pure `Array[Float]` ⇄ pgvector-text codec with no JDBC types in it, and it has consumers in two modules that must not depend on each other (`llm4s-rag` and `llm4s-memory-postgres`); the module they share is core. This is the same package-versus-module disagreement as `graphrag`, in the other direction.
- Vertex AI ships in `llm4s-gemini`. It only calls Google's Gemini models, in the same JSON format as the Gemini API, and differs in endpoint and OAuth authentication rather than in dependencies - so bundling costs Gemini-API users nothing, whereas splitting it out after release would be a breaking move. See the [migration guide](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#slice-5-llm4s-gemini).

## What Frozen means

A Frozen module can hold Experimental parts. `llm4s-agent` is the main case: only its core is `@Stable` - `Agent`,
`AgentBuilder`, `AgentResult`, `AgentStatus`, `AgentRun`, `Handoff`, the ids, `RunConfig` and its settings, the
guardrail traits and four simple validators - while the graph runtime, checkpointers, events and streaming,
middleware, tools, human review, delegation, the harness, the run queue and worker (`agent.service`), encryption,
the other guardrails and `org.llm4s.assistant` are `@Experimental`, as are the members of the Stable types that name
them ([#2785](https://github.com/llm4s/llm4s/issues/2785)). That summary is not the source of truth: each public
type's tier is its `@Stable` or `@Experimental` annotation (`org.llm4s.annotation`), shown in the
[Scaladoc](/scaladoc/), and MiMa skips `@Experimental` types ([API Stability](api-stability#tiers-in-the-code)).

- **Source and binary compatible within 1.x.** `mimaPreviousArtifacts` enforces binary compatibility on every Frozen module for all 1.x releases. Between the 0.7.0 baseline and 1.0.0 MiMa already ran, and a frozen API could still be fixed with a CHANGELOG *Breaking changes* line and a migration note; 1.0.0 needed no MiMa filter.
- **A sealed type may gain a case.** The Stable sealed types and enums that the policy lists under [Sealed types that may gain a case](compatibility-policy#sealed-types-that-may-gain-a-case), `ContentPart`, `TraceEvent`, `AgentStatus` and `LLMError`'s hierarchy among them, may gain a case in a minor release, so a match on one needs a default case. Removing or renaming a case is a break.
- **Deprecate before removing.** A Frozen API is only removed after a deprecation cycle, in a major release, never dropped outright in a minor release. (Before 1.0 a wrong API was fixed outright, with no `@deprecated` shim.) See the [Compatibility and Deprecation Policy](compatibility-policy).
- **Beta and Experimental can move faster.** They may change in a minor release, but a migration note ships with the change in the same release's CHANGELOG.

## Scala and JDK support

1.0 targets **Scala 3 only (3.7.1)**. Scala 2.13 support is deferred to post-1.0 and, if it happens, would target the frozen spine (`llm4s-core`, `llm4s-agent`, and the frozen provider modules) rather than the full tree. Calling LLM4S from Scala 2.13 through the TASTy reader is best effort: CI probes it, but it is not a supported configuration and there are no 2.13 artifacts ([the TASTy reader guide](../getting-started/scala-2-13)). The tracing and metrics contracts are part of `llm4s-core`; the observability integration modules are not in the spine. JDK 21 is used in CI; the JDK each artifact needs is below.

See [#1126](https://github.com/llm4s/llm4s/issues/1126) for the reasoning behind the Scala-3-only decision.

**JDK.** The minimum is **JDK 21** for every artifact, and CI runs only JDK 21. This is the one support statement: the README and the other pages link here, and `scripts/check-doc-support.sh` fails CI when a page states another floor. For `llm4s-core` and everything that depends on it, which is every artifact but two, JDK 21 is a hard requirement for the reasons in the table, and every artifact is compiled to JDK 21 bytecode, so an older JDK refuses it at once with `UnsupportedClassVersionError`.

| Artifacts | Minimum JDK | Tested on | Why |
|---|---|---|---|
| `llm4s-agent`, and the modules that depend on it: `llm4s-java-api`, `llm4s-java-rag`, `llm4s-reactor`, `llm4s-kotlin-api`, `llm4s-spring-boot-starter`, `llm4s-effect`, `llm4s-zio`, `llm4s-agent-testkit` | 21 | 21 | `llm4s-agent` depends on Ox, whose jars are compiled for JDK 21 (class-file version 65), and it starts virtual threads (`Thread.ofVirtual`). The Java and Kotlin facades start their own as well: `AgentStream` in `llm4s-java-api`, and `AgentKt`'s stream completion in `llm4s-kotlin-api` ([#1678](https://github.com/llm4s/llm4s/pull/1678)), and `llm4s-agent-testkit`'s `CheckpointerContract` runs its cases on virtual threads |
| `llm4s-core` and every module that depends on it | 21 | 21 | `ToolRegistry` starts a virtual thread (`Thread.ofVirtual`), a JDK 21 API, so `llm4s-core` does not compile against an older JDK |
| `llm4s-provider-testkit` | 21 | 21 | its interruption checks and `LocalProviderTestServer` run on virtual threads ([#1582](https://github.com/llm4s/llm4s/issues/1582)) |
| `llm4s-media`, `llm4s-workspace-shared` | 21 | 21 | neither depends on `llm4s-core` or uses a JDK 21 API, but they are compiled to JDK 21 bytecode like every other artifact, and only JDK 21 is tested |

**Bytecode.** The build pins the bytecode level to the minimum (`Common.javaRelease` in `project/Dependencies.scala`): the Scala compiler gets `-java-output-version 21` and `javac` gets `--release 21`, so every class is class-file version 65 whichever JDK runs the build, and the build cannot use an API newer than JDK 21. The Gradle builds match it: `llm4s-kotlin-api` targets `JvmTarget.JVM_21` with `release 21` for Java, and the [Gradle Java sample](https://github.com/llm4s/llm4s/tree/main/modules/samples/gradle-java) compiles with `release 21`. `scripts/check-doc-support.sh` fails CI when a project or a Gradle build targets another level, and `JavaReleaseSpec` in `llm4s-core`, `llm4s-agent` and `llm4s-java-api` reads the compiled classes' version. Up to 0.5.1 nothing pinned it: the Scala classes were version 52 and only the few Java sources (`@Stable`, `@Experimental`, and `llm4s-java-api`'s enums and value types) were 65, built on JDK 21, so the bytecode did not show the floor.

**Why not JDK 17 for some artifacts** ([#1493](https://github.com/llm4s/llm4s/issues/1493)). A lower floor for a chat-only subset, with Ox made optional or `JAgent` split from `llm4s-java-api`, was considered and rejected: `llm4s-core` itself starts a virtual thread (`ToolRegistry`), the provider modules and `llm4s-java-api` depend on core, and the cancellation contract (interrupts that close a blocking socket read) is defined on JDK 21 virtual threads. A JDK 17 floor would mean a second code path for core and every provider, and a second JDK in CI, for a library whose agent runtime needs 21 regardless.

## Outside 1.0

- **The Quarkus extension** (`quarkus-llm4s`, `modules/quarkus`) is not published and is not part of 1.0: publishing it with each release, in the BOM, is planned for after 1.0 ([#2280](https://github.com/llm4s/llm4s/issues/2280)).
- **No Scala 2.13 builds** (see [Scala and JDK support](#scala-and-jdk-support)).

## Programme status

The modularisation ([#1126](https://github.com/llm4s/llm4s/issues/1126)) is complete. The 0.7.0 baseline was set, and 1.0.0 is released ([#1281](https://github.com/llm4s/llm4s/issues/1281)).
