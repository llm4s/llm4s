---
layout: page
title: Enhanced Tracing Use Cases
description: "Use cases for in-process tracing in LLM4S with TraceCollectorTracing and InMemoryTraceStore: trace lookup by id, deterministic agent tests and latency."
search_title: "In-process LLM tracing use cases in Scala"
parent: Monitoring
grand_parent: Production
nav_order: 6
type: guide
module: llm4s-observability
---

# Enhanced Tracing: Use Cases

`TraceCollectorTracing` records trace events into a `TraceStore` that the application can read back: look a trace
up, query spans, assert on them in a test, or export them. The other tracers (`ConsoleTracing`, `LangfuseTracing`,
the OpenTelemetry backend, `NoOpTracing`) only send events out. `TraceCollectorTracing` is a `Tracing` like them, so
it combines with any of them through `TracingComposer.combine()`.

`TraceCollectorTracing`, `InMemoryTraceStore`, `TraceStore` and the span model (`TraceModel`) are in
`llm4s-observability`, with Langfuse; the `Tracing` contract, `ConsoleTracing` and `NoOpTracing` are in `llm4s-core`:

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-observability" % "{{ site.data.project.latest_release }}"
```

---

## Use Cases

### 1. In-Process Trace Retrieval by ID

`InMemoryTraceStore.getTrace(traceId)` and `getSpans(traceId)` return structured data after
agent execution completes. An agent run's spans are stored under the run's own trace, not under `tracer.traceId`.

```scala
val store = InMemoryTraceStore()
val spans: Result[List[Span]] = for {
  tracer <- TraceCollectorTracing(store)
  agent  <- Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
  run    <- agent.run("query")
// the run's `graph.*` events are its `custom:graph.*` spans
} yield store
  .queryTraces(TraceQuery.empty)
  .traces
  .map(t => store.getSpans(t.traceId))
  .filter(_.exists(_.attributes.get("run_id").flatMap(_.asString).contains(run.runId.value)))
  .flatten
```

### 2. Deterministic Agent Testing

Wire `TraceCollectorTracing(InMemoryTraceStore())` in tests and assert directly on recorded
spans — no mocking of external systems, no console output parsing.

```scala
val store  = InMemoryTraceStore()
val tracer = TraceCollectorTracing(store).getOrElse(fail("tracing init failed"))
val agent  = Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
  .getOrElse(fail("agent build failed"))
agent.run("query") shouldBe a[Right[_, _]]

// one completed `call-tool` task per tool call the model made
val runSpans  = store.queryTraces(TraceQuery.empty).traces.flatMap(t => store.getSpans(t.traceId))
val toolCalls = runSpans.filter { s =>
  s.name == "custom:graph.task_completed" &&
  s.attributes.get("nodeId").flatMap(_.asString).exists(_.endsWith("/call-tool"))
}
toolCalls should have size 2
```

### 3. Time-Range Queries

Retrieve all traces recorded within a time window.

```scala
val query = TraceQuery.withTimeRange(Instant.now.minusSeconds(3600), Instant.now)
val page  = store.queryTraces(query)
```

### 4. Status-Based Filtering

Use the trace ID to find failed spans recorded by `TraceCollectorTracing`.

```scala
val failedSpans = store.getSpans(traceId).filter(_.status.isInstanceOf[SpanStatus.Error])
```

The collector leaves the trace status at `SpanStatus.Running`. An application can set a trace-level
failure status with `trace.withStatus(...)` and save the returned trace. `TraceQuery.withStatus`
matches that status exactly, including the error message.

### 5. Metadata-Based Trace Lookup (Experiment Grouping)

Tag traces at creation with arbitrary key-value metadata, then retrieve them by tag. Enables
A/B experiment grouping entirely within the process.

```scala
val trace   = Trace.start(Map("experiment" -> "v2", "user_id" -> userId))
// ...
val results = store.searchByMetadata("experiment", "v2")  // List[TraceId]
```

### 6. Latency Measurement Per Span Kind

Every `Span` carries `startTime` and `endTime`. Filter by `SpanKind` and compute durations.

```scala
store.getSpans(traceId)
  .filter(_.kind == SpanKind.ToolCall)
  .flatMap(s => s.endTime.map(e => e.toEpochMilli - s.startTime.toEpochMilli))
  .sum  // total milliseconds spent in tool calls
