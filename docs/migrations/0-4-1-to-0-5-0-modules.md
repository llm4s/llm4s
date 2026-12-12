---
layout: page
title: "0.4.1 to 0.5.0 in detail: modules"
description: "The per-change notes for the 0.5.0 module split: RAG, memory, MCP, media, speech, image and the observability backends."
search_title: "LLM4S 0.5.0 module split migration notes"
parent: Migrations
nav_order: 64
cites_issues: all
type: upgrade
---

# 0.4.1 to 0.5.0 in detail: modules
{: .no_toc }

The per-change detail behind [Upgrading from 0.4.1 to 0.5.0](0-4-1-to-0-5-0), for the modules that left core. Start
from that page: it is grouped by what you use and links here.
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Tools, MCP and the workspace](#group-tools-mcp-and-the-workspace)
  - [Slice 3: `llm4s-mcp`](#slice-3-llm4s-mcp)
- [RAG, embeddings and vector stores](#group-rag-embeddings-and-vector-stores)
  - [A failed read no longer deletes or clears indexed documents](#a-failed-read-no-longer-deletes-or-clears-indexed-documents)
  - [A failed listing fails the sync](#a-failed-listing-fails-the-sync)
  - [Slice 1: `llm4s-rag` and `llm4s-knowledgegraph`](#slice-1-llm4s-rag-and-llm4s-knowledgegraph)
- [Memory](#group-memory)
  - [Slice 2: `llm4s-memory` and `llm4s-memory-postgres`](#slice-2-llm4s-memory-and-llm4s-memory-postgres)
- [Observability and tracing](#group-observability-and-tracing)
  - [Slice 6: `llm4s-observability-prometheus` - Prometheus leaves core](#slice-6-llm4s-observability-prometheus---prometheus-leaves-core)
  - [Slice 6: `llm4s-observability` - Langfuse, the trace collector and `CostTracker` leave core](#slice-6-llm4s-observability---langfuse-the-trace-collector-and-costtracker-leave-core)
  - [Slice 6: tracing backends are discovered, and agent state is a `TraceEvent`](#slice-6-tracing-backends-are-discovered-and-agent-state-is-a-traceevent)
- [Speech and image](#group-speech-and-image)
  - [Slice 3: `llm4s-speech`](#slice-3-llm4s-speech)
  - [Slice 3: `llm4s-image`](#slice-3-llm4s-image)
  - [Slice 3: `llm4s-media`](#slice-3-llm4s-media)
- [Build](#group-build)
  - [llm4s no longer brings a logging backend](#llm4s-no-longer-brings-a-logging-backend)

## Tools, MCP and the workspace {#group-tools-mcp-and-the-workspace}

### Slice 3: `llm4s-mcp` {#slice-3-llm4s-mcp}

Third of the module carves tracked in
[#1126](https://github.com/llm4s/llm4s/issues/1126); slice 3 is
[#1130](https://github.com/llm4s/llm4s/issues/1130), which carves three independent
subsystems - `mcp`, `image` and `speech` - one artifact at a time. This note covers `mcp`;
the other two follow. It is in the build but not yet in a release, so nothing here affects
`0.4.1` or earlier.

#### What moved {#what-moved-7}

| Packages | New module |
|---|---|
| `org.llm4s.mcp` | `llm4s-mcp` |

**Package names did not change, and there are no source breaks.** Nothing outside
`org.llm4s.mcp` referenced it, so the whole package moved with no facade left behind.

```scala
// Before
libraryDependencies += "org.llm4s" %% "llm4s-core" % version

// After - only if you use the Model Context Protocol client, server or tool registry
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core" % version,
  "org.llm4s" %% "llm4s-mcp"  % version
)
```

#### What `llm4s-core` sheds {#what-llm4s-core-sheds-2}

**Java-WebSocket.** Worth being precise about why, because it is not what
[#1130](https://github.com/llm4s/llm4s/issues/1130) predicted: MCP does not use WebSockets at
all. Its transports are stdio, HTTP and SSE, built on `Llm4sHttpClient` and
`com.sun.net.httpserver`. `Deps.websocket` was declared on `llm4s-core` and imported by
nothing in it - the only WebSocket code in the repo is `ContainerisedWorkspace` in
`llm4s-workspace-client`, which declares the dependency itself. So core sheds it by dropping a
declaration that was never used, and the dependency does not follow `mcp` anywhere.

If you depend on `llm4s-core` and were picking up `org.java-websocket` transitively, declare
it yourself.

#### Configuration keys {#configuration-keys}

None. `org.llm4s.mcp` reads no `reference.conf` keys and no `Llm4sConfig` method names a type
that moved.

## RAG, embeddings and vector stores {#group-rag-embeddings-and-vector-stores}

### A failed read no longer deletes or clears indexed documents {#a-failed-read-no-longer-deletes-or-clears-indexed-documents}

Follow-up to [#1236](https://github.com/llm4s/llm4s/pull/1236); in 0.5.0.

`LoadResult.Failure` gains a fourth field, `documentId: Option[String] = None`: the id the
failed document is (or would be) indexed under. `source` stays the path, key or URL. `RAG.sync`
uses it to tell a document it could not read from one that has gone from the source.

- **A pattern match on `LoadResult.Failure` needs a fourth argument**:
  `case LoadResult.Failure(source, error, recoverable)` becomes
  `case LoadResult.Failure(source, error, recoverable, documentId)` (or `_`). Constructor calls,
  `LoadResult.failure(source, error)`, `.source`, `.error` and `.recoverable` are unchanged;
  `LoadResult.failure(source, error, documentId = id)` is new.
- **`sync` keeps a document whose read fails.** A `Failure` with a `documentId` keeps that
  document's indexed version: it is not deleted, and not counted in `SyncStats`. Previously
  sync deleted it, because it had not been "seen". `SourceBackedLoader` (S3 and every other
  `DocumentSource`) and `UrlLoader` name the document on every per-document failure,
  `FileLoader` when extraction fails. Read failures are logged at WARN.
- **A `Failure` with no `documentId` makes `sync` skip its deletion pass** for that run, as it
  cannot tell which unlisted document failed. Adds and updates still apply. `WebCrawlerLoader`
  leaves it out on purpose (the pages below a failed page went uncrawled), as does `FileLoader`
  for a missing path. **A custom `DocumentLoader` should set `documentId`** on per-document
  failures when it knows the id, or its failures will now hold back deletions.
- **`refresh` reads the whole loader before it clears anything.** A `ListingFailure` - at any
  point, including a later S3 page - or, under `failFast`, any `Failure` returns the error and
  leaves the index and registry untouched. Previously the index was cleared first and left
  empty or half-rebuilt. The cost is memory: `refresh` and `refreshAsync` now hold every loaded
  document's extracted text in memory before clearing; use `sync`, which streams, for a
  source too large for that. Without `failFast`, a document that fails to read is still left
  out of the rebuilt index.
- `DocumentLoaders.successesOnly` still drops per-document failures, so a sync through it
  still deletes a document whose read failed.

### A failed listing fails the sync {#a-failed-listing-fails-the-sync}

[#1231](https://github.com/llm4s/llm4s/pull/1231); in 0.5.0.

A document loader that cannot enumerate its documents - an S3 listing with no credentials, a
missing bucket or access denied, a `DirectoryLoader` path that does not exist - now yields the
new `LoadResult.ListingFailure(source, error)` instead of a `LoadResult.Failure`. `RAG.sync`,
`ingest` and `refresh`, and their async forms, return its error as the `Left`. Previously
`sync` returned `Right` with 0 documents and then deleted every document it had indexed from
that source, because it had seen none of them.

- **Code that matches on `LoadResult` needs a `ListingFailure` case**; an exhaustive match
  without one warns, and fails the build under `-Werror`.
- **`RAG.ingest` no longer counts a listing error as one failed document** in `LoadStats`: it
  returns it as the `Left`, whether or not `failFast` is set. Code that read
  `stats.errors` for `"list-error"` should handle the `Left` instead.
- **`SourceBackedLoader` names the source**, not `"list-error"`: the `ListingFailure`'s
  `source` is the `DocumentSource`'s `description`, e.g. `S3(s3://bucket/prefix)`.
- A `sync` that fails part-way through a listing (a later S3 page) keeps the documents it
  synced before the failure and deletes nothing; re-running it once the source is reachable
  completes the sync. `refresh` cleared the index before reading the loader, so a listing
  failure left it empty - but said so; it now leaves the index untouched (see
  [above](#a-failed-read-no-longer-deletes-or-clears-indexed-documents)).

A `DocumentSource` reports a listing error by yielding a `Left` from `listDocuments()`, as
before; `SourceBackedLoader` does the rest. A custom `DocumentLoader` whose enumeration fails
should return `LoadResult.listingFailure(source, error)`.

### Slice 1: `llm4s-rag` and `llm4s-knowledgegraph` {#slice-1-llm4s-rag-and-llm4s-knowledgegraph}

First of the module carves tracked in
[#1126](https://github.com/llm4s/llm4s/issues/1126); slice 1 is
[#1128](https://github.com/llm4s/llm4s/issues/1128). It is in the build but not yet in a
release, so nothing here affects `0.4.1` or earlier.

#### What moved {#what-moved-9}

| Packages | New module |
|---|---|
| `org.llm4s.rag`, `org.llm4s.vectorstore`, `org.llm4s.chunking`, `org.llm4s.reranker`, `org.llm4s.eval`, `org.llm4s.extract`, `org.llm4s.knowledgegraph.graphrag` | `llm4s-rag` |
| `org.llm4s.knowledgegraph` (everything except `graphrag`) | `llm4s-knowledgegraph` |

**Package names did not change**, with the one deliberate exception described under [Source
breaks](0-4-1-to-0-5-0-agents#source-breaks) below. Add the dependency; your imports stay as they are.

```scala
// Before
libraryDependencies += "org.llm4s" %% "llm4s-core" % version

// After — only if you use RAG, vector stores, chunking, reranking or the knowledge graph
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core" % version,
  "org.llm4s" %% "llm4s-rag"  % version   // depends on llm4s-knowledgegraph transitively
)
```

`llm4s-rag` depends on `llm4s-knowledgegraph`, so depending on the graph alone is only
worth doing if you want the graph without RAG.

`llm4s-knowledgegraph-neo4j` — a separate, already-published artifact — now depends on
`llm4s-knowledgegraph` instead of `llm4s-core`, which resolves for you.

#### What `llm4s-core` sheds {#what-llm4s-core-sheds-4}

Six dependencies leave the core classpath: **Tika, POI, PDFBox, jsoup, AWS S3 and AWS STS**.
If you depend on `llm4s-core` and use any of those directly, declare them yourself rather
than relying on the transitive edge.

#### Source breaks {#source-breaks-13}

Three, all of them in this slice on purpose — pre-1.0 is when a duplicate is cheapest to
remove.

**1. The two document extractors are now one.** `org.llm4s.rag.extract.DocumentExtractor`
and `org.llm4s.llmconnect.extractors.UniversalExtractor` were independent implementations of
one job: two Tika instances, two sets of MIME constants, two PDFBox paths, two POI paths.
They are now `org.llm4s.extract`.

| Before | After |
|---|---|
| `org.llm4s.rag.extract.DocumentExtractor` | `org.llm4s.extract.DocumentExtractor` |
| `org.llm4s.rag.extract.DefaultDocumentExtractor` | `org.llm4s.extract.TikaDocumentExtractor` |
| `UniversalExtractor.extract(path)` → `Either[ExtractorError, String]` | `TikaDocumentExtractor.extractFromPath(path)` → `Result[ExtractedDocument]` (text in `.text`) |
| `UniversalExtractor.extractFromBytes(bytes, name, mime)` | `TikaDocumentExtractor.extract(bytes, name, mime)` |
| `UniversalExtractor.extractFromStream(in, name, mime)` | `TikaDocumentExtractor.extractFromStream(in, name, mime)` (returns `ExtractedDocument`) |
| `UniversalExtractor.isTextLike(mime)` | `TikaDocumentExtractor.canExtract(mime)` — also true for legacy `.doc` |
| `UniversalExtractor.detectMimeType(bytes, name)` | unchanged |
| `UniversalExtractor.extractAny(path)` and its `Extracted` / `TextContent` / `ImageContent` / `AudioContent` / `VideoContent` ADT | `org.llm4s.extract.MediaExtractor` |
| `org.llm4s.llmconnect.model.ExtractorError` | `org.llm4s.error.ProcessingError` |

The package is `org.llm4s.extract`, not `org.llm4s.rag.extract`: extraction has two real
consumers — RAG document loading and multimodal embedding — and it quarantines the three
heaviest dependencies in the build. Naming it outside the `rag` namespace makes any later
decision to give it its own artifact a build-file change rather than a code change.

**2. `EmbeddingClient.encodePath` is now `FileEmbedder.encodeFromPath`.** `EmbeddingClient`
keeps the pure vector API; file reading, MIME sniffing and chunking live in
`org.llm4s.rag.embed`. The six-parameter signature — which included an
`experimentalStubsEnabled: Boolean`, a deployment decision arriving at a call site — became
a config object.

```scala
// Before
client.encodePath(path, textModel, chunkingCfg, stubsEnabled, localModels)

// After
import org.llm4s.rag.embed.{ FileEmbedder, FileEmbeddingConfig, TextChunkingConfig }

FileEmbedder.encodeFromPath(
  path,
  client,
  FileEmbeddingConfig(
    textModel = textModel,
    localModels = localModels,
    chunking = TextChunkingConfig(enabled = true, size = 1000, overlap = 100),
    experimentalStubs = stubsEnabled
  )
)
```

`UniversalEncoder.TextChunkingConfig` is now the top-level `org.llm4s.rag.embed.TextChunkingConfig`.

**3. `Llm4sConfig.pgSearchIndex()` is now `PgSearchIndexConfigLoader.default()`.** It
returned a `SearchIndex.PgConfig`, which is RAG's type; `Llm4sConfig` stays in `llm4s-core`
and cannot name it. The loader itself keeps its package (`org.llm4s.config`) and its
`load(source)` method, and moves to `llm4s-rag`.

```scala
// Before
val pg = Llm4sConfig.pgSearchIndex()

// After
import org.llm4s.config.PgSearchIndexConfigLoader
val pg = PgSearchIndexConfigLoader.default()
```

#### Configuration keys {#configuration-keys-2}

`llm4s.rag.permissions.pg.*` and `llm4s.rerank.*` now ship in `llm4s-rag`'s `reference.conf`
rather than core's. HOCON merges `reference.conf` across jars, so the key paths are
unchanged and nothing in your `application.conf` needs editing — but a build that reads
those keys without depending on `llm4s-rag` no longer gets the defaults.

`llm4s.embeddings.*` — including `chunking` and `experimentalStubs` — stays in core, because
`Llm4sConfig` still reads it there.

## Memory {#group-memory}

### Slice 2: `llm4s-memory` and `llm4s-memory-postgres` {#slice-2-llm4s-memory-and-llm4s-memory-postgres}

Second of the module carves tracked in
[#1126](https://github.com/llm4s/llm4s/issues/1126); slice 2 is
[#1129](https://github.com/llm4s/llm4s/issues/1129). It is in the build but not yet in a
release, so nothing here affects `0.4.1` or earlier.

#### What moved {#what-moved-8}

| Packages | New module |
|---|---|
| `org.llm4s.agent.memory`, except `PostgresMemoryStore` | `llm4s-memory` |
| `org.llm4s.agent.memory.PostgresMemoryStore` | `llm4s-memory-postgres` |

**Package names did not change, and there are no source breaks in this slice.** Nothing
outside `org.llm4s.agent.memory` referenced it, so the whole package moved with no facade left
behind. Add the dependency; your imports stay as they are.

```scala
// Before
libraryDependencies += "org.llm4s" %% "llm4s-core" % version

// After — only if you use agent memory
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % version,
  "org.llm4s" %% "llm4s-memory" % version
)

// ...and only if you store memories in Postgres/pgvector
libraryDependencies += "org.llm4s" %% "llm4s-memory-postgres" % version
```

#### Why two artifacts {#why-two-artifacts}

`PostgresMemoryStore` was the only file in the package that needed a connection pool and a
server-side driver. Shipping it alongside `InMemoryStore` would mean every user of agent
memory inherits HikariCP and the Postgres JDBC driver whether or not they ever open a
connection. `llm4s-memory` carries sqlite-jdbc — for the file-backed `SQLiteMemoryStore` and
`VectorMemoryStore` — and nothing else; `llm4s-memory-postgres` depends on `llm4s-memory` and
adds the two heavy dependencies.

#### What `llm4s-core` sheds {#what-llm4s-core-sheds-3}

**HikariCP and the Postgres JDBC driver** leave the core classpath. sqlite-jdbc leaves too:
all three used to be declared in the build's shared settings, which put them on *every*
module's classpath, so core could not shed them by itself. They are now declared only by the
modules that open a connection. If you depend on `llm4s-core` and use any of the three
directly, declare them yourself rather than relying on the transitive edge.

#### `org.llm4s.vectorstore.PostgresVectorHelpers` {#orgllm4svectorstorepostgresvectorhelpers}

Unchanged for callers — same package, same object, same methods — but worth knowing where it
ships. It is the pgvector text codec (`[0.1,0.2,0.3]` ⇄ `Array[Float]`), it names no JDBC
type, and it now has consumers in two modules that do not and should not depend on each
other: `PgVectorStore` in `llm4s-rag` and `PostgresMemoryStore` in `llm4s-memory-postgres`.
Rather than have either reach for the other, the single copy lives in `llm4s-core`, which both
already depend on. Slice 1 had briefly moved it into `llm4s-rag` and left a private duplicate
in core for `PostgresMemoryStore`; that duplicate is now gone.

So `org.llm4s.vectorstore` is split across two jars: this one object in `llm4s-core`, the rest
in `llm4s-rag`. It resolves the same way on any ordinary classpath.

#### Configuration keys {#configuration-keys-1}

None. `agent/memory` reads no `reference.conf` keys and no `Llm4sConfig` method returns a type
that moved, so there is nothing to migrate.

## Observability and tracing {#group-observability-and-tracing}

### Slice 6: `llm4s-observability-prometheus` - Prometheus leaves core {#slice-6-llm4s-observability-prometheus---prometheus-leaves-core}

The second slice 6 carve ([#1133](https://github.com/llm4s/llm4s/issues/1133), decisions D3 and
D4) moves the Prometheus metrics backend into a new module, **`llm4s-observability-prometheus`**,
which carries the Prometheus client and HTTP server. With it gone, `llm4s-core` declares no
observability dependency. Package names are unchanged, so no import changes:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability-prometheus" % "<version>"
```

| Moved to `llm4s-observability-prometheus` | Package |
|---|---|
| `PrometheusMetrics`, `PrometheusEndpoint` | `org.llm4s.metrics` |
| `MetricsConfigLoader` (was `private[config]`, now public) | `org.llm4s.config` |

**What stays in `llm4s-core`** is the metrics contract: `MetricsCollector` (with `noop` and
`compose`), `Outcome` and `ErrorKind`. Every provider client, `ReliableClient` and the metrics and
rate-limiting middleware take a `MetricsCollector`, so none of them needs the new module; only the
code that builds a `PrometheusMetrics` does. It is kept apart from `llm4s-observability` so that
Prometheus does not reach every `llm4s-rag` user through that module.

#### Configuration is unchanged {#configuration-is-unchanged-1}

The keys and their defaults are the same - `llm4s.metrics.enabled` (`false`),
`llm4s.metrics.prometheus.enabled` (`true`) and `llm4s.metrics.prometheus.port` (`9090`). They used
to be hard-coded in `MetricsConfigLoader`, because core's `reference.conf` had no `llm4s.metrics`
block; that block now ships in the module's `reference.conf`, beside the code that reads it.

#### Source break: `Llm4sConfig.metrics()` is removed {#source-break-llm4sconfigmetrics-is-removed}

It returned a `PrometheusEndpoint`, so it could not stay in a core without Prometheus (D3).
`MetricsConfigLoader` replaces it, with the same result type:

```scala
import org.llm4s.config.MetricsConfigLoader

// before
val (metrics, endpoint) = Llm4sConfig.metrics().toOption.get

// after
val (metrics, endpoint) = MetricsConfigLoader.default().toOption.get
```

`MetricsConfigLoader.load(source)` reads from a `ConfigSource` of your own. Its `source` parameter
no longer defaults to `ConfigSource.default`; call `default()` for that.

### Slice 6: `llm4s-observability` - Langfuse, the trace collector and `CostTracker` leave core {#slice-6-llm4s-observability---langfuse-the-trace-collector-and-costtracker-leave-core}

The slice 6 carve ([#1133](https://github.com/llm4s/llm4s/issues/1133),
[#1126](https://github.com/llm4s/llm4s/issues/1126)) moves the tracing integrations that need
nothing beyond core into a new module, **`llm4s-observability`**. Package names are unchanged, so
no import changes; code that uses any of the types below adds one dependency:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-observability" % "<version>"
```

| Moved to `llm4s-observability` | Package |
|---|---|
| `LangfuseTracing`, `LangfuseBatchSender`, `DefaultLangfuseBatchSender`, `LangfuseHttpApiCaller`, `LangfuseTracingBackend` | `org.llm4s.trace` |
| `TraceCollectorTracing` and the rest of `TraceCollector.scala` | `org.llm4s.trace` |
| `Trace`, `Span`, `SpanId`, `SpanKind`, `SpanStatus`, `SpanEvent`, `SpanValue`, `TraceModelJson` | `org.llm4s.trace.model` |
| `TraceStore`, `InMemoryTraceStore`, `TraceQuery` | `org.llm4s.trace.store` |
| `CostTracker` | `org.llm4s.metrics` |
| `LangfuseConfig` (was in core) | `org.llm4s.llmconnect.config` |
| `LangfuseConfigKeys`, `LangfuseConfigLoader` (new) | `org.llm4s.config` |

`OpenTelemetryConfig` moves, in the same package, to `llm4s-observability-otel`, beside the
backend that reads it.

**What stays in `llm4s-core`** is the tracing contract (decisions D1 to D5 in #1133): `Tracing`,
`TraceEvent`, `TracingComposer`, `TracingMode`, the `TracingBackend` SPI, `NoOpTracing`,
`ConsoleTracing` (the default mode, so a core-only application still traces), `TracingSettings`,
and `MetricsCollector`. `llmconnect`, the agent runtime and every provider module use only these,
so none of them needs the new module. `llm4s-rag` depends on it, for `RAGASLangfuseObserver`; it
carries no third-party dependency, so this adds nothing else to a RAG user's classpath.

#### Configuration is unchanged {#configuration-is-unchanged-2}

The keys and variables are the same: `TRACING_MODE=langfuse`, `LANGFUSE_PUBLIC_KEY`,
`LANGFUSE_SECRET_KEY`, `LANGFUSE_URL`, `LANGFUSE_ENV`, `LANGFUSE_RELEASE`, `LANGFUSE_VERSION`
under `llm4s.tracing.langfuse.*`, and `TRACING_MODE=opentelemetry` (or `otel`),
`OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT` and `llm4s.tracing.opentelemetry.headers`.
Only the module that binds them changed: the `llm4s.tracing.langfuse` block moved from core's
`reference.conf` to `llm4s-observability`'s, and `llm4s.tracing.opentelemetry` to
`llm4s-observability-otel`'s, each with the code that reads it. Core now reads only
`llm4s.tracing.mode`, and hands the selected mode's block to its backend as
`TracingSettings.extras`.

So an application that sets `TRACING_MODE=langfuse` adds `llm4s-observability` and changes no
config. Without it, `Tracing.create` logs an error naming the artifact and traces nothing -
exactly what `TRACING_MODE=opentelemetry` without `llm4s-observability-otel` already did:

```text
Tracing mode 'langfuse' is configured but no TracingBackend for it is on the classpath.
Add the 'org.llm4s' %% 'llm4s-observability' dependency. Available modes: console, noop.
```

#### Behaviour change: Langfuse without keys does not start {#behaviour-change-langfuse-without-keys-does-not-start}

`TRACING_MODE=langfuse` without `LANGFUSE_PUBLIC_KEY` or `LANGFUSE_SECRET_KEY` used to build a
`LangfuseTracing` that logged a warning and dropped every batch. The backend now refuses to start:
`Tracing.fromSettings` returns

```text
Langfuse tracing is selected but llm4s.tracing.langfuse.publicKey (LANGFUSE_PUBLIC_KEY) and
llm4s.tracing.langfuse.secretKey (LANGFUSE_SECRET_KEY) are not set.
```

and `Tracing.create` logs that once and returns `NoOpTracing`. Either way nothing reaches
Langfuse, as before; the difference is one clear error instead of a warning per batch.
`LangfuseTracing.from(config)` built directly is unchanged.

#### Behaviour change: a selected block that is not an object is an error {#behaviour-change-a-selected-block-that-is-not-an-object-is-an-error}

`TracingSettings.extras` is the selected mode's block, `llm4s.tracing.<mode>`. When that key was
present but was not an object - `llm4s.tracing { mode = opentelemetry, opentelemetry =
"http://collector:4317" }` - it was treated as absent, so the backend started on its defaults
(here, a collector on localhost) and the operator's setting was silently ignored. Read failures
were swallowed the same way. `Llm4sConfig.tracing()` now returns a `ConfigurationError` naming
the path instead:

```text
llm4s.tracing.opentelemetry must be an object, but is a string. It holds the settings for
tracing mode 'opentelemetry': write it as llm4s.tracing.opentelemetry { ... }.
```

A block that is absent (or `null`) is still an empty `extras`, and the backend applies its
defaults. Only the selected mode's block is checked: a malformed block for a mode that is not
selected is still ignored.

#### Reading Langfuse settings yourself {#reading-langfuse-settings-yourself}

`TracingSettings` no longer has a `langfuse` field, and `extras` holds only the *selected* mode's
block. To read `llm4s.tracing.langfuse` whatever `TRACING_MODE` is - to combine Langfuse with
Console, or for `RAGASLangfuseObserver` - use the new loader:

```scala
import org.llm4s.config.LangfuseConfigLoader

// before
Llm4sConfig.tracing().map(settings => LangfuseTracing.from(settings.langfuse))
RAGASLangfuseObserver.fromTracingSettings(settings)

// after
LangfuseConfigLoader.default().map(LangfuseTracing.from)
LangfuseConfigLoader.default().map(RAGASLangfuseObserver.from)
```

#### Source breaks {#source-breaks-2}

These are taken before the MiMa baseline is set, and none of them changes a package name.

1. **Langfuse, the collector, its model and store, and `CostTracker` need `llm4s-observability`**
   (table above).
2. **`TracingMode.Langfuse` and `TracingMode.OpenTelemetry` are removed.** Core keeps a case only
   for what it builds itself, `Console` and `NoOp`; the others are `TracingMode.Named("langfuse")`
   and `TracingMode.Named("opentelemetry")`, which `TracingMode.fromString` returns for
   `"langfuse"` and for `"opentelemetry"` / `"otel"`. `LangfuseConfig.Mode` and
   `OpenTelemetryConfig.Mode` name them. A `match` on the old case objects matches on
   `TracingMode.Named("langfuse")` instead.
3. **`TracingSettings` is `TracingSettings(mode, extras)`.** The `langfuse: LangfuseConfig` and
   `openTelemetry: OpenTelemetryConfig` fields are removed. A backend reads its block from
   `extras` - `LangfuseConfig.fromExtras(settings.extras)`,
   `OpenTelemetryConfig.fromExtras(settings.extras)` - and code that built settings by hand passes
   `extras = Map("publicKey" -> ..., "secretKey" -> ...)` for Langfuse, or
   `Map("serviceName" -> ..., "endpoint" -> ..., "headers.Authorization" -> ...)` for OpenTelemetry.
4. **`LangfuseConfig` moves to `llm4s-observability`**, and **`OpenTelemetryConfig` to
   `llm4s-observability-otel`**, in the same package.
5. **`DefaultConfig` is removed.** Its last four constants moved to `LangfuseConfig`:
   `DEFAULT_LANGFUSE_URL`, `_ENV`, `_RELEASE` and `_VERSION` are `LangfuseConfig.DEFAULT_URL`,
   `DEFAULT_ENV`, `DEFAULT_RELEASE` and `DEFAULT_VERSION`.
6. **`ConfigKeys.LANGFUSE_*` are `LangfuseConfigKeys.LANGFUSE_*`** in `llm4s-observability`.
7. **`RAGASLangfuseObserver.fromTracingSettings(TracingSettings)` is removed**: it read the removed
   `TracingSettings.langfuse`. Use `RAGASLangfuseObserver.from(config)` with
   `LangfuseConfigLoader.default()`, as above.
8. **`TraceEvent.createTraceEvent` and `org.llm4s.llmconnect.model.TraceHelper` are removed.**
   Both built Langfuse ingestion JSON - a `"trace-create"` batch envelope, and
   `event-create` / `generation-create` / `span-create` envelopes per conversation message - and
   nothing in llm4s called either; `LangfuseTracing` builds its own batches. They were
   Langfuse's wire format sitting in the core contract, so they are deleted rather than moved. Code
   that called them builds the JSON itself, or traces through `LangfuseTracing` (`llm4s-observability`),
   which sends the same event types.

### Slice 6: tracing backends are discovered, and agent state is a `TraceEvent` {#slice-6-tracing-backends-are-discovered-and-agent-state-is-a-traceevent}

The first slice 6 change ([#1133](https://github.com/llm4s/llm4s/issues/1133)) lands the extension
point for tracing before Langfuse and Prometheus are carved out of `llm4s-core`, as slice 4 did for
providers. Nothing moves module yet, and nothing in a release has it; `0.4.1` and earlier behave as
before.

#### `Tracing.traceAgentState(AgentState)` is removed {#tracingtraceagentstateagentstate-is-removed}

`Tracing` no longer mentions `AgentState`, so the tracing contract does not depend on the agent
runtime. Agent state is traced as an ordinary event, `TraceEvent.AgentStateUpdated`, which
`AgentState#toTraceEvent` builds:

```scala
// before
tracing.traceAgentState(state)

// after
tracing.traceEvent(state.toTraceEvent)
```

`AgentStateUpdated` gained a `messages: Seq[Message]` field (default empty) before `timestamp`,
carrying the conversation, so that Langfuse still records a trace with one span per message. It is
not part of `toJson`. The agent emits the event exactly where it called `traceAgentState`.

A custom `Tracing` implementation drops its `traceAgentState` override; anything it did there
belongs in `traceEvent`'s `AgentStateUpdated` case.

#### `Tracing.create` finds backends on the classpath {#tracingcreate-finds-backends-on-the-classpath}

`Tracing.create` has since been removed: `Tracing.fromSettings` is the only factory, see
[A tracing backend declares its aliases, and `Tracing.create` is removed](0-6-0-to-0-7-0-providers-and-config#a-tracing-backend-declares-its-aliases-and-tracingcreate-is-removed-2799).
What follows describes it as it was in this slice.

`Tracing.create(settings)` kept its signature. It built `NoOp` and `Console` itself and handed
every other mode to an `org.llm4s.trace.spi.TracingBackend` registered in
`META-INF/services/org.llm4s.trace.spi.TracingBackend`:

- **OpenTelemetry**: `llm4s-observability-otel` registers `OpenTelemetryTracingBackend`. The
  `Class.forName` reflection core used to find it is gone. Adding the dependency is all it takes,
  as before.
- **Langfuse**: registered by core's own services entry until it is carved into
  `llm4s-observability` - which has since happened; see
  [the carve's note](#slice-6-llm4s-observability---langfuse-the-trace-collector-and-costtracker-leave-core).
- **Anything else**: implement `TracingBackend` (a `class` with a public no-arg constructor, not an
  `object`) with `mode = TracingMode.Named("yourmode")`, declare it in the services file, and
  `TRACING_MODE=yourmode` selects it.

`Tracing.create` still never fails: a missing or broken backend logs an error and gives
`NoOpTracing`. The new **`Tracing.fromSettings(settings): Result[Tracing]`** returns that as a
`ConfigurationError` (or the backend's own error) instead, and
`Tracing.fromSettings(settings, TracingBackends.of(...))` registers a backend explicitly, for a
shaded jar whose services files did not survive.

#### `TracingMode` is open {#tracingmode-is-open}

`TracingMode` gained a `Named(name)` case and a `name` member. `TracingMode.fromString` returns
`Named` for a value it does not recognise, lower-cased, where it used to return `NoOp` with a
warning; a blank value is still `NoOp`. The end result of an unknown `TRACING_MODE` is unchanged -
`Tracing.create` gives `NoOpTracing` - but the log line is now an error that lists the modes that
are available.

#### Behaviour changes {#behaviour-changes}

1. **An `AgentStateUpdated` with no messages is exported to Langfuse** as a summary trace. The old
   `traceAgentState` sent nothing for an empty conversation.
2. **Langfuse reports a failed export of the conversation trace** as a `Left`; `traceAgentState`
   always returned `Right(())`. The agent swallows tracing errors either way.
3. **The agent state span takes the event's name.** Agent runs used to reach a tracer through
   `traceAgentState`, whose span name differed from the one `traceEvent` gave the same event; they
   now go through `traceEvent`, so the attributes are unchanged but the name is not. Update any
   dashboard or query keyed on the old name:

   | Backend | Old name (agent runs) | New name |
   |---|---|---|
   | OpenTelemetry | `Agent State Snapshot` | `Agent State Updated` |
   | `TraceCollectorTracing` | `agent-state-update` | `agent_state_updated` |
4. **An OpenTelemetry SDK that fails to start** is reported by `Tracing.fromSettings` and gives
   `NoOpTracing` from `Tracing.create`, rather than a tracer whose every call failed.

#### Source breaks {#source-breaks-3}

1. **`Tracing.traceAgentState` is removed** - use `traceEvent(state.toTraceEvent)`.
2. **`TraceEvent.AgentStateUpdated` has a fifth field**, `messages`, before `timestamp`. A
   positional `AgentStateUpdated(status, messages, logs, timestamp)` must name the timestamp
   (`timestamp = ...`), and a pattern `AgentStateUpdated(a, b, c, ts)` needs one more binder.
3. **`TracingMode` has a new case**, `Named`, so an exhaustive `match` over it needs one more
   branch, and **a new abstract member, `name`**, for anything extending the sealed trait (nothing
   outside core can).
4. **`TracingMode.fromString` returns `Named(...)`, not `NoOp`, for an unrecognised value.**

## Speech and image {#group-speech-and-image}

### Slice 3: `llm4s-speech` {#slice-3-llm4s-speech}

The last artifact of slice 3 ([#1130](https://github.com/llm4s/llm4s/issues/1130)) and the last
package out of `llm4s-core` in this slice. It is in the build but not yet in a release, so
nothing here affects `0.4.1` or earlier.

#### What moved {#what-moved-5}

| Packages | New module |
|---|---|
| `org.llm4s.speech` (and `speech/io`, `processing`, `stt`, `tts`, `util`) | `llm4s-speech` |

**Package names did not change, and there are no source breaks.** 16 main and 21 test files
moved whole; the only code outside the package that referenced it was a sample.

```scala
// Before
libraryDependencies += "org.llm4s" %% "llm4s-core" % version

// After - only if you use speech-to-text or text-to-speech
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % version,
  "org.llm4s" %% "llm4s-speech" % version
)
```

#### What `llm4s-core` sheds {#what-llm4s-core-sheds}

**Vosk (25 MB) and JNA.** `com.alphacephei:vosk` is imported by exactly one file,
`speech/stt/VoskSpeechToText.scala`, and until now sat on the classpath of every `llm4s-core`
user, whether or not they had any use for offline speech recognition. It is the single largest
dependency the carve programme has moved.

`Deps.jna` moves with it, but it is worth being precise about why, because it is not a second
dependency: Vosk's own POM already depends on `net.java.dev.jna:jna:5.7.0`. The explicit
declaration exists to win that version conflict and pull 5.19.1 instead. Dropping it would not
remove JNA - it would silently downgrade it to a release that predates Apple Silicon support.

`llm4s-workspace-client` also declared both, and used neither; those declarations are removed
here too, so Vosk genuinely leaves the build for everyone who is not doing speech.

#### The Vosk resolver is deleted, not moved {#the-vosk-resolver-is-deleted-not-moved}

`build.sbt` carried the project's only third-party resolver:

```scala
resolvers += "Vosk Repository" at "https://alphacephei.com/maven/"
```

It resolved nothing. Vosk 0.3.45 publishes to Maven Central, which is where every build has
actually been getting it - the local Coursier cache holds `vosk-0.3.45.jar` under
`repo1.maven.org` and not a single artifact under `alphacephei.com`. What it *did* do was add a
third-party host to the lookup path for every artifact in the build, including llm4s's own
inter-module jars, which produced a steady trickle of failed requests to alphacephei.com on
every resolve.

So it is removed rather than carried into `llm4s-speech`, and **the build now has no
third-party resolvers at all**.

#### Slice 3 is complete {#slice-3-is-complete}

With this, `llm4s-core` no longer contains `rag`, `knowledgegraph`, `agent/memory`, `mcp`,
`imagegeneration`, `imageprocessing` or `speech`. What remains is the agent runtime,
`llmconnect`, `toolapi`, `config`, `trace` and the provider clients, which
[slices 4 to 6](https://github.com/llm4s/llm4s/issues/1126) address.

### Slice 3: `llm4s-image` {#slice-3-llm4s-image}

Part of slice 3 of the module carves tracked in
[#1126](https://github.com/llm4s/llm4s/issues/1126); the slice is
[#1130](https://github.com/llm4s/llm4s/issues/1130). It is in the build but not yet in a
release, so nothing here affects `0.4.1` or earlier.

#### What moved {#what-moved-6}

| Packages | New module |
|---|---|
| `org.llm4s.imagegeneration` | `llm4s-image` |
| `org.llm4s.imageprocessing` | `llm4s-image` |

**Package names did not change, and this carve adds no source breaks of its own.** The image
API's one source break - image formats becoming `org.llm4s.media.MediaType` - landed earlier,
in [`llm4s-media`](#slice-3-llm4s-media), precisely so that this step is a pure file move.

The two packages move together because they are two halves of one subsystem: generate an
image, then analyse or convert it. Both are built on the same media vocabulary, and splitting
them would leave two artifacts nobody uses apart.

```scala
// Before
libraryDependencies += "org.llm4s" %% "llm4s-core" % version

// After - only if you generate images, or analyse them with a vision model
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"  % version,
  "org.llm4s" %% "llm4s-image" % version
)
```

`llm4s-image` brings `llm4s-media` with it, so `MediaType` is on your classpath either way.

#### What `llm4s-core` sheds {#what-llm4s-core-sheds-1}

No third-party dependency: the image clients are built on `Llm4sHttpClient`, `ujson`/`upickle`
and `javax.imageio` from the JDK, all of which core keeps for other reasons. What core sheds is
**19 source files and about 3,600 lines** of a subsystem most users never touch, along with its
edge to `llm4s-media` - that edge existed only because the image packages were still inside
core, and it leaves with them.

Core's measured statement coverage rises from 74.05% to 74.89% as a result, since the image
code was below core's average.

#### One test moved with the code {#one-test-moved-with-the-code}

`org.llm4s.async.AsyncErrorHandlingSpec` lived in core's test tree under a package name that
suggests it is about asynchrony in general. Every one of its assertions exercises an image
client - it checks that `ImageProcessingClient.analyzeImageAsync` and the image generation
clients' `Future { blocking { ... } }.recover { ... }` pattern surface thrown exceptions as
`Left` rather than as a failed `Future`. It moves to `llm4s-image` with the code it tests,
keeping its package name.

Had it been left behind it would simply have stopped compiling - but the more useful point is
that leaving it would have removed the only coverage of that behaviour from the module that
owns it.

### Slice 3: `llm4s-media` {#slice-3-llm4s-media}

A new module rather than a carve, landed as part of slice 3
([#1130](https://github.com/llm4s/llm4s/issues/1130)) and ahead of `llm4s-image` and
`llm4s-speech`, so those two carves can be pure file moves. It is in the build but not yet in
a release, so nothing here affects `0.4.1` or earlier.

#### Why {#why}

A media type - a MIME string, a canonical file extension, and whether the thing is an image,
audio, video or text - is the one piece of vocabulary every multimodal subsystem needs to
name. Because there was nowhere shared to put it, each grew its own. `llm4s-core` shipped
three overlapping enumerations of the same handful of image formats:

| Type | Cases | Members |
|---|---|---|
| `org.llm4s.imagegeneration.ImageFormat` | PNG, JPEG, WEBP | `extension`, `mimeType` |
| `org.llm4s.imageprocessing.ImageFormat` | PNG, JPEG, WEBP, GIF | `extension`, `mimeType` |
| `org.llm4s.imageprocessing.MediaType` | Jpeg, Png, Gif, WebP, Bmp, Tiff | `value` |

The first two are structurally identical and differ only in package, so a format produced by
image generation could not be handed to image processing without a hand-written conversion.
The third models the same six formats a third way, in the same package as the second. Meanwhile
`MediaExtractor` in `llm4s-rag` discriminated on raw MIME prefixes (`mimeType.startsWith
("image/")`), with no type to name the answer at all.

Carving `image` and `speech` out of core without fixing this would have frozen three copies
into three artifacts, where consolidating them later costs a cross-module source break rather
than an in-module one.

#### What `llm4s-media` is {#what-llm4s-media-is}

Vocabulary only - no I/O, no content sniffing, no third-party dependencies at all:

- `org.llm4s.media.MediaType` - `mimeType`, `extension`, `category`, plus `fromExtension`,
  `fromPath` and `fromMimeType` lookups. Sealed; refines into `ImageMediaType` and
  `AudioMediaType` so an image API can require an image without re-enumerating the cases.
- `org.llm4s.media.MediaCategory` - `Image`, `Audio`, `Video`, `Text`, `Application`, with
  `fromMimeType`.

Deciding what a file actually *is* from its bytes needs Tika and stays in `llm4s-rag`; that
code produces a MIME string and resolves it here. That separation is what lets every consumer
depend on `llm4s-media` without inheriting anything.

#### Source breaks {#source-breaks-12}

**This is a source break, taken deliberately ahead of the 1.0 API freeze.** All three types
above are replaced by `org.llm4s.media.MediaType`.

| Before | After |
|---|---|
| `org.llm4s.imagegeneration.ImageFormat` | `org.llm4s.media.ImageMediaType` |
| `org.llm4s.imageprocessing.ImageFormat` | `org.llm4s.media.ImageMediaType` |
| `org.llm4s.imageprocessing.MediaType` | `org.llm4s.media.MediaType` |
| `ImageFormat.PNG` | `MediaType.Png` |
| `ImageFormat.JPEG` | `MediaType.Jpeg` |
| `ImageFormat.WEBP` | `MediaType.WebP` |
| `ImageFormat.GIF` | `MediaType.Gif` |
| `MediaType.Jpeg.value` | `MediaType.Jpeg.mimeType` |

```scala
// Before
import org.llm4s.imagegeneration.ImageFormat
val opts = ImageGenerationOptions(format = ImageFormat.PNG)

// After
import org.llm4s.media.MediaType
val opts = ImageGenerationOptions(format = MediaType.Png)
```

Two lookups changed shape as well. `org.llm4s.imageprocessing.MediaType.fromExtension` and
`.fromPath` were total, silently returning JPEG for anything they did not recognise - so a
`.txt` file reported as an image and the caller could not tell. The replacements return
`Option`, and callers that genuinely want the old fallback ask for it:

```scala
// Before
val mt = MediaType.fromPath(path)                                   // JPEG if unrecognised

// After
val mt = MediaType.imageFromPath(path).getOrElse(MediaType.Jpeg)    // fallback is now visible
```

`AnthropicVisionClient.detectMediaType` keeps the old behaviour and its old signature shape -
it still answers JPEG for an unrecognised extension, because that is what the Anthropic API
assumes for an unlabelled image - but now returns an `ImageMediaType`.

#### Adding the dependency {#adding-the-dependency}

Nothing to add today: `llm4s-media` arrives as a transitive dependency of `llm4s-core` (via
the image packages, which are still in core) and of `llm4s-rag`. Declare it directly only if
you name `MediaType` or `MediaCategory` in your own signatures.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-media" % version
```

## Build {#group-build}

### llm4s no longer brings a logging backend {#llm4s-no-longer-brings-a-logging-backend}

In 0.5.0; found by the slice 6 spine audit
([#1133](https://github.com/llm4s/llm4s/issues/1133#issuecomment-5878475544)).

Every llm4s module used to declare `logback-classic` and `log4j-to-slf4j` as compile
dependencies, so they reached your classpath with llm4s. Libraries should leave that choice to the
application, and the published modules now declare only `slf4j-api`.

- **If you already configure logging** (your own logback, log4j2 via `log4j-slf4j2-impl`, or
  another SLF4J 2 backend), nothing changes - except that llm4s no longer adds a second backend
  or a bridge that clashes with `log4j-core`.
- **If you relied on the logback llm4s brought**, declare it yourself; without a backend, SLF4J
  logs nothing and prints one "no SLF4J providers were found" warning:

  ```scala
  libraryDependencies += "ch.qos.logback" % "logback-classic" % "1.5.34"
  ```

- **If you used Monocle, commons-io or fansi through llm4s**, declare them yourself: Monocle and
  commons-io are no longer dependencies of any llm4s module, and fansi comes only with
  `llm4s-core`.
