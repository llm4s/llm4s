# CLAUDE.md - AI Assistant Guide for LLM4S

## Project Overview

**LLM4S** (Large Language Models for Scala) is a framework for building LLM-powered applications in Scala with:
- Multi-provider support (OpenAI, Anthropic, Azure, Ollama, Google Gemini, IBM watsonx.ai)
- Type-safe design with `Result[A]` error handling
- Agent framework with tools, guardrails, handoffs, and memory
- Scala 3 only (3.7.1). Scala 2.13 support is deferred to after 1.0 — see [#1126](https://github.com/llm4s/llm4s/issues/1126)

**Tech Stack:** Scala 3.7.1, JDK 21, SBT, ScalaTest, Cats, uPickle, Docker

## Core Principles

1. **Use `Result[A]` instead of exceptions** - `type Result[+A] = Either[LLMError, A]`
2. **Use `Llm4sConfig` at the app edge** - Never use `sys.env`, `System.getenv`, or `ConfigSource.default` directly in core code; `Llm4sConfig.from(config)` reads a `Config` the app already has
3. **Use type-safe newtypes** - a model id is a `ModelName`, a provider id a `ProviderId`, a section name a `ProviderName`, a base URL a `BaseUrl`, a tool call's id a `ToolCallId`, wherever it crosses a public API. Metrics labels (`MetricsCollector`'s `provider`, `ReliableClient`'s `providerName`) and the Java facade's boundary stay `String`. New newtypes are opaque types (`docs/reference/contributing.md`, "Follow the naming conventions")
4. **Scala 3 idioms are welcome** - `opaque type`, `using` clauses, `enum` and `extension` are all in use. Do not rewrite them to a Scala 2.13-compatible subset; see [#1127](https://github.com/llm4s/llm4s/issues/1127)

## Status

**1.0.0 is released** (2026-11-25; the release run is [#1281](https://github.com/llm4s/llm4s/issues/1281)), and llm4s follows semantic versioning. "Frozen module" below means a module in 1.0 Scope's *Frozen at 1.0* tier (those calling `mimaFrozen` in `build.sbt`): its `@Stable` API is source and binary compatible across 1.x. `sbt mimaReportBinaryIssues` (CI) compares each with the baseline and fails on a binary break to a `@Stable` type; the baseline is 1.0.0 (`mimaBaselineVersion` in `build.sbt`), with no filter. **A `@Stable` API is never broken in 1.x**, in source or binary: no rename, removal, changed signature or new abstract member, and no MiMa filter to excuse one. To replace one, add the new API beside it and deprecate the old with `@deprecated("use <replacement>", since = "<version>")`, a line under the CHANGELOG's *Deprecated* and a migration note; it stays until the next major release. `@Experimental` types, and Beta and Experimental modules, may still change in a minor release, with a CHANGELOG *Breaking changes* line and a migration note and no shim. A patch release changes no API. See the [Compatibility and Deprecation Policy](docs/reference/compatibility-policy.md) and [API Stability](docs/reference/api-stability.md). Coverage floors are in [#1127](https://github.com/llm4s/llm4s/issues/1127); they ratchet upward and are never lowered.

## Architecture rules

**Core is the spine** (`types`, `error`, `config`, `model`, `toolapi`, `context`, `llmconnect`, the `trace`/`metrics` contracts, `util`, `http`, `reliability`, `security`, `syntax`) on upickle, slf4j-api, Typesafe Config, pureconfig and jtokkit only.
- No vendor SDK (`com.anthropic`, `com.azure`, `com.openai`), observability, JDBC, parsing or speech dependency in core. `commonSettings` carries no JDBC driver: declare one per module. The build has no third-party resolvers; think hard before adding one.
- Nothing in core imports `org.llm4s.agent` or `org.llm4s.assistant`. Core's trace specs build `TraceEvent.AgentRunEnded` directly.
- A utility with one consuming module lives in that module, not core. A helper only llm4s modules use is `private[llm4s]`.
- Moving code between modules keeps its `org.llm4s.*` package, and its tests, `reference.conf` keys and `modules/it` suite move with it.

**Providers.** A provider is a `ProviderDescriptor` (or `EmbeddingProviderDescriptor`), never an edit to shared files: list it in an `Llm4sProviderModule` declared in `META-INF/services/org.llm4s.llmconnect.spi.Llm4sProviderModule`, a `class` with a public no-arg constructor, never an `object`. `ProviderRegistry.of` / `.ofModules` / `.withProvider` do explicit registration.
- **Core ships no provider, no provider list and no main services entry.** Never add one back.
- Each provider module proves itself in an `Llm4s<Name>ModuleSpec` built on `llm4s-provider-testkit`'s `ProviderModuleChecks`: discovery, sole supplier, explicit registration, a config-to-client round trip per descriptor, plus `assertModelCallContract` (RFC 0009: the nine cases, `CleanText` always applies) and `assertRefusesForeignConfig` and `assertCredentialBindings` where they apply; an embedding provider that sends HTTP also runs `assertEmbeddingUsesSuppliedHttpClient`.
- A `ProviderConfig` implements `model` (a `ModelName`), `timeouts`, `network`, `apiKeyProvider` and their setters, with no defaults; the loader refuses a `timeouts` or `http` block the config does not take.
- **OpenAI-compatible** (`/chat/completions`): first check whether the generic `openai-compatible` provider covers it with config alone; otherwise a dialect (`OpenAICompatibleDialect`) and descriptor in `modules/openai-compatible`, as Mistral and Cohere are. Never another copy of the client. `OpenAIConfig` lives there; `llm4s-openai` depends on it, never the reverse.
- **Anything else**: `modules/providers/<name>`, artifact `llm4s-<name>`, depending only on core. `modules/providers/voyage` is the template, `modules/ollama` the chat plus embeddings example.
- A streamed tool call's continuation deltas carry only `index`; a client must give each its call's id (`OpenAICompatibleClient.StreamToolCalls`), because `StreamingAccumulator` keys calls by id.
- Vendor model rules live in the vendor's module, layered on with `RequestTransformer.adjusted` (`OpenAIModelRules`). The provider-author SPI is public: `docs/guide/writing-a-provider.md`.
- An `openai` client's API (Chat Completions or Responses) is chosen by `OpenAIApiRouting` from the model registry's `mode` and `supported_endpoints`; never a model list in `llm4s-openai`. A model-data refresh that moves a model fails `OpenAIApiRoutingGoldenSpec`; llm4s's own corrections go in `llm4s_model_overrides.json` as patch entries.
- A field only some providers read is that provider's declared extra, never a field of `NamedProviderConfig`. `BuiltinKeys` is `provider`, `model`, `baseUrl`, `apiKey`, `apiKeyFile`, `headers`, `timeouts`, `auth` and `http`.
- Core tests never use a real provider: use `org.llm4s.testutil.FixtureChatProvider` (id `fixturechat`) and `FixtureEmbeddingProvider` (id `fixtureembedding`), registered by core's **test** `META-INF/services` and visible to every module depending on `core % "test->test"`.
- Test-only dependencies stay test-only: `ragCore` on `openai`, `image` on `observability-prometheus`.

**Tracing and metrics.** Core keeps only the contract (`Tracing`, `TraceEvent`, `TracingComposer`, `TracingMode` = `Console` | `NoOp` | `Named`, `TracingSettings(mode, extras)`, `MetricsCollector`) and registers no backend. A backend is an `org.llm4s.trace.spi.TracingBackend` (`class`, in `META-INF/services`) that parses its own `llm4s.tracing.<mode>` block from `TracingSettings.extras`. Its module ships that block, the services entry and a `<Name>TracingBackendSpec`. Never add a `TracingMode` case object, a backend field on `TracingSettings` or a backend's `reference.conf` block to core.

**Other placement rules.**
- `llm4s-agent-tools` depends on core only, never on the agent runtime.
- `org.llm4s.media` has no I/O, no content sniffing and no third-party dependency.
- `org.llm4s.vectorstore.PostgresVectorHelpers` stays in core because `llm4s-rag` and `llm4s-memory-postgres` must not depend on each other.

## API rules (frozen modules)

- No speculative public types: public is a promise for the whole of 1.x. A `@Stable` member is removed only in a major release, after a release that deprecated it (Status, above); an `@Experimental` one is deleted outright, with a migration note.
- A new top-level public type needs `@Stable` (or `@Experimental` for Beta) from `org.llm4s.annotation`; `sbt stabilityTierCheck` enforces it. A companion object is covered by its class.
- Public signatures expose no third-party type (fansi, cats type classes) and no implicit that a wildcard import would pull in.
- **Growth-prone data types** (`CompletionOptions`, `Completion`, `StreamedChunk`, `TokenUsage`, `ModelCapabilities`, `ModelMetadata`, `ProviderConfigSpec`, `EmbeddingConfigSpec`, `ProviderFeatures`, `NamedProviderConfig`, `ReliabilityConfig`, `CircuitBreakerConfig`, `RateLimitConfig`, `ContextConfig`, and any new one that may grow) are `final case class X private (...)` with a companion `apply` carrying the defaults and `with*` setters (an `Option` field's setter takes the value or an `Option`). `.copy` is private and stays private.
  - To add a field: add it to the constructor and, with a default, to `apply`; add `withX`; and keep the previous `apply` as an overload without defaults that forwards, because 1.x keeps its signature (MiMa fails without it). Also add the type to `PositionalPatternsGainFields`'s current-arity table (`modules/scalafix-rules`) and a line in the migration guide.
  - A type with an upickle `macroRW` keeps its constructor defaults, because the reader fills missing keys from them.
  - The provider SPI's context and option types (`ProviderConfigContext`, `ProviderBuildContext`, `EmbeddingConfigContext`, `EmbeddingBuildContext`, `EmbeddingClientOptions`, `EmbeddingProviderSection`) and `ContextLimits` follow the same pattern.
- **Stored JSON never changes by accident.** A change to a type inside stored messages, checkpoints, durable events or the exchange log pins the wire format with a test written against the old code first.
- `org.llm4s.context`: token counting is `@Stable`, the compression pipeline `@Experimental`. Core maps no model to a tokenizer (`OpenAITokenizers` is in `llm4s-openai`). Multimodal embedding (`MultimodalEmbeddingProvider`, `MultimediaEmbeddingRequest`, `EmbeddingVector`) is in `llm4s-rag`; `EmbeddingProvider` is text only.
- **Durations are `FiniteDuration`, points in time `Instant`.** Never a raw `Int`/`Long` with the unit in its name (`timeoutMs`), and never a plain `Duration`, which admits `Duration.Inf`.
  - Wire formats keep their units: convert at the boundary (`.toMillis`; `DurationJson.millisRW` or `WireDurations` for a `macroRW`, with `@upickle.implicits.key` pinning a renamed field).
  - Round up with `DurationRounding` where an API reads `0` as "no timeout".
  - `s"${d}ms"` prints `150 millisecondsms`: use `d.toMillis`.

## Adding a module

Each step below is easy to miss. CI checks steps 1, 3 and 5; a miss in the others can go unnoticed.
1. Add a coverage floor (or an explicit disabled policy), a codecov flag and a CI upload in the same commit. CI runs a
   module's tests only in its coverage leg, or, with no floor, in the `test` job's `TEST_MODULES`; `scripts/check-coverage-legs.sh` fails a module in neither.
2. Add a migration note in the CHANGELOG and docs.
3. Add a published module to the `docs` project's `dependsOn` and source list in `build.sbt`, or its Scaladoc is never generated; `sbt docsSourcesCheck` fails without it.
4. Register it in `hooks/pre-commit`.
5. If it has an integration suite that needs a database, container, model server or API key, put the suite in `modules/it` with exactly one tier tag from `org.llm4s.it.tags`; `sbt it/itTierCheck` enforces this. A store that needs none, such as SQLite, runs its suites in its own module.
6. A provider module also goes into the root aggregate, `samples`, `it`, and `configPolicy` if it has chat providers.

## Repository Structure

```
llm4s/
├── modules/
│   ├── core/                  # Core library (published)
│   ├── rag/                   # llm4s-rag: no code, depends on rag-core and every module split out of it (published)
│   ├── rag-core/              # llm4s-rag-core: RAG, vector stores, chunking, reranking, extraction (published)
│   ├── rag-documents/         # llm4s-rag-documents: TikaDocumentExtractor, with Tika, POI and PDFBox (published)
│   ├── rag-s3/                # llm4s-rag-s3: S3Loader and S3DocumentSource, with the AWS SDK (published)
│   ├── eval/                  # llm4s-eval: evaluation over datasets; org.llm4s.eval.dataset (Beta), DatasetFile, DatasetVersion (published, experimental)
│   ├── rag-loader-api/        # llm4s-rag-loader-api: SourceConnector, DocumentSource; core only, what a connector depends on (published, experimental)
│   ├── rag-loader-testkit/    # SourceConnectorContract: the suite every connector must pass (published, experimental)
│   ├── rag-testkit/           # VectorStoreContract, KeywordIndexContract: the suites every store must pass (published)
│   ├── vectorstore-chroma/    # ChromaVectorStore over Chroma REST API v2, via Llm4sHttpClient (published)
│   ├── vectorstore-elasticsearch/ # ElasticsearchVectorStore and OpenSearchVectorStore over their REST APIs (published)
│   ├── vectorstore-redis/     # RedisVectorStore over Redis Query Engine or valkey-search, via Jedis (published)
│   ├── vectorstore-skunk/     # llm4s-vectorstore-skunk: SkunkVectorStore, non-blocking pgvector (published, experimental)
│   ├── knowledgegraph/        # Knowledge graph model, storage, query (published)
│   ├── memory/                # Agent memory: managers, in-memory + SQLite stores (published)
│   ├── memory-postgres/       # Agent memory: Postgres/pgvector store (published)
│   ├── memory-testkit/        # MemoryStoreContract, TransactionalMemoryStoreContract: the suites every store must pass (published)
│   ├── mcp/                   # Model Context Protocol client, server, transports (published)
│   ├── media/                 # Shared media vocabulary: MediaType, MediaCategory (published)
│   ├── image/                 # Image generation and vision/processing clients (published)
│   ├── speech/                # Speech-to-text and text-to-speech (published)
│   ├── ollama/                # Ollama chat + embedding provider (published)
│   ├── gemini/                # Gemini API + Vertex AI chat providers (published)
│   ├── anthropic/             # Anthropic Claude chat provider + Anthropic SDK (published)
│   ├── openai/                # OpenAI, Azure, Requesty chat + OpenAI embeddings + openai-java SDK (published)
│   ├── openai-compatible/     # One SDK-free chat-completions client: DeepSeek, Z.ai, OpenRouter, Mistral, Cohere, xAI, generic (published)
│   ├── providers/             # Community provider modules, one `llm4s-<name>` each (published)
│   │   ├── voyage/            # Voyage AI embedding provider
│   │   ├── bedrock/           # AWS Bedrock chat (Converse, ConverseStream) + embedding provider (Titan V2, Cohere) + AWS SDK bedrockruntime
│   │   ├── jina/              # Jina AI embedding provider (typed JinaTask)
│   │   ├── jev/               # Jev decision client (TypeSafe System One: typed Noul/Choice/Score questions); not an LLMClient
│   │   ├── cohere/            # Cohere embedding provider, native /v2/embed (typed CohereInputType)
│   │   ├── watsonx/           # IBM watsonx.ai chat provider (Beta; never run against the live service)
│   │   ├── perplexity/        # Perplexity Agent API chat provider: /v1/agent, web search, citations (Beta)
│   │   ├── jlama/             # llm4s-jlama: a local model run in-process by Jlama, on the JDK Vector API (Experimental)
│   │   └── azure-identity/    # llm4s-azure-identity: keyless Azure OpenAI via Microsoft Entra ID (azure-identity SDK; Experimental)
│   ├── secrets-vault/         # VaultApiKeyProvider: an API key read from HashiCorp Vault's KV engine over HTTP, no SDK (published)
│   ├── secrets-aws/           # AwsSecretsManagerApiKeyProvider: an API key read from AWS Secrets Manager, SigV4, no SDK (published)
│   ├── spiffe/                # llm4s-spiffe: JWT-SVIDs from the SPIFFE Workload API for workload identity (published, experimental)
│   ├── provider-testkit/      # Checks for a provider module's Llm4s<Name>ModuleSpec, for external authors too (published)
│   ├── schema-derivation/     # SchemaOf: a JSON schema derived from a case class (`derives`), for completeStructured (published, experimental)
│   ├── schema-iron/           # SchemaOf and ReadWriter for Iron refinement types: bounds in the derived schema (published, experimental)
│   ├── prompt/                # prompt"..."/system"..." interpolators: compile-time Promptable, Untrusted fencing (published, experimental)
│   ├── testkit/               # llm4s-testkit: scriptable fake LLMClient for users' own tests (published)
│   ├── sttp/                  # llm4s-sttp: SttpLlm4sHttpClient, provider HTTP over a caller's sttp 4 backend (published)
│   ├── capabilities/          # llm4s-capabilities: Capable[Vision & Tools], capability-typed clients (published, experimental)
│   ├── observability/         # Langfuse tracing backend, trace collector/model/store, CostTracker (published)
│   ├── observability-prometheus/ # Prometheus MetricsCollector + /metrics endpoint + Prometheus client (published)
│   ├── observability-micrometer/ # Micrometer MetricsCollector writing into a MeterRegistry (published)
│   ├── agent/                 # Agent runtime: Agent, graph runtime, guardrails, handoffs, streaming; assistant (published)
│   ├── agent-tools/           # Built-in tools: core utilities, filesystem, HTTP, shell, web search (published)
│   ├── tapir/                 # llm4s-tapir: tapir endpoints as tools, schemas derived from the endpoints (published)
│   ├── agent-testkit/         # CheckpointerContract, LongTermStoreContract: the suites every store must pass (published)
│   ├── agent-checkpoint-sqlite/ # SqliteCheckpointer: the first durable Checkpointer, one SQLite file (published)
│   ├── agent-checkpoint-postgres/ # PostgresCheckpointer: threads, run queue and LongTermStore shared across machines (published)
│   ├── agent-memory/          # SemanticMemoryMiddleware: per-tenant recall and replay-safe recording on llm4s-memory (published)
│   ├── agent-a2a/             # A2aServer: an agent over A2A (Agent2Agent) 1.0 JSON-RPC, transport-free; A2aClient calls a remote one, A2aTool offers it as a tool (published, experimental)
│   ├── agent-agui/            # llm4s-agent-agui: AG-UI protocol support, a run's events as AG-UI events and SSE frames (published, experimental)
│   ├── bom/                   # llm4s-bom: POM-only bill of materials pinning every published artifact, generated (published)
│   ├── llm4s-effect/          # cats-effect IO / fs2 wrappers over LLMClient and Agent (published)
│   ├── llm4s-zio/             # ZIO 2 / ZIO Streams wrappers over LLMClient and Agent (published)
│   ├── zio-http/              # llm4s-zio-http: mountable ZIO HTTP routes for a chat completion and a streamed one (published, experimental)
│   ├── llm4s-pekko/           # Apache Pekko Streams Sources over LLMClient.streamComplete and Agent runs (published)
│   ├── llm4s-ox/              # Ox direct style: a streamed reply as a Flow, parComplete, raceProviders, RetrySchedule (published)
│   ├── java-api/              # Java facade over the client and agent (published)
│   ├── java-rag/              # Java facade for RAG over llm4s-rag: JRag (published)
│   ├── reactor/               # Reactor Flux over the Java facade's streamed reply: Streams.toFlux (published)
│   ├── spring-boot-starter/   # Spring Boot auto-configuration on java-api (published)
│   ├── spring-ai/             # Spring AI interop: llm4s as ChatModel/EmbeddingModel, a ChatModel as LLMClient (published, experimental)
│   ├── quarkus/               # quarkus-llm4s: Quarkus extension, a separate Maven build (unpublished; not part of 1.0)
│   ├── kotlin-api/            # Kotlin coroutine API: a separate Gradle build, published from 0.6.0
│   │   ├── ktor/              # llm4s-ktor: Ktor 3 server plugin and SSE route helpers (published, experimental)
│   │   └── ktor-sample/       # Sample Ktor app using llm4s-ktor (unpublished)
│   ├── samples/               # Usage examples
│   ├── examples-http/         # Reference apps serving an agent over HTTP: http4s, ZIO HTTP (unpublished)
│   ├── deploy-service/        # /health, /llm-check and an example agent service (run queue, worker, SSE) + image (unpublished)
│   ├── workspace/             # Containerized execution
│   ├── doctor/                # llm4s-doctor: DoctorCli setup checker, run on the application's own classpath (published)
│   ├── repl/                  # llm4s-repl: ask, extract, chat() helpers for the REPL, worksheets and scripts (published, experimental)
│   ├── config-policy/         # Config policy checks + CLI
│   ├── knowledgegraph-neo4j/  # Neo4j graph store
│   ├── knowledgegraph-postgres/ # PostgresGraphStore: a durable GraphStore on plain Postgres, beside the vectors (published)
│   ├── trace-opentelemetry/   # OpenTelemetry tracing backend, `llm4s-observability-otel` (published)
│   ├── benchmarks/            # JMH benchmarks
│   ├── benchmarks-comparative/ # llm4s vs LangChain4j and Spring AI on a mock server; outside the aggregate (unpublished)
│   ├── docs/                  # Unified Scaladoc of the published modules: the `docs` project, its rootdoc.md (not published)
│   ├── scalafix-rules/        # Scalafix rules migrating user code across breaking changes (a scalac 2.13 build-tool module; unpublished)
│   ├── gradle-demo/           # Gradle consumer of llm4s, kept buildable (not published)
│   └── it/                    # Integration tests
├── docs/                # Documentation
├── site/                # Docs site v2 (Starlight, #3770): convert/ turns docs/ at a git ref into its content; never edit the output
├── project/             # SBT config
└── build.sbt
```

**Key paths in `modules/core/src/main/scala/org/llm4s/`:**
- `types/` - Result type, newtypes
- `config/` - Llm4sConfig + typed loaders
- `llmconnect/` - LLM client and providers
- `toolapi/` - Tool calling API (the built-in tools are in `modules/agent-tools`)
- `trace/` - Tracing contract: `Tracing`, `TraceEvent`, `TracingMode`, the `TracingBackend` SPI,
  Console/NoOp (backends live in `modules/observability` and `modules/trace-opentelemetry`)

The agent runtime (`org.llm4s.agent`, `org.llm4s.assistant`) is in `modules/agent/src/main/scala/org/llm4s/`.

## Common Commands

```bash
sbt buildAll           # Clean, compile, test
sbt test               # Run tests: incremental under sbt 2 (only what changed); CI and testFull run every suite
sbt testFull           # Run every suite, whatever changed
sbt scalafmtAll        # Format code
sbt cov                # Run coverage
sbt frozenDependencyCheck # no frozen module resolves a parsing, speech, cloud-storage, database, backend or foreign-SDK dependency
sbt testIntegration    # modules/it @Docker tier (Postgres/pgvector, Qdrant, Neo4j)
sbt testWorkspace      # modules/it @Workspace tier (needs a built workspace-runner image)
sbt testOllama         # modules/it @Ollama tier
sbt testSmoke          # modules/it @Cloud tier (live API keys)
sbt testPerformance    # tests tagged PerformanceTest (LinearTime scaling checks), in core, agent and rag-core; sbt test and coverage leave them out
sbt testPlatform       # only the platform-sensitive tests (project/PlatformTests.scala): what CI's Windows job runs
sbt it/itTierCheck     # every suite in modules/it must declare exactly one tier
sbt stabilityTierCheck # every top-level public type of a frozen module is @Stable or @Experimental
sbt generateCiGraph    # rewrite .github/ci-graph.json, the project graph CI selects tests from; Quick Checks fails when stale
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

## Reading files and output efficiently

Every token read stays in context for the rest of the session, so read narrowly.
- **Locate, then read a range.** `grep -n` first, then `sed -n 'a,bp'` or Read with `offset`/`limit`. Never print all of `CHANGELOG.md`, `build.sbt`, a page under `docs/migrations/` or a design document.
- **Don't re-read** a file already read in this session unless it has changed since. Keep the line numbers from the first read.
- **Changelog: write a fragment, never edit CHANGELOG.md.** An entry is its own file, `changelog.d/<area>/<issue>.md`, so PRs in one area never conflict; the release folds them into `[Unreleased]` (`scripts/changelog-fragments.sh assemble`). The format is in `changelog.d/README.md`. Never read CHANGELOG.md whole.
  - Areas (18, the release sections' headings; the table in `changelog.d/README.md`): `core`, `capabilities`, `providers`, `observability`, `agent-runtime`, `agent-harness`, `memory`, `tools`, `mcp`, `embeddings-rag`, `speech-image`, `configuration`, `java-kotlin`, `streaming-integrations`, `security`, `testkits`, `docs`, `build-tooling`. The file holds the entry as it will read: `- **Added**` / `**Changed**` / `**Removed**` / `**Fixed**`, a continuation line indented two spaces, linking `[#N](https://github.com/llm4s/llm4s/issues/N)`. A breaking change adds front matter `breaking: <line>` that links its `docs/reference/migration.md#...` entry; the note itself goes on the next release's page under `docs/migrations/` (`1-1-to-1-2.md`), its entry in `migration.md` (`changelog.d/README.md`).
  - An entry is 1-2 lines (at most 900 characters): the user-visible change plus the issue and design-record links; relative links are from the repository root. Detail goes in the design records and the release's page under `docs/migrations/`.
  - A fix or follow-up to something not yet released edits that issue's fragment, or its entry already under `[Unreleased]` (`grep -rn '#N\b' changelog.d CHANGELOG.md`), or adds nothing. It never adds a new entry.
  - `scripts/changelog-fragments.sh check` (Quick Checks, `scripts/check-docs.sh`) fails a malformed fragment.
- **Typed agent runtime design:** `docs/design/typed-agent-runtime-design.md` holds the model and roadmap, with one file per slice (§4.2 onwards) under `docs/design/typed-agent-runtime/`. Open only the § you need.
- **Filter command output at the source:**
  - sbt: `... 2>&1 | tail -40`, or `grep -E '\[error\]|\*\*\* FAILED|Tests: |Failed tests'`.
  - gh: `gh pr view N --json title,state,mergeable,statusCheckRollup`, `gh run view ID --log-failed | tail -80`.
  - git: `git diff --stat` before any full diff, then diff file by file.
- **Docs changes:** run `scripts/check-docs.sh` before pushing; it runs every doc check of Quick Checks that needs no sbt (`--model FILE` adds the build-model ones, `--online` the cited issues' states).
  - Every page has a 50 to 170 character `description`. A page that says something is not done yet links its issue and lists it in `cites_open_issues`; the PR that closes the issue updates every such page.
  - A spec that copies a page's code marks the copy `// guide-block` ... `// end-guide-block`; `GuideMirror` fails it when the page drifts. A `skip.txt` `with` entry may declare stand-ins (`val x: T = ???`).
  - `modules/samples/notebooks/*.ipynb` import the latest published release and stay on its API.
- **A large output saved to a file:** `grep` or `tail` it. Never Read the whole file back.
- **Subagents get this file automatically.** Don't tell them to read CLAUDE.md; point them at the section, issue or files they need.

## Commits

**Every commit needs a `Signed-off-by` trailer** - commit with `git commit -s`. This is the
[Developer Certificate of Origin](https://developercertificate.org/): the trailer certifies the
committer has the right to submit the code under the project's MIT licence, so it must name a
real person and cannot be added on someone else's behalf. `.github/workflows/dco.yml` and the DCO
app both check it, and both fail the PR over a single commit that lacks it - including a commit
appended to a branch whose earlier commits have it.

Fixing an unsigned commit rewrites history, so it costs a force-push: `git commit --amend -s`
for the most recent one, `git rebase --signoff main` for a branch of them, then
`git push --force-with-lease`. Signing as you go is cheaper than either. See
[CONTRIBUTING.md](CONTRIBUTING.md#developer-certificate-of-origin-dco).

**Iterate on a draft PR.** CI tests nothing on a draft (its `All Tests Pass` fails) and everything when it is
marked ready; a push to a ready PR cancels its run and starts another, inside a 20-job concurrency limit shared
with every other PR (19 of 40 runs were cancelled that way, #3178). Open with `gh pr create --draft`, push fixes
in one batch, then `gh pr ready`.

## Configuration and Environment Variables

**Nothing in the library reads `LLM_MODEL`** (removed with legacy single-provider loading in #903).
Chat providers are named sections in the application's `application.conf`;
`llm4s.defaultProvider` names the default that `Llm4sConfig.defaultProvider()` loads
(`llm4s.default-provider` in Spring and Quarkus properties).
**Credentials belong to a vendor, keyed by provider id; clients belong to a use.** A client's key
is its own `apiKey` (chat section `llm4s.providers.<name>`, embeddings block
`llm4s.embeddings.<id>`, reranker `llm4s.rerank.cohere`), else `llm4s.credentials.<id>.apiKey`,
which each provider module's own `reference.conf` binds to the vendor's conventional variable,
else an error naming both. So with `OPENAI_API_KEY` set a section needs only `provider` and
`model`:

```hocon
# src/main/resources/application.conf
llm4s {
  defaultProvider = "openai-main"     # the default: the name of a section below

  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

- Precedence: `-D` system properties > `application.conf` > each module's `reference.conf`.
  Environment variables are read only through `${?VAR}`.
- The fallback is generic, by canonical provider id (aliases such as `google` use `gemini`'s),
  inside `org.llm4s.config` (`SharedCredentials`); the reranker's is `RerankerConfigLoader` in
  `llm4s-rag`. A provider module declares the variable(s) it binds as `apiKeyEnv` on its
  `ProviderConfigSpec` / `EmbeddingConfigSpec`, used only in the missing-key message; never
  hard-code a variable name in core. `credentials` holds `apiKey` only. The source path is
  logged at INFO, never the value. No block for `openai-compatible` (no vendor), `ollama` (no
  key) or `vertexai` (OAuth2). A section for a second account sets its own `apiKey`; the
  config-policy `prod` preset flags sections that do not (`ownApiKey`).
- **Only the section being loaded is validated** (`ProviderSections.validated`): a section with
  no key available, or whose provider module is absent, fails only a load of that section.
  `Llm4sConfig.providerConfigs()` loads every section and reports each one's error separately, as a
  `Left` under its name; `providers()`, which fails if any section is invalid, is `private[llm4s]`.
- Samples: `modules/samples/src/main/resources/application.conf` defaults to `ollama-local`
  (model `llama3:latest` - `ollama pull llama3` first, or set `OLLAMA_MODEL`) and
  binds `LLM4S_PROVIDER` (to `llm4s.defaultProvider`), `OLLAMA_MODEL` and `OLLAMA_BASE_URL` - the
  samples' bindings, not the library's. Add other sections in the git-ignored `application.local.conf` beside it.
- Things that read `LLM_MODEL` themselves: the chat-tui sample (`ChatTuiConfig`) and the
  config-policy env check (`EnvCheckPolicies`). The `modules/it` `@Cloud` smoke suites read their
  API keys directly.
- `DocumentedProviderConfigSpec` (`modules/openai`) loads the documented config; keep the docs and
  it in step.

Variables that *are* bound by some module's `reference.conf`:

```bash
# Tracing mode (llm4s-core): console (default), none, or a TracingBackend's mode from its module
TRACING_MODE=langfuse                # langfuse (llm4s-observability), opentelemetry | otel | file (llm4s-observability-otel)
# Langfuse (llm4s-observability) -> llm4s.tracing.langfuse.*; also LANGFUSE_URL, _ENV, _RELEASE, _VERSION
LANGFUSE_PUBLIC_KEY=pk-lf-...
LANGFUSE_SECRET_KEY=sk-lf-...
# OpenTelemetry (llm4s-observability-otel) -> llm4s.tracing.opentelemetry.*
OTEL_SERVICE_NAME=llm4s-agent        # OTLP headers: llm4s.tracing.opentelemetry.headers, not OTEL_EXPORTER_OTLP_HEADERS
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317
# File (llm4s-observability-otel) -> llm4s.tracing.file.*; also OTEL_SERVICE_NAME and the GenAI capture-content variable
LLM4S_TRACE_DIR=./llm4s-traces       # one <trace-id>.jsonl per placed trace, OTLP JSON Lines

# Vendor keys -> llm4s.credentials.<id>.apiKey (chat sections, embeddings and the reranker share them)
OPENAI_API_KEY=sk-...                # llm4s-openai (openai); also REQUESTY_API_KEY, AZURE_OPENAI_API_KEY
ANTHROPIC_API_KEY=sk-ant-...         # llm4s-anthropic
GOOGLE_API_KEY=...                   # llm4s-gemini (gemini); GEMINI_API_KEY when GOOGLE_API_KEY is unset
DEEPSEEK_API_KEY=...                 # llm4s-openai-compatible; also ZAI_API_KEY, OPENROUTER_API_KEY, MISTRAL_API_KEY, XAI_API_KEY
COHERE_API_KEY=...                   # llm4s-openai-compatible, llm4s-rag and llm4s-cohere (Cohere chat, reranker, embeddings)
VOYAGE_API_KEY=pa-...                # llm4s-voyage
PERPLEXITY_API_KEY=...               # llm4s-perplexity (the Agent API)
TYPESAFE_API_KEY=...                 # llm4s-jev (Jev decision client, not a provider) -> llm4s.credentials.typesafe.apiKey

# Embeddings (llm4s-core selects; each provider module binds its own block)
EMBEDDING_MODEL=openai/text-embedding-3-small  # provider/model
# OPENAI_EMBEDDING_BASE_URL / VOYAGE_EMBEDDING_BASE_URL / OLLAMA_EMBEDDING_BASE_URL override base URLs

# Speech (llm4s-speech): cloud TTS/STT, "provider/model" like EMBEDDING_MODEL
SPEECH_TTS_MODEL=openai/tts-1                  # or openai/tts-1-hd, elevenlabs/<voice-id>, azure/<voice-name>
SPEECH_STT_MODEL=openai/whisper-1              # or azure/en-US
# SPEECH_TTS_VOICE=alloy                       # optional voice override
# Credentials, only for the selected provider: OPENAI_API_KEY, ELEVENLABS_API_KEY,
# AZURE_SPEECH_KEY + AZURE_SPEECH_REGION (see modules/speech reference.conf, docs/guide/speech.md)
```

The full list is in `docs/getting-started/configuration.md#environment-variables-llm4s-reads`.

## Code Conventions

### Error Handling

```scala
// GOOD - Return Result
def loadProviderConfig(): Result[ProviderConfig] = Llm4sConfig.defaultProvider()

// BAD - Don't throw
def parseConfig(): Config = throw new RuntimeException()

// Convert Try to Result
import org.llm4s.syntax.toResult
Try("123".toInt).toResult
```

### Configuration

```scala
// GOOD - the section llm4s.defaultProvider names, from application.conf
val provider: Result[ProviderConfig] = Llm4sConfig.defaultProvider()
// or a specific named section:
val named: Result[ProviderConfig] = Llm4sConfig.provider(ProviderName("openai-main"))

// BAD - llm4s-openai already binds OPENAI_API_KEY to llm4s.credentials.openai.apiKey
val apiKey = sys.env.get("OPENAI_API_KEY")
```

### Naming

- Types: `PascalCase` (`LLMClient`, `Completion`)
- Values/functions: `camelCase` (`apiKey`, `createClient`)
- Constants: `PascalCase` (`DefaultTimeout`); an external identifier keeps its spelling (`TokenizerId.CL100K_BASE`)
- Factories, sum types and accessors: see `docs/reference/contributing.md`, "Follow the naming conventions"

### Scalafix Rules

**Banned patterns** (enforced via `.scalafix.conf`):
- `ConfigFactory.load()`, `sys.env()`, `System.getenv()` - use `Llm4sConfig` in app/test code
- `try/catch/finally` outside a `// scalafix:off` region - use `Result`
- Infix operators - use `list.map(f)` not `list map f`

## Agent Framework

### Basic Agent Usage

An `Agent` is built once, with its tools, guardrails, handoffs and middleware, and run by `ThreadId`.

```scala
for {
  providerConfig  <- Llm4sConfig.defaultProvider()   // the section llm4s.defaultProvider names
  registryService <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registryService
  client <- LLMConnect.getClient(providerConfig)
  tools  <- ToolRegistry.of(Seq(myTool))             // ToolRegistry is a trait
  agent  <- Agent.builder("assistant", client)       // the id is an AgentId
              .withTools(tools)                      // a typed ToolSet goes to withToolSet
              .withSystemPrompt("You are a helpful assistant")
              .build()
  result <- agent.run("Query here")                  // Result[AgentResult]
} yield result.answer                                // Some(answer) when status is Completed
```

`AgentResult` carries `threadId`, `runId`, `activeAgent`, `status`, `messages` and `usage`.
`AgentStatus` is `Completed(answer)`, `Truncated(partialAnswer)`, `Blocked(guardrail, reason)` (`reason` an
`Option[String]`, never stored), `StepLimitReached`, `TokenLimitReached` or `Suspended(suspension)` (a `Suspension`: approvals, questions, breakpoints, delegated); a guardrail block is an outcome, not a `Left`. Provider, tool and
middleware failures are `Left(GraphError...)`. `agent.start(...)` returns an `AgentRun` with
`await()` and `cancel()`; `recover(threadId)` and `resume(threadId, answers)` continue a thread
that failed or suspended.

### Multi-Turn Conversations

```scala
for {
  result1 <- agent.run("First query")
  result2 <- agent.continueConversation(result1, "Follow-up")   // same thread: run(result1.threadId, ...)
} yield result2
```

To restore a saved conversation, `agent.run(ThreadId("saved-1"), query, RunConfig(), history = saved)`
imports the messages into a new thread (no system messages in `history`).

### Built-in Tools

In `llm4s-agent-tools` (`modules/agent-tools`), which depends on core only - not on the agent
runtime. Search tool config comes from `ToolsConfigLoader.load*SearchTool()`.

```scala
import org.llm4s.toolapi.builtin.BuiltinTools

// each returns Result[Seq[ToolFunction[_]]]
BuiltinTools.coreSafe          // DateTime, Calculator, UUID, JSON
BuiltinTools.withHttpSafe()    // + read-only HTTP (web search is configured separately)
BuiltinTools.withFilesSafe()   // + read-only file access
BuiltinTools.developmentSafe() // All tools (use with caution)
```

### Guardrails

Guardrails are set on the agent's builder, not per-run arguments.

```scala
import org.llm4s.agent.guardrails.builtin._

val agent = Agent.builder("assistant", client)
  .withInputGuardrails(LengthCheck(1, 10000), ProfanityFilter())
  .withOutputGuardrails(JSONValidator())
  .build()
```

Builder guardrails sit innermost, in Scala and in the Java facade. Input guardrails run at admission
(`AgentMiddleware.admit`): before the query is stored for `run`, `start` and `stream`. For a run queue the
worker runs them before the turn's first checkpoint; a submitter that queues
`agent.admit(threadId, query).map(QueuedInput.admitted)` keeps a refused or rewritten query out of the queue too, and
only that kind is trusted as admitted. A block ends the run
`AgentStatus.Blocked(guardrail, reason)`; an output block replaces the stored answer with a refusal.
`withMiddleware(new GuardrailMiddleware(...))` is the `@Experimental` route for custom placement. `new ContextWindowMiddleware(config)` prunes what is sent to the model, never
what the thread stores.

Built-in guardrails:
- **Simple validators**: `LengthCheck`, `ProfanityFilter`, `JSONValidator`, `RegexValidator`, `ToneValidator`
- **LLM-as-Judge**: `LLMSafetyGuardrail`, `LLMFactualityGuardrail`, `LLMQualityGuardrail`, `LLMToneGuardrail`
- **Composition**: `CompositeGuardrail.all()`, `CompositeGuardrail.any()`, `CompositeGuardrail.sequential()`

### Handoffs

Handoffs are routes inside one graph, by agent id; the handoff id must equal the target builder's id.

```scala
import org.llm4s.agent.Handoff

val physics = Agent.builder("physics", client).withSystemPrompt("You are a physicist")
val agent = Agent.builder("triage", client)
  .withHandoffs(Handoff.to("physics", physics, "Physics expertise required"))
  .build()
// A cycle back to the root: physics.withHandoffs(Handoff.toId("triage", "Not a physics question"))
```

A handoff must be the only tool call in its message. Use handoffs for simple 2-3 agent
delegation. Use a graph (`GraphBuilder`; the `multi-agent-graph` cookbook recipe) for complex parallel workflows.

### Memory

```scala
import org.llm4s.agent.memory._

val manager = SimpleMemoryManager.empty
for {
  m1 <- manager.recordUserFact("Prefers Scala", Some("user-1"), Some(0.9))
  context <- m1.getRelevantContext("Tell me about Scala")
} yield context
```

### Reasoning Modes

```scala
val options = CompletionOptions()
  .withReasoning(ReasoningEffort.High)  // Minimal, Low, Medium, High, XHigh, Max
  .withMaxTokens(4096)

client.complete(conversation, options)
```

### Streaming Events

`AgentBuilder.withStreaming()` streams the model's answer; `agent.stream(threadId, query)(listener)`
delivers every event of the turn as a `StreamEvent`, matched with `AgentEvents` (`TextDelta`,
`ToolCallStarted`, `ToolExecuted`, `ModelCallCompleted`, ...). Durable events carry no message
content (content is live-only), except that `TaskFailed` and `RunFailed` store an error message as given, so an
error that quotes content reaches the log (`docs/guide/agents/streaming.md`, Limits). `AgentRun.subscribe` is run-scoped; `AgentIO.stream`/`AgentZ.stream`
wrap it as fs2/ZIO streams. Tracing ends each run with `TraceEvent.AgentRunEnded` (#1329).

## Testing

```scala
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MySpec extends AnyFlatSpec with Matchers {
  "Component" should "return success" in {
    MyComponent.process("valid") shouldBe Right(expected)
  }
}
```

**Best practices:** Deterministic, fast (use mocks), isolated, target 80%+ coverage.

A test that measures how cost grows with input size (`LinearTime.assertLinear`, or any timing
ratio) is tagged `taggedAs(PerformanceTest)` (`org.llm4s.testutil`). `sbt test` and the coverage
run exclude the tag - growth is platform-independent, so Windows and coverage instrumentation only
multiplied its cost - and `sbt testPerformance` runs it (CI's ubuntu `Performance tests` job and a
nightly run), only in the modules `performanceTestProjects` in `build.sbt` lists: a module whose
tests start using the tag joins that list (`scripts/check-performance-tests.sh` fails otherwise). Leave one untagged guard per spec: a single ~1 MB worst-case input under
`LinearTime.timed(label, hangGuard)`, generous enough never to flake, so `sbt test` still fails
on a catastrophic (quadratic) regression.

On Linux CI runs each module's tests once, in its coverage leg or in the `test` job (`TEST_MODULES`).
A suite that reads `docs/` (a guide's code blocks, links or tables) is annotated `@org.llm4s.tags.DocsSpec`, and its
module listed in `docsTestProjects`: a docs-only PR runs only those (`sbt testDocs`), and
`scripts/check-docs-tests.sh` fails an untagged one. On a PR or merge group, `scripts/ci-changes.sh` decides which test jobs run, and which modules each coverage leg tests: those whose tests reach a changed file over `.github/ci-graph.json` (legs in `.github/coverage-legs.json`; `ci:full` label = everything). A suite that reads another module's file needs a `READS` entry there.
CI's Windows job (pull requests and the nightly run, not pushes to main) runs only `sbt testPlatform`: the tests of platform-sensitive behaviour (paths and
separators, permissions, deleting or moving open files, processes and their arguments, SQLite files
and locks, line endings written to files, temp files, the user's home), listed in
`project/PlatformTests.scala` as `wholeModules` (every suite runs) and `suites` (named suites of
otherwise pure modules). Pure JVM logic runs only on ubuntu. **A test of platform-sensitive behaviour
must run on Windows**: put it in a whole module or add its suite to `PlatformTests.suites`. A main
source calling a platform-sensitive API outside the whole modules must be listed, with the suite that
tests it, in `scripts/platform-sensitive-sources.txt`; `scripts/check-platform-tests.sh` (Quick
Checks) fails otherwise, and when a test that checks `os.name` does not run on Windows.

## Adding New Code

### New Sample
1. Create in `modules/samples/src/main/scala/org/llm4s/samples/<category>/`
2. Implement as an `object` with `def main(args: Array[String]): Unit`
3. Run with `sbt "samples/runMain org.llm4s.samples.<category>.YourExample"`

### New Provider
See **Providers** under Architecture rules, and **Adding a module**.

### New Tool
1. Define function returning `Result[T]`
2. Register with `ToolRegistry`
3. Add tests and sample

## Resources

- [README.md](README.md) - Getting started
- [docs/examples/index.md](docs/examples/index.md) - Agent examples
- [docs/design/agent-framework-roadmap.md](docs/design/agent-framework-roadmap.md) - Agent framework roadmap
- [docs/design/](docs/design/) - Design documents
- Discord: https://discord.gg/4uvTPn6qww
- Issues: https://github.com/llm4s/llm4s/issues