```

### 7. Structured Error Attribution

`SpanStatus.Error(message)` makes failed spans first-class queryable objects, with their error
message, timing, and all typed attributes.

```scala
store.getSpans(traceId)
  .collect { case s if s.status.isInstanceOf[SpanStatus.Error] => s }
  .flatMap(_.attributes.get("error_type").flatMap(_.asString))
```

Only an `error_occurred` span has an `error_type`. An agent run that failed, was cancelled or timed out, and a
tool call that errored, are failed spans too.

### 8. Cache Hit Rate Measurement

`Cache` spans carry `hit: Boolean`, `similarity`, and `threshold`. Compute cache hit rate across
a session. Directly supports the semantic caching feature.

```scala
val cacheSpans = store.getSpans(traceId).filter(_.kind == SpanKind.Cache)
val hitRate    = cacheSpans.count(
  _.attributes.get("hit").flatMap(_.asBoolean).contains(true)
).toDouble / cacheSpans.size
```

### 9. Per-Kind Cost and Token Breakdowns

`LlmCall` spans carry `prompt_tokens`, `completion_tokens`; `Embedding` spans carry
`input_count`; `Rag` spans carry `total_cost_usd`. Sum them per operation type.

```scala
val totalPromptTokens = store.getSpans(traceId)
  .filter(_.kind == SpanKind.LlmCall)
  .flatMap(_.attributes.get("prompt_tokens").flatMap(_.asLong))
  .sum
```

### 10. Pluggable Storage Backend

`TraceStore[F[_]]` is a trait over an effect type; `InMemoryTraceStore` is a `TraceStore[cats.Id]`, whose methods
return plain values. Implement it backed by PostgreSQL, Redis, DynamoDB, or any store
without modifying any tracing code. `InMemoryTraceStore` is the reference implementation.

```scala
class PostgresTraceStore(ds: DataSource) extends TraceStore[cats.Id] {
  override def saveTrace(trace: Trace): Unit = // ...
  override def queryTraces(query: TraceQuery): TracePage = // ...
  // ...
}
```

### 11. Span and Trace JSON Round-Trip

`TraceModelJson` serialises and parses spans and traces, for
writing spans to disk and reloading them, or forwarding structured span data to a custom HTTP
backend.

```scala
val json   = span.toJson                      // ujson.Value
val parsed = TraceModelJson.parseSpan(json)   // Result[Span]

// Handle the result
parsed match {
  case Right(s)    => println(s.name)
  case Left(error) => println(s"Parse error: ${error.formatted}")
}
```

### 12. Trace Deletion and Lifecycle Management

`store.deleteTrace(traceId)` removes a trace and all its spans atomically. `store.clear()` wipes
everything. Enables test fixture cleanup between cases and on-demand removal of sensitive traces.

```scala
override def afterEach(): Unit = store.clear()
```

### 13. Dataset Construction for LLM Evaluation

Query `LlmCall` spans filtered by metadata tag to collect structured `(input, output, model,
token count)` records, for example to build an evaluation dataset.

```scala
store.searchByMetadata("dataset", "eval-set-v1")
  .flatMap(traceId => store.getSpans(traceId).filter(_.kind == SpanKind.LlmCall))
  .map(s => EvalRecord(
    model          = s.attributes("model").asString.get,
    completionId   = s.attributes("completion_id").asString.get,
    promptTokens   = s.attributes("prompt_tokens").asLong.get
  ))
```

### 14. Sub-Span Event Timeline

`Span.events: List[SpanEvent]` allows point-in-time annotations within a single span, each with
a timestamp and typed attributes — without creating child spans.

```scala
span
  .withEvent(SpanEvent("cache-lookup-started"))
  .withEvent(SpanEvent("chunks-retrieved", Map("count" -> SpanValue.LongValue(5L))))
```

---


